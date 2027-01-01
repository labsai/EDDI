/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.datastore.serialization.SerializationCustomizer;
import ai.labs.eddi.engine.audit.IAuditStore;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointStoreContract;
import ai.labs.eddi.engine.audit.checkpoint.IAuditCheckpointPublicationStore;
import ai.labs.eddi.engine.audit.checkpoint.IAuditCheckpointStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The audit checkpoint store and the ledger reads behind it against a real
 * PostgreSQL (Testcontainers): the shared {@link AuditCheckpointStoreContract}
 * plus the schema the store creates.
 */
@DisplayName("Audit checkpoints (PostgreSQL)")
class PostgresAuditCheckpointStoreIT extends PostgresTestBase implements AuditCheckpointStoreContract {

    private static final DataSource DATA_SOURCE = createDataSource();

    private PostgresAuditStore auditStore;
    private PostgresAuditCheckpointStore checkpointStore;
    private PostgresAuditCheckpointPublicationStore publicationStore;

    @BeforeEach
    void setUp() throws Exception {
        auditStore = new PostgresAuditStore(createDataSourceInstance(),
                new JsonSerialization(SerializationCustomizer.configureObjectMapper(new ObjectMapper(), false)));
        // The background index build has nothing to do with these tests.
        auditStore.indexBuildLauncher = task -> {
        };
        checkpointStore = new PostgresAuditCheckpointStore(createDataSourceInstance());
        // The first call creates each schema; then start from empty tables.
        auditStore.countByConversation("none");
        checkpointStore.count();
        publicationStore = new PostgresAuditCheckpointPublicationStore(createDataSourceInstance());
        publicationStore.latest("none");
        truncateTables(DATA_SOURCE, "audit_ledger", "audit_checkpoints", "audit_checkpoint_leaves", "audit_checkpoint_publications");
    }

    @Override
    public IAuditStore auditStore() {
        return auditStore;
    }

    @Override
    public IAuditCheckpointStore checkpointStore() {
        return checkpointStore;
    }

    @Override
    public IAuditCheckpointPublicationStore publicationStore() {
        return publicationStore;
    }

    @Override
    public void overwriteHmac(String entryId, String hmac) {
        assertEquals(1, update("UPDATE audit_ledger SET hmac = ? WHERE id = ?::uuid", hmac, entryId));
    }

    @Override
    public void deleteEntry(String entryId) {
        assertEquals(1, update("DELETE FROM audit_ledger WHERE id = ?::uuid", entryId));
    }

    private static int update(String sql, String... parameters) {
        try (Connection conn = DATA_SOURCE.getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < parameters.length; i++) {
                ps.setString(i + 1, parameters[i]);
            }
            return ps.executeUpdate();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void theStoreCreatesItsTables_withTheCheckpointNumberAsPrimaryKey() throws Exception {
        List<String> indexes = new ArrayList<>();
        try (Connection conn = DATA_SOURCE.getConnection();
                Statement stmt = conn.createStatement();
                ResultSet rs = stmt.executeQuery(
                        "SELECT indexdef FROM pg_indexes WHERE tablename IN ('audit_checkpoints', 'audit_checkpoint_leaves')")) {
            while (rs.next()) {
                indexes.add(rs.getString(1));
            }
        }
        String all = String.join("\n", indexes);
        assertTrue(all.contains("UNIQUE INDEX audit_checkpoints_pkey ON public.audit_checkpoints USING btree (number)"), all);
        assertTrue(all.contains("audit_checkpoint_leaves USING btree (checkpoint_id, leaf_index)"), all);
        assertTrue(all.contains("idx_audit_checkpoint_leaves_entry"), all);
    }

    /**
     * A table named like the checkpoint table but laid out differently (a
     * knowledge-base vector table, say) is never taken for it, and is not touched.
     */
    @Test
    void aForeignTableUnderTheCheckpointTableName_isRefused_andLeftAlone() throws Exception {
        try (Connection conn = DATA_SOURCE.getConnection(); Statement stmt = conn.createStatement()) {
            stmt.execute("DROP TABLE audit_checkpoints");
            stmt.execute("CREATE TABLE audit_checkpoints (id TEXT PRIMARY KEY, embedding TEXT)");
            stmt.execute("INSERT INTO audit_checkpoints VALUES ('doc-1', 'vector')");
        }
        try {
            PostgresAuditCheckpointStore fresh = new PostgresAuditCheckpointStore(createDataSourceInstance());
            IllegalStateException refused = assertThrows(IllegalStateException.class, fresh::count);
            assertTrue(refused.getMessage().contains("not the audit checkpoint table"), refused.getMessage());
            try (Connection conn = DATA_SOURCE.getConnection();
                    Statement stmt = conn.createStatement();
                    ResultSet rs = stmt.executeQuery("SELECT embedding FROM audit_checkpoints WHERE id = 'doc-1'")) {
                assertTrue(rs.next() && "vector".equals(rs.getString(1)), "the foreign table keeps its data");
            }
        } finally {
            try (Connection conn = DATA_SOURCE.getConnection(); Statement stmt = conn.createStatement()) {
                stmt.execute("DROP TABLE audit_checkpoints");
                stmt.execute(PostgresAuditCheckpointStore.CREATE_CHECKPOINTS);
            }
        }
    }

    /** The schema statements run on every start; a second store must not fail. */
    @Test
    void creatingTheSchemaTwice_isHarmless() {
        PostgresAuditCheckpointStore second = new PostgresAuditCheckpointStore(createDataSourceInstance());
        assertEquals(0, second.count());
    }
}
