/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.connections.names;

import ai.labs.eddi.engine.org.OrgSqlMocks;
import ai.labs.eddi.configs.connections.names.IConnectionNameClaimStore.NameClaim;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import javax.sql.DataSource;
import java.sql.Array;
import java.util.List;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;

import static org.mockito.Mockito.atLeast;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link PostgresConnectionNameClaimStore} against a mocked JDBC stack: the DDL
 * that carries the unique constraint, the conflict mapping, and the SQL shape
 * of every compare-and-set.
 */
class PostgresConnectionNameClaimStoreUnitTest {

    private static final String TENANT = "default";
    private static final String NAME = "jira";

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

    private PostgresConnectionNameClaimStore store;
    private AutoCloseable mocks;

    @BeforeEach
    void setUp() throws Exception {
        mocks = MockitoAnnotations.openMocks(this);
        lenient().when(dataSourceInstance.get()).thenReturn(dataSource);
        lenient().when(dataSource.getConnection()).thenReturn(connection);
        lenient().when(connection.createStatement()).thenReturn(statement);
        lenient().when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);
        OrgSqlMocks.answerOrgColumnPresent(connection);
        store = new PostgresConnectionNameClaimStore(dataSourceInstance);
    }

    @AfterEach
    void tearDown() throws Exception {
        mocks.close();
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

    /**
     * The result set the scenario's query handed out was closed — the store reads
     * it in try-with-resources. (One mock stands for every result set, and the
     * schema check shares it, so the count is not per query.)
     */
    private void assertEveryResultSetClosed() throws SQLException {
        verify(resultSet, atLeastOnce()).close();
    }

    private static int invocations(Object mock, String method) {
        return (int) mockingDetails(mock).getInvocations().stream().filter(invocation -> invocation.getMethod().getName().equals(method))
                .count();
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

    @Test
    @DisplayName("the table carries a unique constraint on (tenant_id, connection_name) and a TIMESTAMPTZ claim time")
    void createsTheTableWithTheUniqueConstraint() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);
        PreparedStatement noColumn = mock(PreparedStatement.class);
        ResultSet nothing = mock(ResultSet.class);
        when(noColumn.executeQuery()).thenReturn(nothing);
        when(connection.prepareStatement(contains("pg_attribute"))).thenReturn(noColumn);

        store.claim(TENANT, NAME, "token-1");

        ArgumentCaptor<String> ddl = ArgumentCaptor.forClass(String.class);
        verify(statement, times(3)).execute(ddl.capture());
        String create = ddl.getAllValues().get(0);
        assertTrue(create.contains("CREATE TABLE IF NOT EXISTS connection_name_claims"), create);
        assertTrue(create.contains("UNIQUE (tenant_id, connection_name)"), "the constraint is the whole guarantee: " + create);
        assertTrue(create.contains("claimed_at TIMESTAMPTZ"), "compared with CURRENT_TIMESTAMP, so it must be the same kind of timestamp: " + create);
        // The marks arrive on a table of the first release too: in the same step, under
        // one short lock.
        assertTrue(ddl.getAllValues().get(1).startsWith("SET LOCAL lock_timeout"), ddl.getAllValues().toString());
        assertEquals("ALTER TABLE connection_name_claims ADD COLUMN IF NOT EXISTS relied_on_connection_id VARCHAR(64), "
                + "ADD COLUMN IF NOT EXISTS withdrawing_connection_id VARCHAR(64), ADD COLUMN IF NOT EXISTS reliants TEXT[], "
                + "ADD COLUMN IF NOT EXISTS abandoned_connection_id VARCHAR(64), "
                + "ADD COLUMN IF NOT EXISTS org_id TEXT NOT NULL DEFAULT 'default'", ddl.getAllValues().get(2));
        assertEveryConnectionAndStatementClosed();
    }

    @Test
    @DisplayName("a table that has every column is not altered: ALTER TABLE would lock it even with nothing to add")
    void leavesACompleteTableAlone() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);

        store.claim(TENANT, NAME, "token-1");

        ArgumentCaptor<String> ddl = ArgumentCaptor.forClass(String.class);
        verify(statement, times(1)).execute(ddl.capture());
        assertTrue(ddl.getValue().contains("CREATE TABLE IF NOT EXISTS"), ddl.getValue());
    }

    @Test
    @DisplayName("a failed schema step surfaces to the caller and still closes its statement and connection")
    void schemaFailureClosesItsResources() throws Exception {
        when(statement.execute(anyString())).thenThrow(new SQLException("permission denied for schema public"));

        assertThrows(IllegalStateException.class, () -> store.claim(TENANT, NAME, "token-1"));

        verify(statement).close();
        assertEveryConnectionAndStatementClosed();
    }

    @Test
    @DisplayName("a failed schema step is not fatal when the table already exists (a role without DDL rights)")
    void schemaFailureWithTheTablePresentProceeds() throws Exception {
        when(statement.execute(anyString())).thenThrow(new SQLException("permission denied for schema public"));
        // the only query this path runs is the catalogue check: the table is there
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        PreparedStatement columnCheck = mock(PreparedStatement.class);
        when(columnCheck.executeQuery()).thenReturn(resultSet);
        when(connection.prepareStatement(contains("pg_attribute"))).thenReturn(columnCheck);
        when(resultSet.next()).thenReturn(true);
        when(preparedStatement.executeUpdate()).thenReturn(1);

        assertTrue(store.claim(TENANT, NAME, "token-1"));
        assertTrue(store.claim(TENANT, NAME, "token-2"));

        // the table, then each column the marks added, and the org every insert names
        verify(preparedStatement, atLeastOnce()).setString(1, "connection_name_claims");
        verify(columnCheck).setString(2, "relied_on_connection_id");
        verify(columnCheck).setString(2, "withdrawing_connection_id");
        verify(columnCheck).setString(2, "reliants");
        verify(columnCheck).setString(2, "abandoned_connection_id");
        verify(columnCheck).setString(2, "org_id");
        verify(statement, times(1)).execute(anyString());
        verify(columnCheck, times(5)).close();
        verify(resultSet, times(6)).close(); // the catalogue checks' results
        assertEveryConnectionAndStatementClosed();
    }

    @Test
    @DisplayName("claim inserts with ON CONFLICT DO NOTHING and reports one row as won")
    void claimInsertsOnConflictDoNothing() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);

        assertTrue(store.claim(TENANT, NAME, "token-1"));

        String sql = capturedSql();
        assertTrue(sql.contains("ON CONFLICT (tenant_id, connection_name) DO NOTHING"), sql);
        assertTrue(sql.contains("CURRENT_TIMESTAMP"), "claimed_at comes from the database clock: " + sql);
        verify(preparedStatement).setString(1, TENANT);
        verify(preparedStatement).setString(2, NAME);
        verify(preparedStatement).setString(3, "token-1");
    }

    @Test
    @DisplayName("claim reports zero rows — a held name — as lost")
    void claimReportsAConflictAsLost() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(0);

        assertFalse(store.claim(TENANT, NAME, "token-1"));
    }

    @Test
    @DisplayName("claim maps a unique violation to a lost claim rather than a store failure")
    void claimMapsAUniqueViolationToLost() throws Exception {
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("duplicate key value violates unique constraint", "23505"));

        assertFalse(store.claim(TENANT, NAME, "token-1"));
        assertEveryConnectionAndStatementClosed();
    }

    @Test
    @DisplayName("claim wraps any other database failure with its cause")
    void claimWrapsOtherFailures() throws Exception {
        var boom = new SQLException("connection reset", "08006");
        when(preparedStatement.executeUpdate()).thenThrow(boom);

        var thrown = assertThrows(IllegalStateException.class, () -> store.claim(TENANT, NAME, "token-1"));
        assertSame(boom, thrown.getCause());
        verify(preparedStatement).close();
        assertEveryConnectionAndStatementClosed();
    }

    @Test
    @DisplayName("find maps the holder, and an absent row is empty")
    void findMapsTheClaim() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true, false);
        when(resultSet.getString("tenant_id")).thenReturn(TENANT);
        when(resultSet.getString("connection_name")).thenReturn(NAME);
        when(resultSet.getString("claim_token")).thenReturn("t");
        when(resultSet.getString("connection_id")).thenReturn("c1");

        assertEquals(new NameClaim(TENANT, NAME, "t", "c1"), store.find(TENANT, NAME).orElseThrow());
        assertTrue(store.find(TENANT, NAME).isEmpty());

        // Both reads, the hit and the miss, release their ResultSet.
        verify(resultSet, times(2)).close();
        assertEveryConnectionAndStatementClosed();
    }

    @Test
    @DisplayName("find closes the ResultSet, statement and connection when mapping a row fails")
    void findClosesEverythingWhenMappingFails() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        var boom = new SQLException("column tenant_id does not exist");
        when(resultSet.getString("tenant_id")).thenThrow(boom);

        var thrown = assertThrows(IllegalStateException.class, () -> store.find(TENANT, NAME));

        assertSame(boom, thrown.getCause());
        verify(resultSet).close();
        verify(preparedStatement).close();
        assertEveryConnectionAndStatementClosed();
    }

    @Test
    @DisplayName("takeOver of an unrecorded claim compares age with CURRENT_TIMESTAMP and binds the bound as milliseconds")
    void takeOverOfAnUnrecordedClaim() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);

        assertTrue(store.takeOver(new NameClaim(TENANT, NAME, "old-token", null), "new-token", Duration.ofMinutes(2)));

        String sql = capturedSql();
        assertTrue(sql.contains("claimed_at < CURRENT_TIMESTAMP - (? * INTERVAL '1 millisecond')"), sql);
        assertTrue(sql.contains("claim_token = ? AND connection_id IS NULL"), "the compare half of the compare-and-set: " + sql);
        assertTrue(sql.contains("claimed_at = CURRENT_TIMESTAMP"), sql);
        verify(preparedStatement).setString(1, "new-token");
        verify(preparedStatement).setString(4, "old-token");
        verify(preparedStatement).setLong(5, 120_000L);
    }

    @Test
    @DisplayName("takeOver of a recorded claim compares the connection id, not the age")
    void takeOverOfARecordedClaim() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(0);

        assertFalse(store.takeOver(new NameClaim(TENANT, NAME, "old-token", "c1"), "new-token", Duration.ofMinutes(2)));

        String sql = capturedSql();
        assertTrue(sql.contains("claim_token = ? AND connection_id = ?"), sql);
        assertFalse(sql.contains("INTERVAL"), sql);
        verify(preparedStatement).setString(5, "c1");
        verify(preparedStatement, never()).setLong(anyInt(), anyLong());
    }

    @Test
    @DisplayName("recordConnection is conditional on the token")
    void recordConnectionComparesTheToken() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(0);

        assertFalse(store.recordConnection(TENANT, NAME, "token-1", "c1"));

        String sql = capturedSql();
        assertTrue(sql.contains("SET connection_id = ?") && sql.contains("AND claim_token = ?"), sql);
        verify(preparedStatement).setString(1, "c1");
        verify(preparedStatement).setString(4, "token-1");
    }

    @Test
    @DisplayName("find maps the reliance and withdrawal marks, and the provisional reliances (a malformed entry is skipped)")
    void findMapsTheMarks() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString("connection_id")).thenReturn("c1");
        when(resultSet.getString("relied_on_connection_id")).thenReturn("c1");
        when(resultSet.getString("withdrawing_connection_id")).thenReturn("c0");
        when(resultSet.getString("abandoned_connection_id")).thenReturn("c1");
        Array reliants = mock(Array.class);
        when(reliants.getArray()).thenReturn(new String[]{"c1:import-a", "malformed", null});
        when(resultSet.getArray("reliants")).thenReturn(reliants);

        NameClaim claim = store.find(TENANT, NAME).orElseThrow();

        assertTrue(claim.reliedOn());
        assertTrue(claim.abandoned());
        assertFalse(claim.withdrawing(), "a mark naming another connection than the claim holds is unset");
        assertEquals(List.of(new IConnectionNameClaimStore.Reliant("c1", "import-a")), claim.reliants());
        assertEveryResultSetClosed();
    }

    @Test
    @DisplayName("markReliedOn is one UPDATE … RETURNING: marks only the held, unwithdrawn connection and answers from the row it left")
    void markReliedOnIsOneStatement() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString("connection_id")).thenReturn("c1");

        assertEquals(IConnectionNameClaimStore.Reliance.MARKED, store.markReliedOn(TENANT, NAME, "c1", "import-a"));

        String sql = capturedSql();
        assertTrue(sql.contains("WHEN connection_id = ? AND withdrawing_connection_id IS DISTINCT FROM connection_id"), sql);
        assertTrue(sql.contains("array_append"), sql);
        assertTrue(sql.contains("RETURNING tenant_id"), "a space before the columns: " + sql);
        verify(preparedStatement).setString(1, "c1");
        verify(preparedStatement).setString(2, "c1:import-a");
        verify(preparedStatement).setString(3, "c1:import-a");
        verify(preparedStatement).setString(4, TENANT);
        verify(preparedStatement).setString(5, NAME);
        verify(resultSet).close();
        assertEveryConnectionAndStatementClosed();
        assertEveryResultSetClosed();
    }

    @Test
    @DisplayName("markReliedOn reads withdrawing, another holder and no claim from the returned row")
    void markReliedOnReportsEveryCase() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true, true, false);
        when(resultSet.getString("connection_id")).thenReturn("c1", "c2");
        when(resultSet.getString("withdrawing_connection_id")).thenReturn("c1", (String) null);

        assertEquals(IConnectionNameClaimStore.Reliance.WITHDRAWING, store.markReliedOn(TENANT, NAME, "c1", "import-a"));
        assertEquals(IConnectionNameClaimStore.Reliance.OTHER_HOLDER, store.markReliedOn(TENANT, NAME, "c1", "import-a"));
        assertEquals(IConnectionNameClaimStore.Reliance.NO_CLAIM, store.markReliedOn(TENANT, NAME, "c1", "import-a"));
        assertEveryConnectionAndStatementClosed();
        assertEveryResultSetClosed();
    }

    @Test
    @DisplayName("withdraw is one UPDATE … RETURNING on the held, unwithdrawn connection that records the withdrawal or, when relied on, "
            + "the give-up; cancelWithdrawal only undoes a withdrawal")
    void withdrawAndCancelAreConditional() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true, true, false);
        when(resultSet.getBoolean(1)).thenReturn(true, false);
        when(preparedStatement.executeUpdate()).thenReturn(0);

        assertEquals(IConnectionNameClaimStore.Withdrawal.WITHDRAWN, store.withdraw(TENANT, NAME, "c1"));
        assertEquals(IConnectionNameClaimStore.Withdrawal.LEFT_TO_RELIERS, store.withdraw(TENANT, NAME, "c1"));
        assertEquals(IConnectionNameClaimStore.Withdrawal.REFUSED, store.withdraw(TENANT, NAME, "c1"));
        assertFalse(store.cancelWithdrawal(TENANT, NAME, "c1"));

        List<String> sql = storeSql();
        assertEquals(4, sql.size(), sql.toString());
        String withdraw = sql.get(0);
        assertTrue(withdraw.contains("THEN connection_id ELSE withdrawing_connection_id END"), withdraw);
        assertTrue(withdraw.contains("THEN abandoned_connection_id ELSE connection_id END"), withdraw);
        assertTrue(withdraw.contains("AND connection_id = ?"), withdraw);
        assertTrue(withdraw.contains("relied_on_connection_id IS DISTINCT FROM connection_id"), withdraw);
        assertTrue(withdraw.contains("split_part(r, ':', 1) = connection_id"), "a provisional reliance counts: " + withdraw);
        assertTrue(withdraw.contains("AND withdrawing_connection_id IS DISTINCT FROM connection_id RETURNING"), withdraw);
        String cancel = sql.get(3);
        assertTrue(cancel.contains("SET withdrawing_connection_id = NULL") && cancel.contains("withdrawing_connection_id = connection_id"), cancel);
        verify(preparedStatement, times(4)).setString(3, "c1");
        assertEveryConnectionAndStatementClosed();
        assertEveryResultSetClosed();
    }

    @Test
    @DisplayName("confirmReliance removes the entry and sets the permanent mark, answered from the row it left")
    void confirmRelianceIsOneStatement() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true, false);
        when(resultSet.getString("connection_id")).thenReturn("c1");
        when(resultSet.getString("relied_on_connection_id")).thenReturn("c1");

        assertTrue(store.confirmReliance(TENANT, NAME, "c1", "import-a"));
        assertFalse(store.confirmReliance(TENANT, NAME, "c1", "import-a"), "no claim");

        List<String> sql = storeSql();
        assertEquals(2, sql.size(), sql.toString());
        assertTrue(sql.get(1).contains("array_remove(reliants, ?)"), sql.get(1));
        assertTrue(sql.get(1).contains("WHEN connection_id = ? THEN connection_id ELSE relied_on_connection_id END"), sql.get(1));
        verify(preparedStatement, times(2)).setString(1, "c1:import-a");
        assertEveryConnectionAndStatementClosed();
        assertEveryResultSetClosed();
    }

    @Test
    @DisplayName("releaseReliance reads the claim under its row lock, decides the hand-off from it, and writes in the same transaction")
    void releaseRelianceDecidesUnderTheRowLock() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString("connection_id")).thenReturn("c1");
        when(resultSet.getString("abandoned_connection_id")).thenReturn("c1");
        Array reliants = mock(Array.class);
        when(reliants.getArray()).thenReturn(new String[]{"c1:import-a"});
        when(resultSet.getArray("reliants")).thenReturn(reliants);
        when(connection.getAutoCommit()).thenReturn(true);

        assertTrue(store.releaseReliance(TENANT, NAME, "c1", "import-a"));

        List<String> sql = storeSql();
        assertEquals(2, sql.size(), sql.toString());
        assertTrue(sql.get(0).endsWith("FOR UPDATE"), sql.get(0));
        assertTrue(sql.get(1).contains("withdrawing_connection_id = CASE WHEN ? THEN connection_id"), sql.get(1));
        verify(preparedStatement).setBoolean(2, true);
        verify(connection).setAutoCommit(false);
        verify(connection).commit();
        verify(connection).setAutoCommit(true);
        assertEveryConnectionAndStatementClosed();
        assertEveryResultSetClosed();
    }

    @Test
    @DisplayName("releaseReliance rolls back and surfaces a failure")
    void releaseRelianceRollsBackOnFailure() throws Exception {
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("connection reset", "08006"));

        assertThrows(IllegalStateException.class, () -> store.releaseReliance(TENANT, NAME, "c1", "import-a"));

        verify(connection).rollback();
        verify(connection, never()).commit();
        assertEveryConnectionAndStatementClosed();
    }

    @Test
    @DisplayName("a takeover clears every mark, so the next holder inherits none")
    void takeOverClearsTheMarks() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);

        store.takeOver(new NameClaim(TENANT, NAME, "old-token", "c1"), "new-token", Duration.ofMinutes(2));

        String sql = capturedSql();
        assertTrue(sql.contains("relied_on_connection_id = NULL, withdrawing_connection_id = NULL, reliants = NULL, abandoned_connection_id = NULL"),
                sql);
    }

    @Test
    @DisplayName("release deletes by token and releaseConnection by connection id")
    void releasesAreScoped() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);

        assertTrue(store.release(TENANT, NAME, "token-1"));
        assertTrue(store.releaseConnection(TENANT, NAME, "c1"));

        List<String> sql = storeSql();
        assertEquals(2, sql.size(), "statements prepared: " + sql);
        assertTrue(sql.get(0).endsWith("AND claim_token = ?"), sql.get(0));
        assertTrue(sql.get(1).endsWith("AND connection_id = ?"), sql.get(1));
        verify(preparedStatement).setString(3, "token-1");
        verify(preparedStatement).setString(3, "c1");
        assertEveryConnectionAndStatementClosed();
    }
}
