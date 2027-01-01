/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.configs.changes.ChangeKind;
import ai.labs.eddi.configs.changes.ChangeOrigin;
import ai.labs.eddi.configs.changes.ConfigChange;
import ai.labs.eddi.configs.changes.IConfigChangeStore;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.bson.types.ObjectId;
import org.jboss.logging.Logger;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * PostgreSQL implementation of {@link IConfigChangeStore}: one row per change
 * in {@code config_changes}, with typed, indexed columns.
 */
@ApplicationScoped
@DefaultBean
public class PostgresConfigChangeStore implements IConfigChangeStore {

    private static final Logger LOGGER = Logger.getLogger(PostgresConfigChangeStore.class);

    static final String TABLE = "config_changes";

    private static final String CREATE_TABLE = """
            CREATE TABLE IF NOT EXISTS config_changes (
                id VARCHAR(64) PRIMARY KEY,
                resource_type VARCHAR(255),
                resource_id VARCHAR(255) NOT NULL,
                resource_version INTEGER,
                kind VARCHAR(32) NOT NULL,
                at TIMESTAMPTZ NOT NULL,
                actor TEXT,
                origin VARCHAR(16) NOT NULL,
                client VARCHAR(255),
                via VARCHAR(512),
                note TEXT,
                changeset_id VARCHAR(255),
                based_on_version INTEGER,
                restored_from INTEGER,
                compatible BOOLEAN
            )
            """;

    private static final String[] CREATE_INDEXES = {
            "CREATE INDEX IF NOT EXISTS idx_config_changes_resource_version ON config_changes (resource_id, resource_version)",
            "CREATE INDEX IF NOT EXISTS idx_config_changes_resource_at ON config_changes (resource_id, at DESC, id DESC)",
            "CREATE INDEX IF NOT EXISTS idx_config_changes_type_at ON config_changes (resource_type, at DESC)",
            "CREATE INDEX IF NOT EXISTS idx_config_changes_changeset ON config_changes (changeset_id) WHERE changeset_id IS NOT NULL",
            // Hash, not B-tree: the actor is a principal name of any length, and a B-tree
            // entry over ~2.7 kB is refused, which would fail the append. Only equality
            // is looked up (GDPR erasure and export).
            "CREATE INDEX IF NOT EXISTS idx_config_changes_actor ON config_changes USING hash (actor)"};

    private static final String COLUMNS = "id, resource_type, resource_id, resource_version, kind, at, actor, origin, client, via, note, "
            + "changeset_id, based_on_version, restored_from, compatible";

    private final Instance<DataSource> dataSourceInstance;
    private volatile boolean schemaInitialized = false;

    @Inject
    public PostgresConfigChangeStore(Instance<DataSource> dataSourceInstance) {
        this.dataSourceInstance = PostgresSanitizingDataSource.wrap(dataSourceInstance);
    }

    private synchronized void ensureSchema() {
        if (schemaInitialized) {
            return;
        }
        try {
            PostgresSchema.runOnce(dataSourceInstance.get(), "PostgresConfigChangeStore", stmt -> {
                stmt.execute(CREATE_TABLE);
                for (String index : CREATE_INDEXES) {
                    stmt.execute(index);
                }
            });
            schemaInitialized = true;
            LOGGER.info("PostgresConfigChangeStore schema initialized");
        } catch (SQLException e) {
            throw new RuntimeException("Failed to initialize config_changes table", e);
        }
    }

    @Override
    public ConfigChange append(ConfigChange change) {
        ConfigChange stored = insert(change.withId(new ObjectId().toHexString()), "");
        if (stored == null) {
            throw new IllegalStateException("No row written for a config change of " + change.resourceId());
        }
        return stored;
    }

    @Override
    public ConfigChange appendIfAbsent(String id, ConfigChange change) {
        return insert(change.withId(id), " ON CONFLICT (id) DO NOTHING");
    }

    private ConfigChange insert(ConfigChange stored, String onConflict) {
        // The sanitising data source would store such an actor with U+FFFD in place of
        // the offending characters, the same value another principal may carry.
        IConfigChangeStore.requireStorableActor(stored.actor());
        ensureSchema();
        String sql = "INSERT INTO config_changes (" + COLUMNS + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)" + onConflict;
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, stored.id());
            ps.setString(2, stored.resourceType());
            ps.setString(3, stored.resourceId());
            setNullableInt(ps, 4, stored.resourceVersion());
            ps.setString(5, stored.kind().name());
            ps.setObject(6, timestamp(stored.at()));
            ps.setString(7, stored.actor());
            ps.setString(8, stored.origin().name());
            ps.setString(9, stored.client());
            ps.setString(10, stored.via());
            ps.setString(11, stored.note());
            ps.setString(12, stored.changesetId());
            setNullableInt(ps, 13, stored.basedOnVersion());
            setNullableInt(ps, 14, stored.restoredFrom());
            if (stored.compatible() == null) {
                ps.setNull(15, Types.BOOLEAN);
            } else {
                ps.setBoolean(15, stored.compatible());
            }
            return ps.executeUpdate() == 0 ? null : stored;
        } catch (SQLException e) {
            throw new RuntimeException("Failed to append config change for " + stored.resourceId(), e);
        }
    }

    @Override
    public List<ConfigChange> history(String resourceId, int offset, int limit) {
        ensureSchema();
        String sql = "SELECT " + COLUMNS + " FROM config_changes WHERE resource_id = ? ORDER BY at DESC, id DESC OFFSET ? LIMIT ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, resourceId);
            ps.setInt(2, Math.max(0, offset));
            ps.setInt(3, limit);
            return readAll(ps);
        } catch (SQLException e) {
            throw new RuntimeException("Failed to read config changes of " + resourceId, e);
        }
    }

    @Override
    public List<ConfigChange> forVersions(Collection<VersionRef> versions) {
        if (versions == null || versions.isEmpty()) {
            return List.of();
        }
        ensureSchema();
        StringBuilder sql = new StringBuilder("SELECT ").append(COLUMNS).append(" FROM config_changes WHERE (resource_id, resource_version) IN (");
        for (int i = 0; i < versions.size(); i++) {
            sql.append(i == 0 ? "(?, ?)" : ", (?, ?)");
        }
        sql.append(") ORDER BY at DESC, id DESC");
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            int i = 1;
            for (VersionRef v : versions) {
                ps.setString(i++, v.resourceId());
                ps.setInt(i++, v.resourceVersion());
            }
            return readAll(ps);
        } catch (SQLException e) {
            throw new RuntimeException("Failed to read config changes for " + versions.size() + " versions", e);
        }
    }

    @Override
    public Map<String, ConfigChange> latestFor(Collection<String> resourceIds) {
        Map<String, ConfigChange> latest = new LinkedHashMap<>();
        if (resourceIds == null || resourceIds.isEmpty()) {
            return latest;
        }
        ensureSchema();
        String sql = "SELECT DISTINCT ON (resource_id) " + COLUMNS
                + " FROM config_changes WHERE resource_id = ANY(?) ORDER BY resource_id, at DESC, id DESC";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setArray(1, conn.createArrayOf("varchar", resourceIds.toArray(new String[0])));
            for (ConfigChange row : readAll(ps)) {
                latest.put(row.resourceId(), row);
            }
            return latest;
        } catch (SQLException e) {
            throw new RuntimeException("Failed to read the latest config changes", e);
        }
    }

    @Override
    public List<ConfigChange> byActor(String actor, int limit) {
        if (!IConfigChangeStore.isStorableActor(actor)) {
            // Bound, it would match the rows of the principal it sanitises to.
            return List.of();
        }
        ensureSchema();
        String sql = "SELECT " + COLUMNS + " FROM config_changes WHERE actor = ? ORDER BY at DESC, id DESC LIMIT ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, actor);
            ps.setInt(2, limit);
            return readAll(ps);
        } catch (SQLException e) {
            throw new RuntimeException("Failed to read config changes by actor", e);
        }
    }

    @Override
    public long pseudonymizeActor(String actor, String pseudonym) {
        if (!IConfigChangeStore.isStorableActor(actor)) {
            // Bound, it would rewrite the rows of the principal it sanitises to.
            return 0;
        }
        ensureSchema();
        String sql = "UPDATE config_changes SET actor = ?, note = NULL WHERE actor = ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, pseudonym);
            ps.setString(2, actor);
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to pseudonymize config changes", e);
        }
    }

    @Override
    public boolean pseudonymizeRow(String id, String actor, String pseudonym) {
        if (id == null || actor == null || !IConfigChangeStore.isStorableActor(actor)) {
            return false;
        }
        ensureSchema();
        String sql = "UPDATE config_changes SET actor = ?, note = NULL WHERE id = ? AND actor = ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, pseudonym);
            ps.setString(2, id);
            ps.setString(3, actor);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new RuntimeException("Failed to pseudonymize config change " + id, e);
        }
    }

    private static List<ConfigChange> readAll(PreparedStatement ps) throws SQLException {
        List<ConfigChange> rows = new ArrayList<>();
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                rows.add(read(rs));
            }
        }
        return rows;
    }

    private static ConfigChange read(ResultSet rs) throws SQLException {
        OffsetDateTime at = rs.getObject("at", OffsetDateTime.class);
        Object compatible = rs.getObject("compatible");
        return new ConfigChange(rs.getString("id"), rs.getString("resource_type"), rs.getString("resource_id"), nullableInt(rs, "resource_version"),
                ChangeKind.valueOf(rs.getString("kind")), at == null ? null : at.toInstant(), rs.getString("actor"),
                ChangeOrigin.valueOf(rs.getString("origin")), rs.getString("client"), rs.getString("via"), rs.getString("note"),
                rs.getString("changeset_id"), nullableInt(rs, "based_on_version"), nullableInt(rs, "restored_from"),
                compatible == null ? null : (Boolean) compatible);
    }

    private static Integer nullableInt(ResultSet rs, String column) throws SQLException {
        int value = rs.getInt(column);
        return rs.wasNull() ? null : value;
    }

    private static void setNullableInt(PreparedStatement ps, int index, Integer value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.INTEGER);
        } else {
            ps.setInt(index, value);
        }
    }

    /**
     * Millisecond precision on both backends, so a row reads back equal wherever it
     * was stored.
     */
    private static OffsetDateTime timestamp(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant.truncatedTo(ChronoUnit.MILLIS), ZoneOffset.UTC);
    }
}
