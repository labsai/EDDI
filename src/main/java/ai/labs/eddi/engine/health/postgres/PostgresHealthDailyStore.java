/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health.postgres;

import ai.labs.eddi.engine.health.HealthDailyCodec;
import ai.labs.eddi.engine.health.HealthStoreException;
import ai.labs.eddi.engine.health.IHealthDailyStore;
import ai.labs.eddi.engine.health.model.HealthTurnAggregate;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * PostgreSQL implementation of {@link IHealthDailyStore}: table
 * {@code health_daily}, primary key
 * {@code (agent_id, agent_version, origin, day)} with the counters in a
 * {@code JSONB} column ({@link HealthDailyCodec}). A row without a version is
 * stored as version {@code -1} (a primary-key column cannot be null). The day's
 * claimed generation ({@link #claimDay}) is a row of
 * {@code health_daily_fence}, primary key {@code (agent_id, day)}: it outlives
 * a day with no rows. {@link #replaceDay} locks that row and checks it in the
 * transaction that replaces the rows, so a claim made meanwhile waits for the
 * commit, and a superseded rollup stores nothing. The schema is created on
 * first use.
 */
@ApplicationScoped
@DefaultBean
public class PostgresHealthDailyStore implements IHealthDailyStore {

    static final String TABLE = "health_daily";
    /** The stored version of a row without one. */
    static final int NO_VERSION = -1;

    private static final ObjectMapper JSON = new ObjectMapper();

    static final String CREATE_TABLE = """
            CREATE TABLE IF NOT EXISTS health_daily (
                agent_id VARCHAR(255) NOT NULL,
                agent_version INTEGER NOT NULL,
                origin VARCHAR(32) NOT NULL,
                day DATE NOT NULL,
                counters JSONB NOT NULL,
                PRIMARY KEY (agent_id, agent_version, origin, day)
            )
            """;

    static final String CREATE_FENCE_TABLE = """
            CREATE TABLE IF NOT EXISTS health_daily_fence (
                agent_id VARCHAR(255) NOT NULL,
                day DATE NOT NULL,
                generation BIGINT NOT NULL,
                PRIMARY KEY (agent_id, day)
            )
            """;

    static final String[] CREATE_INDEXES = {"CREATE INDEX IF NOT EXISTS idx_health_daily_agent_day ON health_daily (agent_id, day)",
            "CREATE INDEX IF NOT EXISTS idx_health_daily_day ON health_daily (day)",
            "CREATE INDEX IF NOT EXISTS idx_health_daily_fence_day ON health_daily_fence (day)"};

    /**
     * A new claim row starts at a random generation
     * ({@link IHealthDailyStore#newGeneration}), so a claim made after retention
     * deleted the day's earlier claim cannot equal one handed out before.
     */
    static final String CLAIM = "INSERT INTO health_daily_fence (agent_id, day, generation) VALUES (?, ?, ?) ON CONFLICT (agent_id, day) "
            + "DO UPDATE SET generation = health_daily_fence.generation + 1 RETURNING generation";
    /** Locks the day's claim for the replace, if it is still {@code generation}. */
    static final String HOLD_CLAIM = "SELECT 1 FROM health_daily_fence WHERE agent_id = ? AND day = ? AND generation = ? FOR UPDATE";

    static final String UPSERT = "INSERT INTO health_daily (agent_id, agent_version, origin, day, counters) VALUES (?, ?, ?, ?, CAST(? AS JSONB)) "
            + "ON CONFLICT (agent_id, agent_version, origin, day) DO UPDATE SET counters = EXCLUDED.counters";
    static final String SELECT = "SELECT agent_id, agent_version, origin, day, counters::text FROM health_daily ";
    static final String BY_AGENT = SELECT + "WHERE agent_id = ? AND day >= ? AND day <= ?";
    static final String BY_AGENTS = SELECT + "WHERE agent_id = ANY(?) AND day >= ? AND day <= ?";
    static final String FIRST_DAYS = "SELECT agent_version, MIN(day) FROM health_daily WHERE agent_id = ? AND agent_version <> -1 "
            + "AND origin = ANY(?) GROUP BY agent_version";

    private final Instance<DataSource> dataSourceInstance;
    private volatile boolean schemaInitialized;

    @Inject
    public PostgresHealthDailyStore(Instance<DataSource> dataSourceInstance) {
        this.dataSourceInstance = dataSourceInstance;
    }

    private synchronized void ensureSchema() {
        if (schemaInitialized) {
            return;
        }
        try (Connection connection = dataSourceInstance.get().getConnection(); Statement statement = connection.createStatement()) {
            statement.execute(CREATE_TABLE);
            statement.execute(CREATE_FENCE_TABLE);
            for (String index : CREATE_INDEXES) {
                statement.execute(index);
            }
            schemaInitialized = true;
        } catch (SQLException e) {
            throw new HealthStoreException("Could not create the " + TABLE + " schema", e);
        }
    }

    /** The delete of the agent-day's rows not among {@code keep} rows. */
    static String deleteOthers(int keep) {
        StringBuilder sql = new StringBuilder("DELETE FROM health_daily WHERE agent_id = ? AND day = ?");
        for (int i = 0; i < keep; i++) {
            sql.append(" AND NOT (agent_version = ? AND origin = ?)");
        }
        return sql.toString();
    }

    @Override
    public long claimDay(String agentId, LocalDate day) {
        ensureSchema();
        try (Connection connection = dataSourceInstance.get().getConnection(); PreparedStatement statement = connection.prepareStatement(CLAIM)) {
            statement.setString(1, agentId);
            statement.setObject(2, day);
            statement.setLong(3, IHealthDailyStore.newGeneration());
            try (ResultSet r = statement.executeQuery()) {
                if (!r.next()) {
                    throw new HealthStoreException("Could not claim an agent's day for the health rollup", null);
                }
                return r.getLong(1);
            }
        } catch (SQLException e) {
            throw new HealthStoreException("Could not claim an agent's day for the health rollup", e);
        }
    }

    @Override
    public boolean replaceDay(String agentId, LocalDate day, long generation, List<HealthTurnAggregate> rows) {
        ensureSchema();
        try (Connection connection = dataSourceInstance.get().getConnection()) {
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                // Holds the claim until the commit: a newer claim waits for it, and a claim
                // already newer than this rollup's means its rows are stale.
                try (PreparedStatement hold = connection.prepareStatement(HOLD_CLAIM)) {
                    hold.setString(1, agentId);
                    hold.setObject(2, day);
                    hold.setLong(3, generation);
                    try (ResultSet r = hold.executeQuery()) {
                        if (!r.next()) {
                            connection.rollback();
                            return false;
                        }
                    }
                }
                try (PreparedStatement upsert = connection.prepareStatement(UPSERT)) {
                    for (HealthTurnAggregate row : rows) {
                        upsert.setString(1, row.agentId());
                        upsert.setInt(2, row.agentVersion() == null ? NO_VERSION : row.agentVersion());
                        upsert.setString(3, row.origin());
                        upsert.setObject(4, row.day());
                        upsert.setString(5, JSON.writeValueAsString(HealthDailyCodec.counters(row)));
                        upsert.addBatch();
                    }
                    if (!rows.isEmpty()) {
                        upsert.executeBatch();
                    }
                }
                try (PreparedStatement delete = connection.prepareStatement(deleteOthers(rows.size()))) {
                    int i = 1;
                    delete.setString(i++, agentId);
                    delete.setObject(i++, day);
                    for (HealthTurnAggregate row : rows) {
                        delete.setInt(i++, row.agentVersion() == null ? NO_VERSION : row.agentVersion());
                        delete.setString(i++, row.origin());
                    }
                    delete.executeUpdate();
                }
                connection.commit();
                return true;
            } catch (SQLException | JsonProcessingException | RuntimeException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        } catch (SQLException | JsonProcessingException e) {
            throw new HealthStoreException("Could not store the daily health rows of an agent's day", e);
        }
    }

    @Override
    public List<HealthTurnAggregate> find(String agentId, LocalDate from, LocalDate to) {
        ensureSchema();
        try (Connection connection = dataSourceInstance.get().getConnection(); PreparedStatement statement = connection.prepareStatement(BY_AGENT)) {
            statement.setString(1, agentId);
            statement.setObject(2, from);
            statement.setObject(3, to);
            return read(statement);
        } catch (SQLException e) {
            throw new HealthStoreException("Could not read daily health rows", e);
        }
    }

    @Override
    public List<HealthTurnAggregate> findForAgents(Collection<String> agentIds, LocalDate from, LocalDate to) {
        if (agentIds == null || agentIds.isEmpty()) {
            return List.of();
        }
        ensureSchema();
        try (Connection connection = dataSourceInstance.get().getConnection(); PreparedStatement statement = connection.prepareStatement(BY_AGENTS)) {
            statement.setArray(1, connection.createArrayOf("text", agentIds.toArray(new String[0])));
            statement.setObject(2, from);
            statement.setObject(3, to);
            return read(statement);
        } catch (SQLException e) {
            throw new HealthStoreException("Could not read daily health rows", e);
        }
    }

    private static List<HealthTurnAggregate> read(PreparedStatement statement) throws SQLException {
        List<HealthTurnAggregate> rows = new ArrayList<>();
        try (ResultSet r = statement.executeQuery()) {
            while (r.next()) {
                int version = r.getInt(2);
                rows.add(HealthDailyCodec.fromCounters(r.getString(1), version == NO_VERSION ? null : version, r.getString(3),
                        r.getObject(4, LocalDate.class), counters(r.getString(5))));
            }
        }
        return rows;
    }

    static Map<?, ?> counters(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return JSON.readValue(json, Map.class);
        } catch (JsonProcessingException e) {
            return Map.of();
        }
    }

    @Override
    public Map<Integer, LocalDate> firstDayByVersion(String agentId, Collection<String> origins) {
        if (origins == null || origins.isEmpty()) {
            return Map.of();
        }
        ensureSchema();
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(FIRST_DAYS)) {
            statement.setString(1, agentId);
            statement.setArray(2, connection.createArrayOf("text", origins.toArray(new String[0])));
            Map<Integer, LocalDate> first = new TreeMap<>();
            try (ResultSet r = statement.executeQuery()) {
                while (r.next()) {
                    first.put(r.getInt(1), r.getObject(2, LocalDate.class));
                }
            }
            return first;
        } catch (SQLException e) {
            throw new HealthStoreException("Could not read the first day of each agent version", e);
        }
    }

    static final String DELETE_FENCES = "DELETE FROM health_daily_fence WHERE day < ?";
    static final String DELETE_ROWS = "DELETE FROM health_daily WHERE day < ?";

    /**
     * Deletes the claims first and the rows second, in one transaction: the order
     * {@link #replaceDay} locks them in. A replace that holds a claim the delete
     * reaches commits first, and the delete then removes the rows it wrote; a
     * replace that comes after waits for this commit, finds no claim and stores
     * nothing.
     */
    @Override
    public long deleteOlderThan(LocalDate day) {
        ensureSchema();
        try (Connection connection = dataSourceInstance.get().getConnection()) {
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try (PreparedStatement fences = connection.prepareStatement(DELETE_FENCES);
                    PreparedStatement rows = connection.prepareStatement(DELETE_ROWS)) {
                fences.setObject(1, day);
                fences.executeUpdate();
                rows.setObject(1, day);
                long deleted = rows.executeUpdate();
                connection.commit();
                return deleted;
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        } catch (SQLException e) {
            throw new HealthStoreException("Could not delete expired daily health rows", e);
        }
    }
}
