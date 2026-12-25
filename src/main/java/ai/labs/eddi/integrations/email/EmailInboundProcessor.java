/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.configs.channels.model.EmailChannelSettings;
import ai.labs.eddi.configs.channels.model.EmailControl;
import ai.labs.eddi.integrations.email.reply.EmailReplyRecipients;
import ai.labs.eddi.configs.channels.model.EmailSendOut;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IConversationService.AgentNotReadyException;
import ai.labs.eddi.engine.api.IConversationService.ConversationAwaitingApprovalException;
import ai.labs.eddi.engine.api.IConversationService.ConversationEndedException;
import ai.labs.eddi.engine.api.IGroupConversationService;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.gdpr.GdprPseudonymizer;
import ai.labs.eddi.engine.gdpr.ProcessingRestrictedException;
import ai.labs.eddi.engine.mail.AddressNormalizer;
import ai.labs.eddi.engine.mail.InboundMail;
import ai.labs.eddi.engine.mail.MailAddress;
import ai.labs.eddi.engine.mail.MailAttachment;
import ai.labs.eddi.engine.mail.MailAuthentication;
import ai.labs.eddi.engine.mail.MailLimits;
import ai.labs.eddi.engine.mail.MailParseException;
import ai.labs.eddi.engine.mail.MentionExtractor;
import ai.labs.eddi.engine.mail.MentionExtractor.MentionHit;
import ai.labs.eddi.engine.mail.MessageIds;
import ai.labs.eddi.engine.mail.MimeMessageParser;
import ai.labs.eddi.engine.mail.QuoteStripper;
import ai.labs.eddi.engine.mail.SenderAuthenticator;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.security.EmailApprovalGate;
import ai.labs.eddi.engine.security.EmailReplyReview;
import ai.labs.eddi.engine.security.SendOutGrant;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.engine.security.TurnToolCeiling;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.model.TurnError;
import ai.labs.eddi.engine.tenancy.QuotaExceededException;
import ai.labs.eddi.engine.triggermanagement.IUserConversationStore;
import ai.labs.eddi.engine.triggermanagement.model.UserConversation;
import ai.labs.eddi.integrations.email.EmailAddressing.Addressing;
import ai.labs.eddi.integrations.email.EmailOwnerNotifier.Reason;
import ai.labs.eddi.integrations.email.EmailTargetRouting.RouteDecision;
import ai.labs.eddi.integrations.email.ledger.IEmailMailboxStateStore;
import ai.labs.eddi.integrations.email.ledger.EmailReviewState;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.Direction;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.Kind;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.LedgerEntry;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.State;
import ai.labs.eddi.integrations.email.transport.MailTransport.MailboxMessage;
import ai.labs.eddi.integrations.email.reply.EmailReplyAudience;
import ai.labs.eddi.integrations.email.reply.EmailReplySender;
import ai.labs.eddi.integrations.email.sendout.EmailSendOutService;
import ai.labs.eddi.integrations.email.transport.MailboxException;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink;
import ai.labs.eddi.integrations.email.reply.DeliveryReportProof;
import ai.labs.eddi.integrations.email.reply.EmailReplySender.ReportOutcome;
import ai.labs.eddi.integrations.email.reply.EmailReplyThread;
import ai.labs.eddi.modules.rag.ConnectionFailure;
import ai.labs.eddi.modules.templating.ITemplatingEngine;
import io.micrometer.core.instrument.MeterRegistry;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Predicate;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Turns one polled mail into (at most) one agent turn, in trigger mode (email
 * plan §6, §9, §11–§14). Nothing here ever sends mail to a sender.
 * <p>
 * <b>The order is the security model.</b>
 * <ol>
 * <li>The ledger row is written ({@code RECEIVED}, a conditional insert on
 * {@code (integration, IN, Message-ID)}) before anything else happens to the
 * mail, so a re-poll, a second node or a restart sees it. The mailbox is marked
 * processed only after this method returns {@link Disposition#SETTLED}, that
 * is, after the row is written.</li>
 * <li>Sender authentication (DKIM + DMARC alignment). A {@code temporary}
 * verdict (DNS trouble) defers the mail — it stays unmarked and is retried —
 * rather than treating the sender as unauthenticated.</li>
 * <li>Loop guard, blocklist (the integration's own address always), allowlist,
 * then {@code requireAuthentication}: refusals are recorded ({@code REFUSED}
 * with the reason), counted, and never answered.</li>
 * <li>Addressing (email v2 plan §7): with {@code actWhen: addressed} a mail
 * that does not address the integration is refused {@code not_addressed}. Then
 * the route ({@link EmailTargetRouting}) and the target's
 * {@code allowedSenders}. Both read the signed view only.</li>
 * <li>Budgets: the integration's daily cost budget, the per-sender daily turns,
 * tenant quotas. Over a limit the mail stays in the mailbox for later and the
 * owners hear about it once a day ({@link EmailOwnerNotifier}).</li>
 * <li>Identity (§9): authenticated → {@code email:<id>:<address>} or
 * {@code email:<id>}; unauthenticated (only with
 * {@code requireAuthentication: false}) → a one-off {@code email-anon:} id with
 * no memory, never correlated with anything.</li>
 * <li>The claim {@code RECEIVED → CLAIMED} (conditional). Nothing has left EDDI
 * yet, so a claim whose node died is given back after its deadline and the mail
 * — still unmarked in the polled folder, the cursor held before it — is fetched
 * and processed again. Then the point of no return
 * {@code CLAIMED → TURN_SUBMITTED}, immediately before the conversation is
 * started (its {@code CONVERSATION_START} turn may call tools) or the turn is
 * submitted. A crash after that never runs the mail a second time: a re-poll
 * only marks it, and the stranded sweep resolves the row
 * ({@link EmailInboundSweeper}).</li>
 * </ol>
 * <b>Mail is data.</b> The turn's input is the author's {@code inputTemplate}
 * rendered by the restricted runtime engine with the mail as its data; nothing
 * from the mail is ever parsed as a template.
 * <p>
 * <b>Conversation mode</b> (email plan §11) adds three things, and only behind
 * {@link EmailChannelSettings#replies()}: a mail answering one of the
 * integration's own replies (its {@code In-Reply-To} / {@code References} name
 * a Message-ID the ledger records) continues that reply's conversation — when
 * the authenticated sender is the one who started it, or, with
 * {@code threadParticipants: anyAuthenticatedParticipant}, an address a reply
 * in it went to; anyone else starts their own. A finished turn hands its output
 * to {@link EmailReplySender} before the row is closed. And a delivery report
 * for a reply this integration sent updates that reply and the suppression
 * list. Trigger mode never reaches any of them: it sends nothing.
 * <p>
 * <b>Replies to the thread</b> (email v2 plan §9, {@code replyAudience:
 * thread}): every conversation runs as the thread's {@code email-thread:}
 * identity, which has no long-term memory, and is found by a key of the thread
 * alone — but only a participant (the conversation's first sender, or an
 * address one of its replies was sent to, {@code Cc} included) continues it, on
 * every path that finds one. Anyone else gets a conversation of their own under
 * a key and identity that name their address. The turn's context carries
 * {@code mail.audience}: who will read the answer.
 */
@ApplicationScoped
public class EmailInboundProcessor {

    private static final Logger LOGGER = Logger.getLogger(EmailInboundProcessor.class);

    /** Context key of the mail map. */
    public static final String MAIL_CONTEXT_KEY = "mail";
    /** Context key naming the integration. */
    public static final String INTEGRATION_CONTEXT_KEY = "emailIntegration";

    /** What the poller does with the message next. */
    public enum Disposition {
        /** Recorded for good (done, refused, or claimed): mark it processed. */
        SETTLED,
        /** Leave it unmarked; a later poll retries it. */
        DEFERRED,
        /** Leave it unmarked and stop this poll's batch (a budget or quota is hit). */
        STOP,
        /**
         * Held for a reviewer (v3 plan §7.2): recorded for good like {@link #SETTLED} —
         * the cursor advances past it — and marked processed, moved to the Held folder
         * when processed mail is moved.
         */
        HELD
    }

    /** Everything the processor needs about the integration a mail arrived on. */
    public record IntegrationContext(String integrationId, ChannelIntegrationConfiguration integration, EmailChannelSettings settings,
            Set<String> otherIntegrationAddresses) {
    }

    /** Attachments stored per mail at most. */
    static final int MAX_STORED_ATTACHMENTS = 20;

    /** Claims before a mail whose turn keeps failing to start is refused. */
    static final int MAX_ATTEMPTS = 5;

    /** The longest pause before a mail that failed unexpectedly is tried again. */
    static final Duration MAX_RETRY = Duration.ofHours(1);

    /** How often processing a mail failed unexpectedly, since when. */
    private record Failures(int attempts, Instant first, Instant nextAttempt) {
        static Failures next(Failures before, Instant now) {
            int attempts = before == null ? 1 : before.attempts() + 1;
            Duration pause = RETRY_SHORT.multipliedBy(attempts);
            return new Failures(attempts, before == null ? now : before.first(), now.plus(pause.compareTo(MAX_RETRY) < 0 ? pause : MAX_RETRY));
        }
    }

    /**
     * By the place of the mail. Kept by this node only: another one, or this one
     * after a restart, starts to count again.
     */
    private final Cache<String, Failures> failures = Caffeine.newBuilder().maximumSize(10_000).expireAfterWrite(Duration.ofDays(1)).build();

    /**
     * When this node last started a turn, by integration: proof that its settings
     * and stores work.
     */
    private final Cache<String, Instant> lastTurn = Caffeine.newBuilder().maximumSize(10_000).expireAfterWrite(Duration.ofDays(30)).build();

    /**
     * How long a failing mail is kept while no other mail of the integration starts
     * a turn either: a setting may be broken.
     */
    static final Duration MAX_SETTING_FAILURE = Duration.ofDays(3);

    private static final String REASON_AUTH_TEMPORARY = "auth_temporary";

    /** How long a temporary authentication result may defer a mail. */
    static final Duration MAX_TEMPORARY_DEFERRAL = Duration.ofDays(1);

    /**
     * The refusal of a mail that is unauthenticated only because of a MIME preamble
     * under an unsigned {@code Content-Type}.
     */
    static final String REASON_MULTIPART_PREAMBLE = "unauthenticated:multipart_preamble";

    static final Duration RETRY_SHORT = Duration.ofMinutes(5);
    /**
     * How soon a mail waiting for its sender's approved first mail is looked at.
     */
    static final Duration RETRY_APPROVED_CONTACT = Duration.ofSeconds(30);
    /** How long after its arrival a mail waits for that at most. */
    static final Duration MAX_APPROVED_CONTACT_WAIT = Duration.ofMinutes(15);
    static final Duration RETRY_BUDGET = Duration.ofMinutes(15);

    private final IEmailMessageLedger ledger;
    private final IEmailMailboxStateStore stateStore;
    private final MimeMessageParser parser;
    private final SenderAuthenticator authenticator;
    private final IConversationService conversationService;
    private final IGroupConversationService groupConversationService;
    private final IUserConversationStore userConversationStore;
    private final ITemplatingEngine templatingEngine;
    private final Instance<IAttachmentStore> attachmentStore;
    private final EmailOwnerNotifier ownerNotifier;
    /**
     * Characters of a mail's HTML handed to the HTML parser
     * ({@link MailLimits#maxHtmlCharacters()}). Field-injected so the constructor
     * stays the one the tests use.
     */
    @ConfigProperty(name = "eddi.email.max-html-characters", defaultValue = "2097152")
    int maxHtmlCharacters = MailLimits.DEFAULT_MAX_HTML_CHARACTERS;

    /**
     * Characters of a mail's plain text that are read
     * ({@link MailLimits#maxPlainCharacters()}).
     */
    @ConfigProperty(name = "eddi.email.max-plain-characters", defaultValue = "1000000")
    int maxPlainCharacters = MailLimits.DEFAULT_MAX_PLAIN_CHARACTERS;

    /** Conversation mode's replies, and the delivery reports for them. */
    private final EmailReplySender replies;
    /** Records refused mail by reason category (email plan §17). */
    private final Instance<AuditLedgerService> auditLedger;
    /** Names a refused mail's sender in the audit ledger. */
    private final GdprPseudonymizer pseudonymizer;
    private final EmailMetrics metrics;

    /**
     * Recognises the integration's own self-test mail. Field-injected so the
     * constructor stays the one the tests use; absent, no mail is a self-test.
     */
    @Inject
    Instance<EmailSelfTest> selfTest;

    private final Duration strandedAfter;
    private final Duration retention;

    @Inject
    public EmailInboundProcessor(IEmailMessageLedger ledger, IEmailMailboxStateStore stateStore, MimeMessageParser parser,
            SenderAuthenticator authenticator, IConversationService conversationService, IGroupConversationService groupConversationService,
            IUserConversationStore userConversationStore, ITemplatingEngine templatingEngine, Instance<IAttachmentStore> attachmentStore,
            EmailOwnerNotifier ownerNotifier, EmailReplySender replies, Instance<AuditLedgerService> auditLedger, GdprPseudonymizer pseudonymizer,
            MeterRegistry meterRegistry, @ConfigProperty(name = "eddi.email.inbound.stranded-after", defaultValue = "30m") Duration strandedAfter,
            @ConfigProperty(name = "eddi.email.ledger-retention", defaultValue = "30d") Duration retention) {
        this.ledger = ledger;
        this.stateStore = stateStore;
        this.parser = parser;
        this.authenticator = authenticator;
        this.conversationService = conversationService;
        this.groupConversationService = groupConversationService;
        this.userConversationStore = userConversationStore;
        this.templatingEngine = templatingEngine;
        this.attachmentStore = attachmentStore;
        this.ownerNotifier = ownerNotifier;
        this.replies = replies;
        this.auditLedger = auditLedger;
        this.pseudonymizer = pseudonymizer;
        this.metrics = new EmailMetrics(meterRegistry);
        this.strandedAfter = strandedAfter == null || strandedAfter.isNegative() || strandedAfter.isZero() ? Duration.ofMinutes(30) : strandedAfter;
        this.retention = retention == null || retention.isNegative() || retention.isZero() ? Duration.ofDays(30) : retention;
    }

    Duration strandedAfter() {
        return strandedAfter;
    }

    /**
     * Processes one message. An unexpected error concerns that mail only: it is
     * tried again, and after {@value #MAX_ATTEMPTS} times refused as
     * {@code failed:<exception>} ({@link #givenUp}), so the mailbox goes on. Throws
     * for an outage, which concerns every mail and counts against none.
     */
    public Disposition process(IntegrationContext ctx, MailboxMessage message, Instant now) {
        String place = message.ledgerRowId() != null ? message.ledgerRowId() : message.sourceRef();
        String key = place == null ? null : ctx.integrationId() + "\n" + place;
        Failures before = key == null ? null : failures.getIfPresent(key);
        if (before != null && before.nextAttempt().isAfter(now)) {
            count(ctx, EmailMetrics.DEFERRED);
            return Disposition.DEFERRED;
        }
        try {
            return processOnce(ctx, message, now);
        } catch (RuntimeException e) {
            if (key == null) {
                throw e;
            }
            return failed(ctx, message, key, Failures.next(before, now), e, now);
        }
    }

    /**
     * Whether a mail that failed this often is given up: when another mail started
     * a turn meanwhile, so that the settings work, or after
     * {@link #MAX_SETTING_FAILURE}. The owners are told either way.
     */
    private boolean givenUp(IntegrationContext ctx, Failures failed, Instant now) {
        if (failed.attempts() < MAX_ATTEMPTS) {
            return false;
        }
        ownerNotifier.notifyOnce(ctx.integrationId(), ctx.integration().getName(), ctx.settings(), Reason.FAILED, now);
        Instant turn = lastTurn.getIfPresent(ctx.integrationId());
        return turn != null && turn.isAfter(failed.first()) || failed.first().plus(MAX_SETTING_FAILURE).isBefore(now);
    }

    /** The verdict on the sender, or null when the header cannot be read. */
    private MailAuthentication verdictFromHeaders(byte[] raw, MailLimits limits, MailboxMessage message) {
        try {
            return authenticator.authenticate(raw, parser.parseHeaders(raw, limits), message.internalDate(), null);
        } catch (MailParseException e) {
            return null;
        }
    }

    /**
     * Whether a mail is unauthenticated only because DNS did not answer, and may
     * still wait for it. A released mail gets its grace from the moment it was
     * released, not from its arrival days earlier: a DNS hiccup on its run must not
     * cost the decision.
     */
    private static boolean waitsForDns(LedgerEntry row, MailAuthentication verdict, Instant now) {
        return verdict.temporary() && !verdict.isAuthenticated() && temporaryGraceStart(row).plus(MAX_TEMPORARY_DEFERRAL).isAfter(now);
    }

    /** What an unexpected error means for the mail it happened to. */
    private Disposition failed(IntegrationContext ctx, MailboxMessage message, String key, Failures failed, RuntimeException cause, Instant now) {
        String envelopeId = MessageIds.parseFirst(message.envelopeMessageId()).orElse(null);
        LedgerEntry row = ownRow(ctx.integrationId(), message, envelopeId).orElse(null);
        if (row != null && dispositionOf(row, now) == Disposition.SETTLED) {
            return Disposition.SETTLED;
        }
        String reason = "failed:" + cause.getClass().getSimpleName();
        if (row != null && row.state() == State.CLAIMED) {
            // It failed after the claim and before the turn: nothing has left EDDI yet.
            ledger.transition(row.id(), State.CLAIMED, State.RECEIVED, null, null, reason, false, now);
        }
        if (ConnectionFailure.isOne(cause)) {
            // An outage is nothing about this mail: the poll ends and backs off.
            throw cause;
        }
        LOGGER.errorf(cause, "Email integration %s: processing a mail failed unexpectedly (attempt %d)", sanitize(ctx.integrationId()),
                failed.attempts());
        failures.put(key, failed);
        if (givenUp(ctx, failed, now)) {
            failures.invalidate(key);
            return refuseUnread(ctx, row, null, envelopeId, message, reason, EmailMetrics.FAILED, now);
        }
        count(ctx, EmailMetrics.FAILED);
        return Disposition.DEFERRED;
    }

    private Disposition processOnce(IntegrationContext ctx, MailboxMessage message, Instant now) {
        String id = ctx.integrationId();
        EmailChannelSettings settings = ctx.settings();

        // 1. Seen before? Decided by where the mail lies, before the body is fetched: a
        // deferred or settled mail costs no download. Not by its Message-ID, which
        // anyone can write: what that means is decided once the mail was read (step 4).
        String envelopeId = MessageIds.parseFirst(message.envelopeMessageId()).orElse(null);
        LedgerEntry row = ownRow(id, message, envelopeId).orElse(null);
        if (row != null) {
            Disposition known = settledOrWaiting(ctx, row, now);
            if (known != null) {
                return known;
            }
            row = ledger.findById(row.id()).orElse(row);
            if (REASON_DAILY_LIMIT.equals(row.lastError()) && dailyTurnsUsedUp(ctx, now)) {
                // It was read before and would start a turn: no need to fetch it again.
                return defer(ctx, row, now.plus(RETRY_BUDGET), REASON_DAILY_LIMIT, EmailMetrics.THROTTLED, now);
            }
            clearRoleNotice(ledger, row.id(), now);
        }

        // 2. Size, from RFC822.SIZE, before fetching.
        if (message.size() > settings.maxMessageBytes()) {
            return refuseUnread(ctx, row, null, envelopeId, message, "too_large", EmailMetrics.TOO_LARGE, now);
        }
        byte[] raw;
        try {
            raw = message.fetchRaw(settings.maxMessageBytes());
        } catch (MailboxException e) {
            if (e.getCategory() == MailboxException.Category.TOO_LARGE) {
                return refuseUnread(ctx, row, null, envelopeId, message, "too_large", EmailMetrics.TOO_LARGE, now);
            }
            if (e.getCategory() == MailboxException.Category.GONE) {
                // Deleted between listing and fetching: no later poll can fetch it either, and
                // leaving it unsettled would hold the cursor (a Graph delta page) forever.
                return refuseUnread(ctx, row, null, envelopeId, message, "gone", EmailMetrics.GONE, now);
            }
            LOGGER.warnf("Email integration %s: fetching a message failed (%s) — left for the next poll", sanitize(id), e.getCategory());
            count(ctx, EmailMetrics.DEFERRED);
            return Disposition.DEFERRED;
        }

        String rawHash = sha256Hex(raw);

        MailLimits limits = MailLimits.defaults().withMaxRawBytes(settings.maxMessageBytes()).withMaxHtmlCharacters(maxHtmlCharacters)
                .withMaxPlainCharacters(maxPlainCharacters);
        MailAuthentication verdict = null;
        if (row != null && REASON_AUTH_TEMPORARY.equals(row.lastError()) && rawHash.equalsIgnoreCase(row.contentHash())) {
            // Read before, and waiting for DNS only: the header is enough to ask again, and
            // the body is converted once there is an answer.
            verdict = verdictFromHeaders(raw, limits, message);
            if (verdict != null && waitsForDns(row, verdict, now)) {
                return defer(ctx, row, now.plus(RETRY_SHORT), REASON_AUTH_TEMPORARY, EmailMetrics.DEFERRED, now);
            }
        }

        // 3. Parse. A refusal is recorded like every other unread mail.
        InboundMail parsed;
        try {
            parsed = parser.parse(raw, limits, settings.stripQuotedHistory());
        } catch (MailParseException e) {
            boolean tooLarge = e.getReason() == MailParseException.Reason.TOO_LARGE || e.getReason() == MailParseException.Reason.HEADERS_TOO_LARGE;
            return refuseUnread(ctx, row, rawHash, envelopeId, message,
                    tooLarge ? "too_large" : "parse_error:" + e.getReason().name(),
                    tooLarge ? EmailMetrics.TOO_LARGE : EmailMetrics.PARSE_ERROR, now);
        }
        String sender = parsed.fromAddress() == null ? null : AddressNormalizer.tryNormalize(parsed.fromAddress()).orElse(null);

        // 4. Who sent it — or rather, whether the From can be believed. No effect
        // besides DNS queries.
        MailAuthentication authentication = verdict != null ? verdict : authenticator.authenticate(raw, parsed, message.internalDate(), null);

        // 5. The ledger row, before anything else happens to the mail. A Message-ID is
        // not a secret: it travels in every forward and reply. Only a mail proven to
        // carry it itself is keyed on it (or any mail, where no proof is asked for);
        // every other mail gets a key of its own content, so it can neither stand in
        // for the mail whose id it names nor take over that mail's row.
        String namedId = parsed.syntheticMessageId() ? null : parsed.messageId();
        boolean ownsNamedId = namedId != null && (authentication.isAuthenticated()
                ? authentication.signedHeaders().covers("message-id")
                : !settings.requireAuthentication());
        if (row == null) {
            String contentKey = CONTENT_KEY_PREFIX + rawHash;
            Optional<LedgerEntry> known = ledger.findByMessage(id, Direction.IN, contentKey);
            if (known.isEmpty() && namedId != null) {
                known = ledger.findByMessage(id, Direction.IN, namedId).filter(holder -> isSameMail(holder, sender, rawHash));
                if (known.isPresent() && settings.requireAuthentication() && !authentication.isAuthenticated()
                        && !rawHash.equalsIgnoreCase(known.get().contentHash())) {
                    return refuseUnprovenCopy(ctx, message, envelopeId, namedId, rawHash, sender, authentication, now);
                }
            }
            // A temporary verdict is none yet: that mail may still be proven, so it gets
            // its row.
            if (known.isEmpty() && settings.requireAuthentication() && !authentication.isAuthenticated() && !authentication.temporary()
                    && copiesFull(id, namedId)) {
                count(ctx, EmailMetrics.DUPLICATE);
                return Disposition.SETTLED;
            }
            LedgerEntry fresh = null;
            if (known.isEmpty()) {
                boolean free = ownsNamedId && ledger.findByMessage(id, Direction.IN, namedId).isEmpty();
                fresh = new LedgerEntry(UUID.randomUUID().toString(), id, Kind.TRIGGER, Direction.IN, free ? namedId : contentKey, null,
                        message.sourceRef(), sourceKey(id, message, envelopeId, contentKey), sender, State.RECEIVED, 0, null, null, null, null, now,
                        now, now.plus(retention)).ofMail(namedId, rawHash);
            }
            if (fresh != null && ledger.insertIfAbsent(fresh)) {
                row = fresh;
            } else {
                if (known.isEmpty()) {
                    // Another poll wrote it a moment ago; the next one finds that row.
                    count(ctx, EmailMetrics.DEFERRED);
                    return Disposition.DEFERRED;
                }
                Disposition disposition = settledOrWaiting(ctx, known.get(), now);
                if (disposition != null) {
                    return disposition;
                }
                row = ledger.findById(known.get().id()).orElse(known.get());
            }
        } else if (row.recipient() != null && !storedAddress(row).equals(sender)) {
            // Fetched again for a row (a resubmission finds it by its Message-ID), but
            // from someone else: another mail that names the same id. It waits.
            count(ctx, EmailMetrics.DEFERRED);
            return Disposition.DEFERRED;
        }
        if (row.state() != State.RECEIVED) {
            count(ctx, EmailMetrics.DEFERRED);
            return Disposition.DEFERRED;
        }
        if (ownsNamedId && row.messageId().startsWith(CONTENT_KEY_PREFIX) && row.review() == null && row.approvalState() == null) {
            // First seen while its sender could not be verified (a DNS failure): proven
            // now, it takes the key it would have had.
            if (ledger.rekeyMessage(row.id(), namedId, now)) {
                row = ledger.findById(row.id()).orElse(row);
            } else {
                String rowId = row.id();
                if (ledger.findByMessage(id, Direction.IN, namedId)
                        .filter(holder -> !holder.id().equals(rowId) && isSameMail(holder, sender, rawHash)).isPresent()) {
                    finish(row, State.REFUSED, "duplicate:message_id", now);
                    count(ctx, EmailMetrics.DUPLICATE);
                    return Disposition.SETTLED;
                }
            }
        }

        // 5a. The integration's own sending-health self-test (v3 plan §6.5), before the
        // temporary-verdict deferral (a DNS failure is one of the things it reports,
        // and
        // the test closes after 15 minutes) and before the own-address refusal:
        // recorded
        // and settled here, never a turn. A replayed or expired token is not recognised
        // and meets the own-address refusal below.
        if (selfTest != null && selfTest.isResolvable() && selfTest.get().recognize(id, settings, parsed, raw, authentication, now)) {
            // REFUSED, not DONE: DONE counts as a turn (per-sender limits, thread lookup).
            finish(row, State.REFUSED, EmailSelfTest.SETTLED_REASON, now);
            count(ctx, EmailMetrics.SELF_TEST);
            LOGGER.infof("Email integration %s: mail %s is its own self-test; settled without a turn", sanitize(id), row.id());
            return Disposition.SETTLED;
        }
        InboundMail asReceived = parsed.withAuthentication(authentication);
        boolean authenticated = authentication.isAuthenticated();
        // Loops are classified before the temporary-verdict deferral: the guard reads
        // the mail as received (a header that only makes it refused is safe to believe
        // unsigned), so it needs no final verdict. An automated mail deferred as
        // auth_temporary instead would count as deferred mail in the daily digest, and
        // a digest that reached a polled mailbox during a DNS outage would then make
        // the next day's digest send itself. The exception is a delivery report about
        // a reply this integration sent: applying it changes the reply's state and can
        // suppress its recipient, so an unsigned one still waits for the final verdict
        // (or the end of the window), as before loops were classified first. Such a
        // report is about a reply, never about a digest (a NOTICE row), so deferring
        // it cannot make a digest resend itself.
        Optional<String> loop = EmailLoopGuard.check(asReceived, id, ownSenders(settings), ctx.otherIntegrationAddresses(), ledger);
        if (waitsForDns(row, authentication, now) && (loop.isEmpty() || reportNamesSentReply(id, asReceived))) {
            return defer(ctx, row, now.plus(RETRY_SHORT), REASON_AUTH_TEMPORARY, EmailMetrics.DEFERRED, now);
        }

        // 6. Delivery reports for replies this integration sent, then loops, lists,
        // authentication requirement. A report is still refused as a loop: it is
        // feedback for the ledger, never input for a turn. Both read the mail as
        // received: a header that only makes it refused is safe to believe unsigned.
        ReportOutcome report = applyDeliveryReport(id, settings, asReceived, now);
        if (report == ReportOutcome.UNVERIFIED) {
            // Its own reason, not a loop's: somebody has to look at it.
            return refuse(ctx, row, REASON_BOUNCE_UNVERIFIED, EmailMetrics.BOUNCE, now);
        }
        if (loop.isPresent()) {
            return refuse(ctx, row, loop.get(), report == ReportOutcome.APPLIED ? EmailMetrics.BOUNCE : EmailMetrics.LOOP, now);
        }
        // From here on, what routes, answers or is shown to the agent comes from the
        // signed view: an unsigned Subject, To/Cc plus-tag or Reply-To added to
        // someone's genuine signed mail falls back to the default target and the
        // authenticated From (InboundMail#signedView). Thread headers are kept: a
        // continuation is bound to the conversation's own sender anyway.
        parsed = asReceived.signedView();
        if (settings.stripQuotedHistory() && authenticated && authentication.signedHeaders().restricted()
                && !authentication.signedHeaders().covers("subject") && QuoteStripper.isForwardSubject(asReceived.subject())) {
            // The parse kept the quoted history because the Subject says "Fwd:" - a Subject
            // the signature does not cover, which anyone holding the mail can rewrite. Read
            // the body again as if it were not a forward.
            try {
                parsed = parser.parse(raw, limits, true, false).withAuthentication(authentication).signedView();
            } catch (MailParseException e) {
                // The same bytes parsed a moment ago; keep that reading.
                LOGGER.debugf("Email integration %s: could not re-read a mail with an unsigned forward Subject: %s",
                        sanitize(ctx.integrationId()), e.getReason());
            }
        }
        if (sender == null) {
            return refuse(ctx, row, "blocked:no_single_sender", EmailMetrics.BLOCKED, now);
        }
        if (settings.isOwnAddress(sender) || SenderPatterns.matchesAny(sender, settings.senderBlocklist())) {
            return refuse(ctx, row, "blocked:blocklist", EmailMetrics.BLOCKED, now);
        }
        // A send-out recipient's answer (email plan v3 §10.4) replaces the allowlist
        // check, and no target's allowedSenders apply to it: the recipient is a third
        // party that the send-out's approval chose. The loop, blocklist and
        // authentication checks above and the replay check below still apply.
        // The window is judged at the row's first receipt, not at this poll: an
        // approval
        // that releases the mail later must not expire an answer that arrived in time.
        SendOutAnswer answer;
        try {
            answer = sendOutAnswer(ctx, parsed, sender, authenticated, row.createdAt());
        } catch (RuntimeException e) {
            // A failed lookup is not "no send-out": settling it as an ordinary refusal
            // would lose a valid answer. The mail stays unmarked and is retried.
            return defer(ctx, row, now.plus(RETRY_SHORT), "store_unavailable", EmailMetrics.DEFERRED, now);
        }
        // The relay can deliver, and the recipient answer, before the send-out row
        // says SENT. Judged as an ordinary mail now, that answer would be refused for
        // good, so it waits while the row's send lease runs. After the lease the answer
        // itself is the evidence that was missing: only the delivered mail carries the
        // Message-ID its authenticated recipient names.
        if (answer != null && answer.root().state() == State.PENDING) {
            if (answer.root().nextAttemptAt() != null && answer.root().nextAttemptAt().isAfter(now)) {
                return defer(ctx, row, now.plus(RETRY_SHORT), "sendout_pending", EmailMetrics.DEFERRED, now);
            }
            try {
                answer = confirmSendOut(answer.root(), now) ? answer : null;
            } catch (RuntimeException e) {
                return defer(ctx, row, now.plus(RETRY_SHORT), "store_unavailable", EmailMetrics.DEFERRED, now);
            }
        }
        // 6b. The reviewable checks (v3 plan §7): the allowlist and the authentication
        // requirement, both evaluated. The mail is held for a reviewer when every
        // failing one is set to review; otherwise refused exactly as before. Everything
        // above (loops, bounces, no single sender, the blocklist and the own address)
        // is
        // never reviewable. A mail a reviewer released skips exactly the checks that
        // held it — every other check, and a reviewable one that newly fails, runs.
        boolean released = EmailReviewState.isReleased(row.review());
        if (released && !rawHash.equalsIgnoreCase(String.valueOf(row.contentHash()))) {
            // A Message-ID is not a secret: only the mail that was reviewed runs.
            LOGGER.warnf("Email integration %s: mail %s carries the Message-ID of a mail a reviewer released, but not its content; it does "
                    + "not run", sanitize(id), row.id());
            count(ctx, EmailMetrics.DEFERRED);
            return Disposition.DEFERRED;
        }
        List<String> releasedFor = released ? EmailReviewState.reasons(row.review()) : List.of();
        // Released without an aligned pass, or the live result disagrees with the
        // stored one: anonymous, read-only, never any outgoing mail (fail closed).
        if (released && !EmailReviewState.alignedPass(row.authVerdict())) {
            authenticated = false;
        }
        // Once a run was marked anonymous, every retry of the row stays anonymous: a
        // later live pass must not give the retry full tools while the reply door
        // (which reads the marker) stays shut.
        if (released && EmailReviewState.anonymousReleaseMarked(row.review())) {
            authenticated = false;
        }
        boolean anonymousRelease = released && !authenticated;
        // An anonymous release is no send-out answer: the lookup above ran on the
        // stored
        // verdict, and the identity the release downgraded to must not take the
        // answer's
        // path (its identity, role and correlation).
        if (anonymousRelease) {
            answer = null;
        }
        List<String> failing = new ArrayList<>();
        if (answer == null && !settings.senderAllowlist().isEmpty() && !SenderPatterns.matchesAny(sender, settings.senderAllowlist())
                && !releasedFor.contains(EmailReviewState.NOT_ALLOWLISTED)) {
            failing.add(EmailReviewState.NOT_ALLOWLISTED);
        }
        if (!authenticated && settings.requireAuthentication() && !releasedFor.contains(EmailReviewState.UNAUTHENTICATED)) {
            failing.add(EmailReviewState.UNAUTHENTICATED);
        }
        if (failing.isEmpty() && anonymousRelease && !EmailReviewState.anonymousReleaseMarked(row.review())) {
            // The effective anonymity goes onto the row, so the reply door refuses every
            // outgoing mail of it by the row alone — also when the live verdict, not the
            // stored one, made the run anonymous.
            String marked = EmailReviewState.markedAnonymous(row.review());
            if (ledger.transitionReview(row.id(), State.RECEIVED, State.RECEIVED, marked, null, null, row.nextAttemptAt(), row.lastError(), now)) {
                row = ledger.findById(row.id()).orElse(row);
            }
        }
        if (!failing.isEmpty()) {
            if (!released && reviewable(failing, settings)) {
                return hold(ctx, row, failing, authentication, rawHash, sender, now);
            }
            if (failing.get(0).equals(EmailReviewState.NOT_ALLOWLISTED)) {
                return refuse(ctx, row, "blocked:not_allowlisted", EmailMetrics.BLOCKED, now);
            }
            if (SenderAuthenticator.REFUSAL_MULTIPART_PREAMBLE.equals(authentication.reason())) {
                // Its own reason and outcome. Usually the sender's client wrote a MIME
                // preamble and their provider does not sign Content-Type; a signed mail
                // whose Content-Type was swapped looks the same, which is why it is
                // refused. A retry changes nothing; the owner has to see it as such.
                return refuse(ctx, row, REASON_MULTIPART_PREAMBLE, EmailMetrics.UNAUTHENTICATED_PREAMBLE, now);
            }
            return refuse(ctx, row, "unauthenticated:" + verdictId(authentication), EmailMetrics.UNAUTHENTICATED, now);
        }
        boolean keyedOnSignedId = !parsed.syntheticMessageId() && authentication.signedHeaders().covers("message-id");
        List<String> digests = authentication.signedHeaders().signatureDigests();
        // Every verifying aligned signature is claimed, even when the selected one
        // covers the Message-ID: another of them may not, and a copy verifying under
        // only that one could carry a new Message-ID - no row, no marker, a second
        // turn.
        if (authenticated && (!keyedOnSignedId || digests != null && !digests.isEmpty())) {
            // The row is keyed on something a holder of this signed mail can change: an
            // unsigned Message-ID, or — when the mail has no usable Message-ID — a hash
            // of the raw bytes (an added unsigned header changes it, and so does adding
            // a Message-ID, whose absence the signature need not cover). A copy would
            // get a row of its own and run again as its author, so the signature
            // itself is the key too.
            Disposition replayed = claimSignatures(ctx, row, digests, sender, now);
            if (replayed != null) {
                return replayed;
            }
        }

        // 6a. The sender's role (email plan v3 §9), after every check above: a role
        // binds to the authenticated From of the signed view only, once the mail is
        // known not to be a replay. An unauthenticated mail is "anonymous" before any
        // pattern is looked at. A role only narrows what follows.
        // A send-out recipient is not one of the integration's senders: no role of
        // theirs applies. Their answer runs with no tools at all, every mail waiting
        // for a person before the agent runs, and never with sendMail.
        EmailSenderRoleResolver.Resolved role = answer != null
                ? new EmailSenderRoleResolver.Resolved(SENDOUT_RECIPIENT_ROLE, null, Set.of(), settings.maxTurnsPerSenderPerDay(), null,
                        ChannelTarget.ApprovalPolicy.EVERY_TURN, false)
                : EmailSenderRoleResolver.resolve(ctx.integration().getEmailControl(), sender, authenticated, settings.maxTurnsPerSenderPerDay());
        if (role.refusal() != null) {
            return refuse(ctx, row, role.refusal(), EmailMetrics.BLOCKED, now);
        }
        // Whom the author wrote to, as far as they signed it. A signed mail stays
        // valid wherever somebody delivers it, so its author need not have meant this
        // mailbox. A send-out answer is bound to the mail it answers instead.
        EmailAddressing.OwnAddresses own = EmailAddressing.OwnAddresses.of(settings, ctx.integration());
        String withheldRole = null;
        if (answer == null && authenticated && !EmailAddressing.namesIntegration(parsed, own, settings.acceptedRecipients())) {
            if (settings.requireSignedRecipient()) {
                return refuse(ctx, row, REASON_NOT_A_RECIPIENT, EmailMetrics.BLOCKED, now);
            }
            EmailSenderRoleResolver.Resolved plain = EmailSenderRoleResolver.withoutExtraRights(ctx.integration().getEmailControl(), role,
                    settings.maxTurnsPerSenderPerDay());
            if (plain != role) {
                withheldRole = role.role();
                role = plain;
            }
        }

        // 7. Addressed? Read from the signed view only, and after every refusal above
        // (so those reasons win, and a replayed copy is refused as a replay rather
        // than judged on headers its holder may have added), but before the budgets:
        // a mail EDDI was not asked into must not use up the sender's turns.
        List<MentionHit> mentions = MentionExtractor.extract(parsed.text(), parsed.anomalies(),
                EmailTargetRouting.mentionHandles(ctx.integration()));
        Addressing addressing = EmailAddressing.evaluate(id, parsed, own, ledger, mentions);
        if (answer == null && settings.actWhen() == EmailChannelSettings.ActWhen.ADDRESSED && !addressing.addressed()) {
            return refuse(ctx, row, IEmailMessageLedger.REASON_NOT_ADDRESSED, EmailMetrics.NOT_ADDRESSED, now);
        }

        // 8. Route. Whether this sender may reach the target is decided in step 12,
        // once it is known whether the mail continues a conversation: a new
        // conversation needs the routed target's admission, a continuation its owner
        // agent's. A refusal there is final: no fallback to the default target, which
        // would turn it into a silent reroute.
        RouteDecision route = EmailTargetRouting.route(ctx.integration(), settings.address(), parsed, mentions);
        // A send-out answer goes to the agent that sent the mail, never where the
        // routing would put it.
        ChannelTarget target = answer != null ? answer.target() : route.target();
        if (target == null || target.getTargetId() == null || target.getTargetId().isBlank()) {
            return refuse(ctx, row, "unroutable", EmailMetrics.UNROUTABLE, now);
        }
        if (anonymousRelease && target.getType() == ChannelTarget.TargetType.GROUP) {
            // A group has no readOnlyTools to restrict the released mail to.
            return refuse(ctx, row, "review_released_group_anonymous", EmailMetrics.BLOCKED, now);
        }

        // 10. Identity. A reply that copies the thread is read by more people than
        // the sender, so its conversation must not carry the sender's long-term
        // memory: it runs as the thread's memory-less identity (email v2 plan §9.2).
        String threadRoot = threadRoot(parsed);
        boolean threadAudience = settings.repliesToThread() && authenticated && answer == null;
        // A send-out answer runs as the send-out thread's own identity: never the
        // requester's, whose conversation holds internal context and sendMail.
        String userId = answer != null
                ? EmailUserIdentity.sendOut(id, answer.root().messageId())
                : !authenticated || anonymousRelease
                        ? EmailUserIdentity.anonymous()
                        : threadAudience
                                ? EmailUserIdentity.thread(id, threadRoot)
                                : settings.identityMode() == EmailChannelSettings.IdentityMode.INTEGRATION
                                        ? EmailUserIdentity.integration(id)
                                        : EmailUserIdentity.perSender(id, sender);

        // 11. Correlation (opt-in, authenticated senders only; sender is part of the
        // key, except under a thread audience, where the participant guard below
        // stands in for it). Keyed by the routed agent, so a mail routed elsewhere
        // starts that agent's own conversation rather than continuing this one.
        String intent = answer != null
                ? correlationIntent(id, target.getTargetId(), answer.root().messageId(), sender)
                : settings.correlateThreads() && authenticated && target.getType() != ChannelTarget.TargetType.GROUP
                        ? threadAudience
                                ? threadCorrelationIntent(id, target.getTargetId(), threadRoot)
                                : correlationIntent(id, target.getTargetId(), threadRoot, sender)
                        : null;
        String existingConversation = null;
        // A row that already names a conversation was handed back after the
        // conversation was started (a failed turn submission, or the stranded sweep
        // finding the mail's turn never ran): the mail belongs to that conversation,
        // whatever the route says now.
        if (row.conversationId() != null) {
            ConversationState recorded = stateOf(row.conversationId());
            if (recorded == ConversationState.IN_PROGRESS || recorded == ConversationState.AWAITING_HUMAN) {
                return defer(ctx, row, now.plus(RETRY_SHORT), "conversation_busy", EmailMetrics.DEFERRED, now);
            }
            if (recorded != null && recorded != ConversationState.ENDED && sameIdentityClass(row.conversationId(), userId)
                    && (!threadAudience || mayRunRecorded(row.conversationId(), settings, sender))) {
                RecordedMatch match = recordedMatch(row.conversationId(), userId, answer != null);
                if (match == RecordedMatch.UNREADABLE) {
                    return defer(ctx, row, now.plus(RETRY_SHORT), "store_unavailable", EmailMetrics.DEFERRED, now);
                }
                if (match == RecordedMatch.MATCHES) {
                    existingConversation = row.conversationId();
                }
            }
        }
        // A reply in a thread EDDI answered continues that conversation whatever the
        // route says: the conversation's agent stays its owner (see below).
        if (answer == null && existingConversation == null && settings.replies() && authenticated) {
            String continued = continuedConversation(id, settings, parsed, sender);
            if (continued != null) {
                ConversationState state = stateOf(continued);
                if (state == ConversationState.IN_PROGRESS || state == ConversationState.AWAITING_HUMAN) {
                    return defer(ctx, row, now.plus(RETRY_SHORT), "conversation_busy", EmailMetrics.DEFERRED, now);
                }
                if (state != null && state != ConversationState.ENDED) {
                    existingConversation = continued;
                }
            }
        }
        if (intent != null && existingConversation == null) {
            try {
                UserConversation mapped = userConversationStore.readUserConversation(intent, userId);
                boolean senderKey = false;
                // Ended or not: a non-participant must not take a thread's shared key over
                // after its conversation ended either.
                if (threadAudience && mapped != null && mapped.getConversationId() != null
                        && !participantOf(mapped.getConversationId(), settings, sender)) {
                    // The thread hijack guard on the shared key (email v2 plan §9.4): a
                    // Message-ID is no secret, so naming the thread proves nothing. A sender
                    // who neither started its conversation nor was sent a reply in it gets
                    // their own, under a key and an identity that name their address.
                    intent = correlationIntent(id, target.getTargetId(), threadRoot, sender);
                    userId = EmailUserIdentity.threadForSender(id, threadRoot, sender);
                    mapped = userConversationStore.readUserConversation(intent, userId);
                    senderKey = true;
                }
                if (mapped != null && mapped.getConversationId() != null) {
                    ConversationState state = stateOf(mapped.getConversationId());
                    if (state == ConversationState.IN_PROGRESS || state == ConversationState.AWAITING_HUMAN) {
                        return defer(ctx, row, now.plus(RETRY_SHORT), "conversation_busy", EmailMetrics.DEFERRED, now);
                    }
                    if (state != null && state != ConversationState.ENDED) {
                        // The sender-specific fallback gets the same participant check as the
                        // shared key: another participant may have continued this conversation
                        // (continuedConversation), and its history is not for a sender who was
                        // not sent every reply covering it. Fail closed: the key already holds a
                        // conversation, so no second one can start under it, and the mail waits
                        // (it runs once the replies it lacks were sent, never before).
                        if (senderKey && !participantOf(mapped.getConversationId(), settings, sender)) {
                            return defer(ctx, row, now.plus(RETRY_SHORT), "thread_participant_check", EmailMetrics.DEFERRED, now);
                        }
                        existingConversation = mapped.getConversationId();
                    } else {
                        userConversationStore.deleteUserConversationIfMatches(intent, userId, mapped.getConversationId());
                    }
                }
            } catch (IResourceStore.ResourceStoreException e) {
                return defer(ctx, row, now.plus(RETRY_SHORT), "store_unavailable", EmailMetrics.DEFERRED, now);
            }
        }
        // A retry of a mail whose conversation an earlier attempt started (the turn
        // then failed and the row was given back): the turn goes into that
        // conversation, so its CONVERSATION_START never runs twice for one mail.
        if (existingConversation == null && row.conversationId() != null) {
            ConversationState state = stateOf(row.conversationId());
            if (state == ConversationState.IN_PROGRESS || state == ConversationState.AWAITING_HUMAN) {
                return defer(ctx, row, now.plus(RETRY_SHORT), "conversation_busy", EmailMetrics.DEFERRED, now);
            }
            if (state != null && state != ConversationState.ENDED && sameIdentityClass(row.conversationId(), userId)
                    && (!threadAudience || mayRunRecorded(row.conversationId(), settings, sender))) {
                RecordedMatch match = recordedMatch(row.conversationId(), userId, answer != null);
                if (match == RecordedMatch.UNREADABLE) {
                    return defer(ctx, row, now.plus(RETRY_SHORT), "store_unavailable", EmailMetrics.DEFERRED, now);
                }
                if (match == RecordedMatch.MATCHES) {
                    existingConversation = row.conversationId();
                }
            }
        }

        // 12. Whether this sender may reach the agent the mail runs with. A new
        // conversation needs the routed target's allowedSenders. An existing one keeps
        // its agent (email v2 plan §7.5) and needs only that agent's: the mail runs in
        // the owner's conversation, so the routed target (often the default one, since
        // EDDI's replies leave from the integration's address) guards nothing. A mail
        // that explicitly named another target runs here with that recorded as
        // mail.route.redirectRefused.
        Map<String, Object> routeData = route.toMap();
        Owner owner = null;
        if (answer != null) {
            // The send-out thread's own conversation, of the agent that sent the mail.
            // Deliberately no mayReach / ownerAdmits: a target's allowedSenders name the
            // integration's own senders, and the one address the mail was sent to is a
            // third party. The exact-recipient match, the empty tool ceiling and the
            // pre-run hold bound what it can do.
            owner = existingConversation == null ? null : ownerOf(existingConversation);
            if (owner != null && owner.unreadable()) {
                return defer(ctx, row, now.plus(RETRY_SHORT), "store_unavailable", EmailMetrics.DEFERRED, now);
            }
        } else if (existingConversation == null) {
            if (!mayReach(target, sender, authenticated)) {
                return refuse(ctx, row, "blocked:target_not_allowed", EmailMetrics.BLOCKED, now);
            }
            if (!role.allowsTarget(target)) {
                return refuse(ctx, row, "blocked:role_target_not_allowed", EmailMetrics.BLOCKED, now);
            }
        } else {
            owner = ownerOf(existingConversation);
            // A conversation that cannot be read gives neither its agent nor what it has
            // cost so far, and without that cost the turn's spend cannot be told apart
            // from the conversation's whole cost: the mail waits — for as long as an
            // unanswered DNS lookup may hold a mail, then it is refused. A conversation
            // read without an agent holds the mail only when a target restricts its
            // senders, whose allowedSenders could not be checked; otherwise there is
            // nothing to check and the mail goes on.
            if (owner.unreadable() || (owner.agentId() == null && anyTargetRestrictsSenders(ctx.integration()))) {
                if (row.createdAt().plus(MAX_TEMPORARY_DEFERRAL).isAfter(now)) {
                    return defer(ctx, row, now.plus(RETRY_SHORT), "store_unavailable", EmailMetrics.DEFERRED, now);
                }
                return refuse(ctx, row, "blocked:owner_unreadable", EmailMetrics.BLOCKED, now);
            }
            if (!ownerAdmits(ctx.integration(), owner.agentId(), target, sender, authenticated)) {
                return refuse(ctx, row, "blocked:target_not_allowed", EmailMetrics.BLOCKED, now);
            }
            // The role, too, is judged by the owner agent: some target of it must be one
            // the role may reach. Without the owner it cannot be judged: wait.
            if (role.targets() != null && owner.agentId() == null) {
                return defer(ctx, row, now.plus(RETRY_SHORT), "store_unavailable", EmailMetrics.DEFERRED, now);
            }
            // One and the same target of the owner's agent must admit both the sender and
            // the role: two targets of one agent, the first admitting the sender only and
            // the second the role only, grant neither.
            if (!roleAdmitsOwner(ctx.integration(), owner.agentId(), role)
                    || !ownerAdmits(ctx.integration(), owner.agentId(), target, sender, authenticated, role)) {
                return refuse(ctx, row, "blocked:role_target_not_allowed", EmailMetrics.BLOCKED, now);
            }
        }
        // 12b. Consultations (email v2 plan §10.1): other targets the mail named that
        // the agent it runs with may consult. A named target it may not consult, on a
        // continued conversation of another agent, stays mail.route.redirectRefused.
        String runAgentId = existingConversation != null
                ? owner.agentId()
                : target.getType() == ChannelTarget.TargetType.AGENT ? target.getTargetId() : null;
        // A role only narrows: a consulted agent runs its own tools and may be a target
        // the role may not reach, so a role with a tool ceiling or a target list
        // consults only targets it may reach, and never under a ceiling. The role is
        // judged per candidate, before the one-per-agent selection, so a target it may
        // not reach cannot take the slot of another target of the same agent.
        boolean senderAuthenticated = authenticated;
        LedgerEntry currentRow = row;
        EmailSenderRoleResolver.Resolved currentRole = role;
        List<ChannelTarget> consults = role.toolCeiling() != null
                ? new ArrayList<>()
                : EmailConsults.requested(ctx.integration(), runAgentId, route, sender, authenticated,
                        candidate -> currentRole.allowsTarget(candidate) && !holdsBeforeRun(id, sender, senderAuthenticated, candidate, currentRow));
        if (owner != null && owner.agentId() != null && route.source().explicit() && !owner.agentId().equals(target.getTargetId())
                && consults.stream().noneMatch(consult -> consult.getName().equalsIgnoreCase(target.getName()))) {
            routeData.put("redirectRefused", target.getName());
            LOGGER.infof("Email integration %s: mail %s addressed target %s but continues conversation %s of another agent", sanitize(id),
                    row.id(), sanitize(target.getName()), sanitize(existingConversation));
        }
        Map<String, Object> addressed = new LinkedHashMap<>();
        addressed.put(ADDRESSING_KEY, addressing.toMap());
        addressed.put(ROUTE_KEY, routeData);
        addressed.put(SENDER_ROLE_KEY, role.role());
        if (!row.messageId().equals(parsed.messageId())) {
            // The step is found again by the row's key (EmailReplyThread#mailStep).
            addressed.put(EmailReplyThread.LEDGER_KEY, row.messageId());
        }
        if (!consults.isEmpty()) {
            addressed.put(EmailConsults.CONSULT_REQUESTED_KEY, EmailConsults.toMaps(consults));
            // Authenticated by construction (consults is empty otherwise): lets an
            // integration-identity consultation be keyed to this address too.
            addressed.put(EmailConsults.CONSULT_SENDER_KEY, sender);
            LOGGER.infof("Email integration %s: mail %s may consult target(s) %s", sanitize(id), row.id(),
                    sanitize(String.join(", ", consults.stream().map(ChannelTarget::getName).toList())));
        }
        if (settings.replies() && authenticated) {
            // Who will read the answer, decided before the turn by the function every
            // send attempt applies again (email v2 plan §9.3), so the agent can write
            // for its real audience. An existing conversation keeps its own identity.
            String conversationUserId = owner != null && owner.userId() != null ? owner.userId() : userId;
            addressed.put(AUDIENCE_KEY,
                    audienceOf(id, settings, parsed, sender, conversationUserId,
                            EmailReplyAudience.readEveryReply(ledger, existingConversation, row.id()))
                            .toMap());
        }

        // 12a. Budgets, after every refusal. Over one, the mail waits in the mailbox;
        // no sender hears anything.
        if (dailyBudgetExhausted(id, settings, now)) {
            ownerNotifier.notifyOnce(id, ctx.integration().getName(), settings, Reason.BUDGET, now);
            defer(ctx, row, now.plus(RETRY_BUDGET), "budget", EmailMetrics.BUDGET, now);
            return Disposition.STOP;
        }
        if (dailyTurnsUsedUp(ctx, now)) {
            // The poll goes on: only mail that would start a turn waits. A delivery report
            // or a self-test behind this one is settled above, without a turn.
            return defer(ctx, row, now.plus(RETRY_BUDGET), REASON_DAILY_LIMIT, EmailMetrics.THROTTLED, now);
        }
        if (role.maxTurnsPerSenderPerDay() > 0
                && ledger.countInboundTurns(id, sender, startOfUtcDay(now)) >= role.maxTurnsPerSenderPerDay()) {
            ownerNotifier.notifyOnce(id, ctx.integration().getName(), settings, Reason.THROTTLED, now);
            return defer(ctx, row, startOfUtcDay(now).plus(Duration.ofDays(1)), "throttled", EmailMetrics.THROTTLED, now);
        }

        // 13. The email approval gate (email plan v3 §8.1). A GROUP target never has
        // one
        // (refused at save). firstContact asks the ledger, so it is decided only for
        // that policy; a mail whose conversation start an approver already let through
        // does not wait a second time.
        // The gate is the conversation's own target's, never this mail's routing:
        // the plus-tag and the subject word are the sender's to choose, and a reply
        // continues its thread's conversation whatever target it routes to. Unknown
        // (the conversation's agent cannot be read, or no single target names it):
        // fail closed. Every tool call waits, and the mail is held before the agent
        // runs whenever any agent target would hold one.
        ChannelTarget gateTarget = existingConversation == null
                ? target
                : gateTargetOf(ctx.integration(), target, existingConversation);
        if (gateTarget == null) {
            LOGGER.warnf("Email integration %s: mail %s continues conversation %s, whose target could not be determined; the strictest "
                    + "approval gate of its agent targets applies", sanitize(id), row.id(), sanitize(existingConversation));
        } else if (gateTarget != target) {
            LOGGER.infof("Email integration %s: mail %s was routed to target '%s' but continues a conversation of target '%s', whose "
                    + "approval gate applies", sanitize(id), row.id(), sanitize(target.getName()), sanitize(gateTarget.getName()));
        }
        // A send-out recipient's answer always waits for a person (email plan v3
        // §10.4).
        ChannelTarget.ApprovalPolicy approvalPolicy = answer != null
                ? ChannelTarget.ApprovalPolicy.EVERY_TURN
                : existingConversation == null && target.getType() == ChannelTarget.TargetType.GROUP
                        ? ChannelTarget.ApprovalPolicy.NONE
                        : gateTarget == null ? strictestPolicy(ctx.integration()) : gateTarget.effectiveApprovalPolicy();
        // The approval binds the mail that was held, not its Message-ID (which any mail
        // can carry): only a mail hashing as the held one did runs without a second
        // hold. Kept in its own field, so a deferral or a retry in between keeps it.
        boolean startApproved = EmailApprovalNotes.START_APPROVED.equals(row.approvalState())
                || EmailApprovalNotes.START_REOPENING.equals(row.approvalState());
        boolean approvedMail = startApproved && rawHash.equalsIgnoreCase(String.valueOf(row.contentHash()));
        if (startApproved && !approvedMail) {
            LOGGER.warnf("Email integration %s: mail %s carries the Message-ID of a mail an approver let through, but not its content; it "
                    + "waits for approval again", sanitize(id), row.id());
        }
        boolean preRun = !approvedMail && (approvalPolicy == ChannelTarget.ApprovalPolicy.EVERY_TURN
                || approvalPolicy == ChannelTarget.ApprovalPolicy.FIRST_CONTACT
                        && (gateTarget == null || isFirstContact(id, sender, authenticated, gateTarget, row)));
        // The approved first mail of this sender is about to run or running: once it
        // is answered this one is no first contact, so it waits for that instead of
        // asking the approver again. For a short while only, then it is held.
        if (preRun && approvalPolicy == ChannelTarget.ApprovalPolicy.FIRST_CONTACT && gateTarget != null && authenticated
                && row.createdAt() != null && now.isBefore(row.createdAt().plus(MAX_APPROVED_CONTACT_WAIT))
                && approvedContactRunning(id, sender, gateTarget, row)) {
            return defer(ctx, row, now.plus(RETRY_APPROVED_CONTACT), "first_contact_running", EmailMetrics.DEFERRED, now);
        }
        ChannelTarget gateSource = gateTarget != null ? gateTarget : target;
        // A released mail without an aligned pass may use only readOnlyTools, whatever
        // the target's approvalPolicy says (v3 plan §7.3): the gate is armed even for
        // policy none, and refuses (never pauses for) every other call.
        String gatePolicy = anonymousRelease && approvalPolicy == ChannelTarget.ApprovalPolicy.NONE
                ? EmailApprovalGate.POLICY_ACTIONS
                : approvalPolicy.json();
        Context approvalGate = EmailApprovalGate.contextValue(gatePolicy, gateTarget == null ? List.of() : gateTarget.getReadOnlyTools(),
                preRun, anonymousRelease ? null : rejectedReply(gateSource, settings), preRunReason(gateSource, authenticated),
                preRun ? heldMailView(parsed) : null, anonymousRelease);
        // Reply review (email plan v3 §8.2): decided per mail, armed on its turn only,
        // by the target whose gate this mail runs under.
        // firstContact asks about the agent that answers: the conversation's own, which
        // equal gates (gateTargetOf) do not establish.
        // An answering agent that cannot be read fails closed: the mail is reviewed.
        ChannelTarget reviewTarget = existingConversation == null || settings.replyReview() != EmailControl.ReplyReview.FIRST_CONTACT
                ? gateSource
                : agentTargetOf(ctx.integration(), gateSource, existingConversation);
        boolean agentUnresolved = reviewTarget == null;
        Context replyReview = replyReviewOf(id, settings, agentUnresolved ? gateSource : reviewTarget, row, parsed, sender,
                authenticated && !agentUnresolved);

        // 14. The claim. Nothing has left EDDI yet: a claim whose node dies is given
        // back and the (unmarked) mail processed again.
        Instant deadline = now.plus(strandedAfter);
        if (!ledger.transition(row.id(), State.RECEIVED, State.CLAIMED, null, deadline, null, true, now)) {
            count(ctx, EmailMetrics.DEFERRED);
            return Disposition.DEFERRED;
        }
        // An approval whose reopening was not finished is finished by the claim: from
        // here the mail runs, so a row still marked "being reopened" must not be
        // reopened (and run) a second time by the sweep.
        if (EmailApprovalNotes.START_REOPENING.equals(row.approvalState())) {
            ledger.transitionApproval(row.id(), EmailApprovalNotes.START_REOPENING, EmailApprovalNotes.START_APPROVED, null, now);
        }
        int attempt = row.attempts() + 1;
        String input = renderInput(settings.inputTemplate(), mailData(parsed, List.of(), true, addressed));
        // 15. The point of no return, immediately before the first side effect (a
        // conversation's CONVERSATION_START turn, a group discussion, the turn). From
        // here on the mail runs at most once.
        if (!ledger.transition(row.id(), State.CLAIMED, State.TURN_SUBMITTED, null, deadline, null, false, now)) {
            count(ctx, EmailMetrics.DEFERRED);
            return Disposition.DEFERRED;
        }
        try {
            if (existingConversation == null && target.getType() == ChannelTarget.TargetType.GROUP) {
                // A group takes a question, not a context map: the rendered input is all
                // its members see of the mail.
                // The poller runs no turn, so the taint (email plan v3 §5.3) is bound for the
                // discussion it creates; the discussion hands it to every member.
                var replyListener = settings.replies() ? groupReplyListener(ctx, row, userId, mailData(parsed, List.of(), false, addressed)) : null;
                String groupId = target.getTargetId();
                String groupUserId = userId;
                String groupInput = input;
                var discussion = TurnOrigin.callWith(TurnOrigin.EMAIL,
                        () -> groupConversationService.startAndDiscussAsync(groupId, groupInput, groupUserId, replyListener));
                // With reply review on (a document written around the save check) the
                // synthesis is never sent (EmailReplySender#onGroupCompleted). Noted here
                // too: a discussion that ends before this write finds the row still
                // TURN_SUBMITTED, and its own note would be lost.
                String groupNote = settings.replies() && settings.replyReview() != EmailControl.ReplyReview.NEVER
                        ? EmailApprovalNotes.REPLY_REVIEW_UNSUPPORTED
                        : "group_discussion";
                ledger.transition(row.id(), State.TURN_SUBMITTED, State.DONE, discussion.getId(), null, groupNote, false, now);
                noteWithheldRole(id, row, withheldRole, now);
                count(ctx, EmailMetrics.PROCESSED);
                lastTurn.put(id, now);
                LOGGER.infof("Email integration %s: mail %s started group discussion %s", sanitize(id), row.id(), sanitize(discussion.getId()));
                return Disposition.SETTLED;
            }
            String conversationId = existingConversation;
            double costBefore = owner != null ? owner.cost() : 0.0;
            if (conversationId == null) {
                // A mail that waits before the agent runs pauses the new conversation
                // before CONVERSATION_START: the start context then also carries the mail,
                // so the sender's in-thread notice and the approver see what it is about.
                conversationId = startConversation(target.getTargetId(), userId, id, intent, approvalGate,
                        preRun ? mailData(parsed, List.of(), false, addressed) : null, role.toolCeiling(), threadAudience ? settings : null,
                        sender);
                if (preRun && stateOf(conversationId) == ConversationState.AWAITING_HUMAN) {
                    return heldBeforeStart(ctx, row, conversationId, rawHash, now);
                }
            }
            ledger.transition(row.id(), State.TURN_SUBMITTED, State.TURN_SUBMITTED, conversationId, deadline, null, false, now);
            List<Map<String, Object>> attachmentData = new ArrayList<>();
            Map<String, Context> context = new LinkedHashMap<>();
            storeAttachments(ctx, parsed, conversationId, userId, attachmentData, context);
            Map<String, Object> mail = mailData(parsed, attachmentData, false, addressed);
            context.put(MAIL_CONTEXT_KEY, new Context(Context.ContextType.object, mail));
            context.put(INTEGRATION_CONTEXT_KEY, new Context(Context.ContextType.string, id));
            // Every mail turn re-asserts the taint, also on a conversation that is older
            // than the stored taint.
            context.put(TurnOrigin.CONTEXT_KEY, new Context(Context.ContextType.string, TurnOrigin.EMAIL));
            if (approvalGate != null) {
                context.put(EmailApprovalGate.CONTEXT_KEY, approvalGate);
            }
            // And the sender role's tool ceiling, re-asserted per mail: the stored one is
            // narrowed by it, never widened.
            if (role.toolCeiling() != null) {
                context.put(TurnToolCeiling.CONTEXT_KEY, TurnToolCeiling.toContext(role.toolCeiling()));
            }
            if (replyReview != null) {
                context.put(EmailReplyReview.CONTEXT_KEY, replyReview);
            }
            // sendMail (email plan v3 §10), for this turn only: a send-out target, a
            // sender whose role allows it, send-out enabled, an authenticated sender —
            // and never a send-out recipient's answer.
            if (grantsSendOut(ctx, target, role, authenticated, answer, existingConversation == null ? null : owner)) {
                context.put(SendOutGrant.CONTEXT_KEY, SendOutGrant.contextValue(id, sender, row.id(), target.getTargetId(),
                        UUID.randomUUID().toString()));
            }
            input = renderInput(settings.inputTemplate(), mailData(parsed, attachmentData, true, addressed));
            InputData inputData = new InputData(input, context);
            // The turn carries the mail's ledger key: a turn submitted again for the same
            // mail (stranded-turn recovery) is recognised by the conversation instead of
            // running twice, while the engine still remembers the first.
            inputData.setIdempotencyKey(row.idempotencyKey());
            submit(ctx, row, conversationId, costBefore, inputData);
            noteWithheldRole(id, row, withheldRole, now);
            count(ctx, EmailMetrics.PROCESSED);
            lastTurn.put(id, now);
            LOGGER.infof("Email integration %s: mail %s submitted to conversation %s", sanitize(id), row.id(), sanitize(conversationId));
            return Disposition.SETTLED;
        } catch (QuotaExceededException e) {
            ownerNotifier.notifyOnce(id, ctx.integration().getName(), settings, Reason.QUOTA, now);
            release(row, now.plus(RETRY_SHORT), "quota", now);
            count(ctx, EmailMetrics.BUDGET);
            return Disposition.STOP;
        } catch (RejectedExecutionException e) {
            release(row, now.plus(RETRY_SHORT), "busy", now);
            count(ctx, EmailMetrics.DEFERRED);
            return Disposition.STOP;
        } catch (AgentNotReadyException e) {
            LOGGER.warnf("Email integration %s: target %s is not deployed — mail left for a later poll", sanitize(id), sanitize(target.getName()));
            release(row, now.plus(RETRY_SHORT), "agent_not_ready", now);
            count(ctx, EmailMetrics.DEFERRED);
            return Disposition.DEFERRED;
        } catch (ConversationAwaitingApprovalException | ThreadRaceLost e) {
            release(row, now.plus(RETRY_SHORT), "conversation_busy", now);
            count(ctx, EmailMetrics.DEFERRED);
            return Disposition.DEFERRED;
        } catch (ConversationEndedException | IConversationService.ConversationNotFoundException e) {
            if (intent != null && existingConversation != null) {
                try {
                    userConversationStore.deleteUserConversationIfMatches(intent, userId, existingConversation);
                } catch (IResourceStore.ResourceStoreException ignored) {
                    // the next attempt finds it again and retries the delete
                }
            }
            release(row, now, "conversation_ended", now);
            count(ctx, EmailMetrics.DEFERRED);
            return Disposition.DEFERRED;
        } catch (ProcessingRestrictedException e) {
            finish(row, State.REFUSED, "processing_restricted", now);
            count(ctx, EmailMetrics.BLOCKED);
            return Disposition.SETTLED;
        } catch (IConversationService.InputTooLargeException e) {
            finish(row, State.REFUSED, "too_large:input", now);
            count(ctx, EmailMetrics.TOO_LARGE);
            return Disposition.SETTLED;
        } catch (Exception e) {
            LOGGER.warnf(e, "Email integration %s: mail %s could not start its turn (attempt %d)", sanitize(id), row.id(), attempt);
            String reason = "failed:" + e.getClass().getSimpleName();
            // An outage is nothing about this mail and never ends in a refusal.
            boolean outage = ConnectionFailure.isOne(e);
            String key = (outage ? "connect\n" : "start\n") + row.id();
            Failures failed = Failures.next(failures.getIfPresent(key), now);
            failures.put(key, failed);
            if (outage && failed.attempts() >= MAX_ATTEMPTS) {
                ownerNotifier.notifyOnce(id, ctx.integration().getName(), settings, Reason.FAILED, now);
            } else if (!outage && givenUp(ctx, failed, now)) {
                failures.invalidate(key);
                finish(row, State.REFUSED, reason, now);
                count(ctx, EmailMetrics.FAILED);
                return Disposition.SETTLED;
            }
            release(row, failed.nextAttempt(), reason, now);
            count(ctx, EmailMetrics.FAILED);
            return Disposition.DEFERRED;
        }
    }

    /** Rows one poll resubmits at most. */
    static final int MAX_RESUBMISSIONS_PER_POLL = 20;

    /**
     * Due {@code RECEIVED} rows of {@code integrationId} that already name a
     * conversation: mail to be processed again in that conversation, which the poll
     * has to find in the mailbox by its Message-ID (the cursor no longer lists it).
     * The store filters by integration, so other integrations' due rows — a deleted
     * integration's, which nothing polls any more — never crowd them out.
     */
    public List<LedgerEntry> pendingResubmissions(String integrationId, Instant now) {
        return ledger.findDueResubmissions(integrationId, now, MAX_RESUBMISSIONS_PER_POLL);
    }

    /**
     * The search for a mail to be resubmitted ended at a limit, which does not say
     * that the mail is gone: it is looked for again later, and mail after it first.
     */
    public void resubmissionPostponed(LedgerEntry row, Instant now) {
        ledger.postponeSearch(row, now);
    }

    /**
     * A mail to be resubmitted is in neither the polled nor the move folder any
     * more (someone moved or deleted it): it is refused, and the owners hear about
     * it as a lost mail.
     */
    public void resubmissionLost(IntegrationContext ctx, LedgerEntry row, Instant now) {
        if (ledger.transition(row.id(), State.RECEIVED, State.REFUSED, null, null, "stranded:not_in_mailbox", false, now)) {
            metrics.stranded("lost");
            LOGGER.warnf("Email integration %s: mail %s was to be submitted again but is no longer in the mailbox", sanitize(ctx.integrationId()),
                    row.id());
            ownerNotifier.notifyOnce(ctx.integrationId(), ctx.integration().getName(), ctx.settings(), Reason.LOST, now);
        }
    }

    /**
     * A mail to be resubmitted was found but is over {@code maxMessageBytes} (the
     * limit was lowered since its first turn): it is refused as too large, like a
     * new mail of that size — not as lost, since it is still in the mailbox.
     */
    public void resubmissionTooLarge(IntegrationContext ctx, LedgerEntry row, Instant now) {
        if (ledger.transition(row.id(), State.RECEIVED, State.REFUSED, null, null, "too_large", false, now)) {
            count(ctx, EmailMetrics.TOO_LARGE);
            audit(ctx, row, "too_large", row.recipient());
            LOGGER.infof("Email integration %s: mail %s was to be submitted again but is larger than maxMessageBytes; refused",
                    sanitize(ctx.integrationId()), row.id());
        }
    }

    /**
     * What an existing row means for a re-polled message: settled (mark it),
     * deferred (not due yet), or null when it is due and must be processed now.
     */
    static Disposition dispositionOf(LedgerEntry row, Instant now) {
        return switch (row.state()) {
            // A live claim belongs to the poll that holds it: leave the mail alone (and
            // unmarked). A claim past its deadline is due again — the caller requeues it.
            case RECEIVED, CLAIMED -> row.nextAttemptAt() != null && row.nextAttemptAt().isAfter(now) ? Disposition.DEFERRED : null;
            // Held for a reviewer: recorded for good until decided, so the cursor never
            // waits for it. A release puts it back to RECEIVED for the resubmission path.
            case HELD -> Disposition.SETTLED;
            // TURN_SUBMITTED, DONE, REFUSED: the turn ran, runs, or was decided against —
            // never again. (TURN_SUBMITTED after a crash is the stranded sweep's.)
            case TURN_SUBMITTED, DONE, REFUSED -> Disposition.SETTLED;
            // Outbound states never belong to an inbound row; settle rather than loop.
            case PENDING, SENT, FAILED, SUPPRESSED -> Disposition.SETTLED;
        };
    }

    /**
     * Where the temporary-authentication grace of {@code row} starts: its release
     * for a mail a reviewer released, else its arrival.
     */
    static Instant temporaryGraceStart(LedgerEntry row) {
        Instant released = EmailReviewState.releasedAt(row.review());
        return released != null ? released : row.createdAt();
    }

    /**
     * Whether every failing reviewable check is set to {@code review}
     * ({@code emailControl.onRefused}).
     */
    static boolean reviewable(List<String> failing, EmailChannelSettings settings) {
        for (String reason : failing) {
            boolean review = EmailReviewState.NOT_ALLOWLISTED.equals(reason) ? settings.reviewsNotAllowlisted() : settings.reviewsUnauthenticated();
            if (!review) {
                return false;
            }
        }
        return !failing.isEmpty();
    }

    /**
     * How long a held mail waits for a decision:
     * {@code emailControl.review.expiry}, at most the ledger retention minus one
     * day, so the row outlives its review.
     */
    Duration reviewExpiry(EmailChannelSettings settings) {
        return effectiveReviewExpiry(settings.reviewExpiry(), retention);
    }

    /** The one clamp the hold and the owner notice share. */
    static Duration effectiveReviewExpiry(Duration expiry, Duration retention) {
        Duration max = retention.minusDays(1);
        return max.isNegative() || max.isZero() ? Duration.ofHours(1) : expiry.compareTo(max) > 0 ? max : expiry;
    }

    /**
     * Holds the mail for a reviewer (v3 plan §7.2) — within the daily caps, else it
     * is refused as {@code review_full}. The row records every failing reason, the
     * authentication verdict and the hash of the mail; no body. The reviewers hear
     * about it once per poll batch ({@link #notifyHeld}).
     */
    private Disposition hold(IntegrationContext ctx, LedgerEntry row, List<String> failing, MailAuthentication authentication, String rawHash,
                             String sender, Instant now) {
        String id = ctx.integrationId();
        EmailChannelSettings settings = ctx.settings();
        Instant today = startOfUtcDay(now);
        try {
            if (ledger.countHeldSince(id, null, null, today) >= settings.maxHeldPerDay()) {
                ownerNotifier.notifyOnce(id, ctx.integration().getName(), settings, Reason.REVIEW_FULL, now);
                return refuse(ctx, row, EmailReviewState.REVIEW_FULL, EmailMetrics.REVIEW_FULL, now);
            }
            // The per-domain share counts only mail whose From authenticated: forged mail
            // claiming partner.com must not use up partner.com's share. Unauthenticated
            // mail shares one bucket, whatever domain it claims.
            boolean aligned = authentication.isAuthenticated();
            String domain = sender.substring(sender.lastIndexOf('@') + 1);
            if (ledger.countHeldSince(id, domain, aligned, today) >= settings.maxHeldPerSenderDomainPerDay()) {
                return refuse(ctx, row, EmailReviewState.REVIEW_FULL_DOMAIN, EmailMetrics.REVIEW_FULL, now);
            }
        } catch (RuntimeException e) {
            // A count that cannot be read: try again later rather than hold uncapped.
            return defer(ctx, row, now.plus(RETRY_SHORT), "store_unavailable", EmailMetrics.DEFERRED, now);
        }
        String review = EmailReviewState.held(failing);
        if (!ledger.transitionReview(row.id(), State.RECEIVED, State.HELD, review, verdictId(authentication), rawHash,
                now.plus(reviewExpiry(settings)),
                review, now.plus(reviewExpiry(settings)).plus(retention), now)) {
            count(ctx, EmailMetrics.DEFERRED);
            return Disposition.DEFERRED;
        }
        count(ctx, EmailMetrics.HELD);
        audit(ctx, row, review, sender, "held");
        LOGGER.infof("Email integration %s: mail %s held for review (%s)", sanitize(id), row.id(), review);
        return Disposition.HELD;
    }

    /**
     * Tells the reviewers once that a poll held mail: one notice per batch, at most
     * one per hour per integration ({@link EmailOwnerNotifier#notifyHeld}).
     */
    public void notifyHeld(IntegrationContext ctx, Instant now) {
        try {
            // Asked on every poll, not only one that held mail: a mail held just after
            // this hour's notice is announced on a poll of the next hour.
            List<LedgerEntry> waiting = ledger.findHeld(ctx.integrationId(), EmailOwnerNotifier.MAX_HELD_COUNTED);
            Instant newest = null;
            Instant earliestDeadline = null;
            for (LedgerEntry row : waiting) {
                // The deadline the row was held under, which the sweeper enforces.
                if (row.nextAttemptAt() != null && (earliestDeadline == null || row.nextAttemptAt().isBefore(earliestDeadline))) {
                    earliestDeadline = row.nextAttemptAt();
                }
                if (row.heldAt() != null && (newest == null || row.heldAt().isAfter(newest))) {
                    newest = row.heldAt();
                }
            }
            if (newest == null) {
                return;
            }
            ownerNotifier.notifyHeld(ctx.integrationId(), ctx.integration().getName(), ctx.settings(), waiting.size(), newest, earliestDeadline, now);
        } catch (RuntimeException e) {
            LOGGER.warnf("Email integration %s: the held-mail notice could not be sent: %s", sanitize(ctx.integrationId()), e.getMessage());
        }
    }

    /**
     * {@link #dispositionOf}, after giving a stale claim back: a {@code CLAIMED}
     * row past its deadline did nothing outside EDDI, so it returns to
     * {@code RECEIVED} and this mail is processed again now.
     */
    private Disposition requeueOrDisposition(LedgerEntry row, Instant now) {
        Disposition known = dispositionOf(row, now);
        if (known == null && row.state() == State.CLAIMED
                && ledger.transition(row.id(), State.CLAIMED, State.RECEIVED, null, null, "requeued_stale_claim", false, now)) {
            metrics.stranded("requeued");
            LOGGER.infof("Email integration %s: mail %s was claimed by a poll that never finished; processing it again",
                    sanitize(row.integrationId()),
                    row.id());
        }
        return known;
    }

    /**
     * The role name a send-out recipient's answer runs under (for
     * {@code mail.senderRole}).
     */
    static final String SENDOUT_RECIPIENT_ROLE = "sendout-recipient";

    /**
     * A mail that answers a send-out (email plan v3 §10.4): the {@code SENDOUT} row
     * it answers, and the target (the agent that sent it) it runs with.
     */
    record SendOutAnswer(LedgerEntry root, ChannelTarget target) {
    }

    /**
     * The send-out this mail answers, or {@code null}. It answers one only when its
     * {@code In-Reply-To} (or, failing that, the last id of its {@code References}
     * that EDDI sent) is a {@code SENDOUT} row of this integration that was sent
     * (or is still {@code PENDING}, which the caller waits for), its authenticated
     * {@code From} is exactly that row's recipient, and it arrives within
     * {@code replyWindow} of the send. Anyone else carrying the Message-ID — the
     * requester answering all included — is an ordinary mail.
     *
     * @throws RuntimeException
     *             when the ledger lookup fails: that is not "no match", and the
     *             caller defers the mail
     */
    SendOutAnswer sendOutAnswer(IntegrationContext ctx, InboundMail mail, String sender, boolean authenticated, Instant now) {
        if (!authenticated || sender == null) {
            return null;
        }
        EmailSendOut.Effective sendOut = EmailSendOut.of(ctx.integration().getEmailControl());
        if (!sendOut.enabled() || !sendOut.allowReplies()) {
            return null;
        }
        List<String> candidates = new ArrayList<>();
        if (mail.inReplyTo() != null && !mail.inReplyTo().isBlank()) {
            candidates.add(mail.inReplyTo());
        }
        if (mail.references() != null) {
            for (int i = mail.references().size() - 1; i >= 0; i--) {
                candidates.add(mail.references().get(i));
            }
        }
        LedgerEntry root = null;
        for (String candidate : candidates) {
            Optional<LedgerEntry> sent = ledger.findOutboundByMessageId(candidate);
            if (sent.isPresent()) {
                if (sent.get().kind() == Kind.SENDOUT && ctx.integrationId().equals(sent.get().integrationId())) {
                    root = sent.get();
                }
                break;
            }
        }
        // An uncertain send counts: the answer shows that it arrived.
        boolean mayHaveArrived = root != null && (root.state() == State.SENT || root.state() == State.PENDING
                || EmailSendOutService.outcomeUnknown(root));
        if (!mayHaveArrived || !sender.equals(storedAddress(root))
                || root.createdAt().plus(sendOut.replyWindow()).isBefore(now)) {
            return null;
        }
        String agentId = sendOutAgentOf(root);
        if (agentId == null) {
            return null;
        }
        // The agent must still be a target of the channel: a historical row does not
        // keep alive a route the editor removed.
        List<ChannelTarget> current = ctx.integration().getTargets();
        if (current == null
                || current.stream().noneMatch(t -> t != null && t.getType() == ChannelTarget.TargetType.AGENT && agentId.equals(t.getTargetId()))) {
            return null;
        }
        ChannelTarget target = new ChannelTarget();
        target.setName(SENDOUT_RECIPIENT_ROLE);
        target.setType(ChannelTarget.TargetType.AGENT);
        target.setTargetId(agentId);
        return new SendOutAnswer(root, target);
    }

    /**
     * Records {@code root}, a send-out whose outcome was never written, as
     * {@code SENT}: its recipient answered it.
     *
     * @return whether the row says {@code SENT} now; false when the send's own
     *         worker recorded another outcome, or an erasure stripped the row
     */
    private boolean confirmSendOut(LedgerEntry root, Instant now) {
        if (ledger.complete(root.id(), root.claimToken(), State.SENT, null, null, now)) {
            LOGGER.infof("Email integration %s: send-out %s had no recorded outcome; its recipient's answer shows it was sent",
                    sanitize(root.integrationId()), root.id());
            return true;
        }
        return ledger.findById(root.id()).filter(r -> r.state() == State.SENT && root.recipient().equals(r.recipient())).isPresent();
    }

    /**
     * The agent a {@code SENDOUT} row was sent by: its source is
     * {@code sendout:<agentId>[:<mail row>:<run>]} (no conversation id: the row
     * names none).
     */
    static String sendOutAgentOf(LedgerEntry root) {
        String source = root.sourceRef();
        if (source == null || !source.startsWith("sendout:")) {
            return null;
        }
        String rest = source.substring("sendout:".length());
        int colon = rest.indexOf(':');
        String agentId = colon < 0 ? rest : rest.substring(0, colon);
        return agentId.isBlank() ? null : agentId;
    }

    /**
     * Whether this mail turn gets {@code sendMail}: the target is a send-out target
     * of an integration with send-out enabled, the sender is authenticated and
     * their role allows send-out — and the mail is not a send-out recipient's
     * answer. A mail that continues a conversation runs with that conversation's
     * agent (its owner), whatever the route said: it gets the grant only when that
     * owner is the send-out target's own agent.
     *
     * @param owner
     *            the owner of the conversation the mail continues, or {@code null}
     *            for a new conversation of {@code target}
     */
    static boolean grantsSendOut(IntegrationContext ctx, ChannelTarget target, EmailSenderRoleResolver.Resolved role, boolean authenticated,
                                 SendOutAnswer answer, Owner owner) {
        if (owner != null && (owner.agentId() == null || !owner.agentId().equals(target.getTargetId()))) {
            return false;
        }
        return answer == null && authenticated && role.sendOut() && target.getType() == ChannelTarget.TargetType.AGENT && target.sendsOut()
                && EmailSendOut.of(ctx.integration().getEmailControl()).enabled();
    }

    /** The most of a held mail's text the approver is shown. */
    static final int HELD_MAIL_EXCERPT_CHARS = 2000;
    /** The most attachment names the approver is shown. */
    static final int HELD_MAIL_MAX_ATTACHMENTS = 20;

    /**
     * What the approver of a held mail is shown of it (email plan v3 §8.1): sender,
     * subject, whether the sender was authenticated, the attachment names and the
     * start of the text. It travels in the gate's context value
     * ({@code EmailApprovalGate}) and lands in the pause's approval context, which
     * every approval surface shows — never in the pause reason, which reaches the
     * write-once audit ledger.
     */
    static Map<String, Object> heldMailView(InboundMail mail) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("from", mail.fromAddress());
        view.put("fromName", mail.fromName());
        view.put("subject", mail.subject());
        view.put("authenticated", mail.authentication() != null && mail.authentication().isAuthenticated());
        List<String> attachments = new ArrayList<>();
        for (var attachment : mail.attachments()) {
            if (attachments.size() >= HELD_MAIL_MAX_ATTACHMENTS) {
                break;
            }
            attachments.add(attachment.filename() == null ? "(unnamed)" : attachment.filename());
        }
        view.put("attachments", attachments);
        String text = mail.text() == null ? "" : mail.text();
        boolean cut = text.length() > HELD_MAIL_EXCERPT_CHARS;
        int end = cut && Character.isHighSurrogate(text.charAt(HELD_MAIL_EXCERPT_CHARS - 1)) ? HELD_MAIL_EXCERPT_CHARS - 1 : HELD_MAIL_EXCERPT_CHARS;
        view.put("excerpt", cut ? text.substring(0, end) : text);
        view.put("excerptTruncated", cut);
        return view;
    }

    /** What a rejected mail is answered with in conversation mode by default. */
    static final String DEFAULT_REJECTED_REPLY = "Your request was not approved.";

    /** Earlier rows of a sender {@link #isFirstContact} looks up at most. */
    static final int MAX_FIRST_CONTACT_LOOKUPS = 20;

    /**
     * The new conversation of a mail the email approval gate holds was started
     * paused, before {@code CONVERSATION_START} ran (email plan v3 §8.1): the
     * mail's turn cannot go into a paused conversation, so the row is closed as
     * {@link EmailApprovalNotes#AWAITING_START} with the conversation named. The
     * approval puts it back for the next poll ({@code EmailReplySender}); the
     * sender gets the pause notice now, in conversation mode.
     */
    private Disposition heldBeforeStart(IntegrationContext ctx, LedgerEntry row, String conversationId, String rawHash, Instant now) {
        // The conversation first, then the hold, then the close. A node that dies
        // after the hold leaves a submitted row that names its conversation: the
        // stranded sweep closes it, still held, and the held-mail sweep then settles
        // it. One that dies before the hold leaves a row whose mail is only on the
        // conversation's start step: the stranded sweep hands it back, and its turn
        // waits for approval in its own right. (A hold on a row without a
        // conversation was refused as lost, with the approval left behind.)
        // nextAttemptAt is when the held-mail sweep looks at it first.
        ledger.transition(row.id(), State.TURN_SUBMITTED, State.TURN_SUBMITTED, conversationId, now.plus(strandedAfter), null, false, now);
        String approvalNow = ledger.findById(row.id()).map(LedgerEntry::approvalState).orElse(row.approvalState());
        if (!ledger.transitionApproval(row.id(), approvalNow, EmailApprovalNotes.AWAITING_START, rawHash, now)) {
            LOGGER.warnf("Email integration %s: the hold of mail %s could not be recorded", sanitize(ctx.integrationId()), row.id());
        }
        ledger.transition(row.id(), State.TURN_SUBMITTED, State.DONE, conversationId, now.plus(strandedAfter), EmailApprovalNotes.AWAITING_START,
                false, now);
        // An approver may have decided in the moment between the hold and this close:
        // the
        // approval was recorded, but the row could not be reopened while still
        // submitted.
        // It is closed now, so the approved mail goes back to the poll (the sweep does
        // the
        // same if this node stops before it gets here).
        if (ledger.findById(row.id()).map(LedgerEntry::approvalState).filter(EmailApprovalNotes.START_REOPENING::equals).isPresent()) {
            try {
                replies.completeApprovedStart(row.id(), now);
            } catch (RuntimeException e) {
                LOGGER.warnf("Email integration %s: approved mail %s could not be handed back yet: %s", sanitize(ctx.integrationId()), row.id(),
                        e.getMessage());
            }
        }
        count(ctx, EmailMetrics.PROCESSED);
        LOGGER.infof("Email integration %s: mail %s waits for approval before conversation %s starts", sanitize(ctx.integrationId()), row.id(),
                sanitize(conversationId));
        if (ctx.settings().replies()) {
            try {
                // The pause event may have been handled before the row named the
                // conversation; the notice is idempotent, so asking again is safe.
                LedgerEntry current = ledger.findById(row.id()).orElse(row);
                SimpleConversationMemorySnapshot snapshot = conversationService.readConversation(conversationId, true, false, List.of());
                replies.ensureFor(ctx.settings(), current, snapshot, now);
            } catch (Exception e) {
                LOGGER.warnf("Email integration %s: the pause notice for mail %s could not be queued: %s", sanitize(ctx.integrationId()),
                        row.id(), e.getMessage());
            }
        }
        return Disposition.SETTLED;
    }

    /**
     * Whether this mail is the sender's first contact with {@code target}: no
     * earlier {@code DONE} row from that address on this integration whose
     * conversation belongs to the target's agent and that ran to an answer. An
     * unauthenticated sender is always a first contact — its From proves nothing.
     * Rows expire with the ledger's retention, after which a sender counts as new
     * again. A row that cannot be checked does not count as a contact.
     */
    boolean isFirstContact(String integrationId, String sender, boolean authenticated, ChannelTarget target, LedgerEntry current) {
        if (!authenticated || sender == null) {
            return true;
        }
        List<LedgerEntry> rows;
        try {
            rows = ledger.findByRecipient(sender);
        } catch (RuntimeException e) {
            return true;
        }
        int lookups = 0;
        for (LedgerEntry earlier : rows) {
            if (!integrationId.equals(earlier.integrationId()) || earlier.kind() != Kind.TRIGGER || earlier.direction() != Direction.IN
                    || earlier.state() != State.DONE || earlier.id().equals(current.id()) || earlier.conversationId() == null
                    || earlier.lastError() != null && EmailApprovalNotes.NOT_A_CONTACT.contains(earlier.lastError())
                    || EmailApprovalNotes.AWAITING_START.equals(earlier.approvalState())
                    || EmailApprovalNotes.START_REOPENING.equals(earlier.approvalState())
                    || EmailApprovalNotes.AWAITING_REVIEW.equals(earlier.approvalState())) {
                continue;
            }
            if (++lookups > MAX_FIRST_CONTACT_LOOKUPS) {
                break;
            }
            try {
                var snapshot = conversationService.readConversation(earlier.conversationId(), false, true, List.of());
                if (snapshot != null && target.getTargetId().equals(snapshot.getAgentId())) {
                    return false;
                }
            } catch (Exception e) {
                // gone or unreadable: not a contact
            }
        }
        return true;
    }

    /**
     * Whether a mail of {@code sender} that an approver let through for
     * {@code target}'s agent has not run to its end yet. The sender is
     * authenticated. One that cannot be checked does not count.
     */
    private boolean approvedContactRunning(String integrationId, String sender, ChannelTarget target, LedgerEntry current) {
        try {
            for (LedgerEntry earlier : ledger.findByRecipient(sender)) {
                if (!integrationId.equals(earlier.integrationId()) || earlier.kind() != Kind.TRIGGER || earlier.direction() != Direction.IN
                        || earlier.id().equals(current.id()) || earlier.conversationId() == null
                        || !EmailApprovalNotes.START_APPROVED.equals(earlier.approvalState())
                                && !EmailApprovalNotes.START_REOPENING.equals(earlier.approvalState())
                        || earlier.state() != State.RECEIVED && earlier.state() != State.CLAIMED && earlier.state() != State.TURN_SUBMITTED) {
                    continue;
                }
                try {
                    var snapshot = conversationService.readConversation(earlier.conversationId(), false, true, List.of());
                    if (snapshot != null && target.getTargetId().equals(snapshot.getAgentId())) {
                        return true;
                    }
                } catch (Exception e) {
                    // This one does not count; a later one may still be running.
                    LOGGER.debugf("Email integration %s: the conversation of an approved mail could not be read: %s", sanitize(integrationId),
                            e.getMessage());
                }
            }
        } catch (Exception e) {
            LOGGER.debugf("Email integration %s: approved mails of the sender could not be checked: %s", sanitize(integrationId), e.getMessage());
        }
        return false;
    }

    /**
     * Whether direct mail of {@code sender} to {@code candidate} would wait for
     * approval before the agent runs. A consultation has nobody to wait with: it
     * runs inside another agent's turn. So such a target is not requested at all,
     * rather than run without the hold.
     */
    private boolean holdsBeforeRun(String integrationId, String sender, boolean authenticated, ChannelTarget candidate,
                                   LedgerEntry current) {
        ChannelTarget.ApprovalPolicy policy = candidate.effectiveApprovalPolicy();
        boolean holds = policy == ChannelTarget.ApprovalPolicy.EVERY_TURN
                || policy == ChannelTarget.ApprovalPolicy.FIRST_CONTACT
                        && isFirstContact(integrationId, sender, authenticated, candidate, current);
        if (holds) {
            LOGGER.infof("Email integration %s: mail %s cannot consult target %s: its approvalPolicy %s would hold this mail for approval, "
                    + "and a consultation cannot wait", sanitize(integrationId), current.id(), sanitize(candidate.getName()), policy.json());
        }
        return holds;
    }

    /**
     * The agent target of {@code conversationId}'s own agent: {@code routed} when
     * it names that agent, else the target that does, else null when the agent is
     * readable but matches no target. Null when the conversation's agent cannot be
     * read, or names no target (the routed agent's history is not its history): the
     * caller then fails closed and reviews the mail.
     */
    ChannelTarget agentTargetOf(ChannelIntegrationConfiguration integration, ChannelTarget routed, String conversationId) {
        String agentId;
        try {
            var snapshot = conversationService.readConversation(conversationId, false, true, List.of());
            if (snapshot == null) {
                return null;
            }
            agentId = snapshot.getAgentId();
        } catch (Exception e) {
            return null;
        }
        if (agentId == null) {
            return null;
        }
        if (agentId.equals(routed.getTargetId())) {
            return routed;
        }
        if (integration != null && integration.getTargets() != null) {
            for (ChannelTarget candidate : integration.getTargets()) {
                if (candidate != null && candidate.getType() != ChannelTarget.TargetType.GROUP && agentId.equals(candidate.getTargetId())) {
                    return candidate;
                }
            }
        }
        // The conversation's agent has no target any more: the routed agent's history
        // says nothing about it, so the caller fails closed and reviews the mail.
        return null;
    }

    /**
     * The target whose approval gate governs a mail that continues
     * {@code conversationId}: the target of the conversation's own agent, not the
     * one this mail was routed to. Routing is the sender's choice (a plus-tag, a
     * word of the subject, or neither), while the conversation a reply continues is
     * decided by the thread — so without this a reply routed to a target with a
     * weaker policy would run that policy on another target's agent, and record it
     * on the conversation for its later turns.
     * <ul>
     * <li>every agent target carries the same gate: the routed one (nothing to
     * confuse, and no read);</li>
     * <li>the conversation's agent is the routed target's: the routed one;</li>
     * <li>exactly one other target names the conversation's agent: that one;</li>
     * <li>otherwise — the agent cannot be read, or no single target names it —
     * {@code null}: the caller fails closed.</li>
     * </ul>
     * Two targets of the <em>same</em> agent are not told apart: either may run
     * that agent, which is what the integration's configuration says.
     */
    ChannelTarget gateTargetOf(ChannelIntegrationConfiguration integration, ChannelTarget routed, String conversationId) {
        List<ChannelTarget> agentTargets = new ArrayList<>();
        if (integration != null && integration.getTargets() != null) {
            for (ChannelTarget candidate : integration.getTargets()) {
                if (candidate != null && candidate.getType() != ChannelTarget.TargetType.GROUP && candidate.getTargetId() != null) {
                    agentTargets.add(candidate);
                }
            }
        }
        // No agent target left (a GROUP-only configuration) is not "all the same gate":
        // allMatch is vacuously true there, and the routed GROUP target would then
        // govern a reply on an earlier AGENT conversation. Fall through to the lookup.
        if (!agentTargets.isEmpty() && agentTargets.stream().allMatch(candidate -> sameGate(candidate, routed))) {
            return routed;
        }
        String agentId;
        try {
            var snapshot = conversationService.readConversation(conversationId, false, true, List.of());
            agentId = snapshot == null ? null : snapshot.getAgentId();
        } catch (Exception e) {
            agentId = null;
        }
        if (agentId == null) {
            return null;
        }
        if (agentId.equals(routed.getTargetId())) {
            return routed;
        }
        ChannelTarget own = null;
        for (ChannelTarget candidate : agentTargets) {
            if (agentId.equals(candidate.getTargetId())) {
                if (own != null && !sameGate(own, candidate)) {
                    return null;
                }
                own = candidate;
            }
        }
        return own;
    }

    /**
     * The policy for a mail whose conversation's target is unknown: it may be any
     * agent target's, so the one that holds the most; never less than
     * {@code actions}.
     */
    private static ChannelTarget.ApprovalPolicy strictestPolicy(ChannelIntegrationConfiguration integration) {
        var strictest = ChannelTarget.ApprovalPolicy.ACTIONS;
        for (ChannelTarget candidate : integration.getTargets()) {
            if (candidate == null || candidate.getType() == ChannelTarget.TargetType.GROUP) {
                continue;
            }
            var policy = candidate.effectiveApprovalPolicy();
            if (policy == ChannelTarget.ApprovalPolicy.EVERY_TURN) {
                return policy;
            }
            if (policy == ChannelTarget.ApprovalPolicy.FIRST_CONTACT) {
                strictest = policy;
            }
        }
        return strictest;
    }

    /** Whether two targets carry the same approval policy and read-only tools. */
    private static boolean sameGate(ChannelTarget first, ChannelTarget second) {
        List<String> firstTools = first.getReadOnlyTools() == null ? List.of() : first.getReadOnlyTools();
        List<String> secondTools = second.getReadOnlyTools() == null ? List.of() : second.getReadOnlyTools();
        return first.effectiveApprovalPolicy() == second.effectiveApprovalPolicy() && firstTools.equals(secondTools);
    }

    /**
     * The reply review of this mail's turn (email plan v3 §8.2), or null when its
     * reply goes out unreviewed: conversation mode, an agent target, and
     * {@code emailControl.replyReview} asking for it — {@code always};
     * {@code firstContact} for a sender's first answered mail to the target
     * ({@link #isFirstContact}); {@code external} when the reply's recipient (as
     * {@link EmailReplyRecipients} chooses it, Reply-To included) is outside
     * {@code internalDomains}, or, under a thread audience, a copied address on the
     * mail is ({@link EmailReplyRecipients#threadNamesExternal}). A recipient that
     * cannot be chosen counts as external.
     */
    Context replyReviewOf(String integrationId, EmailChannelSettings settings, ChannelTarget target, LedgerEntry row, InboundMail parsed,
                          String sender, boolean authenticated) {
        if (!settings.replies() || target.getType() == ChannelTarget.TargetType.GROUP) {
            return null;
        }
        EmailControl.ReplyReview mode = settings.replyReview();
        boolean review = switch (mode) {
            case NEVER -> false;
            case ALWAYS -> true;
            case FIRST_CONTACT -> isFirstContact(integrationId, sender, authenticated, target, row);
            case EXTERNAL -> {
                // The mail has not run yet, so the reply's checks cannot be asked; only
                // where it would go — the sender, or its Reply-To under honorReplyTo.
                String recipient;
                try {
                    recipient = sender == null ? null : EmailReplyRecipients.recipientOf(settings, sender, mailData(parsed, List.of(), false));
                } catch (RuntimeException e) {
                    recipient = null;
                }
                yield recipient == null || !settings.isInternal(recipient)
                        || EmailReplyRecipients.threadNamesExternal(settings, mailData(parsed, List.of(), false));
            }
        };
        if (!review) {
            return null;
        }
        return EmailReplyReview.contextValue(mode.json(), replyReviewReason(target, mode));
    }

    /**
     * What the approver of a reply review is shown: the target and why it waits —
     * never the recipient or the subject (the reason reaches the audit ledger).
     */
    static String replyReviewReason(ChannelTarget target, EmailControl.ReplyReview mode) {
        String why = switch (mode) {
            case FIRST_CONTACT -> "it answers a sender's first mail";
            case EXTERNAL -> "it goes to an address outside the internal domains";
            default -> "every reply is reviewed";
        };
        String text = "The reply to a mail to target '" + target.getName() + "' waits for review before it is sent: " + why
                + ". Approve, edit or reject it; a rejected or expired review sends nothing.";
        return text.length() > 500 ? text.substring(0, 497) + "..." : text;
    }

    /**
     * What a rejected held mail is answered with: the target's text, else the
     * default in conversation mode; nothing in trigger mode, which never replies.
     */
    static String rejectedReply(ChannelTarget target, EmailChannelSettings settings) {
        if (!settings.replies()) {
            return null;
        }
        return target.getRejectedReply() != null && !target.getRejectedReply().isBlank() ? target.getRejectedReply() : DEFAULT_REJECTED_REPLY;
    }

    /**
     * What the approver is shown for a held mail: the target and whether the sender
     * was authenticated — never the address or the subject, because a pause reason
     * reaches the write-once audit ledger and the sender's own pause notice. The
     * mail itself is on the paused step (input and {@code context.mail}).
     */
    static String preRunReason(ChannelTarget target, boolean authenticated) {
        String text = "A mail to target '" + target.getName() + "' from " + (authenticated ? "an authenticated" : "an unauthenticated")
                + " sender waits for approval before the agent runs. The approval shows the mail.";
        return text.length() > 500 ? text.substring(0, 497) + "..." : text;
    }

    /**
     * A mail under a thread audience lost the race to start a thread's shared
     * conversation to a mail whose sender it cannot be shown to share it with: it
     * waits, and the next attempt finds the conversation and applies the
     * participant guard.
     */
    static final class ThreadRaceLost extends RuntimeException {
        ThreadRaceLost() {
            super("lost the race for a thread's conversation", null, false, false);
        }
    }

    /**
     * Starts the conversation and maps it under {@code intent}. A mail that loses
     * the race to map it joins the winner's conversation — under a thread audience
     * ({@code threadSettings} not null) only when {@code sender} is a participant
     * of it, since the key there does not name the sender.
     */
    private String startConversation(String agentId, String userId, String integrationId, String intent, Context approvalGate,
                                     Map<String, Object> heldMail, Set<String> toolCeiling, EmailChannelSettings threadSettings, String sender)
            throws Exception {
        // The taint (email plan v3 §5.3): this conversation, and every one it starts,
        // cannot change channel integrations or decide approvals.
        Map<String, Context> startContext = new LinkedHashMap<>();
        startContext.put(INTEGRATION_CONTEXT_KEY, new Context(Context.ContextType.string, integrationId));
        startContext.put(TurnOrigin.CONTEXT_KEY, new Context(Context.ContextType.string, TurnOrigin.EMAIL));
        // The email approval gate covers the CONVERSATION_START turn too: it can call
        // tools like any other.
        if (approvalGate != null) {
            startContext.put(EmailApprovalGate.CONTEXT_KEY, approvalGate);
        }
        if (heldMail != null) {
            startContext.put(MAIL_CONTEXT_KEY, new Context(Context.ContextType.object, heldMail));
        }
        // The sender role's tool ceiling (§9) holds from the CONVERSATION_START turn
        // on.
        if (toolCeiling != null) {
            startContext.put(TurnToolCeiling.CONTEXT_KEY, TurnToolCeiling.toContext(toolCeiling));
        }
        String conversationId = conversationService.startConversation(Deployment.Environment.production, agentId, userId, startContext)
                .conversationId();
        if (intent == null) {
            return conversationId;
        }
        try {
            userConversationStore.createUserConversation(
                    new UserConversation(intent, userId, Deployment.Environment.production, agentId, conversationId));
        } catch (IResourceStore.ResourceAlreadyExistsException race) {
            UserConversation winner = userConversationStore.readUserConversation(intent, userId);
            if (winner != null && winner.getConversationId() != null && !winner.getConversationId().equals(conversationId)) {
                endQuietly(conversationId);
                if (threadSettings != null && !participantOf(winner.getConversationId(), threadSettings, sender)) {
                    throw new ThreadRaceLost();
                }
                return winner.getConversationId();
            }
        }
        return conversationId;
    }

    private void submit(IntegrationContext ctx, LedgerEntry row, String conversationId, double costBefore, InputData inputData) throws Exception {
        // A reply is built from the conversation's outputs (the first one includes the
        // CONVERSATION_START output) and needs each step's context, which only the
        // detailed projection keeps — so conversation mode asks for all of it.
        boolean replies = ctx.settings().replies();
        conversationService.say(conversationId, replies, !replies, Collections.emptyList(), inputData, false,
                new IConversationService.ConversationResponseHandler() {
                    @Override
                    public void onComplete(SimpleConversationMemorySnapshot snapshot) {
                        completed(ctx, row, conversationId, snapshot, costBefore, false);
                    }

                    @Override
                    public void onSkipped(SimpleConversationMemorySnapshot snapshot) {
                        completed(ctx, row, conversationId, snapshot, costBefore, true);
                    }
                });
    }

    /**
     * The turn finished: record its cost against the day's budget, in conversation
     * mode hand its output to the reply sender (before the row is closed, so a
     * crash in between leaves a row the stranded sweep rebuilds the reply for), and
     * close the row.
     */
    void completed(IntegrationContext ctx, LedgerEntry row, String conversationId, SimpleConversationMemorySnapshot snapshot, double costBefore,
                   boolean skipped) {
        String integrationId = ctx.integrationId();
        Instant now = Instant.now();
        // The cost first: it is recorded once, here — the stranded sweep that rebuilds
        // a reply which could not be queued below never sees the turn's cost.
        try {
            double after = snapshot != null && snapshot.getConversationCost() != null ? snapshot.getConversationCost() : 0.0;
            double delta = after - costBefore;
            if (Double.isFinite(delta) && delta > 0.0) {
                stateStore.addSpend(integrationId, now.atZone(ZoneOffset.UTC).toLocalDate().toString(), delta, now);
            }
        } catch (RuntimeException e) {
            LOGGER.warnf("Email integration %s: the cost of mail %s could not be recorded: %s", sanitize(integrationId), row.id(), e.getMessage());
        }
        // Trigger mode never replies: a turn that ran is a contact there.
        boolean answered = true;
        if (!skipped && ctx.settings().replies()) {
            LedgerEntry current;
            try {
                current = ledger.findById(row.id()).orElse(row);
                if (snapshot != null && snapshot.getConversationState() == ConversationState.AWAITING_HUMAN) {
                    // The pause notice, written here as well as by the pause-committed
                    // event (both are idempotent). That event fires once and swallows a
                    // store error, and once this row is DONE the stranded sweep no
                    // longer looks at it: a failure here leaves the row TURN_SUBMITTED,
                    // and the sweep rebuilds the notice (o31-1).
                    replies.ensureFor(ctx.settings(), current, snapshot, now);
                } else {
                    replies.onTurnCompleted(integrationId, ctx.settings(), current, conversationId, snapshot, now);
                }
            } catch (RuntimeException e) {
                // The row stays TURN_SUBMITTED; the stranded sweep rebuilds the reply.
                LOGGER.warnf("Email integration %s: the reply to mail %s could not be queued: %s", sanitize(integrationId), row.id(),
                        e.getMessage());
                return;
            }
            try {
                answered = replies.answered(current, conversationId, snapshot);
            } catch (RuntimeException e) {
                // Not known to be answered: leave the row submitted (as for a reply that
                // could not be queued) so the stranded sweep looks again, rather than
                // closing it no_reply and hiding an answered mail from the next
                // first-contact check.
                LOGGER.warnf("Email integration %s: whether mail %s was answered could not be read: %s", sanitize(integrationId), row.id(),
                        e.getMessage());
                return;
            }
        }
        ConversationState state = snapshot != null ? snapshot.getConversationState() : null;
        boolean conversationMode = !skipped && ctx.settings().replies();
        String note = completionNote(skipped, state, answered, conversationMode);
        // Only a skip from BEFORE the turn ran is retried: a lease loss reports the
        // same skipped outcome after an allowed POST may have executed, and a retry
        // would repeat it. Those settle as before.
        boolean notRun = skipped && snapshot != null && snapshot.getError() != null
                && TurnError.CEILING_REFRESH_FAILED.equals(snapshot.getError().code());
        if (notRun) {
            // The turn did not run (its tool-ceiling refresh failed, reported as busy), so
            // the mail is not answered yet. Releasing it is a retry; a terminal DONE would
            // lose it. After MAX_ATTEMPTS it settles as before.
            int attempt = row.attempts() + 1;
            if (attempt < MAX_ATTEMPTS) {
                LOGGER.warnf("Email integration %s: the turn of mail %s was skipped by the conversation (state %s); retrying it (attempt %d)",
                        sanitize(integrationId), row.id(), state, attempt);
                try {
                    release(row, now.plus(RETRY_SHORT.multipliedBy(attempt)), "turn_skipped", now);
                } catch (RuntimeException e) {
                    LOGGER.warnf("Email integration %s: mail %s could not be released for a retry: %s", sanitize(integrationId), row.id(),
                            e.getMessage());
                }
                return;
            }
            LOGGER.warnf("Email integration %s: the turn of mail %s was skipped by the conversation (state %s) on its last attempt; not retried",
                    sanitize(integrationId), row.id(), state);
        }
        boolean closed;
        try {
            closed = ledger.transition(row.id(), State.TURN_SUBMITTED, State.DONE, null, null, note, false, now);
        } catch (RuntimeException e) {
            // The stranded sweep resolves the row from the conversation's state.
            LOGGER.warnf("Email integration %s: mail %s could not be marked done: %s", sanitize(integrationId), row.id(), e.getMessage());
            return;
        }
        if (closed && conversationMode && AWAITING_HUMAN.equals(note)) {
            clearIfAnsweredMeanwhile(integrationId, row, conversationId, snapshot, now);
        }
    }

    /**
     * A paused mail's row was just closed {@code awaiting_human}. When its reply
     * review was approved, and the reply queued, while the row was still being
     * closed, that approval found no note to clear ({@code EmailReplySender} clears
     * it only on a closed row): this second look does, so whichever of the two
     * writes last, the answered mail ends up a contact.
     */
    private void clearIfAnsweredMeanwhile(String integrationId, LedgerEntry row, String conversationId, SimpleConversationMemorySnapshot snapshot,
                                          Instant now) {
        try {
            if (replies.answered(row, conversationId, snapshot)) {
                ledger.transition(row.id(), State.DONE, State.DONE, null, null, null, false, now);
            }
        } catch (RuntimeException e) {
            LOGGER.debugf("Email integration %s: mail %s: whether its reply was queued meanwhile is unknown: %s", sanitize(integrationId),
                    row.id(), e.getMessage());
        }
    }

    /**
     * The note a paused mail's row is closed with ({@code firstContact}: no
     * contact).
     */
    static final String AWAITING_HUMAN = "awaiting_human";

    /**
     * The note a mail's row is closed with once its turn finished — by the turn's
     * callback, and by the stranded sweep for a turn whose callback never came. A
     * turn that ran to its end without a reply (nothing to send, or a reply that
     * was held, refused or suppressed) answered nothing: no contact for
     * {@code firstContact}, so the sender's next mail is still their first. A
     * paused turn whose reply is already on its way (a review approved in the
     * meantime) is an answered one.
     *
     * @param answered
     *            whether the mail's reply row is pending or sent (conversation
     *            mode)
     * @param conversationMode
     *            whether the integration replies; in trigger mode a turn that ran
     *            to its end is a contact
     */
    static String completionNote(boolean skipped, ConversationState state, boolean answered, boolean conversationMode) {
        if (skipped) {
            return "turn_skipped";
        }
        if (state == ConversationState.ERROR || state == ConversationState.EXECUTION_INTERRUPTED) {
            return "turn_failed";
        }
        if (state == ConversationState.AWAITING_HUMAN) {
            return conversationMode && answered ? null : AWAITING_HUMAN;
        }
        return !conversationMode || answered ? null : EmailApprovalNotes.NO_REPLY;
    }

    private void storeAttachments(IntegrationContext ctx, InboundMail mail, String conversationId, String userId,
                                  List<Map<String, Object>> described, Map<String, Context> context) {
        EmailChannelSettings settings = ctx.settings();
        if (settings.attachments() == EmailChannelSettings.Attachments.DROP) {
            return;
        }
        IAttachmentStore store = attachmentStore != null && attachmentStore.isResolvable() ? attachmentStore.get() : null;
        int stored = 0;
        for (MailAttachment attachment : mail.attachments()) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("filename", attachment.filename());
            entry.put("contentType", attachment.contentType());
            entry.put("size", attachment.size());
            entry.put("inline", attachment.inline());
            String skipped = null;
            if (settings.attachments() == EmailChannelSettings.Attachments.STORE) {
                skipped = storeRefusal(attachment, settings.attachmentMimeTypes(), store, stored);
                if (skipped == null) {
                    try {
                        var saved = store.store(attachment.content().toByteArray(), mimeOf(attachment), attachment.filename(), conversationId, null,
                                userId);
                        entry.put("attachmentId", saved.storageRef());
                        Map<String, Object> reference = new LinkedHashMap<>();
                        reference.put("storageRef", saved.storageRef());
                        if (attachment.filename() != null) {
                            reference.put("fileName", attachment.filename());
                        }
                        context.put("attachment_" + stored, new Context(Context.ContextType.object, reference));
                        stored++;
                    } catch (IAttachmentStore.AttachmentStoreException | RuntimeException e) {
                        skipped = e instanceof IAttachmentStore.AttachmentRejectedException
                                || e instanceof IAttachmentStore.AttachmentQuotaExceededException ? "store_refused" : "store_unavailable";
                        LOGGER.infof("Email integration %s: an attachment was not stored: %s", sanitize(ctx.integrationId()), e.getMessage());
                    }
                }
            }
            if (skipped != null) {
                entry.put("skipped", skipped);
            }
            described.add(entry);
        }
    }

    /**
     * Why an attachment is not stored, or null when it may be. Executables never.
     */
    static String storeRefusal(MailAttachment attachment, List<String> allowedTypes, IAttachmentStore store, int storedSoFar) {
        if (attachment.executable() || attachment.skipReason() == MailAttachment.SkipReason.EXECUTABLE) {
            return "executable";
        }
        if (!attachment.hasContent()) {
            return attachment.skipReason() == MailAttachment.SkipReason.TOO_LARGE ? "too_large" : "no_content";
        }
        if (!mimeAllowed(mimeOf(attachment), allowedTypes)) {
            return "type_not_allowed";
        }
        if (store == null) {
            return "store_unavailable";
        }
        if (storedSoFar >= MAX_STORED_ATTACHMENTS) {
            return "too_many";
        }
        return null;
    }

    static boolean mimeAllowed(String mimeType, List<String> allowedTypes) {
        if (mimeType == null || allowedTypes == null) {
            return false;
        }
        String type = mimeType.toLowerCase(Locale.ROOT);
        for (String allowed : allowedTypes) {
            String pattern = allowed.trim().toLowerCase(Locale.ROOT);
            if (pattern.endsWith("/*") ? type.startsWith(pattern.substring(0, pattern.length() - 1)) : type.equals(pattern)) {
                return true;
            }
        }
        return false;
    }

    private static String mimeOf(MailAttachment attachment) {
        String type = attachment.contentType();
        if (type == null) {
            return "application/octet-stream";
        }
        int semicolon = type.indexOf(';');
        return (semicolon >= 0 ? type.substring(0, semicolon) : type).trim().toLowerCase(Locale.ROOT);
    }

    /**
     * The {@code mail} map: what the agent sees of the message (email plan §10).
     * Untrusted input, every field of it. {@code text} only goes to the template,
     * not into the context (the rendered input already carries it).
     */
    static Map<String, Object> mailData(InboundMail mail, List<Map<String, Object>> attachments, boolean withText) {
        return mailData(mail, attachments, withText, Map.of());
    }

    /**
     * {@link #mailData(InboundMail, List, boolean)} plus what EDDI decided about
     * the mail: {@code addressing} ({@code addressed}, {@code why}) and
     * {@code route} ({@code target}, {@code source}, {@code alsoAddressed}, and
     * {@code redirectRefused} when the mail continues another agent's
     * conversation).
     */
    static Map<String, Object> mailData(InboundMail mail, List<Map<String, Object>> attachments, boolean withText, Map<String, Object> decided) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("from", mail.fromAddress());
        data.put("fromName", mail.fromName());
        data.put("to", mail.to().stream().map(MailAddress::address).toList());
        data.put("cc", mail.cc().stream().map(MailAddress::address).toList());
        data.put("subject", mail.subject());
        data.put("date", mail.date() == null ? null : mail.date().toString());
        data.put("messageId", mail.messageId());
        data.put("inReplyTo", mail.inReplyTo());
        data.put("references", mail.references());
        data.put("replyTo", mail.replyTo().stream().map(MailAddress::address).toList());
        data.put("authentication", verdictId(mail.authentication()));
        data.put("signingDomain", mail.authentication().signingDomain());
        data.put("quotedHistoryRemoved", mail.quotedHistoryRemoved());
        data.put("attachments", attachments);
        data.put("anomalies", mail.anomalies().stream().map(a -> a.name().toLowerCase(Locale.ROOT)).sorted().toList());
        data.putAll(decided);
        if (withText) {
            data.put("text", mail.text());
        }
        return data;
    }

    /**
     * The author's template rendered with the mail as data. The template is
     * configuration; the mail never is — Qute substitutes values, it does not
     * re-evaluate them, so a {@code {…}} in a subject is printed, not run. A
     * template that cannot be rendered falls back to subject and text joined in
     * Java, with no template involved.
     */
    String renderInput(String template, Map<String, Object> mail) {
        String fallback = String.valueOf(mail.getOrDefault("subject", "")) + "\n\n" + mail.getOrDefault("text", "");
        try {
            String rendered = templatingEngine.processTemplate(template, Map.of(MAIL_CONTEXT_KEY, mail), ITemplatingEngine.TemplateMode.TEXT);
            return rendered == null || rendered.isBlank() ? fallback : rendered;
        } catch (Exception e) {
            LOGGER.warnf("Email inputTemplate could not be rendered — using subject and text: %s", sanitize(e.getMessage()));
            return fallback;
        }
    }

    /** Key of {@link EmailAddressing.Addressing#toMap()} in the mail map. */
    static final String ADDRESSING_KEY = "addressing";
    /** Key of {@link RouteDecision#toMap()} in the mail map. */
    static final String ROUTE_KEY = "route";
    /** Key of {@link EmailReplyAudience.Audience#toMap()} in the mail map. */
    static final String AUDIENCE_KEY = "audience";

    /**
     * Who will read the answer to {@code mail} in a conversation of
     * {@code conversationUserId}: the same function, on the same signed headers,
     * that every send attempt applies.
     */
    static EmailReplyAudience.Audience audienceOf(String integrationId, EmailChannelSettings settings, InboundMail mail, String sender,
                                                  String conversationUserId, Predicate<String> readEveryReply) {
        Map<String, Object> mailMap = mailData(mail, List.of(), false);
        String to = EmailReplyRecipients.recipientOf(settings, sender, mailMap);
        return EmailReplyAudience.compute(integrationId, settings, mailMap, to, conversationUserId, readEveryReply);
    }

    /**
     * Key in the {@code mail} context: the sender's role (email plan v3 §9), for a
     * prompt to adapt its tone. Never read back for enforcement.
     */
    static final String SENDER_ROLE_KEY = "senderRole";

    /** Every address mail from which is this integration's own. */
    private static Set<String> ownSenders(EmailChannelSettings settings) {
        Set<String> own = new LinkedHashSet<>(settings.aliases());
        if (settings.address() != null) {
            own.add(settings.address());
        }
        return own;
    }

    /**
     * Whether {@code sender} may reach {@code target}: always, unless the target
     * names {@code allowedSenders} — then only an authenticated sender matching one
     * (email v2 plan §7.6).
     */
    static boolean mayReach(ChannelTarget target, String sender, boolean authenticated) {
        List<String> allowed = target.getAllowedSenders();
        if (allowed == null || allowed.isEmpty()) {
            return true;
        }
        return authenticated && SenderPatterns.matchesAny(sender, allowed);
    }

    /** Whether any target of the integration names {@code allowedSenders}. */
    static boolean anyTargetRestrictsSenders(ChannelIntegrationConfiguration integration) {
        if (integration == null || integration.getTargets() == null) {
            return false;
        }
        return integration.getTargets().stream()
                .anyMatch(target -> target != null && target.getAllowedSenders() != null && !target.getAllowedSenders().isEmpty());
    }

    /**
     * The agent a conversation belongs to and what it has cost so far;
     * {@code unreadable} when its memory could not be read for a reason other than
     * its absence.
     */
    record Owner(String agentId, double cost, boolean unreadable, String userId) {
        Owner(String agentId, double cost, boolean unreadable) {
            this(agentId, cost, unreadable, null);
        }
    }

    /**
     * A retry that now runs anonymously (live authentication failed after an
     * identified attempt had started the conversation) must not reuse that
     * conversation: it belongs to the identified user, whose recalled properties it
     * would load. Only an anonymous conversation is reused for an anonymous turn;
     * an unreadable one counts as not matching, so a fresh one starts.
     */
    private boolean sameIdentityClass(String conversationId, String userId) {
        if (userId == null || !userId.startsWith(EmailUserIdentity.ANONYMOUS_PREFIX)) {
            return true;
        }
        try {
            var snapshot = conversationService.readConversation(conversationId, false, true, List.of());
            String owner = snapshot == null ? null : snapshot.getUserId();
            return owner != null && owner.startsWith(EmailUserIdentity.ANONYMOUS_PREFIX);
        } catch (Exception e) {
            return false;
        }
    }

    /** Whether a recorded conversation may be reused by this attempt. */
    private enum RecordedMatch {
        MATCHES, MISMATCH, UNREADABLE
    }

    /**
     * A recorded conversation serves a send-out answer only when it runs as exactly
     * this answer's identity, and an ordinary mail never reuses a send-out answer's
     * conversation (qualification as an answer can be lost between attempts). An
     * unreadable owner is its own outcome: the caller defers the row, never reuses
     * the conversation or starts a replacement during a store failure.
     */
    private RecordedMatch recordedMatch(String conversationId, String userId, boolean answer) {
        Owner recorded = ownerOf(conversationId);
        if (recorded.unreadable()) {
            return RecordedMatch.UNREADABLE;
        }
        if (recorded.userId() == null) {
            return RecordedMatch.MATCHES;
        }
        boolean matches = answer ? recorded.userId().equals(userId) : !recorded.userId().startsWith(EmailUserIdentity.SENDOUT_PREFIX);
        return matches ? RecordedMatch.MATCHES : RecordedMatch.MISMATCH;
    }

    private Owner ownerOf(String conversationId) {
        try {
            var snapshot = conversationService.readConversation(conversationId, false, true, List.of());
            if (snapshot == null) {
                return new Owner(null, 0.0, false);
            }
            return new Owner(snapshot.getAgentId(), snapshot.getConversationCost() != null ? snapshot.getConversationCost() : 0.0, false,
                    snapshot.getUserId());
        } catch (IResourceStore.ResourceNotFoundException e) {
            return new Owner(null, 0.0, false);
        } catch (Exception e) {
            return new Owner(null, 0.0, true);
        }
    }

    /**
     * Whether the sender may reach the conversation's owner agent {@code agentId}
     * through any addressable agent target of the integration that is that agent's.
     * Several targets can name one agent with different {@code allowedSenders}, and
     * which of them started the conversation is not recorded, so the sender passes
     * when one of them admits it: they could reach the agent through that target
     * directly. The target the mail was routed to does not decide it, even when it
     * is one of the agent's (a plain reply routes to the default target). Only when
     * no target is that agent's any more (the conversation outlived its target)
     * does {@code routed} decide, as it would for a new conversation. True when the
     * owner is unknown (the caller defers instead when any target restricts its
     * senders).
     */
    static boolean ownerAdmits(ChannelIntegrationConfiguration integration, String agentId, ChannelTarget routed, String sender,
                               boolean authenticated) {
        return ownerAdmits(integration, agentId, routed, sender, authenticated, null);
    }

    /**
     * As
     * {@link #ownerAdmits(ChannelIntegrationConfiguration, String, ChannelTarget, String, boolean)},
     * and, when the sender's role restricts targets, the admitting target must also
     * be one the role may reach.
     */
    static boolean ownerAdmits(ChannelIntegrationConfiguration integration, String agentId, ChannelTarget routed, String sender,
                               boolean authenticated, EmailSenderRoleResolver.Resolved role) {
        if (agentId == null) {
            return true;
        }
        boolean roleRestrictsTargets = role != null && role.targets() != null;
        boolean any = false;
        if (integration != null && integration.getTargets() != null) {
            for (ChannelTarget candidate : integration.getTargets()) {
                if (candidate != null && !candidate.isObserveMode() && candidate.getType() != ChannelTarget.TargetType.GROUP
                        && agentId.equals(candidate.getTargetId())) {
                    if (mayReach(candidate, sender, authenticated) && (!roleRestrictsTargets || role.allowsTarget(candidate))) {
                        return true;
                    }
                    any = true;
                }
            }
        }
        if (roleRestrictsTargets) {
            return false;
        }
        return !any && (routed == null || mayReach(routed, sender, authenticated));
    }

    /**
     * Whether the sender's role may reach the agent that owns a continued
     * conversation: some target naming that agent must be one the role may reach.
     */
    static boolean roleAdmitsOwner(ChannelIntegrationConfiguration integration, String ownerAgentId,
                                   EmailSenderRoleResolver.Resolved role) {
        if (role.targets() == null) {
            // No target restriction; a tool ceiling travels with the turn's context.
            return true;
        }
        if (ownerAgentId == null || integration.getTargets() == null) {
            return false;
        }
        for (ChannelTarget candidate : integration.getTargets()) {
            if (candidate != null && ownerAgentId.equals(candidate.getTargetId()) && candidate.getType() != ChannelTarget.TargetType.GROUP
                    && role.allowsTarget(candidate)) {
                return true;
            }
        }
        return false;
    }

    static String verdictId(MailAuthentication authentication) {
        return authentication.verdict().name().toLowerCase(Locale.ROOT).replace('_', '-');
    }

    /**
     * First id in References, else In-Reply-To, else the message itself. No
     * subjects.
     */
    static String threadRoot(InboundMail mail) {
        return EmailThreads.threadRoot(mail);
    }

    /**
     * The conversation a conversation-mode mail continues, found through EDDI's own
     * replies: the first id in {@code In-Reply-To}, then {@code References} newest
     * first, that the ledger records as a reply this integration sent. Null when
     * there is none, or when {@code sender} may not continue it.
     * <p>
     * <b>The hijack guard</b> for this path: a Message-ID travels in every forward,
     * so naming it proves nothing. The sender must be the authenticated address
     * that started the conversation (its first inbound mail) or, with
     * {@code threadParticipants: anyAuthenticatedParticipant} or
     * {@code replyAudience: thread}, an address one of its sent replies went to, as
     * {@code To} or {@code Cc}. Anyone else falls through to the thread key, which
     * holds their own address (or, under a thread audience, is guarded the same
     * way), and so starts their own conversation.
     */
    String continuedConversation(String integrationId, EmailChannelSettings settings, InboundMail mail, String sender) {
        List<String> referenced = new ArrayList<>();
        if (mail.inReplyTo() != null) {
            referenced.add(mail.inReplyTo());
        }
        List<String> references = new ArrayList<>(mail.references());
        Collections.reverse(references);
        referenced.addAll(references);
        int checked = 0;
        for (String id : referenced) {
            if (checked++ >= EmailLoopGuard.MAX_REFERENCES_CHECKED) {
                break;
            }
            Optional<LedgerEntry> sent = ledger.findByMessage(integrationId, Direction.OUT, id);
            if (sent.isEmpty() || sent.get().kind() != Kind.REPLY || sent.get().conversationId() == null) {
                continue;
            }
            String conversationId = sent.get().conversationId();
            return participantOf(conversationId, settings, sender) ? conversationId : null;
        }
        return null;
    }

    /**
     * Whether the conversation runs as its integration's {@code email-thread:}
     * identity. A conversation that cannot be read counts as one: the strict rule
     * is the one that fails closed.
     */
    private boolean runsAsThreadIdentity(String conversationId, Optional<LedgerEntry> first) {
        Owner owner = ownerOf(conversationId);
        if (owner.unreadable()) {
            return true;
        }
        return first.isPresent() && EmailUserIdentity.isThreadIdentityOf(owner.userId(), first.get().integrationId());
    }

    /**
     * Whether a mail handed back with {@code conversationId} recorded may run in
     * it. A participant may. So may the sender of a mail whose earlier attempt
     * started the conversation and then failed: the ledger knows no turn there yet
     * ({@code findInboundTurn} skips the RECEIVED row), so nobody is a participant
     * and this mail is the only one that can have started it. A conversation that
     * already ran another mail's turn is not reached this way.
     */
    private boolean mayRunRecorded(String conversationId, EmailChannelSettings settings, String sender) {
        return ledger.findInboundTurn(conversationId, false).isEmpty() || participantOf(conversationId, settings, sender);
    }

    /** Whether {@code sender} may continue {@code conversationId} (see above). */
    boolean participantOf(String conversationId, EmailChannelSettings settings, String sender) {
        // The first mail that ran in the conversation names its original sender.
        Optional<LedgerEntry> first = ledger.findInboundTurn(conversationId, false);
        boolean firstSender = first.isPresent() && sender.equals(storedAddress(first.get()));
        boolean anyParticipant = settings.threadParticipants() == EmailChannelSettings.ThreadParticipants.ANY_AUTHENTICATED_PARTICIPANT;
        // A conversation that runs as a shared thread identity keeps the strict rule
        // whatever the setting is now: switching replyAudience back to sender must not
        // let someone who missed a reply continue it and read it through the agent.
        if (!settings.repliesToThread() && !(anyParticipant && runsAsThreadIdentity(conversationId, first))) {
            return firstSender || anyParticipant
                    && AddressNormalizer.storedSpellings(sender).stream().anyMatch(spelling -> ledger.hasSentReply(conversationId, spelling));
        }
        // Under a thread audience a continuing sender reads the conversation's history
        // through the agent, so being copied once is not enough (email v2 plan §9.4):
        // with anyAuthenticatedParticipant they must have been sent EVERY reply the
        // conversation sent so far — anything said to the agent without them stays out
        // of their reach, and they get a conversation of their own instead. With
        // originalSenderOnly (the default) only the first sender continues it.
        if (!anyParticipant) {
            return firstSender;
        }
        // Coverage is per turn, not per reply row: every mail that ran a turn here is
        // in
        // the history the agent would read, so the sender must have been sent a reply
        // to
        // each of them. A reply still queued, refused or failed, or a mail EDDI never
        // answered, leaves a turn uncovered; a pause notice and its resume reply are
        // two
        // rows for one turn and cover it once. One read of each side, no row totals to
        // disagree between two calls.
        return ledger.answeredMailIdsSentTo(conversationId, sender).containsAll(ledger.turnMailIds(conversationId));
    }

    /**
     * In conversation mode, a group discussion's synthesis is the reply to the mail
     * that started it.
     */
    private IGroupConversationService.GroupDiscussionEventListener groupReplyListener(IntegrationContext ctx, LedgerEntry row, String userId,
                                                                                      Map<String, Object> mail) {
        return new IGroupConversationService.GroupDiscussionEventListener() {
            @Override
            public void onGroupComplete(GroupConversationEventSink.GroupCompleteEvent event) {
                try {
                    // The row names the discussion once startAndDiscussAsync returned; a
                    // discussion that finished faster than that is keyed by the mail alone.
                    LedgerEntry current = ledger.findById(row.id()).orElse(row);
                    replies.onGroupCompleted(ctx.integrationId(), ctx.settings(), current, current.conversationId(), userId, mail,
                            event.synthesizedAnswer(), Instant.now());
                } catch (RuntimeException e) {
                    LOGGER.warnf("Email integration %s: the group reply to mail %s could not be queued: %s", sanitize(ctx.integrationId()),
                            row.id(), e.getMessage());
                }
            }
        };
    }

    /**
     * Whether {@code mail} is a delivery report about a reply this integration
     * sent. A failed read answers yes: the mail is then deferred, which retries it.
     */
    private boolean reportNamesSentReply(String integrationId, InboundMail mail) {
        if (mail.deliveryReport() == null) {
            return false;
        }
        try {
            return replies.namesSentReply(integrationId, mail.deliveryReport());
        } catch (RuntimeException e) {
            LOGGER.debugf("Email integration %s: could not match a delivery report to a reply: %s", sanitize(integrationId), e.getMessage());
            return true;
        }
    }

    /**
     * A delivery report about a reply of this integration that nothing proves.
     */
    static final String REASON_BOUNCE_UNVERIFIED = "bounce_unverified";

    /** The signed To and Cc name none of the integration's addresses. */
    static final String REASON_NOT_A_RECIPIENT = "not_a_recipient";

    /** The integration's {@code maxTurnsPerDay} is reached. */
    static final String REASON_DAILY_LIMIT = "daily_limit";

    /** The mail ran, but without what its sender's role adds. */
    static final String NOTICE_ROLE_WITHHELD = "role_withheld";

    /** Hands a delivery report to the reply sender; never throws. */
    private ReportOutcome applyDeliveryReport(String integrationId, EmailChannelSettings settings, InboundMail mail, Instant now) {
        if (mail.deliveryReport() == null) {
            return ReportOutcome.IGNORED;
        }
        try {
            return replies.applyDeliveryReport(integrationId, mail.deliveryReport(), DeliveryReportProof.of(mail, settings), now);
        } catch (RuntimeException e) {
            LOGGER.warnf("Email integration %s: a delivery report could not be applied: %s", sanitize(integrationId), e.getMessage());
            return ReportOutcome.IGNORED;
        }
    }

    /**
     * The mapping key of a correlated thread:
     * {@code email:<integrationId>:<agentId>:<sha256(threadRoot, sender)>}.
     * <p>
     * <b>The hijack guard.</b> The sender's address is part of the key, so a
     * continuation lands in a conversation only when its authenticated sender is
     * the one who started it — whatever the identity mode. Under
     * {@code identityMode: integration} every sender shares one user id, so a key
     * of the thread alone would let anyone holding a thread's Message-ID (it
     * travels in every forward) join that conversation; with the sender in the key
     * they start their own.
     */
    static String correlationIntent(String integrationId, String agentId, String threadRoot, String sender) {
        return EmailUserIdentity.PREFIX + integrationId + ":" + agentId + ":"
                + sha256Hex((threadRoot + "\n" + sender).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * The mapping key of a thread's shared conversation under
     * {@code replyAudience: thread} (email v2 plan §9.4):
     * {@code email:<integrationId>:<agentId>:<sha256(threadRoot, "thread")>}. It
     * does not name the sender, so whoever finds a conversation through it must
     * still pass {@link #participantOf}; the {@code "thread"} suffix keeps it apart
     * from every per-sender key, whose suffix is an address.
     */
    static String threadCorrelationIntent(String integrationId, String agentId, String threadRoot) {
        return EmailUserIdentity.PREFIX + integrationId + ":" + agentId + ":"
                + sha256Hex((threadRoot + "\nthread").getBytes(StandardCharsets.UTF_8));
    }

    private boolean dailyBudgetExhausted(String integrationId, EmailChannelSettings settings, Instant now) {
        if (settings.dailyCostBudgetUsd() == null) {
            return false;
        }
        return budgetExhausted(stateStore, integrationId, settings, now);
    }

    /**
     * Whether the integration started as many turns today as {@code maxTurnsPerDay}
     * allows, all senders together. Its owners are told once a day.
     */
    boolean dailyTurnsUsedUp(IntegrationContext ctx, Instant now) {
        int max = ctx.settings().maxTurnsPerDay();
        if (max <= 0 || ledger.countInboundTurns(ctx.integrationId(), null, startOfUtcDay(now)) < max) {
            return false;
        }
        ownerNotifier.notifyOnce(ctx.integrationId(), ctx.integration().getName(), ctx.settings(), Reason.DAILY_TURNS, now);
        return true;
    }

    /** Whether the integration's spend today reached its daily budget. */
    static boolean budgetExhausted(IEmailMailboxStateStore stateStore, String integrationId, EmailChannelSettings settings, Instant now) {
        if (settings.dailyCostBudgetUsd() == null) {
            return false;
        }
        try {
            String today = now.atZone(ZoneOffset.UTC).toLocalDate().toString();
            return stateStore.read(integrationId).filter(state -> today.equals(state.budgetDay()))
                    .map(state -> state.spentUsd() >= settings.dailyCostBudgetUsd().doubleValue()).orElse(false);
        } catch (RuntimeException e) {
            // An unreadable budget is treated as spent: the mail waits, it is not run
            // uncapped.
            return true;
        }
    }

    static Instant startOfUtcDay(Instant now) {
        LocalDate day = now.atZone(ZoneOffset.UTC).toLocalDate();
        return day.atStartOfDay(ZoneOffset.UTC).toInstant();
    }

    private ConversationState stateOf(String conversationId) {
        try {
            return conversationService.getConversationState(conversationId);
        } catch (IConversationService.ConversationNotFoundException e) {
            return null;
        } catch (RuntimeException e) {
            return ConversationState.IN_PROGRESS;
        }
    }

    private void endQuietly(String conversationId) {
        try {
            conversationService.endConversation(conversationId, "system:lost-create-race");
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not end orphaned email conversation %s", sanitize(conversationId));
        }
    }

    /**
     * Records that the mail's aligned signatures have run here, keyed by the
     * signatures rather than the (unsigned) Message-ID: one marker row per
     * signature, terminal ({@code REFUSED}, so it never counts as a turn), naming
     * the mail's own row. A mail carrying any signature another row already holds
     * is a replay and is refused — whatever order its signature fields are in, and
     * with some of them dropped; the same mail processed again (a deferral, a
     * retry) finds its own markers and goes on. All are checked before any is
     * written, so a replay leaves no marker behind.
     *
     * @return null to go on, else what to do with the mail
     */
    private Disposition claimSignatures(IntegrationContext ctx, LedgerEntry row, List<String> digests, String sender, Instant now) {
        if (digests == null || digests.isEmpty()) {
            // No signature to key on: the replay cannot be told apart, so the mail is
            // not run as its author.
            return refuse(ctx, row, "unauthenticated:unsigned_message_id", EmailMetrics.UNAUTHENTICATED, now);
        }
        String owner = SIGNATURE_OWNER_PREFIX + row.id();
        for (String digest : digests) {
            Optional<LedgerEntry> held = ledger.findByMessage(ctx.integrationId(), Direction.IN, signatureKey(digest));
            if (held.isPresent() && !owner.equals(held.get().sourceRef())) {
                return refuse(ctx, row, "duplicate:replayed_signature", EmailMetrics.DUPLICATE, now);
            }
        }
        for (String digest : digests) {
            Disposition claimed = claimSignature(ctx, row, digest, sender, now);
            if (claimed != null) {
                return claimed;
            }
        }
        return null;
    }

    /** One signature's marker; see {@link #claimSignatures}. */
    private Disposition claimSignature(IntegrationContext ctx, LedgerEntry row, String digest, String sender, Instant now) {
        String key = signatureKey(digest);
        String owner = SIGNATURE_OWNER_PREFIX + row.id();
        LedgerEntry marker = new LedgerEntry(UUID.randomUUID().toString(), ctx.integrationId(), Kind.TRIGGER, Direction.IN, key, null, owner,
                inboundKey(ctx.integrationId(), key), sender, State.REFUSED, 0, null, null, null, "signature_seen", now, now, now.plus(retention));
        if (ledger.insertIfAbsent(marker)) {
            return null;
        }
        Optional<LedgerEntry> existing = ledger.findByMessage(ctx.integrationId(), Direction.IN, key);
        if (existing.isEmpty()) {
            count(ctx, EmailMetrics.DEFERRED);
            return Disposition.DEFERRED;
        }
        if (owner.equals(existing.get().sourceRef())) {
            return null;
        }
        return refuse(ctx, row, "duplicate:replayed_signature", EmailMetrics.DUPLICATE, now);
    }

    /** What a marker row's {@code sourceRef} starts with. */
    static final String SIGNATURE_OWNER_PREFIX = "signature-of:";

    /**
     * The ledger key of a DKIM signature. Not in the {@code <left@right>} form of a
     * Message-ID ({@link MessageIds} accepts any domain, {@code .invalid} included,
     * so a mail could carry {@code <dkim.x@eddi.invalid>} and occupy the marker),
     * and not {@code sha256:}, the parser's synthetic key: no inbound mail can
     * produce it.
     */
    static String signatureKey(String digest) {
        return "dkim-signature:" + digest;
    }

    /** Prefixes a key made of the mail's own bytes. No Message-ID starts so. */
    static final String CONTENT_KEY_PREFIX = "sha256:";

    /** Prefixes the key of a mail that was never read. */
    static final String SOURCE_KEY_PREFIX = "source:";

    /**
     * The row of this very message: the one a resubmission names, else the one
     * written when it was seen at this place in the mailbox before. A row an
     * earlier version keyed on the Message-ID counts only when it was seen here.
     */
    private Optional<LedgerEntry> ownRow(String integrationId, MailboxMessage message, String envelopeId) {
        if (message.ledgerRowId() != null) {
            return ledger.findById(message.ledgerRowId());
        }
        if (message.sourceRef() == null) {
            return Optional.empty();
        }
        return ledger.findByIdempotencyKey(sourceKey(integrationId, message, envelopeId, null))
                .or(() -> ledger.findByMessage(integrationId, Direction.IN, envelopeId != null ? envelopeId : uidKey(message))
                        .filter(row -> message.sourceRef().equals(row.sourceRef())));
    }

    /**
     * The unique key of a mail's row: where the transport saw it, with the
     * Message-ID its envelope names; {@code contentKey} when the transport has no
     * such place.
     */
    static String sourceKey(String integrationId, MailboxMessage message, String envelopeId, String contentKey) {
        return message.sourceRef() == null
                ? inboundKey(integrationId, contentKey)
                : inboundKey(integrationId, SOURCE_KEY_PREFIX + message.sourceRef() + "\n" + envelopeId);
    }

    /**
     * Whether {@code holder}, a row keyed on the Message-ID a mail names, stands
     * for that mail: the same bytes, or a mail of the same sender that was not
     * turned away before anything proved whose it was.
     */
    private static boolean isSameMail(LedgerEntry holder, String sender, String rawHash) {
        if (rawHash.equalsIgnoreCase(holder.contentHash())) {
            return true;
        }
        if (sender == null || !sender.equals(storedAddress(holder))) {
            return false;
        }
        boolean unprovenVerdict = holder.authVerdict() != null && !EmailReviewState.alignedPass(holder.authVerdict());
        boolean unprovenRefusal = holder.state() == State.REFUSED
                && UNPROVEN_REFUSALS.contains(String.valueOf(IEmailMessageLedger.reasonCategory(holder.lastError())));
        return !unprovenVerdict && !unprovenRefusal;
    }

    /**
     * The address of a row in today's spelling: earlier versions kept the quotes of
     * a local part that needs none.
     */
    private static String storedAddress(LedgerEntry row) {
        return AddressNormalizer.tryNormalize(row.recipient()).orElse(row.recipient());
    }

    /** Refusals that can precede any proof of who sent the mail. */
    private static final Set<String> UNPROVEN_REFUSALS = Set.of("unauthenticated", "too_large", "gone", "parse_error", "loop");

    /** {@link #requeueOrDisposition}, counting a settled mail as a duplicate. */
    private Disposition settledOrWaiting(IntegrationContext ctx, LedgerEntry row, Instant now) {
        Disposition known = requeueOrDisposition(row, now);
        if (known == Disposition.SETTLED) {
            count(ctx, EmailMetrics.DUPLICATE);
        }
        return known;
    }

    /**
     * Refuses a mail that was not read. Its row is keyed on its bytes, or without
     * them on where it lies: nothing about it is proven, its Message-ID least of
     * all.
     */
    private Disposition refuseUnread(IntegrationContext ctx, LedgerEntry own, String rawHash, String envelopeId, MailboxMessage message,
                                     String reason, String outcome, Instant now) {
        if (own != null) {
            // Seen before and still waiting: that row says what became of it.
            return refuse(ctx, own, reason, outcome, now);
        }
        String id = ctx.integrationId();
        String source = sourceKey(id, message, envelopeId, CONTENT_KEY_PREFIX + rawHash);
        String key = rawHash != null ? CONTENT_KEY_PREFIX + rawHash : SOURCE_KEY_PREFIX + source;
        LedgerEntry row = new LedgerEntry(UUID.randomUUID().toString(), id, Kind.TRIGGER, Direction.IN, key, null, message.sourceRef(), source, null,
                State.REFUSED, 0, null, null, null, reason, now, now, now.plus(retention)).ofMail(envelopeId, rawHash);
        if (!copiesFull(id, envelopeId) && ledger.insertIfAbsent(row)) {
            count(ctx, outcome);
            audit(ctx, row, reason, null);
            LOGGER.infof("Email integration %s: mail refused (%s)", sanitize(id), reason);
        } else {
            count(ctx, EmailMetrics.DUPLICATE);
        }
        return Disposition.SETTLED;
    }

    private Disposition refuse(IntegrationContext ctx, LedgerEntry row, String reason, String outcome, Instant now) {
        if (!finish(row, State.REFUSED, reason, now)) {
            // Another poll holds it, or it is settled already: nothing was refused.
            if (ledger.findById(row.id()).filter(current -> dispositionOf(current, now) != Disposition.SETTLED).isEmpty()) {
                return Disposition.SETTLED;
            }
            count(ctx, EmailMetrics.DEFERRED);
            return Disposition.DEFERRED;
        }
        count(ctx, outcome);
        audit(ctx, row, reason, row.recipient(), "refused");
        LOGGER.infof("Email integration %s: mail %s refused (%s)", sanitize(ctx.integrationId()), row.id(), reason);
        return Disposition.SETTLED;
    }

    private Disposition defer(IntegrationContext ctx, LedgerEntry row, Instant until, String reason, String outcome, Instant now) {
        ledger.transition(row.id(), State.RECEIVED, State.RECEIVED, null, until, reason, false, now);
        count(ctx, outcome);
        return Disposition.DEFERRED;
    }

    /**
     * Back from TURN_SUBMITTED to RECEIVED: the turn did not start, so it may be
     * tried again.
     */
    private void release(LedgerEntry row, Instant until, String reason, Instant now) {
        ledger.transition(row.id(), State.TURN_SUBMITTED, State.RECEIVED, null, until, reason, false, now);
        clearRoleNotice(ledger, row.id(), now);
    }

    /**
     * Notes on a mail that was just submitted that it runs without what its
     * sender's role adds. Never throws: the mail runs, and a failure here must not
     * make it run again.
     */
    private void noteWithheldRole(String integrationId, LedgerEntry row, String role, Instant now) {
        if (role == null) {
            return;
        }
        LOGGER.infof("Email integration %s: mail %s runs without the extra rights of role %s, because neither its signed To nor its signed Cc "
                + "names this integration", sanitize(integrationId), row.id(), sanitize(role));
        try {
            ledger.setNotice(row.id(), NOTICE_ROLE_WITHHELD + ":" + role, now);
        } catch (RuntimeException e) {
            LOGGER.warnf("Email integration %s: that could not be noted on mail %s: %s", sanitize(integrationId), row.id(), e.getMessage());
        }
    }

    /**
     * Drops what an earlier attempt said about the sender's role: it says how the
     * mail ran, and this mail has not run. Any other notice stays.
     */
    static void clearRoleNotice(IEmailMessageLedger ledger, String rowId, Instant now) {
        boolean stale = ledger.findById(rowId)
                .filter(row -> row.state() == State.RECEIVED && row.notice() != null && row.notice().startsWith(NOTICE_ROLE_WITHHELD + ":"))
                .isPresent();
        if (stale) {
            ledger.setNotice(rowId, null, now);
        }
    }

    /**
     * Refuses a mail that names the Message-ID of one received before but is not
     * proven to be it: other bytes, and nothing says who sent them. It gets a row
     * of its own, as it would have had it arrived first, so the mail log shows both
     * under that id; the other row is left alone. Only {@link #MAX_UNPROVEN_COPIES}
     * mails are recorded for one Message-ID.
     */
    private Disposition refuseUnprovenCopy(IntegrationContext ctx, MailboxMessage message, String envelopeId, String namedId, String rawHash,
                                           String sender, MailAuthentication authentication, Instant now) {
        String id = ctx.integrationId();
        String contentKey = CONTENT_KEY_PREFIX + rawHash;
        String reason = "unauthenticated:" + verdictId(authentication);
        LedgerEntry copy = new LedgerEntry(UUID.randomUUID().toString(), id, Kind.TRIGGER, Direction.IN, contentKey, null, message.sourceRef(),
                sourceKey(id, message, envelopeId, contentKey), sender, State.REFUSED, 0, null, null, null, reason, now, now, now.plus(retention))
                .ofMail(namedId, rawHash);
        if (!copiesFull(id, namedId) && ledger.insertIfAbsent(copy)) {
            count(ctx, EmailMetrics.UNAUTHENTICATED);
            audit(ctx, copy, reason, sender, "refused");
            LOGGER.infof("Email integration %s: mail %s refused (%s); it names the Message-ID of a mail received before", sanitize(id), copy.id(),
                    reason);
        } else {
            count(ctx, EmailMetrics.DUPLICATE);
        }
        return Disposition.SETTLED;
    }

    /**
     * Mails recorded under one Message-ID before further ones that are not proven
     * to carry it are only counted. A proven mail always gets its row.
     */
    static final int MAX_UNPROVEN_COPIES = 20;

    private boolean copiesFull(String integrationId, String namedId) {
        return namedId != null && ledger.findByClaimedMessageId(integrationId, namedId, MAX_UNPROVEN_COPIES).size() >= MAX_UNPROVEN_COPIES;
    }

    private boolean finish(LedgerEntry row, State terminal, String reason, Instant now) {
        return ledger.transition(row.id(), State.RECEIVED, terminal, null, null, reason, false, now)
                || ledger.transition(row.id(), State.TURN_SUBMITTED, terminal, null, null, reason, false, now);
    }

    /**
     * One audit entry per refused mail: integration, reason category, ledger row,
     * Message-ID and the sender's domain plus its {@link GdprPseudonymizer}
     * pseudonym — never the address itself (the audit ledger is write-once) and
     * never content. The pseudonym is keyed (or salted per deployment), so a reader
     * of the ledger cannot confirm a sender by hashing a list of candidate
     * addresses — unless the deployment has neither a key nor a salt, where
     * {@link GdprPseudonymizer} falls back to an unsalted hash. It is the token
     * HITL notifications and replies write for that address. It is not what GDPR
     * erasure writes: erasure pseudonymises the user id (for a per-sender identity
     * {@code email:<integrationId>:<address>}, see {@link EmailUserIdentity}), not
     * the bare address, so the two tokens differ.
     */
    private void audit(IntegrationContext ctx, LedgerEntry row, String reason, String sender) {
        audit(ctx, row, reason, sender, "refused");
    }

    private void audit(IntegrationContext ctx, LedgerEntry row, String reason, String sender, String outcome) {
        if (!auditLedger.isResolvable()) {
            return;
        }
        try {
            AuditLedgerService service = auditLedger.get();
            if (!service.isEnabled()) {
                return;
            }
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("integrationId", ctx.integrationId());
            detail.put("outcome", outcome);
            int colon = reason.indexOf(':');
            detail.put("reason", colon > 0 ? reason.substring(0, colon) : reason);
            detail.put("detail", reason);
            detail.put("ledgerId", row.id());
            detail.put("messageId", row.wireMessageId());
            if (sender != null && sender.indexOf('@') > 0) {
                detail.put("senderDomain", sender.substring(sender.lastIndexOf('@') + 1));
                detail.put("senderPseudonym", pseudonymizer.pseudonymFor(AddressNormalizer.lowerCase(sender)));
            }
            service.submit(new AuditEntry(UUID.randomUUID().toString(), null, null, null, null, null, -1, "email.inbound", "email", -1, 0L, Map.of(),
                    detail, null, null, List.of(), 0.0, Instant.now(), null, null));
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not audit a refused mail: %s", e.getMessage());
        }
    }

    private void count(IntegrationContext ctx, String outcome) {
        metrics.inbound(ctx.integrationId(), ctx.settings(), outcome);
    }

    static String inboundKey(String integrationId, String messageId) {
        return "in:" + sha256Hex((integrationId + "\n" + messageId).getBytes(StandardCharsets.UTF_8));
    }

    private static String uidKey(MailboxMessage message) {
        return "<uid." + sha256Hex(message.sourceRef().getBytes(StandardCharsets.UTF_8)).substring(0, 32) + "@eddi.invalid>";
    }

    static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }
}
