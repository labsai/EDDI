/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.org;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class OrgSqlTest {

    static final OrgId ACME = OrgId.of("acme");

    @BeforeEach
    void clearWarnedSites() {
        // capped and static: other test classes in the fork may have filled it
        OrgContext.resetWarnings();
    }

    @AfterEach
    void reset() {
        OrgContext.configure(OrgMode.SINGLE, OrgContextObserver.NONE);
        OrgLayout.reset();
    }

    @Test
    void beforeTheMarkerThePredicateIsEmptyAndBindsNothing() throws Exception {
        PreparedStatement statement = mock(PreparedStatement.class);

        OrgSql.Predicate predicate = OrgContext.callAs(OrgId.DEFAULT, OrgSql::predicate);

        assertEquals("", predicate.sql());
        assertFalse(predicate.active());
        assertEquals(3, predicate.bind(statement, 3), "the next index is unchanged");
        verifyNoInteractions(statement);
    }

    @Test
    void theLeadingAndQualifiedFormsFollowTheMarker() throws Exception {
        OrgSql.Predicate inert = OrgContext.callAs(OrgId.DEFAULT, OrgSql::predicate);
        assertEquals("", inert.where(), "no WHERE before the marker: the statement stays what it was");
        assertEquals("", inert.sql("t"));

        OrgSql.Predicate strict = OrgTestLayout.withMarker(OrgMarkerState.ENABLED, () -> OrgContext.callAs(OrgId.DEFAULT, OrgSql::predicate));
        assertEquals(" WHERE org_id = ?", strict.where());
        assertEquals(" AND t.org_id = ?", strict.sql("t"));
        assertThrows(IllegalArgumentException.class, () -> strict.sql("t; DROP TABLE x"));
        assertThrows(IllegalArgumentException.class, () -> strict.sql(null));
    }

    @Test
    void theConflictGuardFollowsTheMarker() throws Exception {
        OrgSql.Predicate inert = OrgContext.callAs(OrgId.DEFAULT, OrgSql::predicate);
        assertEquals("", inert.conflictGuard("grants"), "no condition before the marker: the upsert stays what it was");

        OrgSql.Predicate strict = OrgTestLayout.withMarker(OrgMarkerState.ENABLED, () -> OrgContext.callAs(OrgId.DEFAULT, OrgSql::predicate));
        assertEquals(" WHERE grants.org_id = EXCLUDED.org_id", strict.conflictGuard("grants"));
        assertThrows(IllegalArgumentException.class, () -> strict.conflictGuard("grants; DROP TABLE x"));
        assertThrows(IllegalArgumentException.class, () -> inert.conflictGuard(null), "checked even when inert");
    }

    @Test
    void fromTheMarkerOnThePredicateBindsTheOrgAtTheGivenIndex() throws Exception {
        PreparedStatement statement = mock(PreparedStatement.class);

        OrgSql.Predicate predicate = OrgTestLayout.withMarker(OrgMarkerState.ENABLED, () -> OrgContext.callAs(OrgId.DEFAULT, OrgSql::predicate));

        assertEquals(" AND org_id = ?", predicate.sql());
        assertTrue(predicate.active());
        assertEquals(4, predicate.bind(statement, 3));
        verify(statement).setString(3, "default");
    }

    @Test
    void aPredicateKeepsTheStateItWasTakenIn() throws Exception {
        // One predicate per statement: the fragment and its bind must agree even if
        // the marker moves between them.
        OrgSql.Predicate predicate = OrgContext.callAs(OrgId.DEFAULT, OrgSql::predicate);
        OrgLayout.publish(OrgMarkerState.ENABLED);

        assertEquals("", predicate.sql());
        assertEquals(1, predicate.bind(mock(PreparedStatement.class), 1));
    }

    @Test
    void multiModeBindsTheBoundOrg() throws Exception {
        PreparedStatement statement = mock(PreparedStatement.class);

        OrgTestLayout.inMultiMode(() -> OrgContext.callAs(ACME, () -> {
            assertEquals("acme", OrgSql.stampValue());
            return OrgSql.predicate().bind(statement, 1);
        }));

        verify(statement).setString(1, "acme");
    }

    @Test
    void anUnboundCallerIsNamedAsAFallbackEvenWithoutAPredicate() {
        List<String> fallbacks = OrgTestRequests.fallbacksDuring(() -> {
            OrgSql.predicate();
            assertEquals("default", OrgSql.stampValue());
        });

        assertEquals(2, fallbacks.size(), "both reads count: " + fallbacks);
        assertTrue(fallbacks.get(0).contains("OrgSqlTest"), "the caller is named, not the helper: " + fallbacks);
    }

    @Test
    void multiModeRefusesAnUnboundCaller() throws Exception {
        OrgTestLayout.inMultiMode(() -> {
            assertThrows(OrgContextMissingException.class, OrgSql::predicate);
            assertThrows(OrgContextMissingException.class, OrgSql::stampValue);
            return null;
        });
    }

    // ─── ensureOrgColumn ───

    @Test
    void anExistingColumnIsLeftAloneWithoutTakingALock() throws Exception {
        Connection connection = connectionWithColumn(true);

        OrgSql.ensureOrgColumn(connection, "resources");

        verify(connection, never()).createStatement();
        verify(connection, never()).setAutoCommit(false);
    }

    @Test
    void aMissingColumnIsAddedInATransactionWithALocalLockTimeout() throws Exception {
        Connection connection = connectionWithColumn(false);
        Statement statement = mock(Statement.class);
        when(connection.createStatement()).thenReturn(statement);
        when(connection.getAutoCommit()).thenReturn(true);

        OrgSql.ensureOrgColumn(connection, "resources");

        InOrder order = inOrder(connection, statement);
        order.verify(connection).setAutoCommit(false);
        order.verify(statement).execute("SET LOCAL lock_timeout = '5s'");
        order.verify(statement).execute("ALTER TABLE resources ADD COLUMN IF NOT EXISTS org_id TEXT NOT NULL DEFAULT 'default'");
        order.verify(connection).commit();
        order.verify(connection).setAutoCommit(true);
    }

    @Test
    void aLockTimeoutIsRetriedAndThenGivesUp() throws Exception {
        Connection connection = connectionWithColumn(false);
        Statement statement = mock(Statement.class);
        when(connection.createStatement()).thenReturn(statement);
        when(connection.getAutoCommit()).thenReturn(true);
        when(statement.execute(anyString())).thenAnswer(invocation -> {
            if (invocation.<String>getArgument(0).startsWith("ALTER")) {
                throw new SQLException("canceling statement due to lock timeout", OrgSql.LOCK_NOT_AVAILABLE);
            }
            return false;
        });

        SQLException e = assertThrows(SQLException.class, () -> OrgSql.ensureOrgColumn(connection, "resources"));

        assertEquals(OrgSql.LOCK_NOT_AVAILABLE, e.getSQLState());
        verify(connection, times(OrgSql.MAX_ADD_COLUMN_ATTEMPTS)).rollback();
        verify(connection, never()).commit();
        verify(connection).setAutoCommit(true);
    }

    @Test
    void anyOtherFailureIsThrownAtOnce() throws Exception {
        Connection connection = connectionWithColumn(false);
        Statement statement = mock(Statement.class);
        when(connection.createStatement()).thenReturn(statement);
        SQLException denied = new SQLException("must be owner of table resources", "42501");
        when(statement.execute(anyString())).thenAnswer(invocation -> {
            if (invocation.<String>getArgument(0).startsWith("ALTER")) {
                throw denied;
            }
            return false;
        });

        assertSame(denied, assertThrows(SQLException.class, () -> OrgSql.ensureOrgColumn(connection, "resources")));
        verify(connection, times(1)).rollback();
    }

    @Test
    void aFailingRollbackOrRestoreDoesNotHideTheCause() throws Exception {
        Connection connection = connectionWithColumn(false);
        when(connection.getAutoCommit()).thenReturn(true);
        Statement statement = mock(Statement.class);
        when(connection.createStatement()).thenReturn(statement);
        SQLException denied = new SQLException("must be owner of table resources", "42501");
        SQLException rollbackFailed = new SQLException("connection lost", "08006");
        SQLException restoreFailed = new SQLException("connection lost", "08006");
        when(statement.execute(anyString())).thenAnswer(invocation -> {
            if (invocation.<String>getArgument(0).startsWith("ALTER")) {
                throw denied;
            }
            return false;
        });
        doThrow(rollbackFailed).when(connection).rollback();
        doNothing().doThrow(restoreFailed).when(connection).setAutoCommit(anyBoolean());

        SQLException thrown = assertThrows(SQLException.class, () -> OrgSql.ensureOrgColumn(connection, "resources"));

        assertSame(denied, thrown);
        assertArrayEquals(new Throwable[]{rollbackFailed, restoreFailed}, thrown.getSuppressed());
    }

    @Test
    void theProbeResolvesTheTableAsTheAlterDoes() throws Exception {
        // through the search_path, not current_schema() alone
        Connection connection = connectionWithColumn(true);

        OrgSql.ensureOrgColumn(connection, "resources");

        verify(connection).prepareStatement(contains("to_regclass(?)"));
    }

    @Test
    void onlyAPlainTableNameIsAccepted() {
        Connection connection = mock(Connection.class);

        assertThrows(IllegalArgumentException.class, () -> OrgSql.ensureOrgColumn(connection, "resources; DROP TABLE x"));
        assertThrows(IllegalArgumentException.class, () -> OrgSql.ensureOrgColumn(connection, null));
        verifyNoInteractions(connection);
    }

    private static Connection connectionWithColumn(boolean present) throws SQLException {
        Connection connection = mock(Connection.class);
        PreparedStatement probe = mock(PreparedStatement.class);
        ResultSet result = mock(ResultSet.class);
        when(connection.prepareStatement(anyString())).thenReturn(probe);
        when(probe.executeQuery()).thenReturn(result);
        when(result.next()).thenReturn(present);
        return connection;
    }
}
