/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.reply;

import ai.labs.eddi.configs.channels.model.EmailChannelSettings;
import ai.labs.eddi.configs.channels.model.EmailControl;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.hitl.model.ToolApprovalsConfig;
import ai.labs.eddi.datastore.IResourceStore.ResourceNotFoundException;
import ai.labs.eddi.datastore.IResourceStore.ResourceStoreException;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.gdpr.GdprPseudonymizer;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision.HitlVerdict;
import ai.labs.eddi.engine.mail.AddressNormalizer;
import ai.labs.eddi.engine.mail.DeliveryReport;
import ai.labs.eddi.engine.mail.MailSendException;
import ai.labs.eddi.engine.mail.MessageIds;
import ai.labs.eddi.engine.mail.PlainTextMailRenderer.RenderedMail;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.org.OrgJobs;
import ai.labs.eddi.engine.security.EmailApprovalGate;
import ai.labs.eddi.engine.security.EmailReplyReview;
import ai.labs.eddi.integrations.email.EmailApprovalNotes;
import ai.labs.eddi.integrations.email.EmailIntegrationDirectory;
import ai.labs.eddi.integrations.email.EmailIntegrationDirectory.EmailIntegration;
import ai.labs.eddi.integrations.email.EmailMetrics;
import ai.labs.eddi.integrations.email.EmailOwnerNotifier;
import ai.labs.eddi.integrations.email.EmailThreads;
import ai.labs.eddi.integrations.email.ledger.EmailReviewState;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.Direction;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.Kind;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.LedgerEntry;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.RecipientRole;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.ReplyRecipient;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.State;
import ai.labs.eddi.integrations.email.ledger.IEmailSuppressionStore;
import ai.labs.eddi.integrations.email.ledger.LedgerRetry;
import ai.labs.eddi.integrations.email.transport.MailTransport;
import ai.labs.eddi.integrations.email.transport.MailTransports;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.eclipse.microprofile.context.ManagedExecutor;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Sends conversation-mode replies through the email ledger (email plan §9, §12,
 * §13, §16): the agent's answer to a mail, the in-thread notice when that turn
 * pauses for approval, the continuation after a decision, and a group
 * discussion's synthesis.
 * <p>
 * <b>Exactly once per (conversation, step, kind), cluster-wide.</b> Each reply
 * is a {@link Kind#REPLY} row under an idempotency key derived from those
 * three; only the caller whose insert wins sends, so a completion callback, the
 * stranded sweep and a second observer of the same event produce one mail. The
 * row is inserted already claimed with a lease and the first attempt starts at
 * once on a worker thread; {@link #sweep()} retries due rows with exponential
 * backoff ({@code eddi.email.outbound.retry-backoff}, doubling, capped at an
 * hour) until {@code eddi.email.outbound.max-attempts}. A permanent refusal, or
 * the last failed attempt, ends the row {@code FAILED} and tells the
 * integration's owners once a day
 * ({@link EmailOwnerNotifier.Reason#REPLY_FAILED}). Right before each
 * submission the claim is checked and its lease renewed. A submission whose
 * outcome was never recorded is not repeated: the row ends {@code FAILED}
 * ({@value #UNCONFIRMED}) and the owners hear that it is unknown.
 * <p>
 * <b>No body in the ledger.</b> A retry re-reads the conversation and
 * re-renders the reply from the step it answers, under the Message-ID the row
 * was given. Group replies are the exception that proves the rule: a group
 * discussion keeps no copy of the mail it answered, so their rendered message
 * is held in this node's memory for its retries only — at most
 * {@value #MAX_CACHED_GROUP_REPLIES} of them, each for as long as its row can
 * stay retryable; on another node, after a restart or past that bound such a
 * row ends {@code FAILED} ({@code CONTENT_UNAVAILABLE}).
 * <p>
 * <b>Who it goes to</b> is {@link EmailReplyRecipients}' decision alone, on
 * every attempt. <b>Never</b> to a suppressed address (checked when the row is
 * written and before every attempt), and at most
 * {@code maxRepliesPerThreadPerHour} rows per mail thread per hour (counted
 * from the ledger, cluster-wide). A reply over either limit is recorded
 * {@code SUPPRESSED}, never sent. A suppressed {@code To} suppresses the whole
 * reply; a suppressed {@code Cc} is only left out.
 * <p>
 * <b>Copies</b> ({@code replyAudience: thread}, email v2 plan §9.5): the
 * {@code Cc} recipients {@link EmailReplyAudience} allowed are recorded with
 * the row ({@link ReplyRecipient}) when it is written. A later attempt sends to
 * that set intersected with what the current settings allow — settings may
 * narrow an audience, never widen it — and a {@code Cc} it leaves out is
 * removed from the record, so only someone who was really sent the reply counts
 * as a participant of its thread.
 * <p>
 * <b>Bounces.</b> {@link #applyDeliveryReport} reads a DSN that names a reply
 * this integration sent: a permanent failure for the reply's {@code To} ends
 * the row {@code FAILED} and suppresses the address; for one of its {@code Cc}
 * recipients it suppresses that address only and the row stays {@code SENT}. A
 * DSN is untrusted mail, so it counts only for a Message-ID EDDI minted and
 * only for a block naming one of that reply's own recipients. A permanent
 * failure is acted on only when {@link DeliveryReportProof} accepts the
 * report's sender; otherwise it is only noted on the row
 * ({@code BOUNCE_UNVERIFIED}), and an administrator can act on it with
 * {@link #confirmBounce}. A report never adds a recipient.
 */
@ApplicationScoped
public class EmailReplySender {

    private static final Logger LOGGER = Logger.getLogger(EmailReplySender.class);

    /**
     * An RFC 3463 enhanced status code ({@code class.subject.detail}), the only
     * part of a delivery report's {@code Status} field that is kept.
     */
    private static final Pattern ENHANCED_STATUS = Pattern.compile("([245]\\.\\d{1,3}\\.\\d{1,3})(?![\\d.])");

    /** How long a claim holds a row: covers connect and submission timeouts. */
    static final Duration LEASE = Duration.ofMinutes(5);
    static final int SWEEP_BATCH = 20;
    static final int MAX_CACHED_GROUP_REPLIES = 1000;

    static final String SUPPRESSED_RECIPIENT = "SUPPRESSED: a reply to this address bounced permanently";
    static final String THREAD_BUDGET = "THREAD_BUDGET: maxRepliesPerThreadPerHour reached";
    static final String NOT_CONVERSATION_MODE = "NOT_CONVERSATION_MODE: the integration no longer replies";
    static final String PAUSE_RESOLVED = "PAUSE_RESOLVED: the pause was decided before the notice went out";
    static final String TRANSPORT_CHANGED = "TRANSPORT_CHANGED: the mailbox, the relay or the signing changed after the reply was composed";
    static final String CONTENT_UNAVAILABLE = "CONTENT_UNAVAILABLE: the reply cannot be rebuilt here";
    static final String RECIPIENT_REFUSED = "RECIPIENT_REFUSED: ";
    /**
     * On a row from right before a submission until its outcome is recorded, and
     * for good when none was.
     */
    static final String UNCONFIRMED = "OUTCOME_UNKNOWN: handed to the mail server, no outcome recorded";

    /** The kinds of reply, part of the idempotency key. */
    public enum ReplyKind {
        /** The agent's answer to a mail. */
        REPLY("reply"),
        /** The in-thread notice that the mail's turn waits for approval. */
        PAUSE("pause"),
        /** The continuation after the approval was decided. */
        RESUME("resume"),
        /** A group discussion's synthesis. */
        GROUP("group");

        private final String id;

        ReplyKind(String id) {
            this.id = id;
        }

        public String id() {
            return id;
        }

        static ReplyKind fromId(String id) {
            for (ReplyKind kind : values()) {
                if (kind.id.equals(id)) {
                    return kind;
                }
            }
            return null;
        }
    }

    /** What a reply is built from. */
    record Request(String integrationId, EmailChannelSettings settings, LedgerEntry inbound, String conversationId, String userId,
            Map<String, Object> stepMail, ReplyKind kind, String discriminator, String text) {
        @Override
        public String toString() {
            return "Request[" + kind + ", conversation=" + conversationId + "]";
        }
    }

    /**
     * A reply ready to attempt: the rendered mail, its {@code Cc} recipients, and
     * what it was rendered from (so an attempt that has to leave a {@code Cc} out
     * renders the mail again without it).
     */
    record Prepared(EmailChannelSettings settings, RenderedMail mail, List<String> cc, EmailReplyComposer.Thread thread, String body,
            boolean capped) {
        Prepared {
            cc = cc == null ? List.of() : List.copyOf(cc);
        }

        Prepared(EmailChannelSettings settings, RenderedMail mail) {
            this(settings, mail, List.of(), null, null, false);
        }
    }

    /** The row note of a reply whose copies {@code maxReplyRecipients} dropped. */
    static final String CC_CAPPED = "CC_CAPPED: more than maxReplyRecipients; sent to the sender only";

    private final IEmailMessageLedger ledger;
    private final IEmailSuppressionStore suppressions;
    private final EmailIntegrationDirectory directory;
    private final IConversationService conversationService;
    private final MailTransport transport;
    private final EmailReplyComposer composer;
    private final EmailOwnerNotifier ownerNotifier;
    private final Instance<AuditLedgerService> auditLedger;
    /**
     * The agent store, for the {@code toolApprovals} of a pause persisted without
     * its effective config; field-injected, absent in a sender built by hand.
     */
    @Inject
    Instance<IAgentStore> agentStore;
    private final GdprPseudonymizer pseudonymizer;
    private final EmailMetrics metrics;
    private final Executor executor;
    private final Duration retention;
    private final LedgerRetry retry;
    /**
     * How long a reply held for its S/MIME signature waits before it is given up.
     */
    private final Duration smimeMaxHold;

    /**
     * What this node's group replies were built from, by row id, so a retry can
     * choose the recipient and render the mail again under the current settings (a
     * group conversation keeps no copy of the mail it answered). An entry leaves
     * when its row ends here; one whose row another node's sweep finished ages out
     * once no row could still be retrying, and past the size bound one entry is
     * evicted, never the lot.
     */
    private final Cache<String, Request> groupReplies;

    /** When a send failed, for a provider's Retry-After; replaced by tests. */
    Supplier<Instant> clock = Instant::now;

    @Inject
    public EmailReplySender(IEmailMessageLedger ledger, IEmailSuppressionStore suppressions, EmailIntegrationDirectory directory,
            IConversationService conversationService, MailTransports transports, EmailReplyComposer composer, EmailOwnerNotifier ownerNotifier,
            Instance<AuditLedgerService> auditLedger, GdprPseudonymizer pseudonymizer, MeterRegistry meterRegistry, ManagedExecutor executor,
            @ConfigProperty(name = "eddi.email.ledger-retention", defaultValue = "30d") Duration retention,
            @ConfigProperty(name = "eddi.email.outbound.max-attempts", defaultValue = "6") int maxAttempts,
            @ConfigProperty(name = "eddi.email.outbound.retry-backoff", defaultValue = "1m") Duration retryBackoff,
            @ConfigProperty(name = "eddi.email.smime.max-hold", defaultValue = "72h") Duration smimeMaxHold) {
        this(ledger, suppressions, directory, conversationService, transports.routing(), composer, ownerNotifier, auditLedger, pseudonymizer,
                meterRegistry, (Executor) executor, retention, maxAttempts, retryBackoff, smimeMaxHold);
    }

    /** For tests: as below, with the default {@link #DEFAULT_SMIME_MAX_HOLD}. */
    public EmailReplySender(IEmailMessageLedger ledger, IEmailSuppressionStore suppressions, EmailIntegrationDirectory directory,
            IConversationService conversationService, MailTransport transport, EmailReplyComposer composer, EmailOwnerNotifier ownerNotifier,
            Instance<AuditLedgerService> auditLedger, GdprPseudonymizer pseudonymizer, MeterRegistry meterRegistry, Executor executor,
            Duration retention, int maxAttempts, Duration retryBackoff) {
        this(ledger, suppressions, directory, conversationService, transport, composer, ownerNotifier, auditLedger, pseudonymizer, meterRegistry,
                executor, retention, maxAttempts, retryBackoff, DEFAULT_SMIME_MAX_HOLD);
    }

    /**
     * For tests: any transport, any executor (a direct one runs the attempt
     * inline).
     */
    public EmailReplySender(IEmailMessageLedger ledger, IEmailSuppressionStore suppressions, EmailIntegrationDirectory directory,
            IConversationService conversationService, MailTransport transport, EmailReplyComposer composer, EmailOwnerNotifier ownerNotifier,
            Instance<AuditLedgerService> auditLedger, GdprPseudonymizer pseudonymizer, MeterRegistry meterRegistry, Executor executor,
            Duration retention, int maxAttempts, Duration retryBackoff, Duration smimeMaxHold) {
        this.ledger = ledger;
        this.suppressions = suppressions;
        this.directory = directory;
        this.conversationService = conversationService;
        this.transport = transport;
        this.composer = composer;
        this.ownerNotifier = ownerNotifier;
        this.auditLedger = auditLedger;
        this.pseudonymizer = pseudonymizer;
        this.metrics = new EmailMetrics(meterRegistry);
        this.executor = executor;
        this.retention = retention == null || retention.isZero() || retention.isNegative()
                ? Duration.ofDays(30)
                : retention.compareTo(MIN_RETENTION) < 0 ? MIN_RETENTION : retention;
        this.retry = new LedgerRetry(ledger, maxAttempts, retryBackoff);
        this.smimeMaxHold = saneMaxHold(smimeMaxHold, this.retention);
        // Every attempt can hold its lease and then wait the longest backoff. The
        // direct executor runs eviction on the writing thread, not some time later.
        this.groupReplies = Caffeine.newBuilder().maximumSize(MAX_CACHED_GROUP_REPLIES)
                .expireAfterWrite(groupReplyLifetime(retry.maxAttempts(), this.smimeMaxHold)).executor(Runnable::run).build();
    }

    // --- Entry points --------------------------------------------------------

    /**
     * A conversation-mode turn of {@code inbound} finished. Called from the turn's
     * completion callback before the inbound row moves to {@code DONE}, so a crash
     * after this leaves a reply row the sweep retries, and a crash before it a
     * {@code TURN_SUBMITTED} row the stranded sweep rebuilds the reply for. A turn
     * that paused gets its notice from {@link #onPauseCommitted}; a failed turn, or
     * one with no output, sends nothing.
     *
     * @return the reply row this call wrote, if any
     */
    public Optional<LedgerEntry> onTurnCompleted(String integrationId, EmailChannelSettings settings, LedgerEntry inbound, String conversationId,
                                                 SimpleConversationMemorySnapshot snapshot, Instant now) {
        if (settings == null || !settings.replies() || snapshot == null || conversationId == null) {
            // Trigger mode: nothing, ever.
            return Optional.empty();
        }
        ConversationState state = snapshot.getConversationState();
        if (state == ConversationState.AWAITING_HUMAN) {
            noteReviewWaiting(inbound, snapshot, now);
        }
        if (state == ConversationState.AWAITING_HUMAN || state == ConversationState.ERROR || state == ConversationState.EXECUTION_INTERRUPTED) {
            return Optional.empty();
        }
        var outputs = snapshot.getConversationOutputs();
        int step = EmailReplyThread.mailStep(outputs, inbound.messageId());
        if (step < 0) {
            LOGGER.debugf("Email integration %s: no step of conversation %s carries mail %s; no reply", sanitize(integrationId),
                    sanitize(conversationId), inbound.id());
            return Optional.empty();
        }
        String text = reviewedReplyText(outputs, step);
        if (text == null) {
            LOGGER.debugf("Email integration %s: the reply of conversation %s to mail %s has no approved review; nothing is sent",
                    sanitize(integrationId), sanitize(conversationId), inbound.id());
            return Optional.empty();
        }
        if (text.isBlank()) {
            metrics.reply("no_output");
            return Optional.empty();
        }
        // The settings the mail was polled under may be older than the turn: the
        // review policy and the recipient are decided under the current ones.
        EmailChannelSettings current = currentSettings(integrationId);
        if (current == null || !current.replies()) {
            LOGGER.debugf("Email integration %s no longer replies; the reply of conversation %s to mail %s is not sent", sanitize(integrationId),
                    sanitize(conversationId), inbound.id());
            return Optional.empty();
        }
        Request request = new Request(integrationId, current, inbound, conversationId, snapshot.getUserId(),
                EmailReplyThread.mailOf(outputs.get(step)), ReplyKind.REPLY, Integer.toString(step), text);
        String held = EmailReplyReview.stateOf(outputs.get(step)) == EmailReplyReview.State.NOT_ARMED ? reviewNowRequired(request) : null;
        if (held != null) {
            return hold(request, held, now);
        }
        return enqueue(request, now);
    }

    /**
     * The current settings of integration {@code integrationId}, read now, or null
     * when it is gone or no longer an email integration. A store that cannot be
     * read throws: the caller then leaves the mail to the stranded sweep instead of
     * deciding under settings that may be out of date.
     */
    private EmailChannelSettings currentSettings(String integrationId) {
        return directory.find(integrationId).map(EmailIntegration::settings).orElse(null);
    }

    /**
     * Whether the mail {@code inbound}, whose turn ran in {@code snapshot}, has a
     * reply row on its way to the sender (pending or sent): what makes it an
     * answered contact for {@code firstContact}. A turn with nothing to send, or
     * whose reply was held, refused, suppressed or could not be rendered, has none.
     */
    public boolean answered(LedgerEntry inbound, String conversationId, SimpleConversationMemorySnapshot snapshot) {
        if (inbound == null || snapshot == null || conversationId == null) {
            return false;
        }
        int step = EmailReplyThread.mailStep(snapshot.getConversationOutputs(), inbound.messageId());
        if (step < 0) {
            return false;
        }
        return ledger.findByIdempotencyKey(idempotencyKey(conversationId, inbound.id(), ReplyKind.REPLY, Integer.toString(step)))
                .filter(row -> row.state() == State.PENDING || row.state() == State.SENT).isPresent();
    }

    /**
     * The {@code lastError} prefix of a reply held because it now needs a review.
     */
    static final String REVIEW_REQUIRED = "REVIEW_REQUIRED: ";

    /**
     * Why the reply of a turn that was not armed for review must not go out now, or
     * null: the integration's reply review asks for one under the current settings
     * - {@code always} since the mail arrived, or {@code external} and the
     * recipient (under the current {@code honorReplyTo}) is outside the current
     * {@code internalDomains}. Such a turn is over and cannot be reviewed any more,
     * so its reply is recorded and not sent.
     */
    static String reviewNowRequired(Request request) {
        return reviewNowRequired(request.settings(), request.inbound(), request.stepMail());
    }

    /**
     * As {@link #reviewNowRequired(Request)}, for the mail {@code inbound} whose
     * step carries {@code stepMail}.
     */
    public static String reviewNowRequired(EmailChannelSettings settings, LedgerEntry inbound, Map<String, Object> stepMail) {
        EmailControl.ReplyReview mode = settings.replyReview();
        if (mode == EmailControl.ReplyReview.ALWAYS) {
            return REVIEW_REQUIRED + "always";
        }
        if (mode == EmailControl.ReplyReview.EXTERNAL) {
            String sender = inbound.recipient();
            String recipient = sender == null ? null : EmailReplyRecipients.recipientOf(settings, sender, stepMail);
            if (recipient == null || !settings.isInternal(recipient) || EmailReplyRecipients.threadNamesExternal(settings, stepMail)) {
                return REVIEW_REQUIRED + "external";
            }
        }
        return null;
    }

    /**
     * Records {@code request} as a SUPPRESSED reply row with {@code reason}; sends
     * nothing.
     */
    private Optional<LedgerEntry> hold(Request request, String reason, Instant now) {
        EmailReplyRecipients.Decision decision = EmailReplyRecipients.decide(request.integrationId(), request.settings(), request.inbound(),
                request.stepMail(), request.userId());
        if (!decision.allowed()) {
            return Optional.empty();
        }
        String key = idempotencyKey(request.conversationId(), request.inbound().id(), request.kind(), request.discriminator());
        LedgerEntry suppressed = new LedgerEntry(UUID.randomUUID().toString(), request.integrationId(), Kind.REPLY, Direction.OUT,
                MessageIds.generate(IEmailSuppressionStore.domainOf(request.settings().address())), request.conversationId(),
                sourceRef(request.inbound().id(), request.kind(), request.discriminator()), key, decision.recipient(), State.SUPPRESSED, 0, null,
                null, null, reason, now, now, now.plus(retention));
        if (ledger.insertIfAbsent(suppressed)) {
            metrics.reply("review_required");
            LOGGER.warnf("Email integration %s: the reply of conversation %s is not sent: the current reply review asks for one and its turn "
                    + "was not reviewed (%s)", sanitize(request.integrationId()), sanitize(request.conversationId()), reason);
        }
        return Optional.empty();
    }

    /**
     * The text the reply to the mail of step {@code step} carries, or null when it
     * must not be sent (email plan v3 §8.2): a turn armed for reply review sends
     * only once its review was approved, and only the text that approval recorded
     * ({@link EmailReplyReview#approvedText}) — never what the step's output says
     * now, which a rerun renders again after the decision — and nothing while it
     * waits, after a rejection or an expiry, when it ended undecided, or when the
     * approval recorded no text. A turn that was not armed sends what it wrote.
     */
    static String reviewedReplyText(List<? extends Map<String, Object>> outputs, int step) {
        Map<String, Object> output = outputs.get(step);
        if (EmailApprovalGate.REJECTED_OUTPUT_VALUE.equals(output.get(EmailApprovalGate.REJECTED_OUTPUT_KEY))) {
            // Rejected before the agent ran: the step holds only the target's
            // rejectedReply, which no agent wrote.
            return EmailReplyThread.replyText(outputs, step);
        }
        return switch (EmailReplyReview.stateOf(output)) {
            case NOT_ARMED -> EmailReplyThread.replyText(outputs, step);
            case APPROVED -> EmailReplyReview.approvedText(output);
            case UNDECIDED, PENDING, REJECTED -> null;
        };
    }

    /**
     * A group discussion a conversation-mode mail started has finished: its
     * synthesis is the reply. {@code mail} is the processor's own mail map (a group
     * conversation keeps none).
     */
    public Optional<LedgerEntry> onGroupCompleted(String integrationId, EmailChannelSettings settings, LedgerEntry inbound,
                                                  String groupConversationId,
                                                  String userId, Map<String, Object> mail, String synthesis, Instant now) {
        if (settings == null || !settings.replies() || synthesis == null || synthesis.isBlank() || inbound == null) {
            return Optional.empty();
        }
        EmailChannelSettings effective = settings;
        if (settings.replyReview() == EmailControl.ReplyReview.NEVER) {
            // The discussion can run for a while: decided under the current settings,
            // which a store that cannot be read leaves unknown - then nothing is sent.
            EmailChannelSettings current;
            try {
                current = currentSettings(integrationId);
            } catch (RuntimeException e) {
                // A group reply has no sweep to queue it later: it is lost, never sent
                // under settings that may no longer hold.
                metrics.reply("settings_unreadable");
                LOGGER.warnf("Email integration %s: its settings could not be read; the group reply to mail %s is not sent: %s",
                        sanitize(integrationId), inbound.id(), e.getMessage());
                return Optional.empty();
            }
            if (current == null || !current.replies()) {
                return Optional.empty();
            }
            effective = current;
        }
        if (effective.replyReview() != EmailControl.ReplyReview.NEVER) {
            // Reply review is refused with GROUP targets at save, but a document written
            // another way can still hold both. A group's synthesis has no turn that could
            // wait for review, so rather than go out unreviewed it is not sent.
            ledger.transition(inbound.id(), State.DONE, State.DONE, null, null, EmailApprovalNotes.REPLY_REVIEW_UNSUPPORTED, false, now);
            metrics.reply("review_unsupported");
            LOGGER.warnf("Email integration %s: replyReview is %s but mail %s went to a GROUP target, whose answer cannot wait for review; "
                    + "no reply is sent", sanitize(integrationId), effective.replyReview().json(), inbound.id());
            return Optional.empty();
        }
        return enqueue(new Request(integrationId, effective, inbound, groupConversationId, userId, mail, ReplyKind.GROUP, "synthesis", synthesis),
                now);
    }

    /**
     * A conversation paused for approval. When it is a conversation-mode email
     * conversation and the pause is on a mail's turn, its sender gets the notice in
     * the thread: the agent's output so far and the pause reason — never the tool
     * or its arguments (the same data minimisation as Slack's in-thread notice).
     */
    public Optional<LedgerEntry> onPauseCommitted(String conversationId, String pauseId, Instant now) {
        Optional<Located> located = locate(conversationId);
        if (located.isEmpty() || pauseId == null) {
            return Optional.empty();
        }
        SimpleConversationMemorySnapshot snapshot = readFull(conversationId);
        if (snapshot == null || snapshot.getConversationState() != ConversationState.AWAITING_HUMAN) {
            return Optional.empty();
        }
        // A reply review reached after an earlier pause of the turn was approved: the
        // turn callback has run already, so this is where the mail's row learns that
        // its reply waits (and the stranded sweep can settle a missed decision).
        noteReviewWaiting(located.get().inbound(), snapshot, now);
        return pauseRequest(located.get(), snapshot, pauseId).flatMap(request -> enqueue(request, now));
    }

    /**
     * A paused conversation was decided (or the pause cancelled). Its sender gets
     * what happened, and on approval the continuation. Who decided is never named:
     * approvers are staff, the sender is outside.
     */
    public Optional<LedgerEntry> onResumeCompleted(String conversationId, HitlVerdict verdict, Instant now) {
        return onResumeCompleted(conversationId, verdict, null, now);
    }

    /**
     * As {@link #onResumeCompleted(String, HitlVerdict, Instant)}, with the
     * identity of the pause that was decided
     * ({@code HitlResumeCompletedEvent#pauseId}), or null when the event did not
     * say. It goes into the notice's key, so two decisions of independent pauses
     * that read alike (the neutral "A reviewer approved the pending step.") are two
     * notices, while a second delivery of one decision is still one.
     */
    public Optional<LedgerEntry> onResumeCompleted(String conversationId, HitlVerdict verdict, String pauseId, Instant now) {
        String decisionKey = decisionKey(pauseId);
        // The email approval gate held this mail before its new conversation started
        // (email plan v3 §8.1): settled here in either mode — trigger mode too, which
        // sends nothing but must still hand an approved mail back to the poll.
        Optional<LedgerEntry> held = heldStartOf(conversationId);
        if (held.isPresent()) {
            SimpleConversationMemorySnapshot snapshot = readFull(conversationId);
            return snapshot == null ? Optional.empty() : settleHeldStart(held.get(), snapshot, verdict, now).reply();
        }
        Optional<Located> located = locate(conversationId);
        if (located.isEmpty()) {
            return Optional.empty();
        }
        SimpleConversationMemorySnapshot snapshot = readFull(conversationId);
        if (snapshot == null) {
            return Optional.empty();
        }
        LedgerEntry inbound = located.get().inbound();
        Optional<LedgerEntry> reviewed = onReviewedTurnResumed(located.get(), snapshot, verdict, decisionKey, now);
        if (reviewed != null) {
            return reviewed;
        }
        boolean rejectedBeforeRun = rejectedBeforeRun(snapshot.getConversationOutputs(), inbound.messageId());
        if (rejectedBeforeRun) {
            ledger.transition(inbound.id(), State.DONE, State.DONE, null, null, EmailApprovalNotes.REJECTED, false, now);
        }
        Optional<Request> notice = resumeRequest(located.get(), snapshot, verdict == null ? "NONE" : verdict.name(), decisionKey);
        Optional<LedgerEntry> reply = notice.flatMap(request -> enqueue(request, now));
        if (reply.isPresent() && !rejectedBeforeRun && verdict == HitlVerdict.APPROVED && snapshot.getConversationState() != ConversationState.ERROR
                && (AWAITING_HUMAN_NOTE.equals(inbound.lastError()) || RECOVERED_AWAITING_HUMAN_NOTE.equals(inbound.lastError()))
                // Read off the notice that was queued, not off a second read of the pause,
                // which can succeed where the first failed: the neutral notice answers
                // nothing.
                && !notice.get().text().equals(resumeText(verdict.name(), snapshot.getConversationState(), null))) {
            // The turn ran after all and its answer has a reply row: an answered contact
            // now (firstContact). A refused or throttled reply is none. A mail whose reply
            // was reviewed becomes one only through its own approved REPLY
            // (onReviewedTurnResumed): the neutral notice of a later pause answers nothing.
            ledger.transition(inbound.id(), State.DONE, State.DONE, null, null, null, false, now);
        }
        return reply;
    }

    /**
     * A resume of a mail turn armed for reply review (email plan v3 §8.2), or null
     * for any other turn. Never sends what the agent wrote unless the review
     * approved it:
     * <ul>
     * <li>the review approved — the reply, as a {@link ReplyKind#REPLY} keyed by
     * the mail's step, so a retry or an S/MIME hold re-reads the approved text and
     * the reply goes once;</li>
     * <li>the review rejected or expired — nothing; the mail's row notes
     * {@link EmailApprovalNotes#REPLY_REJECTED};</li>
     * <li>the review waits now (an earlier pause of the turn was approved and the
     * turn reached its review) — nothing;</li>
     * <li>the turn ended without reaching its review (a rejected step, nothing to
     * send) — the notice of the decision without any agent text.</li>
     * </ul>
     * A pause of a later turn of the conversation (one that is not the mail's own,
     * after the review was decided) is not this review's decision: its own decision
     * is mailed by the general path, which for a reviewed mail carries no agent
     * text either.
     */
    private Optional<LedgerEntry> onReviewedTurnResumed(Located located, SimpleConversationMemorySnapshot snapshot, HitlVerdict verdict,
                                                        String decisionKey, Instant now) {
        LedgerEntry inbound = located.inbound();
        var outputs = snapshot.getConversationOutputs();
        int step = EmailReplyThread.mailStep(outputs, inbound.messageId());
        // A mail the email gate rejected before the agent ran is answered with the
        // target's rejectedReply, which no agent wrote: the gate's own path.
        if (step < 0 || rejectedBeforeRun(outputs, inbound.messageId())) {
            return null;
        }
        EmailReplyReview.State review = EmailReplyReview.stateOf(outputs.get(step));
        // A later turn's decision: the review itself was decided before.
        boolean later = decidedAfter(outputs, step);
        switch (review) {
            case NOT_ARMED :
                return null;
            case APPROVED : {
                // Asked again on every resume: the step's REPLY key makes it once, and a
                // reply the observer missed on the review's own resume goes now.
                Optional<LedgerEntry> reply = sendApprovedReview(located, snapshot, step, now);
                markReviewSettled(inbound, now);
                // A later pause's own decision is mailed by the general path whether or not
                // this call recovered the earlier reply: two rows, two keys.
                return later ? null : reply;
            }
            case REJECTED : {
                // Settled only once the note is on the row: a rejection that beat the turn's
                // completion callback (the row is not closed yet) stays recoverable, and the
                // sweep records it when the row is closed.
                if (rejectReview(inbound, now)) {
                    markReviewSettled(inbound, now);
                }
                return later ? null : Optional.empty();
            }
            case PENDING : {
                // An earlier pause of the turn was approved and the turn reached its review.
                noteReviewWaiting(inbound, snapshot, now);
                return Optional.empty();
            }
            default : {
                if (snapshot.getConversationState() == ConversationState.AWAITING_HUMAN) {
                    return Optional.empty();
                }
                String text = resumeText(verdict == null ? "NONE" : verdict.name(), snapshot.getConversationState(), null);
                String discriminator = resumeDiscriminator(verdict == null ? "NONE" : verdict.name(), decisionKey, text);
                return enqueue(new Request(inbound.integrationId(), located.settings(), inbound, inbound.conversationId(), snapshot.getUserId(),
                        EmailReplyThread.mailOf(outputs.get(step)), ReplyKind.RESUME, discriminator, text), now);
            }
        }
    }

    /**
     * Whether an output after the mail's step {@code step} records a HITL decision:
     * a pause of a later turn was decided, not the mail's own review.
     */
    static boolean decidedAfter(List<? extends Map<String, Object>> outputs, int step) {
        for (int i = step + 1; i < outputs.size(); i++) {
            if (outputs.get(i) != null && outputs.get(i).get(HITL_DECISION_OUTPUT) != null) {
                return true;
            }
        }
        return false;
    }

    /**
     * The reply of an approved review, as a {@link ReplyKind#REPLY} keyed by the
     * mail's step (so it goes once, whoever asks), with the approved text. The mail
     * becomes an answered contact ({@code firstContact}) only once that reply row
     * exists: a refused, suppressed or throttled reply, or nothing to send, is
     * none.
     */
    private Optional<LedgerEntry> sendApprovedReview(Located located, SimpleConversationMemorySnapshot snapshot, int step, Instant now) {
        LedgerEntry inbound = located.inbound();
        Optional<LedgerEntry> reply = replyRequest(located, snapshot, Integer.toString(step)).flatMap(request -> enqueue(request, now));
        if (reply.isPresent()) {
            metrics.reply("review_approved");
        }
        // Also when an earlier call wrote the reply row and failed before its note was
        // cleared: the row exists, and a retry must still make the mail a contact.
        if (answered(inbound, inbound.conversationId(), snapshot)) {
            clearAwaitingHumanNote(inbound.id(), now);
        }
        return reply;
    }

    /**
     * Clears the {@code awaiting_human} note of the mail row {@code inboundId} (its
     * reply is on its way: an answered contact now), read afresh: the turn's
     * completion callback can close the row after this mail's approval was read.
     * That callback checks for the reply row again after its own write, so one of
     * the two clears the note whichever writes last.
     */
    private void clearAwaitingHumanNote(String inboundId, Instant now) {
        Optional<LedgerEntry> fresh = ledger.findById(inboundId);
        if (fresh.isPresent() && fresh.get().state() == State.DONE && AWAITING_HUMAN_NOTE.equals(fresh.get().lastError())) {
            ledger.transition(inboundId, State.DONE, State.DONE, null, null, null, false, now);
        }
    }

    /**
     * A rejected or expired review: nothing is sent, the mail's row notes
     * {@link EmailApprovalNotes#REPLY_REJECTED} (no contact).
     */
    private boolean rejectReview(LedgerEntry inbound, Instant now) {
        if (EmailApprovalNotes.REPLY_REJECTED.equals(inbound.lastError())) {
            return true;
        }
        if (!ledger.transition(inbound.id(), State.DONE, State.DONE, null, null, EmailApprovalNotes.REPLY_REJECTED, false, now)) {
            // The row is not closed yet: nothing is recorded, so nothing is settled.
            return false;
        }
        metrics.reply("review_rejected");
        LOGGER.infof("Email integration %s: the reply of conversation %s to mail %s was rejected in review; nothing is sent",
                sanitize(inbound.integrationId()), sanitize(inbound.conversationId()), inbound.id());
        return true;
    }

    /**
     * Records on the mail's row that its reply waits for review
     * ({@link EmailApprovalNotes#AWAITING_REVIEW}): the stranded sweep then settles
     * a decision the resume observer missed ({@link #settleReview}).
     */
    private void noteReviewWaiting(LedgerEntry inbound, SimpleConversationMemorySnapshot snapshot, Instant now) {
        var outputs = snapshot.getConversationOutputs();
        int step = EmailReplyThread.mailStep(outputs, inbound.messageId());
        // Also over REVIEW_SETTLED: the step shows a review waiting, so whatever was
        // settled before is not this one. A snapshot older than its settlement only
        // makes the sweep settle it again, under the same reply key.
        if (step < 0 || EmailReplyReview.stateOf(outputs.get(step)) != EmailReplyReview.State.PENDING
                || EmailApprovalNotes.AWAITING_REVIEW.equals(inbound.approvalState())) {
            return;
        }
        ledger.transitionApproval(inbound.id(), inbound.approvalState(), EmailApprovalNotes.AWAITING_REVIEW, null, now);
    }

    /** The review of {@code inbound}'s mail was settled. */
    private void markReviewSettled(LedgerEntry inbound, Instant now) {
        if (EmailApprovalNotes.AWAITING_REVIEW.equals(inbound.approvalState())) {
            ledger.transitionApproval(inbound.id(), EmailApprovalNotes.AWAITING_REVIEW, EmailApprovalNotes.REVIEW_SETTLED, null, now);
        }
    }

    /**
     * Settles the reply review of a mail that waits for one
     * ({@link EmailApprovalNotes#AWAITING_REVIEW}) from what its conversation shows
     * — called by the stranded sweep for a decision the resume observer missed (a
     * node that died, an event that never came):
     * <ul>
     * <li>approved — the reply, with the approved text, once (the step's
     * {@link ReplyKind#REPLY} key);</li>
     * <li>rejected or expired — nothing;
     * {@link EmailApprovalNotes#REPLY_REJECTED};</li>
     * <li>still waiting — nothing changes;</li>
     * <li>a review that can no longer be decided (the pause is gone), a turn that
     * never reached it, an integration that no longer replies — settled, nothing
     * sent.</li>
     * </ul>
     *
     * @return whether this call settled the review
     */
    public boolean settleReview(LedgerEntry row, SimpleConversationMemorySnapshot snapshot, Instant now) {
        if (row == null || snapshot == null || !EmailApprovalNotes.AWAITING_REVIEW.equals(row.approvalState())) {
            return false;
        }
        var outputs = snapshot.getConversationOutputs();
        int step = outputs == null ? -1 : EmailReplyThread.mailStep(outputs, row.messageId());
        EmailReplyReview.State review = step < 0 ? EmailReplyReview.State.NOT_ARMED : EmailReplyReview.stateOf(outputs.get(step));
        ConversationState state = snapshot.getConversationState();
        if (review == EmailReplyReview.State.PENDING && (state == ConversationState.AWAITING_HUMAN || state == ConversationState.IN_PROGRESS)) {
            return false;
        }
        if (review == EmailReplyReview.State.APPROVED) {
            Optional<EmailIntegration> integration = directory.find(row.integrationId());
            if (integration.isPresent() && integration.get().settings().replies()) {
                sendApprovedReview(new Located(row, integration.get().settings()), snapshot, step, now);
            }
        } else if (review == EmailReplyReview.State.REJECTED) {
            if (!rejectReview(row, now)) {
                return false;
            }
        }
        return ledger.transitionApproval(row.id(), EmailApprovalNotes.AWAITING_REVIEW, EmailApprovalNotes.REVIEW_SETTLED, null, now);
    }

    /** The note the inbound processor closes a paused mail's row with. */
    static final String AWAITING_HUMAN_NOTE = "awaiting_human";

    /**
     * The same note, as the sweeper writes it when it closes a paused mail whose
     * completion callback was lost.
     */
    static final String RECOVERED_AWAITING_HUMAN_NOTE = "recovered:awaiting_human";

    /** The latest mail of {@code conversationId} when the email gate holds it. */
    private Optional<LedgerEntry> heldStartOf(String conversationId) {
        if (conversationId == null) {
            return Optional.empty();
        }
        try {
            return ledger.findInboundTurn(conversationId, true).filter(row -> EmailApprovalNotes.AWAITING_START.equals(row.approvalState()));
        } catch (RuntimeException e) {
            LOGGER.debugf("Ledger rows of conversation %s could not be read: %s", sanitize(conversationId), e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * How a held start was settled ({@link #settleHeldStart}).
     *
     * @param outcome
     *            the row's new {@code approvalState}, or null when nothing changed
     *            (still waiting, or settled by someone else)
     * @param reply
     *            the notice queued to the sender, if any
     */
    public record HeldStartOutcome(String outcome, Optional<LedgerEntry> reply) {
        static HeldStartOutcome unchanged() {
            return new HeldStartOutcome(null, Optional.empty());
        }
    }

    /**
     * Settles a mail the email approval gate held before its conversation started
     * ({@link EmailApprovalNotes#AWAITING_START}), from what its conversation shows
     * — called by the resume observer and by the stranded sweep, which catches what
     * the observer missed (a node that died, an event that never came). Once: the
     * {@code approvalState} change is conditional, and only its winner acts.
     * <ul>
     * <li>still paused or running: nothing changes;</li>
     * <li>approved, and the start did not fail:
     * {@link EmailApprovalNotes#START_APPROVED}, the row back to {@code RECEIVED}
     * for the next poll;</li>
     * <li>rejected: {@link EmailApprovalNotes#REJECTED}, and in conversation mode
     * the target's {@code rejectedReply};</li>
     * <li>approved but the start ended in ERROR:
     * {@link EmailApprovalNotes#START_FAILED};</li>
     * <li>no verdict (the pause was cancelled):
     * {@link EmailApprovalNotes#START_CANCELLED}.</li>
     * </ul>
     * The last three tell the sender, in conversation mode, as a resume would (the
     * same reply key, so an observer and a sweep send it once).
     *
     * @param verdictHint
     *            the verdict of the resume event, used only when the step records
     *            none; may be null
     */
    public HeldStartOutcome settleHeldStart(LedgerEntry row, SimpleConversationMemorySnapshot snapshot, HitlVerdict verdictHint, Instant now) {
        if (row == null || snapshot == null || !EmailApprovalNotes.AWAITING_START.equals(row.approvalState())) {
            return HeldStartOutcome.unchanged();
        }
        ConversationState state = snapshot.getConversationState();
        if (state == ConversationState.AWAITING_HUMAN || state == ConversationState.IN_PROGRESS) {
            return HeldStartOutcome.unchanged();
        }
        var outputs = snapshot.getConversationOutputs();
        int step = outputs == null ? -1 : EmailReplyThread.mailStep(outputs, row.messageId());
        Object recorded = step >= 0 ? outputs.get(step).get(HITL_DECISION_OUTPUT) : null;
        // The decision on the held mail is the pre-run one, which the step records
        // under its own key. hitlDecision is the step's LAST decision: an approved
        // start whose turn then paused on a tool call carries that call's verdict
        // there, and a rejected tool call is not a rejected mail. Only a step from
        // before that key was written falls back to hitlDecision and the event.
        boolean rejectedBeforeRun = outputs != null && rejectedBeforeRun(outputs, row.messageId());
        boolean approvedBeforeRun = step >= 0
                && EmailApprovalGate.APPROVED_OUTPUT_VALUE.equals(outputs.get(step).get(EmailApprovalGate.REJECTED_OUTPUT_KEY));
        String verdict = rejectedBeforeRun
                ? HitlVerdict.REJECTED.name()
                : approvedBeforeRun
                        ? HitlVerdict.APPROVED.name()
                        : recorded != null ? String.valueOf(recorded) : verdictHint != null ? verdictHint.name() : null;
        String outcome;
        if (HitlVerdict.REJECTED.name().equals(verdict)) {
            outcome = EmailApprovalNotes.REJECTED;
        } else if (state == ConversationState.ERROR) {
            outcome = EmailApprovalNotes.START_FAILED;
        } else if (state == ConversationState.EXECUTION_INTERRUPTED) {
            // An operator cancelled the start's own tool approval after the mail was
            // approved: cancelling a turn is terminal for it, so the held mail must not
            // go back to the poll and run again.
            outcome = EmailApprovalNotes.START_CANCELLED;
        } else if (HitlVerdict.APPROVED.name().equals(verdict)) {
            outcome = EmailApprovalNotes.START_APPROVED;
        } else {
            outcome = EmailApprovalNotes.START_CANCELLED;
        }
        boolean approved = EmailApprovalNotes.START_APPROVED.equals(outcome);
        // An approval is recorded as "being reopened" first: it stays recoverable until
        // the row is back on the poll, whatever stops this node in between, or finds
        // the
        // row not closed yet (the hold and the close of a row are two writes).
        if (!ledger.transitionApproval(row.id(), EmailApprovalNotes.AWAITING_START,
                approved ? EmailApprovalNotes.START_REOPENING : outcome, null, now)) {
            return HeldStartOutcome.unchanged();
        }
        if (approved) {
            // CONVERSATION_START has run; the mail itself goes back to the poll — its
            // turn answers it, so nothing is sent here.
            try {
                completeApprovedStart(row.id(), now);
            } catch (RuntimeException e) {
                // The approval stays recorded; the sweep finishes the reopening.
                LOGGER.warnf("Mail %s was approved but could not be handed back to the poll yet: %s", row.id(), e.getMessage());
            }
            return new HeldStartOutcome(outcome, Optional.empty());
        }
        try {
            ledger.transition(row.id(), State.DONE, State.DONE, null, null, outcome, false, now);
            LOGGER.infof("Mail %s held before its conversation started was settled: %s", row.id(), outcome);
            Optional<EmailIntegration> integration = directory.find(row.integrationId());
            if (integration.isEmpty() || !integration.get().settings().replies()) {
                return new HeldStartOutcome(outcome, Optional.empty());
            }
            Located located = new Located(row, integration.get().settings());
            return new HeldStartOutcome(outcome,
                    resumeRequest(located, snapshot, verdict == null ? "NONE" : verdict, null).flatMap(request -> enqueue(request, now)));
        } catch (RuntimeException e) {
            // The notice was not queued: keep the row on the held-start sweep, which
            // tries again (the reply key makes a second queueing a no-op).
            reopenHeldStart(row, outcome, now);
            throw e;
        }
    }

    /**
     * Puts a held start back on {@code AWAITING_START} after its settlement failed
     * part-way.
     */
    private void reopenHeldStart(LedgerEntry row, String settledAs, Instant now) {
        try {
            ledger.transitionApproval(row.id(), settledAs, EmailApprovalNotes.AWAITING_START, null, now);
        } catch (RuntimeException again) {
            LOGGER.warnf("Held mail %s was settled as %s but could not be put back for a retry: %s", row.id(), settledAs, again.getMessage());
        }
    }

    /**
     * Hands an approved held start ({@link EmailApprovalNotes#START_REOPENING})
     * back to the poll: its row goes {@code DONE} to {@code RECEIVED}, then the
     * approval is recorded as {@link EmailApprovalNotes#START_APPROVED}. Safe to
     * repeat — the stranded sweep calls it for every approval the node that made it
     * did not finish. A row not closed yet (the hold and the close of a row are two
     * writes) is left for a later call; a row that already ran, or was already
     * reopened, is not reopened again.
     *
     * @return whether the approval is complete
     */
    public boolean completeApprovedStart(String rowId, Instant now) {
        LedgerEntry current = ledger.findById(rowId).orElse(null);
        if (current == null || !EmailApprovalNotes.START_REOPENING.equals(current.approvalState())) {
            return false;
        }
        switch (current.state()) {
            case DONE -> {
                // Closed by the hold (or by the stranded sweep) and not reopened yet. A mail
                // that ran was promoted to START_APPROVED when the poll claimed it, so a
                // DONE row still being reopened has not run.
                if (!ledger.transition(rowId, State.DONE, State.RECEIVED, null, now, EmailApprovalNotes.START_APPROVED, false, now)) {
                    return false;
                }
                LOGGER.infof("Mail %s was approved; its turn runs at the next poll of integration %s", rowId, sanitize(current.integrationId()));
            }
            case RECEIVED, CLAIMED -> {
                // Reopened already (or being processed as an approved mail).
            }
            case TURN_SUBMITTED -> {
                return false; // not closed yet
            }
            default -> {
                // The row ended some other way (refused, failed): there is nothing to reopen.
                ledger.transitionApproval(rowId, EmailApprovalNotes.START_REOPENING, EmailApprovalNotes.CONVERSATION_GONE, null, now);
                return false;
            }
        }
        return ledger.transitionApproval(rowId, EmailApprovalNotes.START_REOPENING, EmailApprovalNotes.START_APPROVED, null, now);
    }

    /**
     * The conversation output a resume records its verdict in
     * ({@code Conversation#resume}).
     */
    static final String HITL_DECISION_OUTPUT = "hitlDecision";

    /**
     * The conversation of a held start is gone: the row ends
     * {@link EmailApprovalNotes#CONVERSATION_GONE}, nothing is sent.
     */
    public boolean settleHeldStartGone(LedgerEntry row, Instant now) {
        if (row == null || !ledger.transitionApproval(row.id(), EmailApprovalNotes.AWAITING_START, EmailApprovalNotes.CONVERSATION_GONE, null, now)) {
            return false;
        }
        ledger.transition(row.id(), State.DONE, State.DONE, null, null, EmailApprovalNotes.CONVERSATION_GONE, false, now);
        return true;
    }

    /**
     * Whether the mail's step is one the email approval gate's rejection answered
     * before the agent ran ({@code Conversation#rejectBeforeRun}).
     */
    static boolean rejectedBeforeRun(List<? extends Map<String, Object>> outputs, String messageId) {
        int step = EmailReplyThread.mailStep(outputs, messageId);
        return step >= 0 && EmailApprovalGate.REJECTED_OUTPUT_VALUE.equals(outputs.get(step).get(EmailApprovalGate.REJECTED_OUTPUT_KEY));
    }

    /**
     * The stranded sweep found {@code inbound} submitted past its deadline with its
     * step in {@code snapshot}: makes sure the reply — or, for a paused turn, the
     * pause notice — exists. Idempotent: never writes a second row.
     *
     * @return whether this call wrote a row
     */
    public boolean ensureFor(EmailChannelSettings settings, LedgerEntry inbound, SimpleConversationMemorySnapshot snapshot, Instant now) {
        if (settings == null || !settings.replies() || snapshot == null || inbound.conversationId() == null) {
            return false;
        }
        if (snapshot.getConversationState() == ConversationState.AWAITING_HUMAN) {
            noteReviewWaiting(inbound, snapshot, now);
            String pauseId = currentPauseId(inbound.conversationId());
            if (pauseId == null) {
                return false;
            }
            Located located = new Located(inbound, settings);
            return pauseRequest(located, snapshot, pauseId).flatMap(request -> enqueue(request, now)).isPresent();
        }
        return onTurnCompleted(inbound.integrationId(), settings, inbound, inbound.conversationId(), snapshot, now).isPresent();
    }

    // --- Building requests ---------------------------------------------------

    /** The inbound mail a conversation answers and its integration's settings. */
    record Located(LedgerEntry inbound, EmailChannelSettings settings) {
    }

    /**
     * The latest inbound mail of {@code conversationId} that reached a turn, on an
     * integration that replies; empty for every other conversation.
     */
    Optional<Located> locate(String conversationId) {
        if (conversationId == null) {
            return Optional.empty();
        }
        Optional<LedgerEntry> latest;
        try {
            latest = ledger.findInboundTurn(conversationId, true);
        } catch (RuntimeException e) {
            LOGGER.debugf("Ledger rows of conversation %s could not be read: %s", sanitize(conversationId), e.getMessage());
            return Optional.empty();
        }
        if (latest.isEmpty()) {
            return Optional.empty();
        }
        Optional<EmailIntegration> integration = directory.find(latest.get().integrationId());
        if (integration.isEmpty() || !integration.get().settings().replies()) {
            return Optional.empty();
        }
        return Optional.of(new Located(latest.get(), integration.get().settings()));
    }

    private Optional<Request> pauseRequest(Located located, SimpleConversationMemorySnapshot snapshot, String pauseId) {
        LedgerEntry inbound = located.inbound();
        // A tool pause's pending message names the gated tool: never mailed.
        var outputs = senderOutputs(snapshot);
        int step = EmailReplyThread.mailStep(outputs, inbound.messageId());
        if (step < 0) {
            // A pause before the mail's own turn (in CONVERSATION_START): the mail was
            // not answered yet, so there is no thread step to answer from.
            return Optional.empty();
        }
        EmailReplyReview.State review = EmailReplyReview.stateOf(outputs.get(step));
        if (review == EmailReplyReview.State.PENDING) {
            // The reply itself waits for review (email plan v3 §8.2): the sender hears
            // nothing until it is decided — the notice would carry the unreviewed draft.
            return Optional.empty();
        }
        String reason = pauseReason(inbound.conversationId(), pauseId);
        // A turn armed for reply review never mails what the agent wrote before its
        // review: the notice carries no output, only that the turn waits.
        String text = pauseNotice(
                mayCarryAgentText(located.settings(), inbound, outputs, step) ? EmailReplyThread.replyText(outputs, step) : null,
                reason);
        return Optional.of(new Request(inbound.integrationId(), located.settings(), inbound, inbound.conversationId(), snapshot.getUserId(),
                EmailReplyThread.mailOf(outputs.get(step)), ReplyKind.PAUSE, pauseId, text));
    }

    /**
     * The key part of a resume notice: the verdict, the decision (when known) and
     * the notice's text, so a retry that finds other text is refused.
     */
    static String resumeDiscriminator(String verdict, String decisionKey, String text) {
        return verdict + "." + (decisionKey == null ? "" : decisionKey + ".") + sha256(text).substring(0, 16);
    }

    /** A short stable form of the pause a decision ended, or null when unknown. */
    static String decisionKey(String pauseId) {
        return pauseId == null || pauseId.isBlank() ? null : sha256(pauseId).substring(0, 12);
    }

    private Optional<Request> resumeRequest(Located located, SimpleConversationMemorySnapshot snapshot, String verdict, String decisionKey) {
        return resumeRequest(located, snapshot, verdict, decisionKey, false);
    }

    private Optional<Request> resumeRequest(Located located, SimpleConversationMemorySnapshot snapshot, String verdict, String decisionKey,
                                            boolean strictRead) {
        LedgerEntry inbound = located.inbound();
        // A continuation that paused again on another tool call ends in that pause's
        // pending message, which names the tool: never mailed.
        var outputs = senderOutputs(snapshot, strictRead);
        int step = EmailReplyThread.mailStep(outputs, inbound.messageId());
        if (step < 0) {
            return Optional.empty();
        }
        String text;
        if (rejectedBeforeRun(outputs, inbound.messageId())) {
            // The target's rejectedReply, as the rejection wrote it; none configured
            // (trigger mode) means nothing is sent.
            text = EmailReplyThread.textOf(outputs.get(step));
            if (text.isBlank()) {
                return Optional.empty();
            }
        } else {
            // A turn armed for reply review never mails what the agent wrote through a
            // continuation: only its approved review sends it (as a REPLY). Read again on
            // every retry, so a row written with the neutral text stays neutral.
            String continuation = continuationOf(located.settings(), inbound, outputs, step);
            text = resumeText(verdict, snapshot.getConversationState(), continuation);
        }
        String discriminator = resumeDiscriminator(verdict, decisionKey, text);
        return Optional.of(new Request(inbound.integrationId(), located.settings(), inbound, inbound.conversationId(), snapshot.getUserId(),
                EmailReplyThread.mailOf(outputs.get(step)), ReplyKind.RESUME, discriminator, text));
    }

    /**
     * What the turn of the mail step {@code step} continued with, or null when it
     * may not be mailed: the text is the mail's own step's only if that step is the
     * conversation's last output. A later mail's step (a second mail that already
     * ran, or paused for its own reply review) is another pause's output, which is
     * never this notice's to carry, so the notice stays neutral.
     */
    static String continuationOf(EmailChannelSettings settings, LedgerEntry inbound, List<? extends Map<String, Object>> outputs, int step) {
        if (step < 0 || step != outputs.size() - 1 || !mayCarryAgentText(settings, inbound, outputs, step)) {
            return null;
        }
        return EmailReplyThread.lastText(outputs);
    }

    /**
     * Whether a notice about the mail of step {@code step} may carry what the agent
     * wrote: {@link #mayCarryAgentText(EmailChannelSettings, LedgerEntry, Map)},
     * and the step is not the start of a conversation the approval gate held on an
     * integration whose reply review is {@code firstContact}. Such a start step
     * carries the held mail but is never armed for review, and whether the mail is
     * a first contact is decided only when its own turn runs: what
     * {@code CONVERSATION_START} wrote before a tool pause is part of the draft
     * that turn's review will show, so a notice sent earlier must not mail it.
     * {@code always} and {@code external} are already covered by the current
     * settings ({@link #reviewNowRequired}).
     */
    static boolean mayCarryAgentText(EmailChannelSettings settings, LedgerEntry inbound, List<? extends Map<String, Object>> outputs, int step) {
        Map<String, Object> stepOutput = outputs.get(step);
        if (!mayCarryAgentText(settings, inbound, stepOutput)) {
            return false;
        }
        // The start step is the only one without an input, and it carries a mail only
        // when the approval gate held the conversation before it ran.
        boolean heldStart = step == 0 && stepOutput.get("input") == null;
        return !(heldStart && settings.replyReview() == EmailControl.ReplyReview.FIRST_CONTACT);
    }

    /**
     * Whether a notice about the turn of the mail step {@code stepOutput} may carry
     * what the agent wrote: only when the turn was not armed for reply review and
     * the current settings do not ask for one ({@link #reviewNowRequired}) — the
     * same test that holds such a turn's reply. A notice otherwise says only what
     * happened; so it does when the test cannot be made.
     */
    static boolean mayCarryAgentText(EmailChannelSettings settings, LedgerEntry inbound, Map<String, Object> stepOutput) {
        if (EmailReplyReview.stateOf(stepOutput) != EmailReplyReview.State.NOT_ARMED) {
            return false;
        }
        Map<String, Object> stepMail = EmailReplyThread.mailOf(stepOutput);
        try {
            return stepMail != null && reviewNowRequired(settings, inbound, stepMail) == null;
        } catch (RuntimeException e) {
            return false;
        }
    }

    static final String PAUSE_NOTICE = "This conversation is waiting for a person to approve the next step. You will get another message "
            + "when it continues.";

    /** Output so far, then the notice and the agent designer's pause reason. */
    static String pauseNotice(String outputSoFar, String reason) {
        StringBuilder text = new StringBuilder();
        if (outputSoFar != null && !outputSoFar.isBlank()) {
            text.append(outputSoFar.strip()).append("\n\n");
        }
        text.append(PAUSE_NOTICE);
        if (reason != null && !reason.isBlank()) {
            text.append("\n\nReason: ").append(reason.strip());
        }
        return text.toString();
    }

    /** What the sender is told after a decision, without naming who decided. */
    static String resumeText(String verdict, ConversationState state, String continuation) {
        if (state == ConversationState.ERROR) {
            return "The pending step was approved, but it could not be completed.";
        }
        if (HitlVerdict.REJECTED.name().equals(verdict)) {
            return "A reviewer declined the pending step, so it was not carried out.";
        }
        if (HitlVerdict.APPROVED.name().equals(verdict)) {
            return continuation == null || continuation.isBlank() ? "A reviewer approved the pending step." : continuation.strip();
        }
        return "The pending step was cancelled or timed out, so it was not carried out.";
    }

    // --- Writing and sending -------------------------------------------------

    /**
     * Whether {@code maxRepliesPerThreadPerHour} is reached (email v2 plan §7.7):
     * the replies of the mail thread, across every conversation in it — a thread
     * with several allowed senders has one conversation each, and counting per
     * conversation let it get that many times the cap. The conversation's own count
     * still applies as well: the thread key comes from {@code References}, which a
     * sender can change, so it may only ever make the cap stricter — and a reply
     * joins a thread's count only for a sender who takes part in that thread
     * ({@link #threadKeyOf}).
     */
    private boolean threadBudgetSpent(Request request, EmailChannelSettings settings, String threadKey, Instant now) {
        int cap = settings.maxRepliesPerThreadPerHour();
        if (cap <= 0) {
            return false;
        }
        Instant since = now.minus(Duration.ofHours(1));
        if (threadKey != null && ledger.countByThreadSince(request.integrationId(), threadKey, Kind.REPLY, since) >= cap) {
            return true;
        }
        return request.conversationId() != null && ledger.countByConversationSince(request.conversationId(), Kind.REPLY, since) >= cap;
    }

    /**
     * The thread a reply is counted under, or null when it counts for its
     * conversation only. {@code References} is the sender's to write, so the root
     * it names is taken only when this integration's ledger knows that message and
     * the sender of the mail being answered takes part in its thread: otherwise any
     * allowed sender could cite another thread's root and spend its hourly budget,
     * so that the thread's own participants get no reply.
     */
    private String threadKeyOf(Request request) {
        String root = EmailThreads.threadRoot(request.stepMail());
        if (root == null || root.isBlank()) {
            return null;
        }
        String stored = request.inbound().recipient();
        String sender = stored == null ? null : AddressNormalizer.tryNormalize(stored).orElse(stored);
        // A mail that starts a thread is its root, unless its row is not keyed on the
        // id it names: then that id may be another mail's.
        boolean ownRoot = EmailThreads.startsThread(request.stepMail()) && root.equals(request.inbound().messageId());
        if (!ownRoot && (sender == null || !takesPartIn(request.integrationId(), root, sender))) {
            return null;
        }
        return EmailThreads.threadKey(request.integrationId(), root);
    }

    /**
     * Whether {@code sender} takes part in the thread whose root is the message
     * {@code root}: the root is a mail this integration received from them or sent
     * to them, or it belongs to a conversation that they started or that has sent
     * them a reply. An id the ledger does not hold is nobody's thread here.
     */
    private boolean takesPartIn(String integrationId, String root, String sender) {
        boolean held = false;
        for (Direction direction : List.of(Direction.IN, Direction.OUT)) {
            Optional<LedgerEntry> known = ledger.findByMessage(integrationId, direction, root);
            if (known.isPresent() && takesPartIn(known.get(), sender)) {
                return true;
            }
            held |= known.isPresent();
        }
        if (held) {
            return false; // the thread is that mail's, whoever else names its id
        }
        // A mail that ran without proof that the id is its own is keyed otherwise. When
        // several senders name the id, or more mails than are looked at, nothing says
        // whose thread it is.
        List<LedgerEntry> naming = ledger.findByClaimedMessageId(integrationId, root, MAX_CLAIMED_ROOTS);
        if (naming.size() >= MAX_CLAIMED_ROOTS) {
            return false;
        }
        List<LedgerEntry> claiming = naming.stream()
                .filter(row -> row.state() == State.DONE || row.state() == State.TURN_SUBMITTED).toList();
        return claiming.stream().map(LedgerEntry::recipient)
                .map(address -> AddressNormalizer.tryNormalize(address).orElse(address)).distinct().count() == 1
                && claiming.stream().anyMatch(row -> takesPartIn(row, sender));
    }

    /** How many mails naming one thread root as their own id are looked at. */
    private static final int MAX_CLAIMED_ROOTS = 20;

    private boolean takesPartIn(LedgerEntry root, String sender) {
        if (AddressNormalizer.isSame(root.recipient(), sender)) {
            return true;
        }
        String conversationId = root.conversationId();
        return conversationId != null
                && (AddressNormalizer.storedSpellings(sender).stream().anyMatch(spelling -> ledger.hasSentReply(conversationId, spelling))
                        || ledger.findInboundTurn(conversationId, false).map(LedgerEntry::recipient)
                                .filter(stored -> AddressNormalizer.isSame(stored, sender)).isPresent());
    }

    /**
     * Writes the reply row unless one exists for this (conversation, mail, kind,
     * discriminator), and starts its first attempt.
     */
    Optional<LedgerEntry> enqueue(Request request, Instant now) {
        // The one door every outgoing mail of a conversation passes — reply, pause
        // notice, resume, rejectedReply, group synthesis, the stranded sweep's rebuild:
        // a mail a reviewer released without an aligned pass never causes outgoing
        // mail (v3 plan §7.3, §16), whatever its conversation does.
        if (EmailReviewState.anonymousRelease(request.inbound())) {
            metrics.reply("refused");
            LOGGER.infof("Email integration %s: no %s for conversation %s (released_unauthenticated)", sanitize(request.integrationId()),
                    request.kind().id(), sanitize(request.conversationId()));
            return Optional.empty();
        }
        EmailReplyRecipients.Decision decision = EmailReplyRecipients.decide(request.integrationId(), request.settings(), request.inbound(),
                request.stepMail(), request.userId(), EmailReplyAudience.readEveryReply(ledger, request.conversationId(), request.inbound().id()));
        if (!decision.allowed()) {
            metrics.reply("refused");
            LOGGER.infof("Email integration %s: no %s for conversation %s (%s)", sanitize(request.integrationId()), request.kind().id(),
                    sanitize(request.conversationId()), decision.refusal());
            return Optional.empty();
        }
        String key = idempotencyKey(request.conversationId(), request.inbound().id(), request.kind(), request.discriminator());
        if (ledger.findByIdempotencyKey(key).isPresent()) {
            return Optional.empty();
        }
        EmailChannelSettings settings = request.settings();
        String recipient = decision.recipient();
        String messageId = MessageIds.generate(IEmailSuppressionStore.domainOf(settings.address()));
        String sourceRef = sourceRef(request.inbound().id(), request.kind(), request.discriminator());
        String threadKey = threadKeyOf(request);
        String refusal = null;
        String outcome = null;
        if (suppressions.isSuppressed(request.integrationId(), recipient)) {
            refusal = SUPPRESSED_RECIPIENT;
            outcome = "suppressed";
        } else if (threadBudgetSpent(request, settings, threadKey, now)) {
            refusal = THREAD_BUDGET;
            outcome = "throttled";
        }
        if (refusal != null) {
            LedgerEntry suppressed = new LedgerEntry(UUID.randomUUID().toString(), request.integrationId(), Kind.REPLY, Direction.OUT, messageId,
                    request.conversationId(), sourceRef, key, recipient, State.SUPPRESSED, 0, null, null, null, refusal, now, now,
                    now.plus(retention), threadKey);
            if (ledger.insertIfAbsent(suppressed)) {
                metrics.reply(outcome);
                LOGGER.infof("Email integration %s: %s for conversation %s not sent: %s", sanitize(request.integrationId()), request.kind().id(),
                        sanitize(request.conversationId()), refusal);
                if (refusal.equals(THREAD_BUDGET)) {
                    notifyOwners(request.integrationId(), settings, EmailOwnerNotifier.Reason.THREAD_THROTTLED, now);
                }
            }
            return Optional.empty();
        }
        List<String> cc = unsuppressed(request.integrationId(), decision.cc());
        boolean capped = decision.audience() != null && decision.audience().capped();
        Prepared prepared;
        try {
            String body = composer.body(settings, request.text(), request.stepMail());
            EmailReplyComposer.Thread thread = EmailReplyComposer.threadOf(request.stepMail(), request.inbound().wireMessageId());
            prepared = new Prepared(settings, composer.render(settings, recipient, cc, thread, body, messageId), cc, thread, body, capped);
        } catch (IllegalArgumentException | IllegalStateException e) {
            LedgerEntry failed = new LedgerEntry(UUID.randomUUID().toString(), request.integrationId(), Kind.REPLY, Direction.OUT, messageId,
                    request.conversationId(), sourceRef, key, recipient, State.FAILED, 0, null, null, null, "RENDER: " + truncate(e.getMessage()),
                    now, now, now.plus(retention), threadKey);
            if (ledger.insertIfAbsent(failed)) {
                metrics.reply("failed");
                audit(failed, "failed", null, failed.lastError());
                notifyOwners(request.integrationId(), settings, EmailOwnerNotifier.Reason.REPLY_FAILED, now);
            }
            return Optional.empty();
        }
        LedgerEntry row = new LedgerEntry(UUID.randomUUID().toString(), request.integrationId(), Kind.REPLY, Direction.OUT, messageId,
                request.conversationId(), sourceRef, key, recipient, State.PENDING, 1, now.plus(LEASE), UUID.randomUUID().toString(), null,
                capped ? CC_CAPPED : null, now, now, now.plus(retention), threadKey);
        if (!ledger.insertIfAbsent(row)) {
            return Optional.empty();
        }
        if (capped) {
            metrics.ccCapped();
        }
        // Cached before the recipient write, which can throw: the sweep's retry of a
        // GROUP reply rebuilds it from this request, and without it the row would
        // fail permanently. The entry is invalidated when the row completes.
        if (request.kind() == ReplyKind.GROUP) {
            groupReplies.put(row.id(), request);
        }
        // After the row: a crash in between leaves a reply whose copies are not
        // recorded, which only ever makes the participant check stricter.
        ledger.addReplyRecipients(recipientsOf(row, cc));
        try {
            executor.execute(() -> {
                Prepared first;
                try {
                    first = narrowedToCurrentAudience(row, prepared, request);
                } catch (RuntimeException e) {
                    // Not sent with copies the current policy was not read for: the lease
                    // runs out and the sweep makes the attempt, which reads it again.
                    LOGGER.warnf("Email integration %s: the audience of reply %s could not be rechecked: %s", sanitize(row.integrationId()), row.id(),
                            e.getMessage());
                    return;
                }
                if (!claimStillHeld(row)) {
                    // The lease ran out while this attempt waited and the sweep took the row: it
                    // owns the send now, and a send here could not be recorded (complete() would
                    // refuse the stale token) nor be held to the narrowing the sweep did.
                    LOGGER.debugf("Reply %s was taken over by the sweep before its first attempt", row.id());
                    return;
                }
                attempt(row, first, now);
            });
        } catch (RejectedExecutionException e) {
            // The lease runs out and the sweep makes the attempt.
            LOGGER.debugf("Reply %s queued for the sweep: %s", row.id(), e.getMessage());
        }
        return Optional.of(row);
    }

    /**
     * The first attempt's copies, narrowed to what the integration's settings allow
     * <em>now</em>: the reply was prepared when it was queued, and an administrator
     * may have removed a recipient from {@code replyAllowedRecipients} (or switched
     * the audience off, or deleted the integration) before the executor ran it. A
     * retry reads the policy again; the first attempt did not. Narrowing only, and
     * the row's Message-ID is kept.
     */
    private Prepared narrowedToCurrentAudience(LedgerEntry row, Prepared prepared, Request request) {
        if (prepared.cc().isEmpty()) {
            return prepared;
        }
        List<String> allowed = List.of();
        Optional<EmailIntegration> integration = directory.find(row.integrationId());
        if (integration.isPresent() && integration.get().settings().replies()) {
            EmailReplyRecipients.Decision decision = EmailReplyRecipients.decide(row.integrationId(), integration.get().settings(), request.inbound(),
                    request.stepMail(), request.userId(), EmailReplyAudience.readEveryReply(ledger, row.conversationId(), request.inbound().id()));
            if (decision.allowed() && AddressNormalizer.isSame(row.recipient(), decision.recipient())) {
                allowed = decision.cc();
            }
        }
        // A copy the ledger no longer holds as a CC (a sweep narrowed it to BOUNCED, or
        // its
        // entry is gone) stays out whatever the policy says now: narrowing only.
        List<String> stored = storedCopies(row);
        List<String> kept = EmailReplyAudience.narrow(prepared.cc(), allowed).stream().filter(stored::contains).toList();
        if (kept.size() == prepared.cc().size()) {
            return prepared;
        }
        return withoutCopies(row, prepared, prepared.cc().stream().filter(address -> !kept.contains(address)).toList());
    }

    /**
     * Whether {@code row}'s claim token is still the one on the stored, pending
     * row.
     */
    private boolean claimStillHeld(LedgerEntry row) {
        return ledger.findById(row.id())
                .filter(current -> current.state() == State.PENDING && row.claimToken() != null && row.claimToken().equals(current.claimToken()))
                .isPresent();
    }

    /**
     * One attempt of a claimed row, at {@code now} (the sweep's time, or the time
     * the row was written for its first attempt). Never throws.
     */
    void attempt(LedgerEntry row, Prepared prepared, Instant now) {
        try {
            if (suppressions.isSuppressed(row.integrationId(), row.recipient())) {
                if (ledger.complete(row.id(), row.claimToken(), State.SUPPRESSED, null, SUPPRESSED_RECIPIENT, now)) {
                    metrics.reply("suppressed");
                    groupReplies.invalidate(row.id());
                }
                return;
            }
            Prepared sending = withoutSuppressedCopies(row, prepared);
            List<String> envelope = envelopeOf(row, sending);
            MailTransport.Sent sent;
            if (!beginSend(row, now)) {
                return;
            }
            try {
                sent = transport.sendMail(row.integrationId(), sending.settings(), sending.mail().mime(), envelope);
            } catch (MailSendException refused) {
                // The relay refused some copies' RCPT TO and, without sendpartial, sent
                // nothing to anyone. A dead colleague's address on the mail must not cost
                // the sender the answer: the refused copies are dropped — narrowing only —
                // and the rest is submitted once more. A refused To is not narrowed away.
                List<String> refusedCopies = refusedCopies(refused, row, sending);
                if (refusedCopies.isEmpty()) {
                    throw refused;
                }
                metrics.reply("cc_rejected");
                LOGGER.infof("Email integration %s: the relay refused %d Cc recipient(s) of reply %s; sending without them",
                        sanitize(row.integrationId()), refusedCopies.size(), row.id());
                sending = withoutCopies(row, sending, refusedCopies);
                envelope = envelopeOf(row, sending);
                if (!beginSend(row, now)) {
                    return;
                }
                sent = transport.sendMail(row.integrationId(), sending.settings(), sending.mail().mime(), envelope);
            }
            recordSent(row, sending, envelope, sent, now);
        } catch (MailSendException e) {
            if (e.getCategory() == MailSendException.Category.SIGNING) {
                hold(row, prepared.settings(), e, now);
                return;
            }
            String error = e.getCategory() + ": " + truncate(e.getMessage());
            // A Retry-After counts from the failure, and the send may have taken minutes.
            Instant failedAt = e.getRetryAfter() == null || clock.get().isBefore(now) ? now : clock.get();
            retry.deferOrFail(row, error, e.isPermanent(), e.getRetryAfter(), failedAt, () -> fail(row, prepared.settings(), error, now), () -> {
                metrics.reply("retry");
                LOGGER.infof("Email integration %s: reply %s deferred after attempt %d: %s", sanitize(row.integrationId()), row.id(),
                        row.attempts(), e.getCategory());
            });
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "Email integration %s: reply %s failed unexpectedly", sanitize(row.integrationId()), row.id());
            String error = "OTHER: " + e.getClass().getSimpleName();
            retry.deferOrFail(row, error, false, now, () -> fail(row, prepared.settings(), error, now), () -> metrics.reply("retry"));
        }
    }

    /**
     * Right before a submission: renews the lease, unless another sweep has taken
     * the row over, and notes on the row that the mail server may have the mail
     * from here on. Whatever is recorded afterwards replaces the note.
     *
     * @return whether to submit
     */
    private boolean beginSend(LedgerEntry row, Instant now) {
        // The sweep's time is when its batch began; earlier rows may have taken long.
        Instant current = clock.get().isBefore(now) ? now : clock.get();
        if (ledger.beginSend(row.id(), row.claimToken(), current.plus(LEASE), UNCONFIRMED, now)) {
            return true;
        }
        LOGGER.debugf("Email integration %s: reply %s is no longer claimed here; not sent", sanitize(row.integrationId()), row.id());
        return false;
    }

    /**
     * Records that the mail server took the mail. Never throws: a failure here must
     * not be taken for a failed send. The write is repeated once; if that fails
     * too, the note of {@link #beginSend} stands and the sweep ends the row as
     * unconfirmed ({@link #endUnconfirmed}).
     */
    private void recordSent(LedgerEntry row, Prepared sending, List<String> envelope, MailTransport.Sent sent, Instant now) {
        for (int attempt = 1;; attempt++) {
            try {
                boolean recorded = ledger.complete(row.id(), row.claimToken(), State.SENT, sent.providerResponse(),
                        sending.capped() ? CC_CAPPED : null, sent.signed(), now)
                        // The first write may have been stored although its answer was lost.
                        || attempt > 1 && ledger.findById(row.id()).filter(stored -> stored.state() == State.SENT).isPresent();
                if (!recorded) {
                    LOGGER.warnf("Email integration %s: reply %s was sent, but its row is no longer claimed here; not recorded",
                            sanitize(row.integrationId()), row.id());
                    return;
                }
                break;
            } catch (RuntimeException e) {
                LOGGER.warnf("Email integration %s: reply %s was sent but its ledger row could not be completed (attempt %d): %s",
                        sanitize(row.integrationId()), row.id(), attempt, e.getClass().getSimpleName());
                if (attempt == 2) {
                    return;
                }
            }
        }
        try {
            metrics.reply("sent", sent.signed());
            // Wall clock: the first attempt runs with the time the row was written.
            metrics.replyLatency(Duration.between(row.createdAt(), Instant.now()));
            metrics.replyRecipients(envelope.size());
            audit(row, "sent", sent.providerResponse(), null, sending.cc());
            groupReplies.invalidate(row.id());
            LOGGER.infof("Email integration %s: reply %s for conversation %s sent", sanitize(row.integrationId()), row.id(),
                    sanitize(row.conversationId()));
        } catch (RuntimeException e) {
            LOGGER.warnf(e, "Email integration %s: reply %s was sent, but not fully audited", sanitize(row.integrationId()), row.id());
        }
    }

    /**
     * Ends a row whose last submission left no outcome - the node stopped, or the
     * ledger failed, after {@link #beginSend}. The recipient may have the mail, so
     * it is not sent again; the owners are told.
     */
    private void endUnconfirmed(LedgerEntry row, EmailChannelSettings settings, Instant now) {
        if (ledger.complete(row.id(), row.claimToken(), State.FAILED, null, UNCONFIRMED, now)) {
            metrics.reply("failed");
            audit(row, "failed", null, UNCONFIRMED);
            groupReplies.invalidate(row.id());
            LOGGER.warnf("Email integration %s: the outcome of reply %s for conversation %s was never recorded; the mail may have been sent. "
                    + "It is not sent again", sanitize(row.integrationId()), row.id(), sanitize(row.conversationId()));
            notifyOwners(row.integrationId(), settings, EmailOwnerNotifier.Reason.REPLY_UNCONFIRMED, now);
        }
    }

    /**
     * {@code prepared} without the copies whose address has been suppressed since
     * it was built: they are left out of the envelope, the header and the record.
     */
    private Prepared withoutSuppressedCopies(LedgerEntry row, Prepared prepared) {
        if (prepared.cc().isEmpty()) {
            return prepared;
        }
        List<String> kept = unsuppressed(row.integrationId(), prepared.cc());
        if (kept.size() == prepared.cc().size()) {
            return prepared;
        }
        return withoutCopies(row, prepared, prepared.cc().stream().filter(address -> !kept.contains(address)).toList());
    }

    /** The To first, then the copies. */
    private static List<String> envelopeOf(LedgerEntry row, Prepared prepared) {
        List<String> envelope = new ArrayList<>();
        envelope.add(row.recipient());
        envelope.addAll(prepared.cc());
        return envelope;
    }

    /**
     * The copies of {@code prepared} a permanent refusal named, when it named only
     * copies; empty when it named the To, nobody, or anyone the reply was not going
     * to (then the reply fails as before).
     */
    static List<String> refusedCopies(MailSendException refused, LedgerEntry row, Prepared prepared) {
        if (!refused.isPermanent() || refused.getRejectedRecipients().isEmpty() || prepared.cc().isEmpty()) {
            return List.of();
        }
        List<String> copies = new ArrayList<>();
        for (String rejected : refused.getRejectedRecipients()) {
            String address = AddressNormalizer.tryNormalize(rejected).orElse(rejected);
            if (AddressNormalizer.isSame(row.recipient(), address) || !prepared.cc().contains(address)) {
                return List.of();
            }
            copies.add(address);
        }
        return copies;
    }

    /**
     * {@code prepared} without {@code dropped}: left out of the envelope, the
     * header and the participant count. A dropped copy is kept as a
     * {@link RecipientRole#BOUNCED} entry, never deleted: an earlier submission
     * (whose SMTP accept can precede the crash that left this row PENDING) may have
     * reached it, and only that entry lets an erasure or export find the thread.
     * The trade-off: an address dropped before any submission also stays linked to
     * the thread, so its erasure can be refused while the thread exists. A stale
     * worker that outlived its lease can only mark an entry, never remove the link.
     */
    private Prepared withoutCopies(LedgerEntry row, Prepared prepared, List<String> dropped) {
        List<String> kept = prepared.cc().stream().filter(address -> !dropped.contains(address)).toList();
        dropped.forEach(address -> ledger.markReplyRecipientBounced(row.id(), address));
        if (prepared.thread() == null || prepared.body() == null) {
            // Only a Prepared without copies lacks what it was rendered from.
            throw new IllegalStateException("A reply with copies cannot be rendered again");
        }
        return new Prepared(prepared.settings(),
                composer.render(prepared.settings(), row.recipient(), kept, prepared.thread(), prepared.body(), row.messageId()), kept,
                prepared.thread(), prepared.body(), prepared.capped());
    }

    /** {@code addresses} without the suppressed ones, in order. */
    private List<String> unsuppressed(String integrationId, List<String> addresses) {
        List<String> kept = new ArrayList<>();
        for (String address : addresses) {
            if (!suppressions.isSuppressed(integrationId, address)) {
                kept.add(address);
            }
        }
        return kept;
    }

    /**
     * The {@code To} and {@code cc} of {@code row}, as the child store holds them.
     */
    private static List<ReplyRecipient> recipientsOf(LedgerEntry row, List<String> cc) {
        List<ReplyRecipient> recipients = new ArrayList<>();
        recipients.add(new ReplyRecipient(row.id(), row.integrationId(), row.conversationId(), row.recipient(), RecipientRole.TO, row.createdAt(),
                row.expiresAt()));
        for (String address : cc) {
            recipients.add(new ReplyRecipient(row.id(), row.integrationId(), row.conversationId(), address, RecipientRole.CC, row.createdAt(),
                    row.expiresAt()));
        }
        return recipients;
    }

    /** The {@code Cc} recipients the child store still holds for {@code row}. */
    private List<String> storedCopies(LedgerEntry row) {
        return ledger.findReplyRecipients(row.id()).stream().filter(r -> r.role() == RecipientRole.CC).map(ReplyRecipient::address).toList();
    }

    /**
     * What a retry sends to: the copies the row was queued with, narrowed to what
     * {@code decision} (made under the current settings) allows. A copy it leaves
     * out is kept as a {@link RecipientRole#BOUNCED} entry, not deleted: an earlier
     * submission may have reached it (the SMTP accept can precede the crash that
     * left this row PENDING), and only that entry lets an erasure or export find
     * the thread. It stops counting as a participant, which only makes the check
     * stricter.
     */
    private List<String> retryCopies(LedgerEntry row, EmailReplyRecipients.Decision decision) {
        List<String> stored = storedCopies(row);
        List<String> cc = EmailReplyAudience.narrow(stored, decision.cc());
        if (cc.size() != stored.size()) {
            stored.stream().filter(address -> !cc.contains(address)).forEach(address -> ledger.markReplyRecipientBounced(row.id(), address));
        }
        return cc;
    }

    /**
     * How long a reply held for its S/MIME certificate waits before it is tried
     * again.
     */
    static final Duration SMIME_HOLD = Duration.ofHours(1);

    /**
     * The shortest ledger retention the sender runs with: two holds' worth of slack
     * plus one hold, so a held row always reaches its give-up step before the
     * ledger removes it. A smaller {@code eddi.email.ledger-retention} is raised.
     */
    static final Duration MIN_RETENTION = SMIME_HOLD.multipliedBy(3);

    /**
     * How long a group reply's content stays retrievable: every retry attempt can
     * hold its lease and wait the longest backoff, and a reply held for its S/MIME
     * certificate must still be there when the hold ends.
     */
    static Duration groupReplyLifetime(int maxAttempts, Duration maxHold) {
        return LEASE.plus(LedgerRetry.MAX_BACKOFF).multipliedBy(maxAttempts).plus(maxHold);
    }

    /** The default of {@code eddi.email.smime.max-hold}. */
    public static final Duration DEFAULT_SMIME_MAX_HOLD = Duration.ofHours(72);

    /** The {@code lastError} of a reply given up after its hold. */
    public static final String SMIME_HOLD_EXPIRED = "smime_unavailable:expired";

    /**
     * The configured maximum hold, made sane: the default when unset or not
     * positive, at least one {@link #SMIME_HOLD}, and short enough that the ledger
     * retention never removes a held row before it is given up — which would end it
     * with no FAILED row, no audit entry and no notice.
     */
    static Duration saneMaxHold(Duration configured, Duration retention) {
        Duration hold = configured == null || configured.isZero() || configured.isNegative() ? DEFAULT_SMIME_MAX_HOLD : configured;
        if (hold.compareTo(SMIME_HOLD) < 0) {
            hold = SMIME_HOLD;
        }
        Duration ceiling = retention.minus(SMIME_HOLD.multipliedBy(2));
        if (ceiling.compareTo(SMIME_HOLD) < 0) {
            ceiling = SMIME_HOLD; // a retention below MIN_RETENTION; the constructor raises it, this keeps the
                                  // method total
        }
        if (hold.compareTo(ceiling) > 0) {
            LOGGER.warnf("eddi.email.smime.max-hold (%s) is not shorter than eddi.email.ledger-retention (%s); held replies are given up "
                    + "after %s instead, before retention removes them.", hold, retention, ceiling);
            hold = ceiling;
        }
        return hold;
    }

    /**
     * {@code sign: required} and the reply cannot be signed: it is never sent
     * unsigned. The row waits (without spending an attempt) and is tried again
     * hourly, so it leaves as soon as the certificate is fixed; the owners hear
     * about it once a day. A reply still unsigned {@code eddi.email.smime.max-hold}
     * (72h by default) after it was written is given up: FAILED with
     * {@value #SMIME_HOLD_EXPIRED}, audited, and the owners get a final notice. The
     * signature is always tried first, so a certificate fixed in time still sends
     * the reply, however late.
     */
    private void hold(LedgerEntry row, EmailChannelSettings settings, MailSendException e, Instant now) {
        String reason = truncate(e.getMessage() != null && e.getMessage().startsWith("smime_unavailable")
                ? e.getMessage()
                : "smime_unavailable: " + e.getMessage());
        Instant giveUpAt = row.createdAt().plus(smimeMaxHold);
        if (!now.isBefore(giveUpAt)) {
            expireHold(row, settings, reason, now);
            return;
        }
        Instant next = now.plus(SMIME_HOLD);
        if (next.isAfter(giveUpAt)) {
            next = giveUpAt;
        }
        if (ledger.hold(row.id(), row.claimToken(), next, reason, now)) {
            metrics.reply("held");
            LOGGER.warnf("Email integration %s: reply %s held, it cannot be S/MIME-signed and signing is required: %s",
                    sanitize(row.integrationId()), row.id(), reason);
            notifyOwners(row.integrationId(), settings, EmailOwnerNotifier.Reason.SMIME_UNAVAILABLE, now);
        }
    }

    /** Whether the row's last attempt was held for its S/MIME signature. */
    private static boolean heldForSignature(LedgerEntry row) {
        return row.lastError() != null && row.lastError().startsWith("smime_unavailable");
    }

    /**
     * A held group reply claimed where its content is not cached: released at once
     * and left due, nothing spent, nobody notified again. Its retry time is not
     * moved, so the node that wrote it, whose sweep is due as well, still gets the
     * retry it was scheduled — a claim here must not push it out by an hour.
     */
    private void releaseHeld(LedgerEntry row, Instant now) {
        if (ledger.hold(row.id(), row.claimToken(), now, row.lastError(), now)) {
            LOGGER.debugf("Email integration %s: held group reply %s is not cached on this node; left due for the node that wrote it",
                    sanitize(row.integrationId()), row.id());
        }
    }

    /** The end of a hold: FAILED, audited, the owners told. */
    private void expireHold(LedgerEntry row, EmailChannelSettings settings, String reason, Instant now) {
        String error = truncate(SMIME_HOLD_EXPIRED + " (held " + smimeMaxHold.toHours() + "h; " + reason + ")");
        if (ledger.complete(row.id(), row.claimToken(), State.FAILED, null, error, now)) {
            metrics.reply("failed");
            audit(row, "failed", null, error);
            groupReplies.invalidate(row.id());
            LOGGER.warnf("Email integration %s: reply %s for conversation %s given up after %s held for its S/MIME signature: %s",
                    sanitize(row.integrationId()), row.id(), sanitize(row.conversationId()), smimeMaxHold, reason);
            notifyOwners(row.integrationId(), settings, EmailOwnerNotifier.Reason.SMIME_HOLD_EXPIRED, now);
        }
    }

    private void fail(LedgerEntry row, EmailChannelSettings settings, String error, Instant now) {
        if (ledger.complete(row.id(), row.claimToken(), State.FAILED, null, error, now)) {
            metrics.reply("failed");
            audit(row, "failed", null, error);
            groupReplies.invalidate(row.id());
            LOGGER.warnf("Email integration %s: reply %s for conversation %s FAILED after %d attempt(s): %s", sanitize(row.integrationId()), row.id(),
                    sanitize(row.conversationId()), row.attempts(), error);
            notifyOwners(row.integrationId(), settings, EmailOwnerNotifier.Reason.REPLY_FAILED, now);
        }
    }

    // --- Retries -------------------------------------------------------------

    @Scheduled(every = "${eddi.email.reply.sweep-interval:30s}", delayed = "45s", identity = "email-reply-sweeper",
               concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void sweep() {
        OrgJobs.run("job:EmailReplySender.sweep", () -> sweepBound());
    }

    private void sweepBound() {
        sweep(Instant.now());
    }

    /** Claims due reply rows and attempts each, rebuilt from the conversation. */
    int sweep(Instant now) {
        int attempted = 0;
        try {
            for (LedgerEntry row : ledger.claimDue(Kind.REPLY, now, now.plus(LEASE), SWEEP_BATCH)) {
                try {
                    retry(row, now);
                    attempted++;
                } catch (RuntimeException e) {
                    LOGGER.warnf(e, "Email reply row %s: retry failed unexpectedly", row.id());
                }
            }
        } catch (RuntimeException e) {
            LOGGER.warnf("Email reply sweep failed: %s", e.getMessage());
        }
        return attempted;
    }

    /**
     * Whether {@code now} sends mail as the same mailbox through the relay and
     * login {@code composed} did, and signs wherever {@code composed} was to: the
     * content of a held group reply may go on only through the transport it was
     * composed for.
     */
    static boolean sameTransport(EmailChannelSettings composed, EmailChannelSettings now) {
        if (composed == null || now == null) {
            return true;
        }
        String address = composed.address();
        return (address == null ? now.address() == null : address.equalsIgnoreCase(now.address()))
                && composed.usesGraph() == now.usesGraph()
                && (!composed.usesGraph() || composed.graphMailbox() != null && composed.graphMailbox().equalsIgnoreCase(now.graphMailbox()))
                && Objects.equals(composed.smtpOrigin(), now.smtpOrigin()) && Objects.equals(composed.connection(), now.connection())
                && (!composed.wantsSignature() || now.wantsSignature())
                && (composed.smimeSign() != EmailControl.SignMode.REQUIRED || now.smimeSign() == EmailControl.SignMode.REQUIRED);
    }

    void retry(LedgerEntry row, Instant now) {
        Optional<EmailIntegration> integration = directory.find(row.integrationId());
        if (UNCONFIRMED.equals(row.lastError())) {
            endUnconfirmed(row, integration.map(EmailIntegration::settings).orElse(null), now);
            return;
        }
        if (integration.isEmpty() || !integration.get().settings().replies()) {
            terminal(row, State.SUPPRESSED, NOT_CONVERSATION_MODE, "suppressed", now);
            return;
        }
        EmailChannelSettings settings = integration.get().settings();
        String[] ref = row.sourceRef() == null ? new String[0] : row.sourceRef().split("\\|", 3);
        ReplyKind kind = ref.length == 3 ? ReplyKind.fromId(ref[1]) : null;
        if (kind == null) {
            terminal(row, State.FAILED, CONTENT_UNAVAILABLE, "failed", now);
            return;
        }
        if (kind == ReplyKind.GROUP) {
            Request request = groupReplies.getIfPresent(row.id());
            if (request == null && heldForSignature(row)) {
                // Held for its signature, and its content lives only in the node that
                // wrote it: another node's sweep (or this node after a restart) cannot
                // send it, but failing it here would end a hold the owners were told
                // lasts until the certificate is fixed. Released to wait again, without
                // a new notice, so the writing node can send it; given up when the hold
                // ends, as any held reply.
                // The writing node gets its last retry at the end of the hold: a node
                // without the content gives up only one retry interval after that.
                if (now.isBefore(row.createdAt().plus(smimeMaxHold).plus(SMIME_HOLD))) {
                    releaseHeld(row, now);
                } else {
                    expireHold(row, settings, row.lastError(), now);
                }
                return;
            }
            if (request == null) {
                failTerminal(row, settings, CONTENT_UNAVAILABLE, now);
                return;
            }
            // The cached content was composed for the relay and the signing it was queued
            // under: an administrator who moved the integration to another relay (or
            // account), or relaxed signing, has not decided that old content goes there.
            if (!sameTransport(request.settings(), settings)) {
                failTerminal(row, settings, TRANSPORT_CHANGED, now);
                return;
            }
            // What every other reply gets on a retry: the recipient is chosen again under
            // the current settings (honorReplyTo switched off since, say), a reply whose
            // recipient that changes or refuses is not sent, and the mail is rendered
            // again, with the current sender name, under the row's own Message-ID.
            EmailReplyRecipients.Decision decision = EmailReplyRecipients.decide(row.integrationId(), settings, request.inbound(),
                    request.stepMail(), request.userId(),
                    EmailReplyAudience.readEveryReply(ledger, row.conversationId(), request.inbound().id()));
            if (!decision.allowed() || !AddressNormalizer.isSame(row.recipient(), decision.recipient())) {
                terminal(row, State.SUPPRESSED, RECIPIENT_REFUSED + (decision.allowed() ? "recipient_changed" : decision.refusal()), "refused", now);
                return;
            }
            List<String> cc = retryCopies(row, decision);
            Prepared prepared;
            try {
                String body = composer.body(settings, request.text(), request.stepMail());
                EmailReplyComposer.Thread thread = EmailReplyComposer.threadOf(request.stepMail(), request.inbound().wireMessageId());
                prepared = new Prepared(settings, composer.render(settings, row.recipient(), cc, thread, body, row.messageId()), cc, thread, body,
                        decision.audience() != null && decision.audience().capped());
            } catch (IllegalArgumentException | IllegalStateException e) {
                failTerminal(row, settings, "RENDER: " + truncate(e.getMessage()), now);
                return;
            }
            attempt(row, prepared, now);
            return;
        }
        Optional<LedgerEntry> inbound = ledger.findById(ref[0]);
        SimpleConversationMemorySnapshot snapshot = row.conversationId() == null ? null : readFull(row.conversationId());
        if (inbound.isEmpty() || snapshot == null) {
            failTerminal(row, settings, CONTENT_UNAVAILABLE, now);
            return;
        }
        Located located = new Located(inbound.get(), settings);
        Optional<Request> request = switch (kind) {
            case REPLY -> replyRequest(located, snapshot, ref[2]);
            case PAUSE -> snapshot.getConversationState() == ConversationState.AWAITING_HUMAN && ref[2].equals(currentPauseId(row.conversationId()))
                    ? pauseRequest(located, snapshot, ref[2])
                    : Optional.empty();
            case RESUME -> {
                // <verdict>[.<decision>].<text hash>, as resumeDiscriminator wrote it
                String[] parts = ref[2].split("\\.");
                // strict: a read that failed once must leave the row retryable, not suppress it
                yield resumeRequest(located, snapshot, parts[0], parts.length == 3 ? parts[1] : null, true);
            }
            default -> Optional.empty();
        };
        if (request.isEmpty()) {
            terminal(row, State.SUPPRESSED, kind == ReplyKind.PAUSE ? PAUSE_RESOLVED : CONTENT_UNAVAILABLE, "suppressed", now);
            return;
        }
        if (kind == ReplyKind.RESUME && !request.get().discriminator().equals(ref[2])) {
            // The row was written for another text than the conversation gives now (it
            // moved on, or the turn is under reply review): never send a different one.
            terminal(row, State.SUPPRESSED, CONTENT_UNAVAILABLE, "suppressed", now);
            return;
        }
        EmailReplyRecipients.Decision decision = EmailReplyRecipients.decide(row.integrationId(), settings, inbound.get(), request.get().stepMail(),
                request.get().userId(),
                EmailReplyAudience.readEveryReply(ledger, row.conversationId(), request.get().inbound().id()));
        if (!decision.allowed() || !AddressNormalizer.isSame(row.recipient(), decision.recipient())) {
            // The rules are applied again on every attempt: what was allowed when the row
            // was written may not be now (the settings changed).
            terminal(row, State.SUPPRESSED, RECIPIENT_REFUSED + (decision.allowed() ? "recipient_changed" : decision.refusal()), "refused", now);
            return;
        }
        List<String> cc = retryCopies(row, decision);
        Prepared prepared;
        try {
            String body = composer.body(settings, request.get().text(), request.get().stepMail());
            EmailReplyComposer.Thread thread = EmailReplyComposer.threadOf(request.get().stepMail(), inbound.get().wireMessageId());
            prepared = new Prepared(settings, composer.render(settings, row.recipient(), cc, thread, body, row.messageId()), cc, thread, body,
                    decision.audience() != null && decision.audience().capped());
        } catch (IllegalArgumentException | IllegalStateException e) {
            failTerminal(row, settings, "RENDER: " + truncate(e.getMessage()), now);
            return;
        }
        attempt(row, prepared, now);
    }

    private Optional<Request> replyRequest(Located located, SimpleConversationMemorySnapshot snapshot, String stepText) {
        int step;
        try {
            step = Integer.parseInt(stepText);
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
        var outputs = snapshot.getConversationOutputs();
        if (step < 0 || step >= outputs.size()) {
            return Optional.empty();
        }
        Map<String, Object> mail = EmailReplyThread.mailOf(outputs.get(step));
        // Every retry asks the review again: a row is only written after an approval,
        // and what is sent is the approved text, re-read from the step.
        String text = reviewedReplyText(outputs, step);
        if (mail == null || text == null || text.isBlank()) {
            return Optional.empty();
        }
        LedgerEntry inbound = located.inbound();
        return Optional.of(new Request(inbound.integrationId(), located.settings(), inbound, inbound.conversationId(), snapshot.getUserId(), mail,
                ReplyKind.REPLY, stepText, text));
    }

    private void terminal(LedgerEntry row, State state, String reason, String outcome, Instant now) {
        if (ledger.complete(row.id(), row.claimToken(), state, null, reason, now)) {
            metrics.reply(outcome);
            groupReplies.invalidate(row.id());
        }
    }

    private void failTerminal(LedgerEntry row, EmailChannelSettings settings, String reason, Instant now) {
        fail(row, settings, reason, now);
    }

    // --- Bounces -------------------------------------------------------------

    /**
     * A delivery status notification arrived at {@code integrationId}'s mailbox.
     * When it names a reply this integration sent and reports a permanent failure
     * for that reply's {@code To}, the row ends {@code FAILED} and the address is
     * suppressed; for one of its {@code Cc} recipients, only that address is
     * suppressed (and no longer counts as a participant) and the row stays
     * {@code SENT}. A delay is noted on the row. Anything else in the report is
     * ignored: it is untrusted mail.
     * <p>
     * A report counts only for an address {@code proven} accepts
     * ({@link DeliveryReportProof}). For any other a delay is ignored and a failure
     * is kept with that recipient of the reply, and the row is marked
     * {@link #BOUNCE_UNVERIFIED}, so that a person can decide about each of them
     * ({@link #confirmBounce}).
     *
     * @return what became of the report
     */
    public ReportOutcome applyDeliveryReport(String integrationId, DeliveryReport report, Predicate<String> proven, Instant now) {
        Optional<LedgerEntry> sent = reportedReply(integrationId, report);
        if (sent.isEmpty()) {
            return ReportOutcome.IGNORED;
        }
        LedgerEntry row = sent.get();
        boolean applied = false;
        Map<String, String> unproven = new LinkedHashMap<>();
        List<String> copies = null;
        for (DeliveryReport.Recipient block : report.recipients()) {
            String address = block.finalRecipient() == null ? null : AddressNormalizer.tryNormalize(block.finalRecipient()).orElse(null);
            if (address == null) {
                continue;
            }
            boolean isTo = AddressNormalizer.isSame(row.recipient(), address);
            if (!isTo) {
                if (copies == null) {
                    copies = storedCopies(row);
                }
                if (!copies.contains(address)) {
                    continue;
                }
            }
            String status = statusCode(block.status());
            if (block.isPermanentFailure() && !proven.test(address)) {
                unproven.putIfAbsent(address, status);
            } else if (block.isPermanentFailure() && !isTo) {
                applied |= copyBounced(integrationId, row, address, block, now);
                decided(row, address, COPY_BOUNCED + status, now);
            } else if (block.isPermanentFailure()) {
                if (ledger.transition(row.id(), State.SENT, State.FAILED, null, null, "BOUNCED: " + status, false, now)) {
                    metrics.reply("bounced");
                    audit(row, "bounced", null, "BOUNCED: " + status);
                }
                if (suppressions.suppress(integrationId, address, "bounce:" + status, now)) {
                    metrics.suppressed("bounce");
                    LOGGER.infof("Email integration %s: address %s suppressed after a permanent bounce (%s)", sanitize(integrationId),
                            recipientPseudonym(address), sanitize(status));
                }
                decided(row, address, null, now);
                applied = true;
            } else if (isTo && block.isTransientFailure() && proven.test(address)) {
                // A delay must not cover up a failure that waits for somebody to look at it.
                if (!BOUNCE_UNVERIFIED.equals(row.notice())) {
                    ledger.transition(row.id(), State.SENT, State.SENT, null, null, "DELAYED: " + status, false, now);
                }
                applied = true;
            }
        }
        boolean waiting = false;
        for (Map.Entry<String, String> failure : unproven.entrySet()) {
            if (suppressions.isSuppressed(integrationId, failure.getKey())) {
                // Nothing to decide (any more): mail to that address is stopped already. The
                // report stays unproven, so the row does not call it a bounce.
                decided(row, failure.getKey(), null, now);
                applied = true;
            } else {
                noteUnproven(integrationId, row, failure.getKey(), failure.getValue());
                waiting = true;
            }
        }
        if (waiting) {
            // The decisions are kept per recipient, whatever became of the row. The row
            // only says that there are some: as its reason while the reply counts as
            // sent, and as its notice in any state.
            markPendingBounces(row, null, now);
            return ReportOutcome.UNVERIFIED;
        }
        return applied ? ReportOutcome.APPLIED : ReportOutcome.IGNORED;
    }

    /**
     * Keeps, for one recipient of {@code row}, that a report nothing proves calls
     * it undeliverable. One such note per recipient, so no number of reports makes
     * more of them than the reply has recipients.
     */
    private void noteUnproven(String integrationId, LedgerEntry row, String address, String status) {
        boolean noted = ledger.notePendingBounce(row.id(), address, status);
        if (!noted && AddressNormalizer.isSame(row.recipient(), address)
                && ledger.findReplyRecipients(row.id()).stream().noneMatch(r -> address.equals(r.address()))) {
            // A reply queued by a node that died before it recorded the recipients.
            ledger.addReplyRecipients(recipientsOf(row, List.of()));
            noted = ledger.notePendingBounce(row.id(), address, status);
        }
        if (noted) {
            metrics.reply("bounce_unverified");
            LOGGER.infof("Email integration %s: a report says that reply %s could not be delivered to %s (%s), but nothing proves who wrote "
                    + "it; mail to that address goes on. The mail log offers to stop it", sanitize(integrationId), row.id(),
                    recipientPseudonym(address), sanitize(status));
        }
    }

    /**
     * Mail to {@code address} is stopped, so nothing about it waits on {@code row}
     * any more. Once no other recipient waits either, a reply that counts as sent
     * says {@code reason}.
     */
    private void decided(LedgerEntry row, String address, String reason, Instant now) {
        ledger.clearPendingBounce(row.id(), address);
        markPendingBounces(row, reason, now);
    }

    /**
     * Makes the notice and the reason of {@code row} say whether a recipient waits
     * for a decision. A report and an administrator can do this at the same time,
     * and these are several writes. Each of them changes the recipients first and
     * reads them again after its last write here, so whoever writes last leaves a
     * row that agrees with them. Another round takes another decision or report in
     * between.
     *
     * @param reason
     *            what a sent reply says once nobody waits; null for nothing new
     */
    private void markPendingBounces(LedgerEntry row, String reason, Instant now) {
        List<ReplyRecipient> pending = pendingBounces(row);
        boolean waiting;
        do {
            waiting = !pending.isEmpty();
            if (waiting) {
                ledger.setNotice(row.id(), BOUNCE_UNVERIFIED, now);
                String proven = reason != null ? reason : ledger.findById(row.id()).map(EmailReplySender::copyBounce).orElse(null);
                ledger.transition(row.id(), State.SENT, State.SENT, null, null, BOUNCE_UNVERIFIED + ": "
                        + statusCode(pending.getFirst().pendingBounce()) + (proven == null ? "" : "; " + proven), false, now);
            } else {
                clearBounceMarker(row, reason, now);
            }
            pending = pendingBounces(row);
        } while (waiting == pending.isEmpty());
    }

    private void clearBounceMarker(LedgerEntry row, String reason, Instant now) {
        LedgerEntry current = ledger.findById(row.id()).orElse(null);
        if (current == null) {
            return;
        }
        if (BOUNCE_UNVERIFIED.equals(current.notice())) {
            ledger.setNotice(row.id(), null, now);
        }
        boolean marked = BOUNCE_UNVERIFIED.equals(IEmailMessageLedger.reasonCategory(current.lastError()));
        if (marked || reason != null) {
            ledger.transition(row.id(), State.SENT, State.SENT, null, null, reason != null ? reason : copyBounce(current), false, now);
        }
    }

    /**
     * The proven bounce of a copy that {@code row} names, alone or behind the
     * marker; null when it names none. The role of a copy does not tell: one that
     * the policy left out of a retry has the same.
     */
    private static String copyBounce(LedgerEntry row) {
        int at = row.lastError() == null ? -1 : row.lastError().indexOf(COPY_BOUNCED);
        return at < 0 ? null : row.lastError().substring(at);
    }

    private List<ReplyRecipient> pendingBounces(LedgerEntry row) {
        return ledger.findPendingBounces(List.of(row.id()));
    }

    /** What {@link #applyDeliveryReport} did. */
    public enum ReportOutcome {
        /** It is about nothing this integration sent. */
        IGNORED,
        /** The reply's row or the suppression list was brought up to date. */
        APPLIED,
        /** It says an address failed, without proof; noted for a person. */
        UNVERIFIED
    }

    /**
     * The reason category, and the notice, of a reply that a delivery report calls
     * undeliverable for a recipient, when nothing proves who wrote that report.
     */
    public static final String BOUNCE_UNVERIFIED = "BOUNCE_UNVERIFIED";

    private static final String COPY_BOUNCED = "CC_BOUNCED: ";

    /**
     * An administrator confirms what an unproven report said about one recipient of
     * the reply {@code rowId}: that address gets no more mail from this
     * integration, exactly as after a proven report. What was reported about the
     * reply's other recipients still waits.
     *
     * @param recipient
     *            the address the administrator saw
     * @return the suppressed address, or empty when nothing waits for that
     *         recipient of that row
     */
    public Optional<String> confirmBounce(String integrationId, String rowId, String recipient, Instant now) {
        LedgerEntry row = ledger.findById(rowId).filter(r -> integrationId.equals(r.integrationId()) && r.kind() == Kind.REPLY).orElse(null);
        String address = recipient == null ? null : AddressNormalizer.tryNormalize(recipient).orElse(null);
        if (row == null || address == null) {
            return Optional.empty();
        }
        ReplyRecipient pending = pendingBounces(row).stream().filter(r -> address.equals(r.address())).findFirst().orElse(null);
        if (pending == null) {
            return Optional.empty();
        }
        String status = statusCode(pending.pendingBounce());
        if (suppressions.suppress(integrationId, address, "confirmed:" + status, now)) {
            metrics.suppressed("confirmed");
        }
        if (AddressNormalizer.isSame(row.recipient(), address)) {
            ledger.transition(row.id(), State.SENT, State.FAILED, null, null, "BOUNCED: " + status, false, now);
        } else {
            ledger.markReplyRecipientBounced(row.id(), address);
        }
        decided(row, address, AddressNormalizer.isSame(row.recipient(), address) ? null : COPY_BOUNCED + status, now);
        audit(row, "bounced", null, "BOUNCED: " + status);
        LOGGER.infof("Email integration %s: an administrator stopped mail to %s after an unproven delivery report on reply %s",
                sanitize(integrationId), recipientPseudonym(address), row.id());
        return Optional.of(address);
    }

    /**
     * A permanent failure for one {@code Cc} of {@code row}: that address is
     * suppressed and no longer counts as a participant, the reply itself stays
     * {@code SENT}. Its entry is kept as {@code BOUNCED}, not deleted: the thread
     * still holds the address, and only that entry lets an erasure or export find
     * the thread.
     */
    private boolean copyBounced(String integrationId, LedgerEntry row, String address, DeliveryReport.Recipient block, Instant now) {
        String status = statusCode(block.status());
        // Suppress first: were the suppression to fail after the record was removed, a
        // later report could not find the address again and it would be copied anew.
        if (suppressions.suppress(integrationId, address, "bounce:" + status, now)) {
            metrics.suppressed("bounce");
            metrics.reply("cc_bounced");
            LOGGER.infof("Email integration %s: Cc address %s of reply %s suppressed after a permanent bounce (%s)", sanitize(integrationId),
                    recipientPseudonym(address), row.id(), sanitize(status));
        }
        ledger.markReplyRecipientBounced(row.id(), address);
        return true;
    }

    /**
     * Whether {@link #applyDeliveryReport} would look at this report at all: it
     * names a reply this integration sent, and that reply's recipient or one of its
     * copies. Reads only.
     */
    public boolean namesSentReply(String integrationId, DeliveryReport report) {
        Optional<LedgerEntry> sent = reportedReply(integrationId, report);
        if (sent.isEmpty()) {
            return false;
        }
        for (DeliveryReport.Recipient block : report.recipients()) {
            String address = block.finalRecipient() == null ? null : AddressNormalizer.tryNormalize(block.finalRecipient()).orElse(null);
            if (address != null && (AddressNormalizer.isSame(sent.get().recipient(), address) || storedCopies(sent.get()).contains(address))) {
                return true;
            }
        }
        return false;
    }

    /**
     * The reply row {@code report} is about, if it is one this integration sent.
     */
    private Optional<LedgerEntry> reportedReply(String integrationId, DeliveryReport report) {
        if (report == null || report.originalMessageId() == null) {
            return Optional.empty();
        }
        String original = MessageIds.parseFirst(report.originalMessageId()).orElse(report.originalMessageId().strip());
        Optional<LedgerEntry> sent = ledger.findByMessage(integrationId, Direction.OUT, original);
        if (sent.isEmpty() || sent.get().kind() != Kind.REPLY || sent.get().recipient() == null) {
            return Optional.empty();
        }
        return sent;
    }

    /**
     * The leading enhanced status code of a report's {@code Status} field, or
     * {@code ?}. A reply's recipient can mail EDDI a delivery report of its own
     * making, so the field is untrusted text, and what is kept here is shown to
     * every editor of the integration and to the Platform Operator (the mail log's
     * {@code reason}): a code, never the sender's words.
     */
    static String statusCode(String status) {
        if (status == null) {
            return "?";
        }
        Matcher matcher = ENHANCED_STATUS.matcher(status.strip());
        return matcher.lookingAt() ? matcher.group(1) : "?";
    }

    // --- Reading the conversation --------------------------------------------

    /**
     * The detailed conversation, or null when it is gone. A store that cannot be
     * read throws: a reply row's retry then lets its lease run out and tries again
     * instead of failing for good, and a reply rebuild reports failure.
     */
    private SimpleConversationMemorySnapshot readFull(String conversationId) {
        try {
            return conversationService.readConversation(conversationId, true, false, List.of());
        } catch (ResourceNotFoundException e) {
            LOGGER.debugf("Conversation %s is gone; no reply is built from it", sanitize(conversationId));
            return null;
        } catch (ResourceStoreException e) {
            throw new IllegalStateException("Could not read conversation " + conversationId + " for a reply", e);
        }
    }

    /**
     * The conversation's current pause id, or null when the conversation is gone. A
     * store that cannot be read is not "no pause": it throws, so the PAUSE row's
     * lease runs out and it is retried, and a reply rebuild reports failure,
     * instead of a live pause notice being suppressed for good.
     */
    private String currentPauseId(String conversationId) {
        try {
            ConversationMemorySnapshot stored = conversationService.getConversationMemorySnapshot(conversationId);
            return stored == null ? null : HitlDecision.pauseIdOf(stored.getHitlPausedAt());
        } catch (ResourceNotFoundException e) {
            return null;
        } catch (ResourceStoreException e) {
            throw new IllegalStateException("Could not read conversation " + conversationId + " to check its pause", e);
        }
    }

    /**
     * The conversation's outputs as a notice to the mail's sender may carry them:
     * for a tool pause, without the pending message and the model's narration of
     * the gated message ({@link EmailPauseNotice#withoutPauseText}). Read from the
     * stored conversation, because the conversation read's names-only batch holds
     * neither the effective config nor the narration; a batch persisted without its
     * effective config is matched against the agent's own {@code toolApprovals}.
     * When the stored conversation cannot be read, the paused step's text is left
     * out.
     */
    List<ConversationOutput> senderOutputs(SimpleConversationMemorySnapshot snapshot) {
        return senderOutputs(snapshot, false);
    }

    /**
     * As {@link #senderOutputs(SimpleConversationMemorySnapshot)}; with
     * {@code strict} a failed read of the stored conversation is thrown instead of
     * answered with the fallback, for a retry that compares the rebuilt text with a
     * queued row: the fallback text differs from the one queued, so the row would
     * be suppressed for good by a read that only failed once.
     */
    List<ConversationOutput> senderOutputs(SimpleConversationMemorySnapshot snapshot, boolean strict) {
        var outputs = snapshot.getConversationOutputs();
        if (!EmailPauseNotice.isToolPause(snapshot.getHitlPauseType())) {
            return outputs;
        }
        try {
            ConversationMemorySnapshot stored = conversationService.getConversationMemorySnapshot(snapshot.getConversationId());
            if (stored == null || stored.getHitlPendingToolCalls() == null) {
                return EmailPauseNotice.withoutPausedStepText(outputs, snapshot.getHitlPauseType());
            }
            // The two reads are not one: a reviewer may have approved this pause and the
            // turn reached the next one in between. The stored batch then belongs to the
            // other pause, and filtering this pause's step with it can leave the gated
            // call's narration in the mail. Fail closed: the paused step's text is left
            // out.
            if (!Objects.equals(HitlDecision.pauseIdOf(stored.getHitlPausedAt()), HitlDecision.pauseIdOf(snapshot.getHitlPausedAt()))) {
                return EmailPauseNotice.withoutPausedStepText(outputs, snapshot.getHitlPauseType());
            }
            var batch = stored.getHitlPendingToolCalls();
            ToolApprovalsConfig agentToolApprovals = batch.getEffectiveToolApprovals() == null
                    ? agentToolApprovals(stored.getAgentId(), stored.getAgentVersion(), strict)
                    : null;
            return EmailPauseNotice.withoutPauseText(outputs, snapshot.getHitlPauseType(), batch, agentToolApprovals);
        } catch (Exception e) {
            LOGGER.debugf("Conversation %s could not be read for its pause: %s", sanitize(snapshot.getConversationId()), e.getMessage());
            if (strict) {
                throw new IllegalStateException("Conversation " + snapshot.getConversationId() + " could not be read to rebuild its reply", e);
            }
            return EmailPauseNotice.withoutPausedStepText(outputs, snapshot.getHitlPauseType());
        }
    }

    /**
     * The agent version's own {@code toolApprovals}, or null when it cannot be read
     * (thrown instead when {@code strict}).
     */
    private ToolApprovalsConfig agentToolApprovals(String agentId, Integer agentVersion, boolean strict) {
        if (agentStore == null || !agentStore.isResolvable() || agentId == null || agentVersion == null) {
            return null;
        }
        try {
            AgentConfiguration agent = agentStore.get().read(agentId, agentVersion);
            return agent == null || agent.getHitlConfig() == null ? null : agent.getHitlConfig().getToolApprovals();
        } catch (Exception e) {
            if (strict) {
                throw new IllegalStateException("Agent " + agentId + " could not be read to rebuild a reply", e);
            }
            return null;
        }
    }

    /**
     * The pause reason the agent designer configured, when it is this pause — never
     * one that names a gated tool ({@link EmailPauseNotice#senderReason}).
     */
    private String pauseReason(String conversationId, String pauseId) {
        try {
            ConversationMemorySnapshot stored = conversationService.getConversationMemorySnapshot(conversationId);
            if (stored == null || !pauseId.equals(HitlDecision.pauseIdOf(stored.getHitlPausedAt()))) {
                return null;
            }
            var batch = stored.getHitlPendingToolCalls();
            ToolApprovalsConfig agentToolApprovals = batch != null && batch.getEffectiveToolApprovals() == null
                    ? agentToolApprovals(stored.getAgentId(), stored.getAgentVersion(), false)
                    : null;
            return EmailPauseNotice.senderReason(stored.getHitlPauseReason(), stored.getHitlPauseType(), batch, agentToolApprovals);
        } catch (Exception e) {
            return null;
        }
    }

    // --- Keys, audit ---------------------------------------------------------

    /**
     * The reply's idempotency key: conversation, the step it answers — the mail's
     * ledger row and the step's index (or the pause, or the continuation) — and the
     * kind. The mail's row is part of the step's identity because an index alone
     * repeats after an undo. A group reply has no conversation id until its
     * discussion is known, so it is keyed by the mail alone. A digest, so the key
     * holds nothing readable.
     */
    static String idempotencyKey(String conversationId, String inboundId, ReplyKind kind, String discriminator) {
        String conversation = kind == ReplyKind.GROUP ? "" : String.valueOf(conversationId);
        return "reply:" + sha256("REPLY\n" + conversation + "\n" + inboundId + "\n" + kind.id() + "\n" + discriminator);
    }

    /**
     * {@code <inbound row id>|<kind>|<discriminator>}: what a retry rebuilds from.
     */
    static String sourceRef(String inboundId, ReplyKind kind, String discriminator) {
        return inboundId + "|" + kind.id() + "|" + discriminator;
    }

    private void notifyOwners(String integrationId, EmailChannelSettings settings, EmailOwnerNotifier.Reason reason, Instant now) {
        try {
            String name = directory.find(integrationId).map(i -> i.configuration().getName()).orElse(null);
            ownerNotifier.notifyOnce(integrationId, name, settings, reason, now);
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not notify the owners of email integration %s: %s", sanitize(integrationId), e.getMessage());
        }
    }

    /**
     * One audit entry per sent, failed or bounced reply: integration, kind,
     * outcome, Message-ID, ledger row, the recipient's domain and
     * {@linkplain #recipientPseudonym pseudonym} — never the address (the audit
     * ledger is write-once) and never the body.
     */
    private void audit(LedgerEntry row, String outcome, String providerResponse, String error) {
        audit(row, outcome, providerResponse, error, null);
    }

    /** Most {@code Cc} domains one audit entry names. */
    static final int MAX_AUDITED_CC_DOMAINS = 10;

    /**
     * {@link #audit(LedgerEntry, String, String, String)}, plus for a reply with
     * copies their count and (at most {@value #MAX_AUDITED_CC_DOMAINS}) domains —
     * never their addresses or pseudonyms.
     */
    private void audit(LedgerEntry row, String outcome, String providerResponse, String error, List<String> cc) {
        if (auditLedger == null || !auditLedger.isResolvable()) {
            return;
        }
        try {
            AuditLedgerService service = auditLedger.get();
            if (!service.isEnabled()) {
                return;
            }
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("integrationId", row.integrationId());
            detail.put("kind", row.kind().name());
            String[] ref = row.sourceRef() == null ? new String[0] : row.sourceRef().split("\\|", 3);
            if (ref.length == 3) {
                detail.put("replyKind", ref[1]);
            }
            detail.put("outcome", outcome);
            detail.put("recipientPseudonym", recipientPseudonym(row.recipient()));
            detail.put("recipientDomain", IEmailSuppressionStore.domainOf(row.recipient()));
            detail.put("messageId", row.messageId());
            detail.put("ledgerId", row.id());
            detail.put("attempts", row.attempts());
            if (providerResponse != null) {
                detail.put("providerResponse", providerResponse);
            }
            if (error != null) {
                detail.put("error", error);
            }
            if (cc != null && !cc.isEmpty()) {
                detail.put("ccCount", cc.size());
                LinkedHashSet<String> domains = new LinkedHashSet<>();
                for (String address : cc) {
                    if (domains.size() < MAX_AUDITED_CC_DOMAINS) {
                        domains.add(IEmailSuppressionStore.domainOf(address));
                    }
                }
                detail.put("ccDomains", List.copyOf(domains));
            }
            service.submit(new AuditEntry(UUID.randomUUID().toString(), row.conversationId(), null, null, null, null, -1, "email.reply", "email", -1,
                    0L, Map.of(), detail, null, null, List.of(), 0.0, Instant.now(), null, null));
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not audit reply %s: %s", row.id(), e.getMessage());
        }
    }

    /**
     * The recipient as {@link GdprPseudonymizer} names it: keyed (or salted per
     * deployment), so a reader of the audit ledger or the logs cannot confirm an
     * address by hashing a list of candidates, as an unkeyed hash beside its domain
     * would allow — unless the deployment has neither a key nor a salt, where the
     * pseudonymizer falls back to an unsalted hash. The same token HITL
     * notifications and refused-mail audits write for that address — but not the
     * one GDPR erasure writes, which pseudonymises the user id (for a per-sender
     * identity {@code email:<integrationId>:<address>}), not the bare address.
     */
    private String recipientPseudonym(String recipient) {
        return pseudonymizer.pseudonymFor(AddressNormalizer.lowerCase(recipient));
    }

    static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private static String truncate(String value) {
        if (value == null) {
            return "";
        }
        String flat = value.replace('\r', ' ').replace('\n', ' ');
        return flat.length() <= 300 ? flat : flat.substring(0, 300) + "…";
    }

    /** Package-private for tests: whether a group reply is cached for retries. */
    boolean holdsGroupReply(String rowId) {
        return groupReplies.getIfPresent(rowId) != null;
    }

    /**
     * Runs the group-reply cache's pending maintenance (eviction included) now, so
     * a test can count what the bound left.
     */
    void cleanUpGroupReplies() {
        groupReplies.cleanUp();
    }
}
