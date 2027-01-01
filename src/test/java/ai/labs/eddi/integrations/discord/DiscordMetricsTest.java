package ai.labs.eddi.integrations.discord;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertEquals;

class DiscordMetricsTest {

    @Test
    void circuitOpenedCounterExistsAtZeroBeforeTheFirstOpening() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        DiscordMetrics metrics = new DiscordMetrics(registry);
        assertNotNull(registry.find("eddi_discord_key_disagreement_total").counter(), "registered at 0 before the first disagreement");
        assertEquals(0.0, registry.get("eddi_discord_key_disagreement_total").counter().count());
        assertNotNull(registry.find("eddi_discord_circuit_opened_total").counter());
        assertEquals(0.0, registry.get("eddi_discord_circuit_opened_total").counter().count());
        metrics.circuitOpened();
        assertEquals(1.0, registry.get("eddi_discord_circuit_opened_total").counter().count());
    }

    @Test
    void theAlertedOutcomesExistAtZeroBeforeTheirFirstOccurrence() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        DiscordMetrics metrics = new DiscordMetrics(registry);
        assertEquals(0.0, registry.get("eddi_discord_requests_refused_total").tag("reason", "cluster_unavailable").counter().count());
        assertEquals(0.0, registry.get("eddi_discord_app_events_total").tag("event", "application_authorized")
                .tag("outcome", "guild_not_allowed").counter().count());
        for (String outcome : new String[]{"erasure_failed", "erasure_unproven"}) {
            assertEquals(0.0, registry.get("eddi_discord_app_events_total").tag("event", "application_deauthorized").tag("outcome", outcome)
                    .counter().count(), outcome + " exists at 0 so its first occurrence is a step a rate() sees");
        }
        metrics.refused("cluster_unavailable");
        assertEquals(1.0, registry.get("eddi_discord_requests_refused_total").tag("reason", "cluster_unavailable").counter().count());
    }

    @Test
    void thePerFailureSeriesExistAtZeroBeforeTheirFirstOccurrence() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        new DiscordMetrics(registry);
        assertEquals(0.0, registry.get("eddi_discord_hitl_total").tag("outcome", "decision_failed").counter().count());
        assertEquals(0.0,
                registry.get("eddi_discord_app_events_total").tag("event", "other").tag("outcome", "key_disagreement").counter().count());
        for (String source : new String[]{"existing", "deferred_response", "own_message", "failed"}) {
            assertEquals(0.0, registry.get("eddi_discord_thread_created_total").tag("source", source).counter().count(), source);
        }
        assertEquals(0.0, registry.get("eddi_discord_group_runs_total").tag("outcome", "budget_refused").counter().count());
    }
}
