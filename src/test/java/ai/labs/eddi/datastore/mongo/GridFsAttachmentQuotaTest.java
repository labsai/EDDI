/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.mongo;

import ai.labs.eddi.engine.attachments.AttachmentLockOrder.Lock;
import ai.labs.eddi.engine.attachments.AttachmentLockOrder.Scope;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentQuotaExceededException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentStoreException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.attachments.OwnerScope;
import com.mongodb.ErrorCategory;
import com.mongodb.MongoClientSettings;
import com.mongodb.MongoWriteException;
import com.mongodb.ServerAddress;
import com.mongodb.WriteError;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.gridfs.GridFSBucket;
import com.mongodb.client.gridfs.GridFSFindIterable;
import com.mongodb.client.gridfs.model.GridFSFile;
import com.mongodb.client.gridfs.model.GridFSUploadOptions;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.result.DeleteResult;
import org.bson.BsonDocument;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.objenesis.ObjenesisStd;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.Date;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The GridFS store's quotas: checked under a lock per scope (so concurrent
 * uploads cannot both pass), released on every path, and optionally per user.
 */
class GridFsAttachmentQuotaTest {

    private static final OwnerRef OWNER = new OwnerRef(OwnerScope.CONVERSATION, "conv-1", "u1");

    private GridFSBucket gridFSBucket;
    private MongoCollection<Document> locks;
    private MongoCollection<Document> files;
    private GridFsAttachmentStore sut;
    /**
     * What every lock holder check finds: the holder's document, or none once its
     * lease was lost.
     */
    private Document lockHolder = new Document("owner", "held");

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        gridFSBucket = mock(GridFSBucket.class);
        locks = mock(MongoCollection.class);
        sut = new ObjenesisStd().newInstance(GridFsAttachmentStore.class);
        set("gridFSBucket", gridFSBucket);
        set("primaryReadBucket", gridFSBucket);
        files = mock(MongoCollection.class);
        when(files.deleteOne(any(Bson.class))).thenReturn(DeleteResult.acknowledged(1));
        set("filesCollection", files);
        set("chunksCollection", mock(MongoCollection.class));
        set("locksCollection", locks);
        FindIterable<Document> holder = mock(FindIterable.class);
        when(holder.first()).thenAnswer(invocation -> lockHolder);
        when(locks.find(any(Bson.class))).thenReturn(holder);
        // No reservations: usage is the files alone.
        set("reservationsCollection", mock(MongoCollection.class, RETURNS_DEEP_STUBS));
        set("maxSizeBytes", 1_000_000L);
        set("maxPerConversation", 0L);
        set("maxTotalBytesPerConversation", 0L);
        set("maxPerUser", 0L);
        set("maxTotalBytesPerUser", 0L);
        when(gridFSBucket.uploadFromStream(anyString(), any(InputStream.class), any(GridFSUploadOptions.class)))
                .thenReturn(new ObjectId());
    }

    private void set(String field, Object value) throws Exception {
        Field f = GridFsAttachmentStore.class.getDeclaredField(field);
        f.setAccessible(true);
        f.set(sut, value);
    }

    /**
     * gridFSBucket.find(any) iterates {@code count} files of {@code length} bytes
     * each.
     */
    @SuppressWarnings("unchecked")
    private void givenExistingFiles(int count, long length) {
        GridFSFindIterable iterable = mock(GridFSFindIterable.class);
        MongoCursor<GridFSFile> cursor = mock(MongoCursor.class);
        when(gridFSBucket.find(any(Bson.class))).thenReturn(iterable);
        doReturn(cursor).when(iterable).iterator();
        var hasNext = when(cursor.hasNext());
        for (int i = 0; i < count; i++) {
            hasNext = hasNext.thenReturn(true);
        }
        hasNext.thenReturn(false);
        GridFSFile file = mock(GridFSFile.class);
        when(file.getLength()).thenReturn(length);
        when(cursor.next()).thenReturn(file);
    }

    private static MongoWriteException duplicateKey() {
        return new MongoWriteException(new WriteError(11000, "E11000 duplicate key", new BsonDocument()),
                new ServerAddress());
    }

    @Test
    void conversationQuota_checksAndUploadsUnderTheLock_thenReleasesIt() throws Exception {
        set("maxPerConversation", 5L);
        givenExistingFiles(1, 10);

        sut.store("hello".getBytes(), "text/plain", "a.txt", "conv-1", null, "u1");

        InOrder order = inOrder(locks, gridFSBucket);
        order.verify(locks).insertOne(any(Document.class));
        order.verify(gridFSBucket).find(any(Bson.class));
        order.verify(gridFSBucket).uploadFromStream(anyString(), any(InputStream.class), any(GridFSUploadOptions.class));
        order.verify(locks).deleteOne(any(Bson.class));
    }

    @Test
    @DisplayName("usage is counted on the primary: a lagging secondary undercounted the uploads already admitted")
    void usageIsReadFromThePrimary() throws Exception {
        GridFSBucket nearest = mock(GridFSBucket.class);
        set("gridFSBucket", nearest);
        set("maxPerConversation", 1L);
        givenExistingFiles(1, 10); // on the primary-read bucket

        assertThrows(AttachmentQuotaExceededException.class,
                () -> sut.store("hello".getBytes(), "text/plain", "a.txt", "conv-1", null, null));
        verify(nearest, never()).find(any(Bson.class));
        verify(nearest, never()).uploadFromStream(anyString(), any(InputStream.class), any(GridFSUploadOptions.class));
    }

    @Test
    void overQuota_isRefused_andTheLockIsStillReleased() throws Exception {
        set("maxPerConversation", 1L);
        givenExistingFiles(1, 10);

        var refused = assertThrows(AttachmentQuotaExceededException.class,
                () -> sut.store("hello".getBytes(), "text/plain", "a.txt", "conv-1", null, null));

        assertEquals(AttachmentQuotaExceededException.SCOPE_CONVERSATION, refused.getScope());
        verify(gridFSBucket, never()).uploadFromStream(anyString(), any(InputStream.class), any(GridFSUploadOptions.class));
        verify(locks).deleteOne(any(Bson.class));
    }

    @Test
    void aHeldLock_isWaitedFor_notSkipped() throws Exception {
        // Another upload holds the conversation lock for the first attempt; this one
        // must wait, not check the quota without it.
        set("maxPerConversation", 5L);
        givenExistingFiles(0, 0);
        doThrow(duplicateKey()).doReturn(null).when(locks).insertOne(any(Document.class));

        sut.store("hello".getBytes(), "text/plain", "a.txt", "conv-1", null, null);

        verify(locks, times(2)).insertOne(any(Document.class));
        verify(gridFSBucket).uploadFromStream(anyString(), any(InputStream.class), any(GridFSUploadOptions.class));
    }

    @Test
    void anExpiredLock_isTakenOver() throws Exception {
        set("maxPerConversation", 5L);
        givenExistingFiles(0, 0);
        doThrow(duplicateKey()).when(locks).insertOne(any(Document.class));
        when(locks.findOneAndUpdate(any(Bson.class), any(Bson.class))).thenReturn(new Document("_id", "x"));

        sut.store("hello".getBytes(), "text/plain", "a.txt", "conv-1", null, null);

        verify(gridFSBucket).uploadFromStream(anyString(), any(InputStream.class), any(GridFSUploadOptions.class));
    }

    private static BsonDocument bson(Bson filter) {
        return filter.toBsonDocument(Document.class, MongoClientSettings.getDefaultCodecRegistry());
    }

    @Test
    void theTakeoverFilter_matchesOnlyALeaseThatHasRunOut() throws Exception {
        set("maxPerConversation", 5L);
        givenExistingFiles(0, 0);
        doThrow(duplicateKey()).when(locks).insertOne(any(Document.class));
        when(locks.findOneAndUpdate(any(Bson.class), any(Bson.class))).thenReturn(new Document("_id", "x"));
        long before = System.currentTimeMillis();

        sut.store("hello".getBytes(), "text/plain", "a.txt", "conv-1", null, null);

        ArgumentCaptor<Bson> filter = ArgumentCaptor.forClass(Bson.class);
        verify(locks).findOneAndUpdate(filter.capture(), any(Bson.class));
        String rendered = bson(filter.getValue()).toJson();
        assertTrue(rendered.contains("conversation:conv-1"), rendered);
        assertTrue(rendered.contains("$lt") && rendered.contains("expiresAt"), rendered);
        long bound = bson(filter.getValue()).getArray("$and").stream().map(v -> v.asDocument()).filter(d -> d.containsKey("expiresAt"))
                .findFirst().orElseThrow().getDocument("expiresAt").getDateTime("$lt").getValue();
        assertTrue(bound >= before, "a lease is expired only relative to now, not to the epoch: " + bound);
    }

    @Test
    void theRelease_deletesOnlyTheLeaseThisHolderOwns() throws Exception {
        set("maxPerConversation", 5L);
        givenExistingFiles(0, 0);

        sut.store("hello".getBytes(), "text/plain", "a.txt", "conv-1", null, null);

        ArgumentCaptor<Document> inserted = ArgumentCaptor.forClass(Document.class);
        verify(locks).insertOne(inserted.capture());
        ArgumentCaptor<Bson> released = ArgumentCaptor.forClass(Bson.class);
        verify(locks).deleteOne(released.capture());
        String rendered = bson(released.getValue()).toJson();
        assertTrue(rendered.contains(inserted.getValue().getString("owner")), "the filter must name the holder token: " + rendered);
    }

    @Test
    void aFailingLockStore_failsTheUpload() throws Exception {
        WriteError notADuplicate = new WriteError(2, "bad", new BsonDocument());
        assertTrue(notADuplicate.getCategory() != ErrorCategory.DUPLICATE_KEY);
        when(locks.insertOne(any(Document.class))).thenThrow(new MongoWriteException(notADuplicate, new ServerAddress()));
        set("maxPerConversation", 5L);

        assertThrows(AttachmentStoreException.class,
                () -> sut.store("hello".getBytes(), "text/plain", "a.txt", "conv-1", null, null));
        verify(gridFSBucket, never()).uploadFromStream(anyString(), any(InputStream.class), any(GridFSUploadOptions.class));
    }

    @Test
    void userQuota_countsTheUsersBlobs_andRefusesWithUserScope() throws Exception {
        set("maxTotalBytesPerUser", 100L);
        givenExistingFiles(2, 50);

        var refused = assertThrows(AttachmentQuotaExceededException.class,
                () -> sut.store("hello".getBytes(), "text/plain", "a.txt", "conv-2", null, "u1"));

        assertEquals(AttachmentQuotaExceededException.SCOPE_USER, refused.getScope());
        ArgumentCaptor<Document> lock = ArgumentCaptor.forClass(Document.class);
        verify(locks).insertOne(lock.capture());
        assertEquals("user:u1", lock.getValue().getString("_id"));
    }

    @Test
    void userQuota_doesNotApplyWithoutAUser() throws Exception {
        set("maxPerUser", 1L);
        givenExistingFiles(5, 1);

        sut.store("hello".getBytes(), "text/plain", "a.txt", "conv-2", null, null);

        verify(locks, never()).insertOne(any(Document.class));
    }

    @Test
    void theOwnerIsRecordedOnTheBlob() throws Exception {
        sut.store("hello".getBytes(), "text/plain", "a.txt", "conv-2", null, "u1");

        ArgumentCaptor<GridFSUploadOptions> options = ArgumentCaptor.forClass(GridFSUploadOptions.class);
        verify(gridFSBucket).uploadFromStream(anyString(), any(InputStream.class), options.capture());
        assertEquals("u1", options.getValue().getMetadata().getString("userId"));
    }

    @Test
    @DisplayName("an upload that lost its lock's lease before its blob was visible takes the blob back")
    void store_lostLease_deletesItsUpload() throws Exception {
        set("maxPerConversation", 5L);
        givenExistingFiles(0, 0);
        ObjectId uploaded = new ObjectId();
        when(gridFSBucket.uploadFromStream(anyString(), any(InputStream.class), any(GridFSUploadOptions.class))).thenReturn(uploaded);
        lockHolder = null;

        assertThrows(AttachmentStoreException.class, () -> sut.store("hello".getBytes(), "text/plain", "a.txt", "conv-1", null, null));

        InOrder order = inOrder(gridFSBucket, files);
        order.verify(gridFSBucket).uploadFromStream(anyString(), any(InputStream.class), any(GridFSUploadOptions.class));
        order.verify(files).deleteOne(argThat((Bson filter) -> uploaded.equals(filter.toBsonDocument().get("_id").asObjectId().getValue())));
    }

    // ------------------------------------------------------------ reservations

    /**
     * A reservations collection whose writes succeed, returning the stored
     * reservation.
     */
    @SuppressWarnings("unchecked")
    private MongoCollection<Document> givenReservations() throws Exception {
        MongoCollection<Document> reservations = mock(MongoCollection.class);
        when(reservations.findOneAndUpdate(any(Bson.class), anyList(), any(FindOneAndUpdateOptions.class)))
                .thenReturn(new Document("expiresAt", new Date(System.currentTimeMillis() + 60_000)));
        when(reservations.deleteOne(any(Bson.class))).thenReturn(DeleteResult.acknowledged(1));
        set("reservationsCollection", reservations);
        return reservations;
    }

    /**
     * A reservations collection that holds one reservation for
     * {@code conv-1}/{@code u1}.
     */
    @SuppressWarnings("unchecked")
    private MongoCollection<Document> givenReservation(long bytes, int count) throws Exception {
        MongoCollection<Document> reservations = givenReservations();
        FindIterable<Document> found = mock(FindIterable.class);
        when(found.first()).thenReturn(new Document("_id", "r1").append("conversationId", "conv-1").append("userId", "u1")
                .append("bytes", bytes).append("count", count));
        when(reservations.find(any(Bson.class))).thenReturn(found);
        return reservations;
    }

    @Test
    @DisplayName("a reservation takes the conversation lock even with the quotas off: it orders the reservation against an erasure")
    void reserve_takesTheConversationLockWithTheQuotasOff() throws Exception {
        givenReservations();

        sut.reserve(OWNER, "conv-1", "u1", 10, 1, Duration.ofMinutes(5));

        ArgumentCaptor<Document> taken = ArgumentCaptor.forClass(Document.class);
        verify(locks).insertOne(taken.capture());
        assertEquals("conversation:conv-1", taken.getValue().getString("_id"));
    }

    @Test
    @DisplayName("a reservation is written and returned by one operation: no separate read can lose its id")
    void reserve_writesAndReadsInOneOperation() throws Exception {
        MongoCollection<Document> reservations = givenReservations();

        var reservation = sut.reserve(OWNER, "conv-1", "u1", 10, 1, Duration.ofMinutes(5));

        assertNotNull(reservation.expiresAt());
        ArgumentCaptor<FindOneAndUpdateOptions> options = ArgumentCaptor.forClass(FindOneAndUpdateOptions.class);
        verify(reservations).findOneAndUpdate(any(Bson.class), anyList(), options.capture());
        assertTrue(options.getValue().isUpsert());
        assertEquals(ReturnDocument.AFTER, options.getValue().getReturnDocument());
        verify(reservations, never()).find(any(Bson.class));
    }

    @Test
    @DisplayName("a reservation whose writer lost its lock's lease is taken back: another writer checked the quotas without it")
    void reserve_lostLease_deletesTheReservation() throws Exception {
        MongoCollection<Document> reservations = givenReservations();
        lockHolder = null;

        assertThrows(AttachmentStoreException.class, () -> sut.reserve(OWNER, "conv-1", "u1", 10, 1, Duration.ofMinutes(5)));

        InOrder order = inOrder(reservations);
        order.verify(reservations).findOneAndUpdate(any(Bson.class), anyList(), any(FindOneAndUpdateOptions.class));
        order.verify(reservations).deleteOne(any(Bson.class));
    }

    @Test
    @DisplayName("a reservation of no file cannot become a root: no file was admitted against the file limit")
    void convert_aReservationOfNoFileIsRefused() throws Exception {
        MongoCollection<Document> reservations = givenReservation(10, 0);
        givenBlob(5);

        var refused = assertThrows(AttachmentQuotaExceededException.class, () -> sut.convert("r1", "ref-1"));

        assertEquals(AttachmentQuotaExceededException.SCOPE_RESERVATION, refused.getScope());
        verify(reservations, never()).deleteOne(any(Bson.class));
    }

    @Test
    @DisplayName("a conversion deletes the reservation only while it is still live: one that expired meanwhile is refused")
    void convert_deletesTheReservationOnlyWhileLive() throws Exception {
        MongoCollection<Document> reservations = givenReservation(10, 1);
        givenBlob(5);

        sut.convert("r1", "ref-1");

        ArgumentCaptor<Bson> deleted = ArgumentCaptor.forClass(Bson.class);
        verify(reservations).deleteOne(deleted.capture());
        assertTrue(deleted.getValue().toBsonDocument().toJson().contains("$$NOW"), deleted.getValue().toBsonDocument().toJson());

        when(reservations.deleteOne(any(Bson.class))).thenReturn(DeleteResult.acknowledged(0));
        var refused = assertThrows(AttachmentQuotaExceededException.class, () -> sut.convert("r1", "ref-1"));
        assertEquals(AttachmentQuotaExceededException.SCOPE_RESERVATION, refused.getScope());
    }

    /** gridFSBucket.find(any).first() finds a root of {@code length} bytes. */
    private void givenBlob(long length) {
        GridFSFindIterable iterable = mock(GridFSFindIterable.class);
        GridFSFile blob = mock(GridFSFile.class);
        when(blob.getLength()).thenReturn(length);
        when(iterable.first()).thenReturn(blob);
        when(gridFSBucket.find(any(Bson.class))).thenReturn(iterable);
    }

    @Test
    void theLockKeysAreTheOnesEveryReleaseUses() {
        // An older node serializes on these exact keys; a changed spelling would let
        // it and this one admit the same quota twice.
        assertEquals("conversation:c1", GridFsAttachmentStore.lockKey(new Lock(Scope.CONVERSATION, "c1")));
        assertEquals("user:u1", GridFsAttachmentStore.lockKey(new Lock(Scope.USER, "u1")));
        assertEquals("source:r1", GridFsAttachmentStore.lockKey(new Lock(Scope.SOURCE, "r1")));
    }
}
