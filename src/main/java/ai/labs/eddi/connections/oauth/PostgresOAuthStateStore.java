/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.connections.oauth;

import static ai.labs.eddi.datastore.postgres.PostgresTimestamps.getUtc;
import static ai.labs.eddi.datastore.postgres.PostgresTimestamps.setUtc;

import ai.labs.eddi.datastore.postgres.PostgresSanitizingDataSource;
import ai.labs.eddi.datastore.postgres.PostgresSchema;
import ai.labs.eddi.datastore.postgres.PostgresText;
import ai.labs.eddi.datastore.postgres.PostgresTimestamps;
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
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * PostgreSQL implementation of {@link IOAuthStateStore}.
 * <p>
 * {@code UPDATE … RETURNING} does the claim and the read in one statement,
 * which is what makes it atomic: the predicate is evaluated and the row updated
 * under one lock, so a second concurrent callback sees zero rows.
 * <p>
 * The timestamp columns are {@code TIMESTAMP} (without time zone) holding a UTC
 * wall clock, bound and read through {@link PostgresTimestamps}: in the JVM's
 * zone, the repeated autumn hour of a daylight-saving zone could put a state's
 * expiry before its creation, and replicas in different zones would disagree on
 * when a state expires.
 */
@ApplicationScoped
@DefaultBean
public class PostgresOAuthStateStore implements IOAuthStateStore {

    private static final Logger LOGGER = Logger.getLogger(PostgresOAuthStateStore.class);

    private static final String CREATE_TABLE = """
            CREATE TABLE IF NOT EXISTS connection_oauth_states (
                state VARCHAR(128) PRIMARY KEY,
                tenant_id VARCHAR(255) NOT NULL,
                connection_name VARCHAR(255) NOT NULL,
                connection_id VARCHAR(255),
                principal VARCHAR(255) NOT NULL,
                code_verifier VARCHAR(255) NOT NULL,
                redirect_uri TEXT NOT NULL,
                return_to TEXT,
                nonce_hash VARCHAR(128),
                created_at TIMESTAMP NOT NULL DEFAULT (CURRENT_TIMESTAMP AT TIME ZONE 'UTC'),
                expires_at TIMESTAMP NOT NULL,
                consumed_at TIMESTAMP
            )
            """;

    private static final String CREATE_INDEX = "CREATE INDEX IF NOT EXISTS idx_oauth_state_expires ON connection_oauth_states (expires_at)";

    /**
     * Added after the table shipped, so an existing deployment gets the column
     * rather than an insert that fails on every account link.
     */
    private static final String ADD_NONCE_COLUMN = "ALTER TABLE connection_oauth_states ADD COLUMN IF NOT EXISTS nonce_hash VARCHAR(128)";

    /**
     * Added after the table shipped, for the same reason. Nullable: a row written
     * before it carries no connection id, and the callback refuses such a row as an
     * invalid state — it lives ten minutes, and the user starts again.
     */
    private static final String ADD_CONNECTION_ID_COLUMN = "ALTER TABLE connection_oauth_states ADD COLUMN IF NOT EXISTS connection_id VARCHAR(255)";

    /**
     * Added for mailbox links ({@code Binding.MAILBOX}). Nullable: NULL is an
     * ordinary per-user link, which every row written before the columns existed
     * was.
     */
    private static final String ADD_MAILBOX_ADDRESS_COLUMN = "ALTER TABLE connection_oauth_states ADD COLUMN IF NOT EXISTS mailbox_address VARCHAR(320)";
    private static final String ADD_LINKER_EMAIL_HASH_COLUMN = "ALTER TABLE connection_oauth_states ADD COLUMN IF NOT EXISTS linker_email_hash VARCHAR(128)";

    /**
     * Resolved lazily, never at construction.
     * <p>
     * On a MongoDB deployment the datasource bean is INACTIVE, and Quarkus resolves
     * it while firing the startup event — so a constructor that takes a
     * {@code DataSource} directly aborts the whole boot on a deployment that will
     * never touch Postgres. Every other Postgres store here takes
     * {@code Instance<DataSource>} for that reason.
     */
    private final Instance<DataSource> dataSourceInstance;
    private volatile boolean schemaInitialized;

    @Inject
    public PostgresOAuthStateStore(Instance<DataSource> dataSourceInstance) {
        this.dataSourceInstance = PostgresSanitizingDataSource.wrap(dataSourceInstance);
    }

    private synchronized void createSchema() {
        if (schemaInitialized) {
            return;
        }
        try {
            PostgresSchema.runOnceOrUseExisting(dataSourceInstance.get(), "PostgresOAuthStateStore", "connection_oauth_states",
                    List.of("nonce_hash", "connection_id", "mailbox_address", "linker_email_hash"), statement -> {
                        statement.execute(CREATE_TABLE);
                        statement.execute(ADD_NONCE_COLUMN);
                        statement.execute(ADD_CONNECTION_ID_COLUMN);
                        statement.execute(ADD_MAILBOX_ADDRESS_COLUMN);
                        statement.execute(ADD_LINKER_EMAIL_HASH_COLUMN);
                        statement.execute(CREATE_INDEX);
                    });
            schemaInitialized = true;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to create the connection_oauth_states schema", e);
        }
    }

    /**
     * Whether {@code principal} is stored exactly as given. The sanitising data
     * source replaces U+0000 and unpaired surrogates with U+FFFD, which is not
     * injective, and the callback links the account to the principal this store
     * hands back. A principal that would change is therefore refused, as
     * {@code PostgresConnectionGrantStore} refuses it, never rewritten into another
     * principal's name.
     */
    private static boolean storable(String principal) {
        return principal == null || PostgresText.text(principal).equals(principal);
    }

    @Override
    public void create(OAuthState state) {
        if (!storable(state.getPrincipal())) {
            throw new IllegalArgumentException("An OAuth state principal must not contain U+0000 or an unpaired surrogate");
        }
        createSchema();
        String sql = """
                INSERT INTO connection_oauth_states
                    (state, tenant_id, connection_name, principal, code_verifier, redirect_uri, return_to, nonce_hash,
                     created_at, expires_at, connection_id, mailbox_address, linker_email_hash)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (Connection connection = dataSourceInstance.get().getConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, state.getState());
            statement.setString(2, state.getTenantId());
            statement.setString(3, state.getConnectionName());
            statement.setString(4, state.getPrincipal());
            statement.setString(5, state.getCodeVerifier());
            statement.setString(6, state.getRedirectUri());
            statement.setString(7, state.getReturnTo());
            statement.setString(8, state.getNonceHash());
            setUtc(statement, 9, state.getCreatedAt());
            setUtc(statement, 10, state.getExpiresAt());
            statement.setString(11, state.getConnectionId());
            statement.setString(12, state.getMailboxAddress());
            statement.setString(13, state.getLinkerEmailHash());
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to store an OAuth state", e);
        }
    }

    @Override
    public Optional<OAuthState> claim(String state) {
        createSchema();
        if (state == null || state.isBlank()) {
            return Optional.empty();
        }
        // The instant is bound, not taken from the database's CURRENT_TIMESTAMP.
        // expires_at was written by this JVM, so comparing it against the DB clock
        // makes app/DB skew shift the ten-minute window in either direction — a state
        // row that expires early, or one that outlives its TTL. The Mongo store
        // already compares JVM-written against JVM-now; one authoritative clock is
        // what makes the two backends agree.
        String sql = """
                UPDATE connection_oauth_states
                   SET consumed_at = ?
                 WHERE state = ? AND consumed_at IS NULL AND expires_at > ?
                RETURNING state, tenant_id, connection_name, principal, code_verifier, redirect_uri, return_to,
                          nonce_hash, created_at, expires_at, consumed_at, connection_id, mailbox_address, linker_email_hash
                """;
        Instant now = Instant.now();
        try (Connection connection = dataSourceInstance.get().getConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            setUtc(statement, 1, now);
            statement.setString(2, state);
            setUtc(statement, 3, now);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(toState(rows)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to claim an OAuth state", e);
        }
    }

    @Override
    public boolean exists(String state) {
        createSchema();
        if (state == null || state.isBlank()) {
            return false;
        }
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement("SELECT 1 FROM connection_oauth_states WHERE state = ?")) {
            statement.setString(1, state);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read an OAuth state", e);
        }
    }

    @Override
    public int deleteByPrincipal(String principal) {
        if (!storable(principal)) {
            return 0; // nothing can have been stored under it
        }
        createSchema();
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement("DELETE FROM connection_oauth_states WHERE principal = ?")) {
            statement.setString(1, principal);
            return statement.executeUpdate();
        } catch (SQLException e) {
            // Thrown, not swallowed like the expiry sweep: an erasure step that failed
            // must be reported as failed.
            throw new IllegalStateException("Failed to delete pending OAuth states", e);
        }
    }

    @Override
    public int deleteExpired() {
        createSchema();
        // Same clock as claim(), for the same reason: a sweep on the DB clock could
        // delete rows claim() still considers live, or leave rows it has stopped
        // accepting.
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement("DELETE FROM connection_oauth_states WHERE expires_at < ?")) {
            setUtc(statement, 1, Instant.now());
            return statement.executeUpdate();
        } catch (SQLException e) {
            LOGGER.warnf(e, "Failed to delete expired OAuth states");
            return 0;
        }
    }

    private static OAuthState toState(ResultSet rows) throws SQLException {
        var state = new OAuthState();
        state.setState(rows.getString("state"));
        state.setTenantId(rows.getString("tenant_id"));
        state.setConnectionName(rows.getString("connection_name"));
        // NULL on a row written before the column existed; the callback refuses it.
        state.setConnectionId(rows.getString("connection_id"));
        state.setPrincipal(rows.getString("principal"));
        state.setCodeVerifier(rows.getString("code_verifier"));
        state.setRedirectUri(rows.getString("redirect_uri"));
        state.setReturnTo(rows.getString("return_to"));
        state.setNonceHash(rows.getString("nonce_hash"));
        state.setMailboxAddress(rows.getString("mailbox_address"));
        state.setLinkerEmailHash(rows.getString("linker_email_hash"));
        state.setCreatedAt(getUtc(rows, "created_at"));
        state.setExpiresAt(getUtc(rows, "expires_at"));
        state.setConsumedAt(getUtc(rows, "consumed_at"));
        return state;
    }
}
