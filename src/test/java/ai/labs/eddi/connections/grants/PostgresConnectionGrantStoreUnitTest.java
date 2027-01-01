/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.connections.grants;

import ai.labs.eddi.datastore.postgres.PostgresSchemaTestSupport;
import ai.labs.eddi.engine.org.OrgSqlMocks;

import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.AbstractList;
import java.util.Calendar;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.mockito.Mockito.atLeast;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.RETURNS_DEFAULTS;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link PostgresConnectionGrantStore} against a mocked JDBC stack.
 * <p>
 * The interesting behaviour of this store is not the SQL text, it is what the
 * store does with the row count that comes back: {@code claimRefresh},
 * {@code completeRefresh} and {@code updateSealedTokens} each turn
 * {@code executeUpdate()} into a boolean, and that boolean is the whole
 * cross-replica refresh design. Losing it — returning true unconditionally, or
 * widening {@code == 1} to {@code >= 0} — silently reintroduces the double
 * refresh that logs users out, and nothing else in the suite would notice.
 * Mocking JDBC lets both sides of every one of those decisions be exercised
 * without a database.
 */
class PostgresConnectionGrantStoreUnitTest {

    private static final String TENANT = "acme";
    private static final String CONNECTION = "jira";
    private static final String PRINCIPAL = "alice";
    private static final String CLAIMANT = "replica-a";

    private static final Instant EXPIRES_AT = Instant.parse("2026-01-02T03:04:05Z");
    private static final Instant CREATED_AT = Instant.parse("2025-11-01T10:00:00Z");
    private static final Instant UPDATED_AT = Instant.parse("2025-12-01T11:00:00Z");
    private static final Instant LAST_REFRESH_AT = Instant.parse("2025-12-24T12:00:00Z");
    private static final Instant LEASE_EXPIRES_AT = Instant.parse("2026-01-02T03:00:00Z");
    private static final Duration LEASE = Duration.ofSeconds(60);

    @Mock
    private Instance<DataSource> dataSourceInstance;
    @Mock
    private Instance<DataSource> unresolvedDataSourceInstance;
    @Mock
    private DataSource dataSource;
    @Mock
    private Connection connection;
    @Mock
    private Statement statement;
    @Mock
    private PreparedStatement preparedStatement;
    @Mock
    private ResultSet resultSet;

    private PostgresConnectionGrantStore store;
    private AutoCloseable mocks;

    @BeforeEach
    void setUp() throws Exception {
        mocks = MockitoAnnotations.openMocks(this);
        lenient().when(dataSourceInstance.get()).thenReturn(dataSource);
        lenient().when(dataSource.getConnection()).thenReturn(connection);
        lenient().when(connection.createStatement()).thenReturn(statement);
        lenient().when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);
        OrgSqlMocks.answerOrgColumnPresent(connection);

        store = new PostgresConnectionGrantStore(dataSourceInstance);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (mocks != null) {
            mocks.close();
        }
    }

    /**
     * Every connection and statement the store obtained was closed.
     * <p>
     * The stubs in {@link #setUp} hand out mocks; nothing is acquired there. The
     * contract worth pinning is the production side: that each
     * {@code getConnection()}, {@code createStatement()} and
     * {@code prepareStatement()} is matched by a {@code close()}, on the failure
     * path as well as the success path.
     */
    private void assertEveryConnectionAndStatementClosed() throws SQLException {
        int connections = invocations(dataSource, "getConnection");
        assertTrue(connections > 0, "the scenario must actually have opened a connection");
        verify(connection, times(connections)).close();
        verify(statement, times(invocations(connection, "createStatement"))).close();
        verify(preparedStatement, times(storeSql().size())).close();
    }

    private static int invocations(Object mock, String method) {
        return (int) mockingDetails(mock).getInvocations().stream().filter(invocation -> invocation.getMethod().getName().equals(method))
                .count();
    }

    /** A client credential fingerprint, as OAuthTokenService stores one. */
    private static final String BINDING = "v1:binding";

    private static ConnectionGrant grant() {
        var grant = new ConnectionGrant();
        grant.setTenantId(TENANT);
        grant.setConnectionName(CONNECTION);
        grant.setPrincipal(PRINCIPAL);
        grant.setEncryptedAccessToken("cipher-access");
        grant.setAccessTokenIv("iv-access");
        grant.setEncryptedRefreshToken("cipher-refresh");
        grant.setRefreshTokenIv("iv-refresh");
        grant.setDekId("dek-7");
        grant.setExpiresAt(EXPIRES_AT);
        grant.setLastRefreshAt(LAST_REFRESH_AT);
        grant.setScopes(List.of("read", "write"));
        grant.setStatus(ConnectionGrant.Status.ACTIVE);
        grant.setCredentialBinding(BINDING);
        return grant;
    }

    /**
     * A list Jackson cannot walk, standing in for anything that makes
     * {@code writeValueAsString} fail at runtime.
     */
    private static List<String> unserialisableScopes() {
        return new AbstractList<>() {
            @Override
            public String get(int index) {
                throw new IllegalStateException("scope list cannot be read");
            }

            @Override
            public int size() {
                return 1;
            }
        };
    }

    private void stubFullRow() throws SQLException {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true, false);
        when(resultSet.getString("id")).thenReturn("grant-1");
        when(resultSet.getString("tenant_id")).thenReturn(TENANT);
        when(resultSet.getString("connection_name")).thenReturn(CONNECTION);
        when(resultSet.getString("principal")).thenReturn(PRINCIPAL);
        when(resultSet.getString("encrypted_access_token")).thenReturn("cipher-access");
        when(resultSet.getString("access_token_iv")).thenReturn("iv-access");
        when(resultSet.getString("encrypted_refresh_token")).thenReturn("cipher-refresh");
        when(resultSet.getString("refresh_token_iv")).thenReturn("iv-refresh");
        when(resultSet.getString("dek_id")).thenReturn("dek-7");
        when(resultSet.getString("scopes")).thenReturn("[\"read\",\"write\"]");
        when(resultSet.getString("status")).thenReturn("EXPIRED");
        when(resultSet.getString("refresh_in_progress")).thenReturn(CLAIMANT);
        when(resultSet.getString("credential_binding")).thenReturn(BINDING);
        when(resultSet.getLong("version")).thenReturn(11L);
        when(resultSet.getTimestamp(eq("expires_at"), any(Calendar.class))).thenReturn(Timestamp.from(EXPIRES_AT));
        when(resultSet.getTimestamp(eq("created_at"), any(Calendar.class))).thenReturn(Timestamp.from(CREATED_AT));
        when(resultSet.getTimestamp(eq("updated_at"), any(Calendar.class))).thenReturn(Timestamp.from(UPDATED_AT));
        when(resultSet.getTimestamp(eq("last_refresh_at"), any(Calendar.class))).thenReturn(Timestamp.from(LAST_REFRESH_AT));
        when(resultSet.getTimestamp(eq("refresh_lease_expires_at"), any(Calendar.class))).thenReturn(Timestamp.from(LEASE_EXPIRES_AT));
    }

    /**
     * A {@link Calendar} argument in UTC — the zone every timestamp column is
     * written and read in.
     */
    private static Calendar utc() {
        return argThat(calendar -> calendar != null && "UTC".equals(calendar.getTimeZone().getID()));
    }

    private void stubTwoRows() throws SQLException {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true, true, false);
        when(resultSet.getString("id")).thenReturn("grant-1", "grant-2");
        when(resultSet.getString("connection_name")).thenReturn("jira", "slack");
        when(resultSet.getString("status")).thenReturn("ACTIVE", "REVOKED");
        when(resultSet.getLong("version")).thenReturn(3L, 9L);
    }

    private String capturedSql() throws SQLException {
        List<String> sql = storeSql();
        assertEquals(1, sql.size(), "statements prepared: " + sql);
        return sql.get(0);
    }

    /**
     * The SQL the store prepared, without the org-column probe of
     * {@code OrgSql.ensureOrgColumn}, which runs once on its own statement.
     */
    private List<String> storeSql() throws SQLException {
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection, atLeast(0)).prepareStatement(sql.capture());
        return sql.getAllValues().stream().filter(statement -> !statement.contains("pg_attribute")).toList();
    }

    private static void assertWraps(String expectedMessage, SQLException cause, Executable call) {
        var thrown = assertThrows(IllegalStateException.class, call);
        assertEquals(expectedMessage, thrown.getMessage());
        assertSame(cause, thrown.getCause(), "dropping the SQLException leaves an operator with a failure and no reason for it");
    }

    @Test
    @DisplayName("constructing the store touches no datasource, so a mongo deployment still boots")
    void doesNotResolveTheDataSourceAtConstruction() {
        new PostgresConnectionGrantStore(unresolvedDataSourceInstance);

        verifyNoInteractions(unresolvedDataSourceInstance);
    }

    @Test
    @DisplayName("the schema is created on the first call and skipped on every call after it")
    void createsTheSchemaOnceOnly() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);

        store.delete(TENANT, CONNECTION, PRINCIPAL);
        store.delete(TENANT, CONNECTION, PRINCIPAL);

        ArgumentCaptor<String> ddl = ArgumentCaptor.forClass(String.class);
        // no ALTER TABLE: the columns are there, and it would lock the table all the
        // same
        verify(statement, times(3)).execute(ddl.capture());
        assertTrue(ddl.getAllValues().get(0).contains("CREATE TABLE IF NOT EXISTS connection_grants"));
        assertTrue(ddl.getAllValues().get(1).contains("CREATE INDEX IF NOT EXISTS idx_cg_tenant_principal"));
        assertTrue(ddl.getAllValues().get(2).contains("CREATE INDEX IF NOT EXISTS idx_cg_principal ON connection_grants (principal)"));
    }

    @Test
    @DisplayName("a table created by an earlier release gains the credential binding and the org under one short lock")
    void addsTheMissingColumns() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);
        PreparedStatement noColumn = mock(PreparedStatement.class);
        ResultSet nothing = mock(ResultSet.class);
        when(noColumn.executeQuery()).thenReturn(nothing);
        when(connection.prepareStatement(contains("pg_attribute"))).thenReturn(noColumn);

        store.delete(TENANT, CONNECTION, PRINCIPAL);

        verify(statement).execute(startsWith("SET LOCAL lock_timeout"));
        verify(statement).execute("ALTER TABLE connection_grants ADD COLUMN IF NOT EXISTS credential_binding VARCHAR(128), "
                + "ADD COLUMN IF NOT EXISTS org_id TEXT NOT NULL DEFAULT 'default'");
    }

    @Test
    @DisplayName("deleteAllByPrincipal — GDPR erasure deletes by principal alone, across tenants (H9a)")
    void deleteAllByPrincipalSpansTenants() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(2);

        assertEquals(2, store.deleteAllByPrincipal(PRINCIPAL));

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection, atLeastOnce()).prepareStatement(sql.capture());
        assertEquals("DELETE FROM connection_grants WHERE principal = ?", sql.getValue());
        verify(preparedStatement).setString(1, PRINCIPAL);
    }

    @Test
    @DisplayName("a failed schema creation surfaces to the caller and is retried on the next call")
    void schemaFailureDoesNotAbortTheOperation() throws Exception {
        when(statement.execute(anyString())).thenThrow(new SQLException("permission denied for schema public"));

        // not swallowed any more: carrying on only moved the failure to a later, less
        // explicit "relation does not exist"
        assertThrows(IllegalStateException.class, () -> store.delete(TENANT, CONNECTION, PRINCIPAL));
        PostgresSchemaTestSupport.reset(); // the back-off between two calls is covered by PostgresSchemaTest
        assertThrows(IllegalStateException.class, () -> store.delete(TENANT, CONNECTION, PRINCIPAL));

        ArgumentCaptor<String> ddl = ArgumentCaptor.forClass(String.class);
        verify(statement, times(2)).execute(ddl.capture());
        assertTrue(ddl.getAllValues().stream().allMatch(sql -> sql.contains("CREATE TABLE")),
                "both attempts must start at the CREATE TABLE, proving a failed create was not recorded as done");
    }

    @Test
    @DisplayName("a role without DDL rights still uses the provisioned table: the failed CREATE is not fatal when the table exists")
    void schemaFailureWithTheTablePresentProceeds() throws Exception {
        when(statement.execute(anyString())).thenThrow(new SQLException("permission denied for schema public"));
        ResultSet found = mock(ResultSet.class);
        // an answer set at creation: stubbing with when(probe.executeQuery()) is itself
        // an unclosed ResultSet to static analysis
        PreparedStatement probe = mock(PreparedStatement.class,
                invocation -> "executeQuery".equals(invocation.getMethod().getName()) ? found : RETURNS_DEFAULTS.answer(invocation));
        when(connection.prepareStatement(argThat(sql -> sql != null && sql.contains("to_regclass")))).thenReturn(probe);
        when(found.next()).thenReturn(true);
        when(preparedStatement.executeUpdate()).thenReturn(1);

        assertTrue(store.delete(TENANT, CONNECTION, PRINCIPAL));
        assertTrue(store.delete(TENANT, CONNECTION, PRINCIPAL));

        // the table, then the columns later releases added to it: every insert names
        // the org
        verify(probe, times(3)).setString(1, "connection_grants");
        verify(probe).setString(2, "credential_binding");
        verify(probe).setString(2, "org_id");
        verify(statement, times(1)).execute(anyString());
        verify(found, times(3)).close();
        verify(probe, times(3)).close();
    }

    @Test
    @DisplayName("a failed schema creation still surfaces when the catalogue check itself fails")
    void schemaFailureWithAFailedTableCheckThrows() throws Exception {
        when(statement.execute(anyString())).thenThrow(new SQLException("permission denied for schema public"));
        when(connection.prepareStatement(argThat(sql -> sql != null && sql.contains("to_regclass"))))
                .thenThrow(new SQLException("connection lost"));

        assertThrows(IllegalStateException.class, () -> store.delete(TENANT, CONNECTION, PRINCIPAL));
        verify(preparedStatement, never()).executeUpdate();
        // the probe's connection is closed although preparing its statement failed
        verify(connection, times(2)).close();
    }

    @ParameterizedTest
    @ValueSource(strings = {"alice\u0000", "alice\uD800", "alice\uDC00"})
    @DisplayName("a principal PostgreSQL cannot store as given is refused, never folded onto the U+FFFD principal's row")
    void principalThatWouldBeNormalisedNeverReachesTheDatabase(String lossy) throws Exception {
        var grant = grant();
        grant.setPrincipal(lossy);

        assertThrows(IllegalArgumentException.class, () -> store.upsert(grant));
        assertTrue(store.find(TENANT, CONNECTION, lossy).isEmpty());
        assertFalse(store.claimRefresh(TENANT, CONNECTION, lossy, CLAIMANT, LEASE));
        assertFalse(store.completeRefresh(grant, 1L, "iv-kept", CLAIMANT));
        assertDoesNotThrow(() -> store.releaseRefresh(TENANT, CONNECTION, lossy, CLAIMANT));
        assertFalse(store.delete(TENANT, CONNECTION, lossy));
        assertFalse(store.deleteIfSealedWith(TENANT, CONNECTION, lossy, "iv-access"));
        assertTrue(store.findByPrincipal(TENANT, lossy).isEmpty());
        assertTrue(store.findAllByPrincipal(lossy).isEmpty());
        assertEquals(0, store.deleteAllByPrincipal(lossy));
        assertFalse(store.updateSealedTokens(grant, 1L, "iv-access"));

        // the sanitising data source would have bound "alice" + U+FFFD - another
        // principal's key - for every one of these
        verify(connection, never()).prepareStatement(anyString());
    }

    @Test
    @DisplayName("a principal that already contains U+FFFD is stored and found as it is")
    void principalWithALiteralReplacementCharacterIsUsedAsGiven() throws Exception {
        String literal = "alice\uFFFD";
        when(preparedStatement.executeUpdate()).thenReturn(1);
        var grant = grant();
        grant.setPrincipal(literal);

        store.upsert(grant);
        assertTrue(store.delete(TENANT, CONNECTION, literal));

        verify(preparedStatement, times(2)).setString(3, literal);
    }

    @Test
    @DisplayName("find maps every column of a populated row")
    void findMapsAFullyPopulatedRow() throws Exception {
        stubFullRow();

        Optional<ConnectionGrant> found = store.find(TENANT, CONNECTION, PRINCIPAL);

        assertTrue(found.isPresent());
        var grant = found.get();
        assertEquals("grant-1", grant.getId());
        assertEquals(TENANT, grant.getTenantId());
        assertEquals(CONNECTION, grant.getConnectionName());
        assertEquals(PRINCIPAL, grant.getPrincipal());
        assertEquals("cipher-access", grant.getEncryptedAccessToken());
        assertEquals("iv-access", grant.getAccessTokenIv());
        assertEquals("cipher-refresh", grant.getEncryptedRefreshToken());
        assertEquals("iv-refresh", grant.getRefreshTokenIv());
        assertEquals("dek-7", grant.getDekId(), "without the dekId the ciphertext cannot be opened with the right generation");
        assertEquals(EXPIRES_AT, grant.getExpiresAt());
        assertEquals(List.of("read", "write"), grant.getScopes());
        assertEquals(ConnectionGrant.Status.EXPIRED, grant.getStatus());
        assertEquals(CREATED_AT, grant.getCreatedAt());
        assertEquals(UPDATED_AT, grant.getUpdatedAt());
        assertEquals(LAST_REFRESH_AT, grant.getLastRefreshAt());
        assertEquals(11L, grant.getVersion(), "the version is what a later CAS is spent against");
        assertEquals(CLAIMANT, grant.getRefreshInProgress());
        assertEquals(LEASE_EXPIRES_AT, grant.getRefreshLeaseExpiresAt());
        assertEquals(BINDING, grant.getCredentialBinding(), "without the binding every stored token is renewed on its next use");
    }

    @Test
    @DisplayName("find binds the tenant, connection and principal that key a grant")
    void findBindsTheFullKey() throws Exception {
        stubFullRow();

        store.find(TENANT, CONNECTION, PRINCIPAL);

        verify(preparedStatement).setString(1, TENANT);
        verify(preparedStatement).setString(2, CONNECTION);
        verify(preparedStatement).setString(3, PRINCIPAL);
        assertTrue(capturedSql().contains("WHERE tenant_id = ? AND connection_name = ? AND principal = ?"),
                "a predicate missing the tenant would hand one tenant another tenant's tokens");
        verify(resultSet).close();
    }

    @Test
    @DisplayName("find returns empty when the principal never connected")
    void findReturnsEmptyWhenNoRowMatches() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(false);

        assertTrue(store.find(TENANT, CONNECTION, PRINCIPAL).isEmpty());
        verify(resultSet).close();
        verify(preparedStatement).close();
    }

    @Test
    @DisplayName("find treats a null status column as active and leaves absent timestamps null")
    void findDefaultsAnAbsentStatusToActive() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true, false);
        when(resultSet.getString("id")).thenReturn("grant-1");

        var grant = store.find(TENANT, CONNECTION, PRINCIPAL).orElseThrow();

        assertEquals(ConnectionGrant.Status.ACTIVE, grant.getStatus(), "a row written before the status column existed must still resolve");
        assertNull(grant.getExpiresAt());
        assertNull(grant.getCreatedAt());
        assertNull(grant.getUpdatedAt());
        assertNull(grant.getLastRefreshAt());
        assertNull(grant.getRefreshLeaseExpiresAt());
        assertNull(grant.getScopes());
    }

    @Test
    @DisplayName("find yields null scopes when the column holds only whitespace")
    void findReturnsNullScopesForABlankColumn() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true, false);
        when(resultSet.getString("scopes")).thenReturn("   ");

        assertNull(store.find(TENANT, CONNECTION, PRINCIPAL).orElseThrow().getScopes());
    }

    @Test
    @DisplayName("find yields null scopes rather than failing when the stored json is malformed")
    void findReturnsNullScopesForMalformedJson() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true, false);
        when(resultSet.getString("scopes")).thenReturn("{not json");
        when(resultSet.getString("encrypted_access_token")).thenReturn("cipher-access");

        var grant = store.find(TENANT, CONNECTION, PRINCIPAL).orElseThrow();

        assertNull(grant.getScopes());
        assertEquals("cipher-access", grant.getEncryptedAccessToken(), "an unreadable scope list must not cost the caller its usable token");
    }

    @Test
    @DisplayName("find wraps a database failure with its cause intact")
    void findWrapsSqlException() throws Exception {
        var boom = new SQLException("connection reset");
        when(preparedStatement.executeQuery()).thenThrow(boom);

        assertWraps("Failed to read connection grant", boom, () -> store.find(TENANT, CONNECTION, PRINCIPAL));
    }

    @Test
    @DisplayName("upsert binds every column of the grant it was handed")
    void upsertBindsEveryColumn() throws Exception {
        var grant = grant();
        grant.setStatus(ConnectionGrant.Status.EXPIRED);

        store.upsert(grant);

        verify(preparedStatement).setString(1, TENANT);
        verify(preparedStatement).setString(2, CONNECTION);
        verify(preparedStatement).setString(3, PRINCIPAL);
        verify(preparedStatement).setString(4, "cipher-access");
        verify(preparedStatement).setString(5, "iv-access");
        verify(preparedStatement).setString(6, "cipher-refresh");
        verify(preparedStatement).setString(7, "iv-refresh");
        verify(preparedStatement).setString(8, "dek-7");
        verify(preparedStatement).setTimestamp(eq(9), eq(Timestamp.from(EXPIRES_AT)), utc());
        verify(preparedStatement).setString(10, "[\"read\",\"write\"]");
        verify(preparedStatement).setString(11, "EXPIRED");
        verify(preparedStatement).setTimestamp(eq(12), eq(Timestamp.from(LAST_REFRESH_AT)), utc());
        verify(preparedStatement).setString(13, BINDING);
        verify(preparedStatement).executeUpdate();
        assertTrue(capturedSql().contains("ON CONFLICT (tenant_id, connection_name, principal) DO UPDATE SET"),
                "without the conflict clause a reconnect inserts a duplicate grant instead of replacing the old tokens");
    }

    @Test
    @DisplayName("upsert falls back to active when the grant carries no status")
    void upsertDefaultsANullStatusToActive() throws Exception {
        var grant = grant();
        grant.setStatus(null);

        store.upsert(grant);

        verify(preparedStatement).setString(11, "ACTIVE");
    }

    @Test
    @DisplayName("upsert writes sql nulls for an absent expiry, refresh time and scope list")
    void upsertWritesNullsForAbsentOptionalValues() throws Exception {
        var grant = grant();
        grant.setExpiresAt(null);
        grant.setLastRefreshAt(null);
        grant.setScopes(null);

        store.upsert(grant);

        verify(preparedStatement).setTimestamp(eq(9), isNull(), utc());
        verify(preparedStatement).setString(10, null);
        verify(preparedStatement).setTimestamp(eq(12), isNull(), utc());
    }

    @Test
    @DisplayName("upsert stores a null scope list when the scopes cannot be serialised")
    void upsertStoresNullScopesWhenSerialisationFails() throws Exception {
        var grant = grant();
        grant.setScopes(unserialisableScopes());

        store.upsert(grant);

        verify(preparedStatement).setString(10, null);
        verify(preparedStatement).setString(4, "cipher-access");
        verify(preparedStatement).executeUpdate();
    }

    @Test
    @DisplayName("upsert wraps a database failure with its cause intact")
    void upsertWrapsSqlException() throws Exception {
        var boom = new SQLException("deadlock detected");
        when(preparedStatement.executeUpdate()).thenThrow(boom);

        assertWraps("Failed to write connection grant", boom, () -> store.upsert(grant()));
    }

    @Test
    @DisplayName("claimRefresh reports success when the conditional update took the lease")
    void claimRefreshReturnsTrueWhenTheLeaseWasTaken() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);

        assertTrue(store.claimRefresh(TENANT, CONNECTION, PRINCIPAL, CLAIMANT, LEASE));

        verify(preparedStatement).setString(1, CLAIMANT);
        verify(preparedStatement).setLong(2, 60_000L);
        verify(preparedStatement).setString(3, TENANT);
        verify(preparedStatement).setString(4, CONNECTION);
        verify(preparedStatement).setString(5, PRINCIPAL);
        assertTrue(capturedSql().contains("refresh_in_progress IS NULL OR refresh_lease_expires_at < (CURRENT_TIMESTAMP AT TIME ZONE 'UTC')"),
                "the free-lease predicate is what makes the claim atomic; a read-then-write lets two replicas both win");
        assertTrue(capturedSql().contains("version = version + 1"),
                "the claim advances the version, the claim generation, so a former claimant's version-guarded writes miss");
    }

    @Test
    @DisplayName("claimRefresh writes and compares the lease expiry by the database clock, binding only the lease duration")
    void claimRefreshUsesTheDatabaseClockOnBothSides() throws Exception {
        // An expiry stamped by the claimant JVM's clock and compared on a contender
        // JVM's clock frees a live lease early by the skew between the two replicas:
        // a second refresh while the claimant is still in flight, the double refresh
        // the claim exists to prevent. One clock — the database's — on both sides,
        // and the same kind of timestamp on both sides, so no session time zone can
        // shift one relative to the other.
        when(preparedStatement.executeUpdate()).thenReturn(1);

        store.claimRefresh(TENANT, CONNECTION, PRINCIPAL, CLAIMANT, LEASE);

        String sql = capturedSql();
        assertTrue(sql.contains("refresh_lease_expires_at = (CURRENT_TIMESTAMP AT TIME ZONE 'UTC') + (? * INTERVAL '1 millisecond')"),
                "the expiry is written as database-now plus the bound duration: " + sql);
        assertTrue(sql.contains("refresh_lease_expires_at < (CURRENT_TIMESTAMP AT TIME ZONE 'UTC')"),
                "and compared with database-now, in the same kind of timestamp: " + sql);
        verify(preparedStatement, never()).setTimestamp(anyInt(), any());
        verify(preparedStatement, never()).setTimestamp(anyInt(), any(), any());
    }

    @Test
    @DisplayName("claimRefresh reports failure when another replica already holds the lease")
    void claimRefreshReturnsFalseWhenTheLeaseIsHeld() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(0);

        assertFalse(store.claimRefresh(TENANT, CONNECTION, PRINCIPAL, CLAIMANT, LEASE),
                "reporting a lost race as won sends a second token request and rotates the winner's refresh token away");
    }

    @Test
    @DisplayName("claimRefresh refuses a missing or non-positive lease rather than writing one nobody can reclaim")
    void claimRefreshRefusesAnUnusableLease() throws Exception {
        // A missing expiry is not a shorter lease, it is a permanent one: the claim
        // predicate asks whether the lease has expired, and `NULL <
        // CURRENT_TIMESTAMP` is NULL rather than true, so the row could never be
        // claimed again and refresh for that grant would be wedged for good.
        assertThrows(IllegalArgumentException.class, () -> store.claimRefresh(TENANT, CONNECTION, PRINCIPAL, CLAIMANT, null));
        assertThrows(IllegalArgumentException.class, () -> store.claimRefresh(TENANT, CONNECTION, PRINCIPAL, CLAIMANT, Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> store.claimRefresh(TENANT, CONNECTION, PRINCIPAL, CLAIMANT, Duration.ofMillis(-1)));

        verify(preparedStatement, never()).executeUpdate();
    }

    @Test
    @DisplayName("claimRefresh wraps a database failure with its cause intact")
    void claimRefreshWrapsSqlException() throws Exception {
        var boom = new SQLException("lock timeout");
        when(preparedStatement.executeUpdate()).thenThrow(boom);

        assertWraps("Failed to claim a refresh lease", boom, () -> store.claimRefresh(TENANT, CONNECTION, PRINCIPAL, CLAIMANT, LEASE));
    }

    @Test
    @DisplayName("renewRefreshClaim renews only its own claim at the version it read, on the database clock, and writes nothing else")
    void renewRefreshClaimIsFencedAndTouchesOnlyTheLease() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);

        assertTrue(store.renewRefreshClaim(TENANT, CONNECTION, PRINCIPAL, CLAIMANT, 7L, LEASE));

        verify(preparedStatement).setLong(1, 60_000L);
        verify(preparedStatement).setString(2, TENANT);
        verify(preparedStatement).setString(3, CONNECTION);
        verify(preparedStatement).setString(4, PRINCIPAL);
        verify(preparedStatement).setLong(5, 7L);
        verify(preparedStatement).setString(6, CLAIMANT);
        String sql = capturedSql();
        assertTrue(sql.contains("SET refresh_lease_expires_at = (CURRENT_TIMESTAMP AT TIME ZONE 'UTC') + (? * INTERVAL '1 millisecond')"), sql);
        assertTrue(sql.contains("AND version = ? AND refresh_in_progress = ?"),
                "a claimant whose lease was taken over must not send the refresh token its successor sends: " + sql);
        assertFalse(sql.contains("version = version + 1"), "nothing the row holds changed: " + sql);
        verify(preparedStatement, never()).setTimestamp(anyInt(), any());
        verify(preparedStatement, never()).setTimestamp(anyInt(), any(), any());
    }

    @Test
    @DisplayName("renewRefreshClaim reports a lost claim, refuses an unusable lease and wraps a database failure")
    void renewRefreshClaimMissesValidatesAndWraps() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(0);
        assertFalse(store.renewRefreshClaim(TENANT, CONNECTION, PRINCIPAL, CLAIMANT, 7L, LEASE));

        assertThrows(IllegalArgumentException.class, () -> store.renewRefreshClaim(TENANT, CONNECTION, PRINCIPAL, CLAIMANT, 7L, null));
        assertThrows(IllegalArgumentException.class, () -> store.renewRefreshClaim(TENANT, CONNECTION, PRINCIPAL, CLAIMANT, 7L, Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> store.renewRefreshClaim(TENANT, CONNECTION, PRINCIPAL, null, 7L, LEASE));

        var boom = new SQLException("lock timeout");
        when(preparedStatement.executeUpdate()).thenThrow(boom);
        assertWraps("Failed to renew a refresh lease", boom, () -> store.renewRefreshClaim(TENANT, CONNECTION, PRINCIPAL, CLAIMANT, 7L, LEASE));
    }

    @Test
    @DisplayName("deleteIfClaimed deletes only under the claim, at the version, with the IV, in one statement")
    void deleteIfClaimedMatchesTheClaimTheVersionAndTheIv() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);

        assertTrue(store.deleteIfClaimed(TENANT, CONNECTION, PRINCIPAL, CLAIMANT, 8L, "iv-kept"));

        verify(preparedStatement).setString(1, TENANT);
        verify(preparedStatement).setString(2, CONNECTION);
        verify(preparedStatement).setString(3, PRINCIPAL);
        verify(preparedStatement).setString(4, CLAIMANT);
        verify(preparedStatement).setLong(5, 8L);
        verify(preparedStatement).setString(6, "iv-kept");
        String sql = capturedSql();
        assertTrue(sql.contains("refresh_in_progress = ? AND version = ?") && sql.contains("AND access_token_iv = ?"),
                "the IV alone would delete the row a successor claimed and has not written yet: " + sql);
    }

    @Test
    @DisplayName("deleteIfClaimed reports a miss, and a null claim or IV sends no statement")
    void deleteIfClaimedMissesAndRefusesNulls() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(0);
        assertFalse(store.deleteIfClaimed(TENANT, CONNECTION, PRINCIPAL, CLAIMANT, 8L, "iv-kept"));

        assertFalse(store.deleteIfClaimed(TENANT, CONNECTION, PRINCIPAL, null, 8L, "iv-kept"));
        assertFalse(store.deleteIfClaimed(TENANT, CONNECTION, PRINCIPAL, CLAIMANT, 8L, null));
        verify(preparedStatement, times(1)).executeUpdate();
    }

    @Test
    @DisplayName("find reads every timestamp back as the UTC wall clock it was written in")
    void findReadsEveryTimestampAsUtc() throws Exception {
        stubFullRow();

        store.find(TENANT, CONNECTION, PRINCIPAL);

        // Read in this JVM's zone, each would be off by the zone's offset on any
        // replica not running in UTC — an access token refreshed hours early, or a
        // dead one served as live.
        for (String column : List.of("expires_at", "created_at", "updated_at", "last_refresh_at", "refresh_lease_expires_at")) {
            verify(resultSet).getTimestamp(eq(column), utc());
        }
        verify(resultSet, never()).getTimestamp(anyString());
    }

    @Test
    @DisplayName("every write binds its timestamps, and stamps the database clock, as a UTC wall clock")
    void everyWriteStampsAUtcWallClock() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);

        store.upsert(grant());
        store.completeRefresh(grant(), 7L, "iv-kept", CLAIMANT);
        store.claimRefresh(TENANT, CONNECTION, PRINCIPAL, CLAIMANT, LEASE);

        verify(preparedStatement, never()).setTimestamp(anyInt(), any());
        // CURRENT_TIMESTAMP is a TIMESTAMPTZ; stored into a TIMESTAMP column it is cast
        // through the session's zone, which the driver takes from the JVM's.
        ArgumentCaptor<String> ddl = ArgumentCaptor.forClass(String.class);
        verify(statement, atLeastOnce()).execute(ddl.capture());
        List<String> dml = storeSql();
        assertEquals(3, dml.size(), "statements prepared: " + dml);
        Pattern sessionZoneClock = Pattern.compile("CURRENT_TIMESTAMP(?! AT TIME ZONE 'UTC')");
        for (String sql : Stream.concat(ddl.getAllValues().stream(), dml.stream()).toList()) {
            assertFalse(sessionZoneClock.matcher(sql).find(), "a database-clock stamp in the session's zone: " + sql);
        }
        assertTrue(dml.getFirst().contains("created_at"),
                "the insert names created_at, so the column default — which an existing table keeps — never stamps it: "
                        + dml.getFirst());
    }

    @Test
    @DisplayName("completeRefresh stores a grant with no status as ACTIVE rather than throwing")
    void completeRefreshDefaultsAMissingStatus() throws Exception {
        // upsert defaulted a null status and this path dereferenced it, so one
        // grant was storable through one write path and fatal through the other
        // — and this is the path that runs after a successful token refresh,
        // where throwing discards the token the provider just issued.
        when(preparedStatement.executeUpdate()).thenReturn(1);
        var grant = grant();
        grant.setStatus(null);

        assertTrue(store.completeRefresh(grant, 7L, "iv-kept", CLAIMANT));

        verify(preparedStatement).setString(8, "ACTIVE");
    }

    @Test
    @DisplayName("completeRefresh reports success when the version guard still held")
    void completeRefreshReturnsTrueWhenTheGuardHeld() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);

        assertTrue(store.completeRefresh(grant(), 7L, "iv-kept", CLAIMANT));

        verify(preparedStatement).setString(1, "cipher-access");
        verify(preparedStatement).setString(2, "iv-access");
        verify(preparedStatement).setString(3, "cipher-refresh");
        verify(preparedStatement).setString(4, "iv-refresh");
        verify(preparedStatement).setString(5, "dek-7");
        verify(preparedStatement).setTimestamp(eq(6), eq(Timestamp.from(EXPIRES_AT)), utc());
        verify(preparedStatement).setString(7, "[\"read\",\"write\"]");
        verify(preparedStatement).setString(8, "ACTIVE");
        verify(preparedStatement).setString(9, BINDING);
        verify(preparedStatement).setString(10, TENANT);
        verify(preparedStatement).setString(11, CONNECTION);
        verify(preparedStatement).setString(12, PRINCIPAL);
        verify(preparedStatement).setLong(13, 7L);
        verify(preparedStatement).setString(14, CLAIMANT);
        verify(preparedStatement).setString(15, "iv-kept");

        String sql = capturedSql();
        assertTrue(sql.contains("refresh_in_progress = NULL, refresh_lease_expires_at = NULL"),
                "finishing a refresh releases the claim the WHERE clause proved is its own: " + sql);
        assertTrue(sql.contains("version = version + 1"), "a refresh that leaves the version alone lets a stale writer win afterwards");
        assertTrue(sql.contains("AND version = ?"));
    }

    @Test
    @DisplayName("completeRefresh lands only under this claim, with its lease unexpired by the database clock, on the access token kept")
    void completeRefreshIsFencedByTheLiveClaimAndTheKeptToken() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);

        store.completeRefresh(grant(), 7L, "iv-kept", CLAIMANT);

        String sql = capturedSql();
        assertTrue(sql.contains("AND refresh_in_progress = ?"), "a former claimant's bind must not land once a successor claimed: " + sql);
        assertTrue(sql.contains("AND refresh_lease_expires_at > (CURRENT_TIMESTAMP AT TIME ZONE 'UTC')"),
                "nor once its lease ran out, judged by the clock that wrote it: " + sql);
        assertTrue(sql.contains("AND access_token_iv IS NOT DISTINCT FROM ?"),
                "a DEK re-seal does not advance the version; the bind must not write the ciphertext it replaced back: " + sql);
        assertFalse(sql.contains("CASE"), "a miss writes nothing, so nothing is conditional inside the SET: " + sql);
    }

    @Test
    @DisplayName("storeRefreshedHoldingClaim lands only under its own claim, keeps it and renews its lease from the database clock")
    void storeRefreshedHoldingClaimRenewsOnlyItsOwnLease() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);

        assertTrue(store.storeRefreshedHoldingClaim(grant(), 7L, CLAIMANT, LEASE));

        verify(preparedStatement).setLong(10, LEASE.toMillis());
        verify(preparedStatement).setLong(14, 7L);
        verify(preparedStatement).setString(15, CLAIMANT);
        String sql = capturedSql();
        assertFalse(sql.contains("refresh_in_progress = NULL"), "the claim is held, not released");
        assertTrue(sql.contains("refresh_lease_expires_at = (CURRENT_TIMESTAMP AT TIME ZONE 'UTC') + (? * INTERVAL '1 millisecond')"), sql);
        assertTrue(sql.contains("AND refresh_in_progress = ?"),
                "only the claim's holder: a former claimant whose lease was taken over writes nothing: " + sql);
    }

    @Test
    @DisplayName("storeRefreshedHoldingClaim refuses an unusable lease and a missing claim before touching the row")
    void storeRefreshedHoldingClaimValidatesFirst() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> store.storeRefreshedHoldingClaim(grant(), 7L, CLAIMANT, null));
        assertThrows(IllegalArgumentException.class, () -> store.storeRefreshedHoldingClaim(grant(), 7L, CLAIMANT, Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> store.storeRefreshedHoldingClaim(grant(), 7L, null, LEASE));
        assertThrows(IllegalArgumentException.class, () -> store.completeRefresh(grant(), 7L, "iv-kept", null));

        verify(preparedStatement, never()).executeUpdate();
    }

    @Test
    @DisplayName("completeRefresh reports failure when the version moved on under it")
    void completeRefreshReturnsFalseWhenTheGuardWasLost() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(0);

        assertFalse(store.completeRefresh(grant(), 7L, "iv-kept", CLAIMANT),
                "a lost guard means somebody else already finished; claiming otherwise would report a token that never landed");
    }

    @Test
    @DisplayName("completeRefresh wraps a database failure with its cause intact")
    void completeRefreshWrapsSqlException() throws Exception {
        var boom = new SQLException("could not serialize access");
        when(preparedStatement.executeUpdate()).thenThrow(boom);

        assertWraps("Failed to complete a refresh", boom, () -> store.completeRefresh(grant(), 7L, "iv-kept", CLAIMANT));
    }

    @Test
    @DisplayName("releaseRefresh clears only a lease the caller itself holds")
    void releaseRefreshClearsOnlyItsOwnClaim() throws Exception {
        store.releaseRefresh(TENANT, CONNECTION, PRINCIPAL, CLAIMANT);

        verify(preparedStatement).setString(1, TENANT);
        verify(preparedStatement).setString(2, CONNECTION);
        verify(preparedStatement).setString(3, PRINCIPAL);
        verify(preparedStatement).setString(4, CLAIMANT);
        verify(preparedStatement).executeUpdate();
        assertTrue(capturedSql().contains("AND refresh_in_progress = ?"),
                "without the claimant predicate a failed replica would free a lease a healthy one is still using");
    }

    @Test
    @DisplayName("releaseRefresh swallows a database failure instead of failing the caller")
    void releaseRefreshSwallowsSqlException() throws Exception {
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("connection reset"));

        // A lease that cannot be released simply waits out its expiry, which is a
        // delay; propagating here would turn that delay into a failed refresh.
        assertDoesNotThrow(() -> store.releaseRefresh(TENANT, CONNECTION, PRINCIPAL, CLAIMANT));
        verify(preparedStatement).setString(4, CLAIMANT);
    }

    @Test
    @DisplayName("delete reports true when a grant was actually removed")
    void deleteReturnsTrueWhenARowWasRemoved() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);

        assertTrue(store.delete(TENANT, CONNECTION, PRINCIPAL));

        verify(preparedStatement).setString(1, TENANT);
        verify(preparedStatement).setString(2, CONNECTION);
        verify(preparedStatement).setString(3, PRINCIPAL);
        assertTrue(capturedSql().contains("DELETE FROM connection_grants WHERE tenant_id = ? AND connection_name = ? AND principal = ?"),
                "a delete that drops the principal from the predicate disconnects every user of the connection, not the one who asked");
    }

    @Test
    @DisplayName("delete reports false when there was nothing to disconnect")
    void deleteReturnsFalseWhenNothingMatched() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(0);

        assertFalse(store.delete(TENANT, CONNECTION, PRINCIPAL));
    }

    @Test
    @DisplayName("deleteIfSealedWith adds the IV of the write being taken back to the predicate")
    void deleteIfSealedWithAlsoMatchesTheIv() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);

        assertTrue(store.deleteIfSealedWith(TENANT, CONNECTION, PRINCIPAL, "iv-access"));

        verify(preparedStatement).setString(1, TENANT);
        verify(preparedStatement).setString(2, CONNECTION);
        verify(preparedStatement).setString(3, PRINCIPAL);
        verify(preparedStatement).setString(4, "iv-access");
        assertTrue(capturedSql().contains(
                "DELETE FROM connection_grants WHERE tenant_id = ? AND connection_name = ? AND principal = ? AND access_token_iv = ?"),
                "without the IV a callback taking back its grant deletes a later link that replaced it");
    }

    @Test
    @DisplayName("deleteIfSealedWith reports false when the row was already replaced")
    void deleteIfSealedWithReturnsFalseWhenNothingMatched() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(0);

        assertFalse(store.deleteIfSealedWith(TENANT, CONNECTION, PRINCIPAL, "iv-of-an-older-write"));
    }

    @Test
    @DisplayName("deleteIfSealedWith with a null IV names no write and runs no statement")
    void deleteIfSealedWithNullIvDeletesNothing() throws Exception {
        assertFalse(store.deleteIfSealedWith(TENANT, CONNECTION, PRINCIPAL, null));

        verify(preparedStatement, never()).executeUpdate();
    }

    @Test
    @DisplayName("delete wraps a database failure with its cause intact")
    void deleteWrapsSqlException() throws Exception {
        var boom = new SQLException("relation does not exist");
        when(preparedStatement.executeUpdate()).thenThrow(boom);

        assertWraps("Failed to delete a connection grant", boom, () -> store.delete(TENANT, CONNECTION, PRINCIPAL));
    }

    @Test
    @DisplayName("deleteByConnection returns how many grants the connection took with it")
    void deleteByConnectionReturnsTheRowCount() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(3);

        assertEquals(3, store.deleteByConnection(TENANT, CONNECTION));

        verify(preparedStatement).setString(1, TENANT);
        verify(preparedStatement).setString(2, CONNECTION);
        verify(preparedStatement, times(2)).setString(anyInt(), anyString());
        assertTrue(capturedSql().contains("WHERE tenant_id = ? AND connection_name = ?"),
                "a delete keyed on the connection alone would wipe every tenant's grants for that name");
    }

    @Test
    @DisplayName("deleteByConnection returns zero when the connection held no grants")
    void deleteByConnectionReturnsZeroWhenNothingMatched() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(0);

        assertEquals(0, store.deleteByConnection(TENANT, CONNECTION));
    }

    @Test
    @DisplayName("deleteByConnection wraps a database failure with its cause intact")
    void deleteByConnectionWrapsSqlException() throws Exception {
        var boom = new SQLException("statement timeout");
        when(preparedStatement.executeUpdate()).thenThrow(boom);

        assertWraps("Failed to delete connection grants", boom, () -> store.deleteByConnection(TENANT, CONNECTION));
    }

    @Test
    @DisplayName("findByPrincipal returns one grant per row")
    void findByPrincipalReturnsEveryRow() throws Exception {
        stubTwoRows();

        List<ConnectionGrant> grants = store.findByPrincipal(TENANT, PRINCIPAL);

        assertEquals(2, grants.size());
        assertEquals("grant-1", grants.get(0).getId());
        assertEquals("jira", grants.get(0).getConnectionName());
        assertEquals(ConnectionGrant.Status.ACTIVE, grants.get(0).getStatus());
        assertEquals(3L, grants.get(0).getVersion());
        assertEquals("grant-2", grants.get(1).getId());
        assertEquals("slack", grants.get(1).getConnectionName());
        assertEquals(ConnectionGrant.Status.REVOKED, grants.get(1).getStatus(),
                "collapsing rows onto the first one would show a revoked account as still linked");
        assertEquals(9L, grants.get(1).getVersion());

        verify(preparedStatement).setString(1, TENANT);
        verify(preparedStatement).setString(2, PRINCIPAL);
        verify(resultSet).close();
    }

    @Test
    @DisplayName("findByPrincipal returns an empty list when the principal has linked nothing")
    void findByPrincipalReturnsEmptyList() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(false);

        assertTrue(store.findByPrincipal(TENANT, PRINCIPAL).isEmpty());
        verify(resultSet).close();
    }

    @Test
    @DisplayName("findByPrincipal wraps a database failure with its cause intact")
    void findByPrincipalWrapsSqlException() throws Exception {
        var boom = new SQLException("connection reset");
        when(preparedStatement.executeQuery()).thenThrow(boom);

        assertWraps("Failed to list connection grants", boom, () -> store.findByPrincipal(TENANT, PRINCIPAL));
    }

    @Test
    @DisplayName("findByTenant returns every grant in the tenant, keyed on the tenant alone")
    void findByTenantReturnsEveryRow() throws Exception {
        stubTwoRows();

        List<ConnectionGrant> grants = store.findByTenant(TENANT);

        assertEquals(2, grants.size());
        assertEquals("grant-1", grants.get(0).getId());
        assertEquals("grant-2", grants.get(1).getId());
        assertEquals(3L, grants.get(0).getVersion(), "the rotation sweep spends this version on its re-seal guard");
        assertEquals(9L, grants.get(1).getVersion());

        verify(preparedStatement).setString(1, TENANT);
        verify(preparedStatement, times(1)).setString(anyInt(), anyString());
    }

    @Test
    @DisplayName("findByTenant returns an empty list for a tenant with no grants")
    void findByTenantReturnsEmptyList() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(false);

        assertTrue(store.findByTenant(TENANT).isEmpty());
        verify(resultSet).close();
    }

    @Test
    @DisplayName("findByTenant wraps a database failure with a message of its own")
    void findByTenantWrapsSqlException() throws Exception {
        var boom = new SQLException("out of memory");
        when(preparedStatement.executeQuery()).thenThrow(boom);

        // Deliberately not the same wording as findByPrincipal: the tenant-wide read is
        // the rotation sweep, and telling the two apart in a log matters.
        assertWraps("Failed to list connection grants for tenant", boom, () -> store.findByTenant(TENANT));
    }

    @Test
    @DisplayName("updateSealedTokens reports success and rewrites only the ciphertext columns and the binding tied to them")
    void updateSealedTokensReturnsTrueWhenTheGuardHeld() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);

        assertTrue(store.updateSealedTokens(grant(), 4L, "iv-read"));

        verify(preparedStatement).setString(1, "cipher-access");
        verify(preparedStatement).setString(2, "iv-access");
        verify(preparedStatement).setString(3, "cipher-refresh");
        verify(preparedStatement).setString(4, "iv-refresh");
        verify(preparedStatement).setString(5, "dek-7");
        verify(preparedStatement).setString(6, BINDING);
        verify(preparedStatement).setString(7, TENANT);
        verify(preparedStatement).setString(8, CONNECTION);
        verify(preparedStatement).setString(9, PRINCIPAL);
        verify(preparedStatement).setLong(10, 4L);
        verify(preparedStatement).setString(11, "iv-read");

        String sql = capturedSql();
        assertTrue(sql.contains("AND access_token_iv IS NOT DISTINCT FROM ?"),
                "the version alone does not tell a grant from one linked again after a disconnect");
        assertTrue(sql.contains("AND version = ?"), "without the version predicate a re-seal overwrites a token a refresh has just written");
        assertFalse(sql.contains("version = version + 1"), "bumping the version would fail the CAS of a refresh that has nothing wrong with it");
        assertFalse(sql.contains("refresh_in_progress"), "touching a lease it does not own would reopen the double-refresh window");
        assertFalse(sql.contains("updated_at"), "a rotation is not a grant update and must not look like one");
        assertTrue(sql.startsWith("UPDATE"), "a conditional write must never be an upsert, or a revoked grant is resurrected");
    }

    @Test
    @DisplayName("updateSealedTokens reports failure when the version moved on under it")
    void updateSealedTokensReturnsFalseWhenTheGuardWasLost() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(0);

        assertFalse(store.updateSealedTokens(grant(), 4L, "iv-read"),
                "a refresh that landed in between already sealed with the current dek, so the work is done rather than owed");
    }

    @Test
    @DisplayName("updateSealedTokens wraps a database failure with its cause intact")
    void updateSealedTokensWrapsSqlException() throws Exception {
        var boom = new SQLException("disk full");
        when(preparedStatement.executeUpdate()).thenThrow(boom);

        assertWraps("Failed to write re-sealed connection grant tokens", boom, () -> store.updateSealedTokens(grant(), 4L, "iv-read"));
    }

    @Test
    @DisplayName("countByStatus returns the counted rows for the requested status")
    void countByStatusReturnsTheCount() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getLong(1)).thenReturn(12L);

        assertEquals(12L, store.countByStatus(TENANT, ConnectionGrant.Status.REVOKED));

        verify(preparedStatement).setString(1, TENANT);
        verify(preparedStatement).setString(2, "REVOKED");
        verify(resultSet).close();
    }

    @Test
    @DisplayName("countByStatus returns zero when the count query yields no row at all")
    void countByStatusReturnsZeroWithoutARow() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(false);

        assertEquals(0L, store.countByStatus(TENANT, ConnectionGrant.Status.REFRESH_FAILED),
                "the gauge must read zero rather than blow up when the table is empty");
    }

    @Test
    @DisplayName("countByStatus wraps a database failure with its cause intact")
    void countByStatusWrapsSqlException() throws Exception {
        var boom = new SQLException("connection reset");
        when(preparedStatement.executeQuery()).thenThrow(boom);

        assertWraps("Failed to count connection grants", boom, () -> store.countByStatus(TENANT, ConnectionGrant.Status.ACTIVE));
    }

    @Test
    @DisplayName("countByConnection binds the tenant and the connection name and returns the count")
    void countByConnectionReturnsTheCount() throws Exception {
        // A stubbing expression on a mock acquires nothing, whichever form it takes.
        // What is worth asserting is that the store closes what it opens.
        doReturn(resultSet).when(preparedStatement).executeQuery();
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getLong(1)).thenReturn(3L);

        assertEquals(3L, store.countByConnection(TENANT, CONNECTION));

        verify(preparedStatement).setString(1, TENANT);
        verify(preparedStatement).setString(2, CONNECTION);
        verify(resultSet).close();
        assertEveryConnectionAndStatementClosed();
    }

    @Test
    @DisplayName("countByConnection wraps a database failure with its cause intact")
    void countByConnectionWrapsSqlException() throws Exception {
        var boom = new SQLException("connection reset");
        doThrow(boom).when(preparedStatement).executeQuery();

        assertWraps("Failed to count a connection's grants", boom, () -> store.countByConnection(TENANT, CONNECTION));
        // The query threw, so no ResultSet exists; the statement and connection that
        // do exist are still released.
        verify(preparedStatement).close();
        assertEveryConnectionAndStatementClosed();
    }
}
