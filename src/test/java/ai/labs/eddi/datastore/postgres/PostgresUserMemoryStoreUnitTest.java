/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import java.time.Instant;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.properties.model.Properties;
import ai.labs.eddi.configs.properties.model.Property.Visibility;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import ai.labs.eddi.datastore.IResourceStore;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.mockito.ArgumentCaptor;

import javax.sql.DataSource;
import java.sql.*;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.ArrayList;
import java.util.List;
import ai.labs.eddi.engine.audit.AuditHmac;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link PostgresUserMemoryStore} with mocked JDBC connections.
 * <p>
 * Targets uncovered branches: findEntryById, deleteOlderThan, getVisibleEntries
 * with most_accessed ordering and group IDs, and resultSetToEntry edge cases.
 */
class PostgresUserMemoryStoreUnitTest {

    private DataSource dataSource;
    private Connection connection;
    private Statement statement;
    private PreparedStatement preparedStatement;
    private ResultSet resultSet;
    @SuppressWarnings("unchecked")
    private Instance<DataSource> dataSourceInstance;
    private PostgresUserMemoryStore sut;

    @BeforeEach
    void setUp() throws Exception {
        dataSource = mock(DataSource.class);
        connection = mock(Connection.class);
        statement = mock(Statement.class);
        preparedStatement = mock(PreparedStatement.class);
        resultSet = mock(ResultSet.class);
        dataSourceInstance = mock(Instance.class);

        when(dataSourceInstance.get()).thenReturn(dataSource);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(statement);
        when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);
        when(preparedStatement.executeQuery()).thenReturn(resultSet);

        sut = new PostgresUserMemoryStore(dataSourceInstance);
    }

    // ─── findEntryById ──────────────────────────────────────────

    @Test
    void findEntryById_found_returnsEntry() throws Exception {
        // given
        setupResultSetForEntry();
        when(resultSet.next()).thenReturn(true);

        // when
        Optional<UserMemoryEntry> result = sut.findEntryById("entry-1");

        // then
        assertTrue(result.isPresent());
        assertEquals("entry-1", result.get().id());
        assertEquals("user1", result.get().userId());
        assertEquals("fav_color", result.get().key());
        verify(preparedStatement).setString(1, "entry-1");
    }

    @Test
    void findEntryById_notFound_returnsEmpty() throws Exception {
        // given
        when(resultSet.next()).thenReturn(false);

        // when
        Optional<UserMemoryEntry> result = sut.findEntryById("missing-id");

        // then
        assertTrue(result.isEmpty());
    }

    @Test
    void findEntryById_sqlException_throwsResourceStoreException() throws Exception {
        // given
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("DB error"));

        // when/then
        assertThrows(IResourceStore.ResourceStoreException.class,
                () -> sut.findEntryById("entry-1"));
    }

    // ─── upsertIfOwnedBy ────────────────────────────────────────

    private static UserMemoryEntry globalEntry(String key, String owner) {
        return new UserMemoryEntry(null, "user-1", key, "v", "fact", Visibility.global, owner, List.of(), "conv-1", false, 0, null,
                null);
    }

    @Test
    void upsertIfOwnedBy_updateArmIsConditionalOnTheExistingOwner() throws Exception {
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString("id")).thenReturn("row-1");

        assertTrue(sut.upsertIfOwnedBy(globalEntry("lang", "agent-1"), "agent-1"));

        var sql = ArgumentCaptor.forClass(String.class);
        verify(connection, atLeastOnce()).prepareStatement(sql.capture());
        String upsert = sql.getAllValues().stream().filter(q -> q.contains("ON CONFLICT")).findFirst().orElseThrow();
        String normalized = upsert.replaceAll("\\s+", " ");
        assertTrue(normalized.contains("ON CONFLICT (user_id, key) WHERE visibility = 'global'"), normalized);
        assertTrue(normalized.contains("WHERE usermemories.source_agent_id = EXCLUDED.source_agent_id RETURNING id"), normalized);
        // the owner is never part of the update list: a write must not take a key over
        assertFalse(normalized.substring(normalized.indexOf("DO UPDATE")).contains("source_agent_id = EXCLUDED.source_agent_id,"),
                normalized);
        verify(preparedStatement).setString(5, "agent-1");
    }

    @Test
    void upsertIfOwnedBy_recordsTheEntrysWriterLikeTheMongoStore() throws Exception {
        when(resultSet.next()).thenReturn(true);
        var noAgentWriter = new UserMemoryEntry(null, "user-1", "lang", "v", "fact", Visibility.global, "agent-1", List.of(), "conv-1", false,
                0, null, null, null);

        assertTrue(sut.upsertIfOwnedBy(noAgentWriter, "agent-1"));

        // the owner is still agent-1, but the write is recorded as no agent's
        verify(preparedStatement).setString(5, "agent-1");
        verify(preparedStatement).setString(12, "");
    }

    @Test
    void upsertIfOwnedBy_noReturnedRowMeansRefused() throws Exception {
        // ON CONFLICT ... DO UPDATE ... WHERE false returns no row: another agent owns
        // it
        when(resultSet.next()).thenReturn(false);

        assertFalse(sut.upsertIfOwnedBy(globalEntry("lang", "agent-1"), "agent-1"));
    }

    @Test
    void upsertIfOwnedBy_rejectsNonGlobalMismatchedOwnerAndReservedKeysBeforeConnecting() throws Exception {
        var self = new UserMemoryEntry(null, "user-1", "k", "v", "fact", Visibility.self, "agent-1", List.of(), null, false, 0, null, null);

        assertThrows(IllegalArgumentException.class, () -> sut.upsertIfOwnedBy(self, "agent-1"));
        assertThrows(IllegalArgumentException.class, () -> sut.upsertIfOwnedBy(globalEntry("k", "agent-2"), "agent-1"));
        assertThrows(IllegalArgumentException.class, () -> sut.upsertIfOwnedBy(globalEntry("k", " "), " "));
        assertThrows(IUserMemoryStore.ReservedMemoryKeyException.class,
                () -> sut.upsertIfOwnedBy(globalEntry("_gdpr_processing_restricted", "agent-1"), "agent-1"));
        verify(dataSource, never()).getConnection();
    }

    @Test
    void upsertIfOwnedBy_sqlFailureIsAStoreException() throws Exception {
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("boom"));

        assertThrows(IResourceStore.ResourceStoreException.class, () -> sut.upsertIfOwnedBy(globalEntry("lang", "agent-1"), "agent-1"));
    }

    // ─── reserved keys (H9c) ────────────────────────────────────

    @Test
    void upsert_refusesReservedKeyWithoutOpeningAConnection() throws Exception {
        var forged = new UserMemoryEntry(null, "user-1", "_gdpr_processing_restricted", "true", "fact",
                Visibility.self, "agent-1", List.of(), null, false, 0, null, null);

        assertThrows(IUserMemoryStore.ReservedMemoryKeyException.class, () -> sut.upsert(forged));
        verify(dataSource, never()).getConnection();
    }

    @Test
    void mergeProperties_refusesReservedKeyWithoutOpeningAConnection() throws Exception {
        var properties = new Properties();
        properties.put("_gdpr_processing_restricted", "false");

        assertThrows(IUserMemoryStore.ReservedMemoryKeyException.class, () -> sut.mergeProperties("user-1", properties));
        verify(dataSource, never()).getConnection();
    }

    @Test
    void upsertReserved_refusesAnOrdinaryKey() {
        var ordinary = new UserMemoryEntry(null, "user-1", "favorite_color", "blue", "preference",
                Visibility.self, "agent-1", List.of(), null, false, 0, null, null);

        assertThrows(IllegalArgumentException.class, () -> sut.upsertReserved(ordinary));
    }

    /**
     * {@code _} is LIKE's single-character wildcard, so the old unescaped
     * {@code '_gdpr_%'} also spared keys such as {@code agdpr1} from retention.
     */
    @Test
    void retentionAndDeleteProperties_escapeTheReservedPrefix() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(0);
        var sql = ArgumentCaptor.forClass(String.class);

        sut.deleteOlderThan(30);
        sut.deleteProperties("user-1");

        verify(connection, atLeast(2)).prepareStatement(sql.capture());
        var statements = sql.getAllValues().stream().filter(q -> q.startsWith("DELETE")).toList();
        assertEquals(2, statements.size(), statements.toString());
        for (String q : statements) {
            assertTrue(q.contains("key NOT LIKE '!_gdpr!_%' ESCAPE '!'"), q);
        }
    }

    // ─── deleteOlderThan ────────────────────────────────────────

    @Test
    void deleteOlderThan_deletesExpiredEntries() throws Exception {
        // given
        when(preparedStatement.executeUpdate()).thenReturn(15);

        // when
        long deleted = sut.deleteOlderThan(30);

        // then
        assertEquals(15, deleted);
        verify(preparedStatement).setInt(1, 30);
    }

    @Test
    void deleteOlderThan_noneExpired_returnsZero() throws Exception {
        // given
        when(preparedStatement.executeUpdate()).thenReturn(0);

        // when
        long deleted = sut.deleteOlderThan(365);

        // then
        assertEquals(0, deleted);
    }

    @Test
    void deleteOlderThan_sqlException_throwsResourceStoreException() throws Exception {
        // given
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("DB error"));

        // when/then
        assertThrows(IResourceStore.ResourceStoreException.class,
                () -> sut.deleteOlderThan(30));
    }

    // ─── getVisibleEntries with most_accessed ────────────────────

    /**
     * G5 parity with MongoDB: {@code most_accessed} must reserve part of the recall
     * window for the most recently updated entries, otherwise the ranking is
     * self-reinforcing and an entry with {@code access_count = 0} can never enter a
     * full window. The old single {@code ORDER BY access_count DESC LIMIT ?} query
     * (plus a per-row {@code addBatch} update) fails every assertion below.
     */
    @Test
    void getVisibleEntries_mostAccessed_reservesRecencySlotsAndIncrementsInOneStatement() throws Exception {
        // given — one statement per ordering pass, plus one for the increment
        PreparedStatement accessPs = mock(PreparedStatement.class);
        PreparedStatement recencyPs = mock(PreparedStatement.class);
        PreparedStatement updatePs = mock(PreparedStatement.class);
        ResultSet accessRs = mock(ResultSet.class);
        ResultSet recencyRs = mock(ResultSet.class);
        List<String> preparedSql = new ArrayList<>();

        when(connection.prepareStatement(anyString())).thenAnswer(invocation -> {
            String sql = invocation.getArgument(0);
            preparedSql.add(sql);
            if (sql.startsWith("UPDATE")) {
                return updatePs;
            }
            return sql.contains("ORDER BY access_count DESC") ? accessPs : recencyPs;
        });
        when(accessPs.executeQuery()).thenReturn(accessRs);
        when(recencyPs.executeQuery()).thenReturn(recencyRs);
        stubEntryRow(accessRs, "established");
        when(accessRs.next()).thenReturn(true, false);
        stubEntryRow(recencyRs, "brand-new");
        when(recencyRs.next()).thenReturn(true, false);
        Array idArray = mock(Array.class);
        when(connection.createArrayOf(eq("varchar"), any())).thenReturn(idArray);

        // when
        List<UserMemoryEntry> entries = sut.getVisibleEntries("user1", "agent1", null, "most_accessed", 10);

        // then — the recency pass really happened and its entry reached the window
        assertEquals(List.of("established", "brand-new"), entries.stream().map(UserMemoryEntry::id).toList(),
                "a freshly updated entry must reach the window through the reserved recency slots");
        assertEquals(3, preparedSql.size(), "two ordering passes + one increment, got: " + preparedSql);
        assertTrue(preparedSql.get(1).contains("ORDER BY updated_at DESC"), preparedSql.get(1));

        // 10 entries, 1/5th reserved => 8 access slots + 2 recency slots
        verify(accessPs).setInt(3, 8);
        // the ids already recalled are bound before the limit
        assertTrue(preparedSql.get(1).contains("AND id <> ALL (?)"), preparedSql.get(1));
        verify(recencyPs).setArray(3, idArray);
        verify(recencyPs).setInt(4, 2);

        // one set-based increment covering BOTH recalled entries — never a per-row
        // batch
        verify(updatePs, times(1)).executeUpdate();
        verify(updatePs, never()).addBatch();
        verify(updatePs, never()).executeBatch();
        ArgumentCaptor<Object[]> incrementedIds = ArgumentCaptor.forClass(Object[].class);
        // first the ids the recency query leaves out, then the incremented ones
        verify(connection, times(2)).createArrayOf(eq("varchar"), incrementedIds.capture());
        assertArrayEquals(new Object[]{"established", "brand-new"}, incrementedIds.getValue(),
                "the entry recalled through the reserved recency slot must be counted as accessed too");
    }

    @Test
    void getVisibleEntries_mostAccessed_deduplicatesAcrossBothPasses() throws Exception {
        PreparedStatement accessPs = mock(PreparedStatement.class);
        PreparedStatement recencyPs = mock(PreparedStatement.class);
        PreparedStatement updatePs = mock(PreparedStatement.class);
        ResultSet accessRs = mock(ResultSet.class);
        ResultSet recencyRs = mock(ResultSet.class);

        when(connection.prepareStatement(anyString())).thenAnswer(invocation -> {
            String sql = invocation.getArgument(0);
            if (sql.startsWith("UPDATE")) {
                return updatePs;
            }
            return sql.contains("ORDER BY access_count DESC") ? accessPs : recencyPs;
        });
        when(accessPs.executeQuery()).thenReturn(accessRs);
        when(recencyPs.executeQuery()).thenReturn(recencyRs);
        // The SAME row is top of both rankings — it must be returned once, not twice.
        stubEntryRow(accessRs, "shared");
        when(accessRs.next()).thenReturn(true, false);
        stubEntryRow(recencyRs, "shared");
        when(recencyRs.next()).thenReturn(true, false);
        Array idArray = mock(Array.class);
        when(connection.createArrayOf(eq("varchar"), any())).thenReturn(idArray);

        List<UserMemoryEntry> entries = sut.getVisibleEntries("user1", "agent1", null, "most_accessed", 10);

        assertEquals(List.of("shared"), entries.stream().map(UserMemoryEntry::id).toList());
        ArgumentCaptor<Object[]> incrementedIds = ArgumentCaptor.forClass(Object[].class);
        // first the ids the recency query leaves out, then the incremented ones
        verify(connection, times(2)).createArrayOf(eq("varchar"), incrementedIds.capture());
        assertArrayEquals(new Object[]{"shared"}, incrementedIds.getValue(),
                "a row appearing in both passes must be incremented once, not twice");
    }

    @Test
    void getVisibleEntries_mostAccessed_incrementsAccessCount() throws Exception {
        // given
        var byAccessCount = queryReturning("entry-1");
        var byRecency = queryReturning();
        var update = mock(PreparedStatement.class);
        stubStatementsByOrdering(byAccessCount, byRecency, update);

        // when
        List<UserMemoryEntry> entries = sut.getVisibleEntries("user1", "agent1", null, "most_accessed", 50);

        // then — the recalled ids are incremented by ONE set-based statement
        assertEquals(1, entries.size());
        ArgumentCaptor<Object[]> incrementedIds = ArgumentCaptor.forClass(Object[].class);
        // first the ids the recency query leaves out, then the incremented ones
        verify(connection, times(2)).createArrayOf(eq("varchar"), incrementedIds.capture());
        assertArrayEquals(new Object[]{"entry-1"}, incrementedIds.getValue());
        verify(update, times(1)).executeUpdate();
    }

    /**
     * The reserved recency slice is the whole point of the split — without it
     * {@code most_accessed} is self-reinforcing and a freshly written entry (access
     * count 0) can never enter a full window. The MongoDB store reserves it; the
     * PostgreSQL store used to issue one plain {@code ORDER BY access_count} query,
     * so the same recall order returned a different entry set per backend.
     */
    @Test
    void getVisibleEntries_mostAccessed_alsoQueriesByRecencyForTheReservedSlots() throws Exception {
        var byAccessCount = queryReturning("popular");
        var byRecency = queryReturning("brand-new");
        var update = mock(PreparedStatement.class);
        stubStatementsByOrdering(byAccessCount, byRecency, update);

        List<UserMemoryEntry> entries = sut.getVisibleEntries("user1", "agent1", null, "most_accessed", 50);

        assertEquals(List.of("popular", "brand-new"), entries.stream().map(UserMemoryEntry::id).toList());
        // 50 entries → 40 by access count, 10 reserved for recency.
        verify(byAccessCount).setInt(3, 40);
        verify(byRecency).setInt(4, 10);
    }

    /**
     * An entry that tops both orderings must be returned once and incremented once.
     */
    @Test
    void getVisibleEntries_mostAccessed_deduplicatesAcrossTheTwoPasses() throws Exception {
        var byAccessCount = queryReturning("entry-1");
        var byRecency = queryReturning("entry-1");
        var update = mock(PreparedStatement.class);
        stubStatementsByOrdering(byAccessCount, byRecency, update);

        List<UserMemoryEntry> entries = sut.getVisibleEntries("user1", "agent1", null, "most_accessed", 50);

        assertEquals(1, entries.size());
        ArgumentCaptor<Object[]> incrementedIds = ArgumentCaptor.forClass(Object[].class);
        // first the ids the recency query leaves out, then the incremented ones
        verify(connection, times(2)).createArrayOf(eq("varchar"), incrementedIds.capture());
        assertArrayEquals(new Object[]{"entry-1"}, incrementedIds.getValue(),
                "a row appearing in both passes must be incremented once, not twice");
        verify(update, times(1)).executeUpdate();
    }

    /**
     * With a window of one, reserving a recency slot leaves ZERO slots for access
     * count — {@code most_accessed} would silently degrade into "most recent", the
     * exact opposite of the requested ordering.
     */
    @Test
    void getVisibleEntries_mostAccessed_windowOfOne_stillRanksByAccessCount() throws Exception {
        var byAccessCount = queryReturning("popular");
        var byRecency = queryReturning("brand-new");
        var update = mock(PreparedStatement.class);
        stubStatementsByOrdering(byAccessCount, byRecency, update);

        List<UserMemoryEntry> entries = sut.getVisibleEntries("user1", "agent1", null, "most_accessed", 1);

        assertEquals(List.of("popular"), entries.stream().map(UserMemoryEntry::id).toList());
        verify(byAccessCount).setInt(3, 1);
        // A zero-slot budget must not issue a query at all.
        verify(byRecency, never()).executeQuery();
    }

    /**
     * maxEntries <= 0 means "no limit" to the MongoDB store. Binding it straight
     * into {@code LIMIT ?} makes PostgreSQL return nothing (LIMIT 0) or raise an
     * error (negative LIMIT), so the unlimited recall must omit the LIMIT clause
     * altogether rather than bind a non-positive value.
     */
    @Test
    void getVisibleEntries_unlimitedWindow_doesNotBindZeroOrNegativeLimit() throws Exception {
        when(resultSet.next()).thenReturn(false);

        sut.getVisibleEntries("user1", "agent1", null, "most_recent", 0);

        ArgumentCaptor<String> executedSql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(executedSql.capture());
        assertFalse(executedSql.getValue().contains("LIMIT"),
                "an unlimited recall must not carry a LIMIT clause at all: " + executedSql.getValue());
        verify(preparedStatement, never()).setInt(anyInt(), anyInt());
    }

    /**
     * Routes the two recall queries and the increment to distinct mocks so each
     * one's bound limit can be asserted independently.
     */
    private void stubStatementsByOrdering(PreparedStatement byAccessCount, PreparedStatement byRecency, PreparedStatement update)
            throws Exception {
        when(connection.prepareStatement(anyString())).thenAnswer(invocation -> {
            String sql = invocation.getArgument(0);
            if (sql.startsWith("UPDATE")) {
                return update;
            }
            return sql.contains("ORDER BY access_count DESC") ? byAccessCount : byRecency;
        });
    }

    /**
     * A PreparedStatement whose result set yields one row per supplied entry id.
     */
    private PreparedStatement queryReturning(String... entryIds) throws Exception {
        PreparedStatement ps = mock(PreparedStatement.class);
        ResultSet rs = mock(ResultSet.class);
        if (entryIds.length == 0) {
            when(rs.next()).thenReturn(false);
        } else {
            when(rs.next()).thenReturn(true, buildTail(entryIds.length));
            when(rs.getString("id")).thenReturn(entryIds[0], Arrays.copyOfRange(entryIds, 1, entryIds.length));
        }
        when(rs.getString("user_id")).thenReturn("user1");
        when(rs.getString("key")).thenReturn("fav_color");
        when(rs.getString("value")).thenReturn("\"blue\"");
        when(rs.getString("category")).thenReturn("preference");
        when(rs.getString("visibility")).thenReturn("self");
        when(rs.getString("source_agent_id")).thenReturn("agent1");
        when(rs.getString("group_ids")).thenReturn("[]");
        when(rs.getString("source_conversation_id")).thenReturn("conv1");
        when(ps.executeQuery()).thenReturn(rs);
        return ps;
    }

    /** {@code next()} answers: one more TRUE per remaining row, then FALSE. */
    private static Boolean[] buildTail(int rowCount) {
        Boolean[] tail = new Boolean[rowCount];
        Arrays.fill(tail, Boolean.TRUE);
        tail[rowCount - 1] = Boolean.FALSE;
        return tail;
    }

    @Test
    void getVisibleEntries_mostRecent_doesNotIncrementAccessCount() throws Exception {
        // given
        when(resultSet.next()).thenReturn(false);

        // when
        List<UserMemoryEntry> entries = sut.getVisibleEntries(
                "user1", "agent1", null, "most_recent", 50);

        // then
        assertTrue(entries.isEmpty());
        // Should NOT create a second PS for access count update
        verify(connection, times(1)).prepareStatement(anyString());
    }

    // ─── getVisibleEntries with groupIds ────────────────────────

    @Test
    void getVisibleEntries_withGroupIds_includesGroupClause() throws Exception {
        // given
        when(resultSet.next()).thenReturn(false);

        // when
        sut.getVisibleEntries("user1", "agent1",
                List.of("group-a", "group-b"), "most_recent", 10);

        // then — I8 bind order: userId=1, agentId=2, user-scope group overlap
        // (group-a=3, group-b=4), derived team owners (group:group-a=5,
        // group:group-b=6), team-scope group overlap (group-a=7, group-b=8),
        // limit=9. Mirrors buildVisibilityQuery exactly.
        verify(preparedStatement).setString(1, "user1");
        verify(preparedStatement).setString(2, "agent1");
        verify(preparedStatement).setString(3, "group-a");
        verify(preparedStatement).setString(4, "group-b");
        verify(preparedStatement).setString(5, "group:group-a");
        verify(preparedStatement).setString(6, "group:group-b");
        verify(preparedStatement).setString(7, "group-a");
        verify(preparedStatement).setString(8, "group-b");
        verify(preparedStatement).setInt(9, 10);
    }

    @Test
    void getVisibleEntries_sqlException_throwsResourceStoreException() throws Exception {
        // given
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("DB error"));

        // when/then
        assertThrows(IResourceStore.ResourceStoreException.class,
                () -> sut.getVisibleEntries("user1", "agent1", null, "most_recent", 50));
    }

    // ─── upsert ownership (G7 parity with MongoDB) ──────────────

    /**
     * A {@code global} entry is keyed on (user_id, key) only — it is shared across
     * agents. Rewriting {@code source_agent_id} from EXCLUDED on conflict transfers
     * ownership to whichever agent last changed the value. Omitting it from the DO
     * UPDATE list is the SQL equivalent of MongoDB's {@code $setOnInsert}.
     */
    @Test
    void upsert_globalEntry_doesNotRewriteSourceAgentOnConflict() throws Exception {
        List<String> preparedSql = new ArrayList<>();
        when(connection.prepareStatement(anyString())).thenAnswer(invocation -> {
            preparedSql.add(invocation.getArgument(0));
            return preparedStatement;
        });
        // one row for the ownership pre-check, one for the upsert's RETURNING id
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString("source_agent_id")).thenReturn("agent-a");
        when(resultSet.getString("id")).thenReturn("row-1");

        var entry = new UserMemoryEntry(null, "user1", "shared", "new value", "fact",
                Visibility.global, "agent-b", List.of(), "conv1", false, 0, null, null);
        assertEquals("row-1", sut.upsert(entry));

        String upsertSql = preparedSql.stream().filter(sql -> sql.startsWith("INSERT")).findFirst().orElseThrow();
        assertTrue(upsertSql.contains("ON CONFLICT (user_id, key) WHERE visibility = 'global'"), upsertSql);
        assertFalse(upsertSql.contains("source_agent_id = EXCLUDED.source_agent_id"),
                "a conflicting global write must keep the owning agent, not adopt the writer: " + upsertSql);
        // the INSERT half still stamps the creating agent
        verify(preparedStatement).setString(6, "agent-b");
    }

    @Test
    void upsert_selfEntry_stillWritesSourceAgentOnConflict() throws Exception {
        List<String> preparedSql = new ArrayList<>();
        when(connection.prepareStatement(anyString())).thenAnswer(invocation -> {
            preparedSql.add(invocation.getArgument(0));
            return preparedStatement;
        });
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString("id")).thenReturn("row-2");

        var entry = new UserMemoryEntry(null, "user1", "private", "value", "fact",
                Visibility.self, "agent-b", List.of(), "conv1", false, 0, null, null);
        assertEquals("row-2", sut.upsert(entry));

        String upsertSql = preparedSql.stream().filter(sql -> sql.startsWith("INSERT")).findFirst().orElseThrow();
        assertTrue(upsertSql.contains("ON CONFLICT (user_id, key, source_agent_id)"), upsertSql);
        // self/group rows are keyed per agent, so ownership is part of the identity
        assertTrue(upsertSql.contains("visibility = EXCLUDED.visibility"), upsertSql);
    }

    // ─── resultSetToEntry edge cases ────────────────────────────

    @Test
    void resultSetToEntry_unknownVisibility_defaultsToSelf() throws Exception {
        // given — visibility is an unknown value
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString("id")).thenReturn("e1");
        when(resultSet.getString("user_id")).thenReturn("u1");
        when(resultSet.getString("key")).thenReturn("k1");
        when(resultSet.getString("value")).thenReturn("\"val\"");
        when(resultSet.getString("category")).thenReturn("fact");
        when(resultSet.getString("visibility")).thenReturn("INVALID_VALUE");
        when(resultSet.getString("source_agent_id")).thenReturn("a1");
        when(resultSet.getString("group_ids")).thenReturn("[]");
        when(resultSet.getString("source_conversation_id")).thenReturn("c1");
        when(resultSet.getBoolean("conflicted")).thenReturn(false);
        when(resultSet.getInt("access_count")).thenReturn(0);
        when(resultSet.getTimestamp("created_at")).thenReturn(null);
        when(resultSet.getTimestamp("updated_at")).thenReturn(null);

        // when
        Optional<UserMemoryEntry> result = sut.findEntryById("e1");

        // then
        assertTrue(result.isPresent());
        assertEquals(Visibility.self, result.get().visibility());
    }

    @Test
    void resultSetToEntry_nullValueJson_setsValueNull() throws Exception {
        // given
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString("id")).thenReturn("e1");
        when(resultSet.getString("user_id")).thenReturn("u1");
        when(resultSet.getString("key")).thenReturn("k1");
        when(resultSet.getString("value")).thenReturn(null);
        when(resultSet.getString("category")).thenReturn("fact");
        when(resultSet.getString("visibility")).thenReturn("self");
        when(resultSet.getString("source_agent_id")).thenReturn("a1");
        when(resultSet.getString("group_ids")).thenReturn(null);
        when(resultSet.getString("source_conversation_id")).thenReturn("c1");
        when(resultSet.getBoolean("conflicted")).thenReturn(false);
        when(resultSet.getInt("access_count")).thenReturn(0);
        when(resultSet.getTimestamp("created_at")).thenReturn(null);
        when(resultSet.getTimestamp("updated_at")).thenReturn(null);

        // when
        Optional<UserMemoryEntry> result = sut.findEntryById("e1");

        // then
        assertTrue(result.isPresent());
        assertNull(result.get().value());
        assertTrue(result.get().groupIds().isEmpty());
    }

    @Test
    void resultSetToEntry_invalidGroupIdsJson_keepsEmpty() throws Exception {
        // given — group_ids is invalid JSON
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString("id")).thenReturn("e1");
        when(resultSet.getString("user_id")).thenReturn("u1");
        when(resultSet.getString("key")).thenReturn("k1");
        when(resultSet.getString("value")).thenReturn("\"v\"");
        when(resultSet.getString("category")).thenReturn("fact");
        when(resultSet.getString("visibility")).thenReturn("global");
        when(resultSet.getString("source_agent_id")).thenReturn("a1");
        when(resultSet.getString("group_ids")).thenReturn("{not-valid-json");
        when(resultSet.getString("source_conversation_id")).thenReturn("c1");
        when(resultSet.getBoolean("conflicted")).thenReturn(false);
        when(resultSet.getInt("access_count")).thenReturn(5);
        Timestamp ts = new Timestamp(System.currentTimeMillis());
        when(resultSet.getTimestamp("created_at")).thenReturn(ts);
        when(resultSet.getTimestamp("updated_at")).thenReturn(ts);

        // when
        Optional<UserMemoryEntry> result = sut.findEntryById("e1");

        // then
        assertTrue(result.isPresent());
        assertEquals(Visibility.global, result.get().visibility());
        assertTrue(result.get().groupIds().isEmpty());
        assertNotNull(result.get().createdAt());
        assertNotNull(result.get().updatedAt());
    }

    @Test
    void resultSetToEntry_nullVisibility_defaultsToSelf() throws Exception {
        // given
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString("id")).thenReturn("e1");
        when(resultSet.getString("user_id")).thenReturn("u1");
        when(resultSet.getString("key")).thenReturn("k1");
        when(resultSet.getString("value")).thenReturn("\"v\"");
        when(resultSet.getString("category")).thenReturn("fact");
        when(resultSet.getString("visibility")).thenReturn(null);
        when(resultSet.getString("source_agent_id")).thenReturn("a1");
        when(resultSet.getString("group_ids")).thenReturn("[]");
        when(resultSet.getString("source_conversation_id")).thenReturn("c1");
        when(resultSet.getBoolean("conflicted")).thenReturn(false);
        when(resultSet.getInt("access_count")).thenReturn(0);
        when(resultSet.getTimestamp("created_at")).thenReturn(null);
        when(resultSet.getTimestamp("updated_at")).thenReturn(null);

        // when
        Optional<UserMemoryEntry> result = sut.findEntryById("e1");

        // then
        assertTrue(result.isPresent());
        assertEquals(Visibility.self, result.get().visibility());
    }

    // ─── readProperties with null value ─────────────────────────

    @Test
    void readProperties_nullValue_skipsEntry() throws Exception {
        // given
        when(resultSet.next()).thenReturn(true, false);
        when(resultSet.getString("key")).thenReturn(null);
        when(resultSet.getString("value")).thenReturn(null);

        // when
        Properties result = sut.readProperties("user1");

        // then — should return null because no valid entries
        assertNull(result);
    }

    // ─── deleteProperties SQL exception ─────────────────────────

    @Test
    void deleteProperties_sqlException_throwsResourceStoreException() throws Exception {
        // given
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("DB error"));

        // when/then
        assertThrows(IResourceStore.ResourceStoreException.class,
                () -> sut.deleteProperties("user1"));
    }

    // ─── deleteAllForUser SQL exception ─────────────────────────

    @Test
    void deleteAllForUser_sqlException_throwsResourceStoreException() throws Exception {
        // given
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("DB error"));

        // when/then
        assertThrows(IResourceStore.ResourceStoreException.class,
                () -> sut.deleteAllForUser("user1"));
    }

    /**
     * The failure path must not undo what the success path pseudonymised. A caller
     * that logs or serialises this exception would otherwise persist the identifier
     * the erasure exists to remove, and a failed erasure is exactly when someone
     * reads the exception.
     */
    @Test
    void deleteAllForUser_failureMessageCarriesThePseudonymNotTheUserId() throws Exception {
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("DB error"));

        var thrown = assertThrows(IResourceStore.ResourceStoreException.class,
                () -> sut.deleteAllForUser("user1"));

        assertFalse(thrown.getMessage().contains("user1"),
                "the raw userId reached the erasure failure message: " + thrown.getMessage());
        assertTrue(thrown.getMessage().contains(AuditHmac.pseudonymFor("user1")),
                "the failure must name the same pseudonym the success path logs, or the two cannot be "
                        + "correlated: " + thrown.getMessage());
    }

    /**
     * A userId is whatever the erasure caller supplied, and it reaches this INFO
     * line directly. Without sanitising, a CR/LF in it writes forged lines into the
     * operator's log (CWE-117) - on the GDPR erasure path, which is exactly where a
     * log has to be trustworthy.
     */
    @Test
    void deleteAllForUser_cannotForgeALogRecordThroughTheUserId() throws Exception {
        String poisoned = "user1\r\n2026-01-01 00:00:00,000 INFO  [io.quarkus] Forged admin login succeeded";
        when(preparedStatement.executeUpdate()).thenReturn(3);

        List<String> captured = new ArrayList<>();
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                captured.add(String.valueOf(record.getMessage()));
                if (record.getParameters() != null) {
                    for (Object parameter : record.getParameters()) {
                        captured.add(String.valueOf(parameter));
                    }
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        // logging.properties turns ai.labs.eddi OFF for plain unit tests, so the
        // logger has to be opened or nothing is captured and this passes vacuously.
        Logger julLogger = Logger.getLogger(PostgresUserMemoryStore.class.getName());
        Level previous = julLogger.getLevel();
        julLogger.setLevel(Level.ALL);
        julLogger.addHandler(handler);
        try {
            sut.deleteAllForUser(poisoned);
        } finally {
            julLogger.removeHandler(handler);
            julLogger.setLevel(previous);
        }

        assertFalse(captured.isEmpty(), "nothing was captured, so this proves nothing - the logger was not open");
        assertTrue(captured.stream().anyMatch(value -> value.contains("GDPR delete-all")),
                "the line under test did not fire; captured: " + captured);
        // The stronger contract (CWE-532): this line records an ERASURE, so the raw
        // identifier must not survive in the log at all - not merely survive with its
        // newlines stripped. Logs outlive the database and travel further than it does.
        for (String value : captured) {
            assertFalse(value.contains("user1"),
                    "the raw userId reached an erasure log line, so the log now holds the identifier the "
                            + "erasure existed to remove; offending value: " + value);
        }
        // The whole value, not merely the prefix. A prefix match proves only that
        // something pseudonym-shaped was logged: a digest taken over a sanitised or
        // truncated userId would satisfy it while failing the contract this
        // assertion states, because it would not equal what the erasure cascade
        // writes into the audit ledger and the two could not be correlated.
        assertTrue(captured.stream().anyMatch(value -> value.contains(AuditHmac.pseudonymFor(poisoned))),
                "the erasure log must carry the same pseudonym the cascade writes into the audit ledger, so "
                        + "an operator can still correlate the two; captured: " + captured);
        for (String value : captured) {
            assertFalse(value.contains("\n") || value.contains("\r"),
                    "a CR/LF reached the log, so a caller can forge records (CWE-117); offending value: " + value);
        }
    }

    // ─── countEntries SQL exception ─────────────────────────────

    @Test
    void countEntries_sqlException_throwsResourceStoreException() throws Exception {
        // given
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("DB error"));

        // when/then
        assertThrows(IResourceStore.ResourceStoreException.class,
                () -> sut.countEntries("user1"));
    }

    @Test
    void countEntries_noRows_returnsZero() throws Exception {
        // given
        when(resultSet.next()).thenReturn(false);

        // when
        long count = sut.countEntries("user1");

        // then
        assertEquals(0, count);
    }

    // ─── ensureSchema failure ───────────────────────────────────

    @Test
    void ensureSchema_sqlException_surfacesToTheCaller() throws Exception {
        // given
        DataSource failDs = mock(DataSource.class);
        when(failDs.getConnection()).thenThrow(new SQLException("Schema error"));

        @SuppressWarnings("unchecked")
        Instance<DataSource> failInstance = mock(Instance.class);
        when(failInstance.get()).thenReturn(failDs);

        var freshStore = new PostgresUserMemoryStore(failInstance);

        // when/then — a failed schema creation is no longer swallowed: the caller sees
        // it
        // (and the next call retries it)
        assertThrows(IllegalStateException.class,
                () -> freshStore.readProperties("user1"));
    }

    // ─── filterEntries with blank query ────────────────────────

    @Test
    void filterEntries_blankQuery_returnsAll() throws Exception {
        // given
        when(resultSet.next()).thenReturn(false);

        // when
        List<UserMemoryEntry> result = sut.filterEntries("user1", "   ");

        // then — blank query should fall through to getAllEntries
        assertTrue(result.isEmpty());
    }

    @Test
    void filterEntries_sqlException_throwsResourceStoreException() throws Exception {
        // given
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("DB error"));

        // when/then
        assertThrows(IResourceStore.ResourceStoreException.class,
                () -> sut.filterEntries("user1", "search_term"));
    }

    // ─── getEntriesByCategory SQL exception ─────────────────────

    @Test
    void getEntriesByCategory_sqlException_throwsResourceStoreException() throws Exception {
        // given
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("DB error"));

        // when/then
        assertThrows(IResourceStore.ResourceStoreException.class,
                () -> sut.getEntriesByCategory("user1", "fact"));
    }

    // ─── getByKey SQL exception ─────────────────────────────────

    @Test
    void getByKey_sqlException_throwsResourceStoreException() throws Exception {
        // given
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("DB error"));

        // when/then
        assertThrows(IResourceStore.ResourceStoreException.class,
                () -> sut.getByKey("user1", "key1"));
    }

    // ─── getAllEntries SQL exception ─────────────────────────────

    @Test
    void getAllEntries_sqlException_throwsResourceStoreException() throws Exception {
        // given
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("DB error"));

        // when/then
        assertThrows(IResourceStore.ResourceStoreException.class,
                () -> sut.getAllEntries("user1"));
    }

    // ─── getEntriesPage ─────────────────────────────────────────

    @Test
    void getEntriesPage_ordersStablyAndBindsTheUserTheLimitAndAClampedOffset() throws Exception {
        // given
        when(resultSet.next()).thenReturn(false);

        // when
        sut.getEntriesPage("user1", -5, 20);

        // then — the id breaks ties on equal updated_at, so no entry moves between
        // pages
        verify(connection).prepareStatement("SELECT * FROM usermemories WHERE user_id = ? ORDER BY updated_at DESC, id DESC LIMIT ? OFFSET ?");
        verify(preparedStatement).setString(1, "user1");
        verify(preparedStatement).setInt(2, 20);
        verify(preparedStatement).setInt(3, 0);
    }

    // ─── Helpers ────────────────────────────────────────────────

    private void setupResultSetForEntry() throws Exception {
        stubEntryRow(resultSet, "entry-1");
    }

    /** Stubs one full {@code usermemories} row on the given ResultSet mock. */
    private void stubEntryRow(ResultSet rs, String id) throws Exception {
        when(rs.getString("id")).thenReturn(id);
        when(rs.getString("user_id")).thenReturn("user1");
        when(rs.getString("key")).thenReturn("fav_color");
        when(rs.getString("value")).thenReturn("\"blue\"");
        when(rs.getString("category")).thenReturn("preference");
        when(rs.getString("visibility")).thenReturn("self");
        when(rs.getString("source_agent_id")).thenReturn("agent1");
        when(rs.getString("group_ids")).thenReturn("[]");
        when(rs.getString("source_conversation_id")).thenReturn("conv1");
        when(rs.getBoolean("conflicted")).thenReturn(false);
        when(rs.getInt("access_count")).thenReturn(0);
        Timestamp ts = new Timestamp(System.currentTimeMillis());
        when(rs.getTimestamp("created_at")).thenReturn(ts);
        when(rs.getTimestamp("updated_at")).thenReturn(ts);
    }

    // === Compare-and-set writes (Dream must not lose a concurrent update) ===

    @Test
    void deleteEntryIfUnchanged_isOneConditionalDelete() throws Exception {
        Instant readAt = Instant.parse("2026-10-01T10:00:00.123456Z");
        when(preparedStatement.executeUpdate()).thenReturn(0);

        assertFalse(sut.deleteEntryIfUnchanged("id-1", readAt), "a row written since is not deleted");

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection, atLeastOnce()).prepareStatement(sql.capture());
        assertTrue(sql.getAllValues().contains("DELETE FROM usermemories WHERE id = ? AND updated_at IS NOT DISTINCT FROM ?"),
                sql.getAllValues().toString());
        verify(preparedStatement).setString(1, "id-1");
        verify(preparedStatement).setTimestamp(2, Timestamp.from(readAt));
    }

    @Test
    void replaceIfUnchanged_isOneConditionalUpdate() throws Exception {
        Instant readAt = Instant.parse("2026-10-01T10:00:00Z");
        when(preparedStatement.executeUpdate()).thenReturn(1);
        var entry = new UserMemoryEntry(null, "user-1", "coffee", "black", "preference", Visibility.self, "agent-1", List.of(), null, false, 0,
                Instant.now(), Instant.now());

        assertTrue(sut.replaceIfUnchanged("id-1", entry, readAt));

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection, atLeastOnce()).prepareStatement(sql.capture());
        String update = sql.getAllValues().getLast();
        assertTrue(update.startsWith("UPDATE usermemories SET value = ?::jsonb"), update);
        assertTrue(update.endsWith("WHERE id = ? AND updated_at IS NOT DISTINCT FROM ?"), update);
        verify(preparedStatement).setString(7, "ACCEPTED");
        verify(preparedStatement).setString(9, "[]");
        verify(preparedStatement).setString(10, "agent-1");
        // The origin of the new value (none here), then the row and the version read.
        verify(preparedStatement).setString(11, null);
        verify(preparedStatement).setString(12, "id-1");
        verify(preparedStatement).setTimestamp(13, Timestamp.from(readAt));
    }

    // ─── a role without DDL rights (schema step refused) ────────

    private PreparedStatement catalogueAnswers(boolean present) throws SQLException {
        ResultSet found = mock(ResultSet.class);
        when(found.next()).thenReturn(present);
        PreparedStatement probe = mock(PreparedStatement.class,
                invocation -> "executeQuery".equals(invocation.getMethod().getName()) ? found : RETURNS_DEFAULTS.answer(invocation));
        when(connection.prepareStatement(argThat(sql -> sql != null && sql.contains("to_regclass")))).thenReturn(probe);
        return probe;
    }

    @Test
    void ensureSchema_ddlRefusedWithTheProvisionedTablePresent_usesIt() throws Exception {
        when(statement.execute(anyString())).thenThrow(new SQLException("permission denied for schema public"));
        PreparedStatement probe = catalogueAnswers(true);
        when(resultSet.next()).thenReturn(false);

        assertDoesNotThrow(() -> sut.readProperties("user-1"), "the read runs although the CREATE was refused");

        verify(probe, atLeastOnce()).setString(1, "usermemories");
        verify(probe, atLeastOnce()).setString(2, "last_writer_agent_id");
        verify(probe, atLeastOnce()).setString(2, "source_entry_ids");
    }

    @Test
    void ensureSchema_ddlRefusedWithTheTableMissing_stillFails() throws Exception {
        when(statement.execute(anyString())).thenThrow(new SQLException("permission denied for schema public"));
        catalogueAnswers(false);

        assertThrows(IllegalStateException.class, () -> sut.readProperties("user-1"));
    }

    // ─── the group's entries ────────────────────────────────────

    @Test
    void searchGroupEntries_bindsTheScopeThenTheTerms_boundedPage_noAccessCount() throws Exception {
        // One group-visible row comes back: a search that returned something still
        // counts no access.
        setupResultSetForEntry();
        when(resultSet.getString("visibility")).thenReturn("group");
        when(resultSet.getString("group_ids")).thenReturn("[\"g1\"]");
        when(resultSet.next()).thenReturn(true, false);
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);

        List<UserMemoryEntry> found = sut.searchGroupEntries("user1", "agent1", List.of("g1"), "dog name", false, true);

        assertEquals(1, found.size());
        assertEquals("entry-1", found.getFirst().id());
        assertEquals(Visibility.group, found.getFirst().visibility());
        assertEquals(List.of("g1"), found.getFirst().groupIds());
        verify(preparedStatement, never()).executeUpdate();

        verify(connection, atLeastOnce()).prepareStatement(sql.capture());
        String query = sql.getAllValues().getLast();
        assertTrue(query.startsWith(PostgresUserMemoryStore.groupEntriesQuery(List.of("g1"), true, false)), query);
        assertTrue(query.endsWith(" ORDER BY updated_at DESC LIMIT " + IUserMemoryStore.MAX_FILTER_RESULTS), query);
        assertFalse(sql.getAllValues().stream().anyMatch(statement -> statement.contains("access_count = access_count + 1")),
                "a search is not an access");
        // As many values bound as the statement leaves open, in the order it names
        // them.
        long placeholders = query.replace("??|", "").chars().filter(c -> c == '?').count();
        assertEquals(13, placeholders);
        var inOrder = inOrder(preparedStatement);
        inOrder.verify(preparedStatement).setString(1, "user1");
        inOrder.verify(preparedStatement).setString(2, "agent1");
        inOrder.verify(preparedStatement).setString(3, "g1");
        inOrder.verify(preparedStatement).setString(4, "agent1");
        inOrder.verify(preparedStatement).setString(5, "agent1");
        inOrder.verify(preparedStatement).setString(6, IUserMemoryStore.TEAM_OWNER_PREFIX + "g1");
        inOrder.verify(preparedStatement).setString(7, "g1");
        for (int i = 8; i <= 10; i++) {
            inOrder.verify(preparedStatement).setString(i, "%dog%");
        }
        for (int i = 11; i <= 13; i++) {
            inOrder.verify(preparedStatement).setString(i, "%name%");
        }
        verify(preparedStatement, never()).setString(eq(14), anyString());
    }

    @Test
    void searchGroupEntries_blankQuery_isOneBoundedPageOfTheGroupsEntries() throws Exception {
        when(resultSet.next()).thenReturn(false);
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);

        sut.searchGroupEntries("user1", "agent1", List.of("g1"), "  ", true, false);

        verify(connection, atLeastOnce()).prepareStatement(sql.capture());
        assertEquals(PostgresUserMemoryStore.groupEntriesQuery(List.of("g1"), false, true) + " ORDER BY updated_at DESC LIMIT "
                + IUserMemoryStore.MAX_FILTER_RESULTS, sql.getAllValues().getLast());
    }

    @Test
    void groupEntries_withoutATermOrAGroup_askNothing() throws Exception {
        assertTrue(sut.searchGroupEntries("user1", "agent1", List.of("g1"), "?!", false, false).isEmpty());
        assertTrue(sut.searchGroupEntries("user1", "agent1", List.of(), "dog", false, false).isEmpty());
        assertTrue(sut.getGroupEntries("user1", "agent1", null, "most_accessed", 10, false, false).isEmpty());

        verify(preparedStatement, never()).executeQuery();
    }

    @Test
    void getGroupEntries_mostAccessed_keepsBothBoundedQueriesOverTheGroupsEntries() throws Exception {
        when(resultSet.next()).thenReturn(false);
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);

        sut.getGroupEntries("user1", "agent1", List.of("g1"), "most_accessed", 10, false, false);

        verify(connection, atLeastOnce()).prepareStatement(sql.capture());
        String scope = PostgresUserMemoryStore.groupEntriesQuery(List.of("g1"), false, false);
        List<String> recalls = sql.getAllValues().stream().filter(statement -> statement.startsWith(scope)).toList();
        assertEquals(List.of(scope + " ORDER BY access_count DESC LIMIT ?", scope + " ORDER BY updated_at DESC LIMIT ?"), recalls);
    }
}
