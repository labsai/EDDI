/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.configs.variables.IGlobalVariableStore;
import ai.labs.eddi.configs.variables.model.GlobalVariable;
import ai.labs.eddi.engine.org.OrgSql;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import javax.sql.DataSource;
import java.sql.*;
import java.util.*;

/**
 * PostgreSQL implementation of {@link IGlobalVariableStore}.
 * <p>
 * Uses a dedicated {@code global_variables} table with a composite primary key
 * {@code (tenant_id, key)}. Schema is auto-created on first access.
 *
 * <pre>
 * CREATE TABLE IF NOT EXISTS global_variables (
 *     tenant_id   VARCHAR(255) NOT NULL DEFAULT 'default',
 *     "key"       VARCHAR(255) NOT NULL,
 *     "value"     TEXT NOT NULL,
 *     description TEXT,
 *     exportable  BOOLEAN DEFAULT TRUE,
 *     PRIMARY KEY (tenant_id, "key")
 * );
 * </pre>
 *
 * @author ginccc
 * @since 6.0.0
 */
@ApplicationScoped
@DefaultBean
public class PostgresGlobalVariableStore implements IGlobalVariableStore {

    private static final Logger LOGGER = Logger.getLogger(PostgresGlobalVariableStore.class);

    private static final String CREATE_TABLE = """
            CREATE TABLE IF NOT EXISTS global_variables (
                tenant_id VARCHAR(255) NOT NULL DEFAULT 'default',
                "key" VARCHAR(255) NOT NULL,
                "value" TEXT NOT NULL,
                description TEXT,
                exportable BOOLEAN DEFAULT TRUE,
                PRIMARY KEY (tenant_id, "key")
            )
            """;

    private final Instance<DataSource> dataSourceInstance;
    private volatile boolean schemaInitialized = false;

    @Inject
    public PostgresGlobalVariableStore(Instance<DataSource> dataSourceInstance) {
        this.dataSourceInstance = PostgresSanitizingDataSource.wrap(dataSourceInstance);
    }

    private synchronized void ensureSchema() {
        if (schemaInitialized)
            return;
        try {
            PostgresSchema.runOnce(dataSourceInstance.get(), "PostgresGlobalVariableStore", (conn, stmt) -> {
                stmt.execute(CREATE_TABLE);
                OrgSql.ensureOrgColumn(conn, "global_variables");
            });
            schemaInitialized = true;
            LOGGER.info("PostgresGlobalVariableStore initialized (table=global_variables)");
        } catch (SQLException e) {
            throw new RuntimeException("Failed to initialize global_variables table", e);
        }
    }

    @Override
    public Map<String, String> getAll(String tenantId) {
        ensureSchema();
        Map<String, String> result = new LinkedHashMap<>();
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "SELECT \"key\", \"value\" FROM global_variables WHERE tenant_id = ?" + org.sql() + " ORDER BY \"key\"";
        try (Connection conn = dataSourceInstance.get().getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            org.bind(ps, 2);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.put(rs.getString("key"), rs.getString("value"));
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to list all global variables for tenant: " + tenantId, e);
        }
        return result;
    }

    @Override
    public GlobalVariable get(String tenantId, String key) {
        ensureSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "SELECT tenant_id, \"key\", \"value\", description, exportable FROM global_variables WHERE tenant_id = ? AND \"key\" = ?"
                + org.sql();
        try (Connection conn = dataSourceInstance.get().getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, key);
            org.bind(ps, 3);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return toGlobalVariable(rs);
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to get global variable: " + tenantId + "/" + key, e);
        }
        return null;
    }

    @Override
    public void upsert(GlobalVariable variable) {
        ensureSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = """
                INSERT INTO global_variables (tenant_id, "key", "value", description, exportable, org_id)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT (tenant_id, "key") DO UPDATE
                SET "value" = EXCLUDED."value",
                    description = EXCLUDED.description,
                    exportable = EXCLUDED.exportable
                """ + org.conflictGuard("global_variables");
        try (Connection conn = dataSourceInstance.get().getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, variable.tenantId());
            ps.setString(2, variable.key());
            ps.setString(3, variable.value());
            ps.setString(4, variable.description());
            ps.setBoolean(5, variable.exportable());
            ps.setString(6, OrgSql.stampValue());
            // Before the marker an upsert always writes its row. After it, zero rows means
            // the key's row is another org's: the conflict guard refused to overwrite it.
            if (ps.executeUpdate() == 0 && org.active()) {
                throw new IllegalStateException("[SECURITY] the global variable " + variable.tenantId() + "/" + variable.key()
                        + " belongs to another org; it was not overwritten");
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to upsert global variable: " + variable.tenantId() + "/" + variable.key(), e);
        }
    }

    @Override
    public void delete(String tenantId, String key) {
        ensureSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "DELETE FROM global_variables WHERE tenant_id = ? AND \"key\" = ?" + org.sql();
        try (Connection conn = dataSourceInstance.get().getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, key);
            org.bind(ps, 3);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to delete global variable: " + tenantId + "/" + key, e);
        }
    }

    @Override
    public List<GlobalVariable> listAll(String tenantId) {
        ensureSchema();
        List<GlobalVariable> result = new ArrayList<>();
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "SELECT tenant_id, \"key\", \"value\", description, exportable FROM global_variables WHERE tenant_id = ?" + org.sql()
                + " ORDER BY \"key\"";
        try (Connection conn = dataSourceInstance.get().getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            org.bind(ps, 2);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(toGlobalVariable(rs));
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to list all global variables for tenant: " + tenantId, e);
        }
        return result;
    }

    private static GlobalVariable toGlobalVariable(ResultSet rs) throws SQLException {
        return new GlobalVariable(
                rs.getString("tenant_id"),
                rs.getString("key"),
                rs.getString("value"),
                rs.getString("description"),
                rs.getBoolean("exportable"));
    }
}
