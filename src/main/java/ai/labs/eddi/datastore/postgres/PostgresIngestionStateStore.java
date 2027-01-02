/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.modules.ingestion.IngestionWorkQueue;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore;
import ai.labs.eddi.utils.LogSanitizer;
import ai.labs.eddi.modules.ingestion.IngestionStateStoreException;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import javax.sql.DataSource;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * PostgreSQL implementation of {@link IIngestionStateStore}.
 *
 * <p>
 * The partial unique index on {@code (source_id) WHERE status = 'RUNNING'} is
 * what makes {@link #startRun} mutually exclusive across instances: a second
 * caller's INSERT violates it and is told a run is already in flight, rather
 * than two crawls racing into one knowledge base.
 *
 * <p>
 * PostgreSQL could fence document writes by subquerying the run table in the
 * same statement. It deliberately does not: MongoDB has no equivalent, and a
 * PostgreSQL-only fence would re-introduce exactly the backend divergence the
 * shared contract exists to catch. Ownership is denormalized onto the document
 * row instead, identically on both backends — see
 * {@link ai.labs.eddi.modules.ingestion.IIngestionStateStore} for the rules and
 * the MongoDB store for why the choice was forced there.
 */
@ApplicationScoped
@DefaultBean
public class PostgresIngestionStateStore implements IIngestionStateStore {

    private static final Logger LOGGER = Logger.getLogger(PostgresIngestionStateStore.class);

    private static final String CREATE_DOCUMENTS_TABLE = """
            CREATE TABLE IF NOT EXISTS rag_ingestion_documents (
                source_id TEXT NOT NULL,
                document_id TEXT NOT NULL,
                content_hash TEXT,
                etag TEXT,
                last_modified TEXT,
                first_ingested_at TIMESTAMP,
                last_ingested_at TIMESTAMP,
                last_run_id VARCHAR(64),
                missed_runs INTEGER NOT NULL DEFAULT 0,
                tombstoned BOOLEAN NOT NULL DEFAULT FALSE,
                fencing_run_id VARCHAR(64),
                fencing_generation BIGINT,
                citation_hash TEXT,
                PRIMARY KEY (source_id, document_id)
            )
            """;

    private static final String CREATE_RUNS_TABLE = """
            CREATE TABLE IF NOT EXISTS rag_ingestion_runs (
                run_id VARCHAR(64) PRIMARY KEY,
                source_id TEXT NOT NULL,
                status VARCHAR(16) NOT NULL,
                generation BIGINT NOT NULL DEFAULT 0,
                started_at TIMESTAMP NOT NULL,
                finished_at TIMESTAMP,
                documents_seen INTEGER NOT NULL DEFAULT 0,
                documents_ingested INTEGER NOT NULL DEFAULT 0,
                documents_unchanged INTEGER NOT NULL DEFAULT 0,
                documents_failed INTEGER NOT NULL DEFAULT 0,
                documents_tombstoned INTEGER NOT NULL DEFAULT 0,
                segments_stored INTEGER NOT NULL DEFAULT 0,
                cost_usd DOUBLE PRECISION NOT NULL DEFAULT 0,
                error TEXT
            )
            """;

    /** One row per source, for what concerns the source as a whole. */
    private static final String CREATE_SOURCES_TABLE = """
            CREATE TABLE IF NOT EXISTS rag_ingestion_sources (
                source_id TEXT PRIMARY KEY,
                store_fingerprint TEXT,
                state_generation TEXT,
                state_destination TEXT,
                updated_at TIMESTAMP
            )
            """;

    /**
     * One row per (source, partition): where that partition's discovery resumes. A
     * table of its own rather than columns on {@code rag_ingestion_sources},
     * because a source has as many cursors as partitions.
     */
    private static final String CREATE_CURSORS_TABLE = """
            CREATE TABLE IF NOT EXISTS rag_ingestion_cursors (
                source_id TEXT NOT NULL,
                partition_id TEXT NOT NULL,
                cursor_value TEXT NOT NULL,
                listing_started_at TIMESTAMP,
                updated_at TIMESTAMP NOT NULL,
                PRIMARY KEY (source_id, partition_id)
            )
            """;

    /**
     * What a source owes that its work queue cannot hold — see
     * {@link IIngestionStateStore#oweRemovals}.
     */
    private static final String CREATE_OWED_REMOVALS_TABLE = """
            CREATE TABLE IF NOT EXISTS rag_ingestion_owed_removals (
                source_id TEXT NOT NULL,
                kind VARCHAR(16) NOT NULL,
                removal_id TEXT NOT NULL,
                recorded_at TIMESTAMP NOT NULL,
                PRIMARY KEY (source_id, kind, removal_id)
            )
            """;

    /**
     * Removals of a removed source's content that were refused and are owed a retry
     * — see {@link IIngestionStateStore#recordPendingCleanup}. Its own table: rows
     * of {@code rag_ingestion_sources} go with {@link #purgeSource}.
     */
    private static final String CREATE_PENDING_CLEANUPS_TABLE = """
            CREATE TABLE IF NOT EXISTS rag_ingestion_pending_cleanups (
                cleanup_key TEXT PRIMARY KEY,
                rag_config_id TEXT NOT NULL,
                knowledge_base TEXT,
                source TEXT,
                recorded_at TIMESTAMP,
                destination TEXT,
                attempts INTEGER NOT NULL DEFAULT 0,
                last_attempt_at TIMESTAMP,
                vectors_removed BOOLEAN NOT NULL DEFAULT FALSE,
                record_id TEXT,
                state_generation TEXT,
                content_forgotten BOOLEAN NOT NULL DEFAULT FALSE
            )
            """;

    /**
     * Spend per source and calendar month (UTC). Not removed by a purge — see
     * {@code IIngestionStateStore#addSpend}.
     */
    private static final String CREATE_SPEND_TABLE = """
            CREATE TABLE IF NOT EXISTS rag_ingestion_spend (
                source_id TEXT NOT NULL,
                month CHAR(7) NOT NULL,
                usd DOUBLE PRECISION NOT NULL DEFAULT 0,
                PRIMARY KEY (source_id, month)
            )
            """;

    /**
     * The sweep's order — see {@link IIngestionStateStore#listPendingCleanups}.
     * {@code NULLS FIRST} spelled out: PostgreSQL sorts nulls last in ascending
     * order, which would leave the never-attempted records behind every refused
     * one.
     */
    private static final String PENDING_CLEANUP_SWEEP_ORDER = "last_attempt_at ASC NULLS FIRST, recorded_at ASC NULLS FIRST, cleanup_key";

    private static final String CREATE_PENDING_CLEANUPS_SWEEP_INDEX = "CREATE INDEX IF NOT EXISTS idx_ingestion_pending_cleanups_sweep "
            + "ON rag_ingestion_pending_cleanups (" + PENDING_CLEANUP_SWEEP_ORDER + ")";

    private static final String CREATE_PENDING_CLEANUPS_INDEX = "CREATE INDEX IF NOT EXISTS idx_ingestion_pending_cleanups_kb "
            + "ON rag_ingestion_pending_cleanups (rag_config_id, recorded_at)";

    private static final String CREATE_RUNS_SOURCE_INDEX = "CREATE INDEX IF NOT EXISTS idx_ingestion_runs_source ON rag_ingestion_runs (source_id, started_at DESC)";

    /** One in-flight run per source — see the class comment. */
    private static final String CREATE_ACTIVE_RUN_INDEX = "CREATE UNIQUE INDEX IF NOT EXISTS idx_ingestion_runs_active ON rag_ingestion_runs (source_id) "
            + "WHERE status = 'RUNNING'";

    /**
     * The fencing columns, added separately so a database created by an earlier
     * build of this schema gains them. {@code CREATE TABLE IF NOT EXISTS} is a
     * no-op against an existing table and would otherwise leave the fence silently
     * un-enforceable.
     */
    private static final String[] ADD_FENCING_COLUMNS = {
            "ALTER TABLE rag_ingestion_documents ADD COLUMN IF NOT EXISTS fencing_run_id VARCHAR(64)",
            "ALTER TABLE rag_ingestion_documents ADD COLUMN IF NOT EXISTS fencing_generation BIGINT",
            // What a document's chunks carry as their citation, so a rename is noticed.
            "ALTER TABLE rag_ingestion_documents ADD COLUMN IF NOT EXISTS citation_hash TEXT",
            "ALTER TABLE rag_ingestion_runs ADD COLUMN IF NOT EXISTS generation BIGINT NOT NULL DEFAULT 0",
            "ALTER TABLE rag_ingestion_runs ADD COLUMN IF NOT EXISTS stale_after TIMESTAMP",
            // Run detail the Manager shows; added the same way so an existing table
            // gains it.
            "ALTER TABLE rag_ingestion_runs ADD COLUMN IF NOT EXISTS documents_skipped INTEGER NOT NULL DEFAULT 0",
            "ALTER TABLE rag_ingestion_runs ADD COLUMN IF NOT EXISTS stop_reason VARCHAR(32)",
            "ALTER TABLE rag_ingestion_runs ADD COLUMN IF NOT EXISTS run_trigger VARCHAR(16)",
            // What an owed cleanup is pinned to, and how its retries went; added the
            // same way so a table created before them gains them.
            "ALTER TABLE rag_ingestion_pending_cleanups ADD COLUMN IF NOT EXISTS destination TEXT",
            "ALTER TABLE rag_ingestion_pending_cleanups ADD COLUMN IF NOT EXISTS attempts INTEGER NOT NULL DEFAULT 0",
            "ALTER TABLE rag_ingestion_pending_cleanups ADD COLUMN IF NOT EXISTS last_attempt_at TIMESTAMP",
            "ALTER TABLE rag_ingestion_pending_cleanups ADD COLUMN IF NOT EXISTS vectors_removed BOOLEAN NOT NULL DEFAULT FALSE",
            // A record's identity within its key, and the state generation its vectors
            // belong to. NULL on a row written before them: no id, and no generation,
            // which a purge reads as "state with no generation recorded".
            "ALTER TABLE rag_ingestion_pending_cleanups ADD COLUMN IF NOT EXISTS record_id TEXT",
            "ALTER TABLE rag_ingestion_pending_cleanups ADD COLUMN IF NOT EXISTS state_generation TEXT",
            // The keyed token of the person whose personal knowledge base is owed the
            // removal. NULL for any other, and on a row written before the column.
            "ALTER TABLE rag_ingestion_pending_cleanups ADD COLUMN IF NOT EXISTS erasure_token TEXT",
            // The source's content was forgotten for this record. The default is what an
            // earlier version, which does not name the column, inserts.
            "ALTER TABLE rag_ingestion_pending_cleanups ADD COLUMN IF NOT EXISTS content_forgotten BOOLEAN NOT NULL DEFAULT FALSE",
            // The generation of a source's state and where its vectors are. NULL on a
            // source whose state predates them — see IngestionPipeline for what a run
            // makes of that.
            "ALTER TABLE rag_ingestion_sources ADD COLUMN IF NOT EXISTS state_generation TEXT",
            "ALTER TABLE rag_ingestion_sources ADD COLUMN IF NOT EXISTS state_destination TEXT",
            // A source's resolved folder scope and the scope signature its last
            // reconciliation applied (Google Drive folder scoping).
            "ALTER TABLE rag_ingestion_sources ADD COLUMN IF NOT EXISTS resolved_scope TEXT",
            "ALTER TABLE rag_ingestion_sources ADD COLUMN IF NOT EXISTS scope_signature TEXT",
            // A run the embedding provider's rate limit stopped: how many documents it
            // left for later, and when the provider said it would take calls again.
            "ALTER TABLE rag_ingestion_runs ADD COLUMN IF NOT EXISTS documents_throttled INTEGER NOT NULL DEFAULT 0",
            "ALTER TABLE rag_ingestion_runs ADD COLUMN IF NOT EXISTS resume_after TIMESTAMP",
            // The work table (IngestionWorkQueue): what discovery listed and the drain
            // has not processed yet, on the document's own row. Every column is
            // nullable or defaulted, so a row written before it reads as "no work".
            "ALTER TABLE rag_ingestion_documents ADD COLUMN IF NOT EXISTS work_state VARCHAR(16)",
            "ALTER TABLE rag_ingestion_documents ADD COLUMN IF NOT EXISTS work_version BIGINT NOT NULL DEFAULT 0",
            "ALTER TABLE rag_ingestion_documents ADD COLUMN IF NOT EXISTS work_token TEXT",
            "ALTER TABLE rag_ingestion_documents ADD COLUMN IF NOT EXISTS work_payload TEXT",
            "ALTER TABLE rag_ingestion_documents ADD COLUMN IF NOT EXISTS not_before TIMESTAMP",
            "ALTER TABLE rag_ingestion_documents ADD COLUMN IF NOT EXISTS attempts INTEGER NOT NULL DEFAULT 0",
            "ALTER TABLE rag_ingestion_documents ADD COLUMN IF NOT EXISTS last_error TEXT",
            "ALTER TABLE rag_ingestion_documents ADD COLUMN IF NOT EXISTS claimed_by VARCHAR(64)",
            "ALTER TABLE rag_ingestion_documents ADD COLUMN IF NOT EXISTS claim_until TIMESTAMP",
            // Set while a claimed document is processed (IngestionWorkQueue.startWork).
            "ALTER TABLE rag_ingestion_documents ADD COLUMN IF NOT EXISTS work_started BOOLEAN NOT NULL DEFAULT FALSE",
            // The change feed: a source's cursor, the folder chain each document was
            // listed under (so a folder that leaves the scope finds its documents), and
            // what each run did with the feed.
            "ALTER TABLE rag_ingestion_sources ADD COLUMN IF NOT EXISTS change_cursor TEXT",
            "ALTER TABLE rag_ingestion_documents ADD COLUMN IF NOT EXISTS folder_chain TEXT",
            "ALTER TABLE rag_ingestion_runs ADD COLUMN IF NOT EXISTS change_feed VARCHAR(32)",
            "ALTER TABLE rag_ingestion_runs ADD COLUMN IF NOT EXISTS changes_seen INTEGER NOT NULL DEFAULT 0",
            // What a run did with media files.
            "ALTER TABLE rag_ingestion_runs ADD COLUMN IF NOT EXISTS media_segments INTEGER NOT NULL DEFAULT 0",
            "ALTER TABLE rag_ingestion_runs ADD COLUMN IF NOT EXISTS media_companion_failed INTEGER NOT NULL DEFAULT 0",
            "ALTER TABLE rag_ingestion_runs ADD COLUMN IF NOT EXISTS media_skipped INTEGER NOT NULL DEFAULT 0",
            "ALTER TABLE rag_ingestion_runs ADD COLUMN IF NOT EXISTS media_captions_pending INTEGER NOT NULL DEFAULT 0",
            "ALTER TABLE rag_ingestion_runs ADD COLUMN IF NOT EXISTS media_native_embeds INTEGER NOT NULL DEFAULT 0",
            "ALTER TABLE rag_ingestion_runs ADD COLUMN IF NOT EXISTS media_caption_calls INTEGER NOT NULL DEFAULT 0",
            // The runs that may have written a document's chunks, and the last_ingested_at
            // they were recorded with: a node of an earlier release moves that column and
            // not the list, which then no longer counts.
            "ALTER TABLE rag_ingestion_documents ADD COLUMN IF NOT EXISTS chunk_runs TEXT[]",
            "ALTER TABLE rag_ingestion_documents ADD COLUMN IF NOT EXISTS chunk_runs_at TIMESTAMP"};

    /** {@code chunk_runs} with one more run, cut to the newest {@code %d}. */
    private static final String APPEND_CHUNK_RUN = "(array_append(rag_ingestion_documents.chunk_runs, ?::text))"
            + "[GREATEST(1, COALESCE(cardinality(rag_ingestion_documents.chunk_runs), 0) + 2 - %d):]";

    /**
     * The claim's index: only rows with work to claim, by due time. Partial, so the
     * millions of rows with nothing pending cost it nothing.
     */
    private static final String CREATE_WORK_DUE_INDEX = "CREATE INDEX IF NOT EXISTS idx_ingestion_work_due_v2 "
            + "ON rag_ingestion_documents (source_id, not_before, document_id) "
            + "WHERE work_state IN ('PENDING', 'CLAIMED')";

    /**
     * The same, for queued deletions alone, which are claimed first. The token is a
     * literal here and in the claim, so the planner can match the index predicate.
     */
    private static final String IS_DELETION = "work_token = '" + DELETE_TOKEN + "'";

    private static final String CREATE_WORK_DELETE_INDEX = "CREATE INDEX IF NOT EXISTS idx_ingestion_work_delete "
            + "ON rag_ingestion_documents (source_id, not_before, document_id) "
            + "WHERE work_state IN ('PENDING', 'CLAIMED') AND " + IS_DELETION;

    /**
     * The documents under a folder, for a change feed's folder entry: containment
     * on the chain's ids rather than a pattern scan of every row of the source.
     */
    private static final String FOLDER_IDS = "string_to_array(btrim(folder_chain, '/'), '/')";

    private static final String CREATE_FOLDER_IDS_INDEX = "CREATE INDEX IF NOT EXISTS idx_ingestion_folder_chain "
            + "ON rag_ingestion_documents USING GIN ((" + FOLDER_IDS + ")) WHERE folder_chain IS NOT NULL";

    /** The index this replaces, without the claim's tiebreak column. */
    private static final String DROP_OLD_WORK_DUE_INDEX = "DROP INDEX IF EXISTS idx_ingestion_work_due";

    /** The longest error text a work row keeps. */
    private static final int MAX_WORK_ERROR_LENGTH = 1_000;

    private final Instance<DataSource> dataSourceInstance;
    private volatile boolean schemaInitialized;

    @Inject
    public PostgresIngestionStateStore(Instance<DataSource> dataSourceInstance) {
        this.dataSourceInstance = PostgresSanitizingDataSource.wrap(dataSourceInstance);
    }

    /**
     * Resolved lazily, never at construction: on a MongoDB deployment the
     * datasource bean is INACTIVE and resolving it during startup would abort the
     * boot of a deployment that never touches Postgres.
     */
    private Connection connection() throws SQLException {
        ensureSchema();
        return dataSourceInstance.get().getConnection();
    }

    synchronized void ensureSchema() {
        if (schemaInitialized) {
            return;
        }
        try {
            PostgresSchema.runOnce(dataSourceInstance.get(), "PostgresIngestionStateStore", statement -> {
                statement.execute(CREATE_DOCUMENTS_TABLE);
                statement.execute(CREATE_RUNS_TABLE);
                statement.execute(CREATE_SOURCES_TABLE);
                statement.execute(CREATE_CURSORS_TABLE);
                statement.execute(CREATE_SPEND_TABLE);
                statement.execute(CREATE_OWED_REMOVALS_TABLE);
                statement.execute(CREATE_PENDING_CLEANUPS_TABLE);
                statement.execute(CREATE_PENDING_CLEANUPS_INDEX);
                for (String alter : ADD_FENCING_COLUMNS) {
                    statement.execute(alter);
                }
                statement.execute(CREATE_RUNS_SOURCE_INDEX);
                statement.execute(CREATE_ACTIVE_RUN_INDEX);
                // After the columns it covers exist.
                statement.execute(CREATE_PENDING_CLEANUPS_SWEEP_INDEX);
                statement.execute(DROP_OLD_WORK_DUE_INDEX);
                statement.execute(CREATE_WORK_DUE_INDEX);
                statement.execute(CREATE_WORK_DELETE_INDEX);
                statement.execute(CREATE_FOLDER_IDS_INDEX);
            });
            schemaInitialized = true;
        } catch (SQLException e) {
            // Thrown, not only logged: carrying on would fail every later call on a
            // missing table, with an error that no longer says why.
            throw new IngestionStateStoreException("Failed to create the rag_ingestion schema", e);
        }
    }

    @Override
    public Optional<DocumentState> lookup(String sourceId, String documentId) {
        if (sourceId == null || documentId == null) {
            return Optional.empty();
        }
        String sql = "SELECT * FROM rag_ingestion_documents WHERE source_id = ? AND document_id = ?";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, sourceId);
            statement.setString(2, documentId);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() ? Optional.of(toDocumentState(resultSet)) : Optional.empty();
            }
        } catch (SQLException e) {
            // Never swallowed: an empty answer here means "never ingested", so the
            // page is re-embedded and re-billed on every run while the database is
            // unwell, and the operator sees a healthy-looking run.
            throw new IngestionStateStoreException("Failed to look up ingestion state", e);
        }
    }

    @Override
    public void recordIngested(String sourceId, String documentId, String contentHash,
                               String etag, String lastModified, String runId, String citationHash) {

        // first_ingested_at is only written on insert, so re-ingesting a changed
        // page keeps the date it first entered the knowledge base.
        //
        // The WHERE on DO UPDATE is the fence, applied by the same statement as the
        // write: a row owned by another run is left exactly as it is. Zero affected
        // rows can mean nothing else here — an insert affects one row, and a
        // conflict without the fence affects one too.
        String sql = """
                INSERT INTO rag_ingestion_documents
                    (source_id, document_id, content_hash, etag, last_modified,
                     first_ingested_at, last_ingested_at, last_run_id, missed_runs, tombstoned,
                     fencing_run_id, citation_hash, chunk_runs, chunk_runs_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0, FALSE, ?, ?, ARRAY[?::text], ?)
                ON CONFLICT (source_id, document_id) DO UPDATE SET
                    content_hash = EXCLUDED.content_hash,
                    etag = EXCLUDED.etag,
                    last_modified = EXCLUDED.last_modified,
                    last_ingested_at = EXCLUDED.last_ingested_at,
                    last_run_id = EXCLUDED.last_run_id,
                    missed_runs = 0,
                    tombstoned = FALSE,
                    citation_hash = EXCLUDED.citation_hash,
                    chunk_runs = %s,
                    chunk_runs_at = EXCLUDED.chunk_runs_at
                WHERE rag_ingestion_documents.fencing_run_id = EXCLUDED.fencing_run_id
                """.formatted(APPEND_CHUNK_RUN.formatted(KEPT_CHUNK_RUNS));
        Timestamp now = Timestamp.from(Instant.now());
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, sourceId);
            statement.setString(2, documentId);
            statement.setString(3, contentHash);
            statement.setString(4, etag);
            statement.setString(5, lastModified);
            statement.setTimestamp(6, now);
            statement.setTimestamp(7, now);
            statement.setString(8, runId);
            statement.setString(9, runId);
            statement.setString(10, citationHash);
            statement.setString(11, runId);
            statement.setTimestamp(12, now);
            statement.setString(13, runId);
            if (statement.executeUpdate() == 0) {
                fenced("record an ingested document", sourceId, documentId, runId);
            }
        } catch (SQLException e) {
            // Losing this write means the document is embedded again next run, and
            // the run after that, for as long as the failure lasts.
            throw new IngestionStateStoreException("Failed to record an ingested document", e);
        }
    }

    @Override
    public void recordCitation(String sourceId, String documentId, String runId, String citationHash) {
        String sql = """
                UPDATE rag_ingestion_documents
                   SET citation_hash = ?
                 WHERE source_id = ? AND document_id = ? AND fencing_run_id = ?
                """;
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, citationHash);
            statement.setString(2, sourceId);
            statement.setString(3, documentId);
            statement.setString(4, runId);
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to record a document's citation", e);
        }
    }

    @Override
    public void recordSeen(String sourceId, String documentId, String runId) {
        String sql = """
                UPDATE rag_ingestion_documents
                   SET last_run_id = ?, missed_runs = 0, tombstoned = FALSE
                 WHERE source_id = ? AND document_id = ? AND fencing_run_id = ?
                """;
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, runId);
            statement.setString(2, sourceId);
            statement.setString(3, documentId);
            statement.setString(4, runId);
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to record a seen document", e);
        }
    }

    @Override
    public void recordSeen(String sourceId, String documentId, String runId, String etag, String lastModified) {
        // The validators only while the row still records what was embedded: once
        // invalidateContent has cleared the hash, a run that read the row before that
        // must not put back validators that would let the next request come back 304
        // for a document whose chunks are gone.
        String sql = """
                UPDATE rag_ingestion_documents
                   SET last_run_id = ?, missed_runs = 0, tombstoned = FALSE,
                       etag = CASE WHEN content_hash IS NULL THEN etag ELSE ? END,
                       last_modified = CASE WHEN content_hash IS NULL THEN last_modified ELSE ? END
                 WHERE source_id = ? AND document_id = ? AND fencing_run_id = ?
                """;
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, runId);
            statement.setString(2, etag);
            statement.setString(3, lastModified);
            statement.setString(4, sourceId);
            statement.setString(5, documentId);
            statement.setString(6, runId);
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to record a seen document", e);
        }
    }

    @Override
    public void recordUnreachable(String sourceId, String documentId, String runId) {
        // Only the run marker — see the interface. The miss counter and the
        // tombstone flag stay as they are.
        String sql = """
                UPDATE rag_ingestion_documents
                   SET last_run_id = ?
                 WHERE source_id = ? AND document_id = ? AND fencing_run_id = ?
                """;
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, runId);
            statement.setString(2, sourceId);
            statement.setString(3, documentId);
            statement.setString(4, runId);
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to record an unreachable document", e);
        }
    }

    @Override
    public List<DocumentState> bumpAndFindMissing(String sourceId, String runId, int missedRunsThreshold) {
        int threshold = Math.max(1, missedRunsThreshold);
        List<DocumentState> gone = new ArrayList<>();

        // Both statements are fenced on fencing_run_id: a superseded run raises
        // nobody's miss counter and tombstones nobody, so it deletes no vectors.
        String bump = """
                UPDATE rag_ingestion_documents
                   SET missed_runs = missed_runs + 1
                 WHERE source_id = ? AND tombstoned = FALSE AND fencing_run_id = ?
                   AND (last_run_id IS DISTINCT FROM ?)
                """;
        String find = """
                SELECT * FROM rag_ingestion_documents
                 WHERE source_id = ? AND tombstoned = FALSE AND fencing_run_id = ?
                   AND (last_run_id IS DISTINCT FROM ?)
                   AND missed_runs >= ?
                """;
        try (Connection connection = connection()) {
            try (PreparedStatement statement = connection.prepareStatement(bump)) {
                statement.setString(1, sourceId);
                statement.setString(2, runId);
                statement.setString(3, runId);
                statement.executeUpdate();
            }
            try (PreparedStatement statement = connection.prepareStatement(find)) {
                statement.setString(1, sourceId);
                statement.setString(2, runId);
                statement.setString(3, runId);
                statement.setInt(4, threshold);
                try (ResultSet resultSet = statement.executeQuery()) {
                    while (resultSet.next()) {
                        gone.add(toDocumentState(resultSet));
                    }
                }
            }
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to reconcile missing documents", e);
        }
        return gone;
    }

    @Override
    public void recordContentVersion(String sourceId, String documentId, String runId, String contentHash, String etag,
                                     String lastModified) {
        String sql = """
                UPDATE rag_ingestion_documents
                   SET content_hash = ?, etag = ?, last_modified = ?
                 WHERE source_id = ? AND document_id = ? AND fencing_run_id = ?
                """;
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, contentHash);
            statement.setString(2, etag);
            statement.setString(3, lastModified);
            statement.setString(4, sourceId);
            statement.setString(5, documentId);
            statement.setString(6, runId);
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to record a document's content version", e);
        }
    }

    @Override
    public void markTombstoned(String sourceId, String runId, List<String> documentIds) {
        if (documentIds == null || documentIds.isEmpty()) {
            return;
        }
        String sql = "UPDATE rag_ingestion_documents SET tombstoned = TRUE "
                + "WHERE source_id = ? AND document_id = ? AND fencing_run_id = ?";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            for (String documentId : documentIds) {
                statement.setString(1, sourceId);
                statement.setString(2, documentId);
                statement.setString(3, runId);
                statement.addBatch();
            }
            statement.executeBatch();
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to tombstone documents", e);
        }
    }

    @Override
    public Optional<Set<String>> chunkRuns(String sourceId, String documentId) {
        String sql = "SELECT chunk_runs FROM rag_ingestion_documents WHERE source_id = ? AND document_id = ? "
                + "AND chunk_runs_at = last_ingested_at";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, sourceId);
            statement.setString(2, documentId);
            try (ResultSet resultSet = statement.executeQuery()) {
                Array runs = resultSet.next() ? resultSet.getArray(1) : null;
                return runs == null ? Optional.empty() : Optional.of(Set.copyOf(Arrays.asList((String[]) runs.getArray())));
            }
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to read the runs that wrote a document", e);
        }
    }

    @Override
    public void startPublishing(String sourceId, String documentId, String runId) {
        String sql = "UPDATE rag_ingestion_documents SET content_hash = NULL, etag = NULL, last_modified = NULL, "
                + "chunk_runs_at = CASE WHEN cardinality(chunk_runs) >= " + MAX_CHUNK_RUNS + " THEN NULL ELSE chunk_runs_at END, "
                + "chunk_runs = " + APPEND_CHUNK_RUN.formatted(MAX_CHUNK_RUNS) + " "
                + "WHERE source_id = ? AND document_id = ? AND fencing_run_id = ?";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, runId);
            statement.setString(2, sourceId);
            statement.setString(3, documentId);
            statement.setString(4, runId);
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to record that a document is being published", e);
        }
    }

    @Override
    public boolean oweRemovals(String sourceId, String runId, List<OwedRemoval> removals) {
        IIngestionStateStore.requireFenceFor(runId, removals);
        // The run row FOR SHARE, as saveCursor's fence: a reap waits for the insert, or
        // has already made the run not RUNNING.
        String fence = "SELECT 1 FROM rag_ingestion_runs WHERE run_id = ? AND source_id = ? AND status = 'RUNNING' FOR SHARE";
        String insert = """
                INSERT INTO rag_ingestion_owed_removals (source_id, kind, removal_id, recorded_at)
                SELECT ?, ?, ?, ?
                 WHERE (SELECT COUNT(*) FROM rag_ingestion_owed_removals WHERE source_id = ?) < ?
                    OR EXISTS (SELECT 1 FROM rag_ingestion_owed_removals WHERE source_id = ? AND kind = ? AND removal_id = ?)
                ON CONFLICT (source_id, kind, removal_id) DO UPDATE SET recorded_at = EXCLUDED.recorded_at
                """;
        try (Connection connection = connection()) {
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                if (runId != null) {
                    try (PreparedStatement statement = connection.prepareStatement(fence)) {
                        statement.setString(1, runId);
                        statement.setString(2, sourceId);
                        try (ResultSet rows = statement.executeQuery()) {
                            if (!rows.next()) {
                                connection.rollback();
                                return false;
                            }
                        }
                    }
                }
                boolean all = true;
                try (PreparedStatement statement = connection.prepareStatement(insert)) {
                    for (OwedRemoval removal : removals) {
                        statement.setString(1, sourceId);
                        statement.setString(2, removal.kind().name());
                        statement.setString(3, removal.id());
                        statement.setTimestamp(4, Timestamp.from(Instant.now()));
                        statement.setString(5, sourceId);
                        statement.setInt(6, MAX_OWED_REMOVALS);
                        statement.setString(7, sourceId);
                        statement.setString(8, removal.kind().name());
                        statement.setString(9, removal.id());
                        all &= statement.executeUpdate() > 0;
                    }
                }
                connection.commit();
                return all;
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to record the removals a source owes", e);
        }
    }

    @Override
    public List<OwedRemoval> owedRemovals(String sourceId) {
        String sql = "SELECT kind, removal_id FROM rag_ingestion_owed_removals WHERE source_id = ? ORDER BY recorded_at, removal_id";
        List<OwedRemoval> owed = new ArrayList<>();
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, sourceId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    owed.add(new OwedRemoval(OwedRemoval.Kind.valueOf(rows.getString(1)), rows.getString(2)));
                }
            }
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to read the removals a source owes", e);
        }
        return owed;
    }

    @Override
    public void settleOwedRemovals(String sourceId, String runId, List<OwedRemoval> removals) {
        if (removals.isEmpty()) {
            return;
        }
        // The run row FOR SHARE, as oweRemovals: without the lock a run reaped while
        // this waits still reads as RUNNING, and the delete takes the record its
        // successor has just written again.
        String fence = "SELECT 1 FROM rag_ingestion_runs WHERE run_id = ? AND source_id = ? AND status = 'RUNNING' FOR SHARE";
        String delete = "DELETE FROM rag_ingestion_owed_removals WHERE source_id = ? AND kind = ? AND removal_id = ?";
        try (Connection connection = connection()) {
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                try (PreparedStatement statement = connection.prepareStatement(fence)) {
                    statement.setString(1, runId);
                    statement.setString(2, sourceId);
                    try (ResultSet rows = statement.executeQuery()) {
                        if (!rows.next()) {
                            connection.rollback();
                            return;
                        }
                    }
                }
                try (PreparedStatement statement = connection.prepareStatement(delete)) {
                    for (OwedRemoval removal : removals) {
                        statement.setString(1, sourceId);
                        statement.setString(2, removal.kind().name());
                        statement.setString(3, removal.id());
                        statement.addBatch();
                    }
                    statement.executeBatch();
                }
                connection.commit();
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to settle the removals a source owes", e);
        }
    }

    @Override
    public void invalidateContent(String sourceId) {
        // Cursors first, so a crash in between leaves a full listing that re-checks
        // documents, never a cursor that resumes past forgotten hashes.
        clearCursors(sourceId);
        String sql = """
                UPDATE rag_ingestion_documents
                   SET content_hash = NULL, etag = NULL, last_modified = NULL, chunk_runs_at = NULL
                 WHERE source_id = ?
                """;
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, sourceId);
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to invalidate a source's content", e);
        }
    }

    @Override
    public Optional<String> storeFingerprint(String sourceId) {
        String sql = "SELECT store_fingerprint FROM rag_ingestion_sources WHERE source_id = ?";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, sourceId);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() ? Optional.ofNullable(resultSet.getString(1)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to read a source's store fingerprint", e);
        }
    }

    @Override
    public void recordStoreFingerprint(String sourceId, String fingerprint) {
        String sql = """
                INSERT INTO rag_ingestion_sources (source_id, store_fingerprint, updated_at)
                VALUES (?, ?, ?)
                ON CONFLICT (source_id) DO UPDATE SET
                    store_fingerprint = EXCLUDED.store_fingerprint,
                    updated_at = EXCLUDED.updated_at
                """;
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, sourceId);
            statement.setString(2, fingerprint);
            statement.setTimestamp(3, Timestamp.from(Instant.now()));
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to record a source's store fingerprint", e);
        }
    }

    @Override
    public double monthlySpend(String sourceId, YearMonth month) {
        String sql = "SELECT usd FROM rag_ingestion_spend WHERE source_id = ? AND month = ?";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, sourceId);
            statement.setString(2, month.toString());
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() ? resultSet.getDouble("usd") : 0.0;
            }
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to read a source's spend", e);
        }
    }

    @Override
    public void addSpend(String sourceId, YearMonth month, double usd) {
        if (!(usd > 0) || !Double.isFinite(usd)) {
            return;
        }
        // One statement: two instances adding at once both land.
        String sql = """
                INSERT INTO rag_ingestion_spend (source_id, month, usd) VALUES (?, ?, ?)
                ON CONFLICT (source_id, month) DO UPDATE SET usd = rag_ingestion_spend.usd + EXCLUDED.usd
                """;
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, sourceId);
            statement.setString(2, month.toString());
            statement.setDouble(3, usd);
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to record a source's spend", e);
        }
    }

    @Override
    public List<PartitionCursor> cursors(String sourceId) {
        String sql = "SELECT * FROM rag_ingestion_cursors WHERE source_id = ?";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, sourceId);
            List<PartitionCursor> cursors = new ArrayList<>();
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    cursors.add(new PartitionCursor(resultSet.getString("partition_id"),
                            resultSet.getString("cursor_value"),
                            toInstant(resultSet.getTimestamp("listing_started_at")),
                            toInstant(resultSet.getTimestamp("updated_at"))));
                }
            }
            return cursors;
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to read a source's cursors", e);
        }
    }

    @Override
    public boolean saveCursor(String sourceId, String partitionId, String cursor, Instant listingStartedAt,
                              String runId) {
        if (cursor == null || cursor.length() > MAX_CURSOR_LENGTH || runId == null) {
            return false;
        }
        // Fenced in the statement itself, the insert included: the row is written only
        // while the run is still the source's RUNNING one. The run row is taken FOR
        // SHARE, as in recordStateGeneration: the reaper's update then waits for this
        // insert, or this statement re-reads the row after the reap and matches
        // nothing. A plain EXISTS would read the snapshot and let a reaped run's cursor
        // land.
        String sql = """
                INSERT INTO rag_ingestion_cursors
                    (source_id, partition_id, cursor_value, listing_started_at, updated_at)
                SELECT ?::text, ?::text, ?::text, CAST(? AS TIMESTAMP), CAST(? AS TIMESTAMP)
                  FROM rag_ingestion_runs
                 WHERE run_id = ? AND source_id = ? AND status = 'RUNNING' FOR SHARE
                ON CONFLICT (source_id, partition_id) DO UPDATE SET
                    cursor_value = EXCLUDED.cursor_value,
                    listing_started_at = EXCLUDED.listing_started_at,
                    updated_at = EXCLUDED.updated_at
                """;
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, sourceId);
            statement.setString(2, partitionId);
            statement.setString(3, cursor);
            statement.setTimestamp(4, listingStartedAt == null ? null : Timestamp.from(listingStartedAt));
            statement.setTimestamp(5, Timestamp.from(Instant.now()));
            statement.setString(6, runId);
            statement.setString(7, sourceId);
            return statement.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to store a cursor", e);
        }
    }

    @Override
    public boolean recordStoreFingerprintUnderClaim(String sourceId, String fingerprint, String claimSourceId, String claimId) {
        String sql = """
                INSERT INTO rag_ingestion_sources (source_id, store_fingerprint, updated_at)
                SELECT ?::text, ?::text, ?::timestamp FROM rag_ingestion_runs WHERE run_id = ? AND source_id = ? AND status = 'RUNNING' FOR SHARE
                ON CONFLICT (source_id) DO UPDATE SET
                    store_fingerprint = EXCLUDED.store_fingerprint,
                    updated_at = EXCLUDED.updated_at
                """;
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, sourceId);
            statement.setString(2, fingerprint);
            statement.setTimestamp(3, Timestamp.from(Instant.now()));
            statement.setString(4, claimId);
            statement.setString(5, claimSourceId);
            return statement.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to record a source's store fingerprint", e);
        }
    }

    @Override
    public boolean clearCursorOwnedBy(String sourceId, String partitionId, String runId) {
        if (runId == null) {
            return false;
        }
        // The run row is taken FOR SHARE first, so a reap either waits for the delete
        // or has already made the run not RUNNING, and then nothing is deleted.
        String fence = "SELECT 1 FROM rag_ingestion_runs WHERE run_id = ? AND source_id = ? AND status = 'RUNNING' FOR SHARE";
        String delete = "DELETE FROM rag_ingestion_cursors WHERE source_id = ? AND partition_id = ?";
        try (Connection connection = connection()) {
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                boolean owned;
                try (PreparedStatement statement = connection.prepareStatement(fence)) {
                    statement.setString(1, runId);
                    statement.setString(2, sourceId);
                    try (ResultSet rows = statement.executeQuery()) {
                        owned = rows.next();
                    }
                }
                if (owned) {
                    try (PreparedStatement statement = connection.prepareStatement(delete)) {
                        statement.setString(1, sourceId);
                        statement.setString(2, partitionId);
                        statement.executeUpdate();
                    }
                }
                connection.commit();
                return owned;
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to clear a cursor", e);
        }
    }

    @Override
    public void clearCursor(String sourceId, String partitionId) {
        String sql = "DELETE FROM rag_ingestion_cursors WHERE source_id = ? AND partition_id = ?";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, sourceId);
            statement.setString(2, partitionId);
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to clear a cursor", e);
        }
    }

    @Override
    public void clearCursors(String sourceId) {
        String sql = "DELETE FROM rag_ingestion_cursors WHERE source_id = ?";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, sourceId);
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to clear a source's cursors", e);
        }
    }

    @Override
    public boolean clearCursorsOwnedBy(String sourceId, String runId) {
        if (runId == null) {
            return false;
        }
        // The fence saveCursor applies, in one transaction: the run row is taken FOR
        // SHARE first, so a reap either waits for the delete or has already made the
        // run not RUNNING, and then nothing is deleted.
        String fence = "SELECT 1 FROM rag_ingestion_runs WHERE run_id = ? AND source_id = ? AND status = 'RUNNING' FOR SHARE";
        String delete = "DELETE FROM rag_ingestion_cursors WHERE source_id = ?";
        try (Connection connection = connection()) {
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                boolean owned;
                try (PreparedStatement statement = connection.prepareStatement(fence)) {
                    statement.setString(1, runId);
                    statement.setString(2, sourceId);
                    try (ResultSet rows = statement.executeQuery()) {
                        owned = rows.next();
                    }
                }
                if (owned) {
                    try (PreparedStatement statement = connection.prepareStatement(delete)) {
                        statement.setString(1, sourceId);
                        statement.executeUpdate();
                    }
                }
                connection.commit();
                return owned;
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to clear a source's cursors", e);
        }
    }

    @Override
    public Optional<String> resolvedScope(String sourceId) {
        return readSourceColumn(sourceId, "resolved_scope", "resolved scope");
    }

    @Override
    public void recordResolvedScope(String sourceId, String resolvedScope) {
        writeSourceColumn(sourceId, "resolved_scope", resolvedScope, "resolved scope");
    }

    @Override
    public Optional<String> scopeSignature(String sourceId) {
        return readSourceColumn(sourceId, "scope_signature", "scope signature");
    }

    @Override
    public void recordScopeSignature(String sourceId, String signature) {
        writeSourceColumn(sourceId, "scope_signature", signature, "scope signature");
    }

    @Override
    public Optional<String> changeCursor(String sourceId) {
        return readSourceColumn(sourceId, "change_cursor", "change cursor");
    }

    @Override
    public boolean recordChangeCursor(String sourceId, String expected, String cursor) {
        // A compare-and-set: the insert covers a source with no row yet, the
        // conditional update every other case.
        String sql = """
                INSERT INTO rag_ingestion_sources (source_id, change_cursor, updated_at) VALUES (?, ?, ?)
                ON CONFLICT (source_id) DO UPDATE SET change_cursor = EXCLUDED.change_cursor,
                       updated_at = EXCLUDED.updated_at
                 WHERE rag_ingestion_sources.change_cursor IS NULL
                """;
        if (expected != null) {
            sql = """
                    UPDATE rag_ingestion_sources SET change_cursor = ?, updated_at = ?
                     WHERE source_id = ? AND change_cursor = ?
                    """;
        }
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            Timestamp now = Timestamp.from(Instant.now());
            if (expected == null) {
                statement.setString(1, sourceId);
                statement.setString(2, cursor);
                statement.setTimestamp(3, now);
            } else {
                statement.setString(1, cursor);
                statement.setTimestamp(2, now);
                statement.setString(3, sourceId);
                statement.setString(4, expected);
            }
            return statement.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to record a source's change cursor", e);
        }
    }

    @Override
    public List<FolderMember> documentsUnderFolder(String sourceId, String folderId, String afterDocumentId,
                                                   int limit) {
        List<FolderMember> members = new ArrayList<>();
        if (folderId == null || folderId.isEmpty()) {
            return members;
        }
        // Containment on the id array, which the expression index serves; ids are
        // compared whole, so no pattern escaping is needed.
        String sql = """
                SELECT document_id, folder_chain, work_state, work_token FROM rag_ingestion_documents
                 WHERE folder_chain IS NOT NULL AND %s @> ARRAY[?]::text[] AND source_id = ?
                   AND (tombstoned = FALSE OR work_state IN ('PENDING', 'CLAIMED', 'POISON'))
                   AND document_id > ?
                 ORDER BY document_id
                 LIMIT ?
                """.formatted(FOLDER_IDS);
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, folderId);
            statement.setString(2, sourceId);
            statement.setString(3, afterDocumentId == null ? "" : afterDocumentId);
            statement.setInt(4, Math.max(1, limit));
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    members.add(new FolderMember(resultSet.getString(1), resultSet.getString(2),
                            deletionPending(resultSet.getString(3), resultSet.getString(4))));
                }
            }
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to read the documents under a folder", e);
        }
        return members;
    }

    /** Whether a row's work, read from its columns, is a queued deletion. */
    private static boolean deletionPending(String workState, String workToken) {
        // A poisoned deletion counts: a retry re-arms it unchanged, so a restored file
        // must be queued over it.
        return ("PENDING".equals(workState) || "CLAIMED".equals(workState) || "POISON".equals(workState))
                && DELETE_TOKEN.equals(workToken);
    }

    @Override
    public void recordFolderChain(String sourceId, String documentId, String runId, String folderChain) {
        String sql = """
                UPDATE rag_ingestion_documents SET folder_chain = ?
                 WHERE source_id = ? AND document_id = ? AND fencing_run_id = ?
                """;
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, folderChain);
            statement.setString(2, sourceId);
            statement.setString(3, documentId);
            statement.setString(4, runId);
            if (statement.executeUpdate() == 0) {
                fenced("record a folder chain", sourceId, documentId, runId);
            }
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to record a document's folder chain", e);
        }
    }

    /**
     * @param column
     *            one of this class's own column names, never caller input
     */
    private Optional<String> readSourceColumn(String sourceId, String column, String what) {
        String sql = "SELECT " + column + " FROM rag_ingestion_sources WHERE source_id = ?";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, sourceId);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() ? Optional.ofNullable(resultSet.getString(1)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to read a source's " + what, e);
        }
    }

    /**
     * @param column
     *            one of this class's own column names, never caller input
     */
    private void writeSourceColumn(String sourceId, String column, String value, String what) {
        String sql = "INSERT INTO rag_ingestion_sources (source_id, " + column + ", updated_at) VALUES (?, ?, ?) "
                + "ON CONFLICT (source_id) DO UPDATE SET " + column + " = EXCLUDED." + column
                + ", updated_at = EXCLUDED.updated_at";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, sourceId);
            statement.setString(2, value);
            statement.setTimestamp(3, Timestamp.from(Instant.now()));
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to record a source's " + what, e);
        }
    }

    @Override
    public boolean recordStoreFingerprintIfAbsent(String sourceId, String fingerprint) {
        String sql = """
                INSERT INTO rag_ingestion_sources (source_id, store_fingerprint, updated_at)
                VALUES (?, ?, ?)
                ON CONFLICT (source_id) DO UPDATE SET
                    store_fingerprint = EXCLUDED.store_fingerprint,
                    updated_at = EXCLUDED.updated_at
                WHERE rag_ingestion_sources.store_fingerprint IS NULL OR rag_ingestion_sources.store_fingerprint = ''
                """;
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, sourceId);
            statement.setString(2, fingerprint);
            statement.setTimestamp(3, Timestamp.from(Instant.now()));
            return statement.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to record a source's store fingerprint", e);
        }
    }

    @Override
    public Optional<StateGeneration> stateGeneration(String sourceId) {
        String sql = "SELECT state_generation, state_destination FROM rag_ingestion_sources WHERE source_id = ?";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, sourceId);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next() || resultSet.getString(1) == null) {
                    return Optional.empty();
                }
                return Optional.of(new StateGeneration(resultSet.getString(1), resultSet.getString(2)));
            }
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to read a source's state generation", e);
        }
    }

    @Override
    public void recordStateGeneration(String sourceId, StateGeneration generation) {
        String sql = """
                INSERT INTO rag_ingestion_sources (source_id, state_generation, state_destination, updated_at)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (source_id) DO UPDATE SET
                    state_generation = EXCLUDED.state_generation,
                    state_destination = EXCLUDED.state_destination,
                    updated_at = EXCLUDED.updated_at
                """;
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, sourceId);
            statement.setString(2, generation.generation());
            statement.setString(3, generation.destination());
            statement.setTimestamp(4, Timestamp.from(Instant.now()));
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to record a source's state generation", e);
        }
    }

    /**
     * One statement: the row is written from a {@code SELECT} of the claim's
     * {@code RUNNING} run row taken {@code FOR SHARE}, so the reaper's equally
     * conditional {@code UPDATE} of that row waits for this write and a reaped
     * claim writes nothing.
     */
    @Override
    public boolean recordStateGeneration(String sourceId, StateGeneration generation, String runId) {
        String sql = """
                INSERT INTO rag_ingestion_sources (source_id, state_generation, state_destination, updated_at)
                SELECT ?::text, ?::text, ?::text, ?::timestamp FROM rag_ingestion_runs WHERE run_id = ? AND source_id = ? AND status = 'RUNNING' FOR SHARE
                ON CONFLICT (source_id) DO UPDATE SET
                    state_generation = EXCLUDED.state_generation,
                    state_destination = EXCLUDED.state_destination,
                    updated_at = EXCLUDED.updated_at
                """;
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, sourceId);
            statement.setString(2, generation.generation());
            statement.setString(3, generation.destination());
            statement.setTimestamp(4, Timestamp.from(Instant.now()));
            statement.setString(5, runId);
            statement.setString(6, sourceId);
            return statement.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to record a source's state generation", e);
        }
    }

    /**
     * One transaction. The claim's run row is locked first ({@code FOR UPDATE}), so
     * the reaper cannot fail it — and no replacement can claim the source — until
     * the purge has committed or rolled back; the per-source row is locked before
     * its generation is compared. The statements are the same, and in the same
     * order, as on MongoDB. Because both rows are locked until the commit, no run
     * can write the per-source row between the checks and its delete, so unlike
     * MongoDB this needs no ownership token on the row.
     */
    @Override
    public PurgeOutcome purgeSourceGeneration(String sourceId, String expectedGeneration, String claimId) {
        try (Connection connection = connection()) {
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                PurgeOutcome outcome = purgeGeneration(connection, sourceId, expectedGeneration, claimId);
                if (outcome == PurgeOutcome.PURGED) {
                    connection.commit();
                } else {
                    connection.rollback();
                }
                return outcome;
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to purge a generation of a source's state", e);
        }
    }

    private static PurgeOutcome purgeGeneration(Connection connection, String sourceId, String expectedGeneration, String claimId)
            throws SQLException {
        long claimSequence;
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT generation FROM rag_ingestion_runs WHERE run_id = ? AND source_id = ? AND status = 'RUNNING' FOR UPDATE")) {
            statement.setString(1, claimId);
            statement.setString(2, sourceId);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    return PurgeOutcome.CLAIM_LOST;
                }
                claimSequence = resultSet.getLong(1);
            }
        }
        String current = null;
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT state_generation FROM rag_ingestion_sources WHERE source_id = ? FOR UPDATE")) {
            statement.setString(1, sourceId);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (resultSet.next()) {
                    current = resultSet.getString(1);
                }
            }
        }
        if (!Objects.equals(current, expectedGeneration)) {
            return PurgeOutcome.NOT_CURRENT;
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM rag_ingestion_documents WHERE source_id = ? AND fencing_run_id = ?")) {
            statement.setString(1, sourceId);
            statement.setString(2, claimId);
            statement.executeUpdate();
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM rag_ingestion_runs WHERE source_id = ? AND generation < ?")) {
            statement.setString(1, sourceId);
            statement.setLong(2, claimSequence);
            statement.executeUpdate();
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM rag_ingestion_sources WHERE source_id = ? AND state_generation IS NOT DISTINCT FROM ?")) {
            statement.setString(1, sourceId);
            statement.setString(2, expectedGeneration);
            statement.executeUpdate();
        }
        try (PreparedStatement statement = connection.prepareStatement("DELETE FROM rag_ingestion_owed_removals WHERE source_id = ?")) {
            statement.setString(1, sourceId);
            statement.executeUpdate();
        }
        // In the same transaction: a cursor vouches for the state just purged, and kept
        // it would resume a change feed over an empty source.
        try (PreparedStatement statement = connection.prepareStatement("DELETE FROM rag_ingestion_cursors WHERE source_id = ?")) {
            statement.setString(1, sourceId);
            statement.executeUpdate();
        }
        return PurgeOutcome.PURGED;
    }

    @Override
    public void recordPendingCleanup(PendingCleanup cleanup) {
        String sql = """
                INSERT INTO rag_ingestion_pending_cleanups (cleanup_key, rag_config_id, knowledge_base, source, recorded_at,
                    destination, attempts, last_attempt_at, vectors_removed, record_id, state_generation, erasure_token,
                    content_forgotten)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (cleanup_key) DO UPDATE SET
                    rag_config_id = EXCLUDED.rag_config_id,
                    knowledge_base = EXCLUDED.knowledge_base,
                    source = EXCLUDED.source,
                    recorded_at = EXCLUDED.recorded_at,
                    destination = EXCLUDED.destination,
                    attempts = EXCLUDED.attempts,
                    last_attempt_at = EXCLUDED.last_attempt_at,
                    vectors_removed = EXCLUDED.vectors_removed,
                    record_id = EXCLUDED.record_id,
                    state_generation = EXCLUDED.state_generation,
                    content_forgotten = EXCLUDED.content_forgotten,
                    erasure_token = COALESCE(EXCLUDED.erasure_token, rag_ingestion_pending_cleanups.erasure_token)
                """;
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, cleanup.cleanupKey());
            statement.setString(2, cleanup.ragConfigId());
            statement.setString(3, cleanup.knowledgeBase());
            statement.setString(4, cleanup.source());
            statement.setTimestamp(5, Timestamp.from(cleanup.recordedAt()));
            statement.setString(6, cleanup.destination());
            statement.setInt(7, cleanup.attempts());
            statement.setTimestamp(8, cleanup.lastAttemptAt() == null ? null : Timestamp.from(cleanup.lastAttemptAt()));
            statement.setBoolean(9, cleanup.vectorsRemoved());
            statement.setString(10, cleanup.recordId());
            statement.setString(11, cleanup.stateGeneration());
            statement.setString(12, cleanup.erasureToken());
            statement.setBoolean(13, cleanup.contentForgotten());
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to record a pending cleanup", e);
        }
    }

    @Override
    public Optional<PendingCleanup> pendingCleanup(String cleanupKey) {
        String sql = "SELECT * FROM rag_ingestion_pending_cleanups WHERE cleanup_key = ?";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, cleanupKey);
            return readPendingCleanups(statement).stream().findFirst();
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to read a pending cleanup", e);
        }
    }

    @Override
    public boolean notePendingCleanupAttempt(PendingCleanup cleanup, Instant at) {
        // An UPDATE, never an upsert: a record another retry cleared stays cleared.
        // attempts + 1, so two retries noting at once both count; vectors_removed is
        // not written, so a retry that read the record before another acknowledged
        // the vectors cannot take the acknowledgment back.
        String sql = """
                UPDATE rag_ingestion_pending_cleanups
                   SET knowledge_base = ?, source = ?, destination = COALESCE(destination, ?), attempts = attempts + 1,
                       last_attempt_at = ?
                 WHERE cleanup_key = ? AND record_id IS NOT DISTINCT FROM ?
                """;
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, cleanup.knowledgeBase());
            statement.setString(2, cleanup.source());
            statement.setString(3, cleanup.destination());
            statement.setTimestamp(4, Timestamp.from(at));
            statement.setString(5, cleanup.cleanupKey());
            statement.setString(6, cleanup.recordId());
            return statement.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to note an attempt at a pending cleanup", e);
        }
    }

    @Override
    public boolean markPendingCleanupVectorsRemoved(PendingCleanup cleanup) {
        // One statement: the acknowledgment and the pin commit together, and a record
        // pinned to another destination than the one its vectors were removed at is not
        // acknowledged (it stays owed, for the destination it names).
        String sql = """
                UPDATE rag_ingestion_pending_cleanups
                   SET vectors_removed = TRUE, destination = COALESCE(destination, ?)
                 WHERE cleanup_key = ? AND record_id IS NOT DISTINCT FROM ?
                   AND (destination IS NULL OR destination = ?)
                """;
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, cleanup.destination());
            statement.setString(2, cleanup.cleanupKey());
            statement.setString(3, cleanup.recordId());
            statement.setString(4, cleanup.destination());
            return statement.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to acknowledge a pending cleanup's vectors", e);
        }
    }

    @Override
    public boolean markPendingCleanupContentForgotten(PendingCleanup cleanup) {
        String sql = """
                UPDATE rag_ingestion_pending_cleanups SET content_forgotten = TRUE
                 WHERE cleanup_key = ? AND record_id IS NOT DISTINCT FROM ?
                """;
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, cleanup.cleanupKey());
            statement.setString(2, cleanup.recordId());
            return statement.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to note that content was forgotten for a pending cleanup", e);
        }
    }

    @Override
    public List<PendingCleanup> pendingCleanups(String ragConfigId) {
        String sql = "SELECT * FROM rag_ingestion_pending_cleanups WHERE rag_config_id = ? ORDER BY recorded_at, cleanup_key";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, ragConfigId);
            return readPendingCleanups(statement);
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to list a knowledge base's pending cleanups", e);
        }
    }

    @Override
    public List<PendingCleanup> listPendingCleanups(int limit) {
        if (limit <= 0) {
            return List.of();
        }
        String sql = "SELECT * FROM rag_ingestion_pending_cleanups ORDER BY " + PENDING_CLEANUP_SWEEP_ORDER + " LIMIT ?";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, limit);
            return readPendingCleanups(statement);
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to list pending cleanups", e);
        }
    }

    @Override
    public List<String> knowledgeBasesOwed(String cleanupKeyPrefix) {
        String sql = "SELECT DISTINCT rag_config_id FROM rag_ingestion_pending_cleanups WHERE starts_with(cleanup_key, ?)";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, cleanupKeyPrefix);
            List<String> found = new ArrayList<>();
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    found.add(rows.getString(1));
                }
            }
            return found;
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to list the knowledge bases owed a removal", e);
        }
    }

    @Override
    public List<String> knowledgeBasesOwedWithoutLink() {
        String sql = "SELECT DISTINCT rag_config_id FROM rag_ingestion_pending_cleanups WHERE erasure_token IS NULL "
                + "AND NOT starts_with(cleanup_key, ?) AND NOT starts_with(cleanup_key, ?)";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, PendingCleanup.WHOLE_KNOWLEDGE_BASE);
            statement.setString(2, PendingCleanup.BY_HAND);
            List<String> found = new ArrayList<>();
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    found.add(rows.getString(1));
                }
            }
            return found;
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to list the owed removals without a link to an owner", e);
        }
    }

    @Override
    public void linkPendingCleanupsToErasure(String ragConfigId, String erasureToken) {
        String sql = "UPDATE rag_ingestion_pending_cleanups SET erasure_token = ? WHERE rag_config_id = ?";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, erasureToken);
            statement.setString(2, ragConfigId);
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to link the owed removals of a knowledge base to an erasure", e);
        }
    }

    @Override
    public List<String> knowledgeBasesOwedToErasure(String erasureToken) {
        String sql = "SELECT DISTINCT rag_config_id FROM rag_ingestion_pending_cleanups WHERE erasure_token = ?";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, erasureToken);
            List<String> found = new ArrayList<>();
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    found.add(rows.getString(1));
                }
            }
            return found;
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to list the knowledge bases an erasure still owes", e);
        }
    }

    private static List<PendingCleanup> readPendingCleanups(PreparedStatement statement) throws SQLException {
        List<PendingCleanup> found = new ArrayList<>();
        try (ResultSet resultSet = statement.executeQuery()) {
            while (resultSet.next()) {
                found.add(new PendingCleanup(resultSet.getString("cleanup_key"), resultSet.getString("rag_config_id"),
                        resultSet.getString("knowledge_base"), resultSet.getString("source"),
                        toInstant(resultSet.getTimestamp("recorded_at")), resultSet.getString("destination"),
                        resultSet.getInt("attempts"), toInstant(resultSet.getTimestamp("last_attempt_at")),
                        resultSet.getBoolean("vectors_removed"), resultSet.getString("record_id"),
                        resultSet.getString("state_generation"), resultSet.getString("erasure_token"),
                        resultSet.getBoolean("content_forgotten")));
            }
        }
        return found;
    }

    @Override
    public void clearPendingCleanup(String cleanupKey, String recordId) {
        String sql = "DELETE FROM rag_ingestion_pending_cleanups WHERE cleanup_key = ? AND record_id IS NOT DISTINCT FROM ?";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, cleanupKey);
            statement.setString(2, recordId);
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to clear a pending cleanup", e);
        }
    }

    @Override
    public List<DocumentState> listDocuments(String sourceId, int limit) {
        List<DocumentState> states = new ArrayList<>();
        String sql = "SELECT * FROM rag_ingestion_documents WHERE source_id = ? LIMIT ?";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, sourceId);
            statement.setInt(2, Math.max(1, limit));
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    states.add(toDocumentState(resultSet));
                }
            }
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to list ingestion documents", e);
        }
        return states;
    }

    @Override
    public long countHeldDocuments(String sourceId, int limit) {
        // The condition is DocumentState.holdsAnything, applied before the limit.
        String sql = """
                SELECT COUNT(*) FROM (SELECT 1 FROM rag_ingestion_documents
                                       WHERE source_id = ?
                                         AND (NOT COALESCE(tombstoned, FALSE) OR work_state IN ('PENDING', 'CLAIMED', 'POISON'))
                                         AND document_id <> ?
                                       LIMIT ?) held
                """;
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, sourceId);
            statement.setString(2, SWEEP_MARKER);
            statement.setInt(3, Math.max(1, limit));
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() ? resultSet.getLong(1) : 0;
            }
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to count ingestion documents", e);
        }
    }

    @Override
    public void purgeSource(String sourceId) {
        try (Connection connection = connection()) {
            for (String sql : new String[]{
                    "DELETE FROM rag_ingestion_documents WHERE source_id = ?",
                    "DELETE FROM rag_ingestion_runs WHERE source_id = ?",
                    "DELETE FROM rag_ingestion_cursors WHERE source_id = ?",
                    "DELETE FROM rag_ingestion_owed_removals WHERE source_id = ?",
                    "DELETE FROM rag_ingestion_sources WHERE source_id = ?"}) {
                try (PreparedStatement statement = connection.prepareStatement(sql)) {
                    statement.setString(1, sourceId);
                    statement.executeUpdate();
                }
            }
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to purge an ingestion source", e);
        }
    }

    @Override
    public Optional<String> startRun(String sourceId, Instant staleAfter) {
        String runId = UUID.randomUUID().toString();
        // The generation is derived in the statement that claims the run, under a
        // transaction-scoped advisory lock on the source: two claimants under READ
        // COMMITTED would otherwise read the same MAX and compute one number, and the
        // partial unique index only keeps them from being active together, not from
        // sharing a number. A claim that stalled before its conflict check could then
        // be admitted after another run with its number had finished, and a purge
        // would treat that run's documents as already its own. Serialized, each claim
        // reads every earlier one and numbers above it.
        String sql = """
                INSERT INTO rag_ingestion_runs (run_id, source_id, status, generation, started_at, stale_after)
                SELECT ?, ?, 'RUNNING', COALESCE(MAX(generation), 0) + 1, ?, ?
                  FROM rag_ingestion_runs WHERE source_id = ?
                ON CONFLICT DO NOTHING
                RETURNING generation
                """;
        try (Connection connection = connection()) {
            long generation;
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                try (PreparedStatement lock = connection.prepareStatement("SELECT pg_advisory_xact_lock(hashtext(?))")) {
                    lock.setString(1, "rag_ingestion_claim:" + sourceId);
                    lock.execute();
                }
                try (PreparedStatement statement = connection.prepareStatement(sql)) {
                    statement.setString(1, runId);
                    statement.setString(2, sourceId);
                    statement.setTimestamp(3, Timestamp.from(Instant.now()));
                    statement.setTimestamp(4, staleAfter == null ? null : Timestamp.from(staleAfter));
                    statement.setString(5, sourceId);
                    try (ResultSet resultSet = statement.executeQuery()) {
                        // No row means the partial unique index rejected it: a run is
                        // already in flight for this source. Losing that race is expected,
                        // not an error.
                        if (!resultSet.next()) {
                            connection.rollback();
                            return Optional.empty();
                        }
                        generation = resultSet.getLong(1);
                    }
                }
                connection.commit();
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(autoCommit);
            }
            takeOwnership(connection, sourceId, runId, generation);
            return Optional.of(runId);
        } catch (SQLException e) {
            // An empty Optional means "a run is already in flight", which would be a
            // lie here and would show the operator a 409 for a database fault.
            throw new IngestionStateStoreException("Failed to start an ingestion run", e);
        }
    }

    @Override
    public boolean renewRun(String sourceId, String runId, Instant staleAfter) {
        // One conditional statement on the claim's row, like the reaper's UPDATE: the
        // row lock orders the two, so a claim reaped first is never revived.
        String sql = "UPDATE rag_ingestion_runs SET stale_after = GREATEST(stale_after, ?) WHERE run_id = ? AND source_id = ? AND status = 'RUNNING'";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setTimestamp(1, Timestamp.from(staleAfter));
            statement.setString(2, runId);
            statement.setString(3, sourceId);
            return statement.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to renew a claim", e);
        }
    }

    @Override
    public void finishRun(IngestionRun run) {
        String sql = """
                UPDATE rag_ingestion_runs
                   SET status = ?, finished_at = ?, documents_seen = ?, documents_ingested = ?,
                       documents_unchanged = ?, documents_failed = ?, documents_tombstoned = ?,
                       segments_stored = ?, cost_usd = ?, error = ?, documents_skipped = ?,
                       stop_reason = COALESCE(?, stop_reason), run_trigger = COALESCE(?, run_trigger),
                       documents_throttled = ?, resume_after = ?,
                       change_feed = COALESCE(?, change_feed), changes_seen = ?,
                       media_segments = ?, media_companion_failed = ?, media_skipped = ?,
                       media_captions_pending = ?, media_native_embeds = ?, media_caption_calls = ?
                 WHERE run_id = ? AND status = 'RUNNING'
                """;
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, run.status().name());
            statement.setTimestamp(2, Timestamp.from(run.finishedAt() == null ? Instant.now() : run.finishedAt()));
            statement.setInt(3, run.documentsSeen());
            statement.setInt(4, run.documentsIngested());
            statement.setInt(5, run.documentsUnchanged());
            statement.setInt(6, run.documentsFailed());
            statement.setInt(7, run.documentsTombstoned());
            statement.setInt(8, run.segmentsStored());
            statement.setDouble(9, run.costUsd());
            statement.setString(10, run.error());
            statement.setInt(11, run.documentsSkipped());
            statement.setString(12, run.stopReason());
            statement.setString(13, run.trigger() == null ? null : run.trigger().name());
            statement.setInt(14, run.documentsThrottled());
            statement.setTimestamp(15, run.resumeAfter() == null ? null : Timestamp.from(run.resumeAfter()));
            statement.setString(16, run.changeFeed());
            statement.setInt(17, run.changesSeen());
            statement.setInt(18, run.media().segments());
            statement.setInt(19, run.media().companionFailed());
            statement.setInt(20, run.media().skipped());
            statement.setInt(21, run.media().captionsPending());
            statement.setInt(22, run.media().nativeEmbeds());
            statement.setInt(23, run.media().captionCalls());
            statement.setString(24, run.runId());
            if (statement.executeUpdate() == 0) {
                // Reaped while it was still working: the reaper already declared it
                // dead and another run may have started since, so this result is
                // discarded rather than overwriting the record — but not silently.
                LOGGER.warnf("Ingestion run %s was already closed (reaped) before it finished; "
                        + "its result is discarded", LogSanitizer.sanitize(run.runId()));
            }
        } catch (SQLException e) {
            // Losing this leaves the run RUNNING, which blocks the source until it
            // is reaped.
            throw new IngestionStateStoreException("Failed to finish an ingestion run", e);
        }
        // A finished run holds no claims: whatever its drain did not release goes
        // back to pending here too.
        releaseClaimsQuietly(run.sourceId(), run.runId());
    }

    private void releaseClaimsQuietly(String sourceId, String runId) {
        try {
            releaseClaims(sourceId, runId);
        } catch (RuntimeException e) {
            LOGGER.debugf(e, "Could not release the claims of run %s; the next run takes them over",
                    LogSanitizer.sanitize(runId));
        }
    }

    @Override
    public void reportProgress(IngestionRun progress) {
        // Fenced on RUNNING like finishRun, so a late progress write cannot reopen a
        // finished or reaped run, nor overwrite the counters finishRun wrote.
        String sql = """
                UPDATE rag_ingestion_runs
                   SET documents_seen = ?, documents_ingested = ?, documents_unchanged = ?,
                       documents_failed = ?, documents_tombstoned = ?, documents_skipped = ?,
                       segments_stored = ?, cost_usd = ?, run_trigger = COALESCE(?, run_trigger),
                       documents_throttled = ?,
                       media_segments = ?, media_companion_failed = ?, media_skipped = ?,
                       media_captions_pending = ?, media_native_embeds = ?, media_caption_calls = ?
                 WHERE run_id = ? AND status = 'RUNNING'
                """;
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, progress.documentsSeen());
            statement.setInt(2, progress.documentsIngested());
            statement.setInt(3, progress.documentsUnchanged());
            statement.setInt(4, progress.documentsFailed());
            statement.setInt(5, progress.documentsTombstoned());
            statement.setInt(6, progress.documentsSkipped());
            statement.setInt(7, progress.segmentsStored());
            statement.setDouble(8, progress.costUsd());
            statement.setString(9, progress.trigger() == null ? null : progress.trigger().name());
            statement.setInt(10, progress.documentsThrottled());
            statement.setInt(11, progress.media().segments());
            statement.setInt(12, progress.media().companionFailed());
            statement.setInt(13, progress.media().skipped());
            statement.setInt(14, progress.media().captionsPending());
            statement.setInt(15, progress.media().nativeEmbeds());
            statement.setInt(16, progress.media().captionCalls());
            statement.setString(17, progress.runId());
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to report an ingestion run's progress", e);
        }
    }

    @Override
    public Optional<IngestionRun> activeRun(String sourceId) {
        String sql = "SELECT * FROM rag_ingestion_runs WHERE source_id = ? AND status = 'RUNNING'";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, sourceId);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() ? Optional.of(toRun(resultSet)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to read the active ingestion run", e);
        }
    }

    @Override
    public List<IngestionRun> listRuns(String sourceId, int limit) {
        List<IngestionRun> history = new ArrayList<>();
        // Maintenance claims are rows, never runs — see IIngestionStateStore#listRuns.
        String sql = "SELECT * FROM rag_ingestion_runs WHERE source_id = ? AND status <> 'MAINTENANCE' "
                + "ORDER BY started_at DESC LIMIT ?";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, sourceId);
            statement.setInt(2, Math.max(1, limit));
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    history.add(toRun(resultSet));
                }
            }
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to list ingestion runs", e);
        }
        return history;
    }

    @Override
    public int reapStaleRuns(String sourceId, Instant startedBefore) {
        String sql = """
                UPDATE rag_ingestion_runs
                   SET status = 'FAILED', finished_at = ?,
                       error = 'Run abandoned — no completion recorded before the stale threshold'
                 WHERE source_id = ? AND status = 'RUNNING'
                   AND ((stale_after IS NOT NULL AND stale_after < ?) OR (stale_after IS NULL AND started_at < ?))
                 RETURNING run_id
                """;
        // Ownership is taken from the runs this call reaped, and from nobody else,
        // so the worker just declared dead is fenced from this moment rather than
        // only once a replacement run claims the source. NULL never equals a runId,
        // so every later write of its own matches nothing.
        //
        // Scoped to those run ids because the two statements are not one
        // transaction. Once the UPDATE above commits, the partial unique index on
        // (source_id) WHERE status = 'RUNNING' is free: a replacement run can claim
        // the source and stamp every document with its own id before the release
        // runs. A source-wide release would then wipe the live run's fence, and its
        // recordSeen / recordIngested / recordUnreachable / tombstoneMissing would
        // all silently match nothing while it kept crawling and embedding.
        String release = """
                UPDATE rag_ingestion_documents
                   SET fencing_run_id = NULL
                 WHERE source_id = ? AND fencing_run_id = ANY (?)
                """;
        try (Connection connection = connection()) {
            List<String> reaped = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setTimestamp(1, Timestamp.from(Instant.now()));
                statement.setString(2, sourceId);
                // A run's own deadline decides when it has one; the start-time cut-off
                // only for runs claimed before deadlines were recorded.
                statement.setTimestamp(3, Timestamp.from(Instant.now()));
                statement.setTimestamp(4, Timestamp.from(startedBefore));
                // RETURNING, so the ids come back from the same statement that failed
                // the runs rather than from a read that could see a later claim.
                try (ResultSet resultSet = statement.executeQuery()) {
                    while (resultSet.next()) {
                        reaped.add(resultSet.getString(1));
                    }
                }
            }
            if (!reaped.isEmpty()) {
                try (PreparedStatement statement = connection.prepareStatement(release)) {
                    statement.setString(1, sourceId);
                    statement.setArray(2, connection.createArrayOf("varchar", reaped.toArray()));
                    statement.executeUpdate();
                }
                // The dead runs' claims go back to pending now, rather than once their
                // leases pass: the crash costs the run its slice, not the documents. The
                // mark on the document it was processing stays, for the next claim to count.
                try (PreparedStatement statement = connection.prepareStatement(RELEASE_REAPED_CLAIMS)) {
                    statement.setString(1, sourceId);
                    statement.setArray(2, connection.createArrayOf("varchar", reaped.toArray()));
                    statement.executeUpdate();
                }
            }
            return reaped.size();
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to reap stale ingestion runs", e);
        }
    }

    private static final String RELEASE_REAPED_CLAIMS = """
            UPDATE rag_ingestion_documents
               SET work_state = 'PENDING', claimed_by = NULL, claim_until = NULL
             WHERE source_id = ? AND work_state = 'CLAIMED' AND claimed_by = ANY (?)
            """;

    // === the work table (IngestionWorkQueue) ===

    @Override
    public List<EnqueueOutcome> enqueueWork(String sourceId, String runId, List<WorkRequest> requests,
                                            Instant now) {
        if (requests.size() > MAX_ENQUEUE_BATCH) {
            throw new IllegalArgumentException("At most " + MAX_ENQUEUE_BATCH + " documents are queued at a time");
        }
        for (WorkRequest request : requests) {
            if (request.payload() != null && request.payload().length() > MAX_PAYLOAD_LENGTH) {
                throw new IllegalArgumentException("A work payload is limited to " + MAX_PAYLOAD_LENGTH
                        + " characters");
            }
        }
        return IngestionWorkQueue.lastPerDocument(requests, latest -> enqueueDistinct(sourceId, runId, latest, now));
    }

    /** {@link #enqueueWork} for requests that name each document once. */
    private List<EnqueueOutcome> enqueueDistinct(String sourceId, String runId, List<WorkRequest> requests,
                                                 Instant now) {
        // Re-arm: a row this run owns without equal work gets the new version,
        // due now, with its attempts and error reset. The run stamp counts as
        // seeing it; the content hash and the tombstone are not touched. Equal work
        // is the same token, pending, claimed or poisoned — or done for a document
        // never ingested (a file with no text), which nothing would change. Every
        // deletion has one token, so for those the payload must match too: it tells a
        // real deletion from a media withdrawal it must replace.
        // COALESCE because a row that never had work must not compare as NULL and
        // so match nothing.
        String rearm = """
                UPDATE rag_ingestion_documents
                   SET last_run_id = ?, work_state = 'PENDING', work_version = work_version + 1, work_token = ?,
                       work_payload = ?, not_before = ?, attempts = 0, last_error = NULL,
                       claimed_by = NULL, claim_until = NULL, work_started = FALSE, folder_chain = COALESCE(?, folder_chain)
                 WHERE source_id = ? AND document_id = ? AND fencing_run_id = ?
                   AND NOT ((COALESCE(work_state, '') IN ('PENDING', 'CLAIMED', 'POISON')
                             OR (COALESCE(work_state, '') = 'DONE' AND last_ingested_at IS NULL))
                            AND work_token IS NOT DISTINCT FROM ?
                            AND (work_token IS DISTINCT FROM ? OR work_payload IS NOT DISTINCT FROM ?))
                """;
        String stamp = """
                UPDATE rag_ingestion_documents SET last_run_id = ?, folder_chain = COALESCE(?, folder_chain)
                 WHERE source_id = ? AND document_id = ? AND fencing_run_id = ?
                """;
        // A document this source never held: a row with no vectors (tombstoned, no
        // content hash), owned by this run, with its work.
        String insert = """
                INSERT INTO rag_ingestion_documents
                    (source_id, document_id, last_run_id, missed_runs, tombstoned, fencing_run_id,
                     work_state, work_version, work_token, work_payload, not_before, attempts, folder_chain)
                VALUES (?, ?, ?, 0, TRUE, ?, 'PENDING', 1, ?, ?, ?, 0, ?)
                ON CONFLICT (source_id, document_id) DO NOTHING
                """;
        EnqueueOutcome[] outcomes = new EnqueueOutcome[requests.size()];
        if (requests.isEmpty()) {
            return List.of();
        }
        Timestamp at = Timestamp.from(now);
        // Three batched statements, each over the requests the one before left
        // undecided: a listing page costs three round trips, not three per file.
        try (Connection connection = connection()) {
            List<Integer> open = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement(rearm)) {
                for (WorkRequest request : requests) {
                    statement.setString(1, runId);
                    statement.setString(2, request.versionToken());
                    statement.setString(3, request.payload());
                    statement.setTimestamp(4, at);
                    statement.setString(5, request.folderChain());
                    statement.setString(6, sourceId);
                    statement.setString(7, request.documentId());
                    statement.setString(8, runId);
                    statement.setString(9, request.versionToken());
                    statement.setString(10, DELETE_TOKEN);
                    statement.setString(11, request.payload());
                    statement.addBatch();
                }
                int[] counts = statement.executeBatch();
                for (int i = 0; i < counts.length; i++) {
                    if (counts[i] > 0) {
                        outcomes[i] = EnqueueOutcome.QUEUED;
                    } else {
                        open.add(i);
                    }
                }
            }
            List<Integer> unknown = new ArrayList<>();
            if (!open.isEmpty()) {
                try (PreparedStatement statement = connection.prepareStatement(stamp)) {
                    for (int index : open) {
                        statement.setString(1, runId);
                        statement.setString(2, requests.get(index).folderChain());
                        statement.setString(3, sourceId);
                        statement.setString(4, requests.get(index).documentId());
                        statement.setString(5, runId);
                        statement.addBatch();
                    }
                    int[] counts = statement.executeBatch();
                    for (int i = 0; i < counts.length; i++) {
                        if (counts[i] > 0) {
                            outcomes[open.get(i)] = EnqueueOutcome.ALREADY_QUEUED;
                        } else {
                            unknown.add(open.get(i));
                        }
                    }
                }
            }
            if (!unknown.isEmpty()) {
                try (PreparedStatement statement = connection.prepareStatement(insert)) {
                    for (int index : unknown) {
                        WorkRequest request = requests.get(index);
                        statement.setString(1, sourceId);
                        statement.setString(2, request.documentId());
                        statement.setString(3, runId);
                        statement.setString(4, runId);
                        statement.setString(5, request.versionToken());
                        statement.setString(6, request.payload());
                        statement.setTimestamp(7, at);
                        statement.setString(8, request.folderChain());
                        statement.addBatch();
                    }
                    int[] counts = statement.executeBatch();
                    for (int i = 0; i < counts.length; i++) {
                        int index = unknown.get(i);
                        if (counts[i] > 0) {
                            outcomes[index] = EnqueueOutcome.QUEUED;
                        } else {
                            // The row exists and another run owns it.
                            fenced("queue a document", sourceId, requests.get(index).documentId(), runId);
                            outcomes[index] = EnqueueOutcome.FENCED;
                        }
                    }
                }
            }
            return List.of(outcomes);
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to queue documents", e);
        }
    }

    @Override
    public List<WorkClaim> claimWork(String sourceId, String claimer, int limit, Instant now, Instant claimUntil) {
        if (limit <= 0) {
            return List.of();
        }
        // Deletions first, whenever they were queued: they cost no embedding, so one
        // must not wait behind upserts a budget stop keeps releasing.
        List<WorkClaim> claims = new ArrayList<>(
                claimDue(sourceId, claimer, limit, now, claimUntil, " AND " + IS_DELETION));
        if (claims.size() < limit) {
            claims.addAll(claimDue(sourceId, claimer, limit - claims.size(), now, claimUntil, ""));
        }
        return claims;
    }

    /** One claim of up to {@code limit} due rows that also meet {@code only}. */
    private List<WorkClaim> claimDue(String sourceId, String claimer, int limit, Instant now, Instant claimUntil,
                                     String only) {
        // One statement: the inner SELECT locks the rows it picks and skips any a
        // concurrent claimer has locked, and FOR UPDATE re-checks the condition on
        // a row another claimer committed in the meantime. Two claimers on two
        // nodes therefore never come back with the same row. Fenced on the claimer:
        // a run that no longer owns the source claims nothing. A mark left by a lost
        // run becomes an attempt in the same statement.
        String sql = """
                UPDATE rag_ingestion_documents d
                   SET work_state = 'CLAIMED', claimed_by = ?, claim_until = ?, work_started = FALSE,
                       attempts = d.attempts + CASE WHEN due.work_started THEN 1 ELSE 0 END
                  FROM (SELECT source_id, document_id, work_started FROM rag_ingestion_documents
                         WHERE source_id = ? AND fencing_run_id = ?
                           AND work_state IN ('PENDING', 'CLAIMED')
                           AND ((work_state = 'PENDING' AND not_before <= ?)
                                OR (work_state = 'CLAIMED' AND (claim_until <= ? OR claimed_by <> ?)))%s
                         ORDER BY not_before, document_id
                         LIMIT ?
                         FOR UPDATE SKIP LOCKED) due
                 WHERE d.source_id = due.source_id AND d.document_id = due.document_id
                RETURNING d.document_id, d.work_version, d.work_token, d.work_payload, d.attempts, d.not_before, due.work_started
                """.formatted(only);
        Timestamp at = Timestamp.from(now);
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, claimer);
            statement.setTimestamp(2, Timestamp.from(claimUntil));
            statement.setString(3, sourceId);
            statement.setString(4, claimer);
            statement.setTimestamp(5, at);
            statement.setTimestamp(6, at);
            statement.setString(7, claimer);
            statement.setInt(8, limit);
            List<WorkClaim> claims = new ArrayList<>();
            List<Instant> due = new ArrayList<>();
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    claims.add(new WorkClaim(resultSet.getString(1), resultSet.getLong(2), resultSet.getString(3),
                            resultSet.getString(4), resultSet.getInt(5), resultSet.getBoolean(7)));
                    due.add(toInstant(resultSet.getTimestamp(6)));
                }
            }
            // RETURNING promises no order; the oldest due goes first.
            return inDueOrder(claims, due);
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to claim queued documents", e);
        }
    }

    private static List<WorkClaim> inDueOrder(List<WorkClaim> claims, List<Instant> due) {
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < claims.size(); i++) {
            order.add(i);
        }
        order.sort((a, b) -> {
            Instant left = due.get(a);
            Instant right = due.get(b);
            int byDue = left == null || right == null ? 0 : left.compareTo(right);
            return byDue != 0 ? byDue : claims.get(a).documentId().compareTo(claims.get(b).documentId());
        });
        List<WorkClaim> sorted = new ArrayList<>(claims.size());
        for (int index : order) {
            sorted.add(claims.get(index));
        }
        return sorted;
    }

    /** The condition every claimed-row update carries. */
    private static final String HELD = "source_id = ? AND document_id = ? AND claimed_by = ? AND work_version = ? "
            + "AND work_state = 'CLAIMED'";

    @Override
    public boolean startWork(String sourceId, String documentId, String claimer, long workVersion) {
        String sql = "UPDATE rag_ingestion_documents SET work_started = TRUE WHERE " + HELD;
        return updateHeld(sql, "start a queued document", sourceId, documentId, claimer, workVersion);
    }

    @Override
    public boolean completeWork(String sourceId, String documentId, String claimer, long workVersion) {
        String sql = """
                UPDATE rag_ingestion_documents
                   SET work_state = 'DONE', claimed_by = NULL, claim_until = NULL, not_before = NULL,
                       attempts = 0, last_error = NULL, work_payload = NULL, work_started = FALSE
                 WHERE %s
                """.formatted(HELD);
        return updateHeld(sql, "complete a queued document", sourceId, documentId, claimer, workVersion);
    }

    @Override
    public boolean completeWorkPricedOut(String sourceId, String documentId, String claimer, long workVersion,
                                         long costMicros) {
        String sql = """
                UPDATE rag_ingestion_documents
                   SET work_state = 'DONE', claimed_by = NULL, claim_until = NULL, not_before = NULL,
                       attempts = 0, last_error = ?, work_payload = NULL, work_started = FALSE
                 WHERE %s
                """.formatted(HELD);
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, IngestionWorkQueue.pricedOutNote(costMicros));
            statement.setString(2, sourceId);
            statement.setString(3, documentId);
            statement.setString(4, claimer);
            statement.setLong(5, workVersion);
            return statement.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to complete a priced-out document", e);
        }
    }

    @Override
    public int forgetPricedOut(String sourceId, String runId, long affordableMicros) {
        // COLLATE "C": the fixed-width cost is compared byte by byte.
        String sql = """
                UPDATE rag_ingestion_documents
                   SET work_token = '', last_error = NULL
                 WHERE source_id = ? AND fencing_run_id = ? AND work_state = 'DONE'
                   AND last_error COLLATE "C" >= ? AND last_error COLLATE "C" <= ?
                """;
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, sourceId);
            statement.setString(2, runId);
            statement.setString(3, IngestionWorkQueue.PRICED_OUT_PREFIX);
            statement.setString(4, IngestionWorkQueue.pricedOutNote(affordableMicros));
            return statement.executeUpdate();
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to re-open priced-out documents", e);
        }
    }

    @Override
    public boolean deferWork(String sourceId, String documentId, String claimer, long workVersion,
                             Instant notBefore) {
        String sql = """
                UPDATE rag_ingestion_documents
                   SET work_state = 'PENDING', not_before = ?, claimed_by = NULL, claim_until = NULL, work_started = FALSE
                 WHERE %s
                """.formatted(HELD);
        return updateHeld(sql, "defer a queued document", sourceId, documentId, claimer, workVersion,
                Timestamp.from(notBefore));
    }

    @Override
    public FailOutcome failWork(String sourceId, String documentId, String claimer, long workVersion, String error,
                                Instant notBefore, int maxAttempts) {
        // Every right-hand side reads the row as it was, so attempts + 1 is the count
        // after this failure in all three places.
        String sql = """
                UPDATE rag_ingestion_documents
                   SET attempts = attempts + 1, last_error = ?, claimed_by = NULL, claim_until = NULL, work_started = FALSE,
                       work_state = CASE WHEN attempts + 1 >= ? THEN 'POISON' ELSE 'PENDING' END,
                       not_before = CASE WHEN attempts + 1 >= ? THEN NULL ELSE CAST(? AS TIMESTAMP) END
                 WHERE %s
                RETURNING work_state
                """.formatted(HELD);
        int cap = Math.max(1, maxAttempts);
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, truncate(error));
            statement.setInt(2, cap);
            statement.setInt(3, cap);
            statement.setTimestamp(4, Timestamp.from(notBefore));
            statement.setString(5, sourceId);
            statement.setString(6, documentId);
            statement.setString(7, claimer);
            statement.setLong(8, workVersion);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    return FailOutcome.NOT_CLAIMED;
                }
                return "POISON".equals(resultSet.getString(1)) ? FailOutcome.POISONED : FailOutcome.RETRY;
            }
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to record a failed attempt", e);
        }
    }

    @Override
    public int releaseClaims(String sourceId, String claimer) {
        String sql = """
                UPDATE rag_ingestion_documents
                   SET work_state = 'PENDING', claimed_by = NULL, claim_until = NULL, work_started = FALSE
                 WHERE source_id = ? AND work_state = 'CLAIMED' AND claimed_by = ?
                """;
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, sourceId);
            statement.setString(2, claimer);
            return statement.executeUpdate();
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to release claimed documents", e);
        }
    }

    @Override
    public int resumeDeferredWork(String sourceId, String runId, Instant deferredUntil, Instant now) {
        String sql = """
                UPDATE rag_ingestion_documents
                   SET not_before = ?
                 WHERE source_id = ? AND work_state = 'PENDING' AND not_before = ? AND fencing_run_id = ?
                """;
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setTimestamp(1, Timestamp.from(now));
            statement.setString(2, sourceId);
            statement.setTimestamp(3, Timestamp.from(deferredUntil));
            statement.setString(4, runId);
            return statement.executeUpdate();
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to resume deferred documents", e);
        }
    }

    @Override
    public int deferDueWork(String sourceId, String runId, Instant notBefore) {
        String sql = """
                UPDATE rag_ingestion_documents
                   SET not_before = ?
                 WHERE source_id = ? AND work_state = 'PENDING'
                   AND (not_before IS NULL OR not_before < ?) AND work_token IS DISTINCT FROM ?
                   AND fencing_run_id = ?
                """;
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            Timestamp until = Timestamp.from(notBefore);
            statement.setTimestamp(1, until);
            statement.setString(2, sourceId);
            statement.setTimestamp(3, until);
            statement.setString(4, DELETE_TOKEN);
            statement.setString(5, runId);
            return statement.executeUpdate();
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to defer queued documents", e);
        }
    }

    @Override
    public boolean cancelQueuedDeletion(String sourceId, String documentId, String runId) {
        String sql = """
                UPDATE rag_ingestion_documents
                   SET work_state = NULL, work_payload = NULL, not_before = NULL, attempts = 0, last_error = NULL,
                       claimed_by = NULL, claim_until = NULL
                 WHERE source_id = ? AND document_id = ? AND fencing_run_id = ?
                   AND work_state IN ('PENDING', 'CLAIMED', 'POISON') AND work_token = ?
                """;
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, sourceId);
            statement.setString(2, documentId);
            statement.setString(3, runId);
            statement.setString(4, DELETE_TOKEN);
            return statement.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to withdraw a queued deletion", e);
        }
    }

    @Override
    public int cancelUnlistedWork(String sourceId, String runId) {
        String sql = """
                UPDATE rag_ingestion_documents
                   SET work_state = NULL, work_payload = NULL, not_before = NULL, attempts = 0, last_error = NULL,
                       claimed_by = NULL, claim_until = NULL
                 WHERE source_id = ? AND fencing_run_id = ?
                   AND (work_state IN ('PENDING', 'POISON')
                        OR (work_state = 'CLAIMED' AND claimed_by IS DISTINCT FROM ?))
                   AND last_run_id IS DISTINCT FROM ? AND work_token IS DISTINCT FROM ?
                """;
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, sourceId);
            statement.setString(2, runId);
            statement.setString(3, runId);
            statement.setString(4, runId);
            statement.setString(5, DELETE_TOKEN);
            return statement.executeUpdate();
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to withdraw the work of unlisted documents", e);
        }
    }

    @Override
    public boolean cancelWork(String sourceId, String documentId, String runId) {
        String sql = """
                UPDATE rag_ingestion_documents
                   SET work_state = NULL, work_payload = NULL, not_before = NULL, attempts = 0, last_error = NULL,
                       claimed_by = NULL, claim_until = NULL
                 WHERE source_id = ? AND document_id = ? AND fencing_run_id = ?
                   AND (work_state IN ('PENDING', 'POISON')
                        OR (work_state = 'CLAIMED' AND claimed_by IS DISTINCT FROM ?))
                """;
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, sourceId);
            statement.setString(2, documentId);
            statement.setString(3, runId);
            // A claim inherited from a closed run that never released it: the drain
            // would take it over, so it is withdrawn too.
            statement.setString(4, runId);
            return statement.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to withdraw the work of a deleted document", e);
        }
    }

    @Override
    public WorkCounts workCounts(String sourceId, Instant now) {
        String sql = """
                SELECT COUNT(*) FILTER (WHERE (work_state = 'PENDING' AND not_before <= ?)
                                           OR (work_state = 'CLAIMED' AND claim_until <= ?)),
                       COUNT(*) FILTER (WHERE work_state = 'PENDING' AND not_before > ?),
                       COUNT(*) FILTER (WHERE work_state = 'CLAIMED' AND claim_until > ?),
                       COUNT(*) FILTER (WHERE work_state = 'DONE'),
                       COUNT(*) FILTER (WHERE work_state = 'POISON'),
                       MIN(not_before) FILTER (WHERE work_state = 'PENDING' AND not_before > ?)
                  FROM rag_ingestion_documents
                 WHERE source_id = ? AND work_state IS NOT NULL
                """;
        Timestamp at = Timestamp.from(now);
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 1; i <= 5; i++) {
                statement.setTimestamp(i, at);
            }
            statement.setString(6, sourceId);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    return WorkCounts.NONE;
                }
                return new WorkCounts(resultSet.getLong(1), resultSet.getLong(2), resultSet.getLong(3),
                        resultSet.getLong(4), resultSet.getLong(5), toInstant(resultSet.getTimestamp(6)));
            }
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to count queued documents", e);
        }
    }

    @Override
    public int rearmFailedDeletions(String sourceId, String runId, Instant now) {
        String sql = """
                UPDATE rag_ingestion_documents
                   SET work_state = 'PENDING', not_before = ?
                 WHERE source_id = ? AND fencing_run_id = ? AND work_state = 'POISON' AND work_token = ?
                """;
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setTimestamp(1, Timestamp.from(now));
            statement.setString(2, sourceId);
            statement.setString(3, runId);
            statement.setString(4, DELETE_TOKEN);
            return statement.executeUpdate();
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to re-arm failed deletions", e);
        }
    }

    @Override
    public int retryFailedWork(String sourceId, Instant now) {
        String sql = """
                UPDATE rag_ingestion_documents
                   SET work_state = 'PENDING', attempts = 0, last_error = NULL, not_before = ?
                 WHERE source_id = ? AND work_state = 'POISON'
                """;
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setTimestamp(1, Timestamp.from(now));
            statement.setString(2, sourceId);
            return statement.executeUpdate();
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to re-arm failed documents", e);
        }
    }

    private boolean updateHeld(String sql, String what, String sourceId, String documentId, String claimer,
                               long workVersion, Timestamp... leading) {
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            int index = 1;
            for (Timestamp value : leading) {
                statement.setTimestamp(index++, value);
            }
            statement.setString(index++, sourceId);
            statement.setString(index++, documentId);
            statement.setString(index++, claimer);
            statement.setLong(index, workVersion);
            return statement.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IngestionStateStoreException("Failed to " + what, e);
        }
    }

    private static String truncate(String error) {
        if (error == null) {
            return null;
        }
        return error.length() <= MAX_WORK_ERROR_LENGTH ? error : error.substring(0, MAX_WORK_ERROR_LENGTH);
    }

    /**
     * Hands the source's existing document rows to the run that has just claimed
     * it, so every later write can be fenced on the {@code runId} the caller
     * already holds.
     *
     * <p>
     * The generation guard is what keeps the stamps ordered. Without it a stamp
     * held up long enough for its own run to be reaped could land after the
     * replacement run's and take the source back, silencing the run that is
     * actually working.
     */
    private static void takeOwnership(Connection connection, String sourceId, String runId, long generation)
            throws SQLException {

        String sql = """
                UPDATE rag_ingestion_documents
                   SET fencing_run_id = ?, fencing_generation = ?
                 WHERE source_id = ? AND (fencing_generation IS NULL OR fencing_generation < ?)
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, runId);
            statement.setLong(2, generation);
            statement.setString(3, sourceId);
            statement.setLong(4, generation);
            statement.executeUpdate();
        }
    }

    private static void fenced(String what, String sourceId, String documentId, String runId) {
        // Debug, not warn: the reaper has already decided this run is dead and
        // finishRun says so once. A doomed crawl would otherwise log a line per
        // document about a result that is discarded anyway.
        LOGGER.debugf("Ignored an attempt to %s for source '%s', document '%s': run %s no longer owns the source",
                what, LogSanitizer.sanitize(sourceId), LogSanitizer.sanitize(documentId),
                LogSanitizer.sanitize(runId));
    }

    private static DocumentState toDocumentState(ResultSet resultSet) throws SQLException {
        return new DocumentState(
                resultSet.getString("source_id"),
                resultSet.getString("document_id"),
                resultSet.getString("content_hash"),
                resultSet.getString("etag"),
                resultSet.getString("last_modified"),
                toInstant(resultSet.getTimestamp("first_ingested_at")),
                toInstant(resultSet.getTimestamp("last_ingested_at")),
                resultSet.getString("last_run_id"),
                resultSet.getInt("missed_runs"),
                resultSet.getBoolean("tombstoned"),
                resultSet.getString("citation_hash"),
                resultSet.getString("folder_chain"),
                // A poisoned upsert is still retryable work: the row is held, not absent.
                "PENDING".equals(resultSet.getString("work_state"))
                        || "CLAIMED".equals(resultSet.getString("work_state"))
                        || "POISON".equals(resultSet.getString("work_state")),
                deletionPending(resultSet.getString("work_state"), resultSet.getString("work_token")));
    }

    private static IngestionRun toRun(ResultSet resultSet) throws SQLException {
        return new IngestionRun(
                resultSet.getString("run_id"),
                resultSet.getString("source_id"),
                IngestionRun.Status.parse(resultSet.getString("status")),
                toInstant(resultSet.getTimestamp("started_at")),
                toInstant(resultSet.getTimestamp("finished_at")),
                resultSet.getInt("documents_seen"),
                resultSet.getInt("documents_ingested"),
                resultSet.getInt("documents_unchanged"),
                resultSet.getInt("documents_failed"),
                resultSet.getInt("documents_tombstoned"),
                resultSet.getInt("segments_stored"),
                resultSet.getDouble("cost_usd"),
                resultSet.getString("error"),
                resultSet.getInt("documents_skipped"),
                resultSet.getString("stop_reason"),
                IngestionRun.Trigger.parse(resultSet.getString("run_trigger")),
                resultSet.getInt("documents_throttled"),
                toInstant(resultSet.getTimestamp("resume_after")),
                resultSet.getString("change_feed"),
                resultSet.getInt("changes_seen"),
                new MediaCounts(resultSet.getInt("media_segments"), resultSet.getInt("media_companion_failed"),
                        resultSet.getInt("media_skipped"), resultSet.getInt("media_captions_pending"),
                        resultSet.getInt("media_native_embeds"), resultSet.getInt("media_caption_calls")));
    }

    private static Instant toInstant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }
}
