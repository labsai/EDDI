/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.modules.llm.impl.pendingdelete.IPendingSubAgentDeleteStore;
import ai.labs.eddi.modules.llm.impl.pendingdelete.PendingSubAgentDeleteStoreContract;
import ai.labs.eddi.modules.llm.impl.pendingdelete.PostgresPendingSubAgentDeleteStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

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
}
