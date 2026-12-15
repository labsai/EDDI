/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health;

import java.util.ArrayList;
import java.util.function.BiConsumer;
import java.util.TreeSet;
import java.util.HashSet;
import java.util.Set;
import java.util.Optional;
import java.util.OptionalInt;
import ai.labs.eddi.engine.health.model.HealthDirtyDay;
import ai.labs.eddi.engine.health.model.HealthTurn;
import ai.labs.eddi.engine.health.model.HealthTurnAggregate;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.inject.Instance;
import io.quarkus.runtime.Startup;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("HealthRollupService — dirty days recomputed from turn rows, cleared by token")
class HealthRollupServiceTest {

    private static final Instant NOW = Instant.parse("2026-11-10T12:00:00Z");
    private static final LocalDate TODAY = LocalDate.of(2026, 11, 10);

    private IHealthTurnStore turns;
    private IHealthDailyStore daily;
    private IHealthDirtyDayStore dirty;
    private SimpleMeterRegistry registry;
    private HealthRollupService service;

    @BeforeEach
    void setUp() {
        turns = mock(IHealthTurnStore.class);
        daily = mock(IHealthDailyStore.class);
        dirty = mock(IHealthDirtyDayStore.class);
        registry = new SimpleMeterRegistry();
        service = new HealthRollupService(turns, daily, dirty, HealthSettings.defaults(), new HealthMetrics(registry),
                Clock.fixed(NOW, ZoneOffset.UTC));
        doAnswer(inv -> {
            Consumer<HealthTurn> consumer = inv.getArgument(2);
            consumer.accept(HealthAttributionTest.turn(null, List.of(), 100L, false));
            consumer.accept(HealthAttributionTest.turn("TURN_ERROR", List.of(), 100L, false));
            return null;
        }).when(turns).forEachByAgentAndDay(eq("agent"), any(), any());
        when(daily.claimDay(any(), any())).thenReturn(1L);
        when(daily.replaceDay(any(), any(), anyLong(), any())).thenReturn(true);
    }

    @SuppressWarnings("unchecked")
    private List<HealthTurnAggregate> replaced(int times) {
        ArgumentCaptor<List<HealthTurnAggregate>> rows = ArgumentCaptor.forClass(List.class);
        verify(daily, times(times)).replaceDay(eq("agent"), eq(TODAY), anyLong(), rows.capture());
        return rows.getValue();
    }

    @Test
    @DisplayName("a dirty day is recomputed, its rows replaced, and the entry cleared with the token it was read with")
    void rollsUpAndClears() {
        HealthDirtyDay entry = new HealthDirtyDay("agent", TODAY, "t1", NOW.minusSeconds(60));
        when(dirty.oldest(anyInt())).thenReturn(List.of(entry), List.of());
        when(dirty.clear(entry)).thenReturn(true);

        HealthRollupService.Result result = service.run();

        assertEquals(1, result.days());
        assertEquals(1, result.rows());
        List<HealthTurnAggregate> rows = replaced(1);
        assertEquals(2, rows.get(0).turns());
        assertEquals(1, rows.get(0).agentFailedTurns());
        verify(dirty).clear(entry);
        assertEquals(1.0, registry.counter("eddi.health.rollup.days").count());
    }

    @Test
    @DisplayName("a day marked again during its rollup stays queued, dirty only since this rollup began")
    void remarkedDuringRollupRestartsDirtySince() {
        HealthDirtyDay entry = new HealthDirtyDay("agent", TODAY, "t1", NOW.minusSeconds(3600));
        when(dirty.oldest(anyInt())).thenReturn(List.of(entry), List.of());
        when(dirty.clear(entry)).thenReturn(false);

        HealthRollupService.Result result = service.run();

        assertEquals(1, result.days());
        verify(dirty).rolledUpFrom(entry, NOW);
    }

    @Test
    @DisplayName("a cleared day needs no dirtySince update")
    void clearedDayLeavesDirtySince() {
        HealthDirtyDay entry = new HealthDirtyDay("agent", TODAY, "t1", NOW.minusSeconds(60));
        when(dirty.oldest(anyInt())).thenReturn(List.of(entry), List.of());
        when(dirty.clear(entry)).thenReturn(true);

        service.run();

        verify(dirty, never()).rolledUpFrom(any(), any());
    }

    @Test
    @DisplayName("idempotent: rolling the same day twice writes the same rows")
    void idempotent() {
        assertEquals(OptionalInt.of(1), service.rollUp("agent", TODAY));
        assertEquals(OptionalInt.of(1), service.rollUp("agent", TODAY));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<HealthTurnAggregate>> rows = ArgumentCaptor.forClass(List.class);
        verify(daily, times(2)).replaceDay(eq("agent"), eq(TODAY), anyLong(), rows.capture());
        assertEquals(rows.getAllValues().get(0), rows.getAllValues().get(1));
    }

    @Test
    @DisplayName("a day older than the turn retention is dropped from the queue, never recomputed")
    void tooOld() {
        HealthDirtyDay old = new HealthDirtyDay("agent", TODAY.minusDays(200), "t", NOW);
        when(dirty.oldest(anyInt())).thenReturn(List.of(old), List.of());

        HealthRollupService.Result result = service.run();

        assertEquals(1, result.skipped());
        verify(dirty).clear(old);
        verify(daily, never()).replaceDay(any(), any(), anyLong(), any());
    }

    @Test
    @DisplayName("a failing day keeps its entry for the next pass and is counted; the pass does not spin on it")
    void failure() {
        HealthDirtyDay entry = new HealthDirtyDay("agent", TODAY, "t1", NOW.minusSeconds(600));
        when(dirty.oldest(anyInt())).thenReturn(List.of(entry));
        when(dirty.count()).thenReturn(1L);
        when(dirty.oldestDirtySince()).thenReturn(Optional.of(NOW.minusSeconds(600)));
        doThrow(new HealthStoreException("down", null)).when(daily).replaceDay(any(), any(), anyLong(), any());

        HealthRollupService.Result result = service.run();

        assertEquals(1, result.failed());
        assertEquals(1, result.pending());
        verify(dirty, never()).clear(any());
        verify(dirty).defer(eq(entry), any());
        assertEquals(1.0, registry.counter("eddi.health.rollup.failures").count());
        assertEquals(600.0, registry.get("eddi.health.rollup.lag.seconds").gauge().value());
    }

    @Test
    @DisplayName("a day failing again and again is deferred every pass and never dropped, even past the attempt cap")
    void poisonKept() {
        HealthDirtyDay poison = new HealthDirtyDay("agent", TODAY, "t1", NOW.minusSeconds(60));
        when(dirty.oldest(anyInt())).thenReturn(List.of(poison));
        doThrow(new HealthStoreException("bad day", null)).when(daily).replaceDay(any(), any(), anyLong(), any());
        when(dirty.defer(eq(poison), any())).thenReturn(2, HealthRollupService.MAX_ATTEMPTS, HealthRollupService.MAX_ATTEMPTS + 1);

        service.run();
        service.run();
        service.run();
        verify(dirty, never()).clear(any());
        verify(dirty, times(3)).defer(eq(poison), any());
    }

    @Test
    @DisplayName("a failing clear of a day past the retention is contained")
    void guardedClear() {
        HealthDirtyDay old = new HealthDirtyDay("agent", TODAY.minusDays(200), "t", NOW);
        when(dirty.oldest(anyInt())).thenReturn(List.of(old));
        when(dirty.clear(old)).thenThrow(new HealthStoreException("down", null));
        HealthRollupService.Result result = service.run();
        assertEquals(1, result.failed());
    }

    @Test
    @DisplayName("self-heal re-marks the days of rows written since the watermark, then moves the watermark")
    void selfHeal() {
        Instant watermark = NOW.minusSeconds(3600);
        when(dirty.selfHealWatermark()).thenReturn(Optional.of(watermark));
        when(dirty.oldest(anyInt())).thenReturn(List.of());
        doAnswer(inv -> {
            BiConsumer<String, LocalDate> consumer = inv.getArgument(3);
            consumer.accept("agent", TODAY);
            consumer.accept("agent", TODAY.minusDays(1));
            consumer.accept("other", TODAY);
            return null;
        }).when(turns).forEachAgentDayUpdatedSince(eq(watermark), any(), anyInt(), any());

        service.run();

        verify(dirty).mark(eq("agent"), eq(new TreeSet<>(Set.of(TODAY, TODAY.minusDays(1)))));
        verify(dirty).mark(eq("other"), eq(new TreeSet<>(Set.of(TODAY))));
        verify(dirty).setSelfHealWatermark(NOW.minus(HealthRollupService.SELF_HEAL_GRACE));
    }

    @Test
    @DisplayName("a pass that drains twice (before and after the self-heal) records one duration sample")
    void recordsOneDurationSamplePerPass() {
        when(dirty.selfHealWatermark()).thenReturn(Optional.of(NOW.minusSeconds(3600)));
        when(dirty.oldest(anyInt())).thenReturn(List.of());

        service.run();

        assertEquals(1, registry.get("eddi.health.rollup.duration").timer().count());
    }

    @Test
    @DisplayName("an overfull self-heal window is halved until it fits, and the watermark moves only past what was marked")
    void selfHealHalvesAnOverfullWindow() {
        Instant watermark = NOW.minusSeconds(3600);
        Instant end = NOW.minus(HealthRollupService.SELF_HEAL_GRACE);
        Instant half = watermark.plus(Duration.between(watermark, end).dividedBy(2));
        when(dirty.selfHealWatermark()).thenReturn(Optional.of(watermark));
        when(dirty.oldest(anyInt())).thenReturn(List.of());
        doAnswer(inv -> {
            BiConsumer<String, LocalDate> consumer = inv.getArgument(3);
            boolean full = end.equals(inv.getArgument(1));
            int pairs = full ? HealthRollupService.SELF_HEAL_MAX + 1 : 2;
            for (int i = 0; i < pairs; i++) {
                consumer.accept("agent-" + i, TODAY);
            }
            return null;
        }).when(turns).forEachAgentDayUpdatedSince(eq(watermark), any(), anyInt(), any());

        service.run();

        verify(dirty).mark(eq("agent-0"), any());
        verify(dirty).mark(eq("agent-1"), any());
        verify(dirty, never()).mark(eq("agent-2"), any());
        verify(dirty).setSelfHealWatermark(half);
        verify(dirty, never()).setSelfHealWatermark(end);
    }

    @Test
    @DisplayName("more pairs than one scan holds, all written at the same instant: every one is marked, and a second pass marks none again")
    void selfHealNeverSkipsPastATruncatedScan() {
        Instant watermark = NOW.minusSeconds(3600);
        Instant written = watermark; // every row at one instant: no window narrower than the tie
        int total = HealthRollupService.SELF_HEAL_MAX + 500;
        Instant[] stored = {watermark};
        when(dirty.selfHealWatermark()).thenAnswer(inv -> Optional.of(stored[0]));
        doAnswer(inv -> {
            stored[0] = inv.getArgument(0);
            return null;
        }).when(dirty).setSelfHealWatermark(any());
        when(dirty.oldest(anyInt())).thenReturn(List.of());
        doAnswer(inv -> {
            Instant since = inv.getArgument(0);
            Instant until = inv.getArgument(1);
            int limit = inv.getArgument(2);
            BiConsumer<String, LocalDate> consumer = inv.getArgument(3);
            if (!written.isBefore(since) && written.isBefore(until)) {
                for (int i = 0; i < Math.min(limit, total); i++) {
                    consumer.accept("agent-" + i, TODAY);
                }
            }
            return null;
        }).when(turns).forEachAgentDayUpdatedSince(any(), any(), anyInt(), any());
        Set<String> marked = new HashSet<>();
        int[] marks = {0};
        doAnswer(inv -> {
            marked.add(inv.getArgument(0));
            marks[0]++;
            return null;
        }).when(dirty).mark(any(), any());

        service.run();
        assertEquals(total, marked.size(), "every agent day of the window is marked, none skipped");
        assertEquals(total, marks[0], "each pair marked once");
        Instant afterFirst = stored[0];
        assertTrue(afterFirst.isAfter(written), "the watermark passed the rows it marked");

        service.run();
        assertEquals(total, marks[0], "the second pass marks nothing again");
    }

    @Test
    @DisplayName("a slow self-heal cannot take the drain's reserve: the drain runs first, and the self-heal after it while the bound has "
            + "not passed")
    void slowSelfHealKeepsTheDrainReserve() {
        MovingClock clock = new MovingClock(NOW);
        HealthRollupService shortPass = new HealthRollupService(turns, daily, dirty, HealthSettings.defaults(), new HealthMetrics(registry), clock);
        // Bound: 8 s less a quarter = 6 s after the start; the evaluation takes its
        // half (3 s), and a self-heal of 4 s would have run the drain's start past it.
        shortPass.fireTimeout(Duration.ofSeconds(8));
        HealthOutcomeEvaluator evaluator = mock(HealthOutcomeEvaluator.class);
        when(evaluator.run(any())).thenAnswer(inv -> {
            clock.advance(Duration.ofSeconds(3));
            return new HealthOutcomeEvaluator.Result(1, 1, 0);
        });
        shortPass.outcomeEvaluator = evaluatorInstance(evaluator);
        when(dirty.selfHealWatermark()).thenAnswer(inv -> {
            clock.advance(Duration.ofSeconds(4));
            return Optional.of(NOW);
        });
        HealthDirtyDay entry = new HealthDirtyDay("agent", TODAY, "t1", NOW.minusSeconds(60));
        when(dirty.oldest(anyInt())).thenReturn(List.of(entry), List.of());
        when(dirty.clear(entry)).thenReturn(true);
        try {
            HealthRollupService.Result result = shortPass.run();

            assertEquals(1, result.days(), "the drain rolled the dirty day");
            InOrder order = inOrder(dirty);
            order.verify(dirty).clear(entry);
            order.verify(dirty).selfHealWatermark();
        } finally {
            shortPass.stop();
        }
    }

    @Test
    @DisplayName("a dirty-day queue that stays busy still leaves the self-heal its slice before the bound, every pass")
    void busyQueueStillSelfHeals() {
        MovingClock clock = new MovingClock(NOW);
        HealthRollupService shortPass = new HealthRollupService(turns, daily, dirty, HealthSettings.defaults(), new HealthMetrics(registry), clock);
        shortPass.fireTimeout(Duration.ofSeconds(8));
        AtomicInteger n = new AtomicInteger();
        // Always a fresh day at the head of the queue, and each takes half a second.
        when(dirty.oldest(anyInt())).thenAnswer(inv -> List.of(new HealthDirtyDay("agent", TODAY.minusDays(n.incrementAndGet() % 30), "t",
                NOW)));
        when(dirty.clear(any())).thenAnswer(inv -> {
            clock.advance(Duration.ofMillis(500));
            return true;
        });
        when(dirty.selfHealWatermark()).thenReturn(Optional.of(NOW));

        shortPass.run();

        verify(dirty).selfHealWatermark();
        assertTrue(HealthRollupService.selfHealSlice(NOW, HealthRollupService.passBound(NOW, Duration.ofSeconds(8))).compareTo(Duration.ZERO) > 0);
    }

    @Test
    @DisplayName("a pass interrupted while it waits for the outcome evaluation fails (the fire is recorded FAILED) and keeps the interrupt")
    void interruptedPassFails() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        HealthOutcomeEvaluator evaluator = mock(HealthOutcomeEvaluator.class);
        when(evaluator.run(any())).thenAnswer(inv -> {
            release.await(10, TimeUnit.SECONDS);
            return new HealthOutcomeEvaluator.Result(0, 0, 0);
        });
        service.outcomeEvaluator = evaluatorInstance(evaluator);
        try {
            Thread.currentThread().interrupt();
            assertThrows(IllegalStateException.class, () -> service.run());
            assertTrue(Thread.interrupted(), "the interrupt flag is kept (and cleared here)");
        } finally {
            release.countDown();
            service.stop();
        }
    }

    @Test
    @DisplayName("a drain that reaches the pass's bound leaves the self-heal to the next pass")
    void selfHealWaitsWhenTheDrainUsedThePass() {
        MovingClock clock = new MovingClock(NOW);
        HealthRollupService shortPass = new HealthRollupService(turns, daily, dirty, HealthSettings.defaults(), new HealthMetrics(registry), clock);
        shortPass.fireTimeout(Duration.ofSeconds(8));
        HealthDirtyDay entry = new HealthDirtyDay("agent", TODAY, "t1", NOW.minusSeconds(60));
        when(dirty.oldest(anyInt())).thenReturn(List.of(entry), List.of());
        when(dirty.clear(entry)).thenAnswer(inv -> {
            clock.advance(Duration.ofSeconds(7));
            return true;
        });

        assertEquals(1, shortPass.run().days());
        verify(dirty, never()).selfHealWatermark();
    }

    @Test
    @DisplayName("a failing self-heal leaves the watermark and does not stop the drain")
    void selfHealFailure() {
        when(dirty.selfHealWatermark()).thenThrow(new HealthStoreException("down", null));
        when(dirty.oldest(anyInt())).thenReturn(List.of());
        service.run();
        verify(dirty, never()).setSelfHealWatermark(any());
    }

    @Test
    @DisplayName("the backlog gauges read the shared queue, cluster-wide; the lag counts from when the day first became dirty")
    void backlogGauges() {
        when(dirty.count()).thenReturn(3L);
        // Re-marked (or deferred) a moment ago, but dirty for an hour: the lag is the
        // hour.
        when(dirty.oldest(1)).thenReturn(List.of(new HealthDirtyDay("agent", TODAY, "t", NOW.minusSeconds(5))));
        when(dirty.oldestDirtySince()).thenReturn(Optional.of(NOW.minusSeconds(3600)));
        assertEquals(3.0, registry.get("eddi.health.rollup.pending").gauge().value());
        assertEquals(3600.0, registry.get("eddi.health.rollup.lag.seconds").gauge().value());
    }

    @Test
    @DisplayName("the bean is created at startup, so every node registers the backlog gauges, not only one that ran a pass")
    void createdAtStartup() {
        assertTrue(HealthRollupService.class.isAnnotationPresent(Startup.class));
    }

    /** A clock a test moves forward. */
    private static final class MovingClock extends Clock {
        private volatile Instant now;

        MovingClock(Instant now) {
            this.now = now;
        }

        void advance(Duration by) {
            now = now.plus(by);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("an outcome evaluation that overran the whole pass budget does not starve the drain: the dirty days are still rolled")
    void drainKeepsItsBudget() {
        MovingClock clock = new MovingClock(NOW);
        HealthRollupService slow = new HealthRollupService(turns, daily, dirty, HealthSettings.defaults(), new HealthMetrics(registry), clock);
        HealthOutcomeEvaluator evaluator = mock(HealthOutcomeEvaluator.class);
        // One store call that blocked past the 45 s outcome budget and the 90 s pass
        // budget.
        when(evaluator.run(any())).thenAnswer(inv -> {
            clock.advance(Duration.ofSeconds(100));
            return new HealthOutcomeEvaluator.Result(1, 1, 0);
        });
        Instance<HealthOutcomeEvaluator> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(true);
        when(instance.get()).thenReturn(evaluator);
        slow.outcomeEvaluator = instance;
        HealthDirtyDay entry = new HealthDirtyDay("agent", TODAY, "t1", NOW.minusSeconds(60));
        when(dirty.oldest(anyInt())).thenReturn(List.of(entry), List.of());
        when(dirty.clear(entry)).thenReturn(true);

        HealthRollupService.Result result = slow.run();

        verify(evaluator).run(NOW.plus(HealthRollupService.OUTCOME_BUDGET));
        // Whether the pass still waited for the evaluation is a race with its own
        // thread; what must hold is that the dirty day was rolled up.
        assertEquals(1, result.days());
        verify(dirty).clear(entry);
    }

    @Test
    @DisplayName("the drain stops at the pass budget, or after its reserved slice when it started late")
    void drainDeadline() {
        Duration reserved = HealthRollupService.DRAIN_MIN_BUDGET;
        assertEquals(Duration.ofSeconds(45), reserved);
        // On time: the pass budget.
        assertEquals(NOW.plus(HealthRollupService.TIME_BUDGET), HealthRollupService.drainDeadline(NOW, NOW.plusSeconds(10)));
        // Started late: its reserved slice from then.
        assertEquals(NOW.plusSeconds(100).plus(reserved), HealthRollupService.drainDeadline(NOW, NOW.plusSeconds(100)));
    }

    @SuppressWarnings("unchecked")
    private static Instance<HealthOutcomeEvaluator> evaluatorInstance(HealthOutcomeEvaluator evaluator) {
        Instance<HealthOutcomeEvaluator> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(true);
        when(instance.get()).thenReturn(evaluator);
        return instance;
    }

    @Test
    @DisplayName("an outcome evaluation blocked past its deadline is not waited for: the drain runs with its budget, and no second "
            + "evaluation starts while it is still running")
    void blockedEvaluationIsNotWaitedFor() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        HealthOutcomeEvaluator evaluator = mock(HealthOutcomeEvaluator.class);
        AtomicInteger calls = new AtomicInteger();
        when(evaluator.run(any())).thenAnswer(inv -> {
            if (calls.incrementAndGet() == 1) {
                entered.countDown();
                // A store call that blocks far beyond the budget.
                release.await(10, TimeUnit.SECONDS);
            }
            return new HealthOutcomeEvaluator.Result(1, 1, 0);
        });
        service.outcomeEvaluator = evaluatorInstance(evaluator);
        service.outcomeBudget = Duration.ofMillis(200);
        service.outcomeWaitSlack = Duration.ofMillis(100);
        HealthDirtyDay entry = new HealthDirtyDay("agent", TODAY, "t1", NOW.minusSeconds(60));
        // The day is queued until cleared, and queued again before the second pass.
        AtomicBoolean queued = new AtomicBoolean(true);
        when(dirty.oldest(anyInt())).thenAnswer(inv -> queued.get() ? List.of(entry) : List.of());
        when(dirty.clear(entry)).thenAnswer(inv -> {
            queued.set(false);
            return true;
        });
        try {
            long begun = System.nanoTime();
            HealthRollupService.Result first = service.run();
            assertTrue(entered.await(5, TimeUnit.SECONDS), "the evaluation ran");
            assertTrue(Duration.ofNanos(System.nanoTime() - begun).compareTo(Duration.ofSeconds(5)) < 0, "the pass did not wait for it");
            assertEquals(1, first.days(), "the drain still rolled the dirty day");
            assertEquals(0, first.sessions());
            verify(evaluator).run(NOW.plusMillis(200));

            queued.set(true);
            HealthRollupService.Result second = service.run();
            assertEquals(1, second.days(), "the next pass drains too");
            verify(evaluator, times(1)).run(any());

            release.countDown();
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (calls.get() < 2 && System.nanoTime() < until) {
                service.run();
            }
            assertEquals(2, calls.get(), "once it has returned, the next pass evaluates again");
        } finally {
            release.countDown();
            service.stop();
        }
    }

    @Test
    @DisplayName("a failing outcome evaluation counts no sessions and the drain still runs")
    void failingEvaluation() {
        HealthOutcomeEvaluator evaluator = mock(HealthOutcomeEvaluator.class);
        when(evaluator.run(any())).thenThrow(new IllegalStateException("boom"));
        service.outcomeEvaluator = evaluatorInstance(evaluator);
        HealthDirtyDay entry = new HealthDirtyDay("agent", TODAY, "t1", NOW.minusSeconds(60));
        when(dirty.oldest(anyInt())).thenReturn(List.of(entry), List.of());
        when(dirty.clear(entry)).thenReturn(true);
        try {
            HealthRollupService.Result result = service.run();
            assertEquals(0, result.sessions());
            assertEquals(1, result.days());
        } finally {
            service.stop();
        }
    }

    @Test
    @DisplayName("the pass never runs past eddi.schedule.fire-timeout less its margin; a short timeout halves the evaluation's share")
    void passStaysWithinTheFireTimeout() {
        Instant bound = HealthRollupService.passBound(NOW, Duration.ofMinutes(5));
        assertEquals(NOW.plus(Duration.ofMinutes(5)).minus(HealthRollupService.FIRE_TIMEOUT_MARGIN), bound);
        // The default: the evaluation keeps its 45 s, the drain its reserved 45 s.
        assertEquals(NOW.plus(HealthRollupService.OUTCOME_BUDGET),
                HealthRollupService.outcomeDeadline(NOW, bound, HealthRollupService.OUTCOME_BUDGET));
        assertEquals(NOW.plusSeconds(55).plus(HealthRollupService.DRAIN_MIN_BUDGET), HealthRollupService.drainDeadline(NOW,
                NOW.plusSeconds(55), HealthRollupService.OUTCOME_BUDGET, HealthRollupService.DRAIN_MIN_BUDGET, bound));
        // A drain that starts late is cut at the bound, never past it.
        assertEquals(bound, HealthRollupService.drainDeadline(NOW, NOW.plusSeconds(260), HealthRollupService.OUTCOME_BUDGET,
                HealthRollupService.DRAIN_MIN_BUDGET, bound));
        for (int seconds : new int[]{1, 20, 60, 100, 300, 600}) {
            Duration timeout = Duration.ofSeconds(seconds);
            Instant passBound = HealthRollupService.passBound(NOW, timeout);
            assertTrue(passBound.isAfter(NOW) && passBound.isBefore(NOW.plus(timeout)), "bound for " + timeout);
            Instant outcome = HealthRollupService.outcomeDeadline(NOW, passBound, HealthRollupService.OUTCOME_BUDGET);
            assertTrue(!outcome.isAfter(NOW.plus(Duration.between(NOW, passBound).dividedBy(2))), "the drain keeps half for " + timeout);
            assertTrue(!HealthRollupService.drainDeadline(NOW, outcome, HealthRollupService.OUTCOME_BUDGET, HealthRollupService.DRAIN_MIN_BUDGET,
                    passBound).isAfter(passBound));
            // The wait for the evaluation leaves the drain its reserve before the bound:
            // 45 s, or half of the pass when the pass is shorter than 90 s.
            Duration half = Duration.between(NOW, passBound).dividedBy(2);
            Duration reserve = HealthRollupService.DRAIN_MIN_BUDGET.compareTo(half) < 0 ? HealthRollupService.DRAIN_MIN_BUDGET : half;
            Instant wait = HealthRollupService.outcomeWaitUntil(NOW, outcome, passBound, HealthRollupService.OUTCOME_WAIT_SLACK,
                    HealthRollupService.DRAIN_MIN_BUDGET);
            assertTrue(!wait.isAfter(passBound.minus(reserve)), "the drain keeps its reserve for " + timeout);
            assertTrue(!wait.isBefore(outcome), "the evaluation is waited for until its deadline for " + timeout);
        }
        // The default: the full slack fits.
        assertEquals(NOW.plus(HealthRollupService.OUTCOME_BUDGET).plus(HealthRollupService.OUTCOME_WAIT_SLACK),
                HealthRollupService.outcomeWaitUntil(NOW, NOW.plus(HealthRollupService.OUTCOME_BUDGET), bound, HealthRollupService.OUTCOME_WAIT_SLACK,
                        HealthRollupService.DRAIN_MIN_BUDGET));
        // A one-minute timeout: the wait ends at the evaluation's deadline, half of the
        // pass, without the slack.
        assertEquals(NOW.plusMillis(22_500), HealthRollupService.outcomeWaitUntil(NOW, NOW.plusMillis(22_500), NOW.plusSeconds(45),
                HealthRollupService.OUTCOME_WAIT_SLACK, HealthRollupService.DRAIN_MIN_BUDGET));
        // A one-minute timeout: the bound is 45 s, the evaluation gets 22.5 s of it.
        assertEquals(NOW.plusSeconds(45), HealthRollupService.passBound(NOW, Duration.ofMinutes(1)));
        assertEquals(NOW.plusMillis(22_500),
                HealthRollupService.outcomeDeadline(NOW, NOW.plusSeconds(45), HealthRollupService.OUTCOME_BUDGET));
    }

    @Test
    @DisplayName("under a short fire timeout a blocked outcome evaluation still leaves the drain its reserve: the dirty day is rolled up "
            + "before the pass's bound")
    void shortFireTimeoutKeepsTheDrain() throws Exception {
        // A clock that follows real time from NOW: the pass waits for the evaluation in
        // real time, and the drain reads the time it left.
        Clock clock = Clock.offset(Clock.systemUTC(), Duration.between(Instant.now(), NOW));
        HealthRollupService shortPass = new HealthRollupService(turns, daily, dirty, HealthSettings.defaults(), new HealthMetrics(registry), clock);
        // Bound: 8 s less a quarter = 6 s after the start; the evaluation's deadline is
        // half of that, and the wait ends there, leaving the drain 3 s. Before the fix
        // the wait ran to the bound (deadline + 5 s slack is past it) and the drain
        // never started.
        shortPass.fireTimeout(Duration.ofSeconds(8));
        CountDownLatch release = new CountDownLatch(1);
        HealthOutcomeEvaluator evaluator = mock(HealthOutcomeEvaluator.class);
        when(evaluator.run(any())).thenAnswer(inv -> {
            // A store call that blocks far beyond the pass.
            release.await(10, TimeUnit.SECONDS);
            return new HealthOutcomeEvaluator.Result(1, 1, 0);
        });
        shortPass.outcomeEvaluator = evaluatorInstance(evaluator);
        HealthDirtyDay entry = new HealthDirtyDay("agent", TODAY, "t1", NOW.minusSeconds(60));
        when(dirty.oldest(anyInt())).thenReturn(List.of(entry), List.of());
        List<Instant> clearedAt = new ArrayList<>();
        when(dirty.clear(entry)).thenAnswer(inv -> {
            clearedAt.add(clock.instant());
            return true;
        });
        try {
            Instant started = clock.instant();
            HealthRollupService.Result result = shortPass.run();
            Instant bound = HealthRollupService.passBound(started, Duration.ofSeconds(8));
            assertEquals(1, result.days(), "the drain rolled the dirty day");
            assertEquals(0, result.sessions(), "the blocked evaluation was not waited for");
            assertEquals(1, clearedAt.size());
            assertTrue(clearedAt.get(0).isBefore(bound), "rolled up before the bound " + bound + ": " + clearedAt.get(0));
        } finally {
            release.countDown();
            shortPass.stop();
        }
    }

    @Test
    @DisplayName("run() hands the evaluation the fire timeout's share, and a nonsense fire timeout falls back to the default")
    void runUsesTheFireTimeout() {
        HealthOutcomeEvaluator evaluator = mock(HealthOutcomeEvaluator.class);
        when(evaluator.run(any())).thenReturn(new HealthOutcomeEvaluator.Result(0, 0, 0));
        service.outcomeEvaluator = evaluatorInstance(evaluator);
        when(dirty.oldest(anyInt())).thenReturn(List.of());
        try {
            service.fireTimeout(Duration.ofMinutes(1));
            service.run();
            verify(evaluator).run(NOW.plusMillis(22_500));

            service.fireTimeout(Duration.ZERO);
            service.run();
            verify(evaluator).run(NOW.plus(HealthRollupService.OUTCOME_BUDGET));
        } finally {
            service.stop();
        }
    }

    @Test
    @DisplayName("a rollup superseded by a newer claim of its day neither clears nor defers the entry")
    void supersededKeepsEntry() {
        HealthDirtyDay entry = new HealthDirtyDay("agent", TODAY, "t1", NOW.minusSeconds(60));
        when(dirty.oldest(anyInt())).thenReturn(List.of(entry), List.of());
        when(daily.replaceDay(any(), any(), anyLong(), any())).thenReturn(false);

        HealthRollupService.Result result = service.run();

        assertEquals(1, result.superseded());
        assertEquals(0, result.days());
        assertEquals(0, result.failed());
        verify(dirty, never()).clear(any());
        verify(dirty, never()).defer(any(), any());
    }

    @Test
    @DisplayName("a rollup that stalls while another node rolls the same day up cannot overwrite the newer rows")
    void stalledRollupFenced() {
        FencedDailyStore fenced = new FencedDailyStore();
        HealthRollupService fencedService = new HealthRollupService(turns, fenced, dirty, HealthSettings.defaults(), new HealthMetrics(registry),
                Clock.fixed(NOW, ZoneOffset.UTC));
        int[] reads = {0};
        doAnswer(inv -> {
            Consumer<HealthTurn> consumer = inv.getArgument(2);
            if (reads[0]++ == 0) {
                // Rollup A has read one turn row and stalls; meanwhile a second turn is
                // written and rollup B (another node, after A's lease ran out) recomputes
                // the day from both and clears the entry.
                consumer.accept(HealthAttributionTest.turn(null, List.of(), 100L, false));
                assertEquals(OptionalInt.of(1), fencedService.rollUp("agent", TODAY));
                return null;
            }
            consumer.accept(HealthAttributionTest.turn(null, List.of(), 100L, false));
            consumer.accept(HealthAttributionTest.turn(null, List.of(), 100L, false));
            return null;
        }).when(turns).forEachByAgentAndDay(eq("agent"), any(), any());
        HealthDirtyDay entry = new HealthDirtyDay("agent", TODAY, "t1", NOW.minusSeconds(60));
        when(dirty.oldest(anyInt())).thenReturn(List.of(entry), List.of());

        HealthRollupService.Result result = fencedService.run();

        assertEquals(1, result.superseded());
        assertEquals(2, fenced.rows.get(TODAY).get(0).turns(), "B's newer count stands");
        verify(dirty, never()).clear(any());
    }

    @Test
    @DisplayName("a day whose turn rows expire while they are read keeps its daily rows; the entry is cleared as too old")
    void expiresDuringRead() {
        Instant[] now = {NOW};
        Clock moving = new Clock() {
            @Override
            public ZoneOffset getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now[0];
            }
        };
        HealthRollupService movingService = new HealthRollupService(turns, daily, dirty, HealthSettings.defaults(), new HealthMetrics(registry),
                moving);
        // The oldest day the turn retention keeps when the pass starts.
        LocalDate oldest = TODAY.minusDays(HealthSettings.defaults().factsRetentionDays());
        doAnswer(inv -> {
            // UTC midnight passes and the retention sweep deletes the day's rows while
            // they are read: this read sees none.
            now[0] = NOW.plus(Duration.ofDays(1));
            return null;
        }).when(turns).forEachByAgentAndDay(eq("agent"), eq(oldest), any());
        HealthDirtyDay entry = new HealthDirtyDay("agent", oldest, "t1", NOW.minusSeconds(60));
        when(dirty.oldest(anyInt())).thenReturn(List.of(entry), List.of());

        HealthRollupService.Result result = movingService.run();

        verify(daily, never()).replaceDay(any(), any(), anyLong(), any());
        assertEquals(1, result.skipped());
        assertEquals(0, result.superseded());
        verify(dirty).clear(entry);
    }

    /**
     * The fence of the real stores, in memory: the latest claim alone may write.
     */
    static final class FencedDailyStore implements IHealthDailyStore {
        final Map<LocalDate, Long> claims = new HashMap<>();
        final Map<LocalDate, List<HealthTurnAggregate>> rows = new HashMap<>();

        @Override
        public long claimDay(String agentId, LocalDate day) {
            return claims.merge(day, 1L, Long::sum);
        }

        @Override
        public boolean replaceDay(String agentId, LocalDate day, long generation, List<HealthTurnAggregate> result) {
            if (claims.getOrDefault(day, 0L) != generation) {
                return false;
            }
            rows.put(day, List.copyOf(result));
            return true;
        }

        @Override
        public List<HealthTurnAggregate> find(String agentId, LocalDate from, LocalDate to) {
            return List.of();
        }

        @Override
        public List<HealthTurnAggregate> findForAgents(Collection<String> agentIds, LocalDate from, LocalDate to) {
            return List.of();
        }

        @Override
        public Map<Integer, LocalDate> firstDayByVersion(String agentId, Collection<String> origins) {
            return Map.of();
        }

        @Override
        public long deleteOlderThan(LocalDate day) {
            return 0;
        }
    }

    @Test
    @DisplayName("an empty queue is an empty result")
    void empty() {
        when(dirty.oldest(anyInt())).thenReturn(List.of());
        assertEquals(new HealthRollupService.Result(0, 0, 0, 0, 0, 0), service.run());
    }
}
