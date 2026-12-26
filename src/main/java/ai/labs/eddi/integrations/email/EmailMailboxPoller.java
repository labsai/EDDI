/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email;

import ai.labs.eddi.configs.channels.model.EmailChannelSettings;
import ai.labs.eddi.integrations.email.EmailInboundProcessor.Disposition;
import ai.labs.eddi.integrations.email.EmailInboundProcessor.IntegrationContext;
import ai.labs.eddi.integrations.email.EmailIntegrationDirectory.EmailIntegration;
import ai.labs.eddi.integrations.email.EmailOwnerNotifier.Reason;
import ai.labs.eddi.integrations.email.ledger.EmailReviewState;
import ai.labs.eddi.integrations.email.ledger.IEmailMailboxStateStore;
import ai.labs.eddi.integrations.email.ledger.IEmailMailboxStateStore.MailboxState;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.LedgerEntry;
import ai.labs.eddi.integrations.email.ledger.LedgerRetry;
import ai.labs.eddi.integrations.email.transport.MailTransport;
import ai.labs.eddi.integrations.email.transport.MailTransport.Batch;
import ai.labs.eddi.integrations.email.transport.MailTransport.Entry;
import ai.labs.eddi.integrations.email.transport.MailTransport.MailboxMessage;
import ai.labs.eddi.integrations.email.transport.MailTransport.MailboxSession;
import ai.labs.eddi.integrations.email.transport.MailboxCursor;
import ai.labs.eddi.integrations.email.transport.MailboxException;
import ai.labs.eddi.integrations.email.transport.MailTransports;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * One poll of one mailbox, fired by its {@code email-poll:<integrationId>}
 * schedule (email plan §7.1). The schedule's cluster-wide claim means one node
 * polls a mailbox at a time.
 * <p>
 * <b>The cursor.</b> A {@link MailboxCursor} the transport defines (IMAP:
 * {@code UIDVALIDITY} plus the last UID up to which every message is settled),
 * in {@link IEmailMailboxStateStore}; the poller never reads inside it. A
 * deferred message (a budget, a temporary authentication result, a quota) holds
 * the cursor back, so it is seen again; later messages are still processed, and
 * when they come round again the ledger or the {@code $EddiProcessed} keyword
 * settles them without a download. A cursor the transport can no longer
 * continue from (IMAP: a changed {@code UIDVALIDITY}) starts the folder over,
 * deduplicated by the ledger and the keyword, and is counted.
 * <p>
 * <b>Mail that predates the integration is not processed.</b> The first poll
 * starts the cursor at the transport's start cursor (IMAP: {@code UIDNEXT}) and
 * records the instant; mail whose {@code INTERNALDATE} is older is skipped on
 * every later scan, a rescan after a cursor reset included. Connecting an
 * integration to a full mailbox does not make the agent work through years of
 * mail.
 * <p>
 * <b>Bounded work.</b> At most {@code eddi.email.poll.max-messages-per-poll}
 * messages are processed and {@code eddi.email.poll.max-duration} spent per
 * poll; the rest wait for the next. Mail that waits takes no slot, and a poll
 * lists on past it (at most {@value #MAX_LISTINGS_PER_POLL} listings), so one
 * sender's backlog does not keep other senders waiting. Turns are queued, not
 * awaited, so the poll thread is held only for parsing, authentication, the
 * claim and the {@code CONVERSATION_START} turn of a new conversation, which
 * runs inline.
 * <p>
 * <b>Failures back off.</b> A connection, login, policy or folder failure is
 * recorded on the state (failure count, back-off, a short reason without
 * secrets), logged once per failure and counted on
 * {@code eddi.email.poll.duration{outcome=error}}; the next poll waits
 * {@code pollSeconds × 2^(failures-1)}, at most an hour. The schedule itself is
 * never dead-lettered by a mail server outage.
 */
@ApplicationScoped
public class EmailMailboxPoller {

    private static final Logger LOGGER = Logger.getLogger(EmailMailboxPoller.class);

    /**
     * Slack on the "older than the integration" rule: {@code INTERNALDATE} has
     * whole-second precision and server clocks drift, so mail delivered just around
     * the first poll is never mistaken for old mail. (The start cursor already
     * excludes pre-existing mail; this rule matters for rescans.)
     */
    static final Duration SINCE_GRACE = Duration.ofMinutes(5);

    /**
     * How many listings one poll reads at most, each of 20 times
     * {@code max-messages-per-poll} envelopes. Waiting mail costs a ledger lookup
     * per poll, so this bounds what a backlog costs.
     */
    static final int MAX_LISTINGS_PER_POLL = 10;

    /** What a poll did, for the schedule's fire log. */
    public record PollReport(boolean failed, String message) {
    }

    private final EmailIntegrationDirectory directory;
    private final EmailInboundProcessor processor;
    private final IEmailMailboxStateStore stateStore;
    private final MailTransport transport;
    private final EmailPollScheduler scheduler;
    private final EmailOwnerNotifier ownerNotifier;
    private final EmailMetrics metrics;
    /** The integrations this node already told about their default daily limit. */
    private final Set<String> defaultLimitLogged = ConcurrentHashMap.newKeySet();
    private final int maxMessagesPerPoll;
    private final Duration maxDuration;

    @Inject
    public EmailMailboxPoller(EmailIntegrationDirectory directory, EmailInboundProcessor processor, IEmailMailboxStateStore stateStore,
            MailTransports transports, EmailPollScheduler scheduler, EmailOwnerNotifier ownerNotifier, MeterRegistry meterRegistry,
            @ConfigProperty(name = "eddi.email.poll.max-messages-per-poll", defaultValue = "50") int maxMessagesPerPoll,
            @ConfigProperty(name = "eddi.email.poll.max-duration", defaultValue = "2m") Duration maxDuration) {
        this(directory, processor, stateStore, transports.routing(), scheduler, ownerNotifier, meterRegistry, maxMessagesPerPoll, maxDuration);
    }

    /** For tests: any transport. */
    public EmailMailboxPoller(EmailIntegrationDirectory directory, EmailInboundProcessor processor, IEmailMailboxStateStore stateStore,
            MailTransport transport, EmailPollScheduler scheduler, EmailOwnerNotifier ownerNotifier, MeterRegistry meterRegistry,
            int maxMessagesPerPoll, Duration maxDuration) {
        this.directory = directory;
        this.processor = processor;
        this.stateStore = stateStore;
        this.transport = transport;
        this.scheduler = scheduler;
        this.ownerNotifier = ownerNotifier;
        this.metrics = new EmailMetrics(meterRegistry);
        this.maxMessagesPerPoll = Math.max(1, maxMessagesPerPoll);
        this.maxDuration = maxDuration == null || maxDuration.isNegative() || maxDuration.isZero() ? Duration.ofMinutes(2) : maxDuration;
    }

    /** Polls the mailbox of {@code integrationId} once. Never throws. */
    public PollReport poll(String integrationId) {
        Instant started = Instant.now();
        Optional<EmailIntegration> found;
        try {
            found = directory.find(integrationId);
        } catch (RuntimeException e) {
            return new PollReport(true, "The channel store could not be read: " + e.getMessage());
        }
        if (found.isEmpty()) {
            // Deleted, or no longer an email integration: the schedule removes itself.
            scheduler.remove(integrationId);
            return new PollReport(false, "The integration no longer exists; its poll schedule was removed.");
        }
        EmailIntegration integration = found.get();
        List<String> errors = EmailChannelSettings.validate(integration.configuration());
        EmailChannelSettings settings = integration.settings();
        if (!errors.isEmpty() || settings.mode() == null) {
            LOGGER.errorf("Email integration %s is not polled: its configuration does not validate: %s", sanitize(integrationId),
                    sanitize(String.join(" ", errors)));
            return new PollReport(true, "The integration's configuration does not validate.");
        }
        if (EmailChannelSettings.usesDefaultMaxTurnsPerDay(integration.configuration().getPlatformConfig())
                && defaultLimitLogged.add(integrationId)) {
            LOGGER.infof("Email integration %s answers mail from any sender and sets no maxTurnsPerDay, so it starts at most %d turns per UTC "
                    + "day; further mail waits for the next day. Set maxTurnsPerDay on the integration to change that (0 = no limit)",
                    sanitize(integrationId), settings.maxTurnsPerDay());
        }
        String outcome = "ok";
        try {
            return pollOnce(integration, settings, started);
        } catch (MailboxException e) {
            outcome = "error";
            if (e.getCategory() == MailboxException.Category.NOT_CONNECTED) {
                // Backing off cannot fix this one: an administrator has to link the
                // mailbox. Said once a day, beside the backoff the failure still gets.
                ownerNotifier.notifyOnce(integrationId, integration.configuration().getName(), settings, Reason.MAILBOX_NOT_LINKED, started);
            }
            return fail(integrationId, settings, e, started);
        } catch (RuntimeException e) {
            outcome = "error";
            LOGGER.errorf(e, "Email integration %s: the poll failed unexpectedly", sanitize(integrationId));
            return fail(integrationId, settings, new MailboxException(MailboxException.Category.CONNECTION, e.getClass().getSimpleName(), e),
                    started);
        } finally {
            metrics.pollDuration(integrationId, settings, outcome, Duration.between(started, Instant.now()));
        }
    }

    private PollReport pollOnce(EmailIntegration integration, EmailChannelSettings settings, Instant started) throws MailboxException {
        String id = integration.id();
        Optional<MailboxState> state = stateStore.read(id);
        if (state.isPresent() && state.get().backoffUntil() != null && state.get().backoffUntil().isAfter(started)) {
            return new PollReport(false, "Backing off after " + state.get().failures() + " failed poll(s) until " + state.get().backoffUntil());
        }
        if (EmailInboundProcessor.budgetExhausted(stateStore, id, settings, started)) {
            ownerNotifier.notifyOnce(id, integration.configuration().getName(), settings, Reason.BUDGET, started);
            return new PollReport(false, "The daily cost budget is used up; mail waits for the next UTC day.");
        }
        var context = new IntegrationContext(id, integration.configuration(), settings, directory.otherAddresses(id));
        try (MailboxSession session = transport.open(id, settings)) {
            boolean sameFolder = state.isPresent() && settings.folder().equals(state.get().folder());
            Instant since;
            if (state.isEmpty() || state.get().cursor() == null || !sameFolder) {
                // First poll of this folder: start after what is already there.
                MailboxCursor start = session.startCursor();
                since = state.isPresent() && state.get().since() != null && sameFolder ? state.get().since() : started;
                stateStore.saveCursor(id, settings.folder(), start, since, started);
                return new PollReport(false, "Cursor initialised; mail delivered from now on is processed.");
            }
            int[] resubmission = resubmit(context, session, settings);
            int resubmitted = resubmission[0];
            since = state.get().since();
            // Envelopes are cheap; they are listed beyond the processing cap so skipped
            // (already flagged, too old) messages do not stall the cursor.
            int pageSize = maxMessagesPerPoll * 20;
            Batch batch = session.messagesAfter(state.get().cursor(), pageSize);
            if (batch.cursorReset()) {
                LOGGER.warnf("Email integration %s: the cursor of '%s' can no longer be continued (%s) — rescanning "
                        + "the folder, deduplicated by the ledger", sanitize(id), sanitize(settings.folder()),
                        settings.usesGraph() ? "Graph no longer accepts its delta link" : "IMAP: UIDVALIDITY changed");
                metrics.cursorReset(id, settings);
            }
            MailboxCursor settledUpTo = batch.start();
            boolean contiguous = true;
            boolean listedToTheEnd = true;
            int processed = 0;
            int marked = 0;
            int deferred = 0;
            int held = resubmission[1];
            Instant deadline = started.plus(maxDuration);
            // A listing full of waiting mail must not hide the mail behind it: while there
            // is room for more work, the poll lists on. Only the position in this poll
            // moves; the stored cursor keeps the rule above.
            paging : for (int page = 1;; page++) {
                for (Entry entry : batch.entries()) {
                    if (processed >= maxMessagesPerPoll || Instant.now().isAfter(deadline)) {
                        listedToTheEnd = false;
                        break paging;
                    }
                    MailboxMessage message = entry.message();
                    Disposition disposition;
                    if (message.alreadyProcessed()
                            || (since != null && message.internalDate() != null && message.internalDate().isBefore(since.minus(SINCE_GRACE)))) {
                        disposition = null;
                    } else {
                        disposition = processor.process(context, message, Instant.now());
                        // A mail still waiting (not due) costs a ledger lookup, not a slot of
                        // the batch, so a backlog of deferred mail cannot starve new mail.
                        if (disposition != Disposition.DEFERRED) {
                            processed++;
                        }
                    }
                    if (disposition == Disposition.HELD) {
                        // Held for review (v3 plan §7.2): marked like processed mail, moved to the
                        // Held folder when processed mail is moved. A held mail never pins the cursor.
                        held++;
                        try {
                            var result = session.markHeld(message, settings);
                            metrics.marked(id, settings, result.name().toLowerCase(Locale.ROOT));
                            marked++;
                        } catch (MailboxException e) {
                            LOGGER.warnf("Email integration %s: could not mark a held message (%s); the ledger keeps it from running", sanitize(id),
                                    e.getCategory());
                        }
                    } else if (disposition == Disposition.SETTLED) {
                        // Only now: the ledger row exists, so a re-poll can never re-run it.
                        try {
                            var result = session.markProcessed(message, settings);
                            metrics.marked(id, settings, result.name().toLowerCase(Locale.ROOT));
                            marked++;
                        } catch (MailboxException e) {
                            LOGGER.warnf("Email integration %s: could not mark a processed message (%s); the ledger keeps it from running "
                                    + "again", sanitize(id), e.getCategory());
                        }
                    }
                    if (disposition == null || disposition == Disposition.SETTLED || disposition == Disposition.HELD) {
                        if (contiguous) {
                            settledUpTo = entry.settles();
                        }
                        continue;
                    }
                    deferred++;
                    contiguous = false;
                    if (disposition == Disposition.STOP) {
                        break paging;
                    }
                }
                if (batch.entries().size() < pageSize || page >= MAX_LISTINGS_PER_POLL || batch.end().equals(batch.start())) {
                    break;
                }
                if (processed >= maxMessagesPerPoll || Instant.now().isAfter(deadline)) {
                    // This listing was worked to its end and there is no room for another: one
                    // that failed would lose the progress made here.
                    break;
                }
                Batch next = session.messagesAfter(batch.end(), pageSize);
                if (next.cursorReset()) {
                    // The folder changed under this poll. The next poll starts from the stored
                    // cursor and handles the reset.
                    listedToTheEnd = false;
                    break;
                }
                batch = next;
            }
            if (contiguous && listedToTheEnd) {
                // Everything listed is settled: the batch's end, which for a history-based
                // transport may lie past the last message.
                settledUpTo = batch.end();
            }
            stateStore.saveCursor(id, settings.folder(), settledUpTo, since, Instant.now());
            // One notice for the batch, not one per held mail.
            processor.notifyHeld(context, Instant.now());
            return new PollReport(false,
                    processed + " processed, " + marked + " marked, " + deferred + " deferred" + (held > 0 ? ", " + held + " held" : "")
                            + (resubmitted > 0 ? ", " + resubmitted + " resubmitted" : ""));
        }
    }

    /**
     * Mail handed back for a conversation it was already in — its turn never ran
     * (see {@link EmailInboundSweeper}), or submitting it failed after the
     * conversation was started. It was marked or moved already, so the cursor no
     * longer lists it: it is found again by its Message-ID, in the polled folder or
     * the move folder, and processed once more, in that conversation. Mail that
     * cannot be found any more is refused as lost; mail now over
     * {@code maxMessageBytes} is refused as too large.
     *
     * @return how many were found and processed
     */
    int[] resubmit(IntegrationContext context, MailboxSession session, EmailChannelSettings settings) throws MailboxException {
        int done = 0;
        int held = 0;
        for (var row : processor.pendingResubmissions(context.integrationId(), Instant.now())) {
            Optional<MailTransport.FoundMessage> found;
            try {
                // A held mail an approver let through is fetched by what was approved: its
                // hash first, then where it was seen (EmailApprovalNotes).
                found = session.findByMessageId(row.wireMessageId(), settings, settings.maxMessageBytes(), row.sourceRef(), row.contentHash());
            } catch (MailboxException e) {
                if (e.getCategory() == MailboxException.Category.INCOMPLETE) {
                    // Not proof that the mail is gone: the row stays due and is looked
                    // for again on the next poll; the poll goes on with the next row.
                    continue;
                }
                if (e.getCategory() != MailboxException.Category.TOO_LARGE) {
                    throw e;
                }
                // Found, but over maxMessageBytes (lowered since the mail first ran): refused
                // like any oversized mail, and the poll goes on with the next row.
                processor.resubmissionTooLarge(context, row, Instant.now());
                continue;
            }
            if (found.isEmpty() || !isMailOf(row, found.get())) {
                // Another mail that carries the Message-ID is not it: it never runs under
                // this row.
                processor.resubmissionLost(context, row, Instant.now());
                continue;
            }
            // A handed-back mail can be held now (its sender left the allowlist since): it
            // is counted and announced like one the cursor found. It stays where it is
            // in the mailbox; a release finds it there by its Message-ID.
            if (processor.process(context, refetched(row, found.get()), Instant.now()) == Disposition.HELD) {
                held++;
            }
            done++;
        }
        return new int[]{done, held};
    }

    /**
     * Whether {@code found} is the mail {@code row} was written for. A Message-ID
     * is the sender's to choose, so the content decides. A released mail runs only
     * as the mail that was reviewed. For any other the place it was first seen at
     * will do as well: a mailbox never gives that place to a second mail, and some
     * servers write a mail out differently on a second fetch. A row of an earlier
     * release has no content hash; the processor compares its sender.
     */
    private static boolean isMailOf(LedgerEntry row, MailTransport.FoundMessage found) {
        boolean released = EmailReviewState.isReleased(row.review());
        if (row.contentHash() == null) {
            return !released;
        }
        return found.sha256().equalsIgnoreCase(row.contentHash())
                || !released && row.sourceRef() != null && row.sourceRef().equals(found.sourceRef());
    }

    /** A message found again, as the processor reads one. */
    static MailboxMessage refetched(LedgerEntry row, MailTransport.FoundMessage found) {
        return new MailboxMessage() {
            @Override
            public String envelopeMessageId() {
                return row.wireMessageId();
            }

            @Override
            public String ledgerRowId() {
                return row.id();
            }

            @Override
            public long size() {
                return found.raw().length;
            }

            @Override
            public Instant internalDate() {
                return found.internalDate();
            }

            @Override
            public boolean alreadyProcessed() {
                return false;
            }

            @Override
            public String sourceRef() {
                return found.sourceRef();
            }

            @Override
            public byte[] fetchRaw(long maxBytes) throws MailboxException {
                if (found.raw().length > maxBytes) {
                    throw new MailboxException(MailboxException.Category.TOO_LARGE, "The message is larger than " + maxBytes + " bytes.", null);
                }
                return found.raw();
            }
        };
    }

    private PollReport fail(String integrationId, EmailChannelSettings settings, MailboxException e, Instant now) {
        int failures = 1;
        try {
            // A streak of unlinked polls does not feed another failure's backoff: the
            // first poll after a link that fails for any other reason (an IMAP blip)
            // counts from one, not from the day of NOT_CONNECTED polls before it.
            failures = stateStore.read(integrationId)
                    .map(s -> e.getCategory() != MailboxException.Category.NOT_CONNECTED && s.lastError() != null
                            && s.lastError().startsWith(MailboxException.Category.NOT_CONNECTED + ":") ? 1 : s.failures() + 1)
                    .orElse(1);
        } catch (RuntimeException ignored) {
            // keep 1
        }
        // An unlinked mailbox costs one grant-store read and no network, and it is
        // fixed by an administrator linking the mailbox, not by waiting: it is never
        // backed off beyond one poll interval, so the poll right after a link
        // connects instead of waiting out up to an hour of escalated backoff.
        boolean notConnected = e.getCategory() == MailboxException.Category.NOT_CONNECTED;
        Duration backoff = notConnected ? backoff(settings.pollSeconds(), 1) : backoff(settings.pollSeconds(), failures);
        String reason = e.getCategory() + ": " + truncate(e.getMessage());
        try {
            stateStore.recordFailure(integrationId, failures, now.plus(backoff), reason, now);
        } catch (RuntimeException store) {
            LOGGER.debugf("Could not record the poll failure: %s", store.getMessage());
        }
        // Not backed off, an unlinked mailbox fails every poll: its WARN thins out as
        // an escalating backoff would have (attempts 1, 2, 4, 8, ...).
        if (!notConnected || Integer.bitCount(failures) == 1) {
            LOGGER.warnf("Email integration %s: poll failed (%s), attempt %d, next try in %s: %s", sanitize(integrationId), e.getCategory(),
                    failures, backoff, sanitize(truncate(e.getMessage())));
        } else {
            LOGGER.debugf("Email integration %s: poll failed (%s), attempt %d, next try in %s", sanitize(integrationId), e.getCategory(),
                    failures, backoff);
        }
        return new PollReport(true, reason);
    }

    /**
     * {@code pollSeconds × 2^(failures-1)}, capped at
     * {@link LedgerRetry#MAX_BACKOFF}.
     */
    static Duration backoff(int pollSeconds, int failures) {
        return LedgerRetry.backoff(Duration.ofSeconds(Math.max(1, pollSeconds)), failures);
    }

    private static String truncate(String value) {
        if (value == null) {
            return "";
        }
        return value.length() > 300 ? value.substring(0, 300) + "…" : value;
    }
}
