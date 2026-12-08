/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health;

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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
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
    @DisplayName("a failing self-heal leaves the watermark and does not stop the drain")
    void selfHealFailure() {
        when(dirty.selfHealWatermark()).thenThrow(new HealthStoreException("down", null));
        when(dirty.oldest(anyInt())).thenReturn(List.of());
        service.run();
        verify(dirty, never()).setSelfHealWatermark(any());
    }

    @Test
    @DisplayName("the backlog gauges read the shared queue, cluster-wide")
    void backlogGauges() {
        when(dirty.count()).thenReturn(3L);
        when(dirty.oldest(1)).thenReturn(List.of(new HealthDirtyDay("agent", TODAY, "t", NOW.minusSeconds(90))));
        assertEquals(3.0, registry.get("eddi.health.rollup.pending").gauge().value());
        assertEquals(90.0, registry.get("eddi.health.rollup.lag.seconds").gauge().value());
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
