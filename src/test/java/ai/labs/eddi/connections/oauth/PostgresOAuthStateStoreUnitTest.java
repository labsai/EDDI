/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.connections.oauth;

import ai.labs.eddi.datastore.postgres.PostgresSchemaTestSupport;

import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Calendar;
import java.util.List;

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
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The PostgreSQL half of the OAuth state store.
 * <p>
 * Two things are pinned here that no integration test would notice failing: the
 * exact predicate of the {@code UPDATE … RETURNING} — which is the only thing
 * making a state single-use — and that the lazy schema step never turns a
 * missing DDL grant into a broken account link.
 * {@link MongoOAuthStateStoreTest} pins the same guarantees on the other
 * backend.
 */
class PostgresOAuthStateStoreUnitTest {

    // Zero-entropy on purpose. A realistic-looking state value next to a constant
    // named TOKEN is the exact shape a credential scanner is built to flag, and a
    // single-use OAuth state is not a credential — any string does here.
    private static final String STATE_TOKEN = "state-aaaaaaaaaaaa";
    private static final String TENANT = "tenant-1";
    private static final String CONNECTION = "google-mail";
    private static final String CONNECTION_ID = "68a1b2c3d4e5f60718293a4b";
    private static final String PRINCIPAL = "user@example.com";
    private static final String VERIFIER = "verifier-abc";
    private static final String REDIRECT_URI = "https://eddi.example.com/connections/callback";
    private static final String RETURN_TO = "/manage/connections";
    private static final String NONCE_HASH = "nonce-sha256";

    private static final Instant CREATED_AT = Instant.parse("2026-08-22T10:00:00Z");
    private static final Instant EXPIRES_AT = CREATED_AT.plus(10, ChronoUnit.MINUTES);
    private static final Instant CONSUMED_AT = CREATED_AT.plus(30, ChronoUnit.SECONDS);

    /**
     * A minute of slack: enough that a slow CI box never fails, far too little for
     * a stale or hard-coded instant to pass.
     */
    private static final long CLOCK_TOLERANCE_MILLIS = 60_000L;

    @Mock
    private Instance<DataSource> dataSourceInstance;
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

    private PostgresOAuthStateStore store;
    private AutoCloseable mocks;

    @BeforeEach
    void setUp() throws Exception {
        mocks = MockitoAnnotations.openMocks(this);
        lenient().when(dataSourceInstance.get()).thenReturn(dataSource);
        lenient().when(dataSource.getConnection()).thenReturn(connection);
        lenient().when(connection.createStatement()).thenReturn(statement);
        lenient().when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);

        store = new PostgresOAuthStateStore(dataSourceInstance);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (mocks != null) {
            mocks.close();
        }
    }

    // ==================== schema ====================

    @Test
    @DisplayName("schema — the table, the retrofitted nonce and connection-id columns and the expiry index are created in that order")
    void createsSchemaOnFirstUse() throws Exception {
        store.deleteExpired();

        ArgumentCaptor<String> ddl = ArgumentCaptor.forClass(String.class);
        verify(statement, times(6)).execute(ddl.capture());
        List<String> executed = ddl.getAllValues();

        assertTrue(executed.get(0).contains("CREATE TABLE IF NOT EXISTS connection_oauth_states"), executed.get(0));
        // The ALTERs follow the CREATE because a deployment that predates browser
        // binding, or connection-id binding, already has the table; without them every
        // account link would fail on an insert naming a column that does not exist.
        assertTrue(executed.get(1).contains("ADD COLUMN IF NOT EXISTS nonce_hash"), executed.get(1));
        assertTrue(executed.get(2).contains("ADD COLUMN IF NOT EXISTS connection_id VARCHAR(255)"), executed.get(2));
        // Mailbox links (MAILBOX binding): nullable, so every older row reads as an
        // ordinary per-user link.
        assertTrue(executed.get(3).contains("ADD COLUMN IF NOT EXISTS mailbox_address"), executed.get(3));
        assertTrue(executed.get(4).contains("ADD COLUMN IF NOT EXISTS linker_email_hash"), executed.get(4));
        assertTrue(executed.get(5).contains("CREATE INDEX IF NOT EXISTS idx_oauth_state_expires"), executed.get(5));
        assertTrue(executed.get(0).contains("connection_id VARCHAR(255),"),
                "a fresh table carries the column too, nullable so a pre-existing row still maps: " + executed.get(0));

        // The primary key is what stops two rows sharing a state token, which would
        // let the same token be claimed twice and defeat single use outright.
        assertTrue(executed.get(0).contains("state VARCHAR(128) PRIMARY KEY"), executed.get(0));
        assertTrue(executed.get(0).contains("consumed_at TIMESTAMP"), "the redemption stamp is the single-use marker: " + executed.get(0));
        assertTrue(executed.get(0).contains("expires_at TIMESTAMP NOT NULL"),
                "a nullable expiry would be a state that never times out: " + executed.get(0));
        assertFalse(executed.get(0).matches("(?s).*CURRENT_TIMESTAMP(?! AT TIME ZONE 'UTC').*"),
                "a column default stamps a UTC wall clock too, not the session zone's: " + executed.get(0));
    }

    @Test
    @DisplayName("schema — a successful initialisation is not repeated on later calls")
    void schemaInitialisesOnce() throws Exception {
        store.deleteExpired();
        store.deleteExpired();
        store.deleteExpired();

        // Three DDL round trips per swept hour would be pure waste; the volatile flag
        // is what keeps the cost to one per JVM.
        verify(connection, times(1)).createStatement();
        verify(statement, times(6)).execute(anyString());
    }

    @Test
    @DisplayName("schema — a failed initialisation is retried on the next call rather than latched off")
    void schemaRetriesAfterFailure() throws Exception {
        // The flag is only set inside the try, so a transient failure — a lock on the
        // table during a rolling deploy, say — leaves the next call free to retry
        // instead of running forever against a table that was never created.
        doThrow(new SQLException("could not obtain lock on relation")).doReturn(true).when(statement).execute(anyString());

        assertThrows(IllegalStateException.class, () -> store.deleteExpired());
        PostgresSchemaTestSupport.reset(); // the back-off between two calls is covered by PostgresSchemaTest
        store.deleteExpired();
        store.deleteExpired();

        verify(connection, times(2)).createStatement();
        verify(statement, times(7)).execute(anyString());
    }

    @Test
    @DisplayName("schema — an initialisation failure surfaces to the caller instead of being swallowed")
    void schemaFailureDoesNotAbortTheCall() throws Exception {
        // Carrying on only moved the failure to a later "relation does not exist" with
        // the
        // cause lost; every other PostgreSQL store already throws here.
        doThrow(new SQLException("permission denied for schema public")).when(connection).createStatement();

        assertThrows(IllegalStateException.class, () -> store.deleteExpired());
        verify(preparedStatement, never()).executeUpdate();
    }

    @Test
    @DisplayName("schema — a failed initialisation is not fatal when the table and its added columns exist (a role without DDL rights)")
    void schemaFailureWithTheTablePresentProceeds() throws Exception {
        when(statement.execute(anyString())).thenThrow(new SQLException("permission denied for schema public"));
        // the catalogue answers for the table and for every column the ALTERs add
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        when(preparedStatement.executeUpdate()).thenReturn(2);

        assertEquals(2, store.deleteExpired());
        assertEquals(2, store.deleteExpired());

        verify(preparedStatement, times(5)).setString(1, "connection_oauth_states"); // the table, then once per column
        verify(preparedStatement).setString(2, "nonce_hash");
        verify(preparedStatement).setString(2, "connection_id");
        verify(preparedStatement).setString(2, "mailbox_address");
        verify(preparedStatement).setString(2, "linker_email_hash");
        verify(statement, times(1)).execute(anyString());
        verify(resultSet, times(5)).close(); // one catalogue result per probe
        verify(preparedStatement, times(7)).close(); // five probes and two deletes
    }

    @Test
    @DisplayName("schema — a failed initialisation still surfaces when a column the ALTERs add is missing")
    void schemaFailureWithAMissingColumnThrows() throws Exception {
        when(statement.execute(anyString())).thenThrow(new SQLException("permission denied for schema public"));
        // the table exists, nonce_hash does not
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true, false);

        assertThrows(IllegalStateException.class, () -> store.deleteExpired());
        verify(preparedStatement, never()).executeUpdate();
        verify(resultSet, times(2)).close(); // the table's and the missing column's
        verify(preparedStatement, times(2)).close();
    }

    // ==================== create ====================

    @ParameterizedTest
    @ValueSource(strings = {"alice\u0000", "alice\uD800", "alice\uDC00"})
    @DisplayName("create — a principal PostgreSQL would store changed is refused, never rewritten into another principal's name")
    void principalThatWouldBeNormalisedIsRefused(String lossy) throws Exception {
        OAuthState state = newState();
        state.setPrincipal(lossy);

        assertThrows(IllegalArgumentException.class, () -> store.create(state));
        // nor can an erasure under it reach the U+FFFD principal's flows
        assertEquals(0, store.deleteByPrincipal(lossy));
        // the sanitising data source would have bound "alice" + U+FFFD for both
        verify(connection, never()).prepareStatement(anyString());
    }

    @Test
    @DisplayName("create — every column of the in-flight flow is bound, in order, and consumed_at is left NULL")
    void createBindsEveryColumn() throws Exception {
        store.create(newState());

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertTrue(sql.getValue().contains("INSERT INTO connection_oauth_states"), sql.getValue());
        // claim() narrows on `consumed_at IS NULL`. Naming the column on insert — even
        // to write NULL explicitly — is the kind of change that silently breaks that
        // predicate, so the omission is pinned here rather than left to review.
        assertFalse(sql.getValue().contains("consumed_at"), "a freshly issued state is unredeemed: " + sql.getValue());

        verify(preparedStatement).setString(1, STATE_TOKEN);
        verify(preparedStatement).setString(2, TENANT);
        verify(preparedStatement).setString(3, CONNECTION);
        verify(preparedStatement).setString(4, PRINCIPAL);
        verify(preparedStatement).setString(5, VERIFIER);
        verify(preparedStatement).setString(6, REDIRECT_URI);
        verify(preparedStatement).setString(7, RETURN_TO);
        verify(preparedStatement).setString(8, NONCE_HASH);
        // As UTC wall clocks: in a daylight-saving zone the repeated autumn hour would
        // otherwise put a state's expiry before its creation.
        verify(preparedStatement).setTimestamp(eq(9), eq(Timestamp.from(CREATED_AT)), utc());
        verify(preparedStatement).setTimestamp(eq(10), eq(Timestamp.from(EXPIRES_AT)), utc());
        verify(preparedStatement, never()).setTimestamp(anyInt(), any());
        assertTrue(sql.getValue().contains("connection_id"), sql.getValue());
        verify(preparedStatement).setString(11, CONNECTION_ID);
        assertTrue(sql.getValue().contains("mailbox_address, linker_email_hash"), sql.getValue());
        verify(preparedStatement).setString(12, null);
        verify(preparedStatement).setString(13, null);
        verify(preparedStatement).executeUpdate();

        InOrder order = inOrder(connection);
        order.verify(connection).createStatement();
        order.verify(connection).prepareStatement(anyString());
    }

    @Test
    @DisplayName("create — a write failure is wrapped, so no flow starts believing its state was stored")
    void createWrapsSqlException() throws Exception {
        // The browser is redirected to the provider straight after this returns. A
        // swallowed failure would surface much later as an unexplained invalid state.
        SQLException cause = new SQLException("duplicate key value violates unique constraint");
        when(preparedStatement.executeUpdate()).thenThrow(cause);
        OAuthState state = newState();

        IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> store.create(state));

        assertEquals("Failed to store an OAuth state", thrown.getMessage());
        assertSame(cause, thrown.getCause());
    }

    // ==================== claim ====================

    @Test
    @DisplayName("claim — one UPDATE … RETURNING carries the whole compare-and-swap")
    void claimBuildsTheCompareAndSwap() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);

        store.claim(STATE_TOKEN);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        String claimSql = sql.getValue();

        assertTrue(claimSql.startsWith("UPDATE connection_oauth_states"), claimSql);
        assertTrue(claimSql.contains("consumed_at IS NULL"), "without this clause a redeemed state could be redeemed again: " + claimSql);
        assertTrue(claimSql.contains("expires_at > ?"), "expiry is enforced in the predicate, not by a later read: " + claimSql);
        assertTrue(claimSql.contains("RETURNING"), "the row must come back from the same statement that claimed it: " + claimSql);
        assertTrue(claimSql.substring(claimSql.indexOf("RETURNING")).contains("connection_id"),
                "the callback needs the bound connection id back from the claim: " + claimSql);
        // A SELECT followed by an UPDATE is the bug this shape exists to prevent: two
        // concurrent callbacks would both read consumed_at NULL and both proceed.
        verify(connection, times(1)).prepareStatement(anyString());

        ArgumentCaptor<Timestamp> consumedStamp = ArgumentCaptor.forClass(Timestamp.class);
        ArgumentCaptor<Timestamp> expiryCutoff = ArgumentCaptor.forClass(Timestamp.class);
        verify(preparedStatement).setTimestamp(eq(1), consumedStamp.capture(), utc());
        verify(preparedStatement).setString(2, STATE_TOKEN);
        verify(preparedStatement).setTimestamp(eq(3), expiryCutoff.capture(), utc());

        // One reading drives both halves. Two would let a row be stamped consumed at
        // an instant it was not yet eligible to be claimed at.
        assertEquals(consumedStamp.getValue(), expiryCutoff.getValue(), "the redemption stamp and the expiry cutoff are one clock reading");
        assertTrue(Math.abs(consumedStamp.getValue().getTime() - System.currentTimeMillis()) < CLOCK_TOLERANCE_MILLIS,
                "the cutoff is bound from this JVM — the clock that wrote expires_at — never from the database's CURRENT_TIMESTAMP");
    }

    @Test
    @DisplayName("claim — the winner gets the whole row back, mapped column for column")
    void claimReturnsTheRow() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        stubClaimedRow();

        OAuthState claimed = store.claim(STATE_TOKEN).orElseThrow();

        assertEquals(STATE_TOKEN, claimed.getState());
        assertEquals(TENANT, claimed.getTenantId());
        assertEquals(CONNECTION, claimed.getConnectionName());
        assertEquals(CONNECTION_ID, claimed.getConnectionId());
        // Tenant, connection and principal come off the row, never off the callback's
        // query string — that is the entire reason the row exists.
        assertEquals(PRINCIPAL, claimed.getPrincipal());
        assertEquals(VERIFIER, claimed.getCodeVerifier());
        assertEquals(REDIRECT_URI, claimed.getRedirectUri());
        assertEquals(RETURN_TO, claimed.getReturnTo());
        assertEquals(NONCE_HASH, claimed.getNonceHash());
        // A mailbox link's row comes back as one, or the callback would file the grant
        // under the administrator who started it.
        assertEquals("support@company.example", claimed.getMailboxAddress());
        assertEquals("linker-hash", claimed.getLinkerEmailHash());
        assertEquals(CREATED_AT, claimed.getCreatedAt());
        assertEquals(EXPIRES_AT, claimed.getExpiresAt());
        assertEquals(CONSUMED_AT, claimed.getConsumedAt());
        verify(resultSet).close();
    }

    @Test
    @DisplayName("claim — absent, already redeemed and expired are one indistinguishable outcome")
    void claimLosesWhenNoRowMatches() throws Exception {
        // All three fold into the same zero-row result by construction. Telling them
        // apart would hand an attacker an oracle for guessing live state tokens.
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(false);

        assertTrue(store.claim(STATE_TOKEN).isEmpty());
        verify(resultSet).close();
    }

    @Test
    @DisplayName("claim — a second attempt on the same state loses, because the first consumed it")
    void claimIsSingleUse() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true, false);
        stubClaimedRow();

        assertTrue(store.claim(STATE_TOKEN).isPresent(), "the first caller wins");
        assertTrue(store.claim(STATE_TOKEN).isEmpty(), "the second caller must not also redeem the authorization code");
    }

    @Test
    @DisplayName("claim — a null or blank state never reaches the UPDATE")
    void claimRejectsEmptyState() throws Exception {
        assertTrue(store.claim(null).isEmpty());
        assertTrue(store.claim("   ").isEmpty());

        verify(connection, never()).prepareStatement(anyString());
        // createSchema() runs ahead of the guard, so even a malformed callback pays
        // for the DDL check once. Pinned because it is a real, observable cost of the
        // current ordering, not because it is desirable.
        verify(connection, atLeastOnce()).createStatement();
    }

    @Test
    @DisplayName("claim — a row with null timestamps maps to null instants instead of throwing")
    void claimToleratesNullTimestamps() throws Exception {
        // A row written by a release that predated one of these columns must fail the
        // flow on the missing binding, not on a mapper NPE that reads as a 500.
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString("state")).thenReturn(STATE_TOKEN);
        when(resultSet.getTimestamp(anyString(), any(Calendar.class))).thenReturn(null);

        OAuthState claimed = store.claim(STATE_TOKEN).orElseThrow();

        assertEquals(STATE_TOKEN, claimed.getState());
        assertNull(claimed.getCreatedAt());
        assertNull(claimed.getExpiresAt());
        assertNull(claimed.getConsumedAt());
        assertNull(claimed.getNonceHash(), "an unbound row reads as unbound, which the caller rejects on its own terms");
        assertNull(claimed.getConnectionId(), "a row from before the column existed reads as having no id, which the caller refuses");
    }

    @Test
    @DisplayName("claim — a query failure is wrapped, never reported as a lost claim")
    void claimWrapsSqlException() throws Exception {
        // Returning empty here would make an outage indistinguishable from a replay,
        // so a database blip would be reported to every user as an invalid state.
        SQLException cause = new SQLException("connection reset by peer");
        when(preparedStatement.executeQuery()).thenThrow(cause);

        IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> store.claim(STATE_TOKEN));

        assertEquals("Failed to claim an OAuth state", thrown.getMessage());
        assertSame(cause, thrown.getCause());
    }

    // ==================== deleteExpired ====================

    @Test
    @DisplayName("deleteExpired — deletes only rows already past their expiry, and reports how many")
    void deleteExpiredRemovesPastRows() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(5);

        assertEquals(5, store.deleteExpired());

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        // Pinned in full: a predicate that widened, or a DELETE that lost its WHERE,
        // would take every live in-flight flow with it and read as a mass logout.
        assertEquals("DELETE FROM connection_oauth_states WHERE expires_at < ?", sql.getValue());

        ArgumentCaptor<Timestamp> cutoff = ArgumentCaptor.forClass(Timestamp.class);
        verify(preparedStatement).setTimestamp(eq(1), cutoff.capture(), utc());
        assertTrue(Math.abs(cutoff.getValue().getTime() - System.currentTimeMillis()) < CLOCK_TOLERANCE_MILLIS,
                "the sweep uses the same JVM clock claim() does, so the two agree on what is still live");
    }

    @Test
    @DisplayName("deleteExpired — a sweep that deletes nothing reports zero")
    void deleteExpiredReportsZero() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(0);

        assertEquals(0, store.deleteExpired());
    }

    @Test
    @DisplayName("deleteExpired — a failed sweep reports nothing deleted instead of throwing")
    void deleteExpiredSwallowsSqlException() throws Exception {
        // Deliberately unlike create() and claim(), which wrap and throw. This is
        // retention, not enforcement: claim() re-checks expiry itself, so a row that
        // outlives the sweep is already unusable and the next run simply retries.
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("deadlock detected"));

        assertEquals(0, store.deleteExpired());
    }

    // ==================== Helpers ====================

    private void stubClaimedRow() throws SQLException {
        when(resultSet.getString("state")).thenReturn(STATE_TOKEN);
        when(resultSet.getString("tenant_id")).thenReturn(TENANT);
        when(resultSet.getString("connection_name")).thenReturn(CONNECTION);
        when(resultSet.getString("connection_id")).thenReturn(CONNECTION_ID);
        when(resultSet.getString("principal")).thenReturn(PRINCIPAL);
        when(resultSet.getString("code_verifier")).thenReturn(VERIFIER);
        when(resultSet.getString("redirect_uri")).thenReturn(REDIRECT_URI);
        when(resultSet.getString("return_to")).thenReturn(RETURN_TO);
        when(resultSet.getString("nonce_hash")).thenReturn(NONCE_HASH);
        when(resultSet.getString("mailbox_address")).thenReturn("support@company.example");
        when(resultSet.getString("linker_email_hash")).thenReturn("linker-hash");
        // Answered only when read as UTC wall clocks, as they were written.
        when(resultSet.getTimestamp(eq("created_at"), utc())).thenReturn(Timestamp.from(CREATED_AT));
        when(resultSet.getTimestamp(eq("expires_at"), utc())).thenReturn(Timestamp.from(EXPIRES_AT));
        when(resultSet.getTimestamp(eq("consumed_at"), utc())).thenReturn(Timestamp.from(CONSUMED_AT));
    }

    /**
     * A {@link Calendar} argument in UTC — the zone every timestamp column is
     * written and read in.
     */
    private static Calendar utc() {
        return argThat(calendar -> calendar != null && "UTC".equals(calendar.getTimeZone().getID()));
    }

    private static OAuthState newState() {
        var state = new OAuthState();
        state.setState(STATE_TOKEN);
        state.setTenantId(TENANT);
        state.setConnectionName(CONNECTION);
        state.setConnectionId(CONNECTION_ID);
        state.setPrincipal(PRINCIPAL);
        state.setCodeVerifier(VERIFIER);
        state.setRedirectUri(REDIRECT_URI);
        state.setReturnTo(RETURN_TO);
        state.setNonceHash(NONCE_HASH);
        state.setCreatedAt(CREATED_AT);
        state.setExpiresAt(EXPIRES_AT);
        return state;
    }
}
