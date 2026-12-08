/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.engine.health.HealthOutcomeStoreContract;
import ai.labs.eddi.engine.health.IHealthOutcomeStore;
import ai.labs.eddi.engine.health.model.HealthOutcome;
import ai.labs.eddi.engine.health.model.HealthOutcomeRevision;
import ai.labs.eddi.engine.health.postgres.PostgresHealthOutcomeStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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

        assertEquals(2, store.trimPendingMarks(1));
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
