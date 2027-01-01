/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.engine.org.OrgSql;
import ai.labs.eddi.engine.triggermanagement.IAgentTriggerStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.triggermanagement.model.AgentTriggerConfiguration;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import jakarta.enterprise.inject.Instance;
import javax.sql.DataSource;
import java.sql.*;
import java.util.ArrayList;
import java.util.List;

/**
 * PostgreSQL implementation of {@link IAgentTriggerStore}.
 */
@ApplicationScoped
@DefaultBean
public class PostgresAgentTriggerStore implements IAgentTriggerStore {

    private static final Logger LOGGER = Logger.getLogger(PostgresAgentTriggerStore.class);

    /** Postgres SQLSTATE for a unique violation. */
    static final String UNIQUE_VIOLATION = "23505";

    private static final String CREATE_TABLE = """
            CREATE TABLE IF NOT EXISTS agent_triggers (
                intent VARCHAR(255) PRIMARY KEY,
                data JSONB NOT NULL,
                created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
            )
            """;

    private final Instance<DataSource> dataSourceInstance;
    private final IJsonSerialization jsonSerialization;
    private volatile boolean schemaInitialized = false;

    @Inject
    public PostgresAgentTriggerStore(Instance<DataSource> dataSourceInstance, IJsonSerialization jsonSerialization) {
        this.dataSourceInstance = PostgresSanitizingDataSource.wrap(dataSourceInstance);
        this.jsonSerialization = jsonSerialization;
    }

    private synchronized void ensureSchema() {
        if (schemaInitialized)
            return;
        try {
            PostgresSchema.runOnce(dataSourceInstance.get(), "PostgresAgentTriggerStore", (conn, stmt) -> {
                stmt.execute(CREATE_TABLE);
                OrgSql.ensureOrgColumn(conn, "agent_triggers");
            });
            schemaInitialized = true;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to initialize agent_triggers table", e);
        }
    }

    @Override
    public List<AgentTriggerConfiguration> readAllAgentTriggers() throws IResourceStore.ResourceStoreException {
        ensureSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "SELECT data FROM agent_triggers" + org.where();
        List<AgentTriggerConfiguration> triggers = new ArrayList<>();
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            org.bind(ps, 1);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    triggers.add(jsonSerialization.deserialize(rs.getString("data"), AgentTriggerConfiguration.class));
                }
            }
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException(e.getLocalizedMessage(), e);
        }
        return triggers;
    }

    @Override
    public AgentTriggerConfiguration readAgentTrigger(String intent)
            throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException {
        ensureSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "SELECT data FROM agent_triggers WHERE intent = ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql + org.sql())) {
            ps.setString(1, intent);
            org.bind(ps, 2);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return jsonSerialization.deserialize(rs.getString("data"), AgentTriggerConfiguration.class);
                }
            }
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException(e.getLocalizedMessage(), e);
        }
        throw new IResourceStore.ResourceNotFoundException(String.format("AgentTriggerConfiguration with intent=%s does not exist", intent));
    }

    @Override
    public void updateAgentTrigger(String intent, AgentTriggerConfiguration agentTriggerConfiguration)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        ensureSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "UPDATE agent_triggers SET data = ?::jsonb WHERE intent = ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql + org.sql())) {
            ps.setString(1, jsonSerialization.serialize(agentTriggerConfiguration));
            ps.setString(2, intent);
            org.bind(ps, 3);
            int rows = ps.executeUpdate();
            if (rows == 0) {
                throw new IResourceStore.ResourceNotFoundException(String.format("AgentTriggerConfiguration with intent=%s does not exist", intent));
            }
        } catch (IResourceStore.ResourceNotFoundException e) {
            throw e;
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException(e.getLocalizedMessage(), e);
        }
    }

    @Override
    public void createAgentTrigger(AgentTriggerConfiguration agentTriggerConfiguration)
            throws IResourceStore.ResourceAlreadyExistsException, IResourceStore.ResourceStoreException {
        ensureSchema();
        // Check existence
        OrgSql.Predicate org = OrgSql.predicate();
        String check = "SELECT 1 FROM agent_triggers WHERE intent = ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(check + org.sql())) {
            ps.setString(1, agentTriggerConfiguration.getIntent());
            org.bind(ps, 2);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    throw alreadyExists(agentTriggerConfiguration.getIntent());
                }
            }
        } catch (IResourceStore.ResourceAlreadyExistsException e) {
            throw e;
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException(e.getLocalizedMessage(), e);
        }

        String sql = "INSERT INTO agent_triggers (intent, data, org_id) VALUES (?, ?::jsonb, ?)";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, agentTriggerConfiguration.getIntent());
            ps.setString(2, jsonSerialization.serialize(agentTriggerConfiguration));
            ps.setString(3, OrgSql.stampValue());
            ps.executeUpdate();
        } catch (SQLException e) {
            // The check above and this insert are not atomic, and the check sees this org's
            // triggers only: a concurrent create, or another org's trigger for the intent,
            // is refused by the primary key. Answered as the check would have, so neither
            // the driver's text nor the other org reaches the caller.
            if (UNIQUE_VIOLATION.equals(e.getSQLState())) {
                throw alreadyExists(agentTriggerConfiguration.getIntent());
            }
            throw new IResourceStore.ResourceStoreException(e.getLocalizedMessage(), e);
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException(e.getLocalizedMessage(), e);
        }
    }

    private static IResourceStore.ResourceAlreadyExistsException alreadyExists(String intent) {
        return new IResourceStore.ResourceAlreadyExistsException(
                String.format("AgentTriggerConfiguration with intent=%s already exists", intent));
    }

    /**
     * Conditional on the stored {@code data} being the exact value just compared
     * (JSONB equality), so a write that lands in between makes this one match no
     * row.
     */
    @Override
    public boolean updateAgentTriggerIfUnchanged(String intent, AgentTriggerConfiguration expected, AgentTriggerConfiguration update)
            throws IResourceStore.ResourceStoreException {
        String current = currentIfRoutingAs(intent, expected);
        if (current == null) {
            return false;
        }
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "UPDATE agent_triggers SET data = ?::jsonb WHERE intent = ? AND data = ?::jsonb";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql + org.sql())) {
            ps.setString(1, jsonSerialization.serialize(update));
            ps.setString(2, intent);
            ps.setString(3, current);
            org.bind(ps, 4);
            return ps.executeUpdate() == 1;
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException(e.getLocalizedMessage(), e);
        }
    }

    @Override
    public boolean deleteAgentTriggerIfUnchanged(String intent, AgentTriggerConfiguration expected) throws IResourceStore.ResourceStoreException {
        String current = currentIfRoutingAs(intent, expected);
        if (current == null) {
            return false;
        }
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "DELETE FROM agent_triggers WHERE intent = ? AND data = ?::jsonb";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql + org.sql())) {
            ps.setString(1, intent);
            ps.setString(2, current);
            org.bind(ps, 3);
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException(e.getLocalizedMessage(), e);
        }
    }

    /**
     * The stored JSON, or {@code null} when the row is gone or routes differently.
     */
    private String currentIfRoutingAs(String intent, AgentTriggerConfiguration expected) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "SELECT data FROM agent_triggers WHERE intent = ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql + org.sql())) {
            ps.setString(1, intent);
            org.bind(ps, 2);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                String data = rs.getString("data");
                AgentTriggerConfiguration stored = jsonSerialization.deserialize(data, AgentTriggerConfiguration.class);
                return IAgentTriggerStore.routesIdentically(expected, stored) ? data : null;
            }
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException(e.getLocalizedMessage(), e);
        }
    }

    @Override
    public void deleteAgentTrigger(String intent) throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException {
        ensureSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "DELETE FROM agent_triggers WHERE intent = ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql + org.sql())) {
            ps.setString(1, intent);
            org.bind(ps, 2);
            int rows = ps.executeUpdate();
            if (rows == 0) {
                throw new IResourceStore.ResourceNotFoundException(
                        String.format("AgentTriggerConfiguration with intent=%s does not exist", intent));
            }
        } catch (IResourceStore.ResourceNotFoundException e) {
            throw e;
        } catch (SQLException e) {
            LOGGER.error("Failed to delete Agent trigger intent=" + intent, e);
            throw new IResourceStore.ResourceStoreException(e.getLocalizedMessage(), e);
        }
    }
}
