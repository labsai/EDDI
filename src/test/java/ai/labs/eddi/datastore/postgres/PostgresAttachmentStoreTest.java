/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.engine.attachments.AttachmentRootDeleted;
import ai.labs.eddi.engine.attachments.blob.BlobBackend;
import ai.labs.eddi.engine.attachments.blob.BlobBackendSelector;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.RecordingEvent;
import ai.labs.eddi.engine.attachments.IAttachmentStore.Attachment;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentStoreException;
import ai.labs.eddi.engine.attachments.QuotaMode;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentQuotaExceededException;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import javax.sql.DataSource;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.sql.*;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link PostgresAttachmentStore} with mocked JDBC connections.
 */
class PostgresAttachmentStoreTest {

    private DataSource dataSource;
    private Connection connection;
    private Statement statement;
    private PreparedStatement preparedStatement;
    private ResultSet resultSet;
    @SuppressWarnings("unchecked")
    private Instance<DataSource> dataSourceInstance;
    private PostgresAttachmentStore sut;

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

        sut = new PostgresAttachmentStore(dataSourceInstance);

        // Set maxSizeBytes via reflection since @ConfigProperty is not CDI-injected
        Field maxSizeField = PostgresAttachmentStore.class.getDeclaredField("maxSizeBytes");
        maxSizeField.setAccessible(true);
        maxSizeField.set(sut, 20_971_520L); // 20 MB
    }

    // ─── store() ────────────────────────────────────────────────

    @Test
    void store_validData_returnsAttachment() throws Exception {
        // given — plain text bytes (no magic-byte signature →
        // "application/octet-stream")
        byte[] data = "Hello, World!".getBytes();

        // when
        Attachment result = sut.store(data, "application/octet-stream", "test.txt", "conv-1", "tenant-1");

        // then
        assertNotNull(result);
        assertNotNull(result.storageRef());
        assertEquals("test.txt", result.filename());
        assertEquals("application/octet-stream", result.mimeType());
        assertEquals(data.length, result.sizeBytes());
        assertEquals("conv-1", result.conversationId());

        verify(preparedStatement).executeUpdate();
    }

    @Test
    void store_nullBytes_throwsException() {
        // when/then
        var ex = assertThrows(AttachmentStoreException.class,
                () -> sut.store(null, "text/plain", "f.txt", "conv", "t"));
        assertTrue(ex.getMessage().contains("empty"));
    }

    @Test
    void store_emptyBytes_throwsException() {
        // when/then
        var ex = assertThrows(AttachmentStoreException.class,
                () -> sut.store(new byte[0], "text/plain", "f.txt", "conv", "t"));
        assertTrue(ex.getMessage().contains("empty"));
    }

    @Test
    void store_exceedsMaxSize_throwsException() throws Exception {
        // given — set small max
        Field maxField = PostgresAttachmentStore.class.getDeclaredField("maxSizeBytes");
        maxField.setAccessible(true);
        maxField.set(sut, 10L);

        byte[] data = new byte[11];

        // when/then
        var ex = assertThrows(AttachmentStoreException.class,
                () -> sut.store(data, "application/octet-stream", "big.bin", "conv", "t"));
        assertTrue(ex.getMessage().contains("exceeds max size"));
    }

    @Test
    void store_mimeMismatch_throwsException() {
        // given — PNG magic bytes
        byte[] pngBytes = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};

        // when — declare it as JPEG
        var ex = assertThrows(AttachmentStoreException.class,
                () -> sut.store(pngBytes, "image/jpeg", "fake.jpg", "conv", "t"));
        assertTrue(ex.getMessage().contains("MIME type mismatch"));
    }

    @Test
    void store_sqlException_throwsAttachmentStoreException() throws Exception {
        // given
        byte[] data = "content".getBytes();
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("DB error"));

        // when/then
        var ex = assertThrows(AttachmentStoreException.class,
                () -> sut.store(data, "application/octet-stream", "f.txt", "conv", "t"));
        assertTrue(ex.getMessage().contains("Failed to store attachment"));
    }

    @Test
    void store_nullDeclaredMime_usesDetectedMime() throws Exception {
        // given — plain bytes, no declared MIME
        byte[] data = "some data".getBytes();

        // when
        Attachment result = sut.store(data, null, "file.bin", "conv-1", "t");

        // then — should not throw, MIME detection is lenient when declared is null
        assertNotNull(result);
        assertEquals("application/octet-stream", result.mimeType());
    }

    // ─── load() ─────────────────────────────────────────────────

    @Test
    void load_validRef_returnsBytes() throws Exception {
        // given
        byte[] expected = "file content".getBytes();
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString("conversation_id")).thenReturn("conv-1");
        when(resultSet.getBytes("data")).thenReturn(expected);

        // when
        byte[] result = sut.load("some-ref", "conv-1");

        // then
        assertArrayEquals(expected, result);
    }

    @Test
    void load_notFound_throwsException() throws Exception {
        // given
        when(resultSet.next()).thenReturn(false);

        // when/then
        var ex = assertThrows(AttachmentStoreException.class,
                () -> sut.load("missing-ref", "conv-1"));
        assertTrue(ex.getMessage().contains("not found"));
    }

    @Test
    void load_crossConversation_throwsException() throws Exception {
        // given
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString("conversation_id")).thenReturn("conv-owner");
        when(resultSet.getBytes("data")).thenReturn("data".getBytes());

        // when/then
        var ex = assertThrows(AttachmentStoreException.class,
                () -> sut.load("ref-1", "conv-other"));
        assertTrue(ex.getMessage().contains("Cross-conversation access denied"));
        assertFalse(ex.getMessage().contains("conv-owner"), "the denial must not name the owning conversation: " + ex.getMessage());
    }

    @Test
    void load_sqlException_throwsAttachmentStoreException() throws Exception {
        // given
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("DB error"));

        // when/then
        var ex = assertThrows(AttachmentStoreException.class,
                () -> sut.load("ref", "conv"));
        assertTrue(ex.getMessage().contains("Failed to load attachment"));
    }

    // ─── deleteByConversation() ─────────────────────────────────

    /**
     * The erasure takes the conversation's advisory lock first: give it a statement
     * and result of its own, so the shared result set answers only the statements a
     * test is about.
     */
    private void givenTheAdvisoryLockHasItsOwnStatement() throws Exception {
        PreparedStatement lock = mock(PreparedStatement.class);
        ResultSet locked = mock(ResultSet.class);
        when(locked.next()).thenReturn(true);
        when(lock.executeQuery()).thenReturn(locked);
        when(connection.prepareStatement(contains("pg_advisory_xact_lock"))).thenReturn(lock);
    }

    @Test
    void deleteByConversation_takesTheConversationLockBeforeItDeletesTheReservations() throws Exception {
        PreparedStatement lock = mock(PreparedStatement.class);
        ResultSet locked = mock(ResultSet.class);
        when(locked.next()).thenReturn(true);
        when(lock.executeQuery()).thenReturn(locked);
        PreparedStatement reservations = mock(PreparedStatement.class);
        when(connection.prepareStatement(contains("pg_advisory_xact_lock"))).thenReturn(lock);
        when(connection.prepareStatement(contains("DELETE FROM attachment_reservations WHERE conversation_id = ?"))).thenReturn(reservations);
        when(resultSet.next()).thenReturn(false);

        sut.deleteByConversation("conv-1");

        InOrder order = inOrder(lock, locked, reservations);
        order.verify(lock).setString(1, "eddi-attachments-quota:conversation:conv-1");
        order.verify(lock).executeQuery();
        order.verify(locked).close();
        order.verify(lock).close();
        order.verify(reservations).executeUpdate();
    }

    @Test
    void deleteByConversation_returnsTheBlobCountNotTheGrantRows() throws Exception {
        givenTheAdvisoryLockHasItsOwnStatement();
        // given — three blobs come back from DELETE ... RETURNING; the grant deletes
        // report rows of their own, which are not blobs
        when(resultSet.next()).thenReturn(true, true, true, false);
        when(resultSet.getString(1)).thenReturn("ref-1", "ref-2", "ref-3");
        when(preparedStatement.executeUpdate()).thenReturn(7);

        // when
        long deleted = sut.deleteByConversation("conv-1");

        // then
        assertEquals(3, deleted);
        verify(preparedStatement, atLeastOnce()).setString(1, "conv-1");
        // the deletion, then the legacy prune
        verify(connection, times(2)).commit();
    }

    @Test
    void deleteByConversation_locksTheRootsBeforeTheBulkDeleteTouchesAView() throws Exception {
        givenTheAdvisoryLockHasItsOwnStatement();
        // Statements of their own, so the order checked is the order they ran in, not
        // the order they were prepared in.
        PreparedStatement lock = mock(PreparedStatement.class);
        PreparedStatement bulkDelete = mock(PreparedStatement.class);
        when(connection.prepareStatement(contains("root_ref IS NULL ORDER BY storage_ref FOR UPDATE"))).thenReturn(lock);
        when(connection.prepareStatement(contains("DELETE FROM attachments WHERE conversation_id = ?"))).thenReturn(bulkDelete);
        List<String> executed = new ArrayList<>();
        when(lock.execute()).thenAnswer(invocation -> {
            executed.add("lock");
            return true;
        });
        when(bulkDelete.executeQuery()).thenAnswer(invocation -> {
            executed.add("bulkDelete");
            return resultSet;
        });
        when(resultSet.next()).thenReturn(false);

        sut.deleteByConversation("conv-1");

        assertEquals(List.of("lock", "bulkDelete"), executed);
        // the cursor of the bulk delete is released, not left to the connection (the
        // completeness check's count closes the shared one as well)
        verify(resultSet, atLeastOnce()).close();
    }

    @Test
    void deleteByConversation_announcesTheDeletedRootsEvenWhenTheLegacyPruneFails() throws Exception {
        givenTheAdvisoryLockHasItsOwnStatement();
        // The roots are gone once the deletion committed; a retry would find nothing
        // to announce, so a failing prune after it must not swallow the events.
        when(resultSet.next()).thenReturn(true, false);
        when(resultSet.getString(1)).thenReturn("root-1");
        when(connection.prepareStatement(contains("grants @> ARRAY[?]::text[] ORDER BY"))).thenThrow(new SQLException("prune failed"));
        RecordingEvent<AttachmentRootDeleted> events = new RecordingEvent<>();
        Field eventField = PostgresAttachmentStore.class.getDeclaredField("rootDeletedEvent");
        eventField.setAccessible(true);
        eventField.set(sut, events);

        assertThrows(RuntimeException.class, () -> sut.deleteByConversation("conv-1"));
        verify(connection).commit();
        assertEquals(List.of("root-1"), events.fired().stream().map(AttachmentRootDeleted::rootRef).toList());
    }

    @Test
    void deleteByConversation_prunesTheGrantsTheConversationHeldInBothShapes() throws Exception {
        when(resultSet.next()).thenReturn(false);
        // one other blob still lists the conversation
        PreparedStatement lockGranted = mock(PreparedStatement.class);
        ResultSet granted = mock(ResultSet.class);
        when(connection.prepareStatement(contains("grants @> ARRAY[?]::text[] ORDER BY storage_ref FOR UPDATE"))).thenReturn(lockGranted);
        when(lockGranted.execute()).thenReturn(true);
        when(lockGranted.getResultSet()).thenReturn(granted);
        when(granted.next()).thenReturn(true, false);
        when(granted.getString(1)).thenReturn("other-ref");

        sut.deleteByConversation("conv-grantee");

        verify(connection).prepareStatement(contains("DELETE FROM attachment_grants WHERE conversation_id = ?"));
        verify(connection).prepareStatement(contains("array_remove(grants, ?)"));
    }

    @Test
    void deleteByConversation_noneDeleted_returnsZero() throws Exception {
        // given
        when(preparedStatement.executeUpdate()).thenReturn(0);

        // when
        long deleted = sut.deleteByConversation("conv-empty");

        // then
        assertEquals(0, deleted);
    }

    @Test
    void deleteByConversation_sqlException_throwsRuntimeException() throws Exception {
        // given
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("DB error"));

        // when/then
        assertThrows(RuntimeException.class,
                () -> sut.deleteByConversation("conv"));
        verify(connection).rollback();
    }

    // ─── listByConversation() ───────────────────────────────────

    @Test
    void listByConversation_multipleResults() throws Exception {
        // given
        when(resultSet.next()).thenReturn(true, true, false);
        when(resultSet.getString("storage_ref")).thenReturn("ref-1", "ref-2");
        when(resultSet.getString("filename")).thenReturn("file1.txt", "file2.txt");
        when(resultSet.getString("mime_type")).thenReturn("text/plain", "image/png");
        when(resultSet.getLong("size_bytes")).thenReturn(100L, 200L);
        when(resultSet.getString("conversation_id")).thenReturn("conv-1", "conv-1");

        // when
        List<Attachment> results = sut.listByConversation("conv-1");

        // then
        assertEquals(2, results.size());
        assertEquals("ref-1", results.get(0).storageRef());
        assertEquals("file1.txt", results.get(0).filename());
        assertEquals("text/plain", results.get(0).mimeType());
        assertEquals(100L, results.get(0).sizeBytes());
        assertEquals("ref-2", results.get(1).storageRef());
    }

    @Test
    void listByConversation_emptyResults() throws Exception {
        // given
        when(resultSet.next()).thenReturn(false);

        // when
        List<Attachment> results = sut.listByConversation("conv-empty");

        // then
        assertTrue(results.isEmpty());
    }

    @Test
    void listByConversation_sqlException_throwsRuntimeException() throws Exception {
        // given
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("DB error"));

        // when/then
        assertThrows(RuntimeException.class,
                () -> sut.listByConversation("conv"));
    }

    // ─── ensureSchema ───────────────────────────────────────────

    @Test
    void ensureSchema_sqlException_throwsRuntimeException() throws Exception {
        // given — fresh store where schema not initialized yet
        when(dataSource.getConnection()).thenThrow(new SQLException("Schema error"));

        @SuppressWarnings("unchecked")
        Instance<DataSource> freshInstance = mock(Instance.class);
        when(freshInstance.get()).thenReturn(dataSource);

        PostgresAttachmentStore freshStore = new PostgresAttachmentStore(freshInstance);
        Field maxField = PostgresAttachmentStore.class.getDeclaredField("maxSizeBytes");
        maxField.setAccessible(true);
        maxField.set(freshStore, 20_971_520L);

        // when/then — ensureSchema will be called on first operation
        assertThrows(RuntimeException.class,
                () -> freshStore.deleteByConversation("conv"));
    }

    @Test
    void ensureSchema_calledOnceAcrossMultipleOps() throws Exception {
        // given — perform two operations
        when(resultSet.next()).thenReturn(false);

        // when
        sut.listByConversation("conv-1");
        sut.listByConversation("conv-2");

        // then — createStatement (schema init) should only be called once
        verify(connection, times(1)).createStatement();
    }
    @Test
    void grantAccess_unknownBlob_throwsNotFound_likeTheMongoStore() throws Exception {
        when(resultSet.next()).thenReturn(false);

        assertThrows(IAttachmentStore.AttachmentNotFoundException.class, () -> sut.grantAccess("missing-ref", "conv-2"));
    }

    @Test
    void grantAccess_throughADerivedRef_insertsTheGrantOnTheRootTheUpdateLocked() throws Exception {
        // The legacy UPDATE returns the root it locked; the grant row goes on that ref,
        // not on the derived ref resolved again (a view deleted in between would
        // leave the root with a legacy grant and no grant row).
        when(resultSet.next()).thenReturn(true, false);
        when(resultSet.getString(1)).thenReturn("root-ref");
        PreparedStatement insertGrant = mock(PreparedStatement.class);
        when(connection.prepareStatement(contains("INSERT INTO attachment_grants"))).thenReturn(insertGrant);
        when(insertGrant.executeUpdate()).thenReturn(1);

        sut.grantAccess("derived-ref", "conv-2");

        InOrder order = inOrder(insertGrant, connection);
        order.verify(insertGrant).setString(1, "root-ref");
        order.verify(insertGrant).setString(2, "conv-2");
        order.verify(insertGrant).executeUpdate();
        order.verify(connection).commit();
    }

    @Test
    void delete_root_announcesItEvenWhenTheConnectionFailsToCloseAfterTheCommit() throws Exception {
        // The root is gone once the transaction committed; a retry would find nothing
        // to announce, so a failing close must not swallow the event.
        // The row's owner lookup, the root's row read again under its lock, then the
        // one row the DELETE ... RETURNING removes: an endless cursor would never let
        // the delete finish.
        when(resultSet.next()).thenReturn(true, true, true, false);
        when(resultSet.getString("conversation_id")).thenReturn("conv-1");
        when(resultSet.getString("root_ref")).thenReturn(null);
        when(preparedStatement.executeUpdate()).thenReturn(1);
        // The schema is already there: only the delete's own connection fails to close.
        Field schema = PostgresAttachmentStore.class.getDeclaredField("schemaInitialized");
        schema.setAccessible(true);
        schema.setBoolean(sut, true);
        doThrow(new SQLException("close failed")).when(connection).close();
        RecordingEvent<AttachmentRootDeleted> events = new RecordingEvent<>();
        Field eventField = PostgresAttachmentStore.class.getDeclaredField("rootDeletedEvent");
        eventField.setAccessible(true);
        eventField.set(sut, events);

        assertThrows(AttachmentStoreException.class, () -> sut.delete("root-1", "conv-1"));
        verify(connection).commit();
        assertEquals(List.of("root-1"), events.fired().stream().map(AttachmentRootDeleted::rootRef).toList());
    }

    @Test
    void delete_rowWithNoOwner_isAllowed() throws Exception {
        // deleting discloses nothing: an ownerless legacy row must stay erasable
        // the row's owner lookup, the owner read again under the root's row lock,
        // then the one row the DELETE ... RETURNING removes
        when(resultSet.next()).thenReturn(true, true, true, false);
        when(resultSet.getString("conversation_id")).thenReturn(null);
        when(preparedStatement.executeUpdate()).thenReturn(1);

        assertTrue(sut.delete("legacy-ref", "conv-1"));
        // the row (returning where its bytes were), then the grants on it — one
        // transaction
        verify(connection).prepareStatement(contains("DELETE FROM attachments WHERE storage_ref = ? OR root_ref = ? RETURNING"));
        verify(preparedStatement, times(1)).executeUpdate();
        verify(connection).commit();
    }

    @Test
    void load_rowWithNoOwner_isRefused() throws Exception {
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString("conversation_id")).thenReturn(null);
        when(resultSet.getBytes("data")).thenReturn("secret".getBytes());

        assertThrows(IAttachmentStore.AttachmentAccessDeniedException.class, () -> sut.load("legacy-ref", "conv-1"));
    }

    @Test
    void delete_ownedByAnotherConversation_isRefused() throws Exception {
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString("conversation_id")).thenReturn("conv-owner");

        assertThrows(IAttachmentStore.AttachmentAccessDeniedException.class, () -> sut.delete("ref", "conv-other"));
        verify(preparedStatement, never()).executeUpdate();
    }

    // ─── requesters that carry a character PostgreSQL cannot hold ──
    // The sanitizing data source stores "c\0x" as "c\uFFFDx"; the Java owner and
    // grant comparisons must use the same text or the owner is refused its own row.

    @Test
    void load_requesterWithNul_matchesStoredOwner() throws Exception {
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString("conversation_id")).thenReturn("c\uFFFDx");
        when(resultSet.getBytes("data")).thenReturn("data".getBytes());

        assertArrayEquals("data".getBytes(), sut.load("ref", "c" + (char) 0 + "x"));
    }

    @Test
    void getMetadata_requesterWithNul_matchesStoredOwner() throws Exception {
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString("conversation_id")).thenReturn("c\uFFFDx");

        assertNotNull(sut.getMetadata("ref", "c" + (char) 0 + "x"));
    }

    @Test
    void delete_requesterWithNul_matchesStoredOwner() throws Exception {
        // the owner lookup, the root-lock owner_scope read, then the one row the DELETE
        // ... RETURNING removes
        when(resultSet.next()).thenReturn(true, true, true, false);
        when(resultSet.getString("conversation_id")).thenReturn("c\uFFFDx");
        when(preparedStatement.executeUpdate()).thenReturn(1);

        assertTrue(sut.delete("ref", "c" + (char) 0 + "x"));
    }

    @Test
    void load_unrelatedRequester_stillRefused() throws Exception {
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getString("conversation_id")).thenReturn("c\uFFFDx");

        assertThrows(IAttachmentStore.AttachmentAccessDeniedException.class, () -> sut.load("ref", "other"));
    }

    @Test
    void sweepTombstones_leavesClaimedMarkersOutOfTheBatchBeforeItsLimit() throws Exception {
        PreparedStatement due = mock(PreparedStatement.class);
        ResultSet none = mock(ResultSet.class);
        when(none.next()).thenReturn(false);
        when(due.executeQuery()).thenReturn(none);
        when(connection.prepareStatement(contains("FROM attachment_blob_tombstones WHERE not_before <= NOW()"))).thenReturn(due);

        assertEquals(0, sut.sweepTombstones(5));

        // A marker with a live claim must not take one of the five places in the batch.
        verify(connection).prepareStatement(contains("claimed_until IS NULL OR claimed_until <= NOW()"));
        verify(due).setInt(1, 5);
    }

    @Test
    void deleteByConversation_pendingTombstones_sweepsTheOwnersOnlyThenFails() throws Exception {
        PreparedStatement count = mock(PreparedStatement.class);
        ResultSet counted = mock(ResultSet.class);
        when(counted.next()).thenReturn(true);
        when(counted.getLong(1)).thenReturn(1L);
        when(count.executeQuery()).thenReturn(counted);
        when(connection.prepareStatement(contains("SELECT COUNT(*) FROM attachment_blob_tombstones"))).thenReturn(count);
        PreparedStatement due = mock(PreparedStatement.class);
        ResultSet none = mock(ResultSet.class);
        when(none.next()).thenReturn(false);
        when(due.executeQuery()).thenReturn(none);
        when(connection.prepareStatement(contains("AND owner_key = ? ORDER BY not_before LIMIT ?"))).thenReturn(due);
        givenTheAdvisoryLockHasItsOwnStatement();

        IllegalStateException incomplete = assertThrows(IllegalStateException.class, () -> sut.deleteByConversation("conv-1"));

        assertTrue(incomplete.getMessage().contains("retry"));
        // the owner's markers only, chosen before the limit: others' cannot fill the
        // batch
        verify(due).setString(1, "conv-1");
        verify(due).setInt(eq(2), anyInt());
    }

    /**
     * One due tombstone that no row references, claimed by the sweep until
     * {@code claimedUntil}.
     */
    private void stubOneClaimableTombstone(Timestamp claimedUntil) throws Exception {
        PreparedStatement due = mock(PreparedStatement.class);
        ResultSet dueRows = mock(ResultSet.class);
        when(dueRows.next()).thenReturn(true, false);
        when(dueRows.getString(1)).thenReturn("pg-chunks");
        when(dueRows.getString(2)).thenReturn("key-1");
        when(due.executeQuery()).thenReturn(dueRows);
        when(connection.prepareStatement(contains("ORDER BY not_before LIMIT ?"))).thenReturn(due);

        PreparedStatement lock = mock(PreparedStatement.class);
        ResultSet locked = mock(ResultSet.class);
        when(locked.next()).thenReturn(true, false);
        when(lock.executeQuery()).thenReturn(locked);
        when(connection.prepareStatement(contains("FOR UPDATE SKIP LOCKED"))).thenReturn(lock);

        PreparedStatement referenced = mock(PreparedStatement.class);
        ResultSet noRow = mock(ResultSet.class);
        when(noRow.next()).thenReturn(false);
        when(referenced.executeQuery()).thenReturn(noRow);
        when(connection.prepareStatement(contains("SELECT 1 FROM attachments WHERE blob_key"))).thenReturn(referenced);

        PreparedStatement claim = mock(PreparedStatement.class);
        ResultSet claimRow = mock(ResultSet.class);
        when(claimRow.next()).thenReturn(true, false);
        when(claimRow.getTimestamp(1)).thenReturn(claimedUntil);
        when(claim.executeQuery()).thenReturn(claimRow);
        when(connection.prepareStatement(contains("RETURNING claimed_until"))).thenReturn(claim);

    }

    @Test
    void sweepTombstones_failedDelete_releasesOnlyTheClaimItTook() throws Exception {
        Timestamp claimedUntil = new Timestamp(1_700_000_000_000L);
        stubOneClaimableTombstone(claimedUntil);
        PreparedStatement failure = mock(PreparedStatement.class);
        when(connection.prepareStatement(contains("attempts = attempts + 1"))).thenReturn(failure);

        // no blob backend on this node: the delete fails, as a slow one that throws
        // would
        assertEquals(0, sut.sweepTombstones(5));

        verify(connection).prepareStatement(contains("blob_key = ? AND claimed_until = ?"));
        verify(failure).setTimestamp(3, claimedUntil);
        verify(failure).executeUpdate();
        // The claim lapses, it is not cleared: a cleared one would let the upload's
        // late chunk through.
        verify(connection, never()).prepareStatement(contains("claimed_until = NULL"));
        verify(connection).prepareStatement(contains("claimed_until = NOW(), not_before"));
    }

    @Test
    void sweepTombstones_countsATombstoneOnlyWhenThisSweepRemovedIt() throws Exception {
        Timestamp claimedUntil = new Timestamp(1_700_000_000_000L);
        stubOneClaimableTombstone(claimedUntil);
        BlobBackend backend = mock(BlobBackend.class);
        BlobBackendSelector selector = mock(BlobBackendSelector.class);
        when(selector.forLocator(any())).thenReturn(backend);
        sut.blobBackends = selector;
        PreparedStatement remove = mock(PreparedStatement.class);
        // another sweep took the lapsed claim over and removed the tombstone first
        when(remove.executeUpdate()).thenReturn(0);
        when(connection.prepareStatement(contains("DELETE FROM attachment_blob_tombstones WHERE backend = ? AND blob_key = ? AND claimed_until = ?")))
                .thenReturn(remove);

        assertEquals(0, sut.sweepTombstones(5));

        verify(backend).delete("key-1");
        verify(remove).setTimestamp(3, claimedUntil);
    }

    @Test
    void sweepTombstones_countsATombstoneThisSweepRemoved() throws Exception {
        Timestamp claimedUntil = new Timestamp(1_700_000_000_000L);
        stubOneClaimableTombstone(claimedUntil);
        BlobBackendSelector selector = mock(BlobBackendSelector.class);
        when(selector.forLocator(any())).thenReturn(mock(BlobBackend.class));
        sut.blobBackends = selector;
        PreparedStatement remove = mock(PreparedStatement.class);
        when(remove.executeUpdate()).thenReturn(1);
        when(connection.prepareStatement(contains("DELETE FROM attachment_blob_tombstones WHERE backend = ? AND blob_key = ? AND claimed_until = ?")))
                .thenReturn(remove);

        assertEquals(1, sut.sweepTombstones(5));
    }
    @Test
    void store_streamedLarge_reservationGoneAfterTheIntent_writesNothingAndKeepsNoIntent() throws Exception {
        PreparedStatement covering = mock(PreparedStatement.class);
        ResultSet coveringRow = mock(ResultSet.class);
        when(coveringRow.next()).thenReturn(true).thenReturn(false);
        when(coveringRow.getString(1)).thenReturn("conv-1");
        when(coveringRow.getLong(2)).thenReturn(100_000_000L);
        when(coveringRow.getInt(3)).thenReturn(1);
        when(coveringRow.getTimestamp(4)).thenReturn(new Timestamp(System.currentTimeMillis() + 3_600_000L));
        when(covering.executeQuery()).thenReturn(coveringRow);
        when(connection.prepareStatement(contains("expires_at > NOW()"))).thenReturn(covering);
        // an erasure took the reservation while the type was sniffed: the recheck finds
        // nothing
        PreparedStatement liveness = mock(PreparedStatement.class);
        ResultSet none = mock(ResultSet.class);
        when(none.next()).thenReturn(false);
        when(liveness.executeQuery()).thenReturn(none);
        when(connection.prepareStatement(contains("clock_timestamp()"))).thenReturn(liveness);
        PreparedStatement removeIntent = mock(PreparedStatement.class);
        when(connection.prepareStatement(contains("DELETE FROM attachment_blob_tombstones WHERE backend = ? AND blob_key = ?")))
                .thenReturn(removeIntent);
        BlobBackend backend = mock(BlobBackend.class);
        when(backend.name()).thenReturn("pg-chunks");
        BlobBackendSelector selector = mock(BlobBackendSelector.class);
        when(selector.forWrites()).thenReturn(backend);
        sut.blobBackends = selector;
        InputStream in = new ByteArrayInputStream(new byte[100]);

        assertThrows(AttachmentQuotaExceededException.class, () -> sut.store(in, 30_000_000L, "application/octet-stream", "big.bin",
                "conv-1", "t", "user-1", "res-1", QuotaMode.LARGE_PER_USER));

        verify(liveness).setString(1, "res-1");
        verify(removeIntent).executeUpdate();
        verify(backend, never()).put(anyString(), any(InputStream.class), anyLong(), anyLong(), any());
    }
}
