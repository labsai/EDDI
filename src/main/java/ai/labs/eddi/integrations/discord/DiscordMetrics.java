/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord;

import ai.labs.eddi.engine.org.OrgJobs;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import java.util.Locale;
import java.util.Set;

/**
 * Counters of the Discord adapter:
 * <ul>
 * <li>{@code eddi_discord_requests_refused_total{reason}}: inbound requests
 * refused before their body was acted on — a failed signature check
 * ({@link DiscordSignatureVerifier.Outcome}, lower case), an unknown
 * application ({@code unknown_application}), an application whose integrations
 * carry too many distinct keys ({@code key_conflict}), a body whose
 * {@code application_id} is not the path's ({@code application_mismatch}), or
 * one over the size cap ({@code too_large}).</li>
 * <li>{@code eddi_discord_interactions_total{outcome}}: verified interactions
 * by what became of them (see the constants).</li>
 * <li>{@code eddi_discord_thread_created_total{source}}: where a conversation
 * thread came from — {@code deferred_response} (started from the deferred
 * reply; the D1 spike), {@code own_message} (the fallback), {@code existing}
 * (the command ran in a thread) or {@code failed}.</li>
 * <li>{@code eddi_discord_api_requests_total{route,outcome}}: outbound calls,
 * by a fixed route name and {@code ok}, {@code client_error},
 * {@code unauthorized}, {@code rate_limited}, {@code server_error},
 * {@code network} or {@code circuit_open} (not sent: the integration's breaker
 * is open).</li>
 * <li>{@code eddi_discord_circuit_opened_total}: breakers opened after repeated
 * 401/403.</li>
 * <li>{@code eddi_discord_app_events_total{event,outcome}}: webhook events —
 * {@code application_authorized} / {@code application_deauthorized} /
 * {@code other} by {@code allowed}, {@code guild_not_allowed},
 * {@code user_install}, {@code erased}, {@code erasure_disabled},
 * {@code erasure_failed} or {@code ignored}.</li>
 * </ul>
 * Every tag takes a fixed set of values, so a request cannot grow the number of
 * series.
 *
 * @since 6.7.0
 */
@ApplicationScoped
public class DiscordMetrics {

    public static final String HANDLED = "handled";
    public static final String PING = "ping";
    public static final String DUPLICATE = "duplicate";
    public static final String GUILD_REFUSED = "guild_refused";
    public static final String USER_INSTALL_REFUSED = "user_install_refused";
    public static final String DM_REFUSED = "dm_refused";
    public static final String CHANNEL_NOT_SERVED = "channel_not_served";
    public static final String UNSUPPORTED_CHANNEL = "unsupported_channel";
    public static final String UNKNOWN_COMMAND = "unknown_command";
    public static final String UNSUPPORTED_TYPE = "unsupported_type";
    public static final String HELP = "help";
    public static final String BUSY = "busy";

    private static final Set<String> ROUTES = Set.of("followup", "edit_original", "get_original", "create_message", "start_thread",
            "start_thread_from_message", "get_application", "get_channel", "upsert_command", "edit_channel");

    private final MeterRegistry meterRegistry;

    @Inject
    public DiscordMetrics(Instance<MeterRegistry> meterRegistry) {
        this(meterRegistry != null && meterRegistry.isResolvable() ? meterRegistry.get() : null);
    }

    public DiscordMetrics(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
        if (meterRegistry != null) {
            // Registered up front so the first opening (or the first key disagreement) is a
            // 0 -> 1 step a rate() sees.
            meterRegistry.counter("eddi_discord_circuit_opened_total");
            meterRegistry.counter("eddi_discord_key_disagreement_total");
            // The two outcomes an operator alerts on: a dedup store that refused the event,
            // and
            // an install into a guild the allow-list does not name. Their first occurrence
            // must
            // not be a series that appears already at 1.
            meterRegistry.counter("eddi_discord_requests_refused_total", "reason", "cluster_unavailable");
            meterRegistry.counter("eddi_discord_app_events_total", "event", "application_authorized", "outcome", "guild_not_allowed");
            // The two erasure outcomes the recovery guide tells operators to monitor.
            meterRegistry.counter("eddi_discord_app_events_total", "event", "application_deauthorized", "outcome", "erasure_failed");
            meterRegistry.counter("eddi_discord_app_events_total", "event", "application_deauthorized", "outcome", "erasure_unproven");
            // The bounded interaction outcomes and the failed card correction: a series
            // that
            // first appears already at 1 gives rate() nothing to subtract, so the first
            // refusal would not show on the dashboard.
            for (String outcome : new String[]{HANDLED, PING, DUPLICATE, GUILD_REFUSED, USER_INSTALL_REFUSED, DM_REFUSED, CHANNEL_NOT_SERVED,
                    UNSUPPORTED_CHANNEL, UNKNOWN_COMMAND, UNSUPPORTED_TYPE, HELP, BUSY}) {
                meterRegistry.counter("eddi_discord_interactions_total", "outcome", outcome);
            }
            meterRegistry.counter("eddi_discord_hitl_total", "outcome", "correction_failed");
            meterRegistry.counter("eddi_discord_hitl_total", "outcome", "decision_failed");
            // A skipped deauthorization (the application's integrations disagree on the
            // signing key) and each thread source, including a refused thread open that
            // makes no request: the first of each must be a 0 -> 1 step.
            meterRegistry.counter("eddi_discord_app_events_total", "event", "other", "outcome", "key_disagreement");
            for (String source : new String[]{"existing", "deferred_response", "own_message", "failed"}) {
                meterRegistry.counter("eddi_discord_thread_created_total", "source", source);
            }
            // The bounded refusal reasons, API route/outcome pairs and group outcomes: the
            // first refusal, delivery error or failed run after Prometheus started
            // scraping must be a 0 -> 1 step too.
            for (String reason : new String[]{"missing_header", "malformed", "stale_timestamp", "bad_signature", "unknown_application",
                    "key_conflict", "application_mismatch", "too_large"}) {
                meterRegistry.counter("eddi_discord_requests_refused_total", "reason", reason);
            }
            for (String route : ROUTES) {
                for (String outcome : new String[]{"ok", "client_error", "unauthorized", "rate_limited", "server_error", "network",
                        "circuit_open"}) {
                    meterRegistry.counter("eddi_discord_api_requests_total", "route", route, "outcome", outcome);
                }
            }
            for (String outcome : new String[]{"started", "continued", "busy", "not_owner", "failed", "start_failed", "timeout", "superseded",
                    "cluster_unavailable", "budget_refused"}) {
                meterRegistry.counter("eddi_discord_group_runs_total", "outcome", outcome);
            }
        }
    }

    /**
     * Creates the bean at startup: this is a lazy normal-scoped bean, so without it
     * the counters registered in the constructor would first appear with the first
     * Discord request, already at 1.
     */
    void onStart(@Observes StartupEvent event) {
        OrgJobs.run("startup:DiscordMetrics.onStart", () -> {
            // observing the event is what instantiates the bean
        });
    }

    /** Counters that count nothing, for code built outside CDI. */
    public static DiscordMetrics none() {
        return new DiscordMetrics((MeterRegistry) null);
    }

    public void refused(String reason) {
        if (meterRegistry != null && reason != null) {
            meterRegistry.counter("eddi_discord_requests_refused_total", "reason", reason).increment();
        }
    }

    public void refused(DiscordSignatureVerifier.Outcome outcome) {
        if (outcome != null) {
            refused(outcome.name().toLowerCase(Locale.ROOT));
        }
    }

    public void interaction(String outcome) {
        if (meterRegistry != null && outcome != null) {
            meterRegistry.counter("eddi_discord_interactions_total", "outcome", outcome).increment();
        }
    }

    public void threadCreated(String source) {
        if (meterRegistry != null && source != null) {
            meterRegistry.counter("eddi_discord_thread_created_total", "source", source).increment();
        }
    }

    public void apiRequest(String route, String outcome) {
        if (meterRegistry != null && outcome != null) {
            meterRegistry.counter("eddi_discord_api_requests_total", "route", ROUTES.contains(route) ? route : "other", "outcome", outcome)
                    .increment();
        }
    }

    /**
     * A request for an application whose integrations carry more than one public
     * key: verified against each, answered only by the integrations holding the key
     * that matched.
     */
    public void keyDisagreement() {
        if (meterRegistry != null) {
            meterRegistry.counter("eddi_discord_key_disagreement_total").increment();
        }
    }

    public void circuitOpened() {
        if (meterRegistry != null) {
            meterRegistry.counter("eddi_discord_circuit_opened_total").increment();
        }
    }

    /**
     * {@code eddi_discord_group_runs_total{outcome}}: group discussions in a thread
     * ({@code started}, {@code continued}, {@code busy}, {@code not_owner},
     * {@code failed}, {@code start_failed}, {@code timeout}, {@code superseded}: a
     * start whose claim was taken over, so it cancelled its discussion;
     * {@code cluster_unavailable}: refused while the shared links could not be
     * read).
     */
    public void groupRun(String outcome) {
        if (meterRegistry != null && outcome != null) {
            meterRegistry.counter("eddi_discord_group_runs_total", "outcome", outcome).increment();
        }
    }

    /**
     * {@code eddi_discord_hitl_total{outcome}}: approval cards and decisions
     * ({@code card_posted}, {@code modal_opened}, {@code decision_accepted},
     * {@code decision_refused}, {@code plan_changed}, {@code decision_failed},
     * {@code correction_failed}: Discord refused a refused decision's card
     * correction).
     */
    public void hitl(String outcome) {
        if (meterRegistry != null && outcome != null) {
            meterRegistry.counter("eddi_discord_hitl_total", "outcome", outcome).increment();
        }
    }

    public void appEvent(String event, String outcome) {
        if (meterRegistry != null && event != null && outcome != null) {
            meterRegistry.counter("eddi_discord_app_events_total", "event", event, "outcome", outcome).increment();
        }
    }
}
