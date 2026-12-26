/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.hitl.oversight.autonomy;

import ai.labs.eddi.configs.hitl.model.ToolApprovalsConfig;
import ai.labs.eddi.engine.hitl.oversight.OversightJson;
import ai.labs.eddi.engine.hitl.oversight.OversightSettings;
import ai.labs.eddi.engine.hitl.oversight.autonomy.AutonomyState.Recommendation;
import ai.labs.eddi.engine.hitl.oversight.autonomy.AutonomyState.Suspension;
import ai.labs.eddi.engine.memory.IConversationMemory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static ai.labs.eddi.engine.hitl.oversight.OversightFixtures.AGENT;
import static ai.labs.eddi.engine.hitl.oversight.OversightFixtures.CATEGORY;
import static ai.labs.eddi.engine.hitl.oversight.OversightFixtures.NOW;
import static ai.labs.eddi.engine.hitl.oversight.OversightFixtures.PATTERN;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("AutonomyOverlayService")
class AutonomyOverlayServiceTest {

    private IAutonomyStateStore store;
    private AutonomyOverlayService overlay;

    @BeforeEach
    void setUp() {
        store = mock(IAutonomyStateStore.class);
        overlay = new AutonomyOverlayService(store, OversightSettings.defaults());
    }

    private static AutonomyState suspended(String category, String pattern) {
        return AutonomyState.initial(AGENT, category).withSuspension(
                new AutonomyState.Suspension(true, pattern, NOW, AutonomyState.Suspension.Trigger.MANUAL, null, null, "bob", null, null, "x", null));
    }

    @Test
    @DisplayName("an unknown agent id has no suspensions and never reads the store")
    void nullAgent() {
        assertTrue(overlay.suspendedPatterns(null, null).isEmpty());
        verify(store, never()).listSuspended(null);
    }

    @Test
    @DisplayName("the list is read once and then cached; invalidate forces a re-read; invalidating null is a no-op")
    void cachesPerAgent() {
        when(store.listSuspended(AGENT)).thenReturn(List.of(suspended(CATEGORY, PATTERN)));

        assertEquals(Map.of(PATTERN, CATEGORY), overlay.suspendedPatterns(AGENT, null));
        assertEquals(Map.of(PATTERN, CATEGORY), overlay.suspendedPatterns(AGENT, null));
        verify(store, times(1)).listSuspended(AGENT);

        overlay.invalidate(null);
        overlay.invalidate(AGENT);
        overlay.suspendedPatterns(AGENT, null);
        verify(store, times(2)).listSuspended(AGENT);
    }

    @Test
    @DisplayName("states without an active suspension or a pattern are skipped; the first category of a pattern wins")
    void filtersStates() {
        AutonomyState lifted = suspended("lifted", "p-lifted");
        lifted = lifted.withSuspension(lifted.suspension().lifted("bob", NOW, "ok"));
        when(store.listSuspended(AGENT)).thenReturn(
                List.of(lifted, suspended("nopattern", null), suspended("first", "dup"), suspended("second", "dup"),
                        AutonomyState.initial(AGENT, "plain")));

        assertEquals(Map.of("dup", "first"), overlay.suspendedPatterns(AGENT, null));
    }

    @Test
    @DisplayName("a suspension made permanent in version 2 still covers version 1 (and an unknown one), not version 2 or later")
    void permanentSuspensionCoversOlderVersionsOnly() {
        AutonomyState state = suspended(CATEGORY, PATTERN);
        state = state.withSuspension(state.suspension().permanentFrom(2));
        when(store.listSuspended(AGENT)).thenReturn(List.of(state));

        assertEquals(Map.of(PATTERN, CATEGORY), overlay.suspendedPatterns(AGENT, 1));
        assertEquals(Map.of(PATTERN, CATEGORY), overlay.suspendedPatterns(AGENT, null));
        assertTrue(overlay.suspendedPatterns(AGENT, 2).isEmpty());
        assertTrue(overlay.suspendedPatterns(AGENT, 3).isEmpty());
        verify(store, times(1)).listSuspended(AGENT);
    }

    @Test
    @DisplayName("a row written by a node that does not know the version it is permanent from keeps it, unless suspended again since")
    void permanentVersionSurvivesAnOlderNode() {
        var revert = new Recommendation("r1", Recommendation.Kind.REVERT, Recommendation.Status.APPLIED, NOW, 1, null, PATTERN, true, Map.of(),
                List.of(), false, "bob", NOW.plusSeconds(60), 2, null, null, null);
        AutonomyState written = suspended(CATEGORY, PATTERN).withRecommendation(revert);
        assertEquals(2, written.suspension().permanentFromVersion());

        var older = new Suspension(true, PATTERN, NOW, Suspension.Trigger.MANUAL, null, null, "bob", null, null, null, null);
        AutonomyState read = OversightJson.read(OversightJson.write(written).replace("\"permanentFromVersion\":2", "\"permanentFromVersion\":null"),
                AutonomyState.class);
        assertEquals(2, read.suspension().permanentFromVersion());
        assertNull(read.withSuspension(new Suspension(true, PATTERN, NOW.plusSeconds(61), Suspension.Trigger.MANUAL, null, null, "bob", null,
                null, null, null)).suspension().permanentFromVersion());
        assertNull(read.withSuspension(older.lifted("bob", NOW, "ok")).suspension().permanentFromVersion());
        assertNull(suspended(CATEGORY, "other").withRecommendation(revert).suspension().permanentFromVersion());
        assertNull(suspended(CATEGORY, PATTERN).withRecommendation(revert.withStatus(Recommendation.Status.OPEN)).suspension()
                .permanentFromVersion());
    }

    @Test
    @DisplayName("an agent with no suspensions gets an empty map that is cached too")
    void emptyIsCached() {
        when(store.listSuspended(AGENT)).thenReturn(List.of());
        assertTrue(overlay.suspendedPatterns(AGENT, null).isEmpty());
        assertTrue(overlay.suspendedPatterns(AGENT, null).isEmpty());
        verify(store, times(1)).listSuspended(AGENT);
    }

    @Test
    @DisplayName("a store failure falls back to the last known list, or to none when there never was one")
    void storeFailure() {
        when(store.listSuspended("fresh")).thenThrow(new IllegalStateException("db down"));
        assertTrue(overlay.suspendedPatterns("fresh", null).isEmpty(), "no last known list: nothing extra is gated");

        when(store.listSuspended(AGENT)).thenReturn(List.of(suspended(CATEGORY, PATTERN))).thenThrow(new IllegalStateException("db down"));
        overlay.suspendedPatterns(AGENT, null);
        overlay.invalidate(AGENT);
        assertEquals(Map.of(PATTERN, CATEGORY), overlay.suspendedPatterns(AGENT, null), "the last known list is used");
    }

    @Test
    @DisplayName("missing settings or a missing ttl fall back to 15 seconds and do not fail construction")
    void settingsDefaults() {
        var noTtl = new OversightSettings(Duration.ofDays(1), Duration.ofDays(1), true, Duration.ofDays(1), Duration.ofHours(1), null, 10);
        when(store.listSuspended(AGENT)).thenReturn(List.of());
        new AutonomyOverlayService(store, noTtl).suspendedPatterns(AGENT, null);
        new AutonomyOverlayService(store, null).suspendedPatterns(AGENT, null);
        // The PostConstruct hook is idempotent once the caches exist.
        overlay.init();
        verify(store, times(2)).listSuspended(AGENT);
    }

    @Test
    @DisplayName("apply puts the suspensions on a config, and leaves a config that already carries them alone")
    void apply() {
        when(store.listSuspended(AGENT)).thenReturn(List.of(suspended(CATEGORY, PATTERN)));
        var cfg = new ToolApprovalsConfig();
        cfg.setRequireApproval(List.of("http.post:*"));

        ToolApprovalsConfig overlaid = overlay.apply(AGENT, 1, cfg);

        assertNotSame(cfg, overlaid);
        assertEquals(List.of(PATTERN), overlaid.getSuspendedPatterns());
        assertSame(overlaid, overlay.apply(AGENT, 1, overlaid));
    }

    @Test
    @DisplayName("applyTo and applyToCarrier tolerate a missing service or memory")
    void nullSafe() {
        var cfg = new ToolApprovalsConfig();
        var memory = mock(IConversationMemory.class);

        assertSame(cfg, AutonomyOverlayService.applyTo(null, memory, cfg));
        assertSame(cfg, AutonomyOverlayService.applyTo(overlay, null, cfg));
        AutonomyOverlayService.applyToCarrier(null, memory);
        AutonomyOverlayService.applyToCarrier(overlay, null);

        verify(memory, never()).setAgentToolApprovalsConfig(any());
    }

    @Test
    @DisplayName("applyToCarrier replaces the memory's carrier only when the overlay changed it")
    void carrier() {
        var memory = mock(IConversationMemory.class);
        var carrier = new ToolApprovalsConfig();
        carrier.setRequireApproval(List.of("http.post:*"));
        when(memory.getAgentId()).thenReturn(AGENT);
        when(memory.getAgentToolApprovalsConfig()).thenReturn(carrier);

        when(store.listSuspended(AGENT)).thenReturn(List.of());
        AutonomyOverlayService.applyToCarrier(overlay, memory);
        verify(memory, never()).setAgentToolApprovalsConfig(any());

        overlay.invalidate(AGENT);
        when(store.listSuspended(AGENT)).thenReturn(List.of(suspended(CATEGORY, PATTERN)));
        AutonomyOverlayService.applyToCarrier(overlay, memory);
        verify(memory, times(1)).setAgentToolApprovalsConfig(argThat(c -> c != carrier
                && c.getSuspendedPatterns().equals(List.of(PATTERN))));

        assertEquals(List.of(PATTERN), AutonomyOverlayService.applyTo(overlay, memory, carrier).getSuspendedPatterns());
    }
}
