/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.mongo;

import com.mongodb.client.result.UpdateResult;
import java.time.Instant;
import ai.labs.eddi.engine.attachments.AttachmentRootDeleted;
import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.blob.BlobBackend;
import ai.labs.eddi.engine.attachments.blob.BlobBackendSelector;
import ai.labs.eddi.engine.attachments.blob.BlobLocator;
import ai.labs.eddi.engine.attachments.RecordingEvent;
import ai.labs.eddi.engine.attachments.IAttachmentStore.Attachment;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentQuotaExceededException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentStoreException;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.attachments.QuotaMode;
import com.mongodb.MongoException;
import com.mongodb.MongoOperationTimeoutException;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.gridfs.GridFSBucket;
import com.mongodb.client.gridfs.GridFSDownloadStream;
import com.mongodb.client.gridfs.GridFSFindIterable;
import com.mongodb.client.gridfs.model.GridFSFile;
import com.mongodb.client.gridfs.model.GridFSUploadOptions;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.result.DeleteResult;
import org.bson.BsonDocument;
import org.bson.json.JsonMode;
import org.bson.json.JsonWriterSettings;
import org.bson.BsonValue;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link GridFsAttachmentStore} with mocked GridFSBucket.
 */
class GridFsAttachmentStoreTest {

    private GridFSBucket gridFSBucket;
    private MongoCollection<Document> filesCollection;
    private MongoCollection<Document> grantsCollection;
    private MongoCollection<Document> chunksCollection;
    private GridFsAttachmentStore sut;

    @BeforeEach
    void setUp() throws Exception {
        gridFSBucket = mock(GridFSBucket.class);
        filesCollection = mock(MongoCollection.class);
        // A file's document is there to delete unless a test says otherwise.
        when(filesCollection.deleteOne(any(Bson.class))).thenReturn(DeleteResult.acknowledged(1));
        chunksCollection = mock(MongoCollection.class);
        grantsCollection = mock(MongoCollection.class, RETURNS_DEEP_STUBS);
        sut = createWithMocks(gridFSBucket, filesCollection, grantsCollection);
        setField("chunksCollection", chunksCollection);

        setLong("maxSizeBytes", 20_971_520L);
        // Unlimited quotas by default so store() skips the usage query.
        setLong("maxPerConversation", -1L);
        setLong("maxTotalBytesPerConversation", -1L);
    }

    private void setLong(String field, long value) throws Exception {
        Field f = GridFsAttachmentStore.class.getDeclaredField(field);
        f.setAccessible(true);
        f.setLong(sut, value);
    }

    private static GridFsAttachmentStore createWithMocks(GridFSBucket bucket, MongoCollection<Document> files,
                                                         MongoCollection<Document> grantsCollection)
            throws Exception {
        var objenesis = new org.objenesis.ObjenesisStd();
        GridFsAttachmentStore store = objenesis.newInstance(GridFsAttachmentStore.class);
        Field bucketField = GridFsAttachmentStore.class.getDeclaredField("gridFSBucket");
        bucketField.setAccessible(true);
        bucketField.set(store, bucket);
        Field primaryField = GridFsAttachmentStore.class.getDeclaredField("primaryReadBucket");
        primaryField.setAccessible(true);
        primaryField.set(store, bucket);
        Field filesField = GridFsAttachmentStore.class.getDeclaredField("filesCollection");
        filesField.setAccessible(true);
        filesField.set(store, files);
        Field locksField = GridFsAttachmentStore.class.getDeclaredField("locksCollection");
        locksField.setAccessible(true);
        locksField.set(store, heldLocks());
        Field grantsField = GridFsAttachmentStore.class.getDeclaredField("grantsCollection");
        grantsField.setAccessible(true);
        grantsField.set(store, grantsCollection);
        // No reservations: the usage counts and the conversation cascade find none.
        Field reservationsField = GridFsAttachmentStore.class.getDeclaredField("reservationsCollection");
        reservationsField.setAccessible(true);
        reservationsField.set(store, mock(MongoCollection.class, RETURNS_DEEP_STUBS));
        // No tombstones: an erasure's completeness check finds none pending.
        Field tombstonesField = GridFsAttachmentStore.class.getDeclaredField("tombstonesCollection");
        tombstonesField.setAccessible(true);
        tombstonesField.set(store, mock(MongoCollection.class));
        return store;
    }

    /**
     * A locks collection in which every lock taken stays held: each holder check
     * finds its document.
     */
    @SuppressWarnings("unchecked")
    private static MongoCollection<Document> heldLocks() {
        MongoCollection<Document> locks = mock(MongoCollection.class);
        FindIterable<Document> held = mock(FindIterable.class);
        when(held.first()).thenReturn(new Document("owner", "held"));
        when(locks.find(any(Bson.class))).thenReturn(held);
        return locks;
    }

    /** The ObjectId a single-field filter such as {@code eq("_id", id)} matches. */
    private static ObjectId idIn(Bson filter, String field) {
        BsonValue value = filter.toBsonDocument().get(field);
        return value != null && value.isObjectId() ? value.asObjectId().getValue() : null;
    }

    /** That the file's document was deleted (its chunks go first). */
    private void verifyDeleted(ObjectId id) {
        verify(chunksCollection).deleteMany(argThat((Bson filter) -> id.equals(idIn(filter, "files_id"))));
        verify(filesCollection).deleteOne(argThat((Bson filter) -> id.equals(idIn(filter, "_id"))));
    }

    private void verifyDocumentNotDeleted(ObjectId id) {
        verify(filesCollection, never()).deleteOne(argThat((Bson filter) -> id.equals(idIn(filter, "_id"))));
    }

    /** Mock a single GridFSFile with the given owner / grants metadata. */
    private static GridFSFile mockFile(ObjectId id, String owner, String mime, List<String> grants, String ref) {
        GridFSFile f = mock(GridFSFile.class);
        when(f.getObjectId()).thenReturn(id);
        when(f.getFilename()).thenReturn("file.bin");
        when(f.getLength()).thenReturn(123L);
        Document md = new Document();
        if (owner != null)
            md.append("conversationId", owner);
        if (mime != null)
            md.append("mimeType", mime);
        if (ref != null)
            md.append("storageRef", ref);
        if (grants != null)
            md.append("grants", grants);
        when(f.getMetadata()).thenReturn(md);
        return f;
    }

    /**
     * Make gridFSBucket.find(any) resolve to a single-first() iterable returning
     * {@code file}.
     */
    private void whenFindFirst(GridFSFile file) {
        GridFSFindIterable it = mock(GridFSFindIterable.class);
        when(gridFSBucket.find(any(Bson.class))).thenReturn(it);
        when(it.first()).thenReturn(file);
        // A root's delete also sweeps its lineage: iterate as empty.
        @SuppressWarnings("unchecked")
        MongoCursor<GridFSFile> empty = mock(MongoCursor.class);
        doReturn(empty).when(it).iterator();
    }

    /**
     * Make gridFSBucket.find(any) iterate over the given files (for
     * delete/list/quota).
     */
    private void whenFindIterate(GridFSFile... files) {
        GridFSFindIterable it = mock(GridFSFindIterable.class);
        when(gridFSBucket.find(any(Bson.class))).thenReturn(it);
        @SuppressWarnings("unchecked")
        MongoCursor<GridFSFile> cursor = mock(MongoCursor.class);
        doReturn(cursor).when(it).iterator();
        // hasNext() returns true once per file then false; next() returns each file
        // in order. Generalizes to any file count (not just 0/1/2).
        Boolean[] hasNext = new Boolean[files.length + 1];
        for (int i = 0; i < files.length; i++) {
            hasNext[i] = true;
        }
        hasNext[files.length] = false;
        var hasNextStub = when(cursor.hasNext());
        for (Boolean b : hasNext) {
            hasNextStub = hasNextStub.thenReturn(b);
        }
        if (files.length > 0) {
            var nextStub = when(cursor.next());
            for (GridFSFile f : files) {
                nextStub = nextStub.thenReturn(f);
            }
        }
    }

    // ─── store() ────────────────────────────────────────────────

    @Test
    void store_validData_returnsUuidRef() throws Exception {
        byte[] data = "Hello, World!".getBytes();
        when(gridFSBucket.uploadFromStream(anyString(), any(ByteArrayInputStream.class), any(GridFSUploadOptions.class)))
                .thenReturn(new ObjectId());

        Attachment result = sut.store(data, "application/octet-stream", "test.txt", "conv-1", "tenant-1");

        assertNotNull(result);
        // storageRef is a random UUID, not the ObjectId hex
        assertDoesNotThrow(() -> UUID.fromString(result.storageRef()));
        assertEquals("test.txt", result.filename());
        assertEquals("application/octet-stream", result.mimeType());
        assertEquals(data.length, result.sizeBytes());
        assertEquals("conv-1", result.conversationId());
    }

    @Test
    void store_nullBytes_throwsException() {
        var ex = assertThrows(AttachmentStoreException.class,
                () -> sut.store(null, "text/plain", "f.txt", "conv", "t"));
        assertTrue(ex.getMessage().contains("empty"));
    }

    @Test
    void store_emptyBytes_throwsException() {
        var ex = assertThrows(AttachmentStoreException.class,
                () -> sut.store(new byte[0], "text/plain", "f.txt", "conv", "t"));
        assertTrue(ex.getMessage().contains("empty"));
    }

    @Test
    void store_exceedsMaxSize_throwsException() throws Exception {
        setLong("maxSizeBytes", 5L);
        var ex = assertThrows(AttachmentStoreException.class,
                () -> sut.store(new byte[6], "application/octet-stream", "big.bin", "conv", "t"));
        assertTrue(ex.getMessage().contains("exceeds max size"));
    }

    @Test
    void store_mimeMismatch_throwsException() {
        byte[] pngBytes = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};
        var ex = assertThrows(AttachmentStoreException.class,
                () -> sut.store(pngBytes, "image/jpeg", "fake.jpg", "conv", "t"));
        assertTrue(ex.getMessage().contains("MIME type mismatch"));
    }

    @Test
    void store_countQuotaExceeded_throwsException() throws Exception {
        setLong("maxPerConversation", 1L);
        // one existing file → adding a second exceeds the count quota
        whenFindIterate(mockFile(new ObjectId(), "conv", "text/plain", List.of(), "r1"));

        var ex = assertThrows(AttachmentStoreException.class,
                () -> sut.store("data".getBytes(), "text/plain", "f.txt", "conv", "t"));
        assertTrue(ex.getMessage().contains("quota exceeded"));
    }

    @Test
    void store_byteQuotaExceeded_throwsException() throws Exception {
        setLong("maxTotalBytesPerConversation", 100L);
        GridFSFile existing = mock(GridFSFile.class);
        when(existing.getLength()).thenReturn(60L);
        whenFindIterate(existing); // 60 existing + 50 incoming > 100

        var ex = assertThrows(AttachmentStoreException.class,
                () -> sut.store(new byte[50], "text/plain", "f.txt", "conv", "t"));
        assertTrue(ex.getMessage().contains("storage quota exceeded"));
    }

    // ─── load() ─────────────────────────────────────────────────

    @Test
    void load_owner_returnsBytes() throws Exception {
        ObjectId id = new ObjectId();
        whenFindFirst(mockFile(id, "conv-1", "text/plain", List.of(), "uuid-1"));
        doAnswer(inv -> {
            OutputStream out = inv.getArgument(1);
            out.write("file content".getBytes());
            return null;
        }).when(gridFSBucket).downloadToStream(eq(id), any(OutputStream.class));

        byte[] result = sut.load("uuid-1", "conv-1");
        assertArrayEquals("file content".getBytes(), result);
    }

    @Test
    void load_grantedConversation_returnsBytes() throws Exception {
        ObjectId id = new ObjectId();
        whenFindFirst(mockFile(id, "conv-owner", "text/plain", List.of("conv-guest"), "uuid-1"));
        doAnswer(inv -> {
            OutputStream out = inv.getArgument(1);
            out.write("granted".getBytes());
            return null;
        }).when(gridFSBucket).downloadToStream(eq(id), any(OutputStream.class));

        byte[] result = sut.load("uuid-1", "conv-guest");
        assertArrayEquals("granted".getBytes(), result);
    }

    @Test
    void load_notFound_throwsException() {
        whenFindFirst(null);
        var ex = assertThrows(AttachmentStoreException.class, () -> sut.load("missing", "conv-1"));
        assertTrue(ex.getMessage().contains("not found"));
    }

    @Test
    void load_crossConversationNoGrant_throwsException() {
        whenFindFirst(mockFile(new ObjectId(), "conv-owner", "text/plain", List.of(), "uuid-1"));
        var ex = assertThrows(AttachmentStoreException.class, () -> sut.load("uuid-1", "conv-other"));
        assertTrue(ex.getMessage().contains("Cross-conversation access denied"));
        assertFalse(ex.getMessage().contains("conv-owner"), "the denial must not name the owning conversation: " + ex.getMessage());
    }

    @Test
    void load_nullMetadata_failsClosed() throws Exception {
        // a legacy blob with no recorded owner is not readable by whoever knows its
        // reference - the PostgreSQL store already refused it
        ObjectId id = new ObjectId();
        GridFSFile f = mock(GridFSFile.class);
        when(f.getObjectId()).thenReturn(id);
        when(f.getMetadata()).thenReturn(null);
        whenFindFirst(f);

        assertThrows(AttachmentStoreException.class, () -> sut.load("any", "any-conv"));
        verify(gridFSBucket, never()).downloadToStream(any(ObjectId.class), any(OutputStream.class));
    }

    @Test
    void load_legacyObjectIdRef_resolves() throws Exception {
        ObjectId id = new ObjectId();
        whenFindFirst(mockFile(id, "conv-1", "text/plain", List.of(), null));
        doAnswer(inv -> {
            OutputStream out = inv.getArgument(1);
            out.write("legacy".getBytes());
            return null;
        }).when(gridFSBucket).downloadToStream(eq(id), any(OutputStream.class));

        // a valid ObjectId hex still resolves (legacy blobs)
        byte[] result = sut.load(id.toHexString(), "conv-1");
        assertArrayEquals("legacy".getBytes(), result);
    }

    @Test
    void load_nullOwnerMetadata_failsClosed() throws Exception {
        // metadata present but conversationId absent: no owner, so nobody's to read
        ObjectId id = new ObjectId();
        whenFindFirst(mockFile(id, null, "text/plain", List.of(), "uuid-1"));

        assertThrows(AttachmentStoreException.class, () -> sut.load("uuid-1", "any-conv"));
    }

    @Test
    void load_nullOwnerButGranted_isReadable() throws Exception {
        ObjectId id = new ObjectId();
        whenFindFirst(mockFile(id, null, "text/plain", List.of("conv-guest"), "uuid-1"));
        doAnswer(inv -> {
            OutputStream out = inv.getArgument(1);
            out.write("ok".getBytes());
            return null;
        }).when(gridFSBucket).downloadToStream(eq(id), any(OutputStream.class));

        assertArrayEquals("ok".getBytes(), sut.load("uuid-1", "conv-guest"));
    }

    @Test
    void delete_nullOwner_isAllowed() throws Exception {
        // reads of an ownerless legacy blob are refused, but deleting discloses
        // nothing and must stay possible, or erasure could never remove it
        ObjectId id = new ObjectId();
        whenFindFirst(mockFile(id, null, "text/plain", List.of(), "uuid-1"));

        assertTrue(sut.delete("uuid-1", "any-conv"));
        verifyDeleted(id);
    }

    @Test
    void delete_nullMetadata_isAllowed() throws Exception {
        ObjectId id = new ObjectId();
        GridFSFile f = mock(GridFSFile.class);
        when(f.getObjectId()).thenReturn(id);
        when(f.getMetadata()).thenReturn(null);
        whenFindFirst(f);

        assertTrue(sut.delete("any", "any-conv"));
        verifyDeleted(id);
    }

    // ─── getMetadata() ──────────────────────────────────────────

    @Test
    void getMetadata_owner_returnsMetadata() throws Exception {
        whenFindFirst(mockFile(new ObjectId(), "conv-1", "image/png", List.of(), "uuid-1"));
        Attachment meta = sut.getMetadata("uuid-1", "conv-1");
        assertEquals("uuid-1", meta.storageRef());
        assertEquals("image/png", meta.mimeType());
        assertEquals("conv-1", meta.conversationId());
        assertEquals(123L, meta.sizeBytes());
    }

    @Test
    void getMetadata_denied_throws() {
        whenFindFirst(mockFile(new ObjectId(), "conv-1", "image/png", List.of(), "uuid-1"));
        assertThrows(AttachmentStoreException.class, () -> sut.getMetadata("uuid-1", "conv-other"));
    }

    @Test
    void getMetadata_notFound_throws() {
        whenFindFirst(null);
        assertThrows(AttachmentStoreException.class, () -> sut.getMetadata("missing", "conv-1"));
    }

    @Test
    void getMetadata_grantedConversation_returnsMetadata() throws Exception {
        whenFindFirst(mockFile(new ObjectId(), "conv-owner", "application/pdf", List.of("conv-guest"), "uuid-1"));
        Attachment meta = sut.getMetadata("uuid-1", "conv-guest");
        assertEquals("application/pdf", meta.mimeType());
    }

    @Test
    void getMetadata_nullMetadata_failsClosed() throws Exception {
        GridFSFile f = mock(GridFSFile.class);
        when(f.getFilename()).thenReturn("x.bin");
        when(f.getLength()).thenReturn(9L);
        when(f.getMetadata()).thenReturn(null);
        whenFindFirst(f);

        // no metadata means no recorded owner: refused, not defaulted
        assertThrows(AttachmentStoreException.class, () -> sut.getMetadata("uuid-1", "conv-1"));
    }

    // ─── grantAccess() ──────────────────────────────────────────

    @Test
    void grantAccess_writesTheGrantRowAndTheLegacyArray() throws Exception {
        whenFindFirst(mockFile(new ObjectId(), "conv-owner", "application/pdf", List.of(), "uuid-1"));

        assertDoesNotThrow(() -> sut.grantAccess("uuid-1", "conv-guest"));
        verify(grantsCollection).updateOne(any(Bson.class), any(Bson.class), any(UpdateOptions.class));
        verify(filesCollection).updateOne(any(Bson.class), any(Bson.class));
    }

    @Test
    void grantAccess_notFound_throws() {
        whenFindFirst(null);

        assertThrows(IAttachmentStore.AttachmentNotFoundException.class, () -> sut.grantAccess("missing", "conv-guest"));
        verifyNoInteractions(grantsCollection);
    }

    // ─── delete() ───────────────────────────────────────────────

    @Test
    void delete_owner_deletesAndReturnsTrue() throws Exception {
        ObjectId id = new ObjectId();
        whenFindFirst(mockFile(id, "conv-1", "text/plain", List.of(), "uuid-1"));
        assertTrue(sut.delete("uuid-1", "conv-1"));
        verifyDeleted(id);
    }

    @Test
    @DisplayName("a root's lineage is deleted before the root, so a failure part way leaves the root for a retry")
    void delete_root_deletesItsLineageBeforeItself() throws Exception {
        ObjectId rootId = new ObjectId();
        ObjectId viewId = new ObjectId();
        GridFSFile root = mockFile(rootId, "conv-1", "application/pdf", List.of(), "root-1");
        GridFSFile view = mockFile(viewId, "conv-1", "text/plain", List.of(), "view-1");
        GridFSFindIterable byRef = mock(GridFSFindIterable.class);
        when(byRef.first()).thenReturn(root);
        GridFSFindIterable lineage = mock(GridFSFindIterable.class);
        @SuppressWarnings("unchecked")
        MongoCursor<GridFSFile> cursor = mock(MongoCursor.class);
        doReturn(cursor).when(lineage).iterator();
        when(cursor.hasNext()).thenReturn(true, false, false);
        when(cursor.next()).thenReturn(view);
        // the ref read to take the source lock, the same read under the lock, then the
        // lineage
        when(gridFSBucket.find(any(Bson.class))).thenReturn(byRef, byRef, lineage);
        when(chunksCollection.deleteMany(argThat((Bson filter) -> viewId.equals(idIn(filter, "files_id")))))
                .thenThrow(new MongoException("connection reset"));
        RecordingEvent<AttachmentRootDeleted> events = new RecordingEvent<>();
        setField("rootDeletedEvent", events);

        assertThrows(MongoException.class, () -> sut.delete("root-1", "conv-1"));
        verifyDocumentNotDeleted(viewId);
        verifyDocumentNotDeleted(rootId);
        assertTrue(events.fired().isEmpty(), "nothing deleted, nothing announced");
    }

    @Test
    @DisplayName("once the root is gone its event fires, even when the clean-up after it fails")
    void delete_root_announcesItEvenWhenTheSweepAfterItFails() throws Exception {
        ObjectId rootId = new ObjectId();
        GridFSFile root = mockFile(rootId, "conv-1", "application/pdf", List.of(), "root-1");
        GridFSFindIterable byRef = mock(GridFSFindIterable.class);
        when(byRef.first()).thenReturn(root);
        GridFSFindIterable empty = mock(GridFSFindIterable.class);
        @SuppressWarnings("unchecked")
        MongoCursor<GridFSFile> none = mock(MongoCursor.class);
        doReturn(none).when(empty).iterator();
        // the ref read to take the source lock, the same read under the lock, the first
        // lineage sweep, then the second one fails
        when(gridFSBucket.find(any(Bson.class))).thenReturn(byRef, byRef, empty).thenThrow(new MongoOperationTimeoutException("slow"));
        RecordingEvent<AttachmentRootDeleted> events = new RecordingEvent<>();
        setField("rootDeletedEvent", events);

        assertThrows(MongoOperationTimeoutException.class, () -> sut.delete("root-1", "conv-1"));
        verifyDeleted(rootId);
        assertEquals(List.of("root-1"), events.fired().stream().map(AttachmentRootDeleted::rootRef).toList());
    }

    @Test
    @DisplayName("a file is deleted chunks first, then its document, which tells the call that removed it")
    void deleteIfPresent_deletesTheChunksBeforeTheDocument() {
        ObjectId id = new ObjectId();

        assertTrue(sut.deleteIfPresent(id));

        InOrder order = inOrder(chunksCollection, filesCollection);
        order.verify(chunksCollection).deleteMany(argThat((Bson filter) -> id.equals(idIn(filter, "files_id"))));
        order.verify(filesCollection).deleteOne(argThat((Bson filter) -> id.equals(idIn(filter, "_id"))));
    }

    @Test
    @DisplayName("a file already gone is not an error, and this call did not remove it")
    void deleteIfPresent_aFileAlreadyGoneIsNotRemovedByThisCall() {
        when(filesCollection.deleteOne(any(Bson.class))).thenReturn(DeleteResult.acknowledged(0));

        assertFalse(sut.deleteIfPresent(new ObjectId()));
    }

    @Test
    @DisplayName("a chunk delete that fails leaves the document, so a retry still finds the file")
    void deleteIfPresent_aFailedChunkDeleteLeavesTheDocumentForARetry() {
        ObjectId id = new ObjectId();
        when(chunksCollection.deleteMany(any(Bson.class))).thenThrow(new MongoException("chunk delete failed"));

        assertThrows(MongoException.class, () -> sut.deleteIfPresent(id));
        verifyDocumentNotDeleted(id);
    }

    @Test
    @DisplayName("of two deletes that read the same root, only the one that removed it reports and announces it")
    void delete_root_theCallThatLostTheRaceAnnouncesNothing() throws Exception {
        ObjectId rootId = new ObjectId();
        whenFindFirst(mockFile(rootId, "conv-1", "application/pdf", List.of(), "root-1"));
        when(filesCollection.deleteOne(any(Bson.class))).thenReturn(DeleteResult.acknowledged(0));
        RecordingEvent<AttachmentRootDeleted> events = new RecordingEvent<>();
        setField("rootDeletedEvent", events);

        assertFalse(sut.delete("root-1", "conv-1"));
        assertTrue(events.fired().isEmpty());
    }

    @Test
    @DisplayName("a root the conversation sweep did not remove is neither counted, announced nor swept: another delete removed it and sweeps its lineage itself, or a promote made it a library document")
    void deleteByConversation_aRootAnotherDeleteRemovedIsNotAnnounced() throws Exception {
        ObjectId id = new ObjectId();
        whenFindIterate(mockFile(id, "conv-1", "text/plain", List.of(), "root-1"));
        when(filesCollection.deleteOne(any(Bson.class))).thenReturn(DeleteResult.acknowledged(0));
        RecordingEvent<AttachmentRootDeleted> events = new RecordingEvent<>();
        setField("rootDeletedEvent", events);

        assertEquals(0, sut.deleteByConversation("conv-1"));
        assertTrue(events.fired().isEmpty());
        // the conversation's files once; no lineage sweep under a root this call did
        // not
        // remove, since a promoted root's views are the library's
        verify(gridFSBucket, times(1)).find(any(Bson.class));
    }

    @Test
    @DisplayName("a writer whose lease was taken over no longer holds its locks")
    @SuppressWarnings("unchecked")
    void holdsAll_isFalseOnceALeaseWasTakenOver() throws Exception {
        MongoCollection<Document> locks = mock(MongoCollection.class);
        // The lock documents as stored: source:r was taken over, same _id, new owner.
        Map<String, String> owners = Map.of("user:u", "t1", "source:r", "t-successor");
        when(locks.find(any(Bson.class))).thenAnswer(invocation -> {
            BsonDocument filter = invocation.<Bson>getArgument(0).toBsonDocument();
            String key = flatten(filter).get("_id");
            String owner = flatten(filter).get("owner");
            FindIterable<Document> result = mock(FindIterable.class);
            when(result.first()).thenReturn(owner != null && owner.equals(owners.get(key)) ? new Document("_id", key).append("owner", owner) : null);
            return result;
        });
        setField("locksCollection", locks);

        assertFalse(sut.holdsAll(List.of(new String[]{"user:u", "t1"}, new String[]{"source:r", "t2"})), "the old token no longer holds it");
        assertTrue(sut.holdsAll(List.of(new String[]{"user:u", "t1"}, new String[]{"source:r", "t-successor"})), "the successor's does");
    }

    @Test
    @DisplayName("a ref a secondary does not have yet is looked up again on the primary")
    void getMetadata_missOnASecondary_retriesOnThePrimary() throws Exception {
        GridFSBucket nearest = mock(GridFSBucket.class);
        GridFSFindIterable miss = mock(GridFSFindIterable.class);
        when(miss.first()).thenReturn(null);
        when(nearest.find(any(Bson.class))).thenReturn(miss);
        setField("gridFSBucket", nearest);
        whenFindFirst(mockFile(new ObjectId(), "conv-1", "image/png", List.of(), "uuid-1")); // the primary

        assertEquals("uuid-1", sut.getMetadata("uuid-1", "conv-1").storageRef());
        // the secondary first, the primary only after its miss
        InOrder order = inOrder(nearest, gridFSBucket);
        order.verify(nearest).find(any(Bson.class));
        order.verify(gridFSBucket).find(any(Bson.class));
    }

    @Test
    @DisplayName("the page count is read from the primary even when a secondary returned the root without it")
    void pageCount_isReadFromThePrimary() throws Exception {
        ObjectId id = new ObjectId();
        GridFSBucket nearest = mock(GridFSBucket.class);
        GridFSFindIterable stale = mock(GridFSFindIterable.class);
        GridFSFile staleRoot = mockFile(id, "conv-1", "application/pdf", List.of(), "root-1");
        when(stale.first()).thenReturn(staleRoot);
        when(nearest.find(any(Bson.class))).thenReturn(stale);
        setField("gridFSBucket", nearest);
        GridFSFile counted = mockFile(id, "conv-1", "application/pdf", List.of(), "root-1");
        counted.getMetadata().append("pageCount", 12);
        whenFindFirst(counted); // the primary

        assertEquals(12, sut.pageCount("root-1", "conv-1"));
    }

    @Test
    @DisplayName("a slice's bytes are returned even when recording its access fails")
    void load_slice_aFailedAccessUpdateStillReturnsTheBytes() throws Exception {
        ObjectId id = new ObjectId();
        GridFSFile root = mockFile(new ObjectId(), "conv-1", "application/pdf", List.of(), "root-1");
        GridFSFile slice = mockFile(id, "conv-1", "application/pdf", List.of(), "slice-1");
        slice.getMetadata().append("rootRef", "root-1").append("kind", "PDF_SLICE");
        GridFSFindIterable bySlice = mock(GridFSFindIterable.class);
        when(bySlice.first()).thenReturn(slice);
        GridFSFindIterable byRoot = mock(GridFSFindIterable.class);
        when(byRoot.first()).thenReturn(root);
        when(gridFSBucket.find(any(Bson.class))).thenReturn(bySlice, byRoot);
        doAnswer(invocation -> {
            invocation.<OutputStream>getArgument(1).write("%PDF".getBytes());
            return null;
        }).when(gridFSBucket).downloadToStream(eq(id), any(OutputStream.class));
        when(filesCollection.updateOne(any(Bson.class), any(Bson.class))).thenThrow(new MongoException("not primary"));

        assertArrayEquals("%PDF".getBytes(), sut.load("slice-1", "conv-1"));
    }

    @Test
    @DisplayName("a slice is opened even when recording its access fails")
    void open_slice_aFailedAccessUpdateStillOpensTheBytes() throws Exception {
        ObjectId id = new ObjectId();
        GridFSFile root = mockFile(new ObjectId(), "conv-1", "application/pdf", List.of(), "root-1");
        GridFSFile slice = mockFile(id, "conv-1", "application/pdf", List.of(), "slice-1");
        slice.getMetadata().append("rootRef", "root-1").append("kind", "PDF_SLICE");
        GridFSFindIterable bySlice = mock(GridFSFindIterable.class);
        when(bySlice.first()).thenReturn(slice);
        GridFSFindIterable byRoot = mock(GridFSFindIterable.class);
        when(byRoot.first()).thenReturn(root);
        when(gridFSBucket.find(any(Bson.class))).thenReturn(bySlice, byRoot);
        GridFSDownloadStream download = mock(GridFSDownloadStream.class);
        when(download.read(any(byte[].class), anyInt(), anyInt())).thenAnswer(invocation -> {
            byte[] target = invocation.getArgument(0);
            int offset = invocation.getArgument(1);
            byte[] content = "%PDF".getBytes();
            System.arraycopy(content, 0, target, offset, content.length);
            return content.length;
        }).thenReturn(-1);
        when(gridFSBucket.openDownloadStream(id)).thenReturn(download);
        when(filesCollection.updateOne(any(Bson.class), any(Bson.class))).thenThrow(new MongoException("not primary"));

        try (InputStream opened = sut.open("slice-1", "conv-1")) {
            assertArrayEquals("%PDF".getBytes(), opened.readAllBytes());
        }
    }

    @Test
    @DisplayName("a file whose bytes cannot be marked for removal is kept, so a retry still finds it")
    @SuppressWarnings("unchecked")
    void delete_locatedFile_aFailedRetirementMarkerKeepsTheRecord() throws Exception {
        ObjectId id = new ObjectId();
        GridFSFile file = mockFile(id, "conv-1", "application/pdf", List.of(), "root-1");
        file.getMetadata().append("blobBackend", "s3").append("blobKey", "key-1");
        whenFindFirst(file);
        MongoCollection<Document> tombstones = mock(MongoCollection.class);
        when(tombstones.updateOne(any(Bson.class), anyList(), any(UpdateOptions.class))).thenThrow(new MongoException("not primary"));
        setField("tombstonesCollection", tombstones);

        assertThrows(IllegalStateException.class, () -> sut.delete("root-1", "conv-1"));
        verifyDocumentNotDeleted(id);
    }

    @Test
    @DisplayName("a rolled-back upload whose chunk delete fails keeps its document for a retry")
    void deleteQuietly_aFailedChunkDeleteKeepsTheDocument() throws Exception {
        ObjectId id = new ObjectId();
        when(chunksCollection.deleteMany(any(Bson.class))).thenThrow(new MongoException("chunk delete failed"));
        var method = GridFsAttachmentStore.class.getDeclaredMethod("deleteQuietly", ObjectId.class);
        method.setAccessible(true);

        assertEquals(false, method.invoke(sut, id));
        verifyDocumentNotDeleted(id);
    }

    @Test
    @DisplayName("a lineage read whose requester lost access meanwhile returns nothing")
    void findDerived_accessRevokedAfterTheCheck_isNotFound() throws Exception {
        ObjectId rootId = new ObjectId();
        GridFSFindIterable granted = mock(GridFSFindIterable.class);
        GridFSFile grantedRoot = mockFile(rootId, "conv-owner", "application/pdf", List.of("conv-guest"), "root-1");
        when(granted.first()).thenReturn(grantedRoot);
        GridFSFindIterable views = mock(GridFSFindIterable.class);
        when(views.sort(any(Bson.class))).thenReturn(views);
        GridFSFile view = mockFile(new ObjectId(), "conv-owner", "text/plain", List.of(), "view-1");
        when(views.first()).thenReturn(view);
        GridFSFindIterable revoked = mock(GridFSFindIterable.class);
        GridFSFile revokedRoot = mockFile(rootId, "conv-owner", "application/pdf", List.of(), "root-1");
        when(revoked.first()).thenReturn(revokedRoot);
        when(gridFSBucket.find(any(Bson.class))).thenReturn(granted, views, revoked);
        when(grantsCollection.countDocuments(any(Bson.class))).thenReturn(0L);

        assertThrows(IAttachmentStore.AttachmentNotFoundException.class,
                () -> sut.findDerived("root-1", Derivation.Kind.TEXT_PART, "u1", "conv-guest"));
    }

    /** Field → string value of every equality in a filter, however it nests. */
    private static Map<String, String> flatten(BsonDocument filter) {
        Map<String, String> values = new HashMap<>();
        filter.forEach((key, value) -> {
            if (value.isArray()) {
                value.asArray().forEach(clause -> values.putAll(flatten(clause.asDocument())));
            } else if (value.isString()) {
                values.put(key, value.asString().getValue());
            }
        });
        return values;
    }

    private void setField(String name, Object value) throws Exception {
        Field f = GridFsAttachmentStore.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(sut, value);
    }

    @Test
    void delete_notFound_returnsFalse() throws Exception {
        whenFindFirst(null);
        assertFalse(sut.delete("missing", "conv-1"));
    }

    @Test
    void delete_nonOwner_throws() {
        whenFindFirst(mockFile(new ObjectId(), "conv-owner", "text/plain", List.of("conv-guest"), "uuid-1"));
        // even a grantee cannot delete
        assertThrows(AttachmentStoreException.class, () -> sut.delete("uuid-1", "conv-guest"));
    }

    // ─── deleteByConversation() ─────────────────────────────────

    @Test
    void deleteByConversation_deletesMatchingFiles() {
        ObjectId id1 = new ObjectId();
        ObjectId id2 = new ObjectId();
        GridFSFile f1 = mock(GridFSFile.class);
        GridFSFile f2 = mock(GridFSFile.class);
        when(f1.getObjectId()).thenReturn(id1);
        when(f2.getObjectId()).thenReturn(id2);
        whenFindIterate(f1, f2);
        when(filesCollection.deleteOne(any(Bson.class))).thenReturn(DeleteResult.acknowledged(1));

        long count = sut.deleteByConversation("conv-1");
        assertEquals(2, count);
        // Each file goes only while it is still the conversation's: one conditional
        // delete of its files document, then its chunks.
        ArgumentCaptor<Bson> condition = ArgumentCaptor.forClass(Bson.class);
        verify(filesCollection, times(2)).deleteOne(condition.capture());
        String rendered = condition.getValue().toBsonDocument().toJson();
        assertTrue(rendered.contains("\"metadata.ownerScope\": {\"$nin\": [\"USER\", \"TEAM\"]}"), rendered);
        verify(chunksCollection).deleteMany(Filters.eq("files_id", id1));
        verify(chunksCollection).deleteMany(Filters.eq("files_id", id2));
    }

    @Test
    @DisplayName("a file a promote moved after the cursor read it stays, and is not announced")
    void deleteByConversation_keepsAFilePromotedMeanwhile() {
        ObjectId id = new ObjectId();
        GridFSFile file = mock(GridFSFile.class);
        when(file.getObjectId()).thenReturn(id);
        whenFindIterate(file);
        when(filesCollection.deleteOne(any(Bson.class))).thenReturn(DeleteResult.acknowledged(0));

        assertEquals(0, sut.deleteByConversation("conv-1"));
        verify(chunksCollection, never()).deleteMany(any(Bson.class));
        verify(gridFSBucket, never()).delete(any(ObjectId.class));
    }

    @Test
    @DisplayName("the erasure sweep lists the blobs on the primary: a lagging secondary left committed ones behind")
    void deleteByConversation_enumeratesFromThePrimary() throws Exception {
        ObjectId id = new ObjectId();
        GridFSFile file = mock(GridFSFile.class);
        when(file.getObjectId()).thenReturn(id);
        whenFindIterate(file); // on the primary-read bucket
        GridFSBucket nearest = mock(GridFSBucket.class);
        Field bucketField = GridFsAttachmentStore.class.getDeclaredField("gridFSBucket");
        bucketField.setAccessible(true);
        bucketField.set(sut, nearest);

        when(filesCollection.deleteOne(any(Bson.class))).thenReturn(DeleteResult.acknowledged(1));

        assertEquals(1, sut.deleteByConversation("conv-1"));
        verify(nearest, never()).find(any(Bson.class));
        verify(filesCollection).deleteOne(any(Bson.class));
    }

    @Test
    @DisplayName("roots the conversation sweep already removed are announced even when it stops part way")
    void deleteByConversation_announcesRemovedRootsWhenTheSweepFails() throws Exception {
        ObjectId id = new ObjectId();
        GridFSFile root = mockFile(id, "conv-1", "text/plain", List.of(), "root-1");
        GridFSFindIterable owned = mock(GridFSFindIterable.class);
        @SuppressWarnings("unchecked")
        MongoCursor<GridFSFile> cursor = mock(MongoCursor.class);
        doReturn(cursor).when(owned).iterator();
        when(cursor.hasNext()).thenReturn(true, false);
        when(cursor.next()).thenReturn(root);
        when(gridFSBucket.find(any(Bson.class))).thenReturn(owned).thenThrow(new MongoOperationTimeoutException("slow"));
        RecordingEvent<AttachmentRootDeleted> events = new RecordingEvent<>();
        setField("rootDeletedEvent", events);

        assertThrows(MongoOperationTimeoutException.class, () -> sut.deleteByConversation("conv-1"));
        verify(filesCollection).deleteOne(any(Bson.class));
        assertEquals(List.of("root-1"), events.fired().stream().map(AttachmentRootDeleted::rootRef).toList());
    }

    @Test
    @DisplayName("the erasure deletes the reservations and scans the files under the conversation lock, and deletes the files after it")
    @SuppressWarnings("unchecked")
    void deleteByConversation_deletesReservationsAndScansUnderTheConversationLock() throws Exception {
        MongoCollection<Document> locks = heldLocks();
        setField("locksCollection", locks);
        MongoCollection<Document> reservations = mock(MongoCollection.class);
        setField("reservationsCollection", reservations);
        ObjectId id = new ObjectId();
        GridFSFile file = mock(GridFSFile.class);
        when(file.getObjectId()).thenReturn(id);
        whenFindIterate(file);

        assertEquals(1, sut.deleteByConversation("conv-1"));

        // A reserve or convert, which take the same lock, cannot fall between the
        // reservation delete and the scan
        ArgumentCaptor<Document> taken = ArgumentCaptor.forClass(Document.class);
        InOrder order = inOrder(locks, reservations, gridFSBucket, filesCollection);
        order.verify(locks).insertOne(taken.capture());
        order.verify(reservations).deleteMany(any(Bson.class));
        order.verify(gridFSBucket).find(any(Bson.class));
        order.verify(locks).deleteOne(any(Bson.class));
        order.verify(filesCollection).deleteOne(any(Bson.class));
        assertEquals("conversation:conv-1", taken.getValue().getString("_id"));
    }

    @Test
    @DisplayName("an erasure that cannot delete the owner's bytes fails, after sweeping the owner's tombstones only")
    @SuppressWarnings("unchecked")
    void deleteByConversation_pendingTombstones_sweepsTheOwnersOnlyThenFails() throws Exception {
        setField("locksCollection", heldLocks());
        setField("reservationsCollection", mock(MongoCollection.class));
        MongoCollection<Document> tombstones = mock(MongoCollection.class);
        when(tombstones.countDocuments(any(Bson.class))).thenReturn(1L);
        when(tombstones.findOneAndUpdate(any(Bson.class), anyList(), any(FindOneAndUpdateOptions.class))).thenReturn(null);
        setField("tombstonesCollection", tombstones);
        whenFindIterate();

        IllegalStateException incomplete = assertThrows(IllegalStateException.class, () -> sut.deleteByConversation("conv-1"));

        assertTrue(incomplete.getMessage().contains("retry"));
        ArgumentCaptor<Bson> claim = ArgumentCaptor.forClass(Bson.class);
        verify(tombstones).findOneAndUpdate(claim.capture(), anyList(), any(FindOneAndUpdateOptions.class));
        String json = claim.getValue().toBsonDocument().toJson();
        assertTrue(json.contains("ownerKey") && json.contains("conv-1"), "the claim names the erased owner: " + json);
    }

    @Test
    @DisplayName("a large upload whose reservation an erasure took while its type was sniffed writes no bytes and keeps no tombstone")
    @SuppressWarnings("unchecked")
    void store_streamedLarge_reservationGoneAfterTheMarker_writesNothing() throws Exception {
        setLong("maxSizeBytes", 5L);
        MongoCollection<Document> reservations = mock(MongoCollection.class);
        FindIterable<Document> live = mock(FindIterable.class);
        when(live.first()).thenReturn(new Document("_id", "res-1").append("ownerKey", "conv-1").append("bytes", 100L).append("count", 1)
                .append("expiresAt", new Date(System.currentTimeMillis() + 60_000L)));
        FindIterable<Document> gone = mock(FindIterable.class);
        when(gone.first()).thenReturn(null);
        // the first lookup (the cover check) finds it, the recheck after the marker
        // does not
        when(reservations.find(any(Bson.class))).thenReturn(live, gone);
        setField("reservationsCollection", reservations);
        MongoCollection<Document> tombstones = mock(MongoCollection.class);
        setField("tombstonesCollection", tombstones);
        BlobBackend backend = mock(BlobBackend.class);
        when(backend.name()).thenReturn("s3");
        BlobBackendSelector selector = mock(BlobBackendSelector.class);
        when(selector.forWrites()).thenReturn(backend);
        sut.blobBackends = selector;
        byte[] bytes = new byte[100];

        assertThrows(AttachmentQuotaExceededException.class, () -> sut.store(new ByteArrayInputStream(bytes), bytes.length,
                "application/octet-stream", "big.bin", "conv-1", "t", "user-1", "res-1", QuotaMode.LARGE_PER_USER));

        verify(tombstones).updateOne(any(Bson.class), anyList(), any(UpdateOptions.class));
        verify(tombstones).deleteOne(any(Bson.class));
        verify(backend, never()).put(anyString(), any(InputStream.class), anyLong(), anyLong());
    }

    @Test
    @DisplayName("a large upload whose conversion fails marks its bytes for retirement before it removes its file record")
    @SuppressWarnings("unchecked")
    void store_streamedLarge_conversionFails_marksRetirementBeforeRemovingTheRecord() throws Exception {
        setLong("maxSizeBytes", 5L);
        MongoCollection<Document> reservations = mock(MongoCollection.class);
        FindIterable<Document> live = mock(FindIterable.class);
        when(live.first()).thenReturn(new Document("_id", "res-1").append("ownerKey", "conv-1").append("bytes", 100L).append("count", 1)
                .append("expiresAt", new Date(System.currentTimeMillis() + 60_000L)));
        FindIterable<Document> gone = mock(FindIterable.class);
        when(gone.first()).thenReturn(null);
        // the cover check and the recheck after the marker find it, the conversion does
        // not
        when(reservations.find(any(Bson.class))).thenReturn(live, live, gone);
        setField("reservationsCollection", reservations);
        MongoCollection<Document> tombstones = mock(MongoCollection.class);
        FindIterable<Document> intent = mock(FindIterable.class);
        when(intent.first()).thenReturn(new Document("_id", "s3/key"));
        when(tombstones.find(any(Bson.class))).thenReturn(intent);
        setField("tombstonesCollection", tombstones);
        BlobBackend backend = mock(BlobBackend.class);
        when(backend.name()).thenReturn("s3");
        BlobBackendSelector selector = mock(BlobBackendSelector.class);
        when(selector.forWrites()).thenReturn(backend);
        when(selector.forLocator(any())).thenReturn(backend);
        sut.blobBackends = selector;
        ObjectId id = new ObjectId();
        when(gridFSBucket.uploadFromStream(anyString(), any(ByteArrayInputStream.class), any(GridFSUploadOptions.class))).thenReturn(id);
        byte[] bytes = new byte[100];

        assertThrows(AttachmentQuotaExceededException.class, () -> sut.store(new ByteArrayInputStream(bytes), bytes.length,
                "application/octet-stream", "big.bin", "conv-1", "t", "user-1", "res-1", QuotaMode.LARGE_PER_USER));

        // the intent, then its promotion to a retirement mark, then the record goes
        ArgumentCaptor<List<Bson>> updates = ArgumentCaptor.forClass(List.class);
        InOrder order = inOrder(tombstones, filesCollection);
        order.verify(tombstones).updateOne(any(Bson.class), updates.capture(), any(UpdateOptions.class));
        order.verify(tombstones).updateOne(any(Bson.class), updates.capture(), any(UpdateOptions.class));
        order.verify(filesCollection).deleteOne(any(Bson.class));
        assertFalse(updates.getAllValues().get(0).toString().contains(GridFsAttachmentStore.KIND_RETIREMENT));
        assertTrue(updates.getAllValues().get(1).toString().contains(GridFsAttachmentStore.KIND_RETIREMENT));
    }

    @Test
    @DisplayName("a failed large upload keeps its file record when its bytes cannot be marked for retirement")
    @SuppressWarnings("unchecked")
    void store_streamedLarge_retirementMarkFails_keepsTheRecord() throws Exception {
        setLong("maxSizeBytes", 5L);
        MongoCollection<Document> reservations = mock(MongoCollection.class);
        FindIterable<Document> live = mock(FindIterable.class);
        when(live.first()).thenReturn(new Document("_id", "res-1").append("ownerKey", "conv-1").append("bytes", 100L).append("count", 1)
                .append("expiresAt", new Date(System.currentTimeMillis() + 60_000L)));
        FindIterable<Document> gone = mock(FindIterable.class);
        when(gone.first()).thenReturn(null);
        when(reservations.find(any(Bson.class))).thenReturn(live, live, gone);
        setField("reservationsCollection", reservations);
        MongoCollection<Document> tombstones = mock(MongoCollection.class);
        FindIterable<Document> intent = mock(FindIterable.class);
        when(intent.first()).thenReturn(new Document("_id", "s3/key"));
        when(tombstones.find(any(Bson.class))).thenReturn(intent);
        // the intent is written, the promotion and the make-due after it are not
        when(tombstones.updateOne(any(Bson.class), anyList(), any(UpdateOptions.class))).thenReturn(null)
                .thenThrow(new IllegalStateException("down"));
        setField("tombstonesCollection", tombstones);
        BlobBackend backend = mock(BlobBackend.class);
        when(backend.name()).thenReturn("s3");
        BlobBackendSelector selector = mock(BlobBackendSelector.class);
        when(selector.forWrites()).thenReturn(backend);
        when(selector.forLocator(any())).thenReturn(backend);
        sut.blobBackends = selector;
        when(gridFSBucket.uploadFromStream(anyString(), any(ByteArrayInputStream.class), any(GridFSUploadOptions.class)))
                .thenReturn(new ObjectId());
        byte[] bytes = new byte[100];

        assertThrows(AttachmentQuotaExceededException.class, () -> sut.store(new ByteArrayInputStream(bytes), bytes.length,
                "application/octet-stream", "big.bin", "conv-1", "t", "user-1", "res-1", QuotaMode.LARGE_PER_USER));

        verify(filesCollection, never()).deleteOne(any(Bson.class));
        verify(backend, never()).delete(anyString());
    }

    @Test
    @DisplayName("an erasure that lost its lock's lease part way scans again, and gives up rather than miss a reservation")
    @SuppressWarnings("unchecked")
    void deleteByConversation_lostLease_scansAgain_thenGivesUp() throws Exception {
        MongoCollection<Document> locks = mock(MongoCollection.class);
        FindIterable<Document> lost = mock(FindIterable.class);
        when(lost.first()).thenReturn(null);
        when(locks.find(any(Bson.class))).thenReturn(lost);
        setField("locksCollection", locks);
        MongoCollection<Document> reservations = mock(MongoCollection.class);
        setField("reservationsCollection", reservations);
        ObjectId id = new ObjectId();
        GridFSFile file = mock(GridFSFile.class);
        when(file.getObjectId()).thenReturn(id);
        whenFindIterate(file);

        assertThrows(IllegalStateException.class, () -> sut.deleteByConversation("conv-1"));

        verify(reservations, times(GridFsAttachmentStore.ERASURE_SCAN_ATTEMPTS)).deleteMany(any(Bson.class));
        verify(locks, times(GridFsAttachmentStore.ERASURE_SCAN_ATTEMPTS)).deleteOne(any(Bson.class));
        verifyDocumentNotDeleted(id);
    }

    @Test
    void deleteByConversation_noFiles_returnsZero() {
        whenFindIterate();
        assertEquals(0, sut.deleteByConversation("conv-empty"));
    }

    // ─── listByConversation() ───────────────────────────────────

    @Test
    void listByConversation_returnsAttachmentsWithUuidRef() {
        ObjectId id1 = new ObjectId();
        GridFSFile f1 = mock(GridFSFile.class);
        when(f1.getObjectId()).thenReturn(id1);
        when(f1.getFilename()).thenReturn("image.png");
        when(f1.getLength()).thenReturn(1024L);
        when(f1.getMetadata()).thenReturn(new Document()
                .append("mimeType", "image/png").append("storageRef", "uuid-1")
                .append("conversationId", "conv-1"));
        whenFindIterate(f1);

        List<Attachment> results = sut.listByConversation("conv-1");
        assertEquals(1, results.size());
        assertEquals("uuid-1", results.getFirst().storageRef());
        assertEquals("image.png", results.getFirst().filename());
        assertEquals("image/png", results.getFirst().mimeType());
        assertEquals(1024L, results.getFirst().sizeBytes());
        assertEquals("conv-1", results.getFirst().conversationId());
    }

    @Test
    void listByConversation_nullMetadata_usesDefaultsAndObjectIdRef() {
        ObjectId id1 = new ObjectId();
        GridFSFile f1 = mock(GridFSFile.class);
        when(f1.getObjectId()).thenReturn(id1);
        when(f1.getFilename()).thenReturn("unknown.bin");
        when(f1.getLength()).thenReturn(512L);
        when(f1.getMetadata()).thenReturn(null);
        whenFindIterate(f1);

        List<Attachment> results = sut.listByConversation("conv-1");
        assertEquals(1, results.size());
        assertEquals("application/octet-stream", results.getFirst().mimeType());
        assertEquals(id1.toHexString(), results.getFirst().storageRef());
    }

    @Test
    void listByConversation_emptyResults() {
        whenFindIterate();
        assertTrue(sut.listByConversation("conv-empty").isEmpty());
    }

    @Test
    void listAccessible_returnsOwnerFromMetadata() {
        // A blob owned by another conversation but granted to the requester: the
        // OR filter returns it, and its owner (not the requester) is reported.
        GridFSFile f = mock(GridFSFile.class);
        when(f.getObjectId()).thenReturn(new ObjectId());
        when(f.getFilename()).thenReturn("shared.pdf");
        when(f.getLength()).thenReturn(10L);
        when(f.getMetadata()).thenReturn(new Document()
                .append("mimeType", "application/pdf").append("storageRef", "uuid-g")
                .append("conversationId", "owner-conv"));
        whenFindIterate(f);

        List<Attachment> results = sut.listAccessible("member-conv");
        assertEquals(1, results.size());
        assertEquals("uuid-g", results.getFirst().storageRef());
        assertEquals("owner-conv", results.getFirst().conversationId());
    }

    // ==================== indexes (M-P7) ====================

    /** A collection whose {@code withTimeout} views are the collection itself. */
    @SuppressWarnings("unchecked")
    private static MongoCollection<Document> filesWithTimeoutViews() {
        MongoCollection<Document> files = mock(MongoCollection.class);
        when(files.withTimeout(anyLong(), any(TimeUnit.class))).thenReturn(files);
        return files;
    }

    private static final long NOW = 1_000_000_000L;

    private static void ensureIndexesWithin(MongoCollection<Document> files, long budgetMillis, LongSupplier clock) {
        GridFsAttachmentStore.ensureIndexes(files, NOW + TimeUnit.MILLISECONDS.toNanos(budgetMillis), clock);
    }

    @Test
    void ensureIndexes_indexesEveryMetadataFieldAQueryFiltersOn() {
        MongoCollection<Document> files = filesWithTimeoutViews();

        ensureIndexesWithin(files, 10_000, () -> NOW);

        verify(files).createIndex(Indexes.ascending("metadata.storageRef"));
        verify(files).createIndex(Indexes.ascending("metadata.conversationId"));
        verify(files).createIndex(Indexes.ascending("metadata.grants"));
        verify(files).createIndex(Indexes.ascending("metadata.userId"));
    }

    @Test
    void ensureIndexes_everyIndexBuildRunsOnATimeBoundedView() {
        @SuppressWarnings("unchecked")
        MongoCollection<Document> bounded = mock(MongoCollection.class);
        when(filesCollection.withTimeout(anyLong(), eq(TimeUnit.MILLISECONDS))).thenReturn(bounded);

        sut.ensureIndexes();

        verify(bounded).createIndex(Indexes.ascending("metadata.storageRef"));
        verify(filesCollection, never()).createIndex(any(Bson.class));
        ArgumentCaptor<Long> budget = ArgumentCaptor.forClass(Long.class);
        verify(filesCollection, times(4)).withTimeout(budget.capture(), eq(TimeUnit.MILLISECONDS));
        assertTrue(
                budget.getAllValues().stream().allMatch(ms -> ms > 0 && ms <= TimeUnit.SECONDS.toMillis(GridFsAttachmentStore.INDEX_TIMEOUT_SECONDS)),
                "every call must get at most the pass budget: " + budget.getAllValues());
    }

    @Test
    void ensureIndexes_eachCallGetsWhatIsLeftOfOneSharedBudget() {
        MongoCollection<Document> files = filesWithTimeoutViews();
        // Each createIndex takes 4s of the 10s budget.
        long[] clock = {NOW};
        when(files.createIndex(any(Bson.class))).thenAnswer(invocation -> {
            clock[0] += TimeUnit.SECONDS.toNanos(4);
            return "ok";
        });

        ensureIndexesWithin(files, 10_000, () -> clock[0]);

        InOrder order = inOrder(files);
        order.verify(files).withTimeout(10_000L, TimeUnit.MILLISECONDS);
        order.verify(files).withTimeout(6_000L, TimeUnit.MILLISECONDS);
        order.verify(files).withTimeout(2_000L, TimeUnit.MILLISECONDS);
    }

    @Test
    void ensureIndexes_aSpentBudgetSkipsTheRemainingIndexes() {
        MongoCollection<Document> files = filesWithTimeoutViews();
        long[] clock = {NOW};
        when(files.createIndex(any(Bson.class))).thenAnswer(invocation -> {
            clock[0] += TimeUnit.SECONDS.toNanos(11);
            return "ok";
        });

        ensureIndexesWithin(files, 10_000, () -> clock[0]);

        // The whole pass is bounded, not each call: nothing starts after the deadline.
        verify(files, times(1)).createIndex(any(Bson.class));
    }

    @Test
    void ensureIndexes_aTimeoutEndsThePassInsteadOfWaitingOnceMorePerIndex() {
        MongoCollection<Document> files = filesWithTimeoutViews();
        when(files.createIndex(any(Bson.class))).thenThrow(new MongoOperationTimeoutException("server selection timed out"));

        assertDoesNotThrow(() -> ensureIndexesWithin(files, 10_000, () -> NOW));

        verify(files, times(1)).createIndex(any(Bson.class));
    }

    @Test
    void ensureIndexes_aRefusedIndexDoesNotStopStartupOrTheOtherIndexes() {
        MongoCollection<Document> files = filesWithTimeoutViews();
        when(files.createIndex(Indexes.ascending("metadata.storageRef"))).thenThrow(new IllegalStateException("not authorized"));

        assertDoesNotThrow(() -> ensureIndexesWithin(files, 10_000, () -> NOW));

        verify(files).createIndex(Indexes.ascending("metadata.grants"));
    }

    // ─── tombstone sweep: claims, retirement marks, the upload fence ───

    /**
     * A tombstone as the claim returns it: the document after this sweep's claim.
     */
    private static Document claimedMarker(String kind, Date claimedUntil) {
        Document marker = new Document("_id", "s3/key-1").append("backend", "s3").append("key", "key-1");
        marker.append("claimedUntil", claimedUntil);
        if (kind != null) {
            marker.append("kind", kind);
        }
        return marker;
    }

    @SuppressWarnings("unchecked")
    private MongoCollection<Document> sweepWith(Document claimed, GridFSFile referencedBy, BlobBackend backend) throws Exception {
        MongoCollection<Document> tombstones = mock(MongoCollection.class);
        when(tombstones.findOneAndUpdate(any(Bson.class), anyList(), any(FindOneAndUpdateOptions.class))).thenReturn(claimed, (Document) null);
        when(tombstones.deleteOne(any(Bson.class))).thenReturn(DeleteResult.acknowledged(1));
        setField("tombstonesCollection", tombstones);
        GridFSFindIterable it = mock(GridFSFindIterable.class);
        when(it.first()).thenReturn(referencedBy);
        when(gridFSBucket.find(any(Bson.class))).thenReturn(it);
        BlobBackendSelector selector = mock(BlobBackendSelector.class);
        when(selector.forLocator(any())).thenReturn(backend);
        sut.blobBackends = selector;
        return tombstones;
    }

    @Test
    @DisplayName("a sweep whose delete failed past its claim releases only the claim it took")
    void sweepTombstones_failedDelete_matchesItsOwnClaim() throws Exception {
        Date mine = new Date(1_000_000L);
        BlobBackend backend = mock(BlobBackend.class);
        doThrow(new IOException("backend down")).when(backend).delete("key-1");
        MongoCollection<Document> tombstones = sweepWith(claimedMarker(null, mine), null, backend);

        assertEquals(0, sut.sweepTombstones(5));

        ArgumentCaptor<Bson> filter = ArgumentCaptor.forClass(Bson.class);
        ArgumentCaptor<FindOneAndUpdateOptions> options = ArgumentCaptor.forClass(FindOneAndUpdateOptions.class);
        // the fixture hands out one marker, then none: two claim queries
        verify(tombstones, times(2)).findOneAndUpdate(any(Bson.class), anyList(), options.capture());
        for (FindOneAndUpdateOptions each : options.getAllValues()) {
            assertEquals(ReturnDocument.AFTER, each.getReturnDocument(), "the claim read back is the one just taken");
        }
        verify(tombstones).updateOne(filter.capture(), anyList());
        assertMatchesClaim(filter.getValue(), mine);
        verify(tombstones, never()).deleteOne(any(Bson.class));
    }

    @Test
    @DisplayName("a sweep deferring a retirement mark matches its own claim")
    void sweepTombstones_retirementDefer_matchesItsOwnClaim() throws Exception {
        Date mine = new Date(1_000_000L);
        MongoCollection<Document> tombstones = sweepWith(claimedMarker("retirement", mine),
                mockFile(new ObjectId(), "conv-1", "application/pdf", List.of(), "root-1"), mock(BlobBackend.class));

        assertEquals(0, sut.sweepTombstones(5));

        ArgumentCaptor<Bson> filter = ArgumentCaptor.forClass(Bson.class);
        verify(tombstones).updateOne(filter.capture(), anyList());
        assertMatchesClaim(filter.getValue(), mine);
    }

    /** The filter names this sweep's marker and the claim value it took. */
    private static void assertMatchesClaim(Bson filter, Date claim) {
        BsonDocument doc = filter.toBsonDocument();
        String json = doc.toJson(JsonWriterSettings.builder().outputMode(JsonMode.EXTENDED).build());
        assertTrue(json.contains("claimedUntil"), json);
        assertTrue(json.contains(Long.toString(claim.getTime())), "the filter carries the claim value: " + json);
        assertTrue(json.contains("s3/key-1"), "the filter carries the marker's identity: " + json);
    }

    @Test
    @DisplayName("a sweep counts only the tombstones it actually removed")
    void sweepTombstones_countsOnlyWhatItDeleted() throws Exception {
        MongoCollection<Document> tombstones = sweepWith(claimedMarker(null, new Date(1_000_000L)),
                mockFile(new ObjectId(), "conv-1", "application/pdf", List.of(), "root-1"), mock(BlobBackend.class));
        when(tombstones.deleteOne(any(Bson.class))).thenReturn(DeleteResult.acknowledged(0));

        assertEquals(0, sut.sweepTombstones(5), "a promoted intent or a marker already gone is not cleared by this sweep");
    }

    @Test
    @DisplayName("an intent whose file exists is removed unless a deleter has made it a retirement mark since")
    void sweepTombstones_referencedIntent_leavesARetirementMark() throws Exception {
        MongoCollection<Document> tombstones = sweepWith(claimedMarker(null, new Date(1_000_000L)),
                mockFile(new ObjectId(), "conv-1", "application/pdf", List.of(), "root-1"), mock(BlobBackend.class));

        assertEquals(1, sut.sweepTombstones(5));

        ArgumentCaptor<Bson> filter = ArgumentCaptor.forClass(Bson.class);
        verify(tombstones).deleteOne(filter.capture());
        String json = filter.getValue().toBsonDocument().toJson();
        assertTrue(json.contains("$ne") && json.contains("retirement"), json);
    }

    @Test
    @DisplayName("a bucket-recorded upload clears only its intent, not a retirement mark")
    void removeIntent_excludesRetirementMarks() throws Exception {
        @SuppressWarnings("unchecked")
        MongoCollection<Document> tombstones = mock(MongoCollection.class);
        setField("tombstonesCollection", tombstones);
        var method = GridFsAttachmentStore.class.getDeclaredMethod("removeIntent", BlobLocator.class);
        method.setAccessible(true);

        method.invoke(sut, new BlobLocator("s3", "key-1"));

        ArgumentCaptor<Bson> filter = ArgumentCaptor.forClass(Bson.class);
        verify(tombstones).deleteOne(filter.capture());
        String json = filter.getValue().toBsonDocument().toJson();
        assertTrue(json.contains("s3/key-1") && json.contains("$ne") && json.contains("retirement"), json);
    }

    @Test
    @DisplayName("an upload whose intent a sweep took is refused its next chunk")
    void fencedInputStream_refusesBytesOnceTheIntentIsGone() throws Exception {
        boolean[] live = {true};
        var fenced = new GridFsAttachmentStore.FencedInputStream(new ByteArrayInputStream(new byte[100]), 10, TimeUnit.HOURS.toNanos(1),
                () -> live[0]);
        byte[] buffer = new byte[10];

        assertEquals(10, fenced.read(buffer), "live: the chunk passes");
        live[0] = false;
        assertThrows(IOException.class, () -> assertEquals(10, fenced.read(buffer)),
                "the writer stalled past the sweep: its next bytes are refused");
    }

    @Test
    @DisplayName("the fence checks only once per interval, not on every read")
    void fencedInputStream_checksOncePerInterval() throws Exception {
        int[] checks = {0};
        var fenced = new GridFsAttachmentStore.FencedInputStream(new ByteArrayInputStream(new byte[100]), 50, TimeUnit.HOURS.toNanos(1), () -> {
            checks[0]++;
            return true;
        });
        byte[] buffer = new byte[10];
        for (int i = 0; i < 10; i++) {
            assertEquals(buffer.length, fenced.read(buffer));
        }

        assertEquals(2, checks[0]);
    }

    @Test
    @DisplayName("a move whose locks lapsed before its writes is refused: neither the lineage nor the root is rewritten")
    @SuppressWarnings("unchecked")
    void moveOwner_refusesToWriteOnceItsLeaseIsLost() throws Exception {
        MongoCollection<Document> locks = mock(MongoCollection.class);
        FindIterable<Document> lost = mock(FindIterable.class);
        // The lock document now carries another writer's token (or none at all).
        when(lost.first()).thenReturn(null);
        when(locks.find(any(Bson.class))).thenReturn(lost);
        setField("locksCollection", locks);

        GridFSFile root = mock(GridFSFile.class);
        when(root.getObjectId()).thenReturn(new ObjectId());
        when(root.getLength()).thenReturn(10L);
        when(root.getMetadata()).thenReturn(new Document("storageRef", "doc-1").append("librarySlug", "handbook"));
        GridFSFindIterable it = mock(GridFSFindIterable.class);
        // the lookup, the re-read under the locks, then no slug taken
        when(it.first()).thenReturn(root, root, (GridFSFile) null);
        MongoCursor<GridFSFile> none = mock(MongoCursor.class);
        when(none.hasNext()).thenReturn(false);
        doReturn(none).when(it).iterator();
        when(gridFSBucket.find(any(Bson.class))).thenReturn(it);

        var newOwner = new IAttachmentStore.OwnerRef(OwnerScope.TEAM, "team:sales", "alice");
        AttachmentStoreException refused = assertThrows(AttachmentStoreException.class, () -> sut.moveOwner("doc-1", "team:engineering", newOwner));

        assertTrue(refused.getMessage().contains("retry"), refused.getMessage());
        verify(filesCollection, never()).updateMany(any(Bson.class), any(Bson.class));
        verify(filesCollection, never()).updateOne(any(Bson.class), any(Bson.class));
    }

    @Test
    @DisplayName("a purge that lost its lock's lease deletes nothing")
    @SuppressWarnings("unchecked")
    void orphanPurge_lostLease_deletesNothing() throws Exception {
        MongoCollection<Document> locks = mock(MongoCollection.class);
        FindIterable<Document> lost = mock(FindIterable.class);
        when(locks.find(any(Bson.class))).thenReturn(lost);
        setField("locksCollection", locks);
        ObjectId id = new ObjectId();
        GridFSFile file = mock(GridFSFile.class);
        when(file.getObjectId()).thenReturn(id);
        when(file.getMetadata()).thenReturn(new Document("storageRef", "uuid-1").append("ownerKey", "team-key"));
        whenFindIterate(file);
        GridFSFindIterable listed = gridFSBucket.find(Filters.empty());
        // the re-read under the lock
        when(listed.first()).thenReturn(file);

        assertThrows(RuntimeException.class, () -> sut.deleteLibraryDocumentSavedBy("team-key", "uuid-1", Instant.now()));

        verifyDocumentNotDeleted(id);
    }

    @Test
    @DisplayName("a withdrawal leaves the grants of a document that moved to a kept team since it was listed")
    void revokeTeamGrants_movedMeanwhile_keepsTheRows() {
        GridFSFile file = mock(GridFSFile.class);
        when(file.getObjectId()).thenReturn(new ObjectId());
        when(file.getMetadata()).thenReturn(new Document("storageRef", "uuid-1"));
        whenFindIterate(file);
        when(filesCollection.updateOne(any(Bson.class), any(Bson.class))).thenReturn(UpdateResult.acknowledged(0, 0L, null));

        assertEquals(0, sut.revokeTeamGrants("conv-1", List.of("kept")));

        verify(grantsCollection, never()).deleteOne(any(Bson.class));
    }
}
