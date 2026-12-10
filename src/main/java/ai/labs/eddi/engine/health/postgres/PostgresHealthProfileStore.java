/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health.postgres;

import ai.labs.eddi.datastore.postgres.PostgresSchema;
import ai.labs.eddi.engine.health.HealthJson;
import ai.labs.eddi.engine.health.HealthStoreException;
import ai.labs.eddi.engine.health.IHealthProfileStore;
import ai.labs.eddi.engine.health.model.HealthProfile;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * PostgreSQL implementation of {@link IHealthProfileStore}: table
 * {@code health_profiles}, primary key the agent id, the profile as JSON text.
 * Created on first use.
 */
@ApplicationScoped
@DefaultBean
public class PostgresHealthProfileStore implements IHealthProfileStore {

    static final String TABLE = "health_profiles";

    static final String CREATE_TABLE = """
            CREATE TABLE IF NOT EXISTS health_profiles (
                agent_id VARCHAR(255) PRIMARY KEY,
                profile TEXT NOT NULL,
                updated_by VARCHAR(512)
            )
            """;
    static final String CREATE_INDEX = "CREATE INDEX IF NOT EXISTS idx_health_profiles_updated_by ON health_profiles (updated_by)";

    static final String UPSERT = "INSERT INTO health_profiles (agent_id, profile, updated_by) VALUES (?, ?, ?) ON CONFLICT (agent_id) DO UPDATE "
            + "SET profile = EXCLUDED.profile, updated_by = EXCLUDED.updated_by";
    /**
     * Serialises the writes of one agent's profile for the rest of the transaction.
     */
    static final String LOCK = "SELECT pg_advisory_xact_lock(hashtext('health_profiles:' || ?))";

    private final Instance<DataSource> dataSourceInstance;
    private volatile boolean schemaInitialized;

    @Inject
    public PostgresHealthProfileStore(Instance<DataSource> dataSourceInstance) {
        this.dataSourceInstance = dataSourceInstance;
    }

    private void ensureSchema() {
        if (schemaInitialized) {
            return;
        }
        try {
            // Serialised across replicas by the shared helper, not just within this bean.
            PostgresSchema.runOnce(dataSourceInstance.get(), "PostgresHealthProfileStore", statement -> {
                statement.execute(CREATE_TABLE);
                statement.execute(CREATE_INDEX);
            });
            schemaInitialized = true;
        } catch (SQLException e) {
            throw new HealthStoreException("Could not create the " + TABLE + " schema", e);
        }
    }

    private Connection connection() throws SQLException {
        ensureSchema();
        return dataSourceInstance.get().getConnection();
    }

    @Override
    public Optional<HealthProfile> read(String agentId) {
        try (Connection c = connection();
                PreparedStatement s = c.prepareStatement("SELECT agent_id, profile FROM health_profiles WHERE agent_id = ?")) {
            s.setString(1, agentId);
            List<HealthProfile> found = read(s);
            return found.stream().findFirst();
        } catch (SQLException e) {
            throw new HealthStoreException("Could not read a health profile", e);
        }
    }

    @Override
    public Map<String, HealthProfile> readAll(Collection<String> agentIds) {
        Map<String, HealthProfile> found = new LinkedHashMap<>();
        if (agentIds == null || agentIds.isEmpty()) {
            return found;
        }
        try (Connection c = connection();
                PreparedStatement s = c.prepareStatement("SELECT agent_id, profile FROM health_profiles WHERE agent_id = ANY(?)")) {
            s.setArray(1, c.createArrayOf("text", agentIds.toArray(new String[0])));
            for (HealthProfile p : read(s)) {
                found.put(p.agentId(), p);
            }
            return found;
        } catch (SQLException e) {
            throw new HealthStoreException("Could not read health profiles", e);
        }
    }

    private static List<HealthProfile> read(PreparedStatement s) throws SQLException {
        List<HealthProfile> found = new ArrayList<>();
        try (ResultSet r = s.executeQuery()) {
            while (r.next()) {
                HealthProfile p = HealthJson.read(r.getString(2), HealthProfile.class);
                found.add(p.withMeta(r.getString(1), Boolean.TRUE, p.updatedAt(), p.updatedBy()));
            }
        }
        return found;
    }

    @Override
    public Optional<HealthProfile> write(HealthProfile profile) {
        try (Connection c = connection()) {
            boolean autoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                // One transaction, serialised per agent: the advisory lock also covers the
                // first save of an agent, where there is no row yet to lock, so the profile
                // read is the one this write replaces.
                try (PreparedStatement lock = c.prepareStatement(LOCK)) {
                    lock.setString(1, profile.agentId());
                    lock.execute();
                }
                Optional<HealthProfile> before;
                try (PreparedStatement s = c.prepareStatement("SELECT agent_id, profile FROM health_profiles WHERE agent_id = ?")) {
                    s.setString(1, profile.agentId());
                    before = read(s).stream().findFirst();
                }
                try (PreparedStatement s = c.prepareStatement(UPSERT)) {
                    s.setString(1, profile.agentId());
                    s.setString(2, HealthJson.write(profile));
                    s.setString(3, profile.updatedBy());
                    s.executeUpdate();
                }
                c.commit();
                return before;
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(autoCommit);
            }
        } catch (SQLException e) {
            throw new HealthStoreException("Could not store a health profile", e);
        }
    }

    @Override
    public Optional<HealthProfile> delete(String agentId) {
        try (Connection c = connection()) {
            boolean autoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                // Same per-agent lock as write(): a write that read its predecessor before
                // this delete cannot upsert after it and hide the delete from the recount.
                try (PreparedStatement lock = c.prepareStatement(LOCK)) {
                    lock.setString(1, agentId);
                    lock.execute();
                }
                Optional<HealthProfile> removed;
                try (PreparedStatement s = c.prepareStatement("DELETE FROM health_profiles WHERE agent_id = ? RETURNING agent_id, profile")) {
                    s.setString(1, agentId);
                    removed = read(s).stream().findFirst();
                }
                c.commit();
                return removed;
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(autoCommit);
            }
        } catch (SQLException e) {
            throw new HealthStoreException("Could not delete a health profile", e);
        }
    }

    @Override
    public long clearAuthor(String userId) {
        if (userId == null) {
            return 0;
        }
        long changed = 0;
        try (Connection c = connection();
                PreparedStatement select = c.prepareStatement("SELECT agent_id, profile FROM health_profiles WHERE updated_by = ?");
                PreparedStatement update = c.prepareStatement(
                        "UPDATE health_profiles SET profile = ?, updated_by = NULL WHERE agent_id = ? AND updated_by = ? AND profile = ?")) {
            select.setString(1, userId);
            List<String[]> rows = new ArrayList<>();
            try (ResultSet r = select.executeQuery()) {
                while (r.next()) {
                    rows.add(new String[]{r.getString(1), r.getString(2)});
                }
            }
            for (String[] row : rows) {
                HealthProfile p = HealthJson.read(row[1], HealthProfile.class);
                // Compare-and-set on the row read: a save in between is left alone.
                update.setString(1, HealthJson.write(p.withMeta(row[0], Boolean.TRUE, p.updatedAt(), null)));
                update.setString(2, row[0]);
                update.setString(3, userId);
                update.setString(4, row[1]);
                changed += update.executeUpdate();
            }
            return changed;
        } catch (SQLException e) {
            throw new HealthStoreException("Could not clear the author of health profiles", e);
        }
    }

    @Override
    public List<HealthProfile> listByAuthor(String userId) {
        if (userId == null) {
            return List.of();
        }
        try (Connection c = connection();
                PreparedStatement s = c.prepareStatement("SELECT agent_id, profile FROM health_profiles WHERE updated_by = ?")) {
            s.setString(1, userId);
            return read(s);
        } catch (SQLException e) {
            throw new HealthStoreException("Could not list health profiles", e);
        }
    }
}
