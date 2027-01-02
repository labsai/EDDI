/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams;

import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import java.util.Locale;

/**
 * Counters of the Teams adapter:
 * <ul>
 * <li>{@code eddi_teams_requests_refused_total{reason}}: requests whose Bot
 * Connector token failed a check ({@link TeamsTokenVerifier.Outcome}, lower
 * case).</li>
 * <li>{@code eddi_teams_activities_total{outcome}}: verified activities by what
 * became of them ({@code handled}, {@code duplicate}, {@code no_integration},
 * {@code tenant_refused}, {@code identity_mismatch},
 * {@code identity_unverified} (the token endpoint could not be reached to prove
 * the connection), {@code targeted_ignored}, {@code bot_removed}, {@code busy}
 * (refused with 503 because every processing slot was taken),
 * {@code dedup_unavailable} (refused with 503 because the cluster-wide
 * de-duplication could not be checked)), and feedback clicks by what became of
 * them ({@code feedback_recorded}, {@code feedback_refused} (the rating checks
 * said no), {@code feedback_not_owner}, {@code feedback_unknown_message},
 * {@code feedback_invalid}, {@code feedback_failed} (an outage kept it from
 * being stored; answered with 503)).</li>
 * </ul>
 * Both tags take a fixed set of values, so a request cannot grow the number of
 * series.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class TeamsMetrics {

    public static final String HANDLED = "handled";
    public static final String DUPLICATE = "duplicate";
    public static final String NO_INTEGRATION = "no_integration";
    public static final String TENANT_REFUSED = "tenant_refused";
    public static final String IDENTITY_MISMATCH = "identity_mismatch";
    public static final String IDENTITY_UNVERIFIED = "identity_unverified";
    public static final String TARGETED_IGNORED = "targeted_ignored";
    public static final String BOT_REMOVED = "bot_removed";
    /** Refused with 503: every processing slot was taken. */
    public static final String BUSY = "busy";
    /**
     * Refused with 503: cluster mode with NATS unreachable, so the activity's claim
     * could not be checked cluster-wide.
     */
    public static final String DEDUP_UNAVAILABLE = "dedup_unavailable";
    public static final String FEEDBACK_RECORDED = "feedback_recorded";
    public static final String FEEDBACK_REFUSED = "feedback_refused";
    public static final String FEEDBACK_NOT_OWNER = "feedback_not_owner";
    public static final String FEEDBACK_UNKNOWN_MESSAGE = "feedback_unknown_message";
    public static final String FEEDBACK_INVALID = "feedback_invalid";
    /** Answered with 503: an outage kept the click from being stored. */
    public static final String FEEDBACK_FAILED = "feedback_failed";

    private final MeterRegistry meterRegistry;

    @Inject
    public TeamsMetrics(Instance<MeterRegistry> meterRegistry) {
        this(meterRegistry != null && meterRegistry.isResolvable() ? meterRegistry.get() : null);
    }

    TeamsMetrics(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    /** Counters that count nothing, for code built outside CDI. */
    public static TeamsMetrics none() {
        return new TeamsMetrics((MeterRegistry) null);
    }

    public void refused(TeamsTokenVerifier.Outcome outcome) {
        if (meterRegistry != null && outcome != null) {
            meterRegistry.counter("eddi_teams_requests_refused_total", "reason", outcome.name().toLowerCase(Locale.ROOT)).increment();
        }
    }

    public void activity(String outcome) {
        if (meterRegistry != null && outcome != null) {
            meterRegistry.counter("eddi_teams_activities_total", "outcome", outcome).increment();
        }
    }
}
