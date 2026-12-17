/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.modules.ingestion.ContentHashes;
import ai.labs.eddi.modules.ingestion.files.IIngestedFileStore;
import ai.labs.eddi.modules.ingestion.files.IngestedFileIds;
import ai.labs.eddi.utils.LogSanitizer;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * PostgreSQL implementation of {@link IIngestedFileStore}.
 *
 * <p>
 * {@code bytea} rather than large objects: a bytea column is transactional,
 * dumps and restores with the row, and is deleted when the row is — large
 * objects need their own unlink and leak silently when one is missed. The
 * primary key on {@code (source_key, file_id)} is what makes a re-upload a
 * replacement rather than a second copy, in one statement, without a race.
 */
@ApplicationScoped
@DefaultBean
public class PostgresIngestedFileStore implements IIngestedFileStore {

    private static final Logger LOGGER = Logger.getLogger(PostgresIngestedFileStore.class);

    private static final String CREATE_TABLE = """
            CREATE TABLE IF NOT EXISTS rag_ingested_files (
                source_key TEXT NOT NULL,
                file_id TEXT NOT NULL,
                file_name TEXT NOT NULL,
                mime_type TEXT,
                content_hash TEXT,
                size_bytes BIGINT NOT NULL,
                uploaded_at TIMESTAMP NOT NULL,
                content BYTEA NOT NULL,
                PRIMARY KEY (source_key, file_id)
            )
            """;

    /**
     * Each upload's own version — see {@link StoredFile#version()}. Nullable: rows
     * stored before it was recorded have none, and {@link #deleteVersion} matches
     * those by having none.
     */
    private static final String ADD_VERSION_COLUMN = "ALTER TABLE rag_ingested_files ADD COLUMN IF NOT EXISTS version TEXT";

    private static final String UPSERT = """
            INSERT INTO rag_ingested_files
                (source_key, file_id, file_name, mime_type, content_hash, size_bytes, uploaded_at, content, version)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (source_key, file_id) DO UPDATE SET
                file_name = EXCLUDED.file_name,
                mime_type = EXCLUDED.mime_type,
                content_hash = EXCLUDED.content_hash,
                size_bytes = EXCLUDED.size_bytes,
                uploaded_at = EXCLUDED.uploaded_at,
                content = EXCLUDED.content,
                version = EXCLUDED.version
            """;

    /**
     * One statement, so the version check and the delete cannot be told apart by a
     * concurrent upsert: either the row still holds the listed version and goes, or
     * a replacement holds another and nothing is deleted. The content hash is
     * matched too: during a rolling upgrade a node of the previous release replaces
     * a row with an upsert that does not write {@code version}, so the replacement
     * keeps the listed version and differs only by its bytes.
     */
    private static final String DELETE_VERSION = """
            DELETE FROM rag_ingested_files
             WHERE source_key = ? AND file_id = ? AND version = ? AND content_hash IS NOT DISTINCT FROM ?
            """;

    /**
     * For a row listed before versions were recorded: every upsert since writes
     * one, so a row still without a version is the listed row itself. The content
     * hash is checked as well, for good measure.
     */
    private static final String DELETE_UNVERSIONED = """
            DELETE FROM rag_ingested_files
             WHERE source_key = ? AND file_id = ? AND version IS NULL AND content_hash IS NOT DISTINCT FROM ?
            """;

    /**
     * For a caller under an ingestion claim: locks the claim's run row for the
     * transaction the delete runs in, as the state store's generation purge does.
     * The reaper fails a claim with an {@code UPDATE} of that row, which waits for
     * the lock, so a claim cannot be reaped — and the source cannot be handed over
     * — between this check and the delete's commit; a claim already reaped finds no
     * {@code RUNNING} row. The lock is a statement apart from the delete but in the
     * same transaction, so there is no interval in which the claim could be lost
     * unnoticed. Run ids are unique per source; both are matched.
     */
    private static final String LOCK_CLAIM = """
            SELECT 1 FROM rag_ingestion_runs WHERE run_id = ? AND source_id = ? AND status = 'RUNNING' FOR UPDATE
            """;

    /** Never selects {@code content}: listing a source must not read its bytes. */
    private static final String SELECT_METADATA = """
            SELECT source_key, file_id, file_name, mime_type, content_hash, size_bytes, uploaded_at, version
            FROM rag_ingested_files
            """;

    private final Instance<DataSource> dataSourceInstance;
    private volatile boolean schemaInitialized;

    @Inject
    public PostgresIngestedFileStore(Instance<DataSource> dataSourceInstance) {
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
            PostgresSchema.runOnce(dataSourceInstance.get(), "PostgresIngestedFileStore", statement -> {
                statement.execute(CREATE_TABLE);
                statement.execute(ADD_VERSION_COLUMN);
            });
            schemaInitialized = true;
        } catch (SQLException e) {
            throw new IngestedFileStoreException("Could not create the uploaded-file table", e);
        }
    }

    @Override
    public StoredFile store(String sourceKey, String fileName, String mimeType, byte[] content) {
        String fileId = IngestedFileIds.forFileName(fileName);
        String hash = ContentHashes.sha256Bytes(content);
        Instant uploadedAt = Instant.now();
        String version = UUID.randomUUID().toString();

        try (Connection connection = connection();
                PreparedStatement statement = connection.prepareStatement(UPSERT)) {
            statement.setString(1, sourceKey);
            statement.setString(2, fileId);
            statement.setString(3, fileName);
            statement.setString(4, mimeType);
            statement.setString(5, hash);
            statement.setLong(6, content.length);
            statement.setTimestamp(7, Timestamp.from(uploadedAt));
            statement.setBytes(8, content);
            statement.setString(9, version);
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IngestedFileStoreException("Could not store uploaded file '" + fileName + "'", e);
        }
        return new StoredFile(fileId, sourceKey, fileName, mimeType, content.length, hash, uploadedAt, version);
    }

    @Override
    public List<StoredFile> list(String sourceKey) {
        List<StoredFile> files = new ArrayList<>();
        try (Connection connection = connection();
                PreparedStatement statement = connection
                        .prepareStatement(SELECT_METADATA + " WHERE source_key = ? ORDER BY uploaded_at ASC")) {
            statement.setString(1, sourceKey);
            try (ResultSet results = statement.executeQuery()) {
                while (results.next()) {
                    files.add(toStoredFile(results));
                }
            }
        } catch (SQLException e) {
            throw new IngestedFileStoreException("Could not list uploaded files of source " + sourceKey, e);
        }
        return files;
    }

    @Override
    public Optional<StoredFile> find(String sourceKey, String fileId) {
        try (Connection connection = connection();
                PreparedStatement statement = connection
                        .prepareStatement(SELECT_METADATA + " WHERE source_key = ? AND file_id = ?")) {
            statement.setString(1, sourceKey);
            statement.setString(2, fileId);
            try (ResultSet results = statement.executeQuery()) {
                return results.next() ? Optional.of(toStoredFile(results)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IngestedFileStoreException("Could not read uploaded file " + fileId, e);
        }
    }

    @Override
    public Optional<byte[]> load(String sourceKey, String fileId) {
        try (Connection connection = connection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT content FROM rag_ingested_files WHERE source_key = ? AND file_id = ?")) {
            statement.setString(1, sourceKey);
            statement.setString(2, fileId);
            try (ResultSet results = statement.executeQuery()) {
                return results.next() ? Optional.ofNullable(results.getBytes(1)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IngestedFileStoreException("Could not read uploaded file " + fileId, e);
        }
    }

    @Override
    public boolean delete(String sourceKey, String fileId) {
        try (Connection connection = connection();
                PreparedStatement statement = connection.prepareStatement(
                        "DELETE FROM rag_ingested_files WHERE source_key = ? AND file_id = ?")) {
            statement.setString(1, sourceKey);
            statement.setString(2, fileId);
            return statement.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IngestedFileStoreException("Could not delete uploaded file " + fileId, e);
        }
    }

    @Override
    public boolean deleteVersion(String sourceKey, StoredFile listed) {
        return deleteVersion(sourceKey, listed, null);
    }

    /**
     * One transaction: the claim's run row is locked ({@link #LOCK_CLAIM}), then
     * the version-checked delete runs, then the commit releases the lock. A claim
     * that is not the source's running one throws {@link ClaimNotHeldException} and
     * deletes nothing.
     */
    @Override
    public boolean deleteVersionUnderClaim(String sourceKey, StoredFile listed, String claimId) {
        if (claimId == null) {
            throw new IllegalArgumentException("A delete under a claim needs the claim's id");
        }
        return deleteVersion(sourceKey, listed, claimId);
    }

    private boolean deleteVersion(String sourceKey, StoredFile listed, String claimId) {
        if (listed == null) {
            return false;
        }
        try (Connection connection = connection()) {
            if (claimId == null) {
                return deleteListed(connection, sourceKey, listed);
            }
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                try (PreparedStatement lock = connection.prepareStatement(LOCK_CLAIM)) {
                    lock.setString(1, claimId);
                    lock.setString(2, sourceKey);
                    try (ResultSet results = lock.executeQuery()) {
                        if (!results.next()) {
                            connection.rollback();
                            throw new ClaimNotHeldException(sourceKey, claimId);
                        }
                    }
                }
                boolean deleted = deleteListed(connection, sourceKey, listed);
                connection.commit();
                return deleted;
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        } catch (SQLException e) {
            throw new IngestedFileStoreException("Could not delete uploaded file " + listed.fileId(), e);
        }
    }

    private static boolean deleteListed(Connection connection, String sourceKey, StoredFile listed) throws SQLException {
        boolean versioned = listed.version() != null;
        try (PreparedStatement statement = connection.prepareStatement(versioned ? DELETE_VERSION : DELETE_UNVERSIONED)) {
            statement.setString(1, sourceKey);
            statement.setString(2, listed.fileId());
            if (versioned) {
                statement.setString(3, listed.version());
                statement.setString(4, listed.contentHash());
            } else {
                statement.setString(3, listed.contentHash());
            }
            return statement.executeUpdate() > 0;
        }
    }

    /** How long an upload waits for the source's admission before it gives up. */
    private static final long ADMISSION_WAIT_MILLIS = 30_000L;

    /**
     * A session-level advisory lock on the source key, held on a connection of its
     * own for the duration of the action (the action's reads and writes use other
     * connections). Session-level, so a pooled connection is unlocked explicitly in
     * {@code finally}; a connection that dies releases it by itself. Polled with
     * {@code pg_try_advisory_lock} so a stuck holder costs a bounded wait, not a
     * thread.
     */
    @Override
    public <T> T withUploadAdmission(String sourceKey, Supplier<T> action) {
        long lockKey = ("rag_ingested_files:" + sourceKey).hashCode();
        try (Connection lockConnection = connection()) {
            long giveUp = System.nanoTime() + ADMISSION_WAIT_MILLIS * 1_000_000L;
            while (!tryAdvisoryLock(lockConnection, lockKey)) {
                if (System.nanoTime() > giveUp) {
                    throw new IngestedFileStoreException("Another upload to source " + sourceKey + " did not finish in time");
                }
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IngestedFileStoreException("Interrupted while waiting to upload to source " + sourceKey, e);
                }
            }
            try {
                return action.get();
            } finally {
                try (PreparedStatement unlock = lockConnection.prepareStatement("SELECT pg_advisory_unlock(?)")) {
                    unlock.setLong(1, lockKey);
                    unlock.execute();
                } catch (SQLException e) {
                    LOGGER.debugf(e, "Could not release the upload admission of source %s", LogSanitizer.sanitize(sourceKey));
                    discardWhileLocked(lockConnection, sourceKey);
                }
            }
        } catch (SQLException e) {
            throw new IngestedFileStoreException("Could not take the upload admission of source " + sourceKey, e);
        }
    }

    /**
     * A session whose unlock failed must not go back to the pool holding the
     * source's lock (validation of a live connection does not look for advisory
     * locks): every later upload to the source would wait out the admission period.
     * Releases all of the session's locks, and when even that fails, aborts the
     * connection so the session ends and the server drops the lock.
     */
    private static void discardWhileLocked(Connection lockConnection, String sourceKey) {
        try (PreparedStatement unlockAll = lockConnection.prepareStatement("SELECT pg_advisory_unlock_all()")) {
            unlockAll.execute();
        } catch (SQLException again) {
            try {
                lockConnection.abort(Runnable::run);
            } catch (SQLException | RuntimeException abortFailure) {
                LOGGER.warnf(abortFailure, "Could not end the session holding the upload admission of source %s",
                        LogSanitizer.sanitize(sourceKey));
            }
        }
    }

    private static boolean tryAdvisoryLock(Connection connection, long lockKey) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT pg_try_advisory_lock(?)")) {
            statement.setLong(1, lockKey);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() && resultSet.getBoolean(1);
            }
        }
    }

    @Override
    public long deleteAll(String sourceKey) {
        try (Connection connection = connection();
                PreparedStatement statement = connection
                        .prepareStatement("DELETE FROM rag_ingested_files WHERE source_key = ?")) {
            statement.setString(1, sourceKey);
            return statement.executeUpdate();
        } catch (SQLException e) {
            throw new IngestedFileStoreException("Could not delete the uploaded files of source " + sourceKey, e);
        }
    }

    @Override
    public Usage usage(String sourceKey) {
        try (Connection connection = connection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT COUNT(*), COALESCE(SUM(size_bytes), 0) FROM rag_ingested_files WHERE source_key = ?")) {
            statement.setString(1, sourceKey);
            try (ResultSet results = statement.executeQuery()) {
                return results.next()
                        ? new Usage(results.getInt(1), results.getLong(2))
                        : Usage.empty();
            }
        } catch (SQLException e) {
            throw new IngestedFileStoreException("Could not measure the uploaded files of source " + sourceKey, e);
        }
    }

    private static StoredFile toStoredFile(ResultSet results) throws SQLException {
        Timestamp uploadedAt = results.getTimestamp("uploaded_at");
        return new StoredFile(
                results.getString("file_id"),
                results.getString("source_key"),
                results.getString("file_name"),
                results.getString("mime_type"),
                results.getLong("size_bytes"),
                results.getString("content_hash"),
                uploadedAt == null ? Instant.EPOCH : uploadedAt.toInstant(),
                results.getString("version"));
    }
}
