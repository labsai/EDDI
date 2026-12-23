/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What every {@link IIngestionBudgetStore} must do, run against MongoDB,
 * PostgreSQL and the in-memory double through the persistence boundary.
 */
public interface IngestionBudgetStoreContract {

    /** A store with no counters for the keys this test uses. */
    IIngestionBudgetStore budgetStore();

    String KEY = "kb-1:src-1|usd|day|2026-11-23";
    String OTHER_KEY = "kb-1:src-2|usd|day|2026-11-23";

    private static Instant tomorrow() {
        return Instant.now().plusSeconds(86_400);
    }

    @Test
    @DisplayName("reservations add up to the limit, and the one that would cross it is refused unrecorded")
    default void reservesUpToTheLimit() {
        assertEquals(0L, budgetStore().spent(KEY), "no counter reads as nothing spent");

        assertTrue(budgetStore().reserve(KEY, 400, 1_000, tomorrow()), "the first reservation creates the counter");
        assertTrue(budgetStore().reserve(KEY, 600, 1_000, tomorrow()), "exactly the limit fits");
        assertEquals(1_000L, budgetStore().spent(KEY));

        assertFalse(budgetStore().reserve(KEY, 1, 1_000, tomorrow()), "past the limit");
        assertEquals(1_000L, budgetStore().spent(KEY), "a refusal records nothing");
    }

    @Test
    @DisplayName("an amount larger than the whole limit is refused on a fresh counter too")
    default void refusesAnAmountAboveTheLimit() {
        assertFalse(budgetStore().reserve(KEY, 1_001, 1_000, tomorrow()));
        assertEquals(0L, budgetStore().spent(KEY));
    }

    @Test
    @DisplayName("a lower limit than what was spent refuses further reservations")
    default void aLoweredLimitRefuses() {
        assertTrue(budgetStore().reserve(KEY, 800, 1_000, tomorrow()));
        assertFalse(budgetStore().reserve(KEY, 1, 500, tomorrow()),
                "the limit is passed per call: an operator who lowers it stops spend at once");
    }

    @Test
    @DisplayName("a release hands the reservation back, never below zero")
    default void releaseHandsBack() {
        assertTrue(budgetStore().reserve(KEY, 700, 1_000, tomorrow()));
        budgetStore().release(KEY, 300);
        assertEquals(400L, budgetStore().spent(KEY));
        assertTrue(budgetStore().reserve(KEY, 600, 1_000, tomorrow()), "the room released is usable again");

        budgetStore().release(KEY, 5_000);
        assertEquals(0L, budgetStore().spent(KEY), "a counter never goes negative");

        budgetStore().release(OTHER_KEY, 10);
        assertEquals(0L, budgetStore().spent(OTHER_KEY), "releasing a counter that does not exist creates nothing");
    }

    @Test
    @DisplayName("counters are independent of each other")
    default void keysAreIndependent() {
        assertTrue(budgetStore().reserve(KEY, 1_000, 1_000, tomorrow()));
        assertTrue(budgetStore().reserve(OTHER_KEY, 1_000, 1_000, tomorrow()), "another source's budget is its own");
        assertEquals(1_000L, budgetStore().spent(OTHER_KEY));
    }

    @Test
    @DisplayName("reservers racing to create a window's first counter are all granted when there is room")
    default void concurrentFirstReservationsAreAllGranted() throws Exception {
        // The loser of a race to insert a new counter meets a duplicate key although
        // the budget has room; it must be granted, not refused.
        int threads = 12;
        int windows = 40;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            for (int w = 0; w < windows; w++) {
                String key = "race|" + w;
                CountDownLatch start = new CountDownLatch(1);
                List<Future<Boolean>> grants = new ArrayList<>();
                for (int t = 0; t < threads; t++) {
                    grants.add(pool.submit(() -> {
                        start.await();
                        return budgetStore().reserve(key, 1, 1_000_000, tomorrow());
                    }));
                }
                start.countDown();
                for (Future<Boolean> grant : grants) {
                    assertTrue(grant.get(60, TimeUnit.SECONDS), "a reservation with room was refused in " + key);
                }
                assertEquals(threads, budgetStore().spent(key));
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("reservers racing for the last of a budget never spend past it")
    default void concurrentReserversNeverOverspend() throws Exception {
        long limit = 1_000;
        long amount = 7;
        int threads = 12;
        int attemptsEach = 30;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Integer>> results = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                results.add(pool.submit(() -> {
                    start.await();
                    int granted = 0;
                    for (int i = 0; i < attemptsEach; i++) {
                        if (budgetStore().reserve(KEY, amount, limit, tomorrow())) {
                            granted++;
                        }
                    }
                    return granted;
                }));
            }
            start.countDown();
            int granted = 0;
            for (Future<Integer> result : results) {
                granted += result.get(60, TimeUnit.SECONDS);
            }
            long spent = budgetStore().spent(KEY);
            assertTrue(spent <= limit, "spent " + spent + " of a " + limit + " budget");
            assertEquals(granted * amount, spent, "every grant is counted, and only grants are");
            assertEquals(limit / amount, granted,
                    "with far more asked than fits, the budget fills to the last whole reservation");
        } finally {
            pool.shutdownNow();
        }
    }
}
