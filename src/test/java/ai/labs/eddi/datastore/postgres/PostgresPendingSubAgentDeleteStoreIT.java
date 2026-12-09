/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.modules.llm.impl.pendingdelete.IPendingSubAgentDeleteStore;
import ai.labs.eddi.modules.llm.impl.pendingdelete.PendingSubAgentDelete;
import ai.labs.eddi.modules.llm.impl.pendingdelete.PendingSubAgentDeleteStoreContract;
import ai.labs.eddi.modules.llm.impl.pendingdelete.PostgresPendingSubAgentDeleteStore;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link PostgresPendingSubAgentDeleteStore} against a real PostgreSQL
 * (Testcontainers): the shared contract, plus the key and due index.
 */
@DisplayName("PostgresPendingSubAgentDeleteStore")
class PostgresPendingSubAgentDeleteStoreIT extends PostgresTestBase implements PendingSubAgentDeleteStoreContract {

    private static final DataSource DATA_SOURCE = createDataSource();

    private IPendingSubAgentDeleteStore store;

    @BeforeEach
    void setUp() throws Exception {
        store = new PostgresPendingSubAgentDeleteStore(createDataSourceInstance());
        store.find("schema-probe"); // creates the schema
        try (Connection conn = DATA_SOURCE.getConnection(); Statement stmt = conn.createStatement()) {
            stmt.execute("DELETE FROM subagent_pending_deletes");
        }
    }

    @Override
    public IPendingSubAgentDeleteStore store() {
        return store;
    }

    @Test
    void createsTheKeyAndTheDueIndex() throws Exception {
        List<String> indexes = new ArrayList<>();
        try (Connection conn = DATA_SOURCE.getConnection();
                Statement stmt = conn.createStatement();
                ResultSet rs = stmt.executeQuery("SELECT indexname FROM pg_indexes WHERE tablename = 'subagent_pending_deletes'")) {
            while (rs.next()) {
                indexes.add(rs.getString(1));
            }
        }
        assertTrue(indexes.containsAll(List.of("subagent_pending_deletes_pkey", "idx_subagent_pending_due")), indexes.toString());
    }

    @Test
    void aRowWrittenBeforeTheUnconfirmedColumnsReadsAsConfirmed() throws Exception {
        try (Connection conn = DATA_SOURCE.getConnection(); Statement stmt = conn.createStatement()) {
            stmt.execute("INSERT INTO subagent_pending_deletes (agent_id, history_left, records_left, attempts, next_attempt_at_ms, exhausted, "
                    + "claim_id, recorded_at_ms) VALUES ('legacy', TRUE, FALSE, 2, 1000, FALSE, NULL, 1000)");
        }
        PendingSubAgentDelete marker = store.find("legacy");
        assertFalse(marker.unconfirmed());
        assertEquals(List.of(), marker.restoreRecords());
        assertEquals(2, marker.attempts());
    }

    @Test
    void aTableFromBeforeTheIntentGainsItsColumns() throws Exception {
        try (Connection conn = DATA_SOURCE.getConnection(); Statement stmt = conn.createStatement()) {
            stmt.execute("DROP TABLE subagent_pending_deletes");
            stmt.execute("CREATE TABLE subagent_pending_deletes (agent_id VARCHAR(255) PRIMARY KEY, history_left BOOLEAN NOT NULL, "
                    + "records_left BOOLEAN NOT NULL, attempts INT NOT NULL, next_attempt_at_ms BIGINT NOT NULL, exhausted BOOLEAN NOT NULL, "
                    + "claim_id VARCHAR(64), recorded_at_ms BIGINT NOT NULL)");
            stmt.execute("INSERT INTO subagent_pending_deletes (agent_id, history_left, records_left, attempts, next_attempt_at_ms, exhausted, "
                    + "claim_id, recorded_at_ms) VALUES ('legacy', TRUE, FALSE, 2, 1000, FALSE, NULL, 1000)");
        }
        PostgresSchema.resetForTests();
        var migrated = new PostgresPendingSubAgentDeleteStore(createDataSourceInstance());

        PendingSubAgentDelete marker = migrated.find("legacy");
        assertFalse(marker.unconfirmed());
        assertEquals(List.of(), marker.restoreRecords());
        assertNull(marker.intentId());
        migrated.recordIntent("legacy", "t1", List.of("production:1:t1"), false, Instant.ofEpochMilli(1000));
        assertEquals("t1", migrated.find("legacy").intentId());
        assertEquals(List.of("production:1:t1"), migrated.find("legacy").restoreRecords());
    }
}
