/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health.postgres;

import ai.labs.eddi.datastore.postgres.PostgresSchema;
import ai.labs.eddi.engine.health.HealthStoreException;
import ai.labs.eddi.engine.health.IHealthDirtyDayStore;
import ai.labs.eddi.engine.health.model.HealthDirtyDay;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.TreeSet;
import java.util.UUID;

/**
 * PostgreSQL implementation of {@link IHealthDirtyDayStore}: table
 * {@code health_dirty}, primary key {@code (agent_id, day)}. Created on first
 * use, through {@link PostgresSchema#runOnce}; the state table it shares with
 * the outcome store through {@link PostgresHealthRollupState}.
 */
@ApplicationScoped
@DefaultBean
public class PostgresHealthDirtyDayStore implements IHealthDirtyDayStore {

    static final String TABLE = "health_dirty";

    static final String CREATE_TABLE = """
            CREATE TABLE IF NOT EXISTS health_dirty (
                agent_id VARCHAR(255) NOT NULL,
                day DATE NOT NULL,
                token VARCHAR(64) NOT NULL,
                marked_at_ms BIGINT NOT NULL,
                attempts INTEGER NOT NULL DEFAULT 0,
                dirty_since_ms BIGINT,
                PRIMARY KEY (agent_id, day)
            )
            """;
    static final String CREATE_INDEX = "CREATE INDEX IF NOT EXISTS idx_health_dirty_marked ON health_dirty (marked_at_ms)";
    /**
     * When the entry was first marked: written on insert only, never by a re-mark
     * or a deferral, so it says how long the day has waited. Null on a row written
     * before the column existed; such a row is judged on {@code marked_at_ms}.
     */
    static final String SINCE_COLUMN = "dirty_since_ms";
    static final String ADD_SINCE_COLUMN = "ALTER TABLE health_dirty ADD COLUMN IF NOT EXISTS dirty_since_ms BIGINT";
    /**
     * The self-heal watermark's row in the rollup's own state table
     * ({@link PostgresHealthRollupState}), apart from the queue.
     */
    static final String WATERMARK = "self-heal";
    /** The step of {@link PostgresSchema#runOnce} for the queue table. */
    static final String SCHEMA_STEP = "PostgresHealthDirtyDayStore";

    static final String MARK = "INSERT INTO health_dirty (agent_id, day, token, marked_at_ms, dirty_since_ms) VALUES (?, ?, ?, ?, ?) "
            + "ON CONFLICT (agent_id, day) DO UPDATE SET token = EXCLUDED.token, marked_at_ms = EXCLUDED.marked_at_ms, attempts = 0";
    static final String OLDEST = "SELECT agent_id, day, token, marked_at_ms, attempts FROM health_dirty ORDER BY marked_at_ms LIMIT ?";
    static final String DEFER = "UPDATE health_dirty SET marked_at_ms = ?, attempts = attempts + 1 WHERE agent_id = ? AND day = ? AND token = ? "
            + "RETURNING attempts";
    static final String READ_WATERMARK = "SELECT at_ms FROM health_rollup_state WHERE name = ?";
    static final String WRITE_WATERMARK = "INSERT INTO health_rollup_state (name, at_ms) VALUES (?, ?) ON CONFLICT (name) DO UPDATE SET at_ms = "
            + "EXCLUDED.at_ms";
    static final String CLEAR = "DELETE FROM health_dirty WHERE agent_id = ? AND day = ? AND token = ?";
    /**
     * Moves dirty_since up to a rollup's start, never back; only a re-marked entry.
     */
    static final String ROLLED_UP_FROM = "UPDATE health_dirty SET dirty_since_ms = GREATEST(COALESCE(dirty_since_ms, 0), ?) "
            + "WHERE agent_id = ? AND day = ? AND token <> ?";
    static final String EARLIEST = "SELECT MIN(day) FROM health_dirty WHERE agent_id = ? AND COALESCE(dirty_since_ms, marked_at_ms) < ?";
    static final String EARLIEST_FROM = "SELECT MIN(day) FROM health_dirty WHERE agent_id = ? AND day >= ? AND (COALESCE(dirty_since_ms, marked_at_ms) < ? "
            + "OR attempts > 0)";
    static final String OLDEST_SINCE = "SELECT MIN(COALESCE(dirty_since_ms, marked_at_ms)) FROM health_dirty";

    private final Instance<DataSource> dataSourceInstance;
    private volatile boolean schemaInitialized;

    @Inject
    public PostgresHealthDirtyDayStore(Instance<DataSource> dataSourceInstance) {
        this.dataSourceInstance = dataSourceInstance;
    }

    private void ensureSchema() {
        if (schemaInitialized) {
            return;
        }
        try {
            DataSource dataSource = dataSourceInstance.get();
            PostgresSchema.runOnce(dataSource, SCHEMA_STEP, statement -> {
                statement.execute(CREATE_TABLE);
                statement.execute(CREATE_INDEX);
                // A table created before dirty_since_ms existed. Only when missing: an ALTER
                // TABLE takes an ACCESS EXCLUSIVE lock even when it changes nothing.
                if (PostgresSchema.columnMissing(statement, TABLE, SINCE_COLUMN)) {
                    statement.execute(ADD_SINCE_COLUMN);
                }
            });
            // Shared with the outcome store: created under the same schema lock as there.
            PostgresHealthRollupState.ensure(dataSource);
            schemaInitialized = true;
        } catch (SQLException e) {
            throw new HealthStoreException("Could not create the " + TABLE + " schema", e);
        }
    }

    @Override
    public void mark(String agentId, Collection<LocalDate> days) {
        if (agentId == null || days == null || days.isEmpty()) {
            return;
        }
        ensureSchema();
        try (Connection connection = dataSourceInstance.get().getConnection(); PreparedStatement statement = connection.prepareStatement(MARK)) {
            long now = System.currentTimeMillis();
            for (LocalDate day : new TreeSet<>(days)) {
                statement.setString(1, agentId);
                statement.setObject(2, day);
                statement.setString(3, UUID.randomUUID().toString());
                statement.setLong(4, now);
                statement.setLong(5, now);
                statement.addBatch();
            }
            statement.executeBatch();
        } catch (SQLException e) {
            throw new HealthStoreException("Could not mark health days dirty", e);
        }
    }

    @Override
    public List<HealthDirtyDay> oldest(int limit) {
        ensureSchema();
        try (Connection connection = dataSourceInstance.get().getConnection(); PreparedStatement statement = connection.prepareStatement(OLDEST)) {
            statement.setInt(1, Math.max(1, limit));
            List<HealthDirtyDay> entries = new ArrayList<>();
            try (ResultSet r = statement.executeQuery()) {
                while (r.next()) {
                    entries.add(
                            new HealthDirtyDay(r.getString(1), r.getObject(2, LocalDate.class), r.getString(3), Instant.ofEpochMilli(r.getLong(4)),
                                    r.getInt(5)));
                }
            }
            return entries;
        } catch (SQLException e) {
            throw new HealthStoreException("Could not read dirty health days", e);
        }
    }

    @Override
    public boolean clear(HealthDirtyDay entry) {
        ensureSchema();
        try (Connection connection = dataSourceInstance.get().getConnection(); PreparedStatement statement = connection.prepareStatement(CLEAR)) {
            statement.setString(1, entry.agentId());
            statement.setObject(2, entry.day());
            statement.setString(3, entry.token());
            return statement.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new HealthStoreException("Could not clear a dirty health day", e);
        }
    }

    @Override
    public void rolledUpFrom(HealthDirtyDay entry, Instant rolledFrom) {
        ensureSchema();
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(ROLLED_UP_FROM)) {
            statement.setLong(1, rolledFrom.toEpochMilli());
            statement.setString(2, entry.agentId());
            statement.setObject(3, entry.day());
            statement.setString(4, entry.token());
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new HealthStoreException("Could not update a dirty health day", e);
        }
    }

    @Override
    public int defer(HealthDirtyDay entry, Instant now) {
        ensureSchema();
        try (Connection connection = dataSourceInstance.get().getConnection(); PreparedStatement statement = connection.prepareStatement(DEFER)) {
            statement.setLong(1, now.toEpochMilli());
            statement.setString(2, entry.agentId());
            statement.setObject(3, entry.day());
            statement.setString(4, entry.token());
            try (ResultSet r = statement.executeQuery()) {
                return r.next() ? r.getInt(1) : 0;
            }
        } catch (SQLException e) {
            throw new HealthStoreException("Could not defer a dirty health day", e);
        }
    }

    @Override
    public Optional<LocalDate> earliestPending(String agentId, Instant markedBefore) {
        ensureSchema();
        try (Connection connection = dataSourceInstance.get().getConnection(); PreparedStatement statement = connection.prepareStatement(EARLIEST)) {
            statement.setString(1, agentId);
            statement.setLong(2, markedBefore.toEpochMilli());
            try (ResultSet r = statement.executeQuery()) {
                return r.next() ? Optional.ofNullable(r.getObject(1, LocalDate.class)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new HealthStoreException("Could not read dirty health days", e);
        }
    }

    @Override
    public Optional<LocalDate> earliestPendingFrom(String agentId, LocalDate from, Instant markedBefore) {
        ensureSchema();
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(EARLIEST_FROM)) {
            statement.setString(1, agentId);
            statement.setObject(2, from);
            statement.setLong(3, markedBefore.toEpochMilli());
            try (ResultSet r = statement.executeQuery()) {
                return r.next() ? Optional.ofNullable(r.getObject(1, LocalDate.class)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new HealthStoreException("Could not read dirty health days", e);
        }
    }

    @Override
    public Optional<Instant> oldestDirtySince() {
        ensureSchema();
        try (Connection connection = dataSourceInstance.get().getConnection();
                Statement statement = connection.createStatement();
                ResultSet r = statement.executeQuery(OLDEST_SINCE)) {
            if (!r.next()) {
                return Optional.empty();
            }
            long since = r.getLong(1);
            return r.wasNull() ? Optional.empty() : Optional.of(Instant.ofEpochMilli(since));
        } catch (SQLException e) {
            throw new HealthStoreException("Could not read dirty health days", e);
        }
    }

    @Override
    public Optional<Instant> selfHealWatermark() {
        ensureSchema();
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(READ_WATERMARK)) {
            statement.setString(1, WATERMARK);
            try (ResultSet r = statement.executeQuery()) {
                return r.next() ? Optional.of(Instant.ofEpochMilli(r.getLong(1))) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new HealthStoreException("Could not read the health rollup watermark", e);
        }
    }

    @Override
    public void setSelfHealWatermark(Instant at) {
        ensureSchema();
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(WRITE_WATERMARK)) {
            statement.setString(1, WATERMARK);
            statement.setLong(2, at.toEpochMilli());
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new HealthStoreException("Could not store the health rollup watermark", e);
        }
    }

    @Override
    public long count() {
        ensureSchema();
        try (Connection connection = dataSourceInstance.get().getConnection();
                Statement statement = connection.createStatement();
                ResultSet r = statement.executeQuery("SELECT COUNT(*) FROM health_dirty")) {
            return r.next() ? r.getLong(1) : 0L;
        } catch (SQLException e) {
            throw new HealthStoreException("Could not count dirty health days", e);
        }
    }
}
