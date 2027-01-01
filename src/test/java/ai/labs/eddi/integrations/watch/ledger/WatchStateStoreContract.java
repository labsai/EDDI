/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.watch.ledger;

import ai.labs.eddi.integrations.watch.ledger.IWatchStateStore.CostKind;
import ai.labs.eddi.integrations.watch.ledger.IWatchStateStore.DailyUsage;
import ai.labs.eddi.integrations.watch.ledger.IWatchStateStore.SourceState;
import ai.labs.eddi.integrations.watch.ledger.IWatchStateStore.TrackedCost;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The behaviour every {@link IWatchStateStore} shares. */
interface WatchStateStoreContract {

    LocalDate DAY = LocalDate.of(2026, 12, 28);
    Instant NOW = Instant.parse("2026-12-28T10:00:00.123456789Z");

    IWatchStateStore store();

    /** A second instance on the same data (another node). */
    IWatchStateStore otherStore() throws Exception;

    void clear() throws Exception;

    @BeforeEach
    default void reset() throws Exception {
        clear();
    }

    @Test
    @DisplayName("a source row is written whole, read back to the millisecond, and overwritten")
    default void sourceRoundTrip() {
        assertTrue(store().readSource("int-1", "a").isEmpty());
        SourceState full = new SourceState("int-1", "b", "https://example.org/feed", "\"etag\"", "Mon, 28 Dec 2026 09:00:00 GMT", NOW, NOW, NOW,
                3, NOW.plusSeconds(60), "http 500", true, NOW, "reserved", true);
        store().saveSource(full);
        store().saveSource(SourceState.initial("int-1", "a", "https://example.org/a"));
        store().saveSource(SourceState.initial("int-2", "a", "https://example.org/a"));

        SourceState read = store().readSource("int-1", "b").orElseThrow();
        assertEquals(full, read);
        assertEquals(NOW.truncatedTo(ChronoUnit.MILLIS), read.lastListedAt());
        assertEquals(List.of("a", "b"), store().listSources("int-1").stream().map(SourceState::sourceId).toList());

        SourceState cleared = SourceState.initial("int-1", "b", "https://example.org/moved");
        store().saveSource(cleared);
        assertEquals(cleared, store().readSource("int-1", "b").orElseThrow());
    }

    @Test
    @DisplayName("deliveries reset when the day changes, and an older day changes nothing")
    default void dayRollOver() {
        assertTrue(store().readUsage("int-1").isEmpty());
        assertTrue(store().tryReserveDelivery("int-1", DAY, 10));
        assertEquals(new DailyUsage(DAY, 1), store().readUsage("int-1").orElseThrow());

        LocalDate next = DAY.plusDays(1);
        assertTrue(store().tryReserveDelivery("int-1", next, 10));
        assertEquals(new DailyUsage(next, 1), store().readUsage("int-1").orElseThrow());

        // A node whose clock lags leaves today alone.
        store().releaseDelivery("int-1", DAY);
        assertFalse(store().tryReserveDelivery("int-1", DAY, 10));
        assertEquals(new DailyUsage(next, 1), store().readUsage("int-1").orElseThrow());
    }

    @Test
    @DisplayName("a cost is booked once, as the difference, to the day it is noticed on")
    default void costsAreBookedOnce() {
        store().trackCost("int-1", "conv", CostKind.AGENT, NOW);
        store().trackCost("int-1", "talk", CostKind.GROUP, NOW);
        assertTrue(store().bookCost("int-1", "conv", 0.0, 0.3, DAY));
        assertFalse(store().bookCost("int-1", "conv", 0.0, 0.3, DAY), "somebody else counted it already");
        store().trackCost("int-1", "conv", CostKind.AGENT, NOW.plusSeconds(60));
        assertTrue(store().bookCost("int-1", "talk", 0.0, 1.0, DAY));
        assertEquals(1.3, store().spentOn("int-1", DAY), 1e-9);
        assertEquals(0.3, store().readCost("int-1", "conv").orElseThrow().countedUsd(), 1e-9);
        assertEquals(CostKind.GROUP, store().readCost("int-1", "talk").orElseThrow().kind());

        LocalDate next = DAY.plusDays(1);
        assertTrue(store().bookCost("int-1", "conv", 0.3, 0.8, next));
        assertEquals(0.5, store().spentOn("int-1", next), 1e-9);
        assertEquals(1.0, store().spentOn("int-1", DAY), 1e-9);
        // A lagging clock cannot move a row back to an earlier day.
        assertTrue(store().bookCost("int-1", "conv", 0.8, 0.9, DAY));
        assertEquals(0.6, store().spentOn("int-1", next), 1e-9);
        assertFalse(store().bookCost("int-1", "missing", 0.0, 1.0, DAY));
        assertEquals(0.0, store().spentOn("int-2", DAY), 1e-9);
    }

    @Test
    @DisplayName("open rows come never-read first; closed rows go once they hold nothing of today")
    default void openAndClosedCosts() {
        store().trackCost("int-1", "a", CostKind.AGENT, NOW);
        store().trackCost("int-1", "b", CostKind.AGENT, NOW);
        store().trackCost("int-1", "c", CostKind.AGENT, NOW);
        store().markCostChecked("int-1", "a", NOW.plusSeconds(20), false);
        store().markCostChecked("int-1", "b", NOW.plusSeconds(10), false);
        assertEquals(List.of("c", "b", "a"), store().openCosts("int-1", 10).stream().map(TrackedCost::refId).toList());
        assertEquals(List.of("c"), store().openCosts("int-1", 1).stream().map(TrackedCost::refId).toList());

        store().bookCost("int-1", "a", 0.0, 1.0, DAY);
        store().markCostChecked("int-1", "a", NOW, true);
        store().markCostChecked("int-1", "b", NOW, true);
        store().deleteClosedCosts("int-1", DAY);
        assertTrue(store().readCost("int-1", "a").isPresent(), "today's spend still needs it");
        assertTrue(store().readCost("int-1", "b").isEmpty());
        store().deleteClosedCosts("int-1", DAY.plusDays(1));
        assertTrue(store().readCost("int-1", "a").isEmpty());

        store().purgeCosts(NOW.minusSeconds(1), DAY);
        assertTrue(store().readCost("int-1", "c").isPresent());
        store().purgeCosts(NOW.plusSeconds(1), DAY);
        assertTrue(store().readCost("int-1", "c").isEmpty());

        store().trackCost("int-1", "d", CostKind.AGENT, NOW);
        store().bookCost("int-1", "d", 0.0, 2.0, DAY);
        store().purgeCosts(NOW.plusSeconds(1), DAY);
        assertTrue(store().readCost("int-1", "d").isPresent(), "today's spend still needs it");
        store().purgeCosts(NOW.plusSeconds(1), DAY.plusDays(1));
        assertTrue(store().readCost("int-1", "d").isEmpty());
    }

    @Test
    @DisplayName("the daily cap is granted exactly, a slot given back is granted again, and the count never goes negative")
    default void deliveryCap() {
        assertFalse(store().tryReserveDelivery("int-1", DAY, 0));
        assertTrue(store().tryReserveDelivery("int-1", DAY, 2));
        assertTrue(store().tryReserveDelivery("int-1", DAY, 2));
        assertFalse(store().tryReserveDelivery("int-1", DAY, 2));
        store().releaseDelivery("int-1", DAY);
        assertTrue(store().tryReserveDelivery("int-1", DAY, 2));
        assertTrue(store().tryReserveDelivery("int-2", DAY, 1), "the cap is per integration");

        store().releaseDelivery("int-1", DAY);
        store().releaseDelivery("int-1", DAY);
        store().releaseDelivery("int-1", DAY);
        assertEquals(0, store().readUsage("int-1").orElseThrow().deliveries());
    }

    @Test
    @DisplayName("two nodes at once never exceed the cap and book a cost once")
    default void concurrentUsage() throws Exception {
        IWatchStateStore first = store();
        IWatchStateStore second = otherStore();
        first.trackCost("int-race", "conv", CostKind.AGENT, NOW);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Callable<Boolean>> calls = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                IWatchStateStore node = i % 2 == 0 ? first : second;
                calls.add(() -> {
                    node.bookCost("int-race", "conv", 0.0, 2.0, DAY);
                    return node.tryReserveDelivery("int-race", DAY, 25);
                });
            }
            int granted = 0;
            for (Future<Boolean> result : pool.invokeAll(calls)) {
                granted += result.get() ? 1 : 0;
            }
            assertEquals(25, granted);
        } finally {
            pool.shutdownNow();
        }
        assertEquals(new DailyUsage(DAY, 25), first.readUsage("int-race").orElseThrow());
        assertEquals(2.0, first.spentOn("int-race", DAY), 1e-9);
    }

    @Test
    @DisplayName("a notice is claimed once, and delete removes everything of one integration only")
    default void deleteOneSource() {
        store().saveSource(SourceState.initial("int-1", "a", "https://example.org/a"));
        store().saveSource(SourceState.initial("int-1", "b", "https://example.org/b"));
        store().saveSource(SourceState.initial("int-2", "a", "https://example.org/a"));

        store().deleteSource("int-1", "a");
        store().deleteSource("int-1", "missing");

        assertTrue(store().readSource("int-1", "a").isEmpty());
        assertTrue(store().readSource("int-1", "b").isPresent());
        assertTrue(store().readSource("int-2", "a").isPresent());
    }

    @Test
    default void noticesAndDelete() {
        assertTrue(store().claimNotice("int-1", "2026-12-28:cap", NOW));
        assertFalse(store().claimNotice("int-1", "2026-12-28:cap", NOW));
        assertTrue(store().claimNotice("int-2", "2026-12-28:cap", NOW));
        store().saveSource(SourceState.initial("int-1", "a", "https://example.org/a"));
        store().saveSource(SourceState.initial("int-2", "a", "https://example.org/a"));
        for (String id : List.of("int-1", "int-2")) {
            store().tryReserveDelivery(id, DAY, 5);
            store().trackCost(id, "conv", CostKind.AGENT, NOW);
            store().bookCost(id, "conv", 0.0, 1.0, DAY);
        }

        store().delete("int-1");

        assertTrue(store().listSources("int-1").isEmpty());
        assertTrue(store().readUsage("int-1").isEmpty());
        assertTrue(store().readCost("int-1", "conv").isEmpty());
        assertEquals(1.0, store().spentOn("int-2", DAY), 1e-9);
        assertTrue(store().claimNotice("int-1", "2026-12-28:cap", NOW));
        assertEquals(1, store().listSources("int-2").size());
        assertTrue(store().readUsage("int-2").isPresent());
        assertFalse(store().claimNotice("int-2", "2026-12-28:cap", NOW));
    }
}
