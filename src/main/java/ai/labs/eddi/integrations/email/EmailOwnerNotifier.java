/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email;

import ai.labs.eddi.configs.channels.model.EmailChannelSettings;
import ai.labs.eddi.connections.ConnectionsConfig;
import ai.labs.eddi.connections.settings.ConnectionSettingsRules;
import ai.labs.eddi.engine.mail.AddressNormalizer;
import ai.labs.eddi.engine.mail.MailAddress;
import ai.labs.eddi.engine.mail.MailSendException;
import ai.labs.eddi.engine.mail.MessageIds;
import ai.labs.eddi.engine.mail.NotifyRecipientPolicy;
import ai.labs.eddi.engine.mail.OutboundMail;
import ai.labs.eddi.engine.mail.PlainTextMailRenderer;
import ai.labs.eddi.engine.mail.SystemMailer;
import ai.labs.eddi.integrations.email.ledger.IEmailMailboxStateStore;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.Direction;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.Kind;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.LedgerEntry;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.State;
import io.micrometer.core.instrument.MeterRegistry;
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
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Supplier;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Tells an email integration's owners, once per UTC day and reason, that it
 * stopped taking mail on a limit (the daily cost budget, the per-sender limit
 * or a tenant quota; email plan §13), or that a turn was lost, or a reply
 * failed or was held back, or that its dedicated mailbox is not linked (see
 * {@link Reason}). Mail held back by a limit stays in the mailbox for a later
 * poll — nothing goes back to any sender.
 * <p>
 * <b>What "the owners" are, and how they hear it.</b> Always: one WARN log line
 * (integration id and reason only) and the {@code eddi.email.inbound} outcome
 * that already counted the mail. Additionally a short plain-text mail to the
 * integration's {@code ownerNotifyAddresses} when the operator configured the
 * system mailer ({@code eddi.mail.smtp.*}) and the address is inside the
 * deployment's notification domain policy
 * ({@code eddi.mail.notify.allowed-recipient-domains}). EDDI cannot enumerate
 * an integration's owners from the identity provider, so they are named on the
 * integration, as HITL notification recipients are on the agent.
 * <p>
 * Once per day cluster-wide through
 * {@link IEmailMailboxStateStore#claimNotice}; one attempt, never retried (the
 * next day brings the next notice if the limit is hit again). Every sent or
 * failed notice leaves a {@link Kind#NOTICE} ledger row — no body.
 */
@ApplicationScoped
public class EmailOwnerNotifier {

    private static final Logger LOGGER = Logger.getLogger(EmailOwnerNotifier.class);

    /** Why an integration stopped. */
    public enum Reason {
        BUDGET("budget", "its daily cost budget (dailyCostBudgetUsd) is used up; new mail waits until the next UTC day"), THROTTLED("throttled",
                "a sender reached maxTurnsPerSenderPerDay; that sender's further mail waits until the next UTC day"), QUOTA("quota",
                        "the tenant quota refused a new conversation or turn; mail waits for the next poll"), LOST("lost",
                                "a node stopped while it was starting the turn of a mail, so that mail may have partly run and is not run again; "
                                        + "check the email ledger rows in state REFUSED with reason stranded"), REPLY_FAILED("reply_failed",
                                                "a reply could not be delivered after its last attempt (or the relay refused it for good); check the "
                                                        + "email ledger rows of kind REPLY in state FAILED"), THREAD_THROTTLED("thread_throttled",
                                                                "a thread reached maxRepliesPerThreadPerHour, so further replies in it are not sent "
                                                                        + "until the hour has passed — possibly a mail loop"), MAILBOX_NOT_LINKED(
                                                                                "mailbox_not_linked",
                                                                                "its mailbox has no usable grant on its MAILBOX connection (never "
                                                                                        + "linked, unlinked, or rejected by the provider), so it "
                                                                                        + "cannot be read; an administrator must link it again under "
                                                                                        + "Connections → Mailbox grants"),
        /**
         * A reply was handed to the mail server and no outcome was recorded.
         */
        REPLY_UNCONFIRMED("reply_unconfirmed", "a reply was handed to the mail server, but whether it took it was never recorded, so that "
                + "reply may or may not have gone out, and it is not sent again; check the email ledger rows of kind REPLY in state FAILED with "
                + "reason OUTCOME_UNKNOWN, and ask the recipient or look in the mail server's log"),
        /** Processing a mail keeps ending in an unexpected error. */
        FAILED("failed", "processing a mail failed several times with an unexpected error; it is refused if other mail gets through "
                + "meanwhile, and otherwise after three days, in case a setting is broken. Mail whose turn cannot start because a service does "
                + "not answer is kept and tried again every hour. Check the server log and the email ledger rows in state REFUSED whose reason "
                + "starts with failed:"),
        /** {@code maxTurnsPerDay} is reached. */
        DAILY_TURNS("daily_limit", "it started as many turns as its maxTurnsPerDay allows for all senders together; new mail waits in the "
                + "mailbox until the next UTC day, and none of it is lost. If this is normal use, raise maxTurnsPerDay on the integration; if "
                + "not, limit who may write with senderAllowlist"),
        /** The S/MIME signing certificate expires within 30 days (v3 phase C2). */
        CERTIFICATE_EXPIRING("certificate_expiring", "its S/MIME signing certificate (emailControl.smime.connection) expires within 30 "
                + "days; renew it and update the SMIME_SIGNING connection before it does"),
        /**
         * Mail cannot be S/MIME-signed: under sign 'required' it is held, otherwise it
         * goes out unsigned.
         */
        SMIME_UNAVAILABLE("smime_unavailable", "its mail cannot be S/MIME-signed (the certificate is missing, expired, does not match "
                + "the mailbox address, or cannot be read). With emailControl.smime.sign 'required' outgoing mail is held until it is "
                + "fixed; otherwise it goes out unsigned"),
        /**
         * A reply held for its S/MIME signature (sign 'required') reached
         * {@code eddi.email.smime.max-hold} and was given up, unsent.
         */
        SMIME_HOLD_EXPIRED("smime_hold_expired", "a reply held because it could not be S/MIME-signed (emailControl.smime.sign "
                + "'required') waited eddi.email.smime.max-hold and was given up, unsent; check the email ledger rows of kind REPLY in "
                + "state FAILED with reason smime_unavailable:expired, and fix the signing certificate"),
        /** The daily mail digest ({@code ownerDigest: daily}). */
        DIGEST("digest", "the daily mail digest (ownerDigest: daily)"),
        /**
         * Mail would have been held for review, but today's cap
         * ({@code emailControl.review.maxHeldPerDay}) is reached (v3 phase C3).
         */
        REVIEW_FULL("review_full", "its held-mail review queue reached emailControl.review.maxHeldPerDay for today, so further mail "
                + "that would have been held is dropped until the next UTC day; deciding the held mail does not free the cap "
                + "(it counts mail by the day it was held), so raise the cap or wait for the next UTC day"),
        /**
         * A send-out has no recorded outcome: the mail server may have taken it.
         */
        SENDOUT_UNCONFIRMED("sendout_unconfirmed", "the outcome of a mail it sent to a third party (sendMail) was never recorded, so that "
                + "mail may or may not have gone out, and it is not sent again; check the email ledger rows of kind SENDOUT in state PENDING "
                + "with reason outcome_unknown, and ask the recipient or look in the mail server's log");

        private final String id;
        private final String text;

        Reason(String id, String text) {
            this.id = id;
            this.text = text;
        }

        public String id() {
            return id;
        }

        /** A reply was held back; mail intake goes on. */
        boolean isReplyProblem() {
            return this == REPLY_FAILED || this == REPLY_UNCONFIRMED || this == THREAD_THROTTLED || this == SMIME_HOLD_EXPIRED;
        }

        /** About the S/MIME certificate; mail intake goes on. */
        boolean isSigningProblem() {
            return this == CERTIFICATE_EXPIRING || this == SMIME_UNAVAILABLE;
        }

        /** About a send-out; mail intake goes on. */
        boolean isSendOutProblem() {
            return this == SENDOUT_UNCONFIRMED;
        }

        /** About held mail; mail intake goes on. */
        boolean isReviewProblem() {
            return this == REVIEW_FULL;
        }
    }

    private final SystemMailer mailer;
    private final IEmailMailboxStateStore stateStore;
    private final IEmailMessageLedger ledger;
    private final MeterRegistry meterRegistry;
    private final NotifyRecipientPolicy recipientPolicy;
    private final Duration retention;

    /**
     * For the Manager links of the digest's mail log and of held-mail notices.
     * Field-injected so the constructor stays the one the tests use; absent, a
     * notice names the page without a link.
     */
    @Inject
    Instance<ConnectionsConfig> connectionsConfig;

    @Inject
    public EmailOwnerNotifier(SystemMailer mailer, IEmailMailboxStateStore stateStore, IEmailMessageLedger ledger, MeterRegistry meterRegistry,
            @ConfigProperty(name = "eddi.mail.notify.allowed-recipient-domains") Optional<List<String>> allowedRecipientDomains,
            @ConfigProperty(name = "eddi.email.ledger-retention", defaultValue = "30d") Duration retention) {
        this.mailer = mailer;
        this.stateStore = stateStore;
        this.ledger = ledger;
        this.meterRegistry = meterRegistry;
        NotifyRecipientPolicy policy;
        try {
            policy = NotifyRecipientPolicy.of(allowedRecipientDomains == null ? List.of() : allowedRecipientDomains.orElse(List.of()),
                    mailer == null ? null : mailer.from().map(MailAddress::address).orElse(null));
        } catch (IllegalArgumentException e) {
            // Fail closed, exactly as the HITL notifier does: nobody is mailed.
            policy = NotifyRecipientPolicy.of(List.of(), null);
        }
        this.recipientPolicy = policy;
        this.retention = retention == null || retention.isNegative() || retention.isZero() ? Duration.ofDays(30) : retention;
    }

    /**
     * Notifies the owners of {@code integrationId} that it stopped on
     * {@code reason}, unless that already happened today.
     *
     * @return whether this call was the one that notified
     */
    public boolean notifyOnce(String integrationId, String integrationName, EmailChannelSettings settings, Reason reason, Instant now) {
        String day = now.atZone(ZoneOffset.UTC).toLocalDate().toString();
        boolean claimed;
        try {
            claimed = stateStore.claimNotice(integrationId, day + ":" + reason.id(), now);
        } catch (RuntimeException e) {
            LOGGER.warnf("Email integration %s: could not record the %s notice: %s", sanitize(integrationId), reason.id(), e.getMessage());
            return false;
        }
        if (!claimed) {
            return false;
        }
        LOGGER.warnf(
                reason.isReplyProblem() || reason.isSigningProblem() || reason.isReviewProblem() || reason.isSendOutProblem()
                        || reason == Reason.FAILED
                                ? "Email integration %s: %s."
                                : "Email integration %s stopped taking mail: %s.",
                sanitize(integrationId),
                reason.text);
        if (mailer == null || !mailer.isEnabled() || settings == null || settings.ownerNotifyAddresses().isEmpty()) {
            return true;
        }
        MailAddress from = mailer.from().orElse(null);
        if (from == null) {
            return true;
        }
        for (String recipient : allowedOwners(settings, true)) {
            send(integrationId, integrationName, reason, day, from, recipient, now);
        }
        return true;
    }

    /**
     * Sends the integration's daily digest — how many mails of the previous UTC day
     * ended in which outcome — to its {@code ownerNotifyAddresses}, once per day
     * cluster-wide, from 00:05 UTC on. Counts only: no address, subject or body.
     * Nothing is sent for a day without mail, nor when the digest is off, no owner
     * address is set or the system mailer is not configured.
     *
     * @return whether this call sent (or tried to send) the digest
     */
    public boolean sendDigestIfDue(String integrationId, String integrationName, EmailChannelSettings settings, Instant now) {
        return sendDigestIfDue(integrationId, integrationName, settings, () -> settings, now);
    }

    /**
     * As {@link #sendDigestIfDue(String, String, EmailChannelSettings, Instant)},
     * with {@code current} read again right before each owner's send: counting the
     * ledger and mailing earlier owners take time, and an owner an editor removed
     * meanwhile — or a digest switched off — must not be mailed from the settings
     * read before. {@code current} returns null when the integration is gone; a
     * read that throws stops the remaining sends (fail closed).
     */
    public boolean sendDigestIfDue(String integrationId, String integrationName, EmailChannelSettings settings,
                                   Supplier<EmailChannelSettings> current, Instant now) {
        if (settings == null || !settings.dailyOwnerDigest() || settings.ownerNotifyAddresses().isEmpty() || mailer == null
                || !mailer.isEnabled()) {
            return false;
        }
        MailAddress from = mailer.from().orElse(null);
        if (from == null) {
            return false;
        }
        var utc = now.atZone(ZoneOffset.UTC);
        if (utc.toLocalTime().isBefore(DIGEST_NOT_BEFORE)) {
            return false;
        }
        // Before the claim: an owner list the domain policy empties sends nothing,
        // and must not use up the day or count as sent. Not counted here: this runs
        // on every sweep, the refusal metric once per sent digest below.
        if (allowedOwners(settings, false).isEmpty()) {
            return false;
        }
        String day = utc.toLocalDate().toString();
        // Claimed before counting, so the count runs once per day and node-wide
        // only on the winner: at most once — a count that fails after the claim
        // loses that day's digest rather than risking two.
        try {
            if (!stateStore.claimNotice(integrationId, day + ":" + Reason.DIGEST.id(), now)) {
                return false;
            }
        } catch (RuntimeException e) {
            LOGGER.warnf("Email integration %s: could not record the digest: %s", sanitize(integrationId), e.getMessage());
            return false;
        }
        Instant todayStart = utc.toLocalDate().atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant yesterdayStart = todayStart.minus(Duration.ofDays(1));
        Map<String, Long> counts;
        try {
            counts = ledger.countInboundByOutcome(integrationId, yesterdayStart, todayStart);
        } catch (RuntimeException e) {
            LOGGER.warnf("Email integration %s: the daily digest could not be counted, none is sent today: %s", sanitize(integrationId),
                    e.getMessage());
            return false;
        }
        long total = counts.values().stream().mapToLong(Long::longValue).sum();
        // Loop refusals alone are no reason to mail: a digest (or any automated
        // mail) that reached a polled mailbox is refused as a loop, and counting it
        // would make tomorrow's digest send itself again, every day.
        long loops = counts.entrySet().stream().filter(e -> e.getKey().startsWith(LOOP_OUTCOME)).mapToLong(Map.Entry::getValue).sum();
        if (total - loops == 0) {
            return false;
        }
        String subject = "[EDDI] Daily mail digest: " + flatten(integrationName == null ? integrationId : integrationName);
        String text = digestText(integrationId, integrationName, yesterdayStart, counts, total, mailLogUrl(integrationId));
        for (String recipient : allowedOwners(settings, true)) {
            if (!stillDigestOwner(integrationId, current, recipient)) {
                continue;
            }
            send(integrationId, Reason.DIGEST, day, from, recipient, subject, text, now);
        }
        return true;
    }

    /**
     * Whether {@code recipient} is still, per the integration's current settings,
     * an owner the digest goes to: the digest is still on and the address is still
     * listed and allowed. A failed read answers no.
     */
    private boolean stillDigestOwner(String integrationId, Supplier<EmailChannelSettings> current, String recipient) {
        EmailChannelSettings latest;
        try {
            latest = current.get();
        } catch (RuntimeException e) {
            LOGGER.warnf("Email integration %s: could not re-read its settings before a digest send; not sent: %s", sanitize(integrationId),
                    e.getMessage());
            return false;
        }
        return latest != null && latest.dailyOwnerDigest() && allowedOwners(latest, false).contains(recipient);
    }

    /** The digest goes out from this time of the UTC day on. */
    static final LocalTime DIGEST_NOT_BEFORE = LocalTime.of(0, 5);

    /** The outcome key prefix of a refusal as a mail loop. */
    static final String LOOP_OUTCOME = "refused:loop";

    /** Where the Manager shows an integration's mail log. */
    static String mailLogPath(String integrationId) {
        return "/manage/channels/" + integrationId + "#mail-log";
    }

    /**
     * The mail log's absolute URL from {@code eddi.connections.public-base-url} (as
     * the HITL approval mails build theirs), or null when none usable is set.
     */
    String mailLogUrl(String integrationId) {
        if (connectionsConfig == null || !connectionsConfig.isResolvable()) {
            return null;
        }
        // One read, validated as read: a second read for the check could see a value
        // an admin changed in between.
        String base = connectionsConfig.get().getPublicBaseUrl();
        if (base == null || base.isBlank()) {
            return null;
        }
        try {
            ConnectionSettingsRules.requireBarePublicOrigin(base, ConnectionsConfig.PUBLIC_BASE_URL, ConnectionSettingsRules.isDevOrTest());
        } catch (IllegalArgumentException e) {
            return null;
        }
        return (base.endsWith("/") ? base.substring(0, base.length() - 1) : base) + mailLogPath(integrationId);
    }

    /**
     * @param link
     *            the mail log's absolute URL, or null to name the page instead
     */
    static String digestText(String integrationId, String integrationName, Instant dayStart, Map<String, Long> counts, long total, String link) {
        String name = flatten(integrationName == null ? integrationId : integrationName);
        StringBuilder text = new StringBuilder("Mail recorded by the email integration '").append(name).append("' (").append(integrationId)
                .append(") on ").append(dayStart.atZone(ZoneOffset.UTC).toLocalDate())
                .append(" (UTC; the day EDDI fetched it, not when it was delivered), by outcome:\n\n");
        new TreeMap<>(counts).forEach((outcome, n) -> text.append("  ").append(outcome).append(": ").append(n).append('\n'));
        if (counts.containsKey("refused:" + EmailInboundProcessor.REASON_BOUNCE_UNVERIFIED)) {
            text.append("\nbounce_unverified: a delivery report says that a reply could not be delivered, but nothing proves who wrote it, so "
                    + "mail to that address goes on. If the report is right, open the reply in the mail log and choose \"Stop mail to this "
                    + "address\".\n");
        }
        text.append("\n  total: ").append(total).append("\n\nWhy each mail was or was not acted on: ");
        if (link != null) {
            text.append(link).append(" (sign-in required).");
        } else {
            text.append("the Mail log of the integration in the EDDI Manager (").append(mailLogPath(integrationId)).append(", sign-in required).");
        }
        text.append(" No addresses, subjects or bodies are included here.\n");
        return text.toString();
    }

    /**
     * The owner addresses inside the domain policy, normalised and each once. The
     * integration's own polled address is left out: it would only receive the mail
     * back as a loop.
     */
    private List<String> allowedOwners(EmailChannelSettings settings, boolean countRefusals) {
        String own = settings.address() == null ? null : AddressNormalizer.tryNormalize(settings.address()).orElse(null);
        Set<String> allowed = new LinkedHashSet<>();
        for (String address : settings.ownerNotifyAddresses()) {
            Optional<String> recipient = AddressNormalizer.tryNormalize(address);
            if (recipient.isEmpty() || recipient.get().equals(own)) {
                continue;
            }
            if (!recipientPolicy.allows(recipient.get())) {
                if (countRefusals) {
                    count("not_allowed");
                }
                continue;
            }
            allowed.add(recipient.get());
        }
        return List.copyOf(allowed);
    }

    private void send(String integrationId, String integrationName, Reason reason, String day, MailAddress from, String recipient, Instant now) {
        String name = flatten(integrationName == null ? integrationId : integrationName);
        String subject;
        String text;
        if (reason.isReviewProblem()) {
            subject = "[EDDI] Email integration review queue full: " + name;
            text = "The email integration '" + name + "' (" + integrationId + "): " + reason.text
                    + ".\n\nNo content of any mail is included here.\n";
        } else if (reason == Reason.FAILED) {
            subject = "[EDDI] Email integration could not process a mail: " + name;
            text = "The email integration '" + name + "' (" + integrationId + "): " + reason.text
                    + ".\n\nOther mail keeps being processed. No address or content is included here.\n";
        } else if (reason.isSendOutProblem()) {
            subject = "[EDDI] Email integration send-out unconfirmed: " + name;
            text = "The email integration '" + name + "' (" + integrationId + "): " + reason.text
                    + ".\n\nMail keeps being processed. No address or content is included here.\n";
        } else if (reason.isSigningProblem()) {
            subject = "[EDDI] Email integration S/MIME certificate: " + name;
            text = "The email integration '" + name + "' (" + integrationId + "): " + reason.text
                    + ".\n\nMail keeps being processed. No content of any conversation is included here.\n";
        } else if (reason.isReplyProblem()) {
            subject = "[EDDI] Email integration replies held back: " + name;
            text = "The email integration '" + name + "' (" + integrationId + ") did not send a reply: " + reason.text
                    + ".\n\nMail keeps being processed. No content of the conversation is included here.\n";
        } else {
            subject = "[EDDI] Email integration paused: " + name;
            text = "The email integration '" + name + "' (" + integrationId + ") stopped taking new mail: " + reason.text + ".\n\n"
                    + (reason == Reason.MAILBOX_NOT_LINKED
                            // A mailbox that was never read has no cursor yet: its first poll
                            // after the link starts at the mail that arrives from then on.
                            ? "Mail stays in the mailbox. Once it is linked again, mail that arrived meanwhile is processed if this "
                                    + "integration had already read the mailbox before; a mailbox it never read is read from the first poll after the link on. "
                            : "Mail that arrives meanwhile stays in the mailbox and is processed later. ")
                    + "Nothing was sent to any sender.\n";
        }
        send(integrationId, reason, day, from, recipient, subject, text, now);
    }

    private void send(String integrationId, Reason reason, String day, MailAddress from, String recipient, String subject, String text,
                      Instant now) {
        String messageId = MessageIds.generate(from.domain());
        State state;
        String error = null;
        String provider = null;
        try {
            var rendered = PlainTextMailRenderer.render(new OutboundMail(from, List.of(new MailAddress(recipient, null)), List.of(), subject, text,
                    messageId, null, null, OutboundMail.Kind.AUTO_GENERATED, now));
            provider = mailer.send(rendered, List.of(new MailAddress(recipient, null))).serverResponse();
            state = State.SENT;
            count("sent");
        } catch (MailSendException | IllegalArgumentException | IllegalStateException e) {
            state = State.FAILED;
            error = e.getClass().getSimpleName() + ": " + (e.getMessage() == null ? "" : e.getMessage());
            if (error.length() > 300) {
                error = error.substring(0, 300) + "…";
            }
            count("failed");
            LOGGER.warnf("Email integration %s: the %s notice could not be sent: %s", sanitize(integrationId), reason.id(), error);
        }
        try {
            ledger.insertIfAbsent(new LedgerEntry(UUID.randomUUID().toString(), integrationId, Kind.NOTICE, Direction.OUT, messageId, null,
                    reason.id(), idempotencyKey(integrationId, day, reason, recipient), recipient, state, 1, null, null, provider, error, now, now,
                    now.plus(retention)));
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not record the notice ledger row: %s", e.getMessage());
        }
    }

    /** Held rows a notice counts at most ("50 or more"). */
    public static final int MAX_HELD_COUNTED = 200;

    /** The Manager page where held mail is decided. */
    static final String APPROVALS_PATH = "/manage/approvals";

    /**
     * Tells the reviewers that mail is waiting for review (v3 plan §7.2): one
     * notice per poll batch that held mail, at most one per integration and UTC
     * hour cluster-wide, to {@code ownerNotifyAddresses} through the system mailer.
     * It counts, and links to the Manager approvals page; it never names a sender
     * or a subject — that is what the authenticated preview is for.
     *
     * @return whether this call was the one that notified
     */
    public boolean notifyHeld(String integrationId, String integrationName, EmailChannelSettings settings, int waiting, Instant newestHeldAt,
                              Instant now) {
        return notifyHeld(integrationId, integrationName, settings, waiting, newestHeldAt, null, now);
    }

    /**
     * As above, naming the earliest stored review deadline of the waiting rows. A
     * row keeps the deadline it was held under, so the expiry setting now in force
     * can differ from the one the sweeper enforces; {@code null} (no row carries
     * one) falls back to the current setting.
     */
    public boolean notifyHeld(String integrationId, String integrationName, EmailChannelSettings settings, int waiting, Instant newestHeldAt,
                              Instant earliestDeadline, Instant now) {
        if (newestHeldAt == null || waiting <= 0) {
            return false;
        }
        String hour = heldNoticeKey(now);
        boolean claimed;
        try {
            // Nothing held since the last notice (this hour's or the last one's):
            // nothing to say. Held later than it: say so, but at most once per hour — a
            // mail held just after this hour's notice is announced by the next hour's.
            Instant last = later(stateStore.noticeClaimedAt(integrationId, hour).orElse(null),
                    stateStore.noticeClaimedAt(integrationId, heldNoticeKey(now.minus(Duration.ofHours(1)))).orElse(null));
            if (last != null && !newestHeldAt.isAfter(last)) {
                // Carry the watermark into this hour: the next hour looks back one hour
                // only, and would otherwise find none and announce the same mail again.
                stateStore.claimNotice(integrationId, hour, last);
                return false;
            }
            claimed = stateStore.claimNotice(integrationId, hour, now);
        } catch (RuntimeException e) {
            LOGGER.warnf("Email integration %s: could not record the held-mail notice: %s", sanitize(integrationId), e.getMessage());
            return false;
        }
        if (!claimed) {
            return false;
        }
        LOGGER.infof("Email integration %s: %d mail(s) held for review are waiting.", sanitize(integrationId), waiting);
        if (mailer == null || !mailer.isEnabled() || settings == null || settings.ownerNotifyAddresses().isEmpty()) {
            return true;
        }
        MailAddress from = mailer.from().orElse(null);
        if (from == null) {
            return true;
        }
        String name = flatten(integrationName == null ? integrationId : integrationName);
        String link = approvalsUrl();
        String subject = "[EDDI] Mail held for review: " + name;
        String text = "The email integration '" + name + "' (" + integrationId + ") held mail for review instead of dropping it: "
                + (waiting >= MAX_HELD_COUNTED ? MAX_HELD_COUNTED + " or more are" : waiting + (waiting == 1 ? " is" : " are"))
                + " waiting for a decision.\n\nDecide them (discard, run once, or run and allow the sender) in the EDDI Manager"
                + (link == null ? ", on the Approvals page." : ": " + link) + "\n" + dropNotice(settings, earliestDeadline)
                + " No content of any mail is included here.\n";
        // Normalized, deduplicated and policy-checked: Ops@x and ops@x are one owner.
        for (String recipient : allowedOwners(settings, true)) {
            deliver(integrationId, "held", hour, from, recipient, subject, text, now);
        }
        return true;
    }

    /**
     * When undecided held mail is dropped. A row keeps the deadline stored when it
     * was held, so the earliest stored deadline is reported; the expiry setting now
     * in force applies only to mail held from now on, and is the fallback when no
     * stored deadline is known.
     */
    private String dropNotice(EmailChannelSettings settings, Instant earliestDeadline) {
        if (earliestDeadline != null) {
            return "The earliest undecided mail is dropped at "
                    + earliestDeadline.truncatedTo(ChronoUnit.MINUTES).toString().replace("Z", " UTC") + ".";
        }
        return "Undecided mail is dropped after " + describe(EmailInboundProcessor.effectiveReviewExpiry(settings.reviewExpiry(), retention))
                + ".";
    }

    static String heldNoticeKey(Instant at) {
        return at.atZone(ZoneOffset.UTC).toLocalDateTime().truncatedTo(ChronoUnit.HOURS) + ":held";
    }

    private static Instant later(Instant a, Instant b) {
        return a == null ? b : b == null || a.isAfter(b) ? a : b;
    }

    /** "7 day(s)", or "12 hour(s)" for an expiry under a day. */
    static String describe(Duration expiry) {
        return expiry.toDays() >= 1 && expiry.toHours() % 24 == 0 ? expiry.toDays() + " day(s)" : Math.max(1, expiry.toHours()) + " hour(s)";
    }

    /**
     * The Manager approvals page, or null when no usable public base URL is set.
     */
    String approvalsUrl() {
        if (connectionsConfig == null || !connectionsConfig.isResolvable()) {
            return null;
        }
        try {
            ConnectionsConfig config = connectionsConfig.get();
            String base = config.getPublicBaseUrl();
            if (base == null || base.isBlank() || config.publicBaseUrlProblem().isPresent()) {
                return null;
            }
            return (base.endsWith("/") ? base.substring(0, base.length() - 1) : base) + APPROVALS_PATH;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Sends one held-mail notice and records its NOTICE row. */
    private void deliver(String integrationId, String reasonId, String window, MailAddress from, String recipient, String subject, String text,
                         Instant now) {
        String messageId = MessageIds.generate(from.domain());
        State state;
        String error = null;
        String provider = null;
        try {
            var rendered = PlainTextMailRenderer.render(new OutboundMail(from, List.of(new MailAddress(recipient, null)), List.of(), subject, text,
                    messageId, null, null, OutboundMail.Kind.AUTO_GENERATED, now));
            provider = mailer.send(rendered, List.of(new MailAddress(recipient, null))).serverResponse();
            state = State.SENT;
            count("sent");
        } catch (MailSendException | IllegalArgumentException | IllegalStateException e) {
            state = State.FAILED;
            error = e.getClass().getSimpleName() + ": " + (e.getMessage() == null ? "" : e.getMessage());
            if (error.length() > 300) {
                error = error.substring(0, 300) + "…";
            }
            count("failed");
            LOGGER.warnf("Email integration %s: the %s notice could not be sent: %s", sanitize(integrationId), reasonId, error);
        }
        try {
            ledger.insertIfAbsent(new LedgerEntry(UUID.randomUUID().toString(), integrationId, Kind.NOTICE, Direction.OUT, messageId, null, reasonId,
                    noticeKey(integrationId, window, reasonId, recipient), recipient, state, 1, null, null, provider, error, now, now,
                    now.plus(retention)));
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not record the notice ledger row: %s", e.getMessage());
        }
    }

    static String noticeKey(String integrationId, String window, String reasonId, String recipient) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(("NOTICE\n" + integrationId + "\n" + window + "\n" + reasonId + "\n" + recipient).getBytes(StandardCharsets.UTF_8));
            return "notice:" + HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private void count(String outcome) {
        if (meterRegistry != null) {
            meterRegistry.counter("eddi.email.outbound", "kind", "notice", "outcome", outcome, "signed", "false").increment();
        }
    }

    private static String flatten(String value) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < value.length() && out.length() < 120; i++) {
            char c = value.charAt(i);
            out.append(Character.isISOControl(c) ? ' ' : c);
        }
        return out.toString().trim();
    }

    static String idempotencyKey(String integrationId, String day, Reason reason, String recipient) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(("NOTICE\n" + integrationId + "\n" + day + "\n" + reason.id() + "\n" + recipient).getBytes(StandardCharsets.UTF_8));
            return "notice:" + HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }
}
