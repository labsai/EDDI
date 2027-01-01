/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.org;

import ai.labs.eddi.datastore.postgres.PostgresSchema;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.LongConsumer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doAnswer;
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
    /** The number OrgSql documents; each of them gets to try. */
    private static final int REPLICAS_THAT_START_TOGETHER = 5;
    /** For the statements themselves, which the budget does not count. */
    private static final long SLACK_MILLIS = 5_000;

    private final LongConsumer realPause = OrgSql.pause;

    @BeforeEach
    void clearWarnedSites() {
        // capped and static: other test classes in the fork may have filled it
        OrgContext.resetWarnings();
    }

    @AfterEach
    void reset() {
        OrgContext.configure(OrgMode.SINGLE, OrgContextObserver.NONE);
        OrgLayout.reset();
        OrgSql.pause = realPause;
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
        order.verify(statement).execute("SET LOCAL lock_timeout = '" + OrgSql.LOCK_TIMEOUT_SECONDS + "s'");
        order.verify(statement).execute("ALTER TABLE resources ADD COLUMN IF NOT EXISTS org_id TEXT NOT NULL DEFAULT 'default'");
        order.verify(connection).commit();
        order.verify(connection).setAutoCommit(true);
    }

    @Test
    void aLockTimeoutIsRetriedAfterAGrowingPauseAndThenGivesUp() throws Exception {
        List<Long> pauses = new ArrayList<>();
        OrgSql.pause = pauses::add;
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
        // the queries queued behind an attempt run in the pause after it, so there is
        // one between any two attempts and none after the last
        assertEquals(OrgSql.MAX_ADD_COLUMN_ATTEMPTS - 1, pauses.size(), "pauses: " + pauses);
        for (int i = 1; i < pauses.size(); i++) {
            assertTrue(pauses.get(i) > pauses.get(i - 1), "each pause is longer than the one before: " + pauses);
        }
        verify(connection, times(OrgSql.MAX_ADD_COLUMN_ATTEMPTS)).rollback();
        verify(connection, never()).commit();
        verify(connection).setAutoCommit(true);
    }

    /**
     * A schema step adds the column to at most two tables. The nodes that start
     * together take its advisory lock one after another, so while a table stays
     * locked the last one waits for all the others to give up before it.
     */
    @Test
    void theRetriesOfOneSchemaStepEndBeforeTheOtherNodesStopWaiting() {
        long pauses = 0;
        for (int attempt = 1; attempt < OrgSql.MAX_ADD_COLUMN_ATTEMPTS; attempt++) {
            long base = OrgSql.FIRST_RETRY_PAUSE_MILLIS << (attempt - 1);
            long longest = 0;
            for (int i = 0; i < 1_000; i++) {
                long pause = OrgSql.retryPauseMillis(attempt);
                assertTrue(pause >= base && pause <= base + base / 2, "attempt " + attempt + " paused " + pause + " ms");
                longest = Math.max(longest, pause);
            }
            assertTrue(longest > base, "the pause after attempt " + attempt + " has jitter");
            pauses += base + base / 2;
        }
        long oneNodeMillis = 2 * (OrgSql.MAX_ADD_COLUMN_ATTEMPTS * OrgSql.LOCK_TIMEOUT_SECONDS * 1_000L + pauses);
        long lastNodeWaitsMillis = (REPLICAS_THAT_START_TOGETHER - 1) * oneNodeMillis;
        long limitMillis = PostgresSchema.LOCK_TIMEOUT_SECONDS * 1_000L;

        assertTrue(lastNodeWaitsMillis + SLACK_MILLIS <= limitMillis, "one node holds the lock for up to " + oneNodeMillis + " ms, so replica "
                + REPLICAS_THAT_START_TOGETHER + " waits up to " + lastNodeWaitsMillis + " of the " + limitMillis + " ms it is given");
    }

    @Test
    void anInterruptedThreadStopsRetrying() throws Exception {
        List<Long> pauses = new ArrayList<>();
        OrgSql.pause = millis -> {
            pauses.add(millis);
            Thread.currentThread().interrupt(); // what the real pause leaves behind
        };
        Connection connection = connectionWithColumn(false);
        Statement statement = mock(Statement.class);
        when(connection.createStatement()).thenReturn(statement);
        when(connection.getAutoCommit()).thenReturn(true);
        SQLException lockTimeout = new SQLException("canceling statement due to lock timeout", OrgSql.LOCK_NOT_AVAILABLE);
        when(statement.execute(startsWith("ALTER"))).thenThrow(lockTimeout);
        try {
            SQLException e = assertThrows(SQLException.class, () -> OrgSql.ensureOrgColumn(connection, "resources"));

            assertSame(lockTimeout, e);
            assertTrue(Thread.currentThread().isInterrupted(), "the interrupt is kept for the caller");
        } finally {
            Thread.interrupted(); // the other tests of this fork
        }
        assertEquals(1, pauses.size(), "no attempt after the interrupted pause");
        verify(statement, times(1)).execute(startsWith("ALTER"));
        verify(connection).setAutoCommit(true);
    }

    @Test
    void aRoleThatMayNotAlterTheTableIsToldWhatToRun() throws Exception {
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

        SQLException e = assertThrows(SQLException.class, () -> OrgSql.ensureOrgColumn(connection, "resources"));

        assertTrue(e.getMessage().contains("org_id column is missing from table resources"), e.getMessage());
        assertTrue(e.getMessage().contains("ALTER TABLE resources ADD COLUMN IF NOT EXISTS org_id TEXT NOT NULL DEFAULT 'default'"), e.getMessage());
        assertEquals("42501", e.getSQLState());
        assertSame(denied, e.getCause());
        verify(connection, times(1)).rollback();
    }

    @Test
    void anyOtherFailureIsThrownAtOnce() throws Exception {
        Connection connection = connectionWithColumn(false);
        Statement statement = mock(Statement.class);
        when(connection.createStatement()).thenReturn(statement);
        SQLException missing = new SQLException("relation \"resources\" does not exist", "42P01");
        when(statement.execute(anyString())).thenAnswer(invocation -> {
            if (invocation.<String>getArgument(0).startsWith("ALTER")) {
                throw missing;
            }
            return false;
        });

        assertSame(missing, assertThrows(SQLException.class, () -> OrgSql.ensureOrgColumn(connection, "resources")));
        verify(connection, times(1)).rollback();
    }

    @Test
    void aFailingRollbackOrRestoreDoesNotHideTheCause() throws Exception {
        Connection connection = connectionWithColumn(false);
        when(connection.getAutoCommit()).thenReturn(true);
        Statement statement = mock(Statement.class);
        when(connection.createStatement()).thenReturn(statement);
        SQLException cause = new SQLException("relation \"resources\" does not exist", "42P01");
        SQLException rollbackFailed = new SQLException("connection lost", "08006");
        SQLException restoreFailed = new SQLException("connection lost", "08006");
        when(statement.execute(anyString())).thenAnswer(invocation -> {
            if (invocation.<String>getArgument(0).startsWith("ALTER")) {
                throw cause;
            }
            return false;
        });
        doThrow(rollbackFailed).when(connection).rollback();
        doNothing().doThrow(restoreFailed).when(connection).setAutoCommit(anyBoolean());

        SQLException thrown = assertThrows(SQLException.class, () -> OrgSql.ensureOrgColumn(connection, "resources"));

        assertSame(cause, thrown);
        assertArrayEquals(new Throwable[]{rollbackFailed, restoreFailed}, thrown.getSuppressed());
    }

    private static final String ADD_A = "ALTER TABLE claims ADD COLUMN IF NOT EXISTS a VARCHAR(64)";
    private static final String ADD_B = "ALTER TABLE claims ADD COLUMN IF NOT EXISTS b TEXT[]";

    @Test
    void severalMissingColumnsAreAddedUnderOneLock() throws Exception {
        Connection connection = connectionWithColumns(Set.of("a"));
        Statement statement = mock(Statement.class);
        when(connection.createStatement()).thenReturn(statement);

        OrgSql.ensureOrgColumn(connection, "claims", ADD_A, ADD_B);

        verify(statement).execute("SET LOCAL lock_timeout = '1s'");
        verify(statement).execute(
                "ALTER TABLE claims ADD COLUMN IF NOT EXISTS b TEXT[], ADD COLUMN IF NOT EXISTS org_id TEXT NOT NULL DEFAULT 'default'");
        verify(statement, times(2)).execute(anyString());
        verify(connection).commit();
    }

    @Test
    void noLockIsTakenWhenEveryColumnIsThere() throws Exception {
        Connection connection = connectionWithColumns(Set.of("a", "b", "org_id"));

        OrgSql.ensureOrgColumn(connection, "claims", ADD_A, ADD_B);

        verify(connection, never()).createStatement();
    }

    @Test
    void aRoleThatMayNotAlterTheTableIsGivenEveryColumnsOwnStatement() throws Exception {
        Connection connection = connectionWithColumns(Set.of("a"));
        Statement statement = mock(Statement.class);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.execute(startsWith("ALTER"))).thenThrow(new SQLException("must be owner of table claims", "42501"));

        SQLException e = assertThrows(SQLException.class, () -> OrgSql.ensureOrgColumn(connection, "claims", ADD_A, ADD_B));

        assertTrue(e.getMessage().contains("run: " + ADD_B + "; " + OrgSql.addColumnStatement("claims")), e.getMessage());
        assertFalse(e.getMessage().contains(ADD_A), e.getMessage());
    }

    @Test
    void onlyAPlainAddColumnOfThatTableIsAccepted() {
        Connection connection = mock(Connection.class);

        for (String statement : List.of("ALTER TABLE other ADD COLUMN IF NOT EXISTS a TEXT", "ALTER TABLE claims DROP COLUMN a",
                ADD_A + "; DROP TABLE claims", ADD_A + ", DROP COLUMN b")) {
            assertThrows(IllegalArgumentException.class, () -> OrgSql.ensureOrgColumn(connection, "claims", statement), statement);
        }
        verifyNoInteractions(connection);
    }

    /** Answers the probe for each column by its name. */
    private static Connection connectionWithColumns(Set<String> present) throws SQLException {
        Connection connection = mock(Connection.class);
        when(connection.prepareStatement(anyString())).thenAnswer(prepare -> {
            PreparedStatement probe = mock(PreparedStatement.class);
            ResultSet result = mock(ResultSet.class);
            when(probe.executeQuery()).thenReturn(result);
            doAnswer(set -> {
                when(result.next()).thenReturn(present.contains(set.<String>getArgument(1)));
                return null;
            }).when(probe).setString(eq(2), anyString());
            return probe;
        });
        return connection;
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
