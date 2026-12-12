/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.engine.health.HealthOutcomeStoreContract;
import ai.labs.eddi.engine.health.HealthStoreException;
import ai.labs.eddi.engine.health.IHealthOutcomeStore;
import ai.labs.eddi.engine.health.model.HealthOutcome;
import ai.labs.eddi.engine.health.model.HealthOutcomeRevision;
import ai.labs.eddi.engine.health.postgres.PostgresHealthDirtyDayStore;
import ai.labs.eddi.engine.health.postgres.PostgresHealthOutcomeStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link PostgresHealthOutcomeStore} against a real PostgreSQL
 * (Testcontainers): the shared {@link HealthOutcomeStoreContract} plus the
 * schema, whose DDL runs again on a fresh store without complaint.
 */
@DisplayName("PostgresHealthOutcomeStore")
class PostgresHealthOutcomeStoreIT extends PostgresTestBase implements HealthOutcomeStoreContract {

    private static final DataSource DATA_SOURCE = createDataSource();
    private static final String TABLE = "health_outcomes";

    private PostgresHealthOutcomeStore store;

    @BeforeEach
    void setUp() throws Exception {
        store = new PostgresHealthOutcomeStore(createDataSourceInstance());
        // The first call creates the schema; then start from empty tables.
        store.findByUserId("nobody", 1);
        truncateTables(DATA_SOURCE, TABLE, "health_rollup_state", "health_pending_marks");
    }

    @Override
    public IHealthOutcomeStore store() {
        return store;
    }

    @Test
    @DisplayName("the trim holds other writers off: one with an uncommitted save makes it wait, and once that commits it trims exactly "
            + "to the bound, the saved mark included")
    void trimWaitsForAnUncommittedWriter() throws Exception {
        store.savePendingMarks(Map.of("c0", Instant.parse("2026-11-10T10:00:00Z"), "c1", Instant.parse("2026-11-10T10:00:01Z")));
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (Connection writer = DATA_SOURCE.getConnection()) {
            writer.setAutoCommit(false);
            try (Statement s = writer.createStatement()) {
                s.executeUpdate("INSERT INTO health_pending_marks (conversation_id, at_ms, revision) VALUES ('c2', "
                        + Instant.parse("2026-11-10T10:00:02Z").toEpochMilli() + ", 'r')");
            }
            Future<Long> trim = pool.submit(() -> store.trimPendingMarks(1, Duration.ofSeconds(30)));

            assertThrows(TimeoutException.class, () -> trim.get(500, TimeUnit.MILLISECONDS), "waits for the writer");
            writer.commit();

            assertEquals(2L, trim.get(30, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        assertEquals(List.of("c2"), store.pendingMarks(10).stream().map(IHealthOutcomeStore.PendingMark::conversationId).toList());
    }

    @Test
    @DisplayName("a trim that cannot get its lock within its budget fails fast and removes nothing")
    void trimGivesUpWithinItsBudget() throws Exception {
        store.savePendingMarks(Map.of("c0", Instant.parse("2026-11-10T10:00:00Z"), "c1", Instant.parse("2026-11-10T10:00:01Z")));
        try (Connection writer = DATA_SOURCE.getConnection()) {
            writer.setAutoCommit(false);
            try (Statement s = writer.createStatement()) {
                s.executeUpdate("INSERT INTO health_pending_marks (conversation_id, at_ms, revision) VALUES ('c2', 0, 'r')");
            }
            long start = System.nanoTime();
            assertThrows(HealthStoreException.class, () -> store.trimPendingMarks(1, Duration.ofMillis(300)));
            assertTrue(Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofSeconds(4)) < 0, "bounded by the budget, not the 5 s");
            writer.rollback();
        }
        assertEquals(2, store.pendingMarks(10).size());
    }

    @Test
    @DisplayName("the outcome and dirty-day stores of several nodes creating the shared rollup state table at once on a fresh schema all "
            + "succeed: one schema step for both")
    void sharedRollupStateSchemaStep() throws Exception {
        String schema = "rollup_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection c = DATA_SOURCE.getConnection(); Statement s = c.createStatement()) {
            s.execute("CREATE SCHEMA " + schema);
        }
        int nodes = 6;
        List<Callable<Object>> tasks = new ArrayList<>();
        for (int i = 0; i < nodes; i++) {
            // A data source per node: the per-JVM record of completed steps does not
            // hold one node back from another; only the database's schema lock does.
            tasks.add(() -> new PostgresHealthOutcomeStore(createDataSourceInstance(onSchema(schema))).feedCursor());
            tasks.add(() -> new PostgresHealthDirtyDayStore(createDataSourceInstance(onSchema(schema))).oldest(1));
        }
        ExecutorService pool = Executors.newFixedThreadPool(tasks.size());
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Object>> futures = new ArrayList<>();
            for (Callable<Object> task : tasks) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return task.call();
                }));
            }
            start.countDown();
            for (Future<Object> f : futures) {
                f.get(120, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        try (Connection c = onSchema(schema).getConnection();
                Statement s = c.createStatement();
                ResultSet r = s.executeQuery("SELECT count(*) FROM information_schema.columns WHERE table_schema = current_schema() "
                        + "AND table_name = 'health_rollup_state' AND column_name IN ('name', 'at_ms', 'ref')")) {
            assertTrue(r.next());
            assertEquals(3, r.getInt(1));
        }
    }

    /** A data source on {@code schema}: a fresh one per call. */
    private static DataSource onSchema(String schema) {
        var base = (PGSimpleDataSource) createDataSource();
        var ds = new PGSimpleDataSource();
        ds.setUrl(base.getUrl());
        ds.setUser(base.getUser());
        ds.setPassword(base.getPassword());
        ds.setCurrentSchema(schema);
        return ds;
    }

    @Test
    void createsTheKeyAndQueryIndexesIdempotently() throws Exception {
        new PostgresHealthOutcomeStore(createDataSourceInstance()).findByUserId("nobody", 1);
        List<String> indexes = indexesOf(TABLE);
        assertTrue(indexes.containsAll(List.of("health_outcomes_pkey", "idx_health_outcomes_agent_day", "idx_health_outcomes_user",
                "idx_health_outcomes_day", "idx_health_outcomes_due", "idx_health_outcomes_evaluated")), indexes.toString());
        List<String> pending = indexesOf("health_pending_marks");
        assertTrue(pending.containsAll(List.of("health_pending_marks_pkey", "idx_health_pending_marks_at")), pending.toString());
    }

    @Test
    @DisplayName("a pending mark an older node wrote has no revision: it reads as null, an unchanged replay removes it, and one kept again "
            + "since by this version stays")
    void pendingMarkWithoutRevision() throws Exception {
        Instant at = Instant.parse("2026-11-10T10:00:00Z");
        try (Connection conn = DATA_SOURCE.getConnection(); Statement stmt = conn.createStatement()) {
            stmt.executeUpdate("INSERT INTO health_pending_marks (conversation_id, at_ms) VALUES ('old', " + at.toEpochMilli() + "), ('resaved', "
                    + at.toEpochMilli() + ")");
        }

        List<IHealthOutcomeStore.PendingMark> read = store.pendingMarks(10);
        assertEquals(List.of(new IHealthOutcomeStore.PendingMark("old", at, null), new IHealthOutcomeStore.PendingMark("resaved", at, null)),
                read);

        // Kept again by a node of this version, with a clock behind: same time, a
        // revision now.
        store.savePendingMarks(Map.of("resaved", at.minusSeconds(5)));
        store.deletePendingMarks(read);

        List<IHealthOutcomeStore.PendingMark> left = store.pendingMarks(10);
        assertEquals(1, left.size());
        assertEquals("resaved", left.getFirst().conversationId());
        assertEquals(at, left.getFirst().at());
        assertNotNull(left.getFirst().revision());
    }

    @Test
    @DisplayName("the trim removes the surplus marks of an older node too, which have no revision")
    void trimRemovesMarksWithoutRevision() throws Exception {
        Instant at = Instant.parse("2026-11-10T10:00:00Z");
        try (Connection conn = DATA_SOURCE.getConnection(); Statement stmt = conn.createStatement()) {
            stmt.executeUpdate("INSERT INTO health_pending_marks (conversation_id, at_ms) VALUES ('old1', " + at.toEpochMilli() + "), ('old2', "
                    + at.plusSeconds(1).toEpochMilli() + ")");
        }
        store.savePendingMarks(Map.of("new", at.plusSeconds(2)));

        assertEquals(2, store.trimPendingMarks(1, null));
        assertEquals(List.of("new"), store.pendingMarks(10).stream().map(IHealthOutcomeStore.PendingMark::conversationId).toList());
    }

    @Test
    @DisplayName("a table created before revisions gets the column on first use, its rows read revision 0 and are replaced on that "
            + "observation; a rating mark of a node that predates revisions still makes an observed write lose; markDue moves the revision")
    void rowsWithoutARevision() throws Exception {
        execute("ALTER TABLE health_outcomes DROP COLUMN revision");
        long t0 = HealthOutcomeStoreContract.T0.toEpochMilli();
        for (String conversation : List.of("c1", "c2")) {
            execute("INSERT INTO health_outcomes (conversation_id, session_no, agent_id, agent_version, origin, outcome, provisional, day, "
                    + "last_actions, evaluated_at_ms) VALUES ('" + conversation + "', 0, 'agent', 2, 'api', 'OPEN', TRUE, DATE '2026-11-10', "
                    + "'{}', " + t0 + ")");
        }
        // A fresh store (a fresh data source runs the schema step again): adds the
        // column.
        store = new PostgresHealthOutcomeStore(createDataSourceInstance());
        Map<Integer, HealthOutcomeRevision> observed = store.revisions("c1");
        assertEquals(new HealthOutcomeRevision(0, null), observed.get(0));

        // An older node marks the session: the mark moves, the revision does not.
        Instant mark = HealthOutcomeStoreContract.T0.plusSeconds(5);
        execute("UPDATE health_outcomes SET rating_mark_ms = " + mark.toEpochMilli() + " WHERE conversation_id = 'c1'");
        HealthOutcome judged = HealthOutcomeStoreContract.closed("c1", 0, HealthOutcomeStoreContract.T0, "FAILED", "structural");
        assertEquals(Set.of(0), store.upsert(List.of(judged), observed), "the older node's mark is caught");
        assertEquals("OPEN", store.findByConversation("c1").get(0).outcome());

        observed = store.revisions("c1");
        assertEquals(new HealthOutcomeRevision(0, mark), observed.get(0));
        assertEquals(Set.of(), store.upsert(List.of(judged), observed), "observed as it is: written");
        assertEquals(new HealthOutcomeRevision(1, null), store.revisions("c1").get(0));
        assertEquals("FAILED", store.findByConversation("c1").get(0).outcome());

        assertEquals(1, store.markDue("c2", null, mark));
        assertEquals(1, store.revisions("c2").get(0).number());
    }

    private static void execute(String sql) throws Exception {
        try (Connection conn = DATA_SOURCE.getConnection(); Statement stmt = conn.createStatement()) {
            stmt.execute(sql);
        }
    }

    private static List<String> indexesOf(String table) throws Exception {
        List<String> indexes = new ArrayList<>();
        try (Connection conn = DATA_SOURCE.getConnection();
                Statement stmt = conn.createStatement();
                ResultSet rs = stmt.executeQuery("SELECT indexname FROM pg_indexes WHERE tablename = '" + table + "'")) {
            while (rs.next()) {
                indexes.add(rs.getString(1));
            }
        }
        return indexes;
    }
}
