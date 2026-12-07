/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.connections.names;

import ai.labs.eddi.datastore.postgres.PostgresSanitizingDataSource;
import ai.labs.eddi.datastore.postgres.PostgresSchema;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Optional;

/**
 * PostgreSQL implementation of {@link IConnectionNameClaimStore}.
 * <p>
 * The unique constraint on {@code (tenant_id, connection_name)} is the
 * guarantee, and every write is one statement, so each compare-and-set is
 * evaluated and applied under one row lock.
 * <p>
 * {@code claimed_at} is {@code TIMESTAMPTZ} and is written and compared only
 * with {@code CURRENT_TIMESTAMP}: one clock (the database's) and one kind of
 * timestamp, so neither replica clock skew nor a session time zone can move the
 * stale bound.
 * <p>
 * The reliance and withdrawal marks are two nullable columns added to the table
 * of the first release with {@code ADD COLUMN IF NOT EXISTS} in the same schema
 * step, so an existing table gains them on the first start of this version and
 * a claim written before reads as unmarked.
 */
@ApplicationScoped
@DefaultBean
public class PostgresConnectionNameClaimStore implements IConnectionNameClaimStore {

    private static final Logger LOGGER = Logger.getLogger(PostgresConnectionNameClaimStore.class);

    /** Postgres SQLSTATE for a unique violation. */
    static final String UNIQUE_VIOLATION = "23505";

    static final String CREATE_TABLE = """
            CREATE TABLE IF NOT EXISTS connection_name_claims (
                tenant_id VARCHAR(255) NOT NULL,
                connection_name VARCHAR(255) NOT NULL,
                claim_token VARCHAR(64) NOT NULL,
                connection_id VARCHAR(64),
                claimed_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
                CONSTRAINT uq_connection_name_claims_tenant_name UNIQUE (tenant_id, connection_name)
            )
            """;

    static final String ADD_RELIED_ON = "ALTER TABLE connection_name_claims ADD COLUMN IF NOT EXISTS relied_on_connection_id VARCHAR(64)";

    static final String ADD_WITHDRAWING = "ALTER TABLE connection_name_claims ADD COLUMN IF NOT EXISTS withdrawing_connection_id VARCHAR(64)";

    static final String INSERT_CLAIM = """
            INSERT INTO connection_name_claims (tenant_id, connection_name, claim_token, connection_id, claimed_at)
            VALUES (?, ?, ?, NULL, CURRENT_TIMESTAMP)
            ON CONFLICT (tenant_id, connection_name) DO NOTHING
            """;

    static final String SELECT_CLAIM = """
            SELECT tenant_id, connection_name, claim_token, connection_id, relied_on_connection_id, withdrawing_connection_id
              FROM connection_name_claims
             WHERE tenant_id = ? AND connection_name = ?
            """;

    static final String TAKE_OVER_UNRECORDED = """
            UPDATE connection_name_claims SET claim_token = ?, connection_id = NULL, claimed_at = CURRENT_TIMESTAMP,
                   relied_on_connection_id = NULL, withdrawing_connection_id = NULL
             WHERE tenant_id = ? AND connection_name = ? AND claim_token = ? AND connection_id IS NULL
               AND claimed_at < CURRENT_TIMESTAMP - (? * INTERVAL '1 millisecond')
            """;

    static final String TAKE_OVER_RECORDED = """
            UPDATE connection_name_claims SET claim_token = ?, connection_id = NULL, claimed_at = CURRENT_TIMESTAMP,
                   relied_on_connection_id = NULL, withdrawing_connection_id = NULL
             WHERE tenant_id = ? AND connection_name = ? AND claim_token = ? AND connection_id = ?
            """;

    static final String RECORD_CONNECTION = """
            UPDATE connection_name_claims SET connection_id = ?
             WHERE tenant_id = ? AND connection_name = ? AND claim_token = ?
            """;

    static final String RELEASE = "DELETE FROM connection_name_claims WHERE tenant_id = ? AND connection_name = ? AND claim_token = ?";

    static final String RELEASE_CONNECTION = "DELETE FROM connection_name_claims WHERE tenant_id = ? AND connection_name = ? AND connection_id = ?";

    /**
     * One statement, so the mark and the answer come from the same row lock: the
     * mark is set only when the claim holds the connection and is not withdrawing
     * it, and RETURNING reports the row as this write left it.
     */
    static final String MARK_RELIED_ON = """
            UPDATE connection_name_claims
               SET relied_on_connection_id = CASE
                       WHEN connection_id = ? AND withdrawing_connection_id IS DISTINCT FROM connection_id THEN connection_id
                       ELSE relied_on_connection_id END
             WHERE tenant_id = ? AND connection_name = ?
            RETURNING tenant_id, connection_name, claim_token, connection_id, relied_on_connection_id, withdrawing_connection_id
            """;

    static final String WITHDRAW = """
            UPDATE connection_name_claims SET withdrawing_connection_id = connection_id
             WHERE tenant_id = ? AND connection_name = ? AND connection_id = ?
               AND relied_on_connection_id IS DISTINCT FROM connection_id
               AND withdrawing_connection_id IS DISTINCT FROM connection_id
            """;

    static final String CANCEL_WITHDRAWAL = """
            UPDATE connection_name_claims SET withdrawing_connection_id = NULL
             WHERE tenant_id = ? AND connection_name = ? AND connection_id = ? AND withdrawing_connection_id = connection_id
            """;

    /**
     * Resolved lazily, never at construction: on a MongoDB deployment the
     * datasource bean is inactive, and resolving it while the startup event fires
     * aborts the boot. The same reason every other Postgres store here takes
     * {@code Instance<DataSource>}.
     */
    private final Instance<DataSource> dataSourceInstance;
    private volatile boolean schemaInitialized;

    @Inject
    public PostgresConnectionNameClaimStore(Instance<DataSource> dataSourceInstance) {
        this.dataSourceInstance = PostgresSanitizingDataSource.wrap(dataSourceInstance);
    }

    private synchronized void createSchema() {
        if (schemaInitialized) {
            return;
        }
        try {
            PostgresSchema.runOnceOrUseExisting(dataSourceInstance.get(), "PostgresConnectionNameClaimStore", "connection_name_claims",
                    PostgresSchema.addedColumns(ADD_RELIED_ON, ADD_WITHDRAWING), statement -> {
                        statement.execute(CREATE_TABLE);
                        statement.execute(ADD_RELIED_ON);
                        statement.execute(ADD_WITHDRAWING);
                    });
            schemaInitialized = true;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to create the connection_name_claims schema", e);
        }
    }

    @Override
    public boolean claim(String tenantId, String name, String token) {
        createSchema();
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(INSERT_CLAIM)) {
            statement.setString(1, tenantId);
            statement.setString(2, name);
            statement.setString(3, token);
            return statement.executeUpdate() == 1;
        } catch (SQLException e) {
            // ON CONFLICT DO NOTHING reports a held name as zero rows. A unique
            // violation is the same answer reached another way, and is mapped to it
            // rather than surfacing as a store failure the caller would retry.
            if (UNIQUE_VIOLATION.equals(e.getSQLState())) {
                return false;
            }
            throw new IllegalStateException("Failed to claim a connection name", e);
        }
    }

    @Override
    public Optional<NameClaim> find(String tenantId, String name) {
        createSchema();
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(SELECT_CLAIM)) {
            statement.setString(1, tenantId);
            statement.setString(2, name);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    return Optional.empty();
                }
                return Optional.of(toClaim(rows));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read a connection name claim", e);
        }
    }

    @Override
    public boolean takeOver(NameClaim expected, String newToken, Duration staleAfter) {
        createSchema();
        boolean unrecorded = expected.connectionId() == null;
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(unrecorded ? TAKE_OVER_UNRECORDED : TAKE_OVER_RECORDED)) {
            statement.setString(1, newToken);
            statement.setString(2, expected.tenantId());
            statement.setString(3, expected.name());
            statement.setString(4, expected.token());
            if (unrecorded) {
                statement.setLong(5, staleAfter.toMillis());
            } else {
                statement.setString(5, expected.connectionId());
            }
            return statement.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to take over a connection name claim", e);
        }
    }

    @Override
    public boolean recordConnection(String tenantId, String name, String token, String connectionId) {
        createSchema();
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(RECORD_CONNECTION)) {
            statement.setString(1, connectionId);
            statement.setString(2, tenantId);
            statement.setString(3, name);
            statement.setString(4, token);
            return statement.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to record the connection holding a name claim", e);
        }
    }

    @Override
    public boolean release(String tenantId, String name, String token) {
        return conditionalWrite(RELEASE, tenantId, name, token, RELEASE_FAILED);
    }

    @Override
    public boolean releaseConnection(String tenantId, String name, String connectionId) {
        return conditionalWrite(RELEASE_CONNECTION, tenantId, name, connectionId, RELEASE_FAILED);
    }

    private static NameClaim toClaim(ResultSet rows) throws SQLException {
        return new NameClaim(rows.getString("tenant_id"), rows.getString("connection_name"), rows.getString("claim_token"),
                rows.getString("connection_id"), rows.getString("relied_on_connection_id"), rows.getString("withdrawing_connection_id"));
    }

    @Override
    public Reliance markReliedOn(String tenantId, String name, String connectionId) {
        createSchema();
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(MARK_RELIED_ON)) {
            statement.setString(1, connectionId);
            statement.setString(2, tenantId);
            statement.setString(3, name);
            try (ResultSet rows = statement.executeQuery()) {
                return IConnectionNameClaimStore.relianceOf(rows.next() ? toClaim(rows) : null, connectionId);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to mark a connection name claim as relied on", e);
        }
    }

    @Override
    public boolean withdraw(String tenantId, String name, String connectionId) {
        return conditionalWrite(WITHDRAW, tenantId, name, connectionId, "Failed to withdraw a connection name claim");
    }

    @Override
    public boolean cancelWithdrawal(String tenantId, String name, String connectionId) {
        return conditionalWrite(CANCEL_WITHDRAWAL, tenantId, name, connectionId, "Failed to cancel the withdrawal of a connection name claim");
    }

    private static final String RELEASE_FAILED = "Failed to release a connection name claim";

    /** Runs one conditional write keyed by (tenant, name, holder). */
    private boolean conditionalWrite(String sql, String tenantId, String name, String holder, String failure) {
        createSchema();
        try (Connection connection = dataSourceInstance.get().getConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, tenantId);
            statement.setString(2, name);
            statement.setString(3, holder);
            return statement.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IllegalStateException(failure, e);
        }
    }
}
