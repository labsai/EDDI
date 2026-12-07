/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl.pendingdelete;

import ai.labs.eddi.datastore.postgres.PostgresSanitizingDataSource;
import ai.labs.eddi.datastore.postgres.PostgresSchema;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import javax.sql.DataSource;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * PostgreSQL implementation of {@link IPendingSubAgentDeleteStore}: one row per
 * agent in {@code subagent_pending_deletes}.
 * <p>
 * {@link #record} is an {@code INSERT ... ON CONFLICT DO UPDATE} that OR-s the
 * leftover flags with the stored ones; {@link #recordUnconfirmed} also keeps
 * {@code unconfirmed} set and unions {@code restore_records}. {@link #claimDue}
 * is one {@code UPDATE} over a {@code SELECT ... FOR UPDATE SKIP LOCKED}:
 * concurrent sweeps on other nodes skip the rows one of them is claiming
 * instead of claiming them twice.
 */
@ApplicationScoped
@DefaultBean
public class PostgresPendingSubAgentDeleteStore implements IPendingSubAgentDeleteStore {

    static final String TABLE = "subagent_pending_deletes";

    private static final String CREATE_TABLE = """
            CREATE TABLE IF NOT EXISTS subagent_pending_deletes (
                agent_id VARCHAR(255) PRIMARY KEY,
                history_left BOOLEAN NOT NULL,
                records_left BOOLEAN NOT NULL,
                attempts INT NOT NULL,
                next_attempt_at_ms BIGINT NOT NULL,
                exhausted BOOLEAN NOT NULL,
                claim_id VARCHAR(64),
                recorded_at_ms BIGINT NOT NULL,
                unconfirmed BOOLEAN NOT NULL DEFAULT FALSE,
                restore_records TEXT[] NOT NULL DEFAULT '{}'
            )
            """;

    /** For a table created before the two columns existed. */
    private static final String ADD_UNCONFIRMED = "ALTER TABLE subagent_pending_deletes ADD COLUMN IF NOT EXISTS unconfirmed BOOLEAN NOT NULL DEFAULT FALSE";
    private static final String ADD_RESTORE_RECORDS = "ALTER TABLE subagent_pending_deletes ADD COLUMN IF NOT EXISTS restore_records TEXT[] NOT NULL DEFAULT '{}'";

    private static final String CREATE_DUE_INDEX = "CREATE INDEX IF NOT EXISTS idx_subagent_pending_due ON subagent_pending_deletes "
            + "(exhausted, next_attempt_at_ms)";

    private static final String RECORD = """
            INSERT INTO subagent_pending_deletes (agent_id, history_left, records_left, attempts, next_attempt_at_ms, exhausted, claim_id,
                recorded_at_ms)
            VALUES (?, ?, ?, 0, ?, FALSE, NULL, ?)
            ON CONFLICT (agent_id) DO UPDATE SET
                history_left = subagent_pending_deletes.history_left OR EXCLUDED.history_left,
                records_left = subagent_pending_deletes.records_left OR EXCLUDED.records_left,
                attempts = 0,
                next_attempt_at_ms = EXCLUDED.next_attempt_at_ms,
                exhausted = FALSE,
                claim_id = NULL
            """;

    private static final String RECORD_UNCONFIRMED = """
            INSERT INTO subagent_pending_deletes (agent_id, history_left, records_left, attempts, next_attempt_at_ms, exhausted, claim_id,
                recorded_at_ms, unconfirmed, restore_records)
            VALUES (?, TRUE, TRUE, 0, ?, FALSE, NULL, ?, TRUE, ?)
            ON CONFLICT (agent_id) DO UPDATE SET
                history_left = TRUE,
                records_left = TRUE,
                attempts = 0,
                next_attempt_at_ms = EXCLUDED.next_attempt_at_ms,
                exhausted = FALSE,
                claim_id = NULL,
                unconfirmed = TRUE,
                restore_records = ARRAY(SELECT DISTINCT unnest(subagent_pending_deletes.restore_records || EXCLUDED.restore_records))
            """;

    private static final String CLAIM = """
            UPDATE subagent_pending_deletes SET next_attempt_at_ms = ?, claim_id = ?
            WHERE agent_id IN (
                SELECT agent_id FROM subagent_pending_deletes
                WHERE exhausted = FALSE AND next_attempt_at_ms <= ?
                ORDER BY next_attempt_at_ms
                LIMIT ?
                FOR UPDATE SKIP LOCKED)
            RETURNING agent_id, history_left, records_left, attempts, next_attempt_at_ms, exhausted, claim_id, unconfirmed, restore_records
            """;

    private static final String COMPLETE = "DELETE FROM subagent_pending_deletes WHERE agent_id = ? AND claim_id = ?";

    private static final String RESCHEDULE = """
            UPDATE subagent_pending_deletes
            SET history_left = ?, records_left = ?, attempts = ?, next_attempt_at_ms = ?, exhausted = ?, claim_id = NULL,
                unconfirmed = unconfirmed AND ?,
                restore_records = CASE WHEN ? THEN restore_records ELSE '{}' END
            WHERE agent_id = ? AND claim_id = ?
            """;

    private static final String FIND = "SELECT agent_id, history_left, records_left, attempts, next_attempt_at_ms, exhausted, claim_id, unconfirmed, "
            + "restore_records "
            + "FROM subagent_pending_deletes WHERE agent_id = ?";

    /**
     * Resolved lazily, never at construction: on a MongoDB deployment the
     * datasource bean is inactive, and resolving it while the bean is built would
     * abort the boot.
     */
    private final Instance<DataSource> dataSourceInstance;
    private volatile boolean schemaInitialized;

    @Inject
    public PostgresPendingSubAgentDeleteStore(Instance<DataSource> dataSourceInstance) {
        this.dataSourceInstance = PostgresSanitizingDataSource.wrap(dataSourceInstance);
    }

    private synchronized void createSchema() {
        if (schemaInitialized) {
            return;
        }
        try {
            PostgresSchema.runOnce(dataSourceInstance.get(), "PostgresPendingSubAgentDeleteStore", statement -> {
                statement.execute(CREATE_TABLE);
                statement.execute(ADD_UNCONFIRMED);
                statement.execute(ADD_RESTORE_RECORDS);
                statement.execute(CREATE_DUE_INDEX);
            });
            schemaInitialized = true;
        } catch (SQLException e) {
            // schemaInitialized stays false, so the next call retries the DDL.
            throw new StoreException("Could not create the " + TABLE + " schema", e);
        }
    }

    @Override
    public void record(String agentId, boolean historyLeft, boolean recordsLeft, Instant firstAttemptAt) {
        createSchema();
        try (Connection connection = dataSourceInstance.get().getConnection(); PreparedStatement statement = connection.prepareStatement(RECORD)) {
            statement.setString(1, agentId);
            statement.setBoolean(2, historyLeft);
            statement.setBoolean(3, recordsLeft);
            statement.setLong(4, firstAttemptAt.toEpochMilli());
            statement.setLong(5, Instant.now().toEpochMilli());
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new StoreException("Could not record a pending sub-agent delete", e);
        }
    }

    @Override
    public void recordUnconfirmed(String agentId, List<String> restoreRecords, Instant firstAttemptAt) {
        createSchema();
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(RECORD_UNCONFIRMED)) {
            statement.setString(1, agentId);
            statement.setLong(2, firstAttemptAt.toEpochMilli());
            statement.setLong(3, Instant.now().toEpochMilli());
            statement.setArray(4, connection.createArrayOf("text", (restoreRecords == null ? List.<String>of() : restoreRecords).toArray()));
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new StoreException("Could not record a pending sub-agent delete", e);
        }
    }

    @Override
    public List<PendingSubAgentDelete> claimDue(Instant now, Instant claimUntil, String claimId, int max) {
        createSchema();
        try (Connection connection = dataSourceInstance.get().getConnection(); PreparedStatement statement = connection.prepareStatement(CLAIM)) {
            statement.setLong(1, claimUntil.toEpochMilli());
            statement.setString(2, claimId);
            statement.setLong(3, now.toEpochMilli());
            statement.setInt(4, max);
            List<PendingSubAgentDelete> claimed = new ArrayList<>();
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    claimed.add(toMarker(rows));
                }
            }
            return claimed;
        } catch (SQLException e) {
            throw new StoreException("Could not claim pending sub-agent deletes", e);
        }
    }

    @Override
    public boolean complete(String agentId, String claimId) {
        createSchema();
        try (Connection connection = dataSourceInstance.get().getConnection(); PreparedStatement statement = connection.prepareStatement(COMPLETE)) {
            statement.setString(1, agentId);
            statement.setString(2, claimId);
            return statement.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new StoreException("Could not clear a pending sub-agent delete", e);
        }
    }

    @Override
    public boolean reschedule(String agentId, String claimId, boolean historyLeft, boolean recordsLeft, int attempts, Instant nextAttemptAt,
                              boolean exhausted, boolean unconfirmed) {
        createSchema();
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(RESCHEDULE)) {
            statement.setBoolean(1, historyLeft);
            statement.setBoolean(2, recordsLeft);
            statement.setInt(3, attempts);
            statement.setLong(4, nextAttemptAt.toEpochMilli());
            statement.setBoolean(5, exhausted);
            statement.setBoolean(6, unconfirmed);
            statement.setBoolean(7, unconfirmed);
            statement.setString(8, agentId);
            statement.setString(9, claimId);
            return statement.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new StoreException("Could not reschedule a pending sub-agent delete", e);
        }
    }

    @Override
    public PendingSubAgentDelete find(String agentId) {
        createSchema();
        try (Connection connection = dataSourceInstance.get().getConnection(); PreparedStatement statement = connection.prepareStatement(FIND)) {
            statement.setString(1, agentId);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? toMarker(rows) : null;
            }
        } catch (SQLException e) {
            throw new StoreException("Could not read a pending sub-agent delete", e);
        }
    }

    private static PendingSubAgentDelete toMarker(ResultSet rows) throws SQLException {
        Array restore = rows.getArray("restore_records");
        List<String> restoreRecords = restore == null ? List.of() : Arrays.asList((String[]) restore.getArray());
        return new PendingSubAgentDelete(rows.getString("agent_id"), rows.getBoolean("history_left"), rows.getBoolean("records_left"),
                rows.getInt("attempts"), rows.getLong("next_attempt_at_ms"), rows.getBoolean("exhausted"), rows.getString("claim_id"),
                rows.getBoolean("unconfirmed"), restoreRecords);
    }
}
