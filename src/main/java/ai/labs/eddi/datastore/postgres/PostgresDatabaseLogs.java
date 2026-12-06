/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.engine.model.LogEntry;
import ai.labs.eddi.engine.runtime.IDatabaseLogs;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import jakarta.enterprise.inject.Instance;
import javax.sql.DataSource;
import java.sql.*;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * PostgreSQL implementation of {@link IDatabaseLogs}.
 *
 * @author ginccc
 */
@ApplicationScoped
@DefaultBean
public class PostgresDatabaseLogs implements IDatabaseLogs {

    private static final Logger LOGGER = Logger.getLogger(PostgresDatabaseLogs.class);

    private static final String CREATE_TABLE = """
            CREATE TABLE IF NOT EXISTS database_logs (
                id BIGSERIAL PRIMARY KEY,
                message TEXT,
                level VARCHAR(16),
                logger_name VARCHAR(512),
                timestamp TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                environment VARCHAR(64),
                AGENT_ID TEXT,
                AGENT_VERSION INTEGER,
                conversation_id TEXT,
                user_id TEXT,
                instance_id VARCHAR(128)
            )
            """;

    /** Backs both the newest-first read and the retention sweep's range delete. */
    /**
     * Added after the table first shipped, so it cannot live in
     * {@link #CREATE_TABLE}: that statement is a no-op on an existing table.
     * Existing rows read back with a null exception.
     */
    private static final String ADD_EXCEPTION_COLUMN = "ALTER TABLE database_logs ADD COLUMN IF NOT EXISTS exception TEXT";

    private static final String CREATE_INDEX_TIMESTAMP = "CREATE INDEX IF NOT EXISTS idx_database_logs_ts ON database_logs (timestamp DESC)";

    private final Instance<DataSource> dataSourceInstance;
    private volatile boolean schemaInitialized = false;

    @Inject
    public PostgresDatabaseLogs(Instance<DataSource> dataSourceInstance) {
        this.dataSourceInstance = PostgresSanitizingDataSource.wrap(dataSourceInstance);
    }

    private synchronized void ensureSchema() {
        if (schemaInitialized)
            return;
        try {
            PostgresSchema.runOnce(dataSourceInstance.get(), "PostgresDatabaseLogs", stmt -> {
                stmt.execute(CREATE_TABLE);
                stmt.execute(ADD_EXCEPTION_COLUMN);
                // ids a client chose: one over-long value used to fail the whole batch of log
                // entries it was in
                PostgresSchema.widenToText(stmt, "database_logs", "agent_id");
                PostgresSchema.widenToText(stmt, "database_logs", "conversation_id");
                PostgresSchema.widenToText(stmt, "database_logs", "user_id");
                stmt.execute(CREATE_INDEX_TIMESTAMP);
            });
            schemaInitialized = true;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to initialize database_logs table", e);
        }
    }

    @Override
    public List<LogEntry> getLogs(Environment environment, String agentId, Integer agentVersion, String conversationId, String userId,
                                  String instanceId, Integer skip, Integer limit) {
        ensureSchema();
        return getLogsInternal(environment != null ? environment.toString() : null, agentId, agentVersion, conversationId, userId, instanceId, skip,
                limit);
    }

    @Override
    public void addLogsBatch(List<LogEntry> entries) {
        if (entries == null || entries.isEmpty())
            return;
        try {
            ensureSchema();
        } catch (IllegalStateException e) {
            // A failed or backed-off schema step (no DDL rights, a lock timeout) says
            // nothing about whether the table is there: it usually is, from an earlier
            // start. BoundedLogStore has already taken this batch off its queue and
            // does not put it back, so refusing to try would lose entries the existing
            // table can hold. Write anyway; if the table really is missing, the insert
            // fails and is reported below, as it always was.
            LOGGER.warnv("database_logs schema step did not complete ({0}); writing {1} log entries to the existing table anyway",
                    e.getMessage(), entries.size());
        }

        String sql = """
                INSERT INTO database_logs (message, level, logger_name, timestamp, environment,
                 AGENT_ID, AGENT_VERSION, conversation_id, user_id, instance_id, exception)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            for (LogEntry entry : entries) {
                ps.setString(1, entry.message());
                ps.setString(2, entry.level());
                ps.setString(3, entry.loggerName());
                ps.setTimestamp(4, new Timestamp(entry.timestamp()));
                ps.setString(5, entry.environment());
                ps.setString(6, entry.agentId());
                if (entry.agentVersion() != null) {
                    ps.setInt(7, entry.agentVersion());
                } else {
                    ps.setNull(7, Types.INTEGER);
                }
                ps.setString(8, entry.conversationId());
                ps.setString(9, entry.userId());
                ps.setString(10, entry.instanceId());
                ps.setString(11, entry.exception());
                ps.addBatch();
            }
            ps.executeBatch();
        } catch (SQLException e) {
            LOGGER.errorv("Failed to batch-insert {0} log entries: {1}", entries.size(), e.getMessage());
        }
    }

    private List<LogEntry> getLogsInternal(String environment, String agentId, Integer agentVersion, String conversationId, String userId,
                                           String instanceId, Integer skip, Integer limit) {
        List<LogEntry> logs = new ArrayList<>();
        StringBuilder sql = new StringBuilder("SELECT * FROM database_logs WHERE 1=1");
        List<Object> params = new ArrayList<>();

        if (environment != null) {
            sql.append(" AND environment = ?");
            params.add(environment);
        }
        if (agentId != null) {
            sql.append(" AND AGENT_ID = ?");
            params.add(agentId);
        }
        if (agentVersion != null) {
            sql.append(" AND AGENT_VERSION = ?");
            params.add(agentVersion);
        }
        if (conversationId != null) {
            sql.append(" AND conversation_id = ?");
            params.add(conversationId);
        }
        if (userId != null) {
            sql.append(" AND user_id = ?");
            params.add(userId);
        }
        if (instanceId != null) {
            sql.append(" AND instance_id = ?");
            params.add(instanceId);
        }
        sql.append(" ORDER BY timestamp DESC");
        if (limit != null && limit > 0) {
            sql.append(" LIMIT ").append(limit);
        }
        if (skip != null && skip > 0) {
            sql.append(" OFFSET ").append(skip);
        }

        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            for (int i = 0; i < params.size(); i++) {
                ps.setObject(i + 1, params.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Timestamp ts = rs.getTimestamp("timestamp");
                    logs.add(new LogEntry(ts != null ? ts.getTime() : 0L, rs.getString("level"), rs.getString("logger_name"), rs.getString("message"),
                            rs.getString("environment"), rs.getString("AGENT_ID"), (Integer) rs.getObject("AGENT_VERSION"),
                            rs.getString("conversation_id"), rs.getString("user_id"), rs.getString("instance_id"), rs.getString("exception")));
                }
            }
        } catch (SQLException e) {
            LOGGER.error("Failed to read database logs", e);
        }
        return logs;
    }
    // === GDPR ===

    @Override
    public long pseudonymizeByUserId(String userId, String pseudonym) {
        ensureSchema();
        String sql = "UPDATE database_logs SET user_id = ? WHERE user_id = ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, pseudonym);
            ps.setString(2, userId);
            return ps.executeUpdate();
        } catch (SQLException e) {
            // Thrown, not swallowed: returning 0 made a failed pseudonymisation look
            // like a user with no log entries, and the GDPR cascade then reported the
            // erasure complete while the raw id was still in the table.
            throw new IllegalStateException("Failed to pseudonymize database logs", e);
        }
    }

    @Override
    public long deleteOlderThan(int olderThanDays) {
        if (olderThanDays <= 0) {
            throw new IllegalArgumentException("olderThanDays must be positive, got " + olderThanDays);
        }
        ensureSchema();
        // In batches: the first sweep after retention is switched on may face the
        // whole history, and one DELETE of millions of rows is a single transaction
        // that holds every row lock, bloats WAL and delays vacuum until it ends.
        String sql = "DELETE FROM database_logs WHERE ctid IN (SELECT ctid FROM database_logs WHERE timestamp < ? LIMIT ?)";
        Timestamp cutoff = Timestamp.from(Instant.now().minus(Duration.ofDays(olderThanDays)));
        long total = 0;
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            int deleted;
            do {
                ps.setTimestamp(1, cutoff);
                ps.setInt(2, RETENTION_BATCH_SIZE);
                deleted = ps.executeUpdate();
                total += deleted;
            } while (deleted >= RETENTION_BATCH_SIZE);
            return total;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to delete expired database logs", e);
        }
    }

    /**
     * Rows one retention DELETE removes; the sweep repeats until a batch is short.
     */
    static final int RETENTION_BATCH_SIZE = 10_000;
}
