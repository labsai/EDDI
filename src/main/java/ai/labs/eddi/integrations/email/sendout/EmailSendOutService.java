/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.sendout;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.configs.channels.model.EmailChannelSettings;
import ai.labs.eddi.configs.channels.model.EmailSendOut;
import ai.labs.eddi.engine.mail.AddressNormalizer;
import ai.labs.eddi.engine.mail.MailAddress;
import ai.labs.eddi.engine.mail.MailSendException;
import ai.labs.eddi.engine.mail.MessageIds;
import ai.labs.eddi.engine.mail.OutboundMail;
import ai.labs.eddi.engine.mail.PlainTextMailRenderer;
import ai.labs.eddi.engine.security.SendOutGrant;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.integrations.email.EmailIntegrationDirectory;
import ai.labs.eddi.integrations.email.EmailSenderRoleResolver;
import ai.labs.eddi.integrations.email.SenderPatterns;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.Direction;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.Kind;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.LedgerEntry;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.State;
import ai.labs.eddi.integrations.email.ledger.IEmailSuppressionStore;
import ai.labs.eddi.integrations.email.transport.MailTransport;
import ai.labs.eddi.integrations.email.transport.MailTransports;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Sends a send-out agent's mail to a third party (email plan v3 §10.3). Every
 * check runs in code, in this order, both when the call is screened (before any
 * approval is asked for) and again when it runs: the integration still allows
 * send-out → the recipient is one bare address → it matches
 * {@code outboundRecipients} → it is not suppressed → the integration's daily
 * cap is not spent → the approval the send needs.
 * <p>
 * The model never adds a copy: the one exception to {@code outboundRecipients}
 * is the requester (the authenticated sender who asked), whom the engine copies
 * when {@code copyRequester} is on. The mail leaves from the integration's own
 * address, through its own transport (SMTP or Graph), as one {@code SENDOUT}
 * ledger row that names the requester — and no conversation, so an answer can
 * never be correlated into the requester's conversation (§10.4).
 */
@ApplicationScoped
public class EmailSendOutService {

    private static final Logger LOGGER = Logger.getLogger(EmailSendOutService.class);

    /** The thread key every send-out row carries: the daily cap counts it. */
    public static final String THREAD_KEY = "sendout";

    static final int MAX_SUBJECT_CHARS = 200;
    /**
     * The longest body, in UTF-8 bytes: the approver's preview shows at most this
     * much, and a person must never approve text they cannot see.
     */
    static final int MAX_BODY_BYTES = PendingToolCallBatch.PREVIEW_BODY_MAX_BYTES;
    /** The ledger note of a send refused because the day's cap was reached. */
    static final String DAILY_CAP = "sendout:daily_cap";
    /**
     * Starts the ledger note of a failed send the mail server may still have
     * accepted ({@link MailSendException#mayHaveBeenDelivered()}).
     */
    static final String OUTCOME_UNKNOWN = "OUTCOME_UNKNOWN";

    /** Whether {@code row} is a failed send the recipient may still have got. */
    public static boolean outcomeUnknown(LedgerEntry row) {
        return row.state() == State.FAILED && row.lastError() != null && row.lastError().startsWith(OUTCOME_UNKNOWN);
    }

    /**
     * The {@code lastError} of a send dropped because another run of its mail sent.
     */
    static final String OTHER_RUN = "sendout:other_run";

    /** The {@code lastError}s of a send dropped right before its submission. */
    static final String RECIPIENT_STOPPED = "sendout:recipient_stopped";
    static final String RECIPIENT_BOUNCED = "sendout:recipient_bounced";
    static final String STOP_UNREADABLE = "sendout:stop_unreadable";

    /** Bidirectional format characters: shown escaped, never sent, in a subject. */
    private static final Pattern BIDI = Pattern.compile("[\\u202A-\\u202E\\u2066-\\u2069\\u200E\\u200F]");

    /** What a call needs. */
    public enum Need {
        /** Refused: nothing is sent and nobody is asked. */
        REFUSED,
        /** A person must approve this exact recipient, subject and body. */
        APPROVAL,
        /**
         * Sent without an approval of its own (an internal address under {@code never}
         * or a known one under {@code new}).
         */
        DIRECT
    }

    /**
     * The outcome of the checks.
     *
     * @param refusal
     *            why it is refused (naming the rule, never a value), or null
     * @param hash
     *            SHA-256 over (recipient, subject, body) — what an approval binds
     * @param copyRequester
     *            the requester gets a copy (never when they are the recipient)
     * @param repeated
     *            an earlier run of the same inbound mail already attempted a mail
     *            to this recipient: a person decides, whatever
     *            {@code approveInternal} says
     */
    public record Decision(Need need, String refusal, String recipient, String subject, String body, String hash, boolean internal,
            boolean copyRequester, boolean repeated) {

        static Decision refused(String why) {
            return new Decision(Need.REFUSED, why, null, null, null, null, false, false, false);
        }

        Decision withoutCopy() {
            return new Decision(need, refusal, recipient, subject, body, hash, internal, false, repeated);
        }
    }

    /** How often a run looks whether the other one gave up. */
    private static final int RACE_CHECKS = 20;

    /** The wait between two looks; tests replace it. */
    interface RacePause {
        void pause() throws InterruptedException;
    }

    RacePause racePause = () -> Thread.sleep(100);

    /** How often, and how long, a stop that cannot be read is read again. */
    private static final int STOP_READS = 4;
    private static final Duration STOP_READ_TIME = Duration.ofSeconds(10);

    RacePause stopPause = () -> Thread.sleep(1_000);

    /** How often a call whose recipient's stop was not readable is tried. */
    private static final int MAX_UNREADABLE = 3;

    /** The parsed arguments of one call. */
    record Request(String recipient, String subject, String body) {
    }

    private final EmailIntegrationDirectory directory;
    private final IEmailMessageLedger ledger;
    private final IEmailSuppressionStore suppressions;
    private final MailTransport transport;
    private final Duration retention;
    private final Clock clock;
    private final ObjectMapper mapper = new ObjectMapper();

    @Inject
    public EmailSendOutService(EmailIntegrationDirectory directory, IEmailMessageLedger ledger, IEmailSuppressionStore suppressions,
            MailTransports transports, @ConfigProperty(name = "eddi.email.ledger-retention", defaultValue = "30d") Duration retention) {
        this(directory, ledger, suppressions, transports.routing(), retention, Clock.systemUTC());
    }

    /** For tests: any transport and clock. */
    public EmailSendOutService(EmailIntegrationDirectory directory, IEmailMessageLedger ledger, IEmailSuppressionStore suppressions,
            MailTransport transport, Duration retention, Clock clock) {
        this.directory = directory;
        this.ledger = ledger;
        this.suppressions = suppressions;
        this.transport = transport;
        this.retention = retention;
        this.clock = clock;
    }

    /**
     * Runs every check on {@code arguments} (the tool call's JSON) under
     * {@code grant}, for the agent {@code agentId} whose turn calls the tool. Never
     * throws.
     */
    public Decision check(SendOutGrant.Grant grant, String agentId, String arguments) {
        if (grant == null) {
            return Decision.refused("sendMail is not available in this conversation.");
        }
        if (agentId == null || !agentId.equals(grant.agentId())) {
            return Decision.refused("sendMail is not available to this agent; nothing was sent.");
        }
        Optional<EmailIntegrationDirectory.EmailIntegration> found;
        try {
            found = directory.find(grant.integrationId());
        } catch (RuntimeException e) {
            return Decision.refused("The email integration could not be read; nothing was sent. Try again later.");
        }
        if (found.isEmpty()) {
            return Decision.refused("The email integration this mail came in on no longer exists; nothing was sent.");
        }
        EmailSendOut.Effective settings = EmailSendOut.of(found.get().configuration().getEmailControl());
        if (!settings.enabled()) {
            return Decision.refused("Send-out is switched off for this email integration; nothing was sent.");
        }
        // Again now, not only when the mail arrived: the agent must still be a send-out
        // target of the integration, and the requester's role must still allow it.
        ChannelIntegrationConfiguration configuration = found.get().configuration();
        boolean sendOutAgent = configuration.getTargets() != null && configuration.getTargets().stream()
                .anyMatch(t -> t != null && t.getType() == ChannelTarget.TargetType.AGENT && t.sendsOut() && agentId.equals(t.getTargetId()));
        if (!sendOutAgent) {
            return Decision.refused("This agent is no longer a send-out target of the email integration; nothing was sent.");
        }
        if (!EmailSenderRoleResolver.resolve(configuration.getEmailControl(), grant.requester(), true,
                found.get().settings().maxTurnsPerSenderPerDay()).sendOut()) {
            return Decision.refused("The requester's role no longer allows send-out; nothing was sent.");
        }
        Request request;
        try {
            request = parse(arguments);
        } catch (IllegalArgumentException e) {
            return Decision.refused(e.getMessage());
        }
        if (!SenderPatterns.matchesAny(request.recipient(), settings.outboundRecipients())) {
            return Decision.refused("The recipient is not on this integration's list of outbound recipients; nothing was sent and "
                    + "nobody was asked. Only an administrator can add an address to that list.");
        }
        boolean repeated;
        try {
            Stop stop = stopOf(grant.integrationId(), request.recipient());
            if (stop == Stop.BY_HAND) {
                return Decision.refused("Mail from this integration to the recipient was stopped by hand; nothing was sent and nobody was "
                        + "asked. " + whereToLift(grant.integrationId()));
            }
            if (stop == Stop.BOUNCED) {
                return Decision.refused("The recipient is on this integration's suppression list (an earlier mail bounced); nothing was "
                        + "sent.");
            }
            if (ledger.countByThreadSince(grant.integrationId(), THREAD_KEY, Kind.SENDOUT, startOfUtcDay(clock.instant())) >= settings
                    .maxPerDay()) {
                return Decision.refused("This integration's send-out limit for today (" + settings.maxPerDay() + ") is reached; nothing "
                        + "was sent.");
            }
            repeated = sentByOtherRun(grant, request.recipient());
        } catch (RuntimeException e) {
            return Decision.refused("The send-out limits could not be checked; nothing was sent. Try again later.");
        }
        // Asked apart: a stop that cannot be read leaves out the copy, not the mail.
        boolean copy = settings.copyRequester() && !grant.requester().equals(request.recipient())
                && copyRefusal(grant, request.recipient(), settings, false) == null;
        boolean internal = EmailSendOut.isInternal(settings.internalDomains(), request.recipient());
        Need need = Need.APPROVAL;
        if (internal && !repeated) {
            if (EmailSendOut.APPROVE_NEVER.equals(settings.approveInternal())) {
                need = Need.DIRECT;
            } else if (EmailSendOut.APPROVE_NEW.equals(settings.approveInternal())) {
                need = knownRecipient(grant.integrationId(), request.recipient()) ? Need.DIRECT : Need.APPROVAL;
            }
        }
        return new Decision(need, null, request.recipient(), request.subject(), request.body(), hash(request), internal,
                copy, repeated);
    }

    /** Whether, and why, no mail goes from an integration to an address. */
    private enum Stop {
        NONE, BOUNCED, BY_HAND
    }

    private Stop stopOf(String integrationId, String address) {
        long start = System.nanoTime();
        for (int reads = 1;; reads++) {
            try {
                return readStop(integrationId, address);
            } catch (RuntimeException e) {
                if (reads >= STOP_READS || System.nanoTime() - start > STOP_READ_TIME.toNanos()) {
                    throw e;
                }
            }
            try {
                stopPause.pause();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while a stop was read", e);
            }
        }
    }

    private Stop readStop(String integrationId, String address) {
        if (!suppressions.isSuppressed(integrationId, address)) {
            return Stop.NONE;
        }
        return suppressions.findByAddress(address).stream()
                .anyMatch(entry -> integrationId.equals(entry.integrationId()) && IEmailSuppressionStore.REASON_MANUAL.equals(entry.reason()))
                        ? Stop.BY_HAND
                        : Stop.BOUNCED;
    }

    /** The ledger note why {@code recipient} gets no mail now, or null. */
    private String recipientStopped(String integrationId, String recipient) {
        try {
            return switch (stopOf(integrationId, recipient)) {
                case NONE -> null;
                case BOUNCED -> RECIPIENT_BOUNCED;
                case BY_HAND -> RECIPIENT_STOPPED;
            };
        } catch (RuntimeException e) {
            return STOP_UNREADABLE;
        }
    }

    private static String whereToLift(String integrationId) {
        return "Somebody with edit access to the integration can lift that: POST /channelstore/channels/" + integrationId
                + "/email-suppressions/clear with the address in the body.";
    }

    /**
     * Why the requester gets no copy of a mail that is sent now, or null when
     * nothing stands against one. Asked again at the send: what was checked, and
     * shown to an approver, may have changed since.
     */
    private String copyRefusal(SendOutGrant.Grant grant, String recipient, EmailSendOut.Effective sendOut, boolean copyShown) {
        if (!sendOut.copyRequester()) {
            return copyShown ? "copies to the requester have been switched off since." : null;
        }
        if (grant.requester().equals(recipient)) {
            return null;
        }
        try {
            return switch (stopOf(grant.integrationId(), grant.requester())) {
                case NONE -> null;
                case BOUNCED -> "the requester is on this integration's suppression list (an earlier mail bounced).";
                case BY_HAND -> "mail from this integration to the requester was stopped by hand. " + whereToLift(grant.integrationId());
            };
        } catch (RuntimeException e) {
            return "whether mail to the requester is stopped could not be checked.";
        }
    }

    /**
     * Whether the inbound mail ran before (its node died before the turn was
     * stored) and that run already attempted a mail to {@code recipient}.
     */
    private boolean sentByOtherRun(SendOutGrant.Grant grant, String recipient) {
        return !otherRuns(grant, recipient).isEmpty();
    }

    private Set<String> otherRuns(SendOutGrant.Grant grant, String recipient) {
        return grant.mailRowId() == null || grant.run() == null
                ? Set.of()
                : ledger.sendOutRunsOtherThan(grant.integrationId(), grant.mailRowId(), grant.run(), recipient);
    }

    /**
     * Whether this run, whose reservation is already written, may send although
     * nobody approved a repeat: only when no other run holds a reservation or an
     * attempt for {@code recipient}.
     * <p>
     * That alone keeps two runs from both sending: each writes its row before it
     * looks, and a run that goes on to submit never becomes {@code SUPPRESSED}, so
     * the one that looks last sees it. The order of the run ids decides only who
     * gives up at once and who waits a moment for the other to give up, so that two
     * runs that see each other do not both give up. A run that waited in vain gives
     * up too.
     */
    private boolean mayStillSend(SendOutGrant.Grant grant, String recipient) {
        for (int check = 0; check < RACE_CHECKS; check++) {
            Set<String> others = otherRuns(grant, recipient);
            if (others.isEmpty()) {
                return true;
            }
            if (others.stream().anyMatch(other -> other.compareTo(grant.run()) < 0)) {
                return false;
            }
            try {
                racePause.pause();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    private boolean knownRecipient(String integrationId, String recipient) {
        try {
            return ledger.hasSentOut(integrationId, recipient);
        } catch (RuntimeException e) {
            // Unknown is new: it needs an approval.
            return false;
        }
    }

    /**
     * The recipient {@code arguments} name, normalised, or null when they name none
     * that could be sent to.
     */
    String recipientOf(String arguments) {
        try {
            return parse(arguments).recipient();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * The hash an approval of {@code arguments} binds to, or null when they cannot
     * be read.
     */
    String hashOf(String arguments) {
        try {
            return hash(parse(arguments));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * Sends a checked mail. At most once per call: a second attempt for the same
     * (conversation, call) answers with the first one's outcome.
     *
     * @return the tool result (JSON)
     */
    public String send(SendOutGrant.Grant grant, String agentId, String conversationId, String callId, Decision decision) {
        return send(grant, agentId, conversationId, callId, decision, false, false);
    }

    /**
     * As {@link #send(SendOutGrant.Grant, String, String, String, Decision)};
     * {@code approvedRepeat} when a person approved the call knowing that another
     * run of the inbound mail may have mailed the recipient. What that run did
     * under the same call id then does not stop this send. The approval is stored
     * with the paused call, so every attempt of the call is keyed alike and it
     * sends at most once. {@code copyShown} when that person was shown a copy to
     * the requester: the result then says if none is sent.
     */
    String send(SendOutGrant.Grant grant, String agentId, String conversationId, String callId, Decision decision, boolean approvedRepeat,
                boolean copyShown) {
        Optional<EmailIntegrationDirectory.EmailIntegration> found = directory.find(grant.integrationId());
        if (found.isEmpty()) {
            return result("REFUSED", "The email integration no longer exists; nothing was sent.");
        }
        EmailChannelSettings settings = found.get().settings();
        EmailSendOut.Effective sendOut = EmailSendOut.of(found.get().configuration().getEmailControl());
        // At most once per (conversation, call, mail): providers repeat call ids, so
        // the id alone would answer a different approved mail with "already sent".
        boolean ownKey = approvedRepeat && grant.mailRowId() != null && grant.run() != null;
        String source = IEmailMessageLedger.sendOutSource(agentId, grant.mailRowId(), grant.run());
        String callName = conversationId + "\n" + callId;
        Optional<LedgerEntry> earlier = Optional.empty();
        if (ownKey) {
            // The other run's row does not count. One of this run, or one that names no
            // run (written by an older release), does.
            earlier = attemptOf(callName, decision).earlier()
                    .filter(row -> source.equals(row.sourceRef()) || row.sourceRef() == null
                            || !row.sourceRef().contains(IEmailMessageLedger.sendOutMail(grant.mailRowId())));
            callName += "\nrun=" + grant.run();
        }
        String call = digest(callName);
        Attempt attempt = attemptOf(callName, decision);
        String key = attempt.key();
        if (earlier.isEmpty()) {
            earlier = attempt.earlier();
        }
        if (earlier.isPresent()) {
            return switch (earlier.get().state()) {
                case SENT -> result("SENT", "This mail was already sent.");
                // In flight, or its worker died: the mail server may have it.
                case PENDING -> result("UNKNOWN", "This mail was already attempted and its outcome is not recorded: it may have been sent. "
                        + "It is not sent again.");
                default -> outcomeUnknown(earlier.get())
                        ? result("UNKNOWN", "This mail was already attempted and the connection to the mail server failed: it may have been sent. "
                                + "It is not sent again.")
                        : result("NOT_SENT", "This mail was already attempted and not sent (" + earlier.get().state() + ").");
            };
        }
        // An erasure strips the row's key to the call alone, so what the call sent
        // can no longer be compared: it is not sent again.
        if (ledger.hasErasedSendOut(grant.integrationId(), call)) {
            return result("ALREADY_HANDLED", "This call was already handled and its record has since been erased. It is not sent again.");
        }
        Instant now = clock.instant();
        String messageId = MessageIds.generate(IEmailSuppressionStore.domainOf(settings.address()));
        // The decision says what may be copied; a copy switched off since is not sent.
        String copyRefusal = copyRefusal(grant, decision.recipient(), sendOut, copyShown);
        String copy = (decision.copyRequester() || copyShown) && sendOut.copyRequester() && copyRefusal == null ? grant.requester() : null;
        PlainTextMailRenderer.RenderedMail mail;
        try {
            mail = render(settings, decision, copy, messageId);
        } catch (IllegalArgumentException | IllegalStateException e) {
            return result("REFUSED", "The mail could not be built: " + e.getMessage());
        }
        LedgerEntry row = new LedgerEntry(UUID.randomUUID().toString(), grant.integrationId(), Kind.SENDOUT, Direction.OUT, mail.messageId(), null,
                source, key, decision.recipient(), State.PENDING, 1,
                now.plus(Duration.ofMinutes(5)),
                UUID.randomUUID().toString(), null, null, now, now, now.plus(retention), THREAD_KEY).withRequester(grant.requester());
        if (!ledger.insertIfAbsent(row)) {
            return result("NOT_SENT", "This mail is already being sent.");
        }
        // The daily cap, reserved: the row is written first and counted with every
        // other pending or sent row of the day, so of two sends racing for the last
        // slot at most one goes out (both may be refused; never both sent).
        if (ledger.countByThreadSince(grant.integrationId(), THREAD_KEY, Kind.SENDOUT, startOfUtcDay(now)) > sendOut.maxPerDay()) {
            complete(grant.integrationId(), row, State.SUPPRESSED, null, DAILY_CAP);
            return result("REFUSED", "This integration's send-out limit for today (" + sendOut.maxPerDay() + ") is reached; nothing was sent.");
        }
        // Asked again now that this run's row is visible: of two runs of one mail that
        // both passed the check at most one sends, unless a person approved the repeat.
        if (!approvedRepeat && !mayStillSend(grant, decision.recipient())) {
            complete(grant.integrationId(), row, State.SUPPRESSED, null, OTHER_RUN);
            return result("NOT_SENT", "Another run of this request is mailing this recipient or already tried to; this mail was not sent.");
        }
        // And the recipient's stop, which may have come in since the check.
        String stopped = recipientStopped(grant.integrationId(), decision.recipient());
        if (stopped != null) {
            try {
                complete(grant.integrationId(), row, State.SUPPRESSED, null, stopped);
            } catch (RuntimeException e) {
                LOGGER.warnf("Email integration %s: send-out %s was not sent, but its ledger row could not be completed: %s",
                        sanitize(grant.integrationId()), row.id(), e.getClass().getSimpleName());
            }
            return result("REFUSED", switch (stopped) {
                case RECIPIENT_STOPPED -> "Mail from this integration to the recipient was stopped by hand; nothing was sent. "
                        + whereToLift(grant.integrationId());
                case RECIPIENT_BOUNCED -> "The recipient is on this integration's suppression list (an earlier mail bounced); nothing was sent.";
                default -> "Whether mail to the recipient is stopped could not be checked; nothing was sent. Try again later.";
            });
        }
        // And the requester's: the mail then goes out without the copy.
        if (copy != null) {
            copyRefusal = copyRefusal(grant, decision.recipient(), sendOut, copyShown);
            if (copyRefusal != null) {
                copy = null;
                mail = render(settings, decision, null, messageId);
            }
        }
        // Graph delivers to every address the headers name, in one submission: the
        // requester's Cc goes out with it, and a second one would deliver both again.
        boolean copyWithSend = copy != null && settings.usesGraph();
        String provider;
        try {
            provider = copyWithSend
                    ? transport.send(grant.integrationId(), settings, mail.mime(), List.of(decision.recipient(), copy))
                    : transport.send(grant.integrationId(), settings, mail.mime(), decision.recipient());
        } catch (MailSendException e) {
            boolean unknown = e.mayHaveBeenDelivered();
            complete(grant.integrationId(), row, State.FAILED, null,
                    (unknown ? OUTCOME_UNKNOWN + ": " : "") + e.getCategory() + ": " + clip(e.getMessage()));
            LOGGER.warnf("Email integration %s: send-out %s failed: %s", sanitize(grant.integrationId()), row.id(), e.getCategory());
            if (unknown) {
                return result("UNKNOWN", "The mail server did not confirm the mail (" + e.getCategory() + "): it may have been sent. "
                        + "It is not sent again.");
            }
            return result("FAILED", "The mail server did not accept the mail (" + e.getCategory() + "); it was not sent.");
        } catch (RuntimeException e) {
            complete(grant.integrationId(), row, State.FAILED, null, OUTCOME_UNKNOWN + ": OTHER: " + e.getClass().getSimpleName());
            LOGGER.warnf("Email integration %s: send-out %s failed unexpectedly: %s", sanitize(grant.integrationId()), row.id(),
                    e.getClass().getSimpleName());
            // Nobody knows how far it got.
            return result("UNKNOWN", "Sending the mail failed unexpectedly: it may have been sent. It is not sent again.");
        }
        recordSent(grant.integrationId(), row, provider);
        LOGGER.infof("Email integration %s: send-out %s sent for conversation %s", sanitize(grant.integrationId()), row.id(),
                sanitize(conversationId));
        boolean copied = copyWithSend;
        if (copy != null && !copyWithSend) {
            // Submitting the mail may have taken a while.
            copyRefusal = copyRefusal(grant, decision.recipient(), sendOut, copyShown);
            copy = copyRefusal == null ? copy : null;
        }
        if (copy != null && !copyWithSend) {
            // The requester's copy: the same message, delivered to the one address the
            // engine adds. Its failure does not undo the send.
            try {
                transport.send(grant.integrationId(), settings, mail.mime(), copy);
                copied = true;
            } catch (MailSendException | RuntimeException e) {
                LOGGER.warnf("Email integration %s: the requester's copy of send-out %s was not delivered", sanitize(grant.integrationId()),
                        row.id());
            }
        }
        return result("SENT", copy == null
                ? copyRefusal == null
                        ? "The mail was sent."
                        : "The mail was sent, but without the requester's copy" + (copyShown ? " that the approver was shown" : "") + ": "
                                + copyRefusal
                : copied ? "The mail was sent; the requester got a copy." : "The mail was sent; the requester's copy could not be delivered.");
    }

    private static PlainTextMailRenderer.RenderedMail render(EmailChannelSettings settings, Decision decision, String copy, String messageId) {
        return PlainTextMailRenderer.render(new OutboundMail(new MailAddress(settings.address(), settings.fromName()),
                List.of(new MailAddress(decision.recipient(), null)), copy == null ? List.of() : List.of(new MailAddress(copy, null)),
                decision.subject(), decision.body(), messageId, null, List.of(), OutboundMail.Kind.AUTO_GENERATED, null));
    }

    /** The row's key, and the row that stands against a send, if there is one. */
    private record Attempt(String key, Optional<LedgerEntry> earlier) {
    }

    /**
     * The attempt a call is at. One dropped because the recipient's stop could not
     * be read never reached the mail server, so it does not stand against another,
     * {@link #MAX_UNREADABLE} times at most.
     */
    private Attempt attemptOf(String callName, Decision decision) {
        String mail = callName + "\n" + decision.hash();
        for (int unreadable = 1;; unreadable++) {
            String key = IEmailMessageLedger.sendOutKey(digest(callName), digest(unreadable == 1 ? mail : mail + "\nattempt=" + unreadable));
            Optional<LedgerEntry> earlier = ledger.findByIdempotencyKey(key);
            if (unreadable >= MAX_UNREADABLE
                    || earlier.filter(row -> row.state() == State.SUPPRESSED && STOP_UNREADABLE.equals(row.lastError())).isEmpty()) {
                return new Attempt(key, earlier);
            }
        }
    }

    /**
     * Writes the SENT state once the mail server accepted the mail. The mail is
     * out, so a ledger failure here is retried once and never reported as a failed
     * send: the caller is told it was sent, and the row stays {@code PENDING}
     * (counted for its day) until retention removes it.
     */
    private void recordSent(String integrationId, LedgerEntry row, String provider) {
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                complete(integrationId, row, State.SENT, provider, null);
                return;
            } catch (RuntimeException e) {
                LOGGER.warnf("Email integration %s: send-out %s was sent but its ledger row could not be completed (attempt %d): %s",
                        sanitize(integrationId), row.id(), attempt, e.getClass().getSimpleName());
            }
        }
    }

    /**
     * Records the outcome on the send's reservation. An erasure may have stripped
     * the row while the send was in flight: the outcome is then recorded without
     * the server's reply or the error text, which can quote an address. A
     * reservation that is gone is logged and left gone — nothing is rewritten, and
     * the mail is never sent again.
     */
    private void complete(String integrationId, LedgerEntry row, State state, String provider, String lastError) {
        if (ledger.complete(row.id(), row.claimToken(), state, provider, lastError, clock.instant())
                || ledger.complete(row.id(), IEmailMessageLedger.ERASED_CLAIM, state, null, IEmailMessageLedger.reasonCategory(lastError),
                        clock.instant())) {
            return;
        }
        LOGGER.warnf("Email integration %s: the reservation of send-out %s is no longer pending; its outcome %s was not recorded",
                sanitize(integrationId), row.id(), state);
    }

    /**
     * The call's arguments: one bare recipient address (no display name, no list),
     * a subject on one line, a body.
     *
     * @throws IllegalArgumentException
     *             naming the rule broken, never the value
     */
    Request parse(String arguments) {
        JsonNode node;
        try {
            node = arguments == null || arguments.isBlank() ? null : mapper.readTree(arguments);
        } catch (Exception e) {
            throw new IllegalArgumentException("The arguments are not valid JSON; nothing was sent.");
        }
        if (node == null || !node.isObject()) {
            throw new IllegalArgumentException("Give recipient, subject and body; nothing was sent.");
        }
        String recipient = text(node, "recipient");
        if (recipient == null) {
            throw new IllegalArgumentException("Give exactly one recipient address; nothing was sent.");
        }
        // One bare address: no display name, no list, no quoted local part.
        // '%' and '!' are old source-routing forms ("a%b@relay", "host!user@relay"): a
        // relay could deliver them to an address the list never named.
        if (recipient.chars().anyMatch(c -> c == '<' || c == '>' || c == ',' || c == ';' || c == '"' || c == '(' || c == ')' || c == '%'
                || c == '!' || Character.isWhitespace(c))) {
            throw new IllegalArgumentException("The recipient must be one plain address such as name@example.com - no name, no list; "
                    + "nothing was sent.");
        }
        String normalised;
        try {
            normalised = AddressNormalizer.normalize(recipient);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("The recipient is not a valid address; nothing was sent.");
        }
        String subject = text(node, "subject");
        if (subject == null) {
            throw new IllegalArgumentException("Give a subject; nothing was sent.");
        }
        // One line: a CR or LF in a subject would be a header injection.
        // And no bidirectional overrides, which make an approver read another subject.
        subject = BIDI.matcher(subject.replaceAll("[\\p{Cntrl}\\u2028\\u2029]+", " ")).replaceAll("").strip();
        if (subject.isEmpty() || subject.length() > MAX_SUBJECT_CHARS) {
            throw new IllegalArgumentException("The subject must be 1-" + MAX_SUBJECT_CHARS + " characters; nothing was sent.");
        }
        String body = text(node, "body");
        // The approver is shown the ESCAPED body (escapeForApprover), and a bidi
        // character
        // grows from 3 bytes to 8 when written out: a body inside the cap as sent can
        // pass
        // it as shown and be clipped, so the cap applies to both forms.
        if (body == null || body.getBytes(StandardCharsets.UTF_8).length > MAX_BODY_BYTES
                || escapeForApprover(body).getBytes(StandardCharsets.UTF_8).length > MAX_BODY_BYTES) {
            throw new IllegalArgumentException("The body must be 1-" + MAX_BODY_BYTES + " bytes (what an approver can see in full); nothing "
                    + "was sent. Shorten it.");
        }
        return new Request(normalised, subject, body);
    }

    /**
     * {@code text} as the approver is shown it: every bidirectional format
     * character written out ({@code <U+202E>}), so what is read is what is sent.
     */
    static String escapeForApprover(String text) {
        if (text == null) {
            return null;
        }
        return BIDI.matcher(text).replaceAll(match -> String.format("<U+%04X>", (int) match.group().charAt(0)));
    }

    static String hash(Request request) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(request.recipient().getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            digest.update(request.subject().getBytes(StandardCharsets.UTF_8));
            digest.update((byte) 0);
            digest.update(request.body().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual()) {
            return null;
        }
        String text = value.asText();
        return text.isBlank() ? null : text;
    }

    static Instant startOfUtcDay(Instant now) {
        return now.atOffset(ZoneOffset.UTC).truncatedTo(ChronoUnit.DAYS).toInstant();
    }

    String result(String status, String message) {
        try {
            return mapper.writeValueAsString(Map.of("status", status, "message", message));
        } catch (Exception e) {
            return "{\"status\":\"" + status + "\"}";
        }
    }

    private static String clip(String value) {
        if (value == null) {
            return "";
        }
        return value.length() > 200 ? value.substring(0, 200) : value;
    }
}
