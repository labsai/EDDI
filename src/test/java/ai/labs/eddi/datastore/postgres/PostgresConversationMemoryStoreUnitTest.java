/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.memory.ConcurrentConversationModificationException;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.GenerationUpgradeOutcome;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import javax.sql.DataSource;
import java.io.IOException;
import java.sql.*;
import java.util.Collections;
import java.util.LinkedList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.*;

class PostgresConversationMemoryStoreUnitTest {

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
    @Mock
    private IJsonSerialization jsonSerialization;
    /** The index build's session-lock statements and their answers. */
    @Mock
    private PreparedStatement lockStatement;
    @Mock
    private ResultSet lockResult;
    @Mock
    private PreparedStatement unlockStatement;
    @Mock
    private ResultSet unlockResult;

    private PostgresConversationMemoryStore store;

    @BeforeEach
    void setUp() throws Exception {
        MockitoAnnotations.openMocks(this);
        lenient().when(dataSourceInstance.get()).thenReturn(dataSource);
        lenient().when(dataSource.getConnection()).thenReturn(connection);
        lenient().when(connection.createStatement()).thenReturn(statement);
        lenient().when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);
        PostgresResourceStorageTest.answerOrgColumnPresent(connection);

        store = new PostgresConversationMemoryStore(dataSourceInstance, jsonSerialization);
    }

    // ─── the recovery sweep's index build ───

    /** The build's session lock is granted; the unlock is stubbed by each test. */
    private void buildLockGranted() throws Exception {
        when(connection.prepareStatement("SELECT pg_try_advisory_lock(?, 0)")).thenReturn(lockStatement);
        when(lockStatement.executeQuery()).thenReturn(lockResult);
        when(lockResult.next()).thenReturn(true);
        when(lockResult.getBoolean(1)).thenReturn(true);
        when(connection.prepareStatement("SELECT pg_advisory_unlock(?, 0)")).thenReturn(unlockStatement);
    }

    @Test
    void indexBuild_lockAcquisitionThatThrowsDiscardsTheSessionAndRethrows() throws Exception {
        // The server may have granted the lock before reading its answer failed.
        when(connection.prepareStatement("SELECT pg_try_advisory_lock(?, 0)")).thenReturn(lockStatement);
        when(lockStatement.executeQuery()).thenReturn(lockResult);
        when(lockResult.next()).thenThrow(new SQLException("connection reset"));

        SQLException thrown = assertThrows(SQLException.class, () -> store.buildPendingContinuationIndex());

        assertEquals("connection reset", thrown.getMessage(), "the acquisition's own failure reaches the caller");
        verify(connection).abort(any());
        verify(statement, never()).execute(startsWith("CREATE INDEX"));
        // The probe's statement and answer are closed on the failure path too.
        verify(lockResult).close();
        verify(lockStatement).close();
    }

    @Test
    void indexBuild_aRuntimeFailureLetsTheNextSweepStartAnotherBuild() throws Exception {
        // No index yet: the validity probe finds no row.
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(false);
        // Reading the lock's answer fails with an unchecked exception, not an
        // SQLException.
        when(connection.prepareStatement("SELECT pg_try_advisory_lock(?, 0)")).thenReturn(lockStatement);
        when(lockStatement.executeQuery()).thenReturn(lockResult);
        when(lockResult.next()).thenThrow(new IllegalStateException("driver fault"));
        var launched = new AtomicInteger();
        store.indexBuildLauncher = task -> {
            launched.incrementAndGet();
            task.run();
        };

        assertTrue(store.findPendingContinuations(0L, 10).isEmpty(), "the failed build does not fail the sweep");
        assertTrue(store.findPendingContinuations(0L, 10).isEmpty());

        assertEquals(2, launched.get(), "the failed build released its flag, so the next sweep started another");
        verify(connection, times(2)).abort(any());
        // An unchecked failure of the probe closes its answer and its statement too,
        // once per build.
        verify(lockResult, times(2)).close();
        verify(lockStatement, times(2)).close();
    }

    @Test
    void indexBuild_lockHeldElsewhereReturnsTheSessionToThePool() throws Exception {
        when(connection.prepareStatement("SELECT pg_try_advisory_lock(?, 0)")).thenReturn(lockStatement);
        when(lockStatement.executeQuery()).thenReturn(lockResult);
        when(lockResult.next()).thenReturn(true);
        when(lockResult.getBoolean(1)).thenReturn(false);

        assertThrows(SQLException.class, () -> store.buildPendingContinuationIndex());

        verify(connection, never()).abort(any());
        verify(connection).close();
        verify(lockResult).close();
        verify(lockStatement).close();
    }

    @Test
    void indexBuild_unlockThatFailsDiscardsTheSessionAndKeepsTheBuildError() throws Exception {
        buildLockGranted();
        when(unlockStatement.executeQuery()).thenThrow(new SQLException("unlock failed"));
        // No index yet (the validity probe finds no row), and the build itself fails.
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(false);
        when(statement.execute(startsWith("CREATE INDEX"))).thenThrow(new SQLException("build failed"));

        SQLException thrown = assertThrows(SQLException.class, () -> store.buildPendingContinuationIndex());

        assertEquals("build failed", thrown.getMessage(), "the build's failure, not the unlock's, reaches the caller");
        verify(connection).abort(any());
    }

    @Test
    void indexBuild_unlockThatFailsAfterABuiltIndexStillDiscardsTheSession() throws Exception {
        buildLockGranted();
        when(unlockStatement.executeQuery()).thenThrow(new SQLException("unlock failed"));
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getBoolean(1)).thenReturn(true);

        assertDoesNotThrow(() -> store.buildPendingContinuationIndex());

        verify(connection).abort(any());
    }

    @Test
    void indexBuild_releasedLockReturnsTheSessionToThePool() throws Exception {
        buildLockGranted();
        when(unlockStatement.executeQuery()).thenReturn(unlockResult);
        when(unlockResult.next()).thenReturn(true);
        when(unlockResult.getBoolean(1)).thenReturn(true);
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getBoolean(1)).thenReturn(true);

        store.buildPendingContinuationIndex();

        verify(connection, never()).abort(any());
        verify(connection).close();
    }

    // ─── storeConversationMemorySnapshot ───

    @Test
    void storeSnapshot_newConversation_insertsAndReturnsId() throws Exception {
        ConversationMemorySnapshot snapshot = createSnapshot(null);
        when(jsonSerialization.serialize(snapshot)).thenReturn("{\"test\":true}");
        when(preparedStatement.executeUpdate()).thenReturn(1);

        String id = store.storeConversationMemorySnapshot(snapshot);

        assertNotNull(id);
        verify(preparedStatement).executeUpdate();
    }

    @Test
    void storeSnapshot_existingConversation_updates() throws Exception {
        ConversationMemorySnapshot snapshot = createSnapshot("00000000-0000-4000-8000-000000000001");
        when(jsonSerialization.serialize(snapshot)).thenReturn("{\"test\":true}");
        when(preparedStatement.executeUpdate()).thenReturn(1);

        String id = store.storeConversationMemorySnapshot(snapshot);

        assertEquals("00000000-0000-4000-8000-000000000001", id);
        verify(preparedStatement).setString(8, "00000000-0000-4000-8000-000000000001");
    }

    /**
     * E4 parity with the MongoDB store: ending a conversation does not move
     * {@code _rev}, so the full-row UPDATE must itself refuse a stored ENDED unless
     * the write ends the conversation too.
     */
    @Test
    void storeSnapshot_fullUpdateRefusesAStoredEnded() throws Exception {
        ConversationMemorySnapshot snapshot = createSnapshot("00000000-0000-4000-8000-000000000001");
        when(jsonSerialization.serialize(snapshot)).thenReturn("{\"test\":true}");
        when(preparedStatement.executeUpdate()).thenReturn(1);

        store.storeConversationMemorySnapshot(snapshot);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection, atLeastOnce()).prepareStatement(sql.capture());
        String update = sql.getAllValues().stream().filter(s -> s.contains("UPDATE conversation_memories")).findFirst().orElseThrow();
        assertTrue(update.contains("conversation_state IS DISTINCT FROM 'ENDED' OR ? = 'ENDED'"),
                "the full-row update must not replace a stored ENDED, got: " + update);
        verify(preparedStatement).setString(10, snapshot.getConversationState().name());
    }

    @Test
    void getRevision_readsTheRevisionAndAnswersNullWhenMissing() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true, false);
        when(resultSet.getLong("rev")).thenReturn(4L);

        assertEquals(4L, store.getRevision("00000000-0000-4000-8000-000000000001"));
        assertNull(store.getRevision("00000000-0000-4000-8000-000000000001"));
        // Both paths - a row found and no row - must release the ResultSet.
        verify(resultSet, times(2)).close();
    }

    /**
     * G12 parity with the MongoDB store: an UPDATE that matches no row means either
     * the conversation was deleted mid-turn or another writer moved it to a newer
     * revision. Before the fix the count was discarded and the conversation id was
     * returned as if the turn had been persisted, so
     * {@code ConversationService.onComplete} never reached
     * {@code logConversationError}. The existence probe stubbed here is what tells
     * the two causes apart.
     */
    @Test
    void storeSnapshot_conversationDeletedMidTurn_throwsResourceStoreException() throws Exception {
        ConversationMemorySnapshot snapshot = createSnapshot("00000000-0000-4000-8000-000000000001");
        when(jsonSerialization.serialize(snapshot)).thenReturn("{\"test\":true}");
        when(preparedStatement.executeUpdate()).thenReturn(0);
        ProbeResources probe = stubConversationExists(false);

        var thrown = assertThrows(IResourceStore.ResourceStoreException.class,
                () -> store.storeConversationMemorySnapshot(snapshot));

        assertTrue(thrown.getMessage().contains("00000000-0000-4000-8000-000000000001"), thrown.getMessage());
        assertTrue(thrown.getMessage().contains("NOT persisted"), thrown.getMessage());
        assertFalse(thrown instanceof ConcurrentConversationModificationException,
                "an erased conversation has nothing to retry against — it must not be reported as a revision conflict");
        verify(probe.probeResult()).close();
        verify(probe.probeStatement()).close();
    }

    /**
     * Postgres parity for the optimistic-concurrency guard: the row is still there,
     * only at a different revision, so this is a conflict a retry from a fresh load
     * can still resolve — not a deletion.
     */
    @Test
    void storeSnapshot_concurrentWriter_throwsConcurrentModification() throws Exception {
        ConversationMemorySnapshot snapshot = createSnapshot("00000000-0000-4000-8000-000000000001");
        snapshot.setRevision(4L);
        when(jsonSerialization.serialize(snapshot)).thenReturn("{\"test\":true}");
        when(preparedStatement.executeUpdate()).thenReturn(0);
        ProbeResources probe = stubConversationExists(true);

        var thrown = assertThrows(ConcurrentConversationModificationException.class,
                () -> store.storeConversationMemorySnapshot(snapshot));

        assertEquals("00000000-0000-4000-8000-000000000001", thrown.getConversationId());
        assertEquals(4L, thrown.getExpectedRevision());
        assertEquals(4L, snapshot.getRevision(),
                "a refused write must leave the snapshot on the revision it was derived from");
        // The guard has to reach the SQL, not just the exception mapping.
        verify(preparedStatement).setLong(9, 4L);
        verify(probe.probeResult()).close();
        verify(probe.probeStatement()).close();
    }

    /**
     * The two mocks behind the existence probe, returned together so a test can
     * assert the store closed <em>both</em>.
     * <p>
     * Returning only the {@code ResultSet} was the gap: the helper's comment
     * claimed the tests verified both closes, and no test could, because the
     * statement never left this method. Both matter — {@code ResultSet.close()} is
     * not specified to close the statement that produced it, so a leaked
     * {@code PreparedStatement} per refused write holds a server-side portal open
     * until the connection is returned.
     */
    private record ProbeResources(PreparedStatement probeStatement, ResultSet probeResult) {
    }

    /**
     * Stubs the existence probe the store runs after a zero-row write to tell "the
     * row is gone" apart from "the row moved to another revision".
     * <p>
     * The probe gets its own statement and result set rather than reusing the
     * shared update mocks, so a test can verify the store closes both — the probe
     * runs in try-with-resources, and a leak per refused write would be a real one.
     */
    private ProbeResources stubConversationExists(boolean exists) throws SQLException {
        PreparedStatement probeStatement = mock(PreparedStatement.class);
        ResultSet probeResult = mock(ResultSet.class);
        when(connection.prepareStatement(startsWith("SELECT 1 FROM conversation_memories"))).thenReturn(probeStatement);
        when(probeStatement.executeQuery()).thenReturn(probeResult);
        when(probeResult.next()).thenReturn(exists);
        return new ProbeResources(probeStatement, probeResult);
    }

    /**
     * The append path exists so a long conversation is not re-serialized and
     * re-shipped on every turn. A full-document {@code serialize(snapshot)} at the
     * top of {@code storeConversationMemorySnapshot} put that cost straight back:
     * its result was dead on all three branches — the append path returns before
     * using it, the full-replace path overwrites it after stamping the new
     * revision, and the insert path serializes separately once the id exists.
     * <p>
     * One call, not none: {@code appendConversationSteps} legitimately serializes
     * the same instance once, for the body, with the step and output arrays
     * temporarily emptied so the stored history is neither re-serialized nor sent.
     */
    @Test
    void storeSnapshot_pureAppend_serializesTheSnapshotOnceForTheBody() throws Exception {
        ConversationMemorySnapshot snapshot = createSnapshot("00000000-0000-4000-8000-000000000001");
        snapshot.setConversationSteps(new LinkedList<>(List.of(new ConversationMemorySnapshot.ConversationStepSnapshot())));
        snapshot.setConversationOutputs(new LinkedList<>(List.of(new ConversationOutput())));
        snapshot.setPersistedStepCount(0);
        when(jsonSerialization.serialize(any())).thenReturn("[]");
        when(preparedStatement.executeUpdate()).thenReturn(1);

        store.storeConversationMemorySnapshot(snapshot);

        verify(jsonSerialization, times(1)).serialize(snapshot);
    }

    @Test
    void storeSnapshot_ioException_throwsRuntimeException() throws Exception {
        ConversationMemorySnapshot snapshot = createSnapshot(null);
        when(jsonSerialization.serialize(snapshot)).thenThrow(new IOException("serialization error"));

        assertThrows(RuntimeException.class, () -> store.storeConversationMemorySnapshot(snapshot));
    }

    @Test
    void storeSnapshot_nullState_defaultsToInProgress() throws Exception {
        ConversationMemorySnapshot snapshot = createSnapshot(null);
        snapshot.setConversationState(null);
        when(jsonSerialization.serialize(snapshot)).thenReturn("{}");
        when(preparedStatement.executeUpdate()).thenReturn(1);

        store.storeConversationMemorySnapshot(snapshot);

        verify(preparedStatement).setString(eq(4), eq("IN_PROGRESS"));
    }

    // ─── loadConversationMemorySnapshot ───

    @Test
    void loadSnapshot_found() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString("data")).thenReturn("{\"agentId\":\"a1\"}");

        ConversationMemorySnapshot snapshot = new ConversationMemorySnapshot();
        snapshot.setConversationSteps(Collections.emptyList());
        when(jsonSerialization.deserialize("{\"agentId\":\"a1\"}", ConversationMemorySnapshot.class)).thenReturn(snapshot);

        ConversationMemorySnapshot result = store.loadConversationMemorySnapshot("00000000-0000-4000-8000-000000000002");

        assertNotNull(result);
        assertEquals("00000000-0000-4000-8000-000000000002", result.getConversationId());
    }

    @Test
    void loadSnapshot_notFound_returnsNull() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(false);

        assertNull(store.loadConversationMemorySnapshot("00000000-0000-4000-8000-000000000003"));
    }

    @Test
    void loadSnapshot_sqlException_throwsRuntimeException() throws Exception {
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("DB error"));
        assertThrows(RuntimeException.class, () -> store.loadConversationMemorySnapshot("00000000-0000-4000-8000-000000000004"));
    }

    // ─── loadActiveConversationMemorySnapshot ───

    @Test
    void loadActiveSnapshots_returnsList() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true, false);
        when(resultSet.getString("data")).thenReturn("{}");
        ConversationMemorySnapshot snapshot = new ConversationMemorySnapshot();
        when(jsonSerialization.deserialize("{}", ConversationMemorySnapshot.class)).thenReturn(snapshot);

        List<ConversationMemorySnapshot> results = store.loadActiveConversationMemorySnapshot("agent-1", 1);

        assertEquals(1, results.size());
    }

    @Test
    void loadActiveSnapshots_exception_throwsResourceStoreException() throws Exception {
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("DB error"));

        assertThrows(IResourceStore.ResourceStoreException.class,
                () -> store.loadActiveConversationMemorySnapshot("agent-1", 1));
    }

    // ─── setConversationState ───

    @Test
    void setConversationState_happyPath() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);
        assertDoesNotThrow(() -> store.setConversationState("00000000-0000-4000-8000-000000000002", ConversationState.ENDED));
        verify(preparedStatement).setString(1, "ENDED");
    }

    @Test
    void setConversationState_sqlException_throwsRuntimeException() throws Exception {
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("error"));
        assertThrows(RuntimeException.class, () -> store.setConversationState("00000000-0000-4000-8000-000000000005", ConversationState.ENDED));
    }

    @Test
    void setConversationEndReason_patchesOnlyTheJsonField() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);

        store.setConversationEndReason("00000000-0000-4000-8000-000000000002", "agent-version-retired");

        verify(connection).prepareStatement(
                "UPDATE conversation_memories SET data = jsonb_set(data, '{endReason}', to_jsonb(?::text)) WHERE id = ?::uuid");
        verify(preparedStatement).setString(1, "agent-version-retired");
        verify(preparedStatement).setString(2, "00000000-0000-4000-8000-000000000002");
    }

    @Test
    void setConversationEndReason_sqlException_throwsRuntimeException() throws Exception {
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("error"));

        assertThrows(RuntimeException.class, () -> store.setConversationEndReason("00000000-0000-4000-8000-000000000002", "agent-version-retired"));
    }

    // ─── deleteConversationMemorySnapshot ───

    @Test
    void deleteSnapshot_happyPath() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);
        assertDoesNotThrow(() -> store.deleteConversationMemorySnapshot("00000000-0000-4000-8000-000000000002"));
    }

    @Test
    void deleteSnapshot_sqlException_throwsRuntimeException() throws Exception {
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("error"));
        assertThrows(RuntimeException.class, () -> store.deleteConversationMemorySnapshot("00000000-0000-4000-8000-000000000005"));
    }

    // ─── getConversationState ───

    @Test
    void getConversationState_found() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString("conversation_state")).thenReturn("READY");

        assertEquals(ConversationState.READY, store.getConversationState("00000000-0000-4000-8000-000000000002"));
    }

    @Test
    void getConversationState_notFound_returnsNull() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(false);

        assertNull(store.getConversationState("00000000-0000-4000-8000-000000000006"));
    }

    @Test
    void getConversationState_sqlException_throwsRuntimeException() throws Exception {
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("error"));
        assertThrows(RuntimeException.class, () -> store.getConversationState("00000000-0000-4000-8000-000000000005"));
    }

    // ─── getActiveConversationCount ───

    @Test
    void getActiveConversationCount_returnsCount() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getLong(1)).thenReturn(42L);

        assertEquals(42L, store.getActiveConversationCount("agent-1", 1));
    }

    @Test
    void getActiveConversationCount_nullVersion_countsRowsWithoutOneInsteadOfThrowing() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getLong(1)).thenReturn(0L);

        assertEquals(0L, store.getActiveConversationCount("agent-1", null));

        var sql = ArgumentCaptor.forClass(String.class);
        verify(connection, atLeastOnce()).prepareStatement(sql.capture());
        assertTrue(sql.getAllValues().stream().anyMatch(s -> s.contains("AGENT_VERSION IS NULL") && s.contains("conversation_state NOT IN")));
        verify(preparedStatement, never()).setInt(anyInt(), anyInt());
        verify(preparedStatement).setString(1, "agent-1");
        verify(preparedStatement).setString(2, "ENDED");
        // the store closes what it opened
        verify(resultSet).close();
        verify(preparedStatement, atLeastOnce()).close();
    }

    @Test
    void getActiveConversationCount_sqlException_throwsRuntimeException() throws Exception {
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("error"));
        assertThrows(RuntimeException.class, () -> store.getActiveConversationCount("a", 1));
    }

    // ─── getEndedConversationIds ───

    @Test
    void getEndedConversationIds_returnsList() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true, true, false);
        when(resultSet.getString("id")).thenReturn("00000000-0000-4000-8000-000000000002", "conv-2");

        List<String> ids = store.getEndedConversationIds();
        assertEquals(2, ids.size());
        assertEquals("00000000-0000-4000-8000-000000000002", ids.get(0));
    }

    @Test
    void getEndedConversationIds_sqlException_throwsRuntimeException() throws Exception {
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("error"));
        assertThrows(RuntimeException.class, () -> store.getEndedConversationIds());
    }

    // ─── IResourceStore delegate methods ───

    @Test
    void readIncludingDeleted_delegatesToLoad() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(false);

        assertNull(store.readIncludingDeleted("00000000-0000-4000-8000-000000000007", 0));
    }

    @Test
    void create_delegatesToStore() throws Exception {
        ConversationMemorySnapshot snapshot = createSnapshot(null);
        when(jsonSerialization.serialize(snapshot)).thenReturn("{}");
        when(preparedStatement.executeUpdate()).thenReturn(1);

        IResourceStore.IResourceId resourceId = store.create(snapshot);
        assertNotNull(resourceId.getId());
        assertEquals(0, resourceId.getVersion());
    }

    @Test
    void read_delegatesToLoad() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(false);

        assertNull(store.read("00000000-0000-4000-8000-000000000007", 0));
    }

    @Test
    void update_delegatesToStore() throws Exception {
        ConversationMemorySnapshot snapshot = createSnapshot("00000000-0000-4000-8000-000000000002");
        when(jsonSerialization.serialize(snapshot)).thenReturn("{}");
        when(preparedStatement.executeUpdate()).thenReturn(1);

        Integer result = store.update("00000000-0000-4000-8000-000000000002", 0, snapshot);
        assertEquals(0, result);
    }

    @Test
    void delete_delegatesToDeleteSnapshot() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);
        assertDoesNotThrow(() -> store.delete("00000000-0000-4000-8000-000000000002", 0));
    }

    @Test
    void deleteAllPermanently_delegatesToDeleteSnapshot() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(1);
        assertDoesNotThrow(() -> store.deleteAllPermanently("00000000-0000-4000-8000-000000000002"));
    }

    @Test
    void getCurrentResourceId_returnsId() {
        IResourceStore.IResourceId resourceId = store.getCurrentResourceId("00000000-0000-4000-8000-000000000002");
        assertEquals("00000000-0000-4000-8000-000000000002", resourceId.getId());
        assertEquals(0, resourceId.getVersion());
    }

    // ─── GDPR ───

    @Test
    void getConversationIdsByUserId_returnsList() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true, false);
        when(resultSet.getString("id")).thenReturn("00000000-0000-4000-8000-000000000002");

        List<String> ids = store.getConversationIdsByUserId("user-1");
        assertEquals(1, ids.size());
        assertEquals("00000000-0000-4000-8000-000000000002", ids.get(0));
    }

    @Test
    void getConversationIdsByUserId_sqlException_throwsRuntimeException() throws Exception {
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("error"));
        assertThrows(RuntimeException.class, () -> store.getConversationIdsByUserId("user-1"));
    }

    @Test
    void deleteConversationsByUserId_returnsCount() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(3);
        assertEquals(3, store.deleteConversationsByUserId("user-1"));
    }

    @Test
    void deleteConversationsByUserId_sqlException_throwsRuntimeException() throws Exception {
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("error"));
        assertThrows(RuntimeException.class, () -> store.deleteConversationsByUserId("user-1"));
    }

    @Test
    void loadOpenConversationActivity_unknownStateIsNullNotAnException() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true, true, false);
        when(resultSet.getString("id")).thenReturn("00000000-0000-0000-0000-0000000000a1", "00000000-0000-0000-0000-0000000000a2");
        when(resultSet.getString("conversation_state")).thenReturn("SOME_FUTURE_STATE", "READY");
        when(resultSet.getString("AGENT_ID")).thenReturn("agent-1");
        when(resultSet.getObject("AGENT_VERSION", Integer.class)).thenReturn(1);

        var batch = store.loadOpenConversationActivity("agent-1", 1, null, 10);

        assertEquals(2, batch.size(), "one unreadable state must not abort the page");
        assertNull(batch.get(0).conversationState());
        assertEquals(ConversationState.READY, batch.get(1).conversationState());
        // The store owns the ResultSet and the statement: both are released.
        verify(resultSet).close();
        verify(preparedStatement).close();
    }

    // ─── Helpers ───

    private ConversationMemorySnapshot createSnapshot(String conversationId) {
        ConversationMemorySnapshot snapshot = new ConversationMemorySnapshot();
        snapshot.setConversationId(conversationId);
        snapshot.setAgentId("agent-1");
        snapshot.setAgentVersion(1);
        snapshot.setConversationState(ConversationState.IN_PROGRESS);
        snapshot.setConversationSteps(Collections.emptyList());
        return snapshot;
    }

    @Test
    void parseGenerationTreatsAbsentOrMalformedAsNone() {
        assertNull(PostgresConversationMemoryStore.parseGeneration("c1", null));
        assertNull(PostgresConversationMemoryStore.parseGeneration("c1", "not-a-number"));
        assertNull(PostgresConversationMemoryStore.parseGeneration("c1", ""));
        assertEquals(3, PostgresConversationMemoryStore.parseGeneration("c1", "3"));
        assertEquals(7, PostgresConversationMemoryStore.parseGeneration("c1", " 7 "));
    }

    @Test
    void upgradeCompatibilityGeneration_agentIdWithNul_isComparedAsStored() throws Exception {
        // The sanitizing data source binds "agent\0x" as "agent\uFFFDx", so the UPDATE
        // matches nothing when the row is already current; the probe must compare the
        // same text or it answers WRONG_AGENT instead of ALREADY_CURRENT.
        when(preparedStatement.executeUpdate()).thenReturn(0);
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString("AGENT_ID")).thenReturn("agent\uFFFDx");
        when(resultSet.getString("generation")).thenReturn("3");
        when(resultSet.getString("conversation_state")).thenReturn("READY");

        var outcome = store.upgradeCompatibilityGeneration("00000000-0000-0000-0000-0000000000a1", "agent" + (char) 0 + "x", 3);

        assertEquals(GenerationUpgradeOutcome.ALREADY_CURRENT, outcome);
        // the store owns the probe ResultSet (a mock here): it must release it
        verify(resultSet).close();
    }
}
