/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.modules.ingestion.IIngestionStateStore;
import ai.labs.eddi.modules.ingestion.IngestionStateStoreContract;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The shared {@link IngestionStateStoreContract} against PostgreSQL.
 *
 * <p>
 * Running the identical cases on both backends is the point: the stores this
 * replaces had drifted apart in ways neither suite could see.
 */
@DisplayName("PostgresIngestionStateStore")
class PostgresIngestionStateStoreTest extends PostgresTestBase implements IngestionStateStoreContract {

    private static PostgresIngestionStateStore store;
    private static DataSource dataSource;

    @BeforeAll
    static void init() {
        dataSource = createDataSource();
        store = new PostgresIngestionStateStore(createDataSourceInstance());
        store.ensureSchema();
    }

    @BeforeEach
    void clean() throws Exception {
        truncateTables(dataSource, "rag_ingestion_documents", "rag_ingestion_runs", "rag_ingestion_sources", "rag_ingestion_pending_cleanups");
    }

    @Override
    public IIngestionStateStore store() {
        return store;
    }

    @Test
    @DisplayName("a pending-cleanup table of the first shape gains the new columns, and its rows read as never attempted")
    void anEarlierPendingCleanupTableIsMigrated() throws Exception {
        try (Connection connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.execute("DROP TABLE rag_ingestion_pending_cleanups");
            statement.execute("""
                    CREATE TABLE rag_ingestion_pending_cleanups (
                        cleanup_key TEXT PRIMARY KEY,
                        rag_config_id TEXT NOT NULL,
                        knowledge_base TEXT,
                        source TEXT,
                        recorded_at TIMESTAMP
                    )
                    """);
            statement.execute("INSERT INTO rag_ingestion_pending_cleanups VALUES ('kb-1:a@loc', 'kb-1', '{}', '{}', NOW())");
        }

        // A fresh data source, so the schema step runs again as on the next boot.
        var upgraded = new PostgresIngestionStateStore(createDataSourceInstance());
        upgraded.ensureSchema();

        List<IIngestionStateStore.PendingCleanup> owed = upgraded.listPendingCleanups(10);
        assertEquals(1, owed.size());
        assertNull(owed.get(0).destination());
        assertEquals(0, owed.get(0).attempts());
        assertNull(owed.get(0).lastAttemptAt());
        assertFalse(owed.get(0).vectorsRemoved());
        assertNull(owed.get(0).recordId(), "a row written before ids has none");
        assertNull(owed.get(0).stateGeneration());
        // Still addressable: a missing id is the row's identity.
        assertTrue(upgraded.notePendingCleanupAttempt(owed.get(0), Instant.now()));
        assertEquals(1, upgraded.listPendingCleanups(10).get(0).attempts());
        assertTrue(upgraded.markPendingCleanupVectorsRemoved(owed.get(0)));
        assertTrue(upgraded.listPendingCleanups(10).get(0).vectorsRemoved());
        upgraded.clearPendingCleanup("kb-1:a@loc", null);
        assertTrue(upgraded.listPendingCleanups(10).isEmpty());
    }

    @Test
    @DisplayName("a sources table from before state generations gains them, and its rows read as having none")
    void anEarlierSourcesTableIsMigrated() throws Exception {
        try (Connection connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.execute("DROP TABLE rag_ingestion_sources");
            statement.execute("""
                    CREATE TABLE rag_ingestion_sources (
                        source_id TEXT PRIMARY KEY,
                        store_fingerprint TEXT,
                        updated_at TIMESTAMP
                    )
                    """);
            statement.execute("INSERT INTO rag_ingestion_sources VALUES ('kb-1:src-1', 'store-epoch=1', NOW())");
        }

        var upgraded = new PostgresIngestionStateStore(createDataSourceInstance());
        upgraded.ensureSchema();

        assertTrue(upgraded.stateGeneration("kb-1:src-1").isEmpty(), "state from before generations has none");
        assertEquals("store-epoch=1", upgraded.storeFingerprint("kb-1:src-1").orElseThrow());

        // Such state is what a removal that recorded no generation purges.
        String claim = upgraded.startRun("kb-1:src-1").orElseThrow();
        assertEquals(IIngestionStateStore.PurgeOutcome.PURGED, upgraded.purgeSourceGeneration("kb-1:src-1", null, claim));
        assertTrue(upgraded.storeFingerprint("kb-1:src-1").isEmpty());

        upgraded.recordStateGeneration("kb-1:src-1", new IIngestionStateStore.StateGeneration("gen-1", "sha256:a"));
        assertEquals("gen-1", upgraded.stateGeneration("kb-1:src-1").orElseThrow().generation());
    }

    @Override
    public void forceDocumentOwner(String sourceId, String documentId, String runId) {
        String sql = "UPDATE rag_ingestion_documents SET fencing_run_id = ? WHERE source_id = ? AND document_id = ?";
        try (Connection connection = dataSource.getConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, runId);
            statement.setString(2, sourceId);
            statement.setString(3, documentId);
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("could not set the document owner", e);
        }
    }
}
