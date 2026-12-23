/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email;

import ai.labs.eddi.configs.channels.model.EmailChannelSettings;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The email channel's meters (email plan §20). Prometheus allows one tag set
 * per meter name, so each meter always carries the same tags. The inbound and
 * mailbox-poll meters carry {@code integration} (the integration's resource
 * id), {@code transport} and {@code mode} ({@code trigger} or
 * {@code conversation}), plus their own outcome or result tag; the
 * stranded-turn sweep, reply and suppression meters carry only their own tags.
 * {@code eddi.email.auth{result}} stays deployment-wide in
 * {@code SenderAuthenticator}, which has no integration to tag; the outbound
 * counter {@code eddi.email.outbound{kind,outcome}} is shared with the HITL and
 * owner notifiers and keeps their two tags.
 */
public final class EmailMetrics {

    public static final String INBOUND = "eddi.email.inbound";
    public static final String POLL_DURATION = "eddi.email.poll.duration";
    public static final String CURSOR_RESETS = "eddi.email.poll.cursor_resets";
    public static final String STRANDED = "eddi.email.ledger.stranded_recovered";
    public static final String MARKED = "eddi.email.poll.marked";
    public static final String OUTBOUND = "eddi.email.outbound";
    public static final String OUTBOUND_LATENCY = "eddi.email.outbound.latency";
    public static final String SUPPRESSIONS = "eddi.email.suppressions";
    /** Envelope recipients of one sent reply: 1, or 1 plus its copies. */
    public static final String OUTBOUND_RECIPIENTS = "eddi.email.outbound.recipients";
    /** Replies whose copies {@code maxReplyRecipients} dropped. */
    public static final String OUTBOUND_CC_CAPPED = "eddi.email.outbound.cc_capped";
    public static final String SMIME_DAYS_LEFT = "eddi.email.smime.certificate.days_left";

    /**
     * One gauge value per integration. The daily check keeps one
     * {@code EmailMetrics} for its lifetime, so each gauge is registered once.
     */
    private final Map<String, AtomicLong> certificateDays = new ConcurrentHashMap<>();

    /** Inbound outcomes, a bounded set. */
    public static final String PROCESSED = "processed";
    public static final String DUPLICATE = "duplicate";
    public static final String UNAUTHENTICATED = "unauthenticated";
    /**
     * Unauthenticated only because a multipart mail carries a MIME preamble and its
     * signer does not cover {@code Content-Type}
     * ({@code SenderAuthenticator.REFUSAL_MULTIPART_PREAMBLE}). Usually a client
     * that writes a preamble; a signed mail whose {@code Content-Type} was swapped
     * looks the same, which is why it is refused. Counted apart from the other
     * authentication failures.
     */
    public static final String UNAUTHENTICATED_PREAMBLE = "unauthenticated_preamble";
    public static final String BLOCKED = "blocked";
    public static final String LOOP = "loop";
    public static final String BOUNCE = "bounce";
    public static final String THROTTLED = "throttled";
    public static final String BUDGET = "budget";
    public static final String TOO_LARGE = "too_large";
    /** Listed, then deleted before it could be fetched. */
    public static final String GONE = "gone";
    public static final String PARSE_ERROR = "parse_error";
    public static final String DEFERRED = "deferred";
    public static final String UNROUTABLE = "unroutable";
    /**
     * Refused by {@code actWhen: addressed}: the mail did not address the
     * integration.
     */
    public static final String NOT_ADDRESSED = "not_addressed";
    public static final String FAILED = "failed";
    /** The integration's own sending-health self-test came back. */
    public static final String SELF_TEST = "self_test";
    /** Held for a reviewer instead of dropped (v3 plan §7). */
    public static final String HELD = "held";
    /** Would have been held, but the review queue's daily cap is reached. */
    public static final String REVIEW_FULL = "review_full";

    private final MeterRegistry registry;

    public EmailMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    static String mode(EmailChannelSettings settings) {
        return settings != null && settings.mode() != null ? settings.mode().id() : "unknown";
    }

    static String transport(EmailChannelSettings settings) {
        return settings != null && settings.transport() != null ? settings.transport() : "unknown";
    }

    public void inbound(String integrationId, EmailChannelSettings settings, String outcome) {
        if (registry != null) {
            Counter.builder(INBOUND).description("Inbound mail by outcome").tag("integration", integrationId).tag("transport", transport(settings))
                    .tag("mode", mode(settings)).tag("outcome", outcome).register(registry).increment();
        }
    }

    public void pollDuration(String integrationId, EmailChannelSettings settings, String outcome, Duration duration) {
        if (registry != null) {
            Timer.builder(POLL_DURATION).description("Duration of one mailbox poll").tag("integration", integrationId)
                    .tag("transport", transport(settings)).tag("mode", mode(settings)).tag("outcome", outcome).register(registry).record(duration);
        }
    }

    public void cursorReset(String integrationId, EmailChannelSettings settings) {
        if (registry != null) {
            Counter.builder(CURSOR_RESETS).description("Mailbox cursor resets (UIDVALIDITY changed)").tag("integration", integrationId)
                    .tag("transport", transport(settings)).tag("mode", mode(settings)).register(registry).increment();
        }
    }

    /**
     * What marking a processed mail did: flagged, moved, flagged_not_moved, nothing
     * (the server takes no keywords and no move was asked for).
     */
    public void marked(String integrationId, EmailChannelSettings settings, String result) {
        if (registry != null) {
            Counter.builder(MARKED).description("Processed mail marked in the mailbox, by what the server allowed").tag("integration", integrationId)
                    .tag("transport", transport(settings)).tag("mode", mode(settings)).tag("result", result).register(registry).increment();
        }
    }

    public void stranded(String outcome) {
        if (registry != null) {
            Counter.builder(STRANDED).description("Submitted email turns resolved by the stranded-turn sweep").tag("outcome", outcome)
                    .register(registry).increment();
        }
    }

    /**
     * One terminal (or retry) outcome of a conversation-mode reply:
     * {@code eddi.email.outbound{kind=reply, outcome}} — the counter the HITL and
     * owner notifiers share, with their tag set.
     */
    /** A reply outcome where no signed message left ({@code signed="false"}). */
    public void reply(String outcome) {
        reply(outcome, false);
    }

    /**
     * A reply outcome; {@code signed} says whether the message that left was
     * S/MIME-signed. Every series of {@code eddi.email.outbound} carries the
     * {@code signed} tag (Prometheus needs one tag set per name).
     */
    public void reply(String outcome, boolean signed) {
        if (registry != null) {
            registry.counter(OUTBOUND, "kind", "reply", "outcome", outcome, "signed", Boolean.toString(signed)).increment();
        }
    }

    /**
     * The self-test mail, by outcome ({@code sent}, {@code failed}, {@code held}).
     */
    public void selfTest(String outcome, boolean signed) {
        if (registry != null) {
            registry.counter(OUTBOUND, "kind", "self_test", "outcome", outcome, "signed", Boolean.toString(signed)).increment();
        }
    }

    /**
     * Days until the S/MIME signing certificate of an integration expires (negative
     * once expired), set by the daily check.
     */
    public void certificateDaysLeft(String integrationId, long days) {
        if (registry != null) {
            certificateDays.computeIfAbsent(integrationId, id -> {
                AtomicLong holder = new AtomicLong(days);
                Gauge.builder(SMIME_DAYS_LEFT, holder, AtomicLong::doubleValue)
                        .description("Days until an email integration's S/MIME signing certificate expires").tag("integration", id)
                        .register(registry);
                return holder;
            }).set(days);
        }
    }

    /**
     * Withdraws the certificate gauge of an integration whose certificate can no
     * longer be inspected, so a stale day count is not published as if it were
     * current. The next successful check registers it again.
     */
    public void clearCertificateDaysLeft(String integrationId) {
        if (registry != null && certificateDays.remove(integrationId) != null) {
            var gauge = registry.find(SMIME_DAYS_LEFT).tag("integration", integrationId).gauge();
            if (gauge != null) {
                registry.remove(gauge);
            }
        }
    }

    /** How many envelope recipients a sent reply had (email v2 plan §9.5). */
    public void replyRecipients(int count) {
        if (registry != null) {
            DistributionSummary.builder(OUTBOUND_RECIPIENTS).description("Envelope recipients of a sent conversation-mode reply").register(registry)
                    .record(count);
        }
    }

    /** A thread reply sent to the sender only because it had too many copies. */
    public void ccCapped() {
        if (registry != null) {
            registry.counter(OUTBOUND_CC_CAPPED).increment();
        }
    }

    /**
     * Withdraws the certificate gauge of every integration not in {@code checked}:
     * one deleted, or that no longer signs, must not keep publishing its last day
     * count as if it were current.
     */
    public void retainCertificateDaysLeft(Set<String> checked) {
        for (String integrationId : List.copyOf(certificateDays.keySet())) {
            if (!checked.contains(integrationId)) {
                clearCertificateDaysLeft(integrationId);
            }
        }
    }

    /**
     * From the reply's ledger row being written to the relay accepting it, retries
     * included.
     */
    public void replyLatency(Duration duration) {
        if (registry != null) {
            Timer.builder(OUTBOUND_LATENCY).description("From a reply being queued to the relay accepting it").tag("kind", "reply")
                    .register(registry).record(duration);
        }
    }

    /** An address added to an integration's suppression list. */
    public void suppressed(String reason) {
        if (registry != null) {
            Counter.builder(SUPPRESSIONS).description("Addresses added to an email integration's suppression list").tag("reason", reason)
                    .register(registry).increment();
        }
    }
}
