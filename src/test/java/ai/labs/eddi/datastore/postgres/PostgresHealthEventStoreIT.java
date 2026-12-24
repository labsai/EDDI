/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.engine.health.HealthEventStoreContract;
import ai.labs.eddi.engine.health.IHealthEventStore;
import ai.labs.eddi.engine.health.postgres.PostgresHealthEventStore;
import ai.labs.eddi.integrations.email.ledger.PostgresLateIndexes;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link PostgresHealthEventStore} against a real PostgreSQL (Testcontainers):
 * the shared {@link HealthEventStoreContract} plus the schema, whose DDL runs
 * again on a fresh store without complaint.
 */
@DisplayName("PostgresHealthEventStore")
class PostgresHealthEventStoreIT extends PostgresTestBase implements HealthEventStoreContract {

    private static final DataSource DATA_SOURCE = createDataSource();
    private static final String TABLE = "health_events";

    private PostgresHealthEventStore store;

    @BeforeEach
    void setUp() throws Exception {
        store = storeWithLateIndexBuiltOnce();
        truncateTables(DATA_SOURCE, TABLE);
    }

    /**
     * A store whose schema exists, with the late index built once. The store's own
     * launch is only recorded: running it here would retry without end if the build
     * failed, instead of failing the test.
     */
    private static PostgresHealthEventStore storeWithLateIndexBuiltOnce() throws Exception {
        List<Runnable> launched = new ArrayList<>();
        var created = new PostgresHealthEventStore(createDataSourceInstance()).withIndexBuildLauncher(launched::add);
        // The first call creates the schema.
        created.findByUserId("nobody", 1);
        assertEquals(1, launched.size(), "the late index build was launched");
        PostgresLateIndexes.build(DATA_SOURCE::getConnection, PostgresHealthEventStore.INDEX_LOCK_CLASS, PostgresHealthEventStore.LATE_INDEXES);
        return created;
    }

    @Override
    public IHealthEventStore store() {
        return store;
    }

    @Test
    void createsTheKeyAndQueryIndexesIdempotently() throws Exception {
        storeWithLateIndexBuiltOnce();
        List<String> indexes = new ArrayList<>();
        try (Connection conn = DATA_SOURCE.getConnection();
                Statement stmt = conn.createStatement();
                ResultSet rs = stmt.executeQuery("SELECT indexname FROM pg_indexes WHERE tablename = '" + TABLE + "'")) {
            while (rs.next()) {
                indexes.add(rs.getString(1));
            }
        }
        assertTrue(indexes.containsAll(List.of("health_events_pkey", "idx_health_events_pending", "idx_health_events_pending_agent",
                "idx_health_events_agent_day",
                "idx_health_events_conversation", "idx_health_events_user", "idx_health_events_day")), indexes.toString());
    }

    @Test
    @DisplayName("the per-agent pending index is built concurrently, valid, and rebuilt when an interrupted build left it invalid")
    void lateIndexIsBuiltConcurrentlyAndRepaired() throws Exception {
        try (Connection conn = DATA_SOURCE.getConnection()) {
            assertEquals(Boolean.TRUE, PostgresLateIndexes.isValid(conn, TABLE, "idx_health_events_pending_agent"));
            try (Statement stmt = conn.createStatement()) {
                // What an interrupted CREATE INDEX CONCURRENTLY leaves behind.
                stmt.execute("UPDATE pg_index SET indisvalid = false WHERE indexrelid = 'idx_health_events_pending_agent'::regclass");
            }
            assertEquals(Boolean.FALSE, PostgresLateIndexes.isValid(conn, TABLE, "idx_health_events_pending_agent"));
        }
        PostgresLateIndexes.build(DATA_SOURCE::getConnection, PostgresHealthEventStore.INDEX_LOCK_CLASS, PostgresHealthEventStore.LATE_INDEXES);
        try (Connection conn = DATA_SOURCE.getConnection()) {
            assertEquals(Boolean.TRUE, PostgresLateIndexes.isValid(conn, TABLE, "idx_health_events_pending_agent"));
        }
    }
}
