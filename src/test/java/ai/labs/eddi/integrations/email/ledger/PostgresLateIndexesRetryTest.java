/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.ledger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * When a late index build that keeps failing is tried again, and when it stops
 * (#1579). The build itself runs against PostgreSQL in
 * {@link PostgresEmailMessageLedgerIT}.
 */
@DisplayName("Late PostgreSQL indexes: retries")
class PostgresLateIndexesRetryTest {

    private static final int FAST = PostgresLateIndexes.RETRY_DELAYS_MILLIS.length;

    @Test
    @DisplayName("the first retries come soon, later ones ever more slowly, never more than six hours apart")
    void delays() {
        assertEquals(30_000L, PostgresLateIndexes.delayMillis(0));
        assertEquals(600_000L, PostgresLateIndexes.delayMillis(FAST - 1));
        assertEquals(Duration.ofMinutes(30).toMillis(), PostgresLateIndexes.delayMillis(FAST));
        assertEquals(Duration.ofHours(1).toMillis(), PostgresLateIndexes.delayMillis(FAST + 1));
        assertEquals(Duration.ofHours(4).toMillis(), PostgresLateIndexes.delayMillis(FAST + 3));
        for (int attempt : new int[]{FAST + 4, FAST + 70, Integer.MAX_VALUE}) {
            assertEquals(PostgresLateIndexes.MAX_RETRY_MILLIS, PostgresLateIndexes.delayMillis(attempt), "attempt " + attempt);
        }
    }

    @Test
    @DisplayName("a build that failed more often than the first retries is still tried again until it succeeds")
    void keepsRetrying() {
        var attempts = new AtomicInteger();
        List<Long> waits = new ArrayList<>();

        PostgresLateIndexes.buildWithRetries(() -> {
            if (attempts.incrementAndGet() <= FAST + 5) {
                throw attempts.get() % 2 == 0 ? new SQLException("down", "08006") : new SQLException("busy");
            }
            return mock(Connection.class);
        }, 1, List.of(), "test", "scans", millis -> {
            if (millis > 0) {
                waits.add(millis);
            }
            return false;
        });

        assertEquals(FAST + 6, attempts.get());
        assertEquals(FAST + 5, waits.size(), "one wait per failure");
        assertEquals(PostgresLateIndexes.MAX_RETRY_MILLIS, waits.getLast());
    }

    @Test
    @DisplayName("a shutdown ends the wait for the next retry at once")
    void shutdownEndsTheWait() throws Exception {
        var stop = new CountDownLatch(1);
        var failed = new CountDownLatch(1);
        var attempts = new AtomicInteger();
        Thread build = Thread.ofVirtual().start(() -> PostgresLateIndexes.buildWithRetries(() -> {
            attempts.incrementAndGet();
            failed.countDown();
            throw new SQLException("down");
        }, 1, List.of(), "test", "scans", stop));
        failed.await();
        assertFalse(build.join(Duration.ofMillis(200)), "it waits for its next retry");

        stop.countDown();

        assertTrue(build.join(Duration.ofSeconds(5)), "and ends with the application");
        assertEquals(1, attempts.get());
    }
}
