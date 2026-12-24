/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.team;

import ai.labs.eddi.datastore.postgres.PostgresSanitizingDataSource;
import ai.labs.eddi.datastore.postgres.PostgresSchema;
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
import java.sql.Types;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * PostgreSQL implementation of {@link ITeamLibrarySettingsStore}: one row per
 * team library in {@code team_library_settings}, every limit nullable because
 * null is how the model says "the operator's value". Schema is created on first
 * access, following {@code PostgresWorkspaceSettingsStore}.
 *
 * @since 6.8.0
 */
@ApplicationScoped
@DefaultBean
public class PostgresTeamLibrarySettingsStore implements ITeamLibrarySettingsStore {

    private static final Logger LOGGER = Logger.getLogger(PostgresTeamLibrarySettingsStore.class);

    static final String CREATE_TABLE = """
            CREATE TABLE IF NOT EXISTS team_library_settings (
                owner_key VARCHAR(255) PRIMARY KEY,
                space_id TEXT,
                max_documents INTEGER,
                max_total_bytes BIGINT,
                retention_days INTEGER,
                allow_external_share BOOLEAN NOT NULL DEFAULT FALSE,
                max_concurrent_jobs INTEGER
            )
            """;

    static final String ADD_CHECKED_AT = "ALTER TABLE team_library_settings ADD COLUMN IF NOT EXISTS checked_at TIMESTAMPTZ";
    static final String ADD_ORPHANED_SINCE = "ALTER TABLE team_library_settings ADD COLUMN IF NOT EXISTS orphaned_since TIMESTAMPTZ";

    static final String UPSERT = """
            INSERT INTO team_library_settings (owner_key, space_id, max_documents, max_total_bytes, retention_days,
                allow_external_share, max_concurrent_jobs)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (owner_key) DO UPDATE SET
                space_id = EXCLUDED.space_id,
                max_documents = EXCLUDED.max_documents,
                max_total_bytes = EXCLUDED.max_total_bytes,
                retention_days = EXCLUDED.retention_days,
                allow_external_share = EXCLUDED.allow_external_share,
                max_concurrent_jobs = EXCLUDED.max_concurrent_jobs
            """;

    private final Instance<DataSource> dataSourceInstance;
    private volatile boolean schemaInitialized;

    @Inject
    public PostgresTeamLibrarySettingsStore(Instance<DataSource> dataSourceInstance) {
        this.dataSourceInstance = PostgresSanitizingDataSource.wrap(dataSourceInstance);
    }

    private void ensureSchema() {
        if (schemaInitialized) {
            return;
        }
        synchronized (this) {
            if (schemaInitialized) {
                return;
            }
            try {
                PostgresSchema.runOnce(dataSourceInstance.get(), "PostgresTeamLibrarySettingsStore", statement -> {
                    statement.execute(CREATE_TABLE);
                    statement.execute(ADD_CHECKED_AT);
                    statement.execute(ADD_ORPHANED_SINCE);
                });
                schemaInitialized = true;
                LOGGER.info("PostgresTeamLibrarySettingsStore initialized (table=team_library_settings)");
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to initialize the team_library_settings table", e);
            }
        }
    }

    @Override
    public Optional<TeamLibrarySettings> read(String ownerKey) {
        ensureSchema();
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement("SELECT space_id, max_documents, max_total_bytes, retention_days, "
                        + "allow_external_share, max_concurrent_jobs FROM team_library_settings WHERE owner_key = ?")) {
            statement.setString(1, ownerKey);
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) {
                    return Optional.empty();
                }
                return Optional.of(new TeamLibrarySettings(row.getString("space_id"), row.getObject("max_documents", Integer.class),
                        row.getObject("max_total_bytes", Long.class), row.getObject("retention_days", Integer.class),
                        row.getBoolean("allow_external_share"), row.getObject("max_concurrent_jobs", Integer.class)));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read the settings of team library " + sanitize(ownerKey), e);
        }
    }

    @Override
    public void write(String ownerKey, TeamLibrarySettings settings) {
        ensureSchema();
        try (Connection connection = dataSourceInstance.get().getConnection(); PreparedStatement statement = connection.prepareStatement(UPSERT)) {
            statement.setString(1, ownerKey);
            statement.setString(2, settings.spaceId());
            statement.setObject(3, settings.maxDocuments(), Types.INTEGER);
            statement.setObject(4, settings.maxTotalBytes(), Types.BIGINT);
            statement.setObject(5, settings.retentionDays(), Types.INTEGER);
            statement.setBoolean(6, settings.allowExternalShare());
            statement.setObject(7, settings.maxConcurrentJobs(), Types.INTEGER);
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to write the settings of team library " + sanitize(ownerKey), e);
        }
    }

    @Override
    public void note(String ownerKey, String spaceId) {
        update("INSERT INTO team_library_settings (owner_key, space_id) VALUES (?, ?) ON CONFLICT (owner_key) DO UPDATE "
                + "SET space_id = EXCLUDED.space_id", ownerKey, spaceId);
    }

    @Override
    public boolean restartOrphaned(String ownerKey, Instant since) {
        return update("UPDATE team_library_settings SET orphaned_since = ? WHERE owner_key = ? AND orphaned_since IS NOT NULL", millis(since),
                ownerKey) > 0;
    }

    @Override
    public Optional<TeamLibraryRecord> record(String ownerKey) {
        return records("WHERE owner_key = ?", ownerKey).stream().findFirst();
    }

    @Override
    public List<TeamLibraryRecord> leastRecentlyChecked(int limit) {
        return records("ORDER BY checked_at NULLS FIRST, owner_key LIMIT ?", Math.max(1, limit));
    }

    @Override
    public void checked(String ownerKey, Instant when) {
        update("UPDATE team_library_settings SET checked_at = ? WHERE owner_key = ?", millis(when), ownerKey);
    }

    @Override
    public boolean markOrphaned(String ownerKey, Instant since) {
        return update("UPDATE team_library_settings SET orphaned_since = ? WHERE owner_key = ? AND orphaned_since IS NULL", millis(since),
                ownerKey) > 0;
    }

    @Override
    public boolean clearOrphaned(String ownerKey) {
        return update("UPDATE team_library_settings SET orphaned_since = NULL WHERE owner_key = ? AND orphaned_since IS NOT NULL", ownerKey) > 0;
    }

    /** Milliseconds, as MongoDB keeps a date. */
    private static Timestamp millis(Instant when) {
        return Timestamp.from(when.truncatedTo(ChronoUnit.MILLIS));
    }

    private int update(String sql, Object... params) {
        ensureSchema();
        try (Connection connection = dataSourceInstance.get().getConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, params);
            return statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to update the register of team libraries", e);
        }
    }

    private List<TeamLibraryRecord> records(String tail, Object... params) {
        ensureSchema();
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection
                        .prepareStatement("SELECT owner_key, space_id, orphaned_since FROM team_library_settings " + tail)) {
            bind(statement, params);
            try (ResultSet rows = statement.executeQuery()) {
                List<TeamLibraryRecord> records = new ArrayList<>();
                while (rows.next()) {
                    Timestamp orphanedSince = rows.getTimestamp("orphaned_since");
                    records.add(new TeamLibraryRecord(rows.getString("owner_key"), rows.getString("space_id"),
                            orphanedSince == null ? null : orphanedSince.toInstant()));
                }
                return records;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read the register of team libraries", e);
        }
    }

    private static void bind(PreparedStatement statement, Object... params) throws SQLException {
        for (int i = 0; i < params.length; i++) {
            switch (params[i]) {
                case Timestamp when -> statement.setTimestamp(i + 1, when);
                case Integer number -> statement.setInt(i + 1, number);
                case null, default -> statement.setString(i + 1, (String) params[i]);
            }
        }
    }
}
