/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.delegation;

import ai.labs.eddi.datastore.postgres.PostgresSchema;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** PostgreSQL {@link IDelegationAllowanceStore}: one row per delegation. */
@ApplicationScoped
@DefaultBean
public class PostgresDelegationAllowanceStore implements IDelegationAllowanceStore {

    private static final String CREATE_TABLE = """
            CREATE TABLE IF NOT EXISTS delegation_allowances (
                id TEXT PRIMARY KEY,
                parent_id TEXT,
                caller_conversation_id TEXT NOT NULL,
                caller_step INTEGER NOT NULL,
                callee_conversation_id TEXT,
                allowance_usd DOUBLE PRECISION NOT NULL,
                charged_usd DOUBLE PRECISION NOT NULL,
                any_turn BOOLEAN NOT NULL,
                settled_usd DOUBLE PRECISION,
                expires_at BIGINT NOT NULL
            )
            """;

    private final Instance<DataSource> dataSourceInstance;
    private volatile boolean schemaInitialized;

    @Inject
    public PostgresDelegationAllowanceStore(Instance<DataSource> dataSourceInstance) {
        this.dataSourceInstance = dataSourceInstance;
    }

    /** What to do with a prepared statement. */
    @FunctionalInterface
    private interface Work<T> {
        T run(PreparedStatement statement) throws SQLException;
    }

    private <T> T with(String sql, Work<T> work) {
        try {
            createSchema();
            try (Connection connection = dataSourceInstance.get().getConnection();
                    PreparedStatement statement = connection.prepareStatement(sql)) {
                return work.run(statement);
            }
        } catch (SQLException e) {
            throw new DelegationStoreException("The delegation allowance store failed", e);
        }
    }

    private synchronized void createSchema() throws SQLException {
        if (schemaInitialized) {
            return;
        }
        PostgresSchema.runOnce(dataSourceInstance.get(), "PostgresDelegationAllowanceStore", statement -> {
            statement.execute(CREATE_TABLE);
            statement.execute("CREATE INDEX IF NOT EXISTS idx_delegation_allowances_caller ON delegation_allowances (caller_conversation_id)");
            statement.execute("CREATE INDEX IF NOT EXISTS idx_delegation_allowances_callee ON delegation_allowances (callee_conversation_id)");
            statement.execute("CREATE INDEX IF NOT EXISTS idx_delegation_allowances_parent ON delegation_allowances (parent_id)");
        });
        schemaInitialized = true;
    }

    @Override
    public void add(DelegationAllowance allowance) {
        with("""
                INSERT INTO delegation_allowances (id, parent_id, caller_conversation_id, caller_step, callee_conversation_id, allowance_usd,
                                                   charged_usd, any_turn, settled_usd, expires_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, statement -> {
            statement.setString(1, allowance.id());
            statement.setString(2, allowance.parentId());
            statement.setString(3, allowance.callerConversationId());
            statement.setInt(4, allowance.callerStep());
            statement.setString(5, allowance.calleeConversationId());
            statement.setDouble(6, allowance.allowanceUsd());
            statement.setDouble(7, allowance.chargedUsd());
            statement.setBoolean(8, allowance.anyTurn());
            statement.setObject(9, allowance.settledUsd());
            statement.setLong(10, allowance.expiresAt().toEpochMilli());
            return statement.executeUpdate();
        });
    }

    @Override
    public void attach(String id, String calleeConversationId) {
        with("UPDATE delegation_allowances SET callee_conversation_id = ? WHERE id = ? AND settled_usd IS NULL", statement -> {
            statement.setString(1, calleeConversationId);
            statement.setString(2, id);
            return statement.executeUpdate();
        });
    }

    @Override
    public void letGo(String id, double chargedUsd, boolean anyTurn, Instant expiresAt) {
        with("UPDATE delegation_allowances SET charged_usd = ?, any_turn = ?, expires_at = ? WHERE id = ? AND settled_usd IS NULL", statement -> {
            statement.setDouble(1, chargedUsd);
            statement.setBoolean(2, anyTurn);
            statement.setLong(3, expiresAt.toEpochMilli());
            statement.setString(4, id);
            return statement.executeUpdate();
        });
    }

    @Override
    public void settle(String id, double settledUsd) {
        with("UPDATE delegation_allowances SET settled_usd = ?, callee_conversation_id = NULL WHERE id = ? AND settled_usd IS NULL", statement -> {
            statement.setDouble(1, settledUsd);
            statement.setString(2, id);
            return statement.executeUpdate();
        });
    }

    @Override
    public void delete(String id) {
        with("DELETE FROM delegation_allowances WHERE id = ?", statement -> {
            statement.setString(1, id);
            return statement.executeUpdate();
        });
    }

    @Override
    public List<DelegationAllowance> findByCaller(String conversationId) {
        return find("SELECT * FROM delegation_allowances WHERE caller_conversation_id = ?", conversationId);
    }

    @Override
    public List<DelegationAllowance> findByCallee(String conversationId) {
        return find("SELECT * FROM delegation_allowances WHERE callee_conversation_id = ?", conversationId);
    }

    @Override
    public List<DelegationAllowance> findByParent(String id) {
        return find("SELECT * FROM delegation_allowances WHERE parent_id = ?", id);
    }

    private List<DelegationAllowance> find(String sql, String value) {
        return with(sql, statement -> {
            statement.setString(1, value);
            List<DelegationAllowance> found = new ArrayList<>();
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    double settled = rows.getDouble("settled_usd");
                    Double settledUsd = rows.wasNull() ? null : settled;
                    found.add(new DelegationAllowance(rows.getString("id"), rows.getString("parent_id"), rows.getString("caller_conversation_id"),
                            rows.getInt("caller_step"), rows.getString("callee_conversation_id"), rows.getDouble("allowance_usd"),
                            rows.getDouble("charged_usd"), rows.getBoolean("any_turn"), settledUsd,
                            Instant.ofEpochMilli(rows.getLong("expires_at"))));
                }
            }
            return found;
        });
    }

    @Override
    public long deleteByCaller(String conversationId) {
        return with("DELETE FROM delegation_allowances WHERE caller_conversation_id = ?", statement -> {
            statement.setString(1, conversationId);
            return (long) statement.executeUpdate();
        });
    }
}
