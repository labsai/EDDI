/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security.spaces.settings;

import ai.labs.eddi.engine.org.OrgSql;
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
import java.util.Optional;

/**
 * PostgreSQL implementation of {@link IWorkspaceSettingsStore}: one row per
 * tenant in {@code workspace_settings}, every setting nullable because null is
 * how the model says "not set". Schema is created on first access, following
 * {@code PostgresConnectionSettingsStore}.
 */
@ApplicationScoped
@DefaultBean
public class PostgresWorkspaceSettingsStore implements IWorkspaceSettingsStore {

    private static final Logger LOGGER = Logger.getLogger(PostgresWorkspaceSettingsStore.class);

    static final String CREATE_TABLE = """
            CREATE TABLE IF NOT EXISTS workspace_settings (
                tenant_id VARCHAR(255) PRIMARY KEY,
                default_space TEXT,
                legacy_visibility TEXT,
                updated_at TIMESTAMPTZ,
                updated_by TEXT
            )
            """;

    static final String UPSERT = """
            INSERT INTO workspace_settings (tenant_id, default_space, legacy_visibility, updated_at, updated_by, org_id)
            VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT (tenant_id) DO UPDATE SET
                default_space = EXCLUDED.default_space,
                legacy_visibility = EXCLUDED.legacy_visibility,
                updated_at = EXCLUDED.updated_at,
                updated_by = EXCLUDED.updated_by
            """;

    private final Instance<DataSource> dataSourceInstance;
    private volatile boolean schemaInitialized;

    @Inject
    public PostgresWorkspaceSettingsStore(Instance<DataSource> dataSourceInstance) {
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
                PostgresSchema.runOnce(dataSourceInstance.get(), "PostgresWorkspaceSettingsStore", (conn, statement) -> {
                    statement.execute(CREATE_TABLE);
                    OrgSql.ensureOrgColumn(conn, "workspace_settings");
                });
                schemaInitialized = true;
                LOGGER.info("PostgresWorkspaceSettingsStore initialized (table=workspace_settings)");
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to initialize the workspace_settings table", e);
            }
        }
    }

    @Override
    public Optional<StoredWorkspaceSettings> read(String tenantId) {
        ensureSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT default_space, legacy_visibility, updated_at, updated_by FROM workspace_settings WHERE tenant_id = ?" + org.sql())) {
            statement.setString(1, tenantId);
            org.bind(statement, 2);
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) {
                    return Optional.empty();
                }
                Timestamp updatedAt = row.getTimestamp("updated_at");
                return Optional.of(new StoredWorkspaceSettings(row.getString("default_space"), row.getString("legacy_visibility"),
                        updatedAt == null ? null : updatedAt.toInstant(), row.getString("updated_by")));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read workspace settings for tenant " + tenantId, e);
        }
    }

    @Override
    public void write(String tenantId, StoredWorkspaceSettings settings) {
        ensureSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(UPSERT + org.conflictGuard("workspace_settings"))) {
            statement.setString(1, tenantId);
            statement.setString(2, settings.defaultSpace());
            statement.setString(3, settings.legacyVisibility());
            if (settings.updatedAt() == null) {
                statement.setNull(4, Types.TIMESTAMP_WITH_TIMEZONE);
            } else {
                statement.setTimestamp(4, Timestamp.from(settings.updatedAt()));
            }
            statement.setString(5, settings.updatedBy());
            statement.setString(6, OrgSql.stampValue());
            // Before the marker an upsert always writes its row. After it, zero rows means
            // the tenant's row is another org's: the conflict guard refused to overwrite
            // it.
            if (statement.executeUpdate() == 0 && org.active()) {
                throw new IllegalStateException(
                        "[SECURITY] the workspace settings of tenant " + tenantId + " belong to another org; they were not overwritten");
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to write workspace settings for tenant " + tenantId, e);
        }
    }
}
