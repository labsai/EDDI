/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.engine.health.HealthRollupStoresContract;
import ai.labs.eddi.engine.health.IHealthDailyStore;
import ai.labs.eddi.engine.health.IHealthDirtyDayStore;
import ai.labs.eddi.engine.health.IHealthMarkerStore;
import ai.labs.eddi.engine.health.IHealthTurnStore;
import ai.labs.eddi.engine.health.postgres.PostgresHealthDailyStore;
import ai.labs.eddi.engine.health.postgres.PostgresHealthDirtyDayStore;
import ai.labs.eddi.engine.health.postgres.PostgresHealthMarkerStore;
import ai.labs.eddi.engine.health.postgres.PostgresHealthTurnStore;
import ai.labs.eddi.engine.health.model.HealthTurnAggregate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link HealthRollupStoresContract} against PostgreSQL (Testcontainers).
 */
@DisplayName("Agent Health rollup stores (PostgreSQL)")
class PostgresHealthRollupStoresIT extends PostgresTestBase implements HealthRollupStoresContract {

    private static final DataSource DATA_SOURCE = createDataSource();

    private IHealthTurnStore turns;
    private IHealthDailyStore daily;
    private IHealthDirtyDayStore dirty;
    private IHealthMarkerStore markers;

    @BeforeEach
    void setUp() throws Exception {
        turns = new PostgresHealthTurnStore(createDataSourceInstance());
        daily = new PostgresHealthDailyStore(createDataSourceInstance());
        dirty = new PostgresHealthDirtyDayStore(createDataSourceInstance());
        markers = new PostgresHealthMarkerStore(createDataSourceInstance());
        // The first call of each store creates its schema; then start from empty
        // tables.
        turns.findByUserId("nobody", 1);
        daily.find("nobody", LocalDate.EPOCH, LocalDate.EPOCH);
        dirty.count();
        markers.findForAgent("nobody", Instant.EPOCH, Instant.EPOCH, 1);
        truncateTables(DATA_SOURCE, "health_turns", "health_daily", "health_daily_fence", "health_dirty", "health_markers", "health_rollup_state");
    }

    @Test
    @DisplayName("a claim made while a replace is in flight waits for its commit, so the replace cannot store over a newer claim")
    void claimWaitsForReplace() throws Exception {
        HealthTurnAggregate row = HealthRollupStoresContract.aggregate(1, "api", DAY, 5, Map.of());
        HealthTurnAggregate newer = HealthRollupStoresContract.aggregate(1, "api", DAY, 6, Map.of());
        assertTrue(daily.replaceDay("agent", DAY, daily.claimDay("agent", DAY), List.of(row)));
        long claimA = daily.claimDay("agent", DAY);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try (Connection blocker = DATA_SOURCE.getConnection()) {
            blocker.setAutoCommit(false);
            // Holds the day's daily row, so A's replace stops at its upsert: after its
            // claim check, before its commit.
            try (PreparedStatement lock = blocker.prepareStatement("SELECT 1 FROM health_daily WHERE agent_id = ? AND day = ? FOR UPDATE")) {
                lock.setString(1, "agent");
                lock.setObject(2, DAY);
                lock.executeQuery().close();
            }
            Future<Boolean> replaceA = pool.submit(() -> daily.replaceDay("agent", DAY, claimA, List.of(newer)));
            awaitLockWait("INSERT INTO health_daily %", "the replace never reached its upsert");
            Future<Long> claimB = pool.submit(() -> daily.claimDay("agent", DAY));
            // B's claim reached PostgreSQL and waits on A's lock of the claim row, not on
            // a slow worker or connection.
            awaitLockWait("INSERT INTO health_daily_fence %", "B's claim never waited on A's claim lock");
            assertThrows(TimeoutException.class, () -> claimB.get(200, TimeUnit.MILLISECONDS), "B's claim waits for A's replace to commit");
            blocker.rollback();
            assertTrue(replaceA.get(10, TimeUnit.SECONDS), "A held the latest claim when it checked it");
            assertEquals(claimA + 1, claimB.get(10, TimeUnit.SECONDS));
            assertEquals(List.of(newer), daily.find("agent", DAY, DAY));
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * Waits until another session's statement matching {@code query} (a
     * {@code LIKE} pattern) waits on a lock.
     */
    private static void awaitLockWait(String query, String failure) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        try (Connection watcher = DATA_SOURCE.getConnection();
                PreparedStatement waiting = watcher.prepareStatement("SELECT COUNT(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' "
                        + "AND query LIKE ?")) {
            waiting.setString(1, query);
            while (System.nanoTime() < deadline) {
                try (ResultSet r = waiting.executeQuery()) {
                    if (r.next() && r.getLong(1) > 0) {
                        return;
                    }
                }
                Thread.sleep(20);
            }
        }
        throw new AssertionError(failure);
    }

    @Override
    public IHealthTurnStore turns() {
        return turns;
    }

    @Override
    public IHealthDailyStore daily() {
        return daily;
    }

    @Override
    public IHealthDirtyDayStore dirty() {
        return dirty;
    }

    @Override
    public IHealthMarkerStore markers() {
        return markers;
    }
}
