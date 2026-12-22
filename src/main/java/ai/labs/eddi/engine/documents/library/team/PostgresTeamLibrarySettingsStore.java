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
import java.sql.Types;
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
}
