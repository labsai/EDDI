/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health;

import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.engine.alerts.AlertEngine;
import ai.labs.eddi.engine.alerts.AlertSettings;
import ai.labs.eddi.engine.alerts.IAlertRuleStore;
import ai.labs.eddi.engine.alerts.model.AlertCondition;
import ai.labs.eddi.engine.alerts.model.AlertCondition.HealthTrigger;
import ai.labs.eddi.engine.alerts.model.AlertMatch;
import ai.labs.eddi.engine.alerts.model.AlertRule;
import ai.labs.eddi.engine.alerts.model.AlertScope;
import ai.labs.eddi.engine.alerts.model.AlertSource;
import ai.labs.eddi.engine.health.HealthAlertEvaluator.Fired;
import ai.labs.eddi.engine.health.HealthPortfolioService.AgentRef;
import ai.labs.eddi.engine.health.HealthPortfolioService.Assessment;
import ai.labs.eddi.engine.health.HealthStatusRules.Verdict;
import ai.labs.eddi.engine.health.model.HealthAlertState;
import ai.labs.eddi.engine.health.model.HealthProfile;
import ai.labs.eddi.engine.health.model.HealthProfile.MeasureOverride;
import ai.labs.eddi.engine.health.model.HealthProfile.Slo;
import ai.labs.eddi.engine.health.model.HealthTurnAggregate;
import ai.labs.eddi.engine.health.report.HealthReports.Measure;
import ai.labs.eddi.engine.health.report.HealthReports.Reason;
import ai.labs.eddi.engine.health.report.HealthReports.Thresholds;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("HealthAlertEvaluator — status change, burn rate, critical trend")
class HealthAlertEvaluatorTest {

    static final LocalDate TODAY = LocalDate.of(2026, 11, 10);
    static final Instant NOW = TODAY.atTime(12, 0).toInstant(ZoneOffset.UTC);

    private IAlertRuleStore ruleStore;
    private AlertEngine engine;
    private AlertSettings settings;
    private HealthPortfolioService portfolio;
    private IHealthAlertStateStore stateStore;
    private IHealthDirtyDayStore dirtyStore;
    private HealthAlertEvaluator evaluator;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        ruleStore = mock(IAlertRuleStore.class);
        engine = mock(AlertEngine.class);
        Instance<AlertEngine> engines = mock(Instance.class);
        when(engines.isResolvable()).thenReturn(true);
        when(engines.get()).thenReturn(engine);
        settings = mock(AlertSettings.class);
        when(settings.enabled()).thenReturn(true);
        portfolio = mock(HealthPortfolioService.class);
        stateStore = mock(IHealthAlertStateStore.class);
        dirtyStore = mock(IHealthDirtyDayStore.class);
        when(dirtyStore.earliestPendingFrom(anyString(), any(), any())).thenReturn(Optional.empty());
        evaluator = new HealthAlertEvaluator(ruleStore, engines, settings, portfolio, stateStore, mock(IDocumentDescriptorStore.class), dirtyStore,
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    static AlertRule rule(List<HealthTrigger> triggers, List<String> statuses) {
        return new AlertRule("r1", "Health", true, new AlertScope(false, List.of("a")), AlertSource.HEALTH,
                AlertCondition.health(triggers, statuses), List.of(), null, null, "admin", NOW, "admin", NOW);
    }

    static Assessment assessment(String status, List<Measure> measures, List<HealthTurnAggregate> rows, EffectiveHealthProfile profile) {
        Verdict verdict = new Verdict(status, List.of(new Reason("agentFailureRate", "RED", "Agent-caused failures 8 % (target ≤ 1 %)", null),
                new Reason("resolutionRate", "INFO", "Resolution rests mostly on silence", null)), 0);
        return new Assessment(new AgentRef("a", null), profile, verdict, measures, List.of(), 10L, null, null, 10, rows, true, false);
    }

    static Assessment assessment(String status) {
        return assessment(status, List.of(), List.of(), EffectiveHealthProfile.ofPreset("support"));
    }

    static HealthTurnAggregate day(LocalDate day, long turns, long failed) {
        List<Long> buckets = new ArrayList<>();
        for (int i = 0; i <= HealthTurnAggregator.DURATION_BOUNDS_MS.length; i++) {
            buckets.add(0L);
        }
        return new HealthTurnAggregate("a", 1, "api", day, turns, turns, turns, failed, Map.of(), 0, 0, Map.of(), 0, 0.0, 0, 0, 0, 0, 0, 0, 0,
                failed, 0, 0, 0, buckets, 4000, 0, 0);
    }

    private List<Fired> run(AlertRule rule, Assessment a, HealthAlertState before) {
        List<Fired> fired = new ArrayList<>();
        HealthAlertState after = evaluator.evaluate(rule, a, before, TODAY, NOW, fired);
        lastState = after;
        return fired;
    }

    private HealthAlertState lastState;

    @Nested
    @DisplayName("STATUS_CHANGE")
    class StatusChange {

        private final AlertRule rule = rule(List.of(HealthTrigger.STATUS_CHANGE), null);

        @Test
        @DisplayName("a rule that has not seen the agent reports a status in its list once")
        void firstSight() {
            List<Fired> fired = run(rule, assessment("NEEDS_ATTENTION"), null);
            assertEquals(1, fired.size());
            AlertMatch m = fired.get(0).match();
            assertEquals("NEEDS_ATTENTION", m.healthStatus());
            assertEquals(null, m.previousHealthStatus());
            assertEquals(List.of("status NEEDS_ATTENTION", "Agent-caused failures 8 % (target ≤ 1 %)"), m.matched(),
                    "INFO reasons are left out of the alert");
            assertEquals("status:NEEDS_ATTENTION", fired.get(0).condition());
            assertEquals("NEEDS_ATTENTION", lastState.status());
        }

        @Test
        @DisplayName("the same status again fires nothing; a change into the list fires with the previous status")
        void change() {
            assertTrue(run(rule, assessment("WATCH"), state("WATCH", List.of())).isEmpty());
            List<Fired> fired = run(rule, assessment("NEEDS_ATTENTION"), state("WATCH", List.of()));
            assertEquals("WATCH", fired.get(0).match().previousHealthStatus());
            assertEquals("status WATCH → NEEDS_ATTENTION", fired.get(0).match().matched().get(0));
        }

        @Test
        @DisplayName("HEALTHY and NOT_ENOUGH_DATA never fire; the rule's statuses narrow the list")
        void statuses() {
            assertTrue(run(rule, assessment("HEALTHY"), state("WATCH", List.of())).isEmpty());
            assertTrue(run(rule, assessment("NOT_ENOUGH_DATA"), null).isEmpty());
            AlertRule onlyRed = rule(List.of(HealthTrigger.STATUS_CHANGE), List.of("NEEDS_ATTENTION"));
            assertTrue(run(onlyRed, assessment("WATCH"), state("HEALTHY", List.of())).isEmpty());
            assertEquals(1, run(onlyRed, assessment("NEEDS_ATTENTION"), state("WATCH", List.of())).size());
        }

        @Test
        @DisplayName("a recovery within the watched statuses is recorded but does not page; entering one from outside does")
        void recovery() {
            assertTrue(run(rule, assessment("WATCH"), state("NEEDS_ATTENTION", List.of())).isEmpty(), "NEEDS_ATTENTION → WATCH is better");
            assertEquals("WATCH", lastState.status(), "the new status is remembered, so a relapse pages again");
            assertEquals(1, run(rule, assessment("NEEDS_ATTENTION"), lastState).size());
            AlertRule onlyHealthy = rule(List.of(HealthTrigger.STATUS_CHANGE), List.of("HEALTHY"));
            assertEquals(1, run(onlyHealthy, assessment("HEALTHY"), state("WATCH", List.of())).size(), "a rule that watches HEALTHY asked for it");
        }
    }

    static HealthAlertState state(String status, List<String> active) {
        return new HealthAlertState("r1", "a", status, active, NOW.minusSeconds(300));
    }

    @Nested
    @DisplayName("BURN_RATE")
    class BurnRate {

        private final AlertRule rule = rule(List.of(HealthTrigger.BURN_RATE), null);

        @Test
        @DisplayName("both windows at 2× the error budget, above the volume floor → fires once, with the burn")
        void fires() {
            // 1 % budget; 3 % failures over three days, 4 % today.
            List<HealthTurnAggregate> rows = List.of(day(TODAY.minusDays(2), 100, 3), day(TODAY.minusDays(1), 100, 2), day(TODAY, 100, 4),
                    day(TODAY.minusDays(5), 1000, 900));
            List<Fired> fired = run(rule, assessment("WATCH", List.of(), rows, EffectiveHealthProfile.ofPreset("support")), null);
            assertEquals(1, fired.size());
            assertEquals("burn", fired.get(0).condition());
            assertEquals("agentFailureRate", fired.get(0).match().measureId());
            assertEquals("error budget burning 3.0x over the last 3 days and 4.0x today (SLO 99 % of turns without an agent-caused failure; "
                    + "300 and 100 turns)", fired.get(0).match().matched().get(0));
            assertEquals(List.of("burn"), lastState.active());
            // Still burning on the next pass: no second alert.
            assertTrue(run(rule, assessment("WATCH", List.of(), rows, EffectiveHealthProfile.ofPreset("support")),
                    state("WATCH", List.of("burn"))).isEmpty());
        }

        @Test
        @DisplayName("the short window alone, or the long one alone, is not enough")
        void bothWindows() {
            EffectiveHealthProfile p = EffectiveHealthProfile.ofPreset("support");
            // Long window 2 %, today 0.5 %.
            List<HealthTurnAggregate> longOnly = List.of(day(TODAY.minusDays(2), 100, 5), day(TODAY.minusDays(1), 100, 0), day(TODAY, 100, 1));
            assertTrue(run(rule, assessment("WATCH", List.of(), longOnly, p), null).isEmpty());
            // Today 10 %, but the three days 1.2 %.
            List<HealthTurnAggregate> shortOnly = List.of(day(TODAY.minusDays(2), 1000, 0), day(TODAY.minusDays(1), 1000, 0), day(TODAY, 100, 10),
                    day(TODAY.minusDays(3), 1000, 1000));
            assertTrue(run(rule, assessment("WATCH", List.of(), shortOnly, p), null).isEmpty());
        }

        @Test
        @DisplayName("exactly 2× the budget fires despite floating point (SLO 0.99, 2 failures per 100 turns); just below does not")
        void exactBoundary() {
            EffectiveHealthProfile p = EffectiveHealthProfile.ofPreset("support");
            List<HealthTurnAggregate> exact = List.of(day(TODAY.minusDays(2), 100, 2), day(TODAY.minusDays(1), 100, 2), day(TODAY, 100, 2));
            assertEquals(1, run(rule, assessment("WATCH", List.of(), exact, p), null).size(), "2 % against a 1 % budget is 2x");
            List<HealthTurnAggregate> below = List.of(day(TODAY.minusDays(2), 1000, 20), day(TODAY.minusDays(1), 1000, 20),
                    day(TODAY, 1000, 19));
            assertTrue(run(rule, assessment("WATCH", List.of(), below, p), null).isEmpty(), "today 1.9 %: below 2x");
            List<HealthTurnAggregate> above = List.of(day(TODAY.minusDays(2), 100, 3), day(TODAY.minusDays(1), 100, 3), day(TODAY, 100, 3));
            assertEquals(1, run(rule, assessment("WATCH", List.of(), above, p), null).size());
        }

        @Test
        @DisplayName("the volume floor: fewer than minTurnsForBurnAlert turns in a window fires nothing")
        void floor() {
            List<HealthTurnAggregate> small = List.of(day(TODAY.minusDays(1), 30, 15), day(TODAY, 30, 15));
            assertTrue(run(rule, assessment("WATCH", List.of(), small, EffectiveHealthProfile.ofPreset("support")), null).isEmpty(),
                    "30 turns today is under the default floor of 50");
            HealthProfile lowFloor = new HealthProfile("a", null, null, null, null, new Slo(null, null, 20), null, null, null, null);
            assertEquals(1, run(rule, assessment("WATCH", List.of(), small, EffectiveHealthProfile.of(lowFloor, "support", TODAY)), null).size());
        }

        @Test
        @DisplayName("a looser SLO has a bigger budget: the same failures do not burn it")
        void slo() {
            List<HealthTurnAggregate> rows = List.of(day(TODAY.minusDays(1), 100, 3), day(TODAY, 100, 3));
            HealthProfile loose = new HealthProfile("a", null, null, null, null, new Slo(0.95, null, null), null, null, null, null);
            assertTrue(run(rule, assessment("WATCH", List.of(), rows, EffectiveHealthProfile.of(loose, "support", TODAY)), null).isEmpty());
        }

        @Test
        @DisplayName("while outcomes are still being evaluated the burn still alerts; the status and the trends keep what the rule saw")
        void outcomesPending() {
            AlertRule all = rule(List.of(HealthTrigger.STATUS_CHANGE, HealthTrigger.BURN_RATE, HealthTrigger.CRITICAL_TREND), null);
            List<HealthTurnAggregate> rows = List.of(day(TODAY.minusDays(2), 100, 3), day(TODAY.minusDays(1), 100, 2), day(TODAY, 100, 4));
            Assessment fresh = assessment("NEEDS_ATTENTION", List.of(), rows, EffectiveHealthProfile.ofPreset("support"));
            Assessment pending = new Assessment(fresh.agent(), fresh.profile(), fresh.verdict(), fresh.measures(), fresh.keyMeasures(),
                    fresh.sessions(), fresh.sessionsDelta(), fresh.hint(), fresh.traffic(), fresh.rows(), true, true);

            List<Fired> fired = run(all, pending, state("HEALTHY", List.of("trend:resolutionRate")));

            assertEquals(List.of("burn"), fired.stream().map(Fired::condition).toList());
            assertEquals("HEALTHY", lastState.status(), "a partial status is not remembered");
            assertTrue(lastState.active().contains("trend:resolutionRate"), "nor is a trend that only looks over");
        }

        @Test
        @DisplayName("an ongoing burn does not alert again after midnight UTC: too few turns today is unknown, not ended")
        void acrossMidnight() {
            EffectiveHealthProfile p = EffectiveHealthProfile.ofPreset("support");
            // Just after midnight: yesterday burned, today has 5 turns.
            List<HealthTurnAggregate> early = List.of(day(TODAY.minusDays(2), 100, 5), day(TODAY.minusDays(1), 100, 5), day(TODAY, 5, 1));
            assertTrue(run(rule, assessment("WATCH", List.of(), early, p), state("WATCH", List.of("burn"))).isEmpty());
            assertEquals(List.of("burn"), lastState.active(), "still active while undecided");
            // Later that day, still burning: no second alert.
            List<HealthTurnAggregate> later = List.of(day(TODAY.minusDays(2), 100, 5), day(TODAY.minusDays(1), 100, 5), day(TODAY, 100, 5));
            assertTrue(run(rule, assessment("WATCH", List.of(), later, p), lastState).isEmpty());
            // Enough turns and no burn: ended.
            List<HealthTurnAggregate> calm = List.of(day(TODAY.minusDays(2), 100, 0), day(TODAY.minusDays(1), 100, 0), day(TODAY, 100, 0));
            run(rule, assessment("WATCH", List.of(), calm, p), lastState);
            assertTrue(lastState.active().isEmpty());
        }

        @Test
        @DisplayName("an alerted burn ends when the long window recovered or lacks turns, even while today is short")
        void endsWhenLongWindowIsNotBurning() {
            EffectiveHealthProfile p = EffectiveHealthProfile.ofPreset("support");
            // Today is short, the long window has recovered: the burn ends.
            List<HealthTurnAggregate> recovered = List.of(day(TODAY.minusDays(2), 100, 0), day(TODAY.minusDays(1), 100, 0), day(TODAY, 5, 0));
            run(rule, assessment("WATCH", List.of(), recovered, p), state("WATCH", List.of("burn")));
            assertTrue(lastState.active().isEmpty(), "a recovered long window clears the held burn");
            // Low traffic: neither window reaches the floor, so nothing holds the burn.
            List<HealthTurnAggregate> quiet = List.of(day(TODAY.minusDays(1), 5, 5), day(TODAY, 3, 3));
            run(rule, assessment("WATCH", List.of(), quiet, p), state("WATCH", List.of("burn")));
            assertTrue(lastState.active().isEmpty(), "a long window below the floor does not hold the burn");
        }
    }

    @Nested
    @DisplayName("CRITICAL_TREND")
    class CriticalTrend {

        private final AlertRule rule = rule(List.of(HealthTrigger.CRITICAL_TREND), null);

        private Measure resolution(boolean critical, double delta, boolean significant) {
            return new Measure("resolutionRate", "Resolution", "SCORED", critical, "ratio", 0.41, 200, null, 0.41 - delta, delta, significant,
                    "AMBER", new Thresholds(0.7, 0.4, true), null, null);
        }

        @Test
        @DisplayName("a critical measure significantly worse fires once per start")
        void fires() {
            List<Fired> fired = run(rule, assessment("WATCH", List.of(resolution(true, -0.12, true)), List.of(),
                    EffectiveHealthProfile.ofPreset("support")), null);
            assertEquals(1, fired.size());
            assertEquals("trend:resolutionRate", fired.get(0).condition());
            assertEquals("critical measure worse: Resolution 41 % (−12 pp vs. the previous period)", fired.get(0).match().matched().get(0));
            assertTrue(run(rule, assessment("WATCH", List.of(resolution(true, -0.12, true)), List.of(), EffectiveHealthProfile.ofPreset("support")),
                    state("WATCH", List.of("trend:resolutionRate"))).isEmpty());
        }

        @Test
        @DisplayName("not critical, not significant, too small, or ignored: nothing")
        void quiet() {
            EffectiveHealthProfile support = EffectiveHealthProfile.ofPreset("support");
            assertTrue(run(rule, assessment("WATCH", List.of(resolution(false, -0.12, true)), List.of(), support), null).isEmpty());
            assertTrue(run(rule, assessment("WATCH", List.of(resolution(true, -0.12, false)), List.of(), support), null).isEmpty());
            assertTrue(run(rule, assessment("WATCH", List.of(resolution(true, -0.01, true)), List.of(), support), null).isEmpty());
            HealthProfile ignored = new HealthProfile("a", null, null, null, null, null,
                    List.of(new MeasureOverride("resolutionRate", null, "IGNORED", "pilot", "2026-12-01")), null, null, null);
            assertTrue(run(rule, assessment("WATCH", List.of(resolution(true, -0.12, true)), List.of(),
                    EffectiveHealthProfile.of(ignored, "support", TODAY)), null).isEmpty());
        }
    }

    @Nested
    @DisplayName("a pass")
    class Pass {

        @Test
        @DisplayName("evaluates enabled HEALTH rules only, fires through the engine with the condition, and stores the states")
        @SuppressWarnings("unchecked")
        void pass() {
            AlertRule health = rule(List.of(HealthTrigger.STATUS_CHANGE), null);
            AlertRule rating = new AlertRule("r2", "Rating", true, new AlertScope(false, List.of("a")), AlertSource.RATING,
                    new AlertCondition(0.4, null, null, null), List.of(), null, null, null, null, null, null);
            when(ruleStore.findEnabled()).thenReturn(List.of(health, rating));
            when(portfolio.assess(any(), any())).thenReturn(Map.of("a", assessment("NEEDS_ATTENTION")));
            when(stateStore.read(eq("r1"), any())).thenReturn(Map.of());

            List<Fired> fired = evaluator.evaluateRules();

            assertEquals(1, fired.size());
            verify(engine).fireHealth(eq(health), any(AlertMatch.class), eq("a"), eq("status:NEEDS_ATTENTION"),
                    eq(String.valueOf(TODAY.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())));
            ArgumentCaptor<Collection<HealthAlertState>> states = ArgumentCaptor.forClass(Collection.class);
            verify(stateStore).write(states.capture());
            assertEquals("NEEDS_ATTENTION", states.getValue().iterator().next().status());
            verify(stateStore, never()).read(eq("r2"), any());
        }

        @Test
        @DisplayName("an assessment on degraded reads is not acted on: no fire, the stored state stays; one rule's failure spares the others")
        void degradedAndIsolated() {
            AlertRule health = rule(List.of(HealthTrigger.STATUS_CHANGE), null);
            when(ruleStore.findEnabled()).thenReturn(List.of(health));
            Assessment good = assessment("NEEDS_ATTENTION");
            Assessment degraded = new Assessment(good.agent(), good.profile(), good.verdict(), good.measures(), good.keyMeasures(), good.sessions(),
                    good.sessionsDelta(), good.hint(), good.traffic(), good.rows(), false, false);
            when(portfolio.assess(any(), any())).thenReturn(Map.of("a", degraded));
            assertTrue(evaluator.evaluateRules().isEmpty());
            verify(stateStore, never()).read(any(), any());
            verify(stateStore, never()).write(any());

            AlertRule other = new AlertRule("r0", "Health", true, new AlertScope(false, List.of("a")), AlertSource.HEALTH,
                    AlertCondition.health(List.of(HealthTrigger.STATUS_CHANGE), null), List.of(), null, null, "admin", NOW, "admin", NOW);
            when(ruleStore.findEnabled()).thenReturn(List.of(other, health));
            when(portfolio.assess(any(), any())).thenReturn(Map.of("a", good));
            when(stateStore.read(eq("r0"), any())).thenThrow(new IllegalStateException("state store down"));
            when(stateStore.read(eq("r1"), any())).thenReturn(Map.of());
            assertEquals(1, evaluator.evaluateRules().size(), "r1 still runs");
        }

        @Test
        @DisplayName("alerts off, or no HEALTH rule: nothing is judged")
        void nothing() {
            when(settings.enabled()).thenReturn(false);
            assertTrue(evaluator.evaluateRules().isEmpty());
            verify(ruleStore, never()).findEnabled();
            when(settings.enabled()).thenReturn(true);
            when(ruleStore.findEnabled()).thenReturn(List.of());
            assertTrue(evaluator.evaluateRules().isEmpty());
            verify(portfolio, never()).assess(any(), any());
        }

        @Test
        @DisplayName("a fire that fails is not remembered: the status, the burn and the trend fire again on the next pass")
        void failedFireRetries() {
            when(engine.fireHealth(any(), any(), anyString(), anyString(), anyString())).thenThrow(new IllegalStateException("outbox down"));
            AlertRule all = rule(List.of(HealthTrigger.STATUS_CHANGE, HealthTrigger.BURN_RATE, HealthTrigger.CRITICAL_TREND), null);
            Measure worse = new Measure("agentFailureRate", "Agent-caused failures", "SCORED", true, "ratio", 0.08, 1000, null, 0.01, 0.07, true,
                    true, "RED", new Thresholds(0.01, 0.05, false), null, null);
            Assessment a = assessment("NEEDS_ATTENTION", List.of(worse), List.of(day(TODAY, 600, 60), day(TODAY.minusDays(1), 600, 60)),
                    EffectiveHealthProfile.ofPreset("support"));
            HealthAlertState before = state("HEALTHY", List.of());

            assertTrue(run(all, a, before).isEmpty(), "nothing was recorded");
            assertEquals("HEALTHY", lastState.status(), "the status the rule saw stays, so the change fires again");
            assertTrue(lastState.active().isEmpty(), "no condition counts as seen");

            reset(engine);
            List<Fired> retried = run(all, a, lastState);
            assertEquals(List.of("status:NEEDS_ATTENTION", "burn", "trend:agentFailureRate"), retried.stream().map(Fired::condition).toList());
            assertEquals("NEEDS_ATTENTION", lastState.status());
            assertEquals(List.of("burn", "trend:agentFailureRate"), lastState.active());
        }

        @Test
        @DisplayName("a pass interrupted after the event was recorded but before the state was written fires the same transition identity again")
        void interruptedPassKeepsTransitionIdentity() {
            AlertRule rule = rule(List.of(HealthTrigger.STATUS_CHANGE), null);
            HealthAlertState before = state("WATCH", List.of());
            run(rule, assessment("NEEDS_ATTENTION"), before);
            // the state was never written: the next pass reads the same stored state
            run(rule, assessment("NEEDS_ATTENTION"), before);
            String from = String.valueOf(before.evaluatedAt().toEpochMilli());
            verify(engine, times(2)).fireHealth(eq(rule), any(AlertMatch.class), eq("a"), eq("status:NEEDS_ATTENTION"), eq(from));
        }

        @Test
        @DisplayName("a first sighting is keyed by its evaluation day, never a constant: a re-enabled rule on a later day is a new transition")
        void firstSightIdentityIsNotConstant() {
            AlertRule rule = rule(List.of(HealthTrigger.STATUS_CHANGE), null);
            ArgumentCaptor<String> identity = ArgumentCaptor.forClass(String.class);
            run(rule, assessment("NEEDS_ATTENTION"), null);
            // the edge state expired: the rule sees the agent for the first time again, a
            // day later
            evaluator.evaluate(rule, assessment("NEEDS_ATTENTION"), null, TODAY.plusDays(3), NOW.plusSeconds(3 * 86400L), new ArrayList<>());
            verify(engine, times(2)).fireHealth(eq(rule), any(AlertMatch.class), eq("a"), eq("status:NEEDS_ATTENTION"), identity.capture());
            assertNotEquals("0", identity.getAllValues().get(0));
            assertNotEquals(identity.getAllValues().get(0), identity.getAllValues().get(1));
        }

        @Test
        @DisplayName("a stored state older than the retention window is first sight, even when no cleanup removed it")
        void staleStateIsFirstSight() {
            AlertRule rule = rule(List.of(HealthTrigger.STATUS_CHANGE), null);
            Instant old = NOW.minus(HealthAlertEvaluator.STATE_RETENTION).minusSeconds(60);
            HealthAlertState stale = new HealthAlertState("r1", "a", "NEEDS_ATTENTION", List.of("burn"), old);
            List<Fired> fired = run(rule, assessment("NEEDS_ATTENTION"), stale);
            assertEquals(1, fired.size(), "the stale status is not used: the agent counts as seen for the first time");
            String day = String.valueOf(TODAY.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli());
            verify(engine).fireHealth(eq(rule), any(AlertMatch.class), eq("a"), eq("status:NEEDS_ATTENTION"), eq(day));
            assertEquals(NOW, lastState.evaluatedAt());
        }

        @Test
        @DisplayName("a fire that failed after the insert keeps the transition identity: the retry recomputes the same one")
        void failedFireKeepsIdentity() {
            AlertRule rule = rule(List.of(HealthTrigger.STATUS_CHANGE), null);
            when(engine.fireHealth(any(), any(), anyString(), anyString(), anyString())).thenThrow(new IllegalStateException("enqueue failed"));
            HealthAlertState before = state("WATCH", List.of());
            run(rule, assessment("NEEDS_ATTENTION"), before);
            assertEquals(before.evaluatedAt(), lastState.evaluatedAt(), "an unrecorded alert leaves the starting point of the transition");
            HealthAlertState kept = lastState;
            run(rule, assessment("NEEDS_ATTENTION"), kept);
            String from = String.valueOf(before.evaluatedAt().toEpochMilli());
            verify(engine, times(2)).fireHealth(eq(rule), any(AlertMatch.class), eq("a"), eq("status:NEEDS_ATTENTION"), eq(from));

            // a first sighting too: the written state starts at the evaluation day, so the
            // retry is keyed alike
            reset(engine);
            when(engine.fireHealth(any(), any(), anyString(), anyString(), anyString())).thenThrow(new IllegalStateException("enqueue failed"));
            run(rule, assessment("NEEDS_ATTENTION"), null);
            run(rule, assessment("NEEDS_ATTENTION"), lastState);
            String day = String.valueOf(TODAY.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli());
            verify(engine, times(2)).fireHealth(eq(rule), any(AlertMatch.class), eq("a"), eq("status:NEEDS_ATTENTION"), eq(day));
        }

        @Test
        @DisplayName("without an alert engine nothing counts as fired")
        @SuppressWarnings("unchecked")
        void noEngine() {
            Instance<AlertEngine> none = mock(Instance.class);
            when(none.isResolvable()).thenReturn(false);
            evaluator = new HealthAlertEvaluator(ruleStore, none, settings, portfolio, stateStore, mock(IDocumentDescriptorStore.class), dirtyStore,
                    Clock.fixed(NOW, ZoneOffset.UTC));
            assertTrue(run(rule(List.of(HealthTrigger.STATUS_CHANGE), null), assessment("WATCH"), null).isEmpty());
            assertEquals(null, lastState.status());
        }

        @Test
        @DisplayName("an agent with a day of the windows still waiting for the rollup (or failed in it) is not judged; the lookup starts at the "
                + "baseline window")
        void halfFinishedRollup() {
            AlertRule health = rule(List.of(HealthTrigger.STATUS_CHANGE), null);
            when(ruleStore.findEnabled()).thenReturn(List.of(health));
            Instant passStarted = NOW.minusSeconds(30);
            // The baseline of the 7-day status window starts 13 days back: the lookup is
            // bounded there, so an older pending day cannot hide a newer one.
            LocalDate from = TODAY.minusDays(2L * HealthAlertEvaluator.STATUS_DAYS - 1);
            when(dirtyStore.earliestPendingFrom("a", from, passStarted)).thenReturn(Optional.of(TODAY.minusDays(3)));

            assertTrue(evaluator.evaluateRules(passStarted).isEmpty());
            verify(portfolio, never()).assess(any(), any());
            verify(stateStore, never()).write(any());

            // Nothing pending in the windows: judged.
            when(dirtyStore.earliestPendingFrom("a", from, passStarted)).thenReturn(Optional.empty());
            when(portfolio.assess(any(), any())).thenReturn(Map.of("a", assessment("WATCH")));
            when(stateStore.read(eq("r1"), any())).thenReturn(Map.of());
            assertEquals(1, evaluator.evaluateRules(passStarted).size());

            // A store that cannot answer holds it back too.
            when(dirtyStore.earliestPendingFrom("a", from, passStarted)).thenThrow(new IllegalStateException("down"));
            assertTrue(evaluator.evaluateRules(passStarted).isEmpty());
        }

        private HealthTurnAggregate timedDay(long apdexTMs) {
            List<Long> buckets = new ArrayList<>();
            for (int i = 0; i <= HealthTurnAggregator.DURATION_BOUNDS_MS.length; i++) {
                buckets.add(0L);
            }
            return new HealthTurnAggregate("a", 1, "api", TODAY, 10, 10, 10, 0, Map.of(), 0, 0, Map.of(), 0, 0.0, 0, 0, 10, 0, 0, 0, 0, 0, 0, 0, 0,
                    buckets, apdexTMs, 5, 5);
        }

        @Test
        @DisplayName("an agent whose rows were counted under another Apdex T than its profile's is not judged until they are recounted")
        void rowsCountedUnderTheOldThreshold() {
            AlertRule health = rule(List.of(HealthTrigger.STATUS_CHANGE), null);
            when(ruleStore.findEnabled()).thenReturn(List.of(health));
            when(stateStore.read(eq("r1"), any())).thenReturn(Map.of());
            HealthProfile twoSeconds = new HealthProfile("a", null, null, null, null, new Slo(null, 2000L, null), null, null, null, null);
            EffectiveHealthProfile profile = EffectiveHealthProfile.of(twoSeconds, "support", TODAY);

            // A uniform set counted under the previous T (4 s): the mixed-threshold
            // detection cannot see it, the profile comparison does.
            when(portfolio.assess(any(), any())).thenReturn(Map.of("a", assessment("WATCH", List.of(), List.of(timedDay(4000)), profile)));
            assertTrue(evaluator.evaluateRules().isEmpty());
            verify(stateStore, never()).write(any());

            // Recounted under the profile's T: judged.
            when(portfolio.assess(any(), any())).thenReturn(Map.of("a", assessment("WATCH", List.of(), List.of(timedDay(2000)), profile)));
            assertEquals(1, evaluator.evaluateRules().size());
        }

        @Test
        @DisplayName("a profile without its own T is compared with the default T")
        @SuppressWarnings("unchecked")
        void defaultThreshold() {
            AlertRule health = rule(List.of(HealthTrigger.STATUS_CHANGE), null);
            when(ruleStore.findEnabled()).thenReturn(List.of(health));
            when(stateStore.read(eq("r1"), any())).thenReturn(Map.of());
            HealthProfiles stored = mock(HealthProfiles.class);
            when(stored.apdexTMs("a")).thenReturn(4000L);
            Instance<HealthProfiles> profiles = mock(Instance.class);
            when(profiles.isResolvable()).thenReturn(true);
            when(profiles.get()).thenReturn(stored);
            evaluator.profiles = profiles;

            when(portfolio.assess(any(), any())).thenReturn(Map.of("a", assessment("WATCH", List.of(), List.of(timedDay(2000)),
                    EffectiveHealthProfile.ofPreset("support"))));
            assertTrue(evaluator.evaluateRules().isEmpty(), "rows still under a removed 2 s T wait for the recount");

            when(portfolio.assess(any(), any())).thenReturn(Map.of("a", assessment("WATCH", List.of(), List.of(timedDay(4000)),
                    EffectiveHealthProfile.ofPreset("support"))));
            assertEquals(1, evaluator.evaluateRules().size());
        }

        @Test
        @DisplayName("a failing store never escapes evaluate()")
        void neverThrows() {
            when(ruleStore.findEnabled()).thenThrow(new IllegalStateException("down"));
            evaluator.evaluate();
            verify(engine, never()).fireHealth(any(), any(), anyString(), anyString(), anyString());
        }
    }
}
