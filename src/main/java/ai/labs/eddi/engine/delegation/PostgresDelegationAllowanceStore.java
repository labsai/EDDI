/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.delegation;

import ai.labs.eddi.datastore.postgres.PostgresSchema;
import ai.labs.eddi.engine.org.OrgSql;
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
import java.util.Optional;

/** PostgreSQL {@link IDelegationAllowanceStore}: one row per delegation. */
@ApplicationScoped
@DefaultBean
public class PostgresDelegationAllowanceStore implements IDelegationAllowanceStore {

    private static final String CREATE_TABLE = """
            CREATE TABLE IF NOT EXISTS delegation_allowances (
                id TEXT PRIMARY KEY,
                parent_id TEXT,
                caller_conversation_id TEXT,
                caller_step INTEGER NOT NULL,
                callee_conversation_id TEXT,
                allowance_usd DOUBLE PRECISION NOT NULL,
                charged_usd DOUBLE PRECISION NOT NULL,
                any_turn BOOLEAN NOT NULL,
                callee_spent_usd DOUBLE PRECISION,
                settled_usd DOUBLE PRECISION,
                expires_at BIGINT NOT NULL,
                org_id TEXT NOT NULL
            )
            """;

    private static final String INSERT = """
            INSERT INTO delegation_allowances (id, parent_id, caller_conversation_id, caller_step, callee_conversation_id, allowance_usd,
                                               charged_usd, any_turn, callee_spent_usd, settled_usd, expires_at, org_id)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private static final String FAILED = "The delegation allowance store failed";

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

    /**
     * Runs a statement on the bound org's rows only.
     *
     * @param sql
     *            ends with its {@code WHERE} clause, which the org is added to
     * @param parameters
     *            how many parameters {@code sql} has
     */
    private <T> T with(String sql, int parameters, Work<T> work) {
        OrgSql.Predicate org = OrgSql.predicate();
        try {
            createSchema();
            try (Connection connection = dataSourceInstance.get().getConnection();
                    PreparedStatement statement = connection.prepareStatement(sql + org.sql())) {
                org.bind(statement, parameters + 1);
                return work.run(statement);
            }
        } catch (SQLException e) {
            throw new DelegationStoreException(FAILED, e);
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
        String org = OrgSql.stampValue();
        try {
            createSchema();
            try (Connection connection = dataSourceInstance.get().getConnection();
                    PreparedStatement statement = connection.prepareStatement(INSERT)) {
                statement.setString(1, allowance.id());
                statement.setString(2, allowance.parentId());
                statement.setString(3, allowance.callerConversationId());
                statement.setInt(4, allowance.callerStep());
                statement.setString(5, allowance.calleeConversationId());
                statement.setDouble(6, allowance.allowanceUsd());
                statement.setDouble(7, allowance.chargedUsd());
                statement.setBoolean(8, allowance.anyTurn());
                statement.setObject(9, allowance.calleeSpentUsd());
                statement.setObject(10, allowance.settledUsd());
                statement.setLong(11, allowance.expiresAt().toEpochMilli());
                statement.setString(12, org);
                statement.executeUpdate();
            }
        } catch (SQLException e) {
            throw new DelegationStoreException(FAILED, e);
        }
    }

    @Override
    public Optional<DelegationAllowance> find(String id) {
        return find("SELECT * FROM delegation_allowances WHERE id = ?", id).stream().findFirst();
    }

    @Override
    public void attach(String id, String calleeConversationId) {
        with("UPDATE delegation_allowances SET callee_conversation_id = ? WHERE id = ? AND settled_usd IS NULL", 2, statement -> {
            statement.setString(1, calleeConversationId);
            statement.setString(2, id);
            return statement.executeUpdate();
        });
    }

    @Override
    public void letGo(String id, boolean anyTurn, Instant expiresAt) {
        with("UPDATE delegation_allowances SET any_turn = ?, expires_at = ? WHERE id = ? AND settled_usd IS NULL", 3, statement -> {
            statement.setBoolean(1, anyTurn);
            statement.setLong(2, expiresAt.toEpochMilli());
            statement.setString(3, id);
            return statement.executeUpdate();
        });
    }

    @Override
    public void finish(String id, double calleeSpentUsd) {
        setAmount("UPDATE delegation_allowances SET callee_spent_usd = ? WHERE id = ? AND settled_usd IS NULL AND callee_spent_usd IS NULL", id,
                calleeSpentUsd);
    }

    @Override
    public void forgetCallee(String id) {
        with("UPDATE delegation_allowances SET callee_conversation_id = NULL WHERE id = ?", 1, statement -> {
            statement.setString(1, id);
            return statement.executeUpdate();
        });
    }

    @Override
    public void forgetCaller(String id, double chargedUsd) {
        setAmount("UPDATE delegation_allowances SET caller_conversation_id = NULL, charged_usd = ? WHERE id = ?", id, chargedUsd);
    }

    @Override
    public void settle(String id, double settledUsd) {
        setAmount("UPDATE delegation_allowances SET settled_usd = ?, callee_conversation_id = NULL WHERE id = ? AND settled_usd IS NULL", id,
                settledUsd);
    }

    private void setAmount(String sql, String id, double usd) {
        with(sql, 2, statement -> {
            statement.setDouble(1, usd);
            statement.setString(2, id);
            return statement.executeUpdate();
        });
    }

    @Override
    public void delete(String id) {
        with("DELETE FROM delegation_allowances WHERE id = ?", 1, statement -> {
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
        return with(sql, 1, statement -> {
            statement.setString(1, value);
            List<DelegationAllowance> found = new ArrayList<>();
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    found.add(new DelegationAllowance(rows.getString("id"), rows.getString("parent_id"), rows.getString("caller_conversation_id"),
                            rows.getInt("caller_step"), rows.getString("callee_conversation_id"), rows.getDouble("allowance_usd"),
                            rows.getDouble("charged_usd"), rows.getBoolean("any_turn"), amount(rows, "callee_spent_usd"),
                            amount(rows, "settled_usd"),
                            Instant.ofEpochMilli(rows.getLong("expires_at"))));
                }
            }
            return found;
        });
    }

    private static Double amount(ResultSet rows, String column) throws SQLException {
        double usd = rows.getDouble(column);
        return rows.wasNull() ? null : usd;
    }
}
