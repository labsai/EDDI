/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.connections.names;

import ai.labs.eddi.engine.org.OrgSql;
import ai.labs.eddi.datastore.postgres.PostgresSanitizingDataSource;
import ai.labs.eddi.datastore.postgres.PostgresSchema;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import javax.sql.DataSource;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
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
 * The reliance and withdrawal marks are nullable columns added to the table of
 * the first release with {@code ADD COLUMN IF NOT EXISTS} in the same schema
 * step, so an existing table gains them on the first start of this version and
 * a claim written before reads as unmarked. The provisional reliances are a
 * {@code TEXT[]} of {@code <connectionId>:<token>} entries.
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

    static final String ADD_RELIANTS = "ALTER TABLE connection_name_claims ADD COLUMN IF NOT EXISTS reliants TEXT[]";

    static final String ADD_ABANDONED = "ALTER TABLE connection_name_claims ADD COLUMN IF NOT EXISTS abandoned_connection_id VARCHAR(64)";

    /** Every column a claim is read from. */
    private static final String CLAIM_COLUMNS = "tenant_id, connection_name, claim_token, connection_id, relied_on_connection_id, "
            + "withdrawing_connection_id, reliants, abandoned_connection_id";

    static final String INSERT_CLAIM = """
            INSERT INTO connection_name_claims (tenant_id, connection_name, claim_token, connection_id, claimed_at, org_id)
            VALUES (?, ?, ?, NULL, CURRENT_TIMESTAMP, ?)
            ON CONFLICT (tenant_id, connection_name) DO NOTHING
            """;

    static final String SELECT_CLAIM = "SELECT " + CLAIM_COLUMNS + " FROM connection_name_claims WHERE tenant_id = ? AND connection_name = ?";

    static final String TAKE_OVER_UNRECORDED = """
            UPDATE connection_name_claims SET claim_token = ?, connection_id = NULL, claimed_at = CURRENT_TIMESTAMP,
                   relied_on_connection_id = NULL, withdrawing_connection_id = NULL, reliants = NULL, abandoned_connection_id = NULL
             WHERE tenant_id = ? AND connection_name = ? AND claim_token = ? AND connection_id IS NULL
               AND claimed_at < CURRENT_TIMESTAMP - (? * INTERVAL '1 millisecond')
            """;

    static final String TAKE_OVER_RECORDED = """
            UPDATE connection_name_claims SET claim_token = ?, connection_id = NULL, claimed_at = CURRENT_TIMESTAMP,
                   relied_on_connection_id = NULL, withdrawing_connection_id = NULL, reliants = NULL, abandoned_connection_id = NULL
             WHERE tenant_id = ? AND connection_name = ? AND claim_token = ? AND connection_id = ?
            """;

    static final String RECORD_CONNECTION = """
            UPDATE connection_name_claims SET connection_id = ?
             WHERE tenant_id = ? AND connection_name = ? AND claim_token = ?
            """;

    static final String RELEASE = "DELETE FROM connection_name_claims WHERE tenant_id = ? AND connection_name = ? AND claim_token = ?";

    static final String RELEASE_CONNECTION = "DELETE FROM connection_name_claims WHERE tenant_id = ? AND connection_name = ? AND connection_id = ?";

    /**
     * Ends {@link #MARK_RELIED_ON} and {@link #CONFIRM_RELIANCE}, after the org
     * predicate.
     */
    static final String RETURNING_CLAIM = " RETURNING " + CLAIM_COLUMNS;

    /**
     * One statement, so the mark and the answer come from the same row lock: the
     * reliance ({@code ?} 2 and 3, {@code <connectionId>:<token>}) is added only
     * when the claim holds the connection and is not withdrawing it, and only once,
     * and {@link #RETURNING_CLAIM} reports the row as this write left it.
     */
    static final String MARK_RELIED_ON = """
            UPDATE connection_name_claims
               SET reliants = CASE
                       WHEN connection_id = ? AND withdrawing_connection_id IS DISTINCT FROM connection_id
                            AND NOT (? = ANY (COALESCE(reliants, '{}'::text[]))) THEN array_append(COALESCE(reliants, '{}'::text[]), ?)
                       ELSE reliants END
             WHERE tenant_id = ? AND connection_name = ?""";

    /**
     * Removes a provisional reliance and makes it permanent while the claim still
     * holds its connection.
     */
    static final String CONFIRM_RELIANCE = """
            UPDATE connection_name_claims
               SET reliants = array_remove(reliants, ?),
                   relied_on_connection_id = CASE WHEN connection_id = ? THEN connection_id ELSE relied_on_connection_id END
             WHERE tenant_id = ? AND connection_name = ?""";

    /**
     * Ends {@link #SELECT_CLAIM}, after the org predicate: the claim stays locked
     * for the rest of the transaction.
     */
    static final String FOR_UPDATE = " FOR UPDATE";

    /**
     * Removes a provisional reliance and, when {@code ?} 2 says the caller takes
     * the withdrawal over, marks the connection as being withdrawn — under the row
     * lock of {@link #FOR_UPDATE}, where the decision was made.
     */
    static final String RELEASE_RELIANCE = """
            UPDATE connection_name_claims
               SET reliants = array_remove(reliants, ?),
                   withdrawing_connection_id = CASE WHEN ? THEN connection_id ELSE withdrawing_connection_id END
             WHERE tenant_id = ? AND connection_name = ?
            """;

    /** Neither a permanent nor a provisional reliance on the held connection. */
    private static final String NOT_RELIED_ON = "relied_on_connection_id IS DISTINCT FROM connection_id AND NOT EXISTS (SELECT 1 FROM "
            + "unnest(COALESCE(reliants, '{}'::text[])) AS r WHERE split_part(r, ':', 1) = connection_id)";

    /**
     * One statement: every SET reads the row as it was, so either the withdrawal or
     * the creator's give-up is recorded, and {@link #RETURNING_WITHDRAWN} says
     * which.
     */
    static final String WITHDRAW = "UPDATE connection_name_claims SET withdrawing_connection_id = CASE WHEN " + NOT_RELIED_ON
            + " THEN connection_id ELSE withdrawing_connection_id END, abandoned_connection_id = CASE WHEN " + NOT_RELIED_ON
            + " THEN abandoned_connection_id ELSE connection_id END WHERE tenant_id = ? AND connection_name = ? AND connection_id = ? "
            + "AND withdrawing_connection_id IS DISTINCT FROM connection_id";

    /** Ends {@link #WITHDRAW}, after the org predicate. */
    static final String RETURNING_WITHDRAWN = " RETURNING withdrawing_connection_id = connection_id";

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

    /**
     * The columns this store's statements need beyond those of the table's first
     * release, {@code org_id} included: every insert names it, so a role that may
     * not run DDL can use the table as it is only when the column is there.
     */
    private static List<String> requiredColumns() {
        List<String> columns = PostgresSchema.addedColumns(ADD_RELIED_ON, ADD_WITHDRAWING, ADD_RELIANTS, ADD_ABANDONED);
        columns.add(OrgSql.ORG_ID_COLUMN);
        return columns;
    }

    private synchronized void createSchema() {
        if (schemaInitialized) {
            return;
        }
        try {
            PostgresSchema.runOnceOrUseExisting(dataSourceInstance.get(), "PostgresConnectionNameClaimStore", "connection_name_claims",
                    requiredColumns(), (conn, statement) -> {
                        statement.execute(CREATE_TABLE);
                        statement.execute(ADD_RELIED_ON);
                        statement.execute(ADD_WITHDRAWING);
                        statement.execute(ADD_RELIANTS);
                        statement.execute(ADD_ABANDONED);
                        OrgSql.ensureOrgColumn(conn, "connection_name_claims");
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
            statement.setString(4, OrgSql.stampValue());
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
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(SELECT_CLAIM + org.sql())) {
            statement.setString(1, tenantId);
            statement.setString(2, name);
            org.bind(statement, 3);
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
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement((unrecorded ? TAKE_OVER_UNRECORDED : TAKE_OVER_RECORDED) + org.sql())) {
            statement.setString(1, newToken);
            statement.setString(2, expected.tenantId());
            statement.setString(3, expected.name());
            statement.setString(4, expected.token());
            if (unrecorded) {
                statement.setLong(5, staleAfter.toMillis());
            } else {
                statement.setString(5, expected.connectionId());
            }
            org.bind(statement, 6);
            return statement.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to take over a connection name claim", e);
        }
    }

    @Override
    public boolean recordConnection(String tenantId, String name, String token, String connectionId) {
        createSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(RECORD_CONNECTION + org.sql())) {
            statement.setString(1, connectionId);
            statement.setString(2, tenantId);
            statement.setString(3, name);
            statement.setString(4, token);
            org.bind(statement, 5);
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
                rows.getString("connection_id"), rows.getString("relied_on_connection_id"), rows.getString("withdrawing_connection_id"),
                reliants(rows.getArray("reliants")), rows.getString("abandoned_connection_id"));
    }

    /**
     * The stored {@code <connectionId>:<token>} entries; a malformed one is
     * skipped.
     */
    private static List<Reliant> reliants(Array stored) throws SQLException {
        if (stored == null) {
            return List.of();
        }
        List<Reliant> reliants = new ArrayList<>();
        for (Object entry : (Object[]) stored.getArray()) {
            String text = entry == null ? "" : entry.toString();
            int colon = text.indexOf(':');
            if (colon > 0) {
                reliants.add(new Reliant(text.substring(0, colon), text.substring(colon + 1)));
            }
        }
        return reliants;
    }

    /** A provisional reliance as stored. */
    static String reliantEntry(String connectionId, String relianceToken) {
        return connectionId + ":" + relianceToken;
    }

    @Override
    public Reliance markReliedOn(String tenantId, String name, String connectionId, String relianceToken) {
        createSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(MARK_RELIED_ON + org.sql() + RETURNING_CLAIM)) {
            String entry = reliantEntry(connectionId, relianceToken);
            statement.setString(1, connectionId);
            statement.setString(2, entry);
            statement.setString(3, entry);
            statement.setString(4, tenantId);
            statement.setString(5, name);
            org.bind(statement, 6);
            try (ResultSet rows = statement.executeQuery()) {
                return IConnectionNameClaimStore.relianceOf(rows.next() ? toClaim(rows) : null, connectionId);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to mark a connection name claim as relied on", e);
        }
    }

    @Override
    public boolean confirmReliance(String tenantId, String name, String connectionId, String relianceToken) {
        createSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(CONFIRM_RELIANCE + org.sql() + RETURNING_CLAIM)) {
            statement.setString(1, reliantEntry(connectionId, relianceToken));
            statement.setString(2, connectionId);
            statement.setString(3, tenantId);
            statement.setString(4, name);
            org.bind(statement, 5);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() && connectionId.equals(rows.getString("connection_id")) && toClaim(rows).permanentlyReliedOn();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to confirm a reliance on a connection name claim", e);
        }
    }

    /**
     * One transaction: the claim is read under its row lock, the hand-off decided
     * from it ({@link NameClaim#handsOffWithdrawal}), and the update made before
     * the lock is let go.
     */
    @Override
    public boolean releaseReliance(String tenantId, String name, String connectionId, String relianceToken) {
        createSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection connection = dataSourceInstance.get().getConnection()) {
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                NameClaim claim;
                try (PreparedStatement select = connection.prepareStatement(SELECT_CLAIM + org.sql() + FOR_UPDATE)) {
                    select.setString(1, tenantId);
                    select.setString(2, name);
                    org.bind(select, 3);
                    try (ResultSet rows = select.executeQuery()) {
                        claim = rows.next() ? toClaim(rows) : null;
                    }
                }
                boolean handOff = claim != null && claim.handsOffWithdrawal(connectionId, relianceToken);
                if (claim != null) {
                    try (PreparedStatement update = connection.prepareStatement(RELEASE_RELIANCE + org.sql())) {
                        update.setString(1, reliantEntry(connectionId, relianceToken));
                        update.setBoolean(2, handOff);
                        update.setString(3, tenantId);
                        update.setString(4, name);
                        org.bind(update, 5);
                        update.executeUpdate();
                    }
                }
                connection.commit();
                return handOff;
            } catch (SQLException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to take back a reliance on a connection name claim", e);
        }
    }

    @Override
    public Withdrawal withdraw(String tenantId, String name, String connectionId) {
        createSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(WITHDRAW + org.sql() + RETURNING_WITHDRAWN)) {
            statement.setString(1, tenantId);
            statement.setString(2, name);
            statement.setString(3, connectionId);
            org.bind(statement, 4);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    return Withdrawal.REFUSED;
                }
                return rows.getBoolean(1) ? Withdrawal.WITHDRAWN : Withdrawal.LEFT_TO_RELIERS;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to withdraw a connection name claim", e);
        }
    }

    @Override
    public boolean cancelWithdrawal(String tenantId, String name, String connectionId) {
        return conditionalWrite(CANCEL_WITHDRAWAL, tenantId, name, connectionId, "Failed to cancel the withdrawal of a connection name claim");
    }

    private static final String RELEASE_FAILED = "Failed to release a connection name claim";

    /** Runs one conditional write keyed by (tenant, name, holder). */
    private boolean conditionalWrite(String sql, String tenantId, String name, String holder, String failure) {
        createSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(sql + org.sql())) {
            statement.setString(1, tenantId);
            statement.setString(2, name);
            statement.setString(3, holder);
            org.bind(statement, 4);
            return statement.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IllegalStateException(failure, e);
        }
    }
}
