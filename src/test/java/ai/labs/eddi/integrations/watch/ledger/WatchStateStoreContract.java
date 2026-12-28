/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.watch.ledger;

import ai.labs.eddi.integrations.watch.ledger.IWatchStateStore.DailyUsage;
import ai.labs.eddi.integrations.watch.ledger.IWatchStateStore.SourceState;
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
                3, NOW.plusSeconds(60), "http 500", true, NOW, "reserved");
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
    @DisplayName("spend and deliveries reset together when the day changes, and an older day changes nothing")
    default void dayRollOver() {
        assertTrue(store().readUsage("int-1").isEmpty());
        assertEquals(1.5, store().addSpend("int-1", DAY, 1.5), 1e-9);
        assertEquals(2.0, store().addSpend("int-1", DAY, 0.5), 1e-9);
        assertTrue(store().tryReserveDelivery("int-1", DAY, 10));
        assertEquals(new DailyUsage(DAY, 2.0, 1), store().readUsage("int-1").orElseThrow());

        LocalDate next = DAY.plusDays(1);
        assertTrue(store().tryReserveDelivery("int-1", next, 10));
        assertEquals(new DailyUsage(next, 0.0, 1), store().readUsage("int-1").orElseThrow());

        // Late bookings of yesterday leave today alone.
        store().addSpend("int-1", DAY, 7.0);
        store().releaseDelivery("int-1", DAY);
        assertFalse(store().tryReserveDelivery("int-1", DAY, 10));
        assertEquals(new DailyUsage(next, 0.0, 1), store().readUsage("int-1").orElseThrow());

        assertEquals(0.25, store().addSpend("int-1", next.plusDays(1), 0.25), 1e-9);
        assertEquals(new DailyUsage(next.plusDays(1), 0.25, 0), store().readUsage("int-1").orElseThrow());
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
    @DisplayName("two nodes reserving at once never exceed the cap and lose no spend")
    default void concurrentUsage() throws Exception {
        IWatchStateStore first = store();
        IWatchStateStore second = otherStore();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Callable<Boolean>> calls = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                IWatchStateStore node = i % 2 == 0 ? first : second;
                calls.add(() -> {
                    node.addSpend("int-race", DAY, 1.0);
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
        assertEquals(new DailyUsage(DAY, 40.0, 25), first.readUsage("int-race").orElseThrow());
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
        store().addSpend("int-1", DAY, 1.0);
        store().addSpend("int-2", DAY, 1.0);

        store().delete("int-1");

        assertTrue(store().listSources("int-1").isEmpty());
        assertTrue(store().readUsage("int-1").isEmpty());
        assertTrue(store().claimNotice("int-1", "2026-12-28:cap", NOW));
        assertEquals(1, store().listSources("int-2").size());
        assertTrue(store().readUsage("int-2").isPresent());
        assertFalse(store().claimNotice("int-2", "2026-12-28:cap", NOW));
    }
}
