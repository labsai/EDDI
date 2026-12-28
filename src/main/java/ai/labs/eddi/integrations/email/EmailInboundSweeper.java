/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email;

import ai.labs.eddi.configs.channels.model.EmailChannelSettings;
import ai.labs.eddi.datastore.IResourceStore.ResourceNotFoundException;
import ai.labs.eddi.datastore.IResourceStore.ResourceStoreException;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.org.OrgJobs;
import ai.labs.eddi.integrations.email.EmailIntegrationDirectory.EmailIntegration;
import ai.labs.eddi.integrations.email.reply.EmailReplySender;
import ai.labs.eddi.integrations.email.reply.EmailReplyThread;
import ai.labs.eddi.integrations.email.ledger.EmailReviewState;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.Kind;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.LedgerEntry;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.State;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.time.Instant;
import java.util.function.Supplier;
import java.util.List;
import java.util.Optional;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Maintenance for the inbound side of the email channel, as a Quarkus
 * {@code @Scheduled(identity=…)} job (email plan §12).
 * <p>
 * <b>Stale claims.</b> A {@code CLAIMED} row past its deadline did nothing
 * outside EDDI and goes back to {@code RECEIVED}; its mail is still unmarked in
 * the polled folder, so the next poll fetches and processes it
 * ({@code outcome=requeued}).
 * <p>
 * <b>Stranded turns.</b> An inbound row moves to {@code TURN_SUBMITTED} with a
 * deadline ({@code eddi.email.inbound.stranded-after}, default 30 min) and to
 * {@code DONE} from the turn's completion callback. A row still submitted past
 * its deadline lost that callback — the node died, or the callback's write
 * failed. The sweep resolves the row from the conversation it recorded:
 * <ul>
 * <li>the conversation holds the mail's step and is idle (READY, ENDED), failed
 * (ERROR, interrupted) or waiting for a human (AWAITING_HUMAN): the turn ran —
 * {@code DONE}, the state noted ({@code outcome=done|failed|awaiting_human});
 * an ended or failed conversation without the step is resolved the same way,
 * since its turn may have partly run;</li>
 * <li>still IN_PROGRESS: the deadline moves on, the turn is not touched;</li>
 * <li>no conversation recorded, or it is gone: the node died while starting the
 * conversation, whose {@code CONVERSATION_START} turn may already have called
 * tools. The mail is <b>not</b> run again — that could repeat side effects —
 * and the row ends {@code REFUSED(stranded)} ({@code outcome=lost}), logged at
 * WARN with the ledger id, and the integration's owners get the once-a-day
 * {@code lost} notice.</li>
 * <li>the conversation is idle or paused but holds no step for the mail: the
 * conversation was started, and the node died before the mail's own turn ran.
 * Nothing of the mail has run, so it is <b>submitted again</b>: the row goes
 * back to {@code RECEIVED}, keeping its conversation, and the next poll finds
 * the mail in the mailbox by its Message-ID and runs its turn in that
 * conversation ({@code outcome=resubmitted}). Once: the transition is
 * conditional, the turn carries the mail's ledger key as its idempotency key,
 * and a later sweep sees the step.</li>
 * </ul>
 * <b>Conversation mode</b> also rebuilds what the dead node did not send: a
 * mail whose step exists but has no reply row gets its reply rendered from the
 * stored conversation, and a mail whose turn paused gets its pause notice
 * ({@link EmailReplySender#ensureFor}, idempotent —
 * {@code outcome=reply_rebuilt}). A rebuild that fails leaves the row
 * {@code TURN_SUBMITTED} with its deadline moved on, so a later sweep tries
 * again ({@link #MAX_REBUILD_ATTEMPTS} times in all) before the row is closed
 * without the reply.
 * <p>
 * Each resolution is a conditional transition, so several nodes running the
 * sweep at once resolve each row once.
 * <p>
 * <b>Schedules.</b> Every email integration gets its poll schedule back if it
 * is missing (an integration imported from a ZIP, or a schedule deleted by
 * hand).
 */
@ApplicationScoped
public class EmailInboundSweeper {

    private static final Logger LOGGER = Logger.getLogger(EmailInboundSweeper.class);

    static final int BATCH = 50;

    /**
     * The note on a row handed back because the mail's turn never ran; the poll
     * finds such a row by its recorded conversation.
     */
    public static final String RESUBMIT = "resubmit";

    /**
     * The note on a submitted row whose reply could not be rebuilt yet, followed by
     * how many sweeps failed so far.
     */
    static final String REBUILD_FAILED = "reply_rebuild_failed:";

    /**
     * Sweeps that try to rebuild a reply before the row is closed without it — one
     * every {@code stranded-after}, so a store outage of a few hours is covered and
     * a reply that can never be built does not keep its row open for ever.
     */
    static final int MAX_REBUILD_ATTEMPTS = 5;

    /** The note on a send-out whose outcome was never recorded. */
    static final String OUTCOME_UNKNOWN = "outcome_unknown";

    private final IEmailMessageLedger ledger;
    private final IConversationService conversationService;
    private final EmailIntegrationDirectory directory;
    private final EmailPollScheduler scheduler;
    private final EmailOwnerNotifier ownerNotifier;
    private final EmailMetrics metrics;
    private final Duration strandedAfter;

    /**
     * Conversation mode's replies, for the rebuild. Field-injected so the
     * constructor stays the one the tests use; null there, and then no reply is
     * rebuilt.
     */
    @Inject
    EmailReplySender replies;

    @Inject
    public EmailInboundSweeper(IEmailMessageLedger ledger, IConversationService conversationService, EmailIntegrationDirectory directory,
            EmailPollScheduler scheduler, EmailOwnerNotifier ownerNotifier, MeterRegistry meterRegistry,
            @ConfigProperty(name = "eddi.email.inbound.stranded-after", defaultValue = "30m") Duration strandedAfter) {
        this.ledger = ledger;
        this.conversationService = conversationService;
        this.directory = directory;
        this.scheduler = scheduler;
        this.ownerNotifier = ownerNotifier;
        this.metrics = new EmailMetrics(meterRegistry);
        this.strandedAfter = strandedAfter == null || strandedAfter.isNegative() || strandedAfter.isZero() ? Duration.ofMinutes(30) : strandedAfter;
    }

    @Scheduled(every = "${eddi.email.inbound.sweep-interval:5m}", delayed = "60s", identity = "email-inbound-sweeper",
               concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void sweep() {
        OrgJobs.run("job:EmailInboundSweeper.sweep", () -> sweepBound());
    }

    private void sweepBound() {
        Instant now = clock.get();
        try {
            resolveStranded(now);
        } catch (RuntimeException e) {
            LOGGER.warnf("Email inbound sweep (stranded turns) failed: %s", e.getMessage());
        }
        try {
            expireHeld(now);
        } catch (RuntimeException e) {
            LOGGER.warnf("Email inbound sweep (held mail) failed: %s", e.getMessage());
        }
        try {
            surfaceUnconfirmedSendOuts(now);
        } catch (RuntimeException e) {
            LOGGER.warnf("Email inbound sweep (unconfirmed send-outs) failed: %s", e.getMessage());
        }
        // One read of the directory serves both phases below: the digest phase used
        // to scan it a second time on every sweep, opted in or not. A fresh read,
        // never the directory's last-good fallback: a stale list could still name an
        // owner an editor removed. A failed read skips both this tick (the next one
        // retries; nothing was claimed).
        List<EmailIntegration> integrations;
        try {
            integrations = directory.scan();
        } catch (RuntimeException e) {
            LOGGER.warnf("Email inbound sweep (integration directory) failed: %s", e.getMessage());
            return;
        }
        try {
            ensureSchedules(integrations);
        } catch (RuntimeException e) {
            LOGGER.warnf("Email inbound sweep (poll schedules) failed: %s", e.getMessage());
        }
        // Last in the tick, so a slow digest send (the system mailer is synchronous)
        // never delays this tick's stranded-turn recovery or schedule repair. With
        // concurrentExecution SKIP the node skips every tick that starts while the
        // digests are still being sent: integrations and owners are mailed one after
        // another, so with many opted in a slow relay can cost several ticks.
        try {
            sendDigests(integrations, clock);
        } catch (RuntimeException e) {
            LOGGER.warnf("Email inbound sweep (owner digests) failed: %s", e.getMessage());
        }
    }

    /**
     * The time each digest is judged at, read right before its send: earlier sends
     * in one sweep take time, and a sweep that started before midnight must not
     * judge a later integration by the previous day.
     */
    Supplier<Instant> clock = Instant::now;

    /**
     * Sends the daily owner digest of every integration that asked for one and has
     * not had today's yet ({@code ownerDigest: daily}); the notifier claims each
     * once cluster-wide. Returns how many went out.
     */
    int sendDigests(List<EmailIntegration> integrations, Supplier<Instant> clock) {
        int sent = 0;
        // integrations: the sweep's fresh directory read (see sweep()). Nothing else
        // is read for an integration that did not opt in.
        for (EmailIntegration listed : integrations) {
            if (listed.settings() == null || !listed.settings().dailyOwnerDigest()) {
                continue;
            }
            try {
                // Read again right before this integration's send: earlier sends in the
                // loop take time, and an owner removed meanwhile must not be mailed.
                EmailIntegration integration = directory.find(listed.id()).orElse(null);
                EmailChannelSettings settings = integration == null ? null : integration.settings();
                if (settings == null || !settings.dailyOwnerDigest()) {
                    continue;
                }
                // ...and again before each owner's send (the notifier counts the ledger
                // and mails owners one after another): an owner removed or a digest
                // switched off during that time is not mailed.
                String id = integration.id();
                if (ownerNotifier.sendDigestIfDue(id, integration.configuration().getName(), settings,
                        () -> directory.find(id).map(EmailIntegration::settings).orElse(null), clock.get())) {
                    sent++;
                }
            } catch (RuntimeException e) {
                LOGGER.warnf("Email integration %s: its daily digest failed: %s", sanitize(listed.id()), e.getMessage());
            }
        }
        return sent;
    }

    /**
     * Drops held mail nobody decided before its review expired (v3 plan §7.1):
     * {@code HELD → REFUSED}, reason {@code review_expired}. Conditional, so a
     * reviewer deciding at the same moment wins or loses cleanly.
     *
     * @return how many were dropped
     */
    int expireHeld(Instant now) {
        int expired = 0;
        for (LedgerEntry row : ledger.findDue(Kind.TRIGGER, State.HELD, now, BATCH)) {
            String review = EmailReviewState.EXPIRED + String.join("+", EmailReviewState.reasons(row.review()));
            if (ledger.transitionReview(row.id(), State.HELD, State.REFUSED, review, null, null, null, EmailReviewState.REVIEW_EXPIRED, now)) {
                expired++;
                metrics.inbound(row.integrationId(), null, EmailReviewState.REVIEW_EXPIRED);
                LOGGER.infof("Email integration %s: held mail %s was not decided in time and is dropped", sanitize(row.integrationId()), row.id());
            }
        }
        return expired;
    }

    /**
     * How long an unconfirmed send-out waits for the settings of its integration.
     */
    static final Duration NOTICE_WAIT = Duration.ofDays(1);

    /**
     * Tells the owners about send-outs still {@code PENDING} after their lease: the
     * node died, or the ledger failed, between the submission and the record. The
     * mail server may have the mail or not, so the row is neither sent again nor
     * marked {@code SENT}; it stays {@code PENDING} with the note
     * {@value #OUTCOME_UNKNOWN} until the recipient's answer settles it or its
     * retention ends. Each row is reported once.
     *
     * @return how many were reported
     */
    int surfaceUnconfirmedSendOuts(Instant now) {
        int surfaced = 0;
        for (LedgerEntry row : ledger.findDue(Kind.SENDOUT, State.PENDING, now, BATCH)) {
            // Read before the row is noted: it is not due again afterwards, so without
            // the settings that name the owners it is left for a later sweep. Not for
            // ever: rows nobody can report would fill the batch and hide newer ones.
            Optional<EmailIntegration> integration;
            try {
                integration = directory.find(row.integrationId());
            } catch (RuntimeException e) {
                integration = Optional.empty();
                boolean wait = row.nextAttemptAt() != null && now.isBefore(row.nextAttemptAt().plus(NOTICE_WAIT));
                if (wait) {
                    LOGGER.debugf("Email integration %s could not be read; send-out %s without a recorded outcome is reported by a later sweep: %s",
                            sanitize(row.integrationId()), row.id(), e.getMessage());
                    continue;
                }
            }
            // Of several sweeping nodes one reports the row.
            if (ledger.noteSendOutUnconfirmed(row.id(), OUTCOME_UNKNOWN, now)) {
                surfaced++;
                LOGGER.warnf("Email integration %s: the outcome of send-out %s was never recorded; the mail may have been sent. It is not sent "
                        + "again", sanitize(row.integrationId()), row.id());
                notifyOwners(row, integration, EmailOwnerNotifier.Reason.SENDOUT_UNCONFIRMED, now);
            }
        }
        return surfaced;
    }

    /**
     * Gives stale claims back and resolves submitted turns past their deadline.
     * Returns how many rows were changed.
     */
    int resolveStranded(Instant now) {
        int resolved = 0;
        // A CLAIMED row did nothing outside EDDI. Its mail was not marked or moved
        // (only a settled row is), and the poll cursor never passes an unsettled mail,
        // so the mail is still in the polled folder at or above the cursor: giving the
        // row back to RECEIVED is enough for the next poll to fetch and process it
        // again. The sweep opens no IMAP session of its own — the mailbox belongs to
        // whichever node holds its poll schedule's cluster claim.
        for (LedgerEntry row : ledger.findDue(Kind.TRIGGER, State.CLAIMED, now, BATCH)) {
            if (ledger.transition(row.id(), State.CLAIMED, State.RECEIVED, null, null, "requeued_stale_claim", false, now)) {
                resolved++;
                metrics.stranded("requeued");
                LOGGER.infof("Email integration %s: inbound mail %s was claimed by a poll that never finished; the next poll processes it again",
                        sanitize(row.integrationId()), row.id());
            }
        }
        for (LedgerEntry row : ledger.findDue(Kind.TRIGGER, State.TURN_SUBMITTED, now, BATCH)) {
            ConversationState state = null;
            boolean missing = row.conversationId() == null;
            if (!missing) {
                try {
                    state = conversationService.getConversationState(row.conversationId());
                    missing = state == null;
                } catch (IConversationService.ConversationNotFoundException e) {
                    missing = true;
                } catch (RuntimeException e) {
                    // The store could not answer: try again next sweep.
                    continue;
                }
            }
            if (missing || state == null) {
                if (ledger.transition(row.id(), State.TURN_SUBMITTED, State.REFUSED, null, null, "stranded", false, now)) {
                    resolved++;
                    metrics.stranded("lost");
                    LOGGER.warnf("Email integration %s: inbound mail %s passed the point of no return but no conversation was recorded (the "
                            + "node stopped while starting it); it may have partly run, so it is not run again", sanitize(row.integrationId()),
                            row.id());
                    notifyOwners(row, EmailOwnerNotifier.Reason.LOST, now);
                }
                continue;
            }
            if (state == ConversationState.IN_PROGRESS) {
                ledger.transition(row.id(), State.TURN_SUBMITTED, State.TURN_SUBMITTED, null, now.plus(strandedAfter), null, false, now);
                continue;
            }
            // Gone (null): resolved as before, without a resubmission — when in doubt the
            // mail is not run a second time. A store that cannot be read is not "gone":
            // closing the row would leave the reply to nobody, so it is kept for a later
            // sweep, bounded like a failed rebuild.
            SimpleConversationMemorySnapshot snapshot;
            try {
                snapshot = readFull(row.conversationId());
            } catch (IllegalStateException e) {
                int failures = rebuildFailures(row) + 1;
                if (failures < MAX_REBUILD_ATTEMPTS) {
                    ledger.transition(row.id(), State.TURN_SUBMITTED, State.TURN_SUBMITTED, null, now.plus(strandedAfter), REBUILD_FAILED + failures,
                            false, now);
                    continue;
                }
                LOGGER.warnf("Email integration %s: the conversation of inbound mail %s could not be read in %d sweeps; the mail is closed "
                        + "without its reply", sanitize(row.integrationId()), row.id(), failures);
                snapshot = null;
            }
            boolean idle = state == ConversationState.READY || state == ConversationState.AWAITING_HUMAN;
            int step = snapshot == null ? -1 : EmailReplyThread.mailStep(snapshot.getConversationOutputs(), row.messageId());
            // The mail is only on the conversation's start step and no hold is recorded:
            // the gate held the start, and the node stopped before recording it. The
            // mail's own turn never ran, so it is handed back like one whose step is
            // missing; without a recorded approval its turn waits in its own right.
            boolean unrecordedHeldStart = step == 0 && snapshot.getConversationOutputs().get(0).get("input") == null
                    && !EmailApprovalNotes.AWAITING_START.equals(row.approvalState());
            if (snapshot != null && (step < 0 || unrecordedHeldStart) && idle) {
                if (ledger.transition(row.id(), State.TURN_SUBMITTED, State.RECEIVED, null, now, RESUBMIT, false, now)) {
                    resolved++;
                    EmailInboundProcessor.clearRoleNotice(ledger, row.id(), now);
                    metrics.stranded("resubmitted");
                    LOGGER.warnf("Email integration %s: the turn of inbound mail %s never ran in conversation %s (the node stopped after "
                            + "starting it); the next poll submits it again", sanitize(row.integrationId()), row.id(),
                            sanitize(row.conversationId()));
                }
                continue;
            }
            if (step >= 0 && !rebuildReply(row, snapshot, now)) {
                // Closing the row now would leave the reply to nobody: the outbound row may
                // not exist yet, and DONE leaves every recovery query. Kept for a later sweep.
                int failures = rebuildFailures(row) + 1;
                if (failures < MAX_REBUILD_ATTEMPTS) {
                    ledger.transition(row.id(), State.TURN_SUBMITTED, State.TURN_SUBMITTED, null, now.plus(strandedAfter), REBUILD_FAILED + failures,
                            false, now);
                    continue;
                }
                LOGGER.warnf("Email integration %s: the reply to inbound mail %s could not be rebuilt in %d sweeps; the mail is closed "
                        + "without it", sanitize(row.integrationId()), row.id(), failures);
            }
            String outcome = switch (state) {
                case ERROR, EXECUTION_INTERRUPTED -> "failed";
                case AWAITING_HUMAN -> "awaiting_human";
                default -> "done";
            };
            String closingNote = recoveredNote(row, state, snapshot, outcome);
            if (ledger.transition(row.id(), State.TURN_SUBMITTED, State.DONE, null, null, closingNote, false, now)) {
                resolved++;
                metrics.stranded(outcome);
                if (snapshot != null && isAwaitingHumanNote(closingNote)) {
                    clearIfAnsweredMeanwhile(row, snapshot, now);
                }
            }
        }
        // After the submitted rows: a node that died between recording a hold and
        // closing its row left it TURN_SUBMITTED, and the loop above closes it first.
        resolved += settleHeldStarts(now);
        resolved += settleReviews(now);
        return resolved;
    }

    /**
     * Looks at a review again after {@code stranded-after}, without rewriting what
     * the row says: read afresh, so an approval that queued the reply and cleared
     * the {@code awaiting_human} note while this sweep held an older snapshot is
     * not undone (the note is what makes a mail an answered contact), and a row no
     * longer waiting is left alone.
     */
    private void postponeReview(LedgerEntry row, Instant now) {
        LedgerEntry fresh = ledger.findById(row.id()).orElse(null);
        if (fresh == null || fresh.state() != State.DONE || !EmailApprovalNotes.AWAITING_REVIEW.equals(fresh.approvalState())) {
            return;
        }
        ledger.transition(fresh.id(), fresh.state(), fresh.state(), null, now.plus(strandedAfter), fresh.lastError(), false, now);
    }

    /**
     * Mails whose reply waited for review
     * ({@link EmailApprovalNotes#AWAITING_REVIEW}, email plan v3 §8.2) and whose
     * review is no longer pending: the resume observer sends an approved reply when
     * the decision is made, but not when its node died or the event never came.
     * Those are settled here from what the conversation shows
     * ({@link EmailReplySender#settleReview}) — the approved reply goes once, under
     * the mail step's reply key; one still waiting is looked at again after
     * {@code stranded-after}.
     */
    int settleReviews(Instant now) {
        if (replies == null) {
            return 0;
        }
        int settled = 0;
        for (LedgerEntry row : ledger.findByApprovalState(EmailApprovalNotes.AWAITING_REVIEW, now, BATCH)) {
            if (row.state() == State.REFUSED) {
                // Closed for good (a stranded turn whose conversation was deleted): no
                // reply can follow, and the row must not stay due ahead of live reviews.
                ledger.transitionApproval(row.id(), EmailApprovalNotes.AWAITING_REVIEW, EmailApprovalNotes.REVIEW_SETTLED, null, now);
                continue;
            }
            if (row.state() != State.DONE) {
                // Still submitted: the stranded-turn resolution closes it first.
                continue;
            }
            try {
                ConversationState state;
                try {
                    state = row.conversationId() == null ? null : conversationService.getConversationState(row.conversationId());
                } catch (IConversationService.ConversationNotFoundException e) {
                    state = null;
                }
                if (state == ConversationState.IN_PROGRESS) {
                    postponeReview(row, now);
                    continue;
                }
                SimpleConversationMemorySnapshot snapshot = state == null ? null : readFull(row.conversationId());
                if (snapshot == null) {
                    // The conversation is gone: nothing can be sent any more, and the row
                    // keeps its note (no contact).
                    if (ledger.transitionApproval(row.id(), EmailApprovalNotes.AWAITING_REVIEW, EmailApprovalNotes.REVIEW_SETTLED, null, now)) {
                        settled++;
                        metrics.stranded("review_gone");
                    }
                    continue;
                }
                if (replies.settleReview(row, snapshot, now)) {
                    settled++;
                    metrics.stranded("review_settled");
                    LOGGER.infof("Email integration %s: the reply review of mail %s was settled by the sweep", sanitize(row.integrationId()),
                            row.id());
                } else {
                    postponeReview(row, now);
                }
            } catch (RuntimeException e) {
                // Postponed like a review that still waits, so a row that fails on every
                // attempt does not sort first again and fill the batch, starving the
                // reviews behind it. The write has its own try: a store that is down
                // leaves the row due, and the next sweep tries again.
                try {
                    postponeReview(row, now);
                } catch (RuntimeException postponeFailed) {
                    LOGGER.debugf("The reply review of mail %s could not be postponed either: %s", row.id(), postponeFailed.getMessage());
                }
                LOGGER.debugf("The reply review of mail %s could not be settled yet: %s", row.id(), e.getMessage());
            }
        }
        return settled;
    }

    /**
     * Mails the email approval gate held before their conversation started
     * ({@link EmailApprovalNotes#AWAITING_START}) whose pause is no longer pending:
     * the resume observer settles them when the decision is made, but not when its
     * node died, the start ended in an error or the pause was cancelled. Those are
     * settled here from what the conversation shows
     * ({@link EmailReplySender#settleHeldStart}); one still waiting is looked at
     * again after {@code stranded-after}.
     */
    int settleHeldStarts(Instant now) {
        if (replies == null) {
            return 0;
        }
        int settled = 0;
        for (LedgerEntry row : ledger.findByApprovalState(EmailApprovalNotes.AWAITING_START, now, BATCH)) {
            if (row.state() == State.REFUSED) {
                // Ended without its hold being settled (the stranded sweep refused it
                // because its conversation was gone). Settle it, or it fills the
                // bounded batch and every sweep skips it again.
                if (ledger.transitionApproval(row.id(), EmailApprovalNotes.AWAITING_START, EmailApprovalNotes.CONVERSATION_GONE, null, now)) {
                    settled++;
                    metrics.stranded("held_gone");
                }
                continue;
            }
            if (row.state() == State.REFUSED) {
                // Closed for good (a stranded turn whose conversation was deleted): no
                // reply can follow, and the row must not stay due ahead of live reviews.
                ledger.transitionApproval(row.id(), EmailApprovalNotes.AWAITING_REVIEW, EmailApprovalNotes.REVIEW_SETTLED, null, now);
                continue;
            }
            if (row.state() != State.DONE) {
                // Still submitted: the stranded-turn resolution closes it first.
                continue;
            }
            try {
                ConversationState state;
                try {
                    state = row.conversationId() == null ? null : conversationService.getConversationState(row.conversationId());
                } catch (IConversationService.ConversationNotFoundException e) {
                    state = null;
                }
                if (state == null) {
                    if (replies.settleHeldStartGone(row, now)) {
                        settled++;
                        metrics.stranded("held_gone");
                    }
                    continue;
                }
                if (state == ConversationState.AWAITING_HUMAN || state == ConversationState.IN_PROGRESS) {
                    ledger.transition(row.id(), row.state(), row.state(), null, now.plus(strandedAfter), row.lastError(), false, now);
                    continue;
                }
                SimpleConversationMemorySnapshot snapshot = readFull(row.conversationId());
                if (snapshot == null) {
                    if (replies.settleHeldStartGone(row, now)) {
                        settled++;
                        metrics.stranded("held_gone");
                    }
                    continue;
                }
                var outcome = replies.settleHeldStart(row, snapshot, null, now);
                if (outcome.outcome() != null) {
                    settled++;
                    metrics.stranded("held_settled");
                    LOGGER.infof("Email integration %s: held mail %s settled by the sweep (%s)", sanitize(row.integrationId()), row.id(),
                            outcome.outcome());
                } else {
                    ledger.transition(row.id(), row.state(), row.state(), null, now.plus(strandedAfter), row.lastError(), false, now);
                }
            } catch (RuntimeException e) {
                // The store could not answer: try again next sweep.
                LOGGER.debugf("Held mail %s could not be settled yet: %s", row.id(), e.getMessage());
            }
        }
        // Approvals a node recorded and did not hand back to the poll.
        for (LedgerEntry row : ledger.findByApprovalState(EmailApprovalNotes.START_REOPENING, now, BATCH)) {
            try {
                if (replies.completeApprovedStart(row.id(), now)) {
                    settled++;
                    metrics.stranded("held_reopened");
                }
            } catch (RuntimeException e) {
                LOGGER.debugf("Approved mail %s could not be reopened yet: %s", row.id(), e.getMessage());
            }
        }
        return settled;
    }

    /**
     * Conversation mode: the reply (or pause notice) the dead node did not queue.
     *
     * @return false when it could not be rebuilt (and may be tried again); true
     *         when it exists now or none is due
     */
    private boolean rebuildReply(LedgerEntry row, SimpleConversationMemorySnapshot snapshot, Instant now) {
        if (replies == null) {
            return true;
        }
        try {
            Optional<EmailIntegration> integration = directory.find(row.integrationId());
            if (integration.isPresent() && integration.get().settings().replies()
                    && replies.ensureFor(integration.get().settings(), row, snapshot, now)) {
                metrics.stranded("reply_rebuilt");
                LOGGER.infof("Email integration %s: rebuilt the reply to inbound mail %s from conversation %s", sanitize(row.integrationId()),
                        row.id(), sanitize(row.conversationId()));
            }
        } catch (RuntimeException e) {
            LOGGER.warnf("Email integration %s: the reply to inbound mail %s could not be rebuilt: %s", sanitize(row.integrationId()), row.id(),
                    e.getMessage());
            return false;
        }
        return true;
    }

    /**
     * The note a paused mail's row is closed with, as the processor or the sweep
     * writes it.
     */
    private static boolean isAwaitingHumanNote(String note) {
        return EmailInboundProcessor.AWAITING_HUMAN.equals(note) || "recovered:awaiting_human".equals(note);
    }

    /**
     * A paused mail's row was just closed {@code awaiting_human}. An approval that
     * landed after the sweep read the conversation, but before the row closed,
     * found no closed row whose note it could clear and queued its reply: this
     * second look (the post-close check of the turn's own completion,
     * {@code EmailInboundProcessor#clearIfAnsweredMeanwhile}) clears the note when
     * the reply row exists, so the answered mail still counts as a contact for
     * {@code firstContact}.
     */
    private void clearIfAnsweredMeanwhile(LedgerEntry row, SimpleConversationMemorySnapshot snapshot, Instant now) {
        if (replies == null) {
            return;
        }
        try {
            if (replies.answered(row, row.conversationId(), snapshot)) {
                ledger.transition(row.id(), State.DONE, State.DONE, null, null, null, false, now);
            }
        } catch (RuntimeException e) {
            LOGGER.debugf("Email integration %s: mail %s: whether its reply was queued meanwhile is unknown: %s", sanitize(row.integrationId()),
                    row.id(), e.getMessage());
        }
    }

    /**
     * The note a stranded turn's row is closed with. In conversation mode it is the
     * note the turn's own callback would have written
     * ({@link EmailInboundProcessor#completionNote}), so {@code firstContact} reads
     * a recovered turn as it reads any other: a failed turn, a paused one whose
     * reply is not on its way and one that ran without a reply are no contact, and
     * the paused one's {@code awaiting_human} is the note an approved reply clears.
     * Only a turn whose reply is pending or sent keeps {@code recovered:done}. In
     * trigger mode, where a turn that ran is a contact,
     * {@code recovered:<outcome>}. When the mode cannot be read it is taken to be
     * conversation mode: the reply then has to be found to count.
     */
    private String recoveredNote(LedgerEntry row, ConversationState state, SimpleConversationMemorySnapshot snapshot, String outcome) {
        boolean conversationMode;
        try {
            conversationMode = replies != null && directory.find(row.integrationId()).map(i -> i.settings().replies()).orElse(false);
        } catch (RuntimeException e) {
            conversationMode = true;
        }
        if (!conversationMode) {
            return "recovered:" + outcome;
        }
        boolean answered;
        try {
            answered = snapshot != null && replies != null && replies.answered(row, row.conversationId(), snapshot);
        } catch (RuntimeException e) {
            answered = false;
        }
        String note = EmailInboundProcessor.completionNote(false, state, answered, true);
        return note == null ? "recovered:" + outcome : note;
    }

    /** How many sweeps failed to rebuild the reply of {@code row} so far. */
    static int rebuildFailures(LedgerEntry row) {
        String note = row.lastError();
        if (note == null || !note.startsWith(REBUILD_FAILED)) {
            return 0;
        }
        try {
            return Math.max(0, Integer.parseInt(note.substring(REBUILD_FAILED.length())));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * The detailed conversation, or null when it is gone.
     *
     * @throws IllegalStateException
     *             when the store cannot be read
     */
    private SimpleConversationMemorySnapshot readFull(String conversationId) {
        try {
            return conversationService.readConversation(conversationId, true, false, List.of());
        } catch (ResourceNotFoundException e) {
            return null;
        } catch (ResourceStoreException e) {
            throw new IllegalStateException("Could not read conversation " + conversationId, e);
        }
    }

    private void notifyOwners(LedgerEntry row, EmailOwnerNotifier.Reason reason, Instant now) {
        try {
            notifyOwners(row, directory.find(row.integrationId()), reason, now);
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not send the owners the %s notice: %s", reason.id(), e.getMessage());
        }
    }

    private void notifyOwners(LedgerEntry row, Optional<EmailIntegration> integration, EmailOwnerNotifier.Reason reason, Instant now) {
        try {
            ownerNotifier.notifyOnce(row.integrationId(), integration.map(i -> i.configuration().getName()).orElse(null),
                    integration.map(EmailIntegrationDirectory.EmailIntegration::settings).orElse(null), reason, now);
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not send the owners the %s notice: %s", reason.id(), e.getMessage());
        }
    }

    /**
     * Creates the poll schedule of every email integration that lacks one.
     */
    int ensureSchedules(List<EmailIntegration> integrations) {
        int created = 0;
        for (EmailIntegration integration : integrations) {
            EmailChannelSettings settings = integration.settings();
            if (settings.mode() == null
                    || !EmailChannelSettings.validate(integration.configuration()).isEmpty()) {
                continue;
            }
            try {
                if (scheduler.ensure(integration.id(), settings)) {
                    created++;
                    LOGGER.infof("Email integration %s had no poll schedule; created one", sanitize(integration.id()));
                }
            } catch (Exception e) {
                LOGGER.warnf("Email integration %s: its poll schedule could not be checked: %s", sanitize(integration.id()), e.getMessage());
            }
        }
        return created;
    }
}
