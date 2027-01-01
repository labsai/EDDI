/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.modules.ingestion.IIngestionStateStore;
import ai.labs.eddi.modules.ingestion.IngestionChangeFeedContract;
import ai.labs.eddi.modules.ingestion.IngestionMediaContract;
import ai.labs.eddi.modules.ingestion.IngestionCursorStoreContract;
import ai.labs.eddi.modules.ingestion.IngestionStateStoreContract;
import ai.labs.eddi.modules.ingestion.IngestionWorkQueue.EnqueueOutcome;
import ai.labs.eddi.modules.ingestion.IngestionWorkQueue.WorkCounts;
import ai.labs.eddi.modules.ingestion.IngestionWorkQueue.WorkRequest;
import ai.labs.eddi.modules.ingestion.IngestionWorkQueueContract;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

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
class PostgresIngestionStateStoreTest extends PostgresTestBase
        implements
            IngestionStateStoreContract,
            IngestionWorkQueueContract,
            IngestionChangeFeedContract,
            IngestionCursorStoreContract,
            IngestionMediaContract {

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
        truncateTables(dataSource, "rag_ingestion_documents", "rag_ingestion_runs", "rag_ingestion_sources", "rag_ingestion_pending_cleanups",
                "rag_ingestion_cursors", "rag_ingestion_owed_removals", "rag_ingestion_spend");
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
        assertFalse(upgraded.listPendingCleanups(10).get(0).contentForgotten());
        assertTrue(upgraded.markPendingCleanupContentForgotten(owed.get(0)));
        assertTrue(upgraded.listPendingCleanups(10).get(0).contentForgotten());
        // As an earlier version still inserts after the upgrade.
        try (Connection connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.execute("INSERT INTO rag_ingestion_pending_cleanups (cleanup_key, rag_config_id, vectors_removed, record_id) "
                    + "VALUES ('kb-2:a@loc', 'kb-2', FALSE, 'r')");
        }
        assertFalse(upgraded.pendingCleanup("kb-2:a@loc").orElseThrow().contentForgotten());
        upgraded.clearPendingCleanup("kb-2:a@loc", "r");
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

    @Test
    @DisplayName("a table written before the work table gains its columns, and its rows read as having no work")
    void migratesATableWrittenBeforeTheWorkTable() throws Exception {
        // The shape rag_ingestion_documents had before phase Q, with a row in it.
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("DROP TABLE IF EXISTS rag_ingestion_documents");
            statement.execute("""
                    CREATE TABLE rag_ingestion_documents (
                        source_id TEXT NOT NULL, document_id TEXT NOT NULL, content_hash TEXT, etag TEXT,
                        last_modified TEXT, first_ingested_at TIMESTAMP, last_ingested_at TIMESTAMP,
                        last_run_id VARCHAR(64), missed_runs INTEGER NOT NULL DEFAULT 0,
                        tombstoned BOOLEAN NOT NULL DEFAULT FALSE, fencing_run_id VARCHAR(64),
                        fencing_generation BIGINT, citation_hash TEXT, PRIMARY KEY (source_id, document_id))
                    """);
            statement.execute("INSERT INTO rag_ingestion_documents (source_id, document_id, content_hash, "
                    + "last_ingested_at) VALUES ('legacy', 'doc', 'hash', now())");
        }
        PostgresIngestionStateStore migrated = new PostgresIngestionStateStore(createDataSourceInstance());
        try {
            migrated.ensureSchema();

            assertEquals("hash", migrated.lookup("legacy", "doc").orElseThrow().contentHash(),
                    "the existing row is untouched");
            assertEquals(WorkCounts.NONE, migrated.workCounts("legacy", Instant.now()),
                    "and has no work: nothing pending, nothing poisoned");
            assertEquals(Optional.empty(), migrated.chunkRuns("legacy", "doc"), "nothing vouches for who wrote it");
            String run = migrated.startRun("legacy").orElseThrow();
            migrated.startPublishing("legacy", "doc", run);
            assertEquals(Optional.empty(), migrated.chunkRuns("legacy", "doc"));
            migrated.recordIngested("legacy", "doc", "hash-2", null, null, run);
            assertEquals(Optional.of(Set.of(run)), migrated.chunkRuns("legacy", "doc"));
            assertEquals(EnqueueOutcome.QUEUED, migrated.enqueueWork("legacy", run,
                    new WorkRequest("doc", "v2", "{}"), Instant.now()), "an old row takes work");
            assertEquals(1, migrated.claimWork("legacy", run, 10, Instant.now(),
                    Instant.now().plusSeconds(60)).size());
        } finally {
            // Back to the current schema for the other tests.
            try (Connection connection = dataSource.getConnection();
                    Statement statement = connection.createStatement()) {
                statement.execute("DROP TABLE IF EXISTS rag_ingestion_documents");
            }
            new PostgresIngestionStateStore(createDataSourceInstance()).ensureSchema();
        }
    }

    @Override
    public void forceClaimedBy(String sourceId, String documentId, String claimer) {
        String sql = "UPDATE rag_ingestion_documents SET claimed_by = ? WHERE source_id = ? AND document_id = ?";
        try (Connection connection = dataSource.getConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, claimer);
            statement.setString(2, sourceId);
            statement.setString(3, documentId);
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("could not set the claimer", e);
        }
    }

    @Override
    public void ingestedByAnEarlierRelease(String sourceId, String documentId) {
        String sql = "UPDATE rag_ingestion_documents SET last_ingested_at = last_ingested_at + INTERVAL '5 seconds' "
                + "WHERE source_id = ? AND document_id = ?";
        try (Connection connection = dataSource.getConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, sourceId);
            statement.setString(2, documentId);
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("could not write the document", e);
        }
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

    @Test
    @DisplayName("a settlement that overlaps the reaping of its run leaves the owed removal in place")
    void aSettlementOverlappingAReapSettlesNothing() throws Exception {
        String run = store.startRun("src-settle").orElseThrow();
        var owed = IIngestionStateStore.OwedRemoval.document("doc-1");
        assertTrue(store.oweRemovals("src-settle", run, List.of(owed)));

        try (Connection reaper = dataSource.getConnection()) {
            reaper.setAutoCommit(false);
            try (PreparedStatement statement = reaper.prepareStatement("UPDATE rag_ingestion_runs SET status = 'FAILED' WHERE run_id = ?")) {
                statement.setString(1, run);
                assertEquals(1, statement.executeUpdate());
            }
            var settlement = CompletableFuture.runAsync(() -> store.settleOwedRemovals("src-settle", run, List.of(owed)));
            // Long enough to get as far as it can while the reap is not committed.
            Thread.sleep(1_000);
            reaper.commit();
            settlement.get(30, TimeUnit.SECONDS);
        }

        assertEquals(List.of(owed), store.owedRemovals("src-settle"));
    }
}
