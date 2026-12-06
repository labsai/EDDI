/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.connections.grants;

import ai.labs.eddi.engine.org.OrgSql;
import static ai.labs.eddi.datastore.postgres.PostgresTimestamps.getUtc;
import static ai.labs.eddi.datastore.postgres.PostgresTimestamps.setUtc;
import static ai.labs.eddi.utils.RuntimeUtilities.checkNotNull;

import ai.labs.eddi.datastore.postgres.PostgresTimestamps;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * PostgreSQL implementation of {@link IConnectionGrantStore}.
 * <p>
 * The claim and the CAS are single {@code UPDATE … WHERE} statements, which is
 * what makes them atomic without a transaction: Postgres evaluates the
 * predicate and applies the update under one row lock, so two replicas racing
 * produce one winner and one {@code 0 rows updated}.
 */
@ApplicationScoped
@DefaultBean
public class PostgresConnectionGrantStore implements IConnectionGrantStore {

    private static final Logger LOGGER = Logger.getLogger(PostgresConnectionGrantStore.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * Every timestamp column is a {@code TIMESTAMP} (without time zone) holding a
     * UTC wall clock: bound and read through {@link PostgresTimestamps}, stamped by
     * the database as {@code (CURRENT_TIMESTAMP AT TIME ZONE 'UTC')}. The column
     * defaults matter only to a table created by this release; an existing table
     * keeps its old ones, which is why the insert names {@code created_at}.
     */
    private static final String CREATE_TABLE = """
            CREATE TABLE IF NOT EXISTS connection_grants (
                id VARCHAR(64) PRIMARY KEY DEFAULT gen_random_uuid()::text,
                tenant_id VARCHAR(255) NOT NULL,
                connection_name VARCHAR(255) NOT NULL,
                principal VARCHAR(255) NOT NULL,
                encrypted_access_token TEXT,
                access_token_iv VARCHAR(255),
                encrypted_refresh_token TEXT,
                refresh_token_iv VARCHAR(255),
                dek_id VARCHAR(255),
                expires_at TIMESTAMP,
                scopes JSONB,
                status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
                created_at TIMESTAMP DEFAULT (CURRENT_TIMESTAMP AT TIME ZONE 'UTC'),
                updated_at TIMESTAMP DEFAULT (CURRENT_TIMESTAMP AT TIME ZONE 'UTC'),
                last_refresh_at TIMESTAMP,
                version BIGINT NOT NULL DEFAULT 0,
                refresh_in_progress VARCHAR(128),
                refresh_lease_expires_at TIMESTAMP,
                UNIQUE (tenant_id, connection_name, principal)
            )
            """;

    private static final String CREATE_INDEX = "CREATE INDEX IF NOT EXISTS idx_cg_tenant_principal ON connection_grants (tenant_id, principal)";

    /**
     * Principal alone, for GDPR export and erasure, which are not tenant-scoped.
     */
    private static final String CREATE_PRINCIPAL_INDEX = "CREATE INDEX IF NOT EXISTS idx_cg_principal ON connection_grants (principal)";

    private static final String SELECT_COLUMNS = """
            id, tenant_id, connection_name, principal, encrypted_access_token, access_token_iv,
            encrypted_refresh_token, refresh_token_iv, dek_id, expires_at, scopes, status,
            created_at, updated_at, last_refresh_at, version, refresh_in_progress, refresh_lease_expires_at
            """;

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
    public PostgresConnectionGrantStore(Instance<DataSource> dataSourceInstance) {
        this.dataSourceInstance = dataSourceInstance;
    }

    private synchronized void createSchema() {
        if (schemaInitialized) {
            return;
        }
        try (Connection connection = dataSourceInstance.get().getConnection(); Statement statement = connection.createStatement()) {
            statement.execute(CREATE_TABLE);
            statement.execute(CREATE_INDEX);
            statement.execute(CREATE_PRINCIPAL_INDEX);
            OrgSql.ensureOrgColumn(connection, "connection_grants");
            schemaInitialized = true;
        } catch (SQLException e) {
            LOGGER.errorf(e, "Failed to create the connection_grants schema");
        }
    }

    @Override
    public Optional<ConnectionGrant> find(String tenantId, String connectionName, String principal) {
        createSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "SELECT " + SELECT_COLUMNS
                + " FROM connection_grants WHERE tenant_id = ? AND connection_name = ? AND principal = ?";
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(sql + org.sql())) {
            statement.setString(1, tenantId);
            statement.setString(2, connectionName);
            statement.setString(3, principal);
            org.bind(statement, 4);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(toGrant(rows)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read connection grant", e);
        }
    }

    @Override
    public void upsert(ConnectionGrant grant) {
        createSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = """
                INSERT INTO connection_grants (tenant_id, connection_name, principal, encrypted_access_token, access_token_iv,
                    encrypted_refresh_token, refresh_token_iv, dek_id, expires_at, scopes, status, created_at, updated_at, last_refresh_at,
                    version, refresh_in_progress, refresh_lease_expires_at, org_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, (CURRENT_TIMESTAMP AT TIME ZONE 'UTC'), (CURRENT_TIMESTAMP AT TIME ZONE 'UTC'),
                    ?, 1, NULL, NULL, ?)
                ON CONFLICT (tenant_id, connection_name, principal) DO UPDATE SET
                    encrypted_access_token = EXCLUDED.encrypted_access_token,
                    access_token_iv = EXCLUDED.access_token_iv,
                    encrypted_refresh_token = EXCLUDED.encrypted_refresh_token,
                    refresh_token_iv = EXCLUDED.refresh_token_iv,
                    dek_id = EXCLUDED.dek_id,
                    expires_at = EXCLUDED.expires_at,
                    scopes = EXCLUDED.scopes,
                    status = EXCLUDED.status,
                    updated_at = (CURRENT_TIMESTAMP AT TIME ZONE 'UTC'),
                    last_refresh_at = EXCLUDED.last_refresh_at,
                    version = connection_grants.version + 1,
                    refresh_in_progress = NULL,
                    refresh_lease_expires_at = NULL
                """ + org.conflictGuard("connection_grants");
        try (Connection connection = dataSourceInstance.get().getConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, grant.getTenantId());
            statement.setString(2, grant.getConnectionName());
            statement.setString(3, grant.getPrincipal());
            statement.setString(4, grant.getEncryptedAccessToken());
            statement.setString(5, grant.getAccessTokenIv());
            statement.setString(6, grant.getEncryptedRefreshToken());
            statement.setString(7, grant.getRefreshTokenIv());
            statement.setString(8, grant.getDekId());
            setUtc(statement, 9, grant.getExpiresAt());
            statement.setString(10, writeScopes(grant.getScopes()));
            statement.setString(11, grant.statusName());
            setUtc(statement, 12, grant.getLastRefreshAt());
            statement.setString(13, OrgSql.stampValue());
            // Before the marker an upsert always writes its row. After it, zero rows means
            // the key is another org's: the conflict guard refused to overwrite it.
            if (statement.executeUpdate() == 0 && org.active()) {
                throw new IllegalStateException("[SECURITY] a connection grant with this key belongs to another org; it was not overwritten");
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to write connection grant", e);
        }
    }

    @Override
    public boolean claimRefresh(String tenantId, String connectionName, String principal, String claimantId, Duration lease) {
        // A null lease is not a shorter lease, it is a permanent one: the claim
        // predicate asks whether the lease has expired, and in SQL `NULL < now` is
        // NULL rather than true, so a row claimed without an expiry can never be
        // claimed by anyone again and refresh for that grant is wedged until
        // something rewrites the row. Refused here rather than written, and refused
        // the same way on both backends.
        checkNotNull(lease, "lease");
        if (lease.isNegative() || lease.isZero()) {
            throw new IllegalArgumentException("A refresh lease must be positive, was " + lease);
        }
        createSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        // One statement, so the predicate and the write happen under one row lock.
        // A SELECT followed by an UPDATE lets two replicas both see the lease free.
        //
        // One clock, the database's, on both sides: the expiry is WRITTEN as
        // now + lease and COMPARED with now, and neither instant comes from a JVM.
        // An expiry stamped by the claimant's clock and judged by a contender's frees
        // a live lease early by the skew between the two replicas — a second refresh
        // while the claimant is still in flight, which is what the claim prevents.
        //
        // The same KIND of timestamp on both sides, too. The column is TIMESTAMP
        // (without time zone); CURRENT_TIMESTAMP is TIMESTAMPTZ, and letting Postgres
        // cast between them uses each session's TimeZone, which the JDBC driver sets
        // from each replica's JVM default. Both sides are therefore spelled
        // `CURRENT_TIMESTAMP AT TIME ZONE 'UTC'`, a UTC wall clock no session setting
        // can move, and toGrant reads the column back as UTC — as it does every other
        // timestamp column of the table.
        String sql = """
                UPDATE connection_grants
                   SET refresh_in_progress = ?,
                       refresh_lease_expires_at = (CURRENT_TIMESTAMP AT TIME ZONE 'UTC') + (? * INTERVAL '1 millisecond')
                 WHERE tenant_id = ? AND connection_name = ? AND principal = ?
                   AND (refresh_in_progress IS NULL OR refresh_lease_expires_at < (CURRENT_TIMESTAMP AT TIME ZONE 'UTC'))
                """;
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(sql + org.sql())) {
            statement.setString(1, claimantId);
            statement.setLong(2, lease.toMillis());
            statement.setString(3, tenantId);
            statement.setString(4, connectionName);
            statement.setString(5, principal);
            org.bind(statement, 6);
            return statement.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to claim a refresh lease", e);
        }
    }

    @Override
    public boolean completeRefresh(ConnectionGrant grant, long expectedVersion) {
        createSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = """
                UPDATE connection_grants
                   SET encrypted_access_token = ?, access_token_iv = ?, encrypted_refresh_token = ?, refresh_token_iv = ?,
                       dek_id = ?, expires_at = ?, scopes = ?::jsonb, status = ?, updated_at = (CURRENT_TIMESTAMP AT TIME ZONE 'UTC'),
                       last_refresh_at = (CURRENT_TIMESTAMP AT TIME ZONE 'UTC'), version = version + 1,
                       refresh_in_progress = NULL, refresh_lease_expires_at = NULL
                 WHERE tenant_id = ? AND connection_name = ? AND principal = ? AND version = ?
                """;
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(sql + org.sql())) {
            statement.setString(1, grant.getEncryptedAccessToken());
            statement.setString(2, grant.getAccessTokenIv());
            statement.setString(3, grant.getEncryptedRefreshToken());
            statement.setString(4, grant.getRefreshTokenIv());
            statement.setString(5, grant.getDekId());
            setUtc(statement, 6, grant.getExpiresAt());
            statement.setString(7, writeScopes(grant.getScopes()));
            statement.setString(8, grant.statusName());
            statement.setString(9, grant.getTenantId());
            statement.setString(10, grant.getConnectionName());
            statement.setString(11, grant.getPrincipal());
            statement.setLong(12, expectedVersion);
            org.bind(statement, 13);
            return statement.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to complete a refresh", e);
        }
    }

    @Override
    public void releaseRefresh(String tenantId, String connectionName, String principal, String claimantId) {
        createSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = """
                UPDATE connection_grants SET refresh_in_progress = NULL, refresh_lease_expires_at = NULL
                 WHERE tenant_id = ? AND connection_name = ? AND principal = ? AND refresh_in_progress = ?
                """;
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(sql + org.sql())) {
            statement.setString(1, tenantId);
            statement.setString(2, connectionName);
            statement.setString(3, principal);
            statement.setString(4, claimantId);
            org.bind(statement, 5);
            statement.executeUpdate();
        } catch (SQLException e) {
            LOGGER.warnf(e, "Failed to release a refresh lease");
        }
    }

    @Override
    public boolean delete(String tenantId, String connectionName, String principal) {
        createSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "DELETE FROM connection_grants WHERE tenant_id = ? AND connection_name = ? AND principal = ?";
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(sql + org.sql())) {
            statement.setString(1, tenantId);
            statement.setString(2, connectionName);
            statement.setString(3, principal);
            org.bind(statement, 4);
            return statement.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to delete a connection grant", e);
        }
    }

    @Override
    public boolean deleteIfSealedWith(String tenantId, String connectionName, String principal, String accessTokenIv) {
        if (accessTokenIv == null) {
            return false;
        }
        createSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "DELETE FROM connection_grants WHERE tenant_id = ? AND connection_name = ? AND principal = ? AND access_token_iv = ?";
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(sql + org.sql())) {
            statement.setString(1, tenantId);
            statement.setString(2, connectionName);
            statement.setString(3, principal);
            statement.setString(4, accessTokenIv);
            org.bind(statement, 5);
            return statement.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to delete a connection grant", e);
        }
    }

    @Override
    public int deleteByConnection(String tenantId, String connectionName) {
        createSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "DELETE FROM connection_grants WHERE tenant_id = ? AND connection_name = ?";
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(sql + org.sql())) {
            statement.setString(1, tenantId);
            statement.setString(2, connectionName);
            org.bind(statement, 3);
            return statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to delete connection grants", e);
        }
    }

    @Override
    public List<ConnectionGrant> findByPrincipal(String tenantId, String principal) {
        createSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "SELECT " + SELECT_COLUMNS + " FROM connection_grants WHERE tenant_id = ? AND principal = ?";
        var results = new ArrayList<ConnectionGrant>();
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(sql + org.sql())) {
            statement.setString(1, tenantId);
            statement.setString(2, principal);
            org.bind(statement, 3);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    results.add(toGrant(rows));
                }
            }
            return results;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to list connection grants", e);
        }
    }

    @Override
    public List<ConnectionGrant> findAllByPrincipal(String principal) {
        createSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "SELECT " + SELECT_COLUMNS + " FROM connection_grants WHERE principal = ?";
        var results = new ArrayList<ConnectionGrant>();
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(sql + org.sql())) {
            statement.setString(1, principal);
            org.bind(statement, 2);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    results.add(toGrant(rows));
                }
            }
            return results;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to list connection grants", e);
        }
    }

    @Override
    public int deleteAllByPrincipal(String principal) {
        createSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "DELETE FROM connection_grants WHERE principal = ?";
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(sql + org.sql())) {
            statement.setString(1, principal);
            org.bind(statement, 2);
            return statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to delete connection grants", e);
        }
    }

    @Override
    public List<ConnectionGrant> findByTenant(String tenantId) {
        createSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "SELECT " + SELECT_COLUMNS + " FROM connection_grants WHERE tenant_id = ?";
        var results = new ArrayList<ConnectionGrant>();
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(sql + org.sql())) {
            statement.setString(1, tenantId);
            org.bind(statement, 2);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    results.add(toGrant(rows));
                }
            }
            return results;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to list connection grants for tenant", e);
        }
    }

    @Override
    public boolean updateSealedTokens(ConnectionGrant grant, long expectedVersion) {
        createSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        // Neither version nor the lease columns appear in the SET clause: a re-seal
        // must be invisible to a refresh that is mid-flight, or it turns a rotation
        // into a lost token.
        String sql = "UPDATE connection_grants SET encrypted_access_token = ?, access_token_iv = ?, encrypted_refresh_token = ?, "
                + "refresh_token_iv = ?, dek_id = ? WHERE tenant_id = ? AND connection_name = ? AND principal = ? AND version = ?";
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(sql + org.sql())) {
            statement.setString(1, grant.getEncryptedAccessToken());
            statement.setString(2, grant.getAccessTokenIv());
            statement.setString(3, grant.getEncryptedRefreshToken());
            statement.setString(4, grant.getRefreshTokenIv());
            statement.setString(5, grant.getDekId());
            statement.setString(6, grant.getTenantId());
            statement.setString(7, grant.getConnectionName());
            statement.setString(8, grant.getPrincipal());
            statement.setLong(9, expectedVersion);
            org.bind(statement, 10);
            return statement.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to write re-sealed connection grant tokens", e);
        }
    }

    @Override
    public long countByStatus(String tenantId, ConnectionGrant.Status status) {
        createSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "SELECT COUNT(*) FROM connection_grants WHERE tenant_id = ? AND status = ?";
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(sql + org.sql())) {
            statement.setString(1, tenantId);
            statement.setString(2, status.name());
            org.bind(statement, 3);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getLong(1) : 0L;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to count connection grants", e);
        }
    }

    @Override
    public long countByConnection(String tenantId, String connectionName) {
        createSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "SELECT COUNT(*) FROM connection_grants WHERE tenant_id = ? AND connection_name = ?";
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(sql + org.sql())) {
            statement.setString(1, tenantId);
            statement.setString(2, connectionName);
            org.bind(statement, 3);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getLong(1) : 0L;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to count a connection's grants", e);
        }
    }

    private static ConnectionGrant toGrant(ResultSet rows) throws SQLException {
        var grant = new ConnectionGrant();
        grant.setId(rows.getString("id"));
        grant.setTenantId(rows.getString("tenant_id"));
        grant.setConnectionName(rows.getString("connection_name"));
        grant.setPrincipal(rows.getString("principal"));
        grant.setEncryptedAccessToken(rows.getString("encrypted_access_token"));
        grant.setAccessTokenIv(rows.getString("access_token_iv"));
        grant.setEncryptedRefreshToken(rows.getString("encrypted_refresh_token"));
        grant.setRefreshTokenIv(rows.getString("refresh_token_iv"));
        grant.setDekId(rows.getString("dek_id"));
        grant.setExpiresAt(getUtc(rows, "expires_at"));
        grant.setScopes(readScopes(rows.getString("scopes")));
        String status = rows.getString("status");
        grant.setStatus(status == null ? ConnectionGrant.Status.ACTIVE : ConnectionGrant.Status.valueOf(status));
        grant.setCreatedAt(getUtc(rows, "created_at"));
        grant.setUpdatedAt(getUtc(rows, "updated_at"));
        grant.setLastRefreshAt(getUtc(rows, "last_refresh_at"));
        grant.setVersion(rows.getLong("version"));
        grant.setRefreshInProgress(rows.getString("refresh_in_progress"));
        grant.setRefreshLeaseExpiresAt(getUtc(rows, "refresh_lease_expires_at"));
        return grant;
    }

    private static String writeScopes(List<String> scopes) {
        try {
            return scopes == null ? null : MAPPER.writeValueAsString(scopes);
        } catch (Exception e) {
            return null;
        }
    }

    private static List<String> readScopes(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return MAPPER.readValue(json, new TypeReference<List<String>>() {
            });
        } catch (Exception e) {
            return null;
        }
    }
}
