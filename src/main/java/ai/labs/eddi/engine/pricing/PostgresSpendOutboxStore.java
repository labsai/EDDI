/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.pricing;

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
import java.util.Optional;

/** PostgreSQL {@link ISpendOutboxStore}: one row per charge. */
@ApplicationScoped
@DefaultBean
public class PostgresSpendOutboxStore implements ISpendOutboxStore {

    private static final String CREATE_TABLE = """
            CREATE TABLE IF NOT EXISTS spend_outbox (
                id TEXT PRIMARY KEY,
                target VARCHAR(16) NOT NULL,
                subject TEXT,
                epoch_day BIGINT NOT NULL,
                incurred_at BIGINT NOT NULL,
                due_at BIGINT NOT NULL DEFAULT 0,
                usd DOUBLE PRECISION NOT NULL,
                retention_days INTEGER NOT NULL DEFAULT 0,
                kind VARCHAR(32),
                user_id TEXT,
                group_id TEXT,
                group_conversation_id TEXT,
                detail TEXT,
                unpriced_calls INTEGER NOT NULL DEFAULT 0,
                input_tokens BIGINT NOT NULL DEFAULT 0,
                output_tokens BIGINT NOT NULL DEFAULT 0
            )
            """;

    private static final String INSERT = """
            INSERT INTO spend_outbox (id, target, subject, epoch_day, incurred_at, usd, retention_days, kind, user_id, group_id,
                                      group_conversation_id, detail, unpriced_calls, input_tokens, output_tokens)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (id) DO NOTHING
            """;

    private static final String CLAIM = """
            UPDATE spend_outbox SET due_at = ?
            WHERE id = (SELECT id FROM spend_outbox WHERE due_at <= ? ORDER BY incurred_at, id LIMIT 1 FOR UPDATE SKIP LOCKED)
            RETURNING *
            """;

    private final Instance<DataSource> dataSourceInstance;
    private volatile boolean schemaInitialized;

    @Inject
    public PostgresSpendOutboxStore(Instance<DataSource> dataSourceInstance) {
        this.dataSourceInstance = dataSourceInstance;
    }

    /** One statement or a few on one connection. */
    @FunctionalInterface
    private interface Work<T> {
        T run(Connection connection) throws SQLException;
    }

    private <T> T with(String failure, Work<T> work) {
        try {
            createSchema();
            try (Connection connection = dataSourceInstance.get().getConnection()) {
                return work.run(connection);
            }
        } catch (SQLException e) {
            throw new SpendOutboxException(failure, e);
        }
    }

    private synchronized void createSchema() throws SQLException {
        if (schemaInitialized) {
            return;
        }
        PostgresSchema.runOnce(dataSourceInstance.get(), "PostgresSpendOutboxStore", statement -> {
            statement.execute(CREATE_TABLE);
            statement.execute("CREATE INDEX IF NOT EXISTS idx_spend_outbox_incurred ON spend_outbox (incurred_at)");
            statement.execute("CREATE INDEX IF NOT EXISTS idx_spend_outbox_user ON spend_outbox (user_id)");
        });
        schemaInitialized = true;
    }

    @Override
    public void add(SpendCharge charge) {
        with("Could not store a spend charge", connection -> {
            try (PreparedStatement statement = connection.prepareStatement(INSERT)) {
                statement.setString(1, charge.id());
                statement.setString(2, charge.target().name());
                statement.setString(3, charge.subject());
                statement.setLong(4, charge.epochDay());
                statement.setLong(5, charge.incurredAt().toEpochMilli());
                statement.setDouble(6, charge.usd());
                statement.setInt(7, charge.retentionDays());
                statement.setString(8, charge.kind() != null ? charge.kind().name() : null);
                statement.setString(9, charge.userId());
                statement.setString(10, charge.groupId());
                statement.setString(11, charge.groupConversationId());
                statement.setString(12, charge.detail());
                statement.setInt(13, charge.unpricedCalls());
                statement.setLong(14, charge.inputTokens());
                statement.setLong(15, charge.outputTokens());
                return statement.executeUpdate();
            }
        });
    }

    @Override
    public Optional<SpendCharge> claimNext(Instant now, Instant leaseUntil) {
        return with("Could not claim a spend charge", connection -> {
            try (PreparedStatement statement = connection.prepareStatement(CLAIM)) {
                statement.setLong(1, leaseUntil.toEpochMilli());
                statement.setLong(2, now.toEpochMilli());
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() ? Optional.of(toCharge(rows)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public boolean settle(String id) {
        return with("Could not remove a posted spend charge", connection -> {
            try (PreparedStatement statement = connection.prepareStatement("DELETE FROM spend_outbox WHERE id = ?")) {
                statement.setString(1, id);
                return statement.executeUpdate() > 0;
            }
        });
    }

    @Override
    public List<SpendCharge> findByUser(String userId, int max) {
        if (userId == null || max <= 0) {
            return List.of();
        }
        return with("Could not read spend charges", connection -> {
            try (PreparedStatement statement = connection
                    .prepareStatement("SELECT * FROM spend_outbox WHERE user_id = ? ORDER BY incurred_at, id LIMIT ?")) {
                statement.setString(1, userId);
                statement.setInt(2, max);
                List<SpendCharge> found = new ArrayList<>();
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) {
                        found.add(toCharge(rows));
                    }
                }
                return found;
            }
        });
    }

    @Override
    public long eraseUser(String userId) {
        if (userId == null) {
            return 0L;
        }
        return with("Could not erase spend charges", connection -> {
            long changed;
            try (PreparedStatement statement = connection.prepareStatement("DELETE FROM spend_outbox WHERE user_id = ? AND target = ?")) {
                statement.setString(1, userId);
                statement.setString(2, SpendCharge.Target.USER_DAY.name());
                changed = statement.executeUpdate();
            }
            // Only the tenants': a daily charge stored since the delete keeps its user, so
            // the erasure's verification still finds it.
            try (PreparedStatement statement = connection
                    .prepareStatement("UPDATE spend_outbox SET user_id = NULL WHERE user_id = ? AND target = ?")) {
                statement.setString(1, userId);
                statement.setString(2, SpendCharge.Target.TENANT_MONTH.name());
                return changed + statement.executeUpdate();
            }
        });
    }

    @Override
    public void eraseCharge(String id) {
        with("Could not erase a spend charge", connection -> {
            try (PreparedStatement delete = connection.prepareStatement("DELETE FROM spend_outbox WHERE id = ? AND target = ?");
                    PreparedStatement update = connection.prepareStatement("UPDATE spend_outbox SET user_id = NULL WHERE id = ? AND target = ?")) {
                delete.setString(1, id);
                delete.setString(2, SpendCharge.Target.USER_DAY.name());
                update.setString(1, id);
                update.setString(2, SpendCharge.Target.TENANT_MONTH.name());
                return delete.executeUpdate() + update.executeUpdate();
            }
        });
    }

    private static SpendCharge toCharge(ResultSet rows) throws SQLException {
        String kind = rows.getString("kind");
        return new SpendCharge(rows.getString("id"), SpendCharge.Target.valueOf(rows.getString("target")), rows.getString("subject"),
                rows.getLong("epoch_day"), Instant.ofEpochMilli(rows.getLong("incurred_at")), rows.getDouble("usd"), rows.getInt("retention_days"),
                kind != null ? SpendEvent.Kind.valueOf(kind) : null, rows.getString("user_id"), rows.getString("group_id"),
                rows.getString("group_conversation_id"), rows.getString("detail"), rows.getInt("unpriced_calls"), rows.getLong("input_tokens"),
                rows.getLong("output_tokens"));
    }
}
