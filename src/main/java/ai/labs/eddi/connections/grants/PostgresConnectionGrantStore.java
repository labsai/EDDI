/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.connections.grants;

import ai.labs.eddi.engine.org.OrgCollisionException;
import ai.labs.eddi.engine.org.OrgSql;
import static ai.labs.eddi.datastore.postgres.PostgresTimestamps.getUtc;
import static ai.labs.eddi.datastore.postgres.PostgresTimestamps.setUtc;
import static ai.labs.eddi.utils.RuntimeUtilities.checkNotNull;

import ai.labs.eddi.datastore.postgres.PostgresSanitizingDataSource;
import ai.labs.eddi.datastore.postgres.PostgresSchema;
import ai.labs.eddi.datastore.postgres.PostgresText;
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

    /**
     * Added after the table shipped (#1179). Nullable: NULL is a grant written
     * before tokens were bound to their client credential, which is renewed once on
     * its next use (see {@link ConnectionGrant#getCredentialBinding}).
     */
    private static final String ADD_CREDENTIAL_BINDING_COLUMN = "ALTER TABLE connection_grants ADD COLUMN IF NOT EXISTS credential_binding VARCHAR(128)";

    private static final String CREATE_INDEX = "CREATE INDEX IF NOT EXISTS idx_cg_tenant_principal ON connection_grants (tenant_id, principal)";

    /**
     * Principal alone, for GDPR export and erasure, which are not tenant-scoped.
     */
    private static final String CREATE_PRINCIPAL_INDEX = "CREATE INDEX IF NOT EXISTS idx_cg_principal ON connection_grants (principal)";

    private static final String SELECT_COLUMNS = """
            id, tenant_id, connection_name, principal, encrypted_access_token, access_token_iv,
            encrypted_refresh_token, refresh_token_iv, dek_id, expires_at, scopes, status,
            created_at, updated_at, last_refresh_at, version, refresh_in_progress, refresh_lease_expires_at, credential_binding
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
        this.dataSourceInstance = PostgresSanitizingDataSource.wrap(dataSourceInstance);
    }

    /**
     * Whether {@code principal} is stored exactly as given. The sanitising data
     * source replaces U+0000 and unpaired surrogates with U+FFFD in every bound
     * parameter ({@link PostgresText}), and that is not injective: {@code "a<NUL>"}
     * and a literal {@code "a�"} would be one row. The authorization layer compares
     * the principal as the identity provider gave it, so a lossy key here would let
     * one principal read, refresh or delete another's grant. Such a principal is
     * therefore refused, never normalised: a write throws, and a read or delete
     * finds nothing - no row can have been stored under it.
     */
    private static boolean storable(String principal) {
        return principal == null || PostgresText.text(principal).equals(principal);
    }

    private static void requireStorable(String principal) {
        if (!storable(principal)) {
            throw new IllegalArgumentException("A connection grant principal must not contain U+0000 or an unpaired surrogate");
        }
    }

    private synchronized void createSchema() {
        if (schemaInitialized) {
            return;
        }
        try {
            // As for the name claims: the statements after the work add the columns every
            // insert names, so the table is usable without DDL rights only with them.
            PostgresSchema.runOnceOrUseExisting(dataSourceInstance.get(), "PostgresConnectionGrantStore", "connection_grants",
                    (conn, statement) -> {
                        statement.execute(CREATE_TABLE);
                        statement.execute(CREATE_INDEX);
                        statement.execute(CREATE_PRINCIPAL_INDEX);
                        OrgSql.ensureOrgColumn(conn, "connection_grants", ADD_CREDENTIAL_BINDING_COLUMN);
                    }, ADD_CREDENTIAL_BINDING_COLUMN, OrgSql.addColumnStatement("connection_grants"));
            schemaInitialized = true;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to create the connection_grants schema", e);
        }
    }

    @Override
    public Optional<ConnectionGrant> find(String tenantId, String connectionName, String principal) {
        if (!storable(principal)) {
            return Optional.empty();
        }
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
        requireStorable(grant.getPrincipal());
        createSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = """
                INSERT INTO connection_grants (tenant_id, connection_name, principal, encrypted_access_token, access_token_iv,
                    encrypted_refresh_token, refresh_token_iv, dek_id, expires_at, scopes, status, created_at, updated_at, last_refresh_at,
                    version, refresh_in_progress, refresh_lease_expires_at, credential_binding, org_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, (CURRENT_TIMESTAMP AT TIME ZONE 'UTC'), (CURRENT_TIMESTAMP AT TIME ZONE 'UTC'),
                    ?, 1, NULL, NULL, ?, ?)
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
                    refresh_lease_expires_at = NULL,
                    credential_binding = EXCLUDED.credential_binding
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
            statement.setString(13, grant.getCredentialBinding());
            statement.setString(14, OrgSql.stampValue());
            // Before the marker an upsert always writes its row. After it, zero rows means
            // the key is another org's: the conflict guard refused to overwrite it.
            if (statement.executeUpdate() == 0 && org.active()) {
                throw OrgCollisionException
                        .refused("connection grant of connection " + grant.getConnectionName() + ", tenant " + grant.getTenantId());
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to write connection grant", e);
        }
    }

    @Override
    public boolean claimRefresh(String tenantId, String connectionName, String principal, String claimantId, Duration lease) {
        if (!storable(principal)) {
            return false;
        }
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
        //
        // The version advances: it is the claim generation (see
        // IConnectionGrantStore), so a former claimant's writes, guarded by the
        // version it read, miss from here on.
        String sql = """
                UPDATE connection_grants
                   SET refresh_in_progress = ?,
                       refresh_lease_expires_at = (CURRENT_TIMESTAMP AT TIME ZONE 'UTC') + (? * INTERVAL '1 millisecond'),
                       version = version + 1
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
    public boolean renewRefreshClaim(String tenantId, String connectionName, String principal, String claimantId, long expectedVersion,
                                     Duration lease) {
        checkNotNull(lease, "lease");
        if (lease.isNegative() || lease.isZero()) {
            throw new IllegalArgumentException("A refresh lease must be positive, was " + lease);
        }
        checkNotNull(claimantId, "claimantId");
        if (!storable(principal)) {
            return false;
        }
        createSchema();
        // The claim's own holder at the version it read, or nothing (see the
        // interface); renewed on the database's clock, as the claim was taken, and
        // without advancing the version.
        String sql = """
                UPDATE connection_grants
                   SET refresh_lease_expires_at = (CURRENT_TIMESTAMP AT TIME ZONE 'UTC') + (? * INTERVAL '1 millisecond')
                 WHERE tenant_id = ? AND connection_name = ? AND principal = ? AND version = ? AND refresh_in_progress = ?
                """;
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(sql + org.sql())) {
            statement.setLong(1, lease.toMillis());
            statement.setString(2, tenantId);
            statement.setString(3, connectionName);
            statement.setString(4, principal);
            statement.setLong(5, expectedVersion);
            statement.setString(6, claimantId);
            org.bind(statement, 7);
            return statement.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to renew a refresh lease", e);
        }
    }

    @Override
    public boolean storeRefreshedHoldingClaim(ConnectionGrant grant, long expectedVersion, String claimantId, Duration lease) {
        checkNotNull(lease, "lease");
        if (lease.isNegative() || lease.isZero()) {
            throw new IllegalArgumentException("A refresh lease must be positive, was " + lease);
        }
        // Only the claim's own holder, at the version it read after claiming: a
        // claimant whose lease was taken over writes nothing (see the interface). An
        // expired lease nobody else took is still this claim, and is renewed from the
        // database's clock.
        return writeRefreshed(grant, """
                refresh_lease_expires_at = (CURRENT_TIMESTAMP AT TIME ZONE 'UTC') + (? * INTERVAL '1 millisecond')""", """
                AND refresh_in_progress = ?""", (statement, i) -> {
            statement.setLong(i, lease.toMillis());
            return i + 1;
        }, (statement, i) -> {
            statement.setLong(i++, expectedVersion);
            statement.setString(i++, claimantId);
            return i;
        }, claimantId);
    }

    @Override
    public boolean completeRefresh(ConnectionGrant grant, long expectedVersion, String expectedAccessTokenIv, String claimantId) {
        // Every condition in the one WHERE clause, so the claim, its lease, the
        // version and the sealed token are judged on the row the write lands on. The
        // lease is compared with the clock the claim wrote it with. IS NOT DISTINCT
        // FROM, so a null expected IV names a row without an access token rather than
        // matching nothing.
        return writeRefreshed(grant, """
                refresh_in_progress = NULL, refresh_lease_expires_at = NULL""", """
                AND refresh_in_progress = ? AND refresh_lease_expires_at > (CURRENT_TIMESTAMP AT TIME ZONE 'UTC')
                AND access_token_iv IS NOT DISTINCT FROM ?""", (statement, i) -> i, (statement, i) -> {
            statement.setLong(i++, expectedVersion);
            statement.setString(i++, claimantId);
            statement.setString(i++, expectedAccessTokenIv);
            return i;
        }, claimantId);
    }

    /** Binds statement parameters from {@code index}, returning the next index. */
    @FunctionalInterface
    private interface Binder {
        int bind(PreparedStatement statement, int index) throws SQLException;
    }

    /**
     * The write behind {@link #storeRefreshedHoldingClaim} and
     * {@link #completeRefresh}: the tokens, and the lease as {@code leaseSet} says,
     * where the key matches, the version is the one bound first by
     * {@code bindGuard}, and {@code guard} holds.
     */
    private boolean writeRefreshed(ConnectionGrant grant, String leaseSet, String guard, Binder bindLease, Binder bindGuard, String claimantId) {
        checkNotNull(claimantId, "claimantId");
        if (!storable(grant.getPrincipal())) {
            return false;
        }
        createSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = """
                UPDATE connection_grants
                   SET encrypted_access_token = ?, access_token_iv = ?, encrypted_refresh_token = ?, refresh_token_iv = ?,
                       dek_id = ?, expires_at = ?, scopes = ?::jsonb, status = ?, updated_at = (CURRENT_TIMESTAMP AT TIME ZONE 'UTC'),
                       last_refresh_at = (CURRENT_TIMESTAMP AT TIME ZONE 'UTC'), version = version + 1, credential_binding = ?,
                       %s
                 WHERE tenant_id = ? AND connection_name = ? AND principal = ? AND version = ?
                       %s
                """.formatted(leaseSet.strip(), guard.strip());
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(sql + org.sql())) {
            int i = 1;
            statement.setString(i++, grant.getEncryptedAccessToken());
            statement.setString(i++, grant.getAccessTokenIv());
            statement.setString(i++, grant.getEncryptedRefreshToken());
            statement.setString(i++, grant.getRefreshTokenIv());
            statement.setString(i++, grant.getDekId());
            setUtc(statement, i++, grant.getExpiresAt());
            statement.setString(i++, writeScopes(grant.getScopes()));
            statement.setString(i++, grant.statusName());
            statement.setString(i++, grant.getCredentialBinding());
            i = bindLease.bind(statement, i);
            statement.setString(i++, grant.getTenantId());
            statement.setString(i++, grant.getConnectionName());
            statement.setString(i++, grant.getPrincipal());
            i = bindGuard.bind(statement, i);
            org.bind(statement, i);
            return statement.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to complete a refresh", e);
        }
    }

    @Override
    public void releaseRefresh(String tenantId, String connectionName, String principal, String claimantId) {
        if (!storable(principal)) {
            return;
        }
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
        if (!storable(principal)) {
            return false;
        }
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
        if (!storable(principal)) {
            return false;
        }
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
    public boolean deleteIfClaimed(String tenantId, String connectionName, String principal, String claimantId, long expectedVersion,
                                   String accessTokenIv) {
        if (!storable(principal) || claimantId == null || accessTokenIv == null) {
            return false;
        }
        createSchema();
        // One statement, so the claim, the version and the sealed token are judged
        // on the row it removes (see the interface).
        String sql = """
                DELETE FROM connection_grants
                 WHERE tenant_id = ? AND connection_name = ? AND principal = ? AND refresh_in_progress = ? AND version = ?
                   AND access_token_iv = ?
                """;
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(sql + org.sql())) {
            statement.setString(1, tenantId);
            statement.setString(2, connectionName);
            statement.setString(3, principal);
            statement.setString(4, claimantId);
            statement.setLong(5, expectedVersion);
            statement.setString(6, accessTokenIv);
            org.bind(statement, 7);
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
        if (!storable(principal)) {
            return List.of();
        }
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
        if (!storable(principal)) {
            return List.of();
        }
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
        if (!storable(principal)) {
            return 0;
        }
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
    public boolean updateSealedTokens(ConnectionGrant grant, long expectedVersion, String expectedAccessTokenIv) {
        if (!storable(grant.getPrincipal())) {
            return false;
        }
        createSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        // Neither version nor the lease columns appear in the SET clause: a re-seal
        // must be invisible to a refresh that is mid-flight, or it turns a rotation
        // into a lost token. credential_binding is written because it is tied to the
        // access token's IV, which a re-seal changes; the credential it names does
        // not change (see ConnectionGrantResealer). The IV in the condition as well
        // as the version: a grant that was disconnected and linked again is at the
        // same version as the one this re-seal was computed from.
        String sql = "UPDATE connection_grants SET encrypted_access_token = ?, access_token_iv = ?, encrypted_refresh_token = ?, "
                + "refresh_token_iv = ?, dek_id = ?, credential_binding = ? WHERE tenant_id = ? AND connection_name = ? AND principal = ? "
                + "AND version = ? AND access_token_iv IS NOT DISTINCT FROM ?";
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(sql + org.sql())) {
            statement.setString(1, grant.getEncryptedAccessToken());
            statement.setString(2, grant.getAccessTokenIv());
            statement.setString(3, grant.getEncryptedRefreshToken());
            statement.setString(4, grant.getRefreshTokenIv());
            statement.setString(5, grant.getDekId());
            statement.setString(6, grant.getCredentialBinding());
            statement.setString(7, grant.getTenantId());
            statement.setString(8, grant.getConnectionName());
            statement.setString(9, grant.getPrincipal());
            statement.setLong(10, expectedVersion);
            statement.setString(11, expectedAccessTokenIv);
            org.bind(statement, 12);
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
        grant.setCredentialBinding(rows.getString("credential_binding"));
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
