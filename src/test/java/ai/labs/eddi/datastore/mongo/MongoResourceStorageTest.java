/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.mongo;

import ai.labs.eddi.datastore.IResourceFilter;
import ai.labs.eddi.datastore.IResourceStorage;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import com.mongodb.MongoClientSettings;
import com.mongodb.MongoException;
import com.mongodb.MongoWriteException;
import com.mongodb.ReadPreference;
import com.mongodb.ServerAddress;
import com.mongodb.WriteError;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.ReplaceOptions;
import org.bson.BsonDocument;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import com.mongodb.client.result.DeleteResult;
import com.mongodb.client.result.UpdateResult;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SuppressWarnings("unchecked")
class MongoResourceStorageTest {

    private static final String COLLECTION_NAME = "testcollection";
    private static final String VALID_ID = "aabbccddeeff112233445566";

    private MongoCollection<Document> currentCollection;
    private MongoCollection<Document> historyCollection;
    private IDocumentBuilder documentBuilder;
    private MongoResourceStorage<String> storage;

    @BeforeEach
    void setUp() {
        MongoDatabase database = mock(MongoDatabase.class);
        currentCollection = mock(MongoCollection.class);
        historyCollection = mock(MongoCollection.class);
        documentBuilder = mock(IDocumentBuilder.class);

        when(database.getCollection(COLLECTION_NAME)).thenReturn(currentCollection);
        when(database.getCollection(COLLECTION_NAME + ".history")).thenReturn(historyCollection);

        storage = new MongoResourceStorage<>(database, COLLECTION_NAME, documentBuilder, String.class);
    }

    // ==================== newResource ====================

    @Test
    @DisplayName("newResource(content) — creates resource with version 1")
    void newResourceContent() throws Exception {
        when(documentBuilder.toString(any())).thenReturn("{\"data\":\"test\"}");

        IResourceStorage.IResource<String> resource = storage.newResource("test");
        assertNotNull(resource);
        assertEquals(1, resource.getVersion());
    }

    @Test
    @DisplayName("newResource(id, version, content) — creates resource with specified id/version")
    void newResourceIdVersion() throws Exception {
        when(documentBuilder.toString(any())).thenReturn("{\"data\":\"test\"}");

        IResourceStorage.IResource<String> resource = storage.newResource(VALID_ID, 5, "test");
        assertNotNull(resource);
        assertEquals(VALID_ID, resource.getId());
        assertEquals(5, resource.getVersion());
    }

    // ==================== createNew ====================

    @Test
    @DisplayName("createNew — before the org marker a taken id fails with the driver's error, and nothing asks whose it is")
    void createNewOnATakenIdBeforeTheMarker() throws Exception {
        when(documentBuilder.toString(any())).thenReturn("{\"data\":\"test\"}");
        var duplicate = new MongoWriteException(new WriteError(11000, "duplicate key", new BsonDocument()), new ServerAddress(), Set.of());
        when(currentCollection.insertOne(any(Document.class))).thenThrow(duplicate);
        IResourceStorage.IResource<String> resource = storage.newResource(VALID_ID, 1, "test");

        assertSame(duplicate, assertThrows(RuntimeException.class, () -> storage.createNew(resource)));
        verify(currentCollection, never()).withReadPreference(any());
        verify(currentCollection, never()).countDocuments(any(Bson.class));
    }

    // ==================== store ====================

    @Test
    @DisplayName("store — insertOne when resource has no id")
    void storeNewResource() throws Exception {
        when(documentBuilder.toString(any())).thenReturn("{\"data\":\"test\"}");
        IResourceStorage.IResource<String> resource = storage.newResource("test");

        storage.store(resource);
        verify(currentCollection).insertOne(any(Document.class));
    }

    @Test
    @DisplayName("store — REPLACES the document (never $set-merges) when resource has id")
    void storeExistingResource() throws Exception {
        when(documentBuilder.toString(any())).thenReturn("{\"data\":\"test\"}");
        IResourceStorage.IResource<String> resource = storage.newResource(VALID_ID, 1, "test");

        storage.store(resource);

        // A $set update MERGES: with NON_NULL serialization, a cleared config field
        // is simply absent from the document, so $set would leave the OLD value in
        // the database while the API reported success. PostgreSQL replaces, so the
        // same edit produced different results per backend.
        verify(currentCollection).replaceOne(any(Bson.class), any(Document.class), any(ReplaceOptions.class));
        verify(currentCollection, never()).updateOne(any(Bson.class), any(Document.class), any());
    }

    @Test
    @DisplayName("store — rejects external resource implementations")
    void storeExternalResource() {
        IResourceStorage.IResource<String> fakeResource = mock(IResourceStorage.IResource.class);
        assertThrows(IllegalArgumentException.class, () -> storage.store(fakeResource));
    }

    // ==================== createNew ====================

    @Test
    @DisplayName("createNew — always insertOne")
    void createNew() throws Exception {
        when(documentBuilder.toString(any())).thenReturn("{\"data\":\"test\"}");
        IResourceStorage.IResource<String> resource = storage.newResource("test");

        storage.createNew(resource);
        verify(currentCollection).insertOne(any(Document.class));
    }

    // ==================== read ====================

    @Test
    @DisplayName("read — returns resource when found")
    void readFound() {
        Document doc = new Document("_id", new ObjectId(VALID_ID))
                .append("_version", 1)
                .append("data", "test");
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(currentCollection.find(any(Document.class))).thenReturn(iterable);
        when(iterable.first()).thenReturn(doc);

        IResourceStorage.IResource<String> result = storage.read(VALID_ID, 1);
        assertNotNull(result);
        assertEquals(1, result.getVersion());
    }

    @Test
    @DisplayName("read — returns null when not found")
    void readNotFound() {
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(currentCollection.find(any(Document.class))).thenReturn(iterable);
        when(iterable.first()).thenReturn(null);

        IResourceStorage.IResource<String> result = storage.read(VALID_ID, 1);
        assertNull(result);
    }

    // ==================== remove ====================

    @Test
    @DisplayName("remove — deletes from current collection")
    void remove() {
        storage.remove(VALID_ID);
        verify(currentCollection).deleteOne(any(Document.class));
    }

    // ==================== removeAllPermanently ====================

    @Test
    @DisplayName("removeAllPermanently — deletes from both collections")
    void removeAllPermanently() {
        storage.removeAllPermanently(VALID_ID);
        verify(currentCollection).deleteOne(any(Document.class));
        verify(historyCollection).deleteMany(any(Document.class));
    }

    @Test
    @DisplayName("removeHistory — deletes the history rows and keeps the current document")
    void removeHistory() {
        storage.removeHistory(VALID_ID);
        verify(currentCollection, never()).deleteOne(any(Document.class));
        verify(historyCollection).deleteMany(any(Document.class));
    }

    /**
     * A history row's {@code _id} is the embedded document {@code {_id: ObjectId,
     * _version: int}}, and BSON compares embedded documents field by field. The old
     * filter was a range — {@code $gt {_id, _version: 0}} — so a row archived at
     * version 0 compared EQUAL to the lower bound and was excluded. Conversation
     * descriptors are created at version 0, so permanent delete and GDPR erasure
     * left an undeletable tombstone carrying {@code userId} behind, on MongoDB
     * only; Postgres deletes by id and did not have the bug.
     */
    @Test
    @DisplayName("removeAllPermanently — matches history rows by nested id, so version 0 is not skipped")
    void removeAllPermanentlyCoversVersionZero() {
        ArgumentCaptor<Document> filter = ArgumentCaptor.forClass(Document.class);

        storage.removeAllPermanently(VALID_ID);

        verify(historyCollection).deleteMany(filter.capture());
        assertEquals(new ObjectId(VALID_ID), filter.getValue().get("_id._id"), "history rows must be matched by the nested id");
        assertFalse(filter.getValue().toJson().contains("$gt"), "no range bound may exclude version 0: " + filter.getValue().toJson());
        assertFalse(filter.getValue().toJson().contains("$lt"), "no range bound may exclude version 0: " + filter.getValue().toJson());
    }

    /** @see #removeAllPermanentlyCoversVersionZero() — same bound, same defect. */
    @Test
    @DisplayName("readHistoryLatest — matches by nested id and sorts on the nested version")
    void readHistoryLatestCoversVersionZero() {
        Document idDoc = new Document("_id", new ObjectId(VALID_ID)).append("_version", 0);
        Document doc = new Document("_id", idDoc).append("data", "archived at v0");
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(historyCollection.find(any(Document.class))).thenReturn(iterable);
        when(iterable.sort(any(Document.class))).thenReturn(iterable);
        when(iterable.limit(1)).thenReturn(iterable);
        when(iterable.first()).thenReturn(doc);

        IResourceStorage.IHistoryResource<String> result = storage.readHistoryLatest(VALID_ID);

        assertNotNull(result);
        assertEquals(0, result.getVersion());

        ArgumentCaptor<Document> filter = ArgumentCaptor.forClass(Document.class);
        verify(historyCollection).find(filter.capture());
        assertEquals(new ObjectId(VALID_ID), filter.getValue().get("_id._id"));

        ArgumentCaptor<Document> sort = ArgumentCaptor.forClass(Document.class);
        verify(iterable).sort(sort.capture());
        assertEquals(-1, sort.getValue().get("_id._version"), "sorting on the composite _id would order by ObjectId, not by version");
    }

    /**
     * The nested-id filter that fixed the version-0 escape is only servable by an
     * index on that dotted path: MongoDB's built-in {@code _id} index covers the
     * whole embedded subdocument, so without this one every
     * {@code removeAllPermanently} and {@code readHistoryLatest} is a COLLSCAN of
     * the history collection — once per conversation in
     * {@code GdprComplianceService}'s erasure loop.
     */
    @Test
    @DisplayName("the history collection is indexed on the nested id the history filter matches")
    void historyCollectionIsIndexedOnTheNestedId() {
        ArgumentCaptor<Bson> keys = ArgumentCaptor.forClass(Bson.class);
        verify(historyCollection, atLeastOnce()).createIndex(keys.capture(), any(IndexOptions.class));

        boolean indexed = keys.getAllValues().stream()
                .map(key -> key.toBsonDocument(Document.class, MongoClientSettings.getDefaultCodecRegistry()).toString())
                .anyMatch(key -> key.contains("_id._id"));
        assertTrue(indexed, "no index on '_id._id' — the history filter would COLLSCAN: " + keys.getAllValues());
    }

    // ==================== readHistory ====================

    @Test
    @DisplayName("readHistory — returns history resource when found")
    void readHistoryFound() {
        Document idDoc = new Document("_id", new ObjectId(VALID_ID)).append("_version", 2);
        Document doc = new Document("_id", idDoc).append("data", "old");
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(historyCollection.find(any(Bson.class))).thenReturn(iterable);
        when(iterable.first()).thenReturn(doc);

        IResourceStorage.IHistoryResource<String> result = storage.readHistory(VALID_ID, 2);
        assertNotNull(result);
        assertEquals(VALID_ID, result.getId());
        assertEquals(2, result.getVersion());
    }

    @Test
    @DisplayName("readHistory — returns null when not found")
    void readHistoryNotFound() {
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(historyCollection.find(any(Bson.class))).thenReturn(iterable);
        when(iterable.first()).thenReturn(null);

        assertNull(storage.readHistory(VALID_ID, 2));
    }

    // ==================== readHistoryLatest ====================

    @Test
    @DisplayName("readHistoryLatest — returns latest history")
    void readHistoryLatest() {
        Document idDoc = new Document("_id", new ObjectId(VALID_ID)).append("_version", 3);
        Document doc = new Document("_id", idDoc).append("data", "latest");
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(historyCollection.find(any(Document.class))).thenReturn(iterable);
        when(iterable.sort(any(Document.class))).thenReturn(iterable);
        when(iterable.limit(1)).thenReturn(iterable);
        when(iterable.first()).thenReturn(doc);

        IResourceStorage.IHistoryResource<String> result = storage.readHistoryLatest(VALID_ID);
        assertNotNull(result);
    }

    @Test
    @DisplayName("readHistoryLatest — returns null when no history, from the one sorted find without a count first")
    void readHistoryLatestEmpty() {
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(historyCollection.find(any(Document.class))).thenReturn(iterable);
        when(iterable.sort(any(Document.class))).thenReturn(iterable);
        when(iterable.limit(1)).thenReturn(iterable);
        when(iterable.first()).thenReturn(null);

        assertNull(storage.readHistoryLatest(VALID_ID));

        // The limit-1 find already answers null for an id without history; a
        // countDocuments first only added a round trip to every lookup.
        verify(historyCollection).find(any(Document.class));
        verify(historyCollection, never()).countDocuments(any(Bson.class));
    }

    // ==================== newHistoryResourceFor ====================

    @Test
    @DisplayName("newHistoryResourceFor — creates history with deleted flag")
    void newHistoryResourceForDeleted() throws Exception {
        when(documentBuilder.toString(any())).thenReturn("{\"data\":\"test\"}");
        IResourceStorage.IResource<String> resource = storage.newResource(VALID_ID, 1, "test");

        IResourceStorage.IHistoryResource<String> history = storage.newHistoryResourceFor(resource, true);
        assertNotNull(history);
        assertTrue(history.isDeleted());
    }

    @Test
    @DisplayName("newHistoryResourceFor — creates history without deleted flag")
    void newHistoryResourceForNotDeleted() throws Exception {
        when(documentBuilder.toString(any())).thenReturn("{\"data\":\"test\"}");
        IResourceStorage.IResource<String> resource = storage.newResource(VALID_ID, 1, "test");

        IResourceStorage.IHistoryResource<String> history = storage.newHistoryResourceFor(resource, false);
        assertNotNull(history);
        assertFalse(history.isDeleted());
    }

    // ==================== getCurrentVersion ====================

    @Test
    @DisplayName("getCurrentVersion — returns version when found")
    void getCurrentVersionFound() {
        Document doc = new Document("_version", 3);
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(currentCollection.find(any(Document.class))).thenReturn(iterable);
        when(iterable.projection(any(Bson.class))).thenReturn(iterable);
        when(iterable.first()).thenReturn(doc);

        assertEquals(3, storage.getCurrentVersion(VALID_ID));
        // Only the version crosses the wire, not the whole document it belongs to.
        assertProjection("{\"_version\": 1}", iterable);
    }

    @Test
    @DisplayName("getCurrentVersion — returns -1 when not found")
    void getCurrentVersionNotFound() {
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(currentCollection.find(any(Document.class))).thenReturn(iterable);
        when(iterable.projection(any(Bson.class))).thenReturn(iterable);
        when(iterable.first()).thenReturn(null);

        assertEquals(-1, storage.getCurrentVersion(VALID_ID));
        assertProjection("{\"_version\": 1}", iterable);
    }

    /**
     * The id lookups only read {@code _id} and {@code _version}, so they ask the
     * server for no more than that; {@code _id} is returned unless excluded.
     */
    private static void assertProjection(String expectedJson, FindIterable<Document> iterable) {
        ArgumentCaptor<Bson> projection = ArgumentCaptor.forClass(Bson.class);
        verify(iterable).projection(projection.capture());
        assertEquals(BsonDocument.parse(expectedJson), projection.getValue().toBsonDocument());
    }

    // ==================== store(IHistoryResource) ====================

    @Test
    @DisplayName("store(IHistoryResource) — inserts into history collection")
    void storeHistoryResource() throws Exception {
        when(documentBuilder.toString(any())).thenReturn("{\"data\":\"test\"}");
        IResourceStorage.IResource<String> resource = storage.newResource(VALID_ID, 1, "test");
        IResourceStorage.IHistoryResource<String> history = storage.newHistoryResourceFor(resource, false);

        storage.store(history);
        verify(historyCollection).insertOne(any(Document.class));
    }

    // ==================== readMany ====================

    @Test
    @DisplayName("findResources — an exact filter is an equality, not a $regex")
    void findResourcesExactFilterIsEquality() {
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(currentCollection.find(any(Bson.class))).thenReturn(iterable);
        when(iterable.projection(any(Bson.class))).thenReturn(iterable);
        when(iterable.sort(any(Bson.class))).thenReturn(iterable);
        when(iterable.limit(anyInt())).thenReturn(iterable);
        when(iterable.skip(anyInt())).thenReturn(iterable);

        storage.findResources(new IResourceFilter.QueryFilters[]{
                new IResourceFilter.QueryFilters(List.of(IResourceFilter.QueryFilter.exact("originId", "name")))}, null, 0, 10);

        ArgumentCaptor<Bson> query = ArgumentCaptor.forClass(Bson.class);
        verify(currentCollection).find(query.capture());
        String json = query.getValue().toBsonDocument().toJson();
        // On MongoDB `$` also matches before a final newline, so any pattern
        // anchored with it would select "name\n" as well.
        assertFalse(json.contains("$regularExpression") || json.contains("$regex"), json);
        assertTrue(json.contains("\"originId\": \"name\""), json);
    }

    @Test
    @DisplayName("findResources — the sort is the indexed field alone, so the single-field index serves it")
    void findResourcesSortStaysIndexable() {
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(currentCollection.find(any(Bson.class))).thenReturn(iterable);
        when(iterable.projection(any(Bson.class))).thenReturn(iterable);
        when(iterable.sort(any(Bson.class))).thenReturn(iterable);
        when(iterable.limit(anyInt())).thenReturn(iterable);
        when(iterable.skip(anyInt())).thenReturn(iterable);

        storage.findResources(new IResourceFilter.QueryFilters[0], "lastModifiedOn", 20, 10);

        ArgumentCaptor<Bson> sort = ArgumentCaptor.forClass(Bson.class);
        verify(iterable).sort(sort.capture());
        Document order = (Document) sort.getValue();
        assertEquals(List.of("lastModifiedOn"), List.copyOf(order.keySet()));
    }

    /**
     * Callers of findResources use only the ids and versions: listings read the
     * documents again by id and the erasure loops delete by id, so returning whole
     * documents here (whole transcripts, for group conversations) sent each match
     * over the wire for nothing. Filtering and sorting stay on the server, which
     * applies the projection only to what it returns.
     */
    @Test
    @DisplayName("findResources — fetches only _id and _version of each match")
    void findResourcesProjectsIdAndVersion() {
        Document match = new Document("_id", new ObjectId(VALID_ID)).append("_version", 4);
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(currentCollection.find(any(Bson.class))).thenReturn(iterable);
        when(iterable.projection(any(Bson.class))).thenReturn(iterable);
        when(iterable.sort(any(Bson.class))).thenReturn(iterable);
        when(iterable.limit(anyInt())).thenReturn(iterable);
        when(iterable.skip(anyInt())).thenReturn(iterable);
        doAnswer(inv -> {
            Consumer<Document> consumer = inv.getArgument(0);
            consumer.accept(match);
            return null;
        }).when(iterable).forEach(any(Consumer.class));

        List<IResourceStore.IResourceId> result = storage.findResources(new IResourceFilter.QueryFilters[0], "lastModifiedOn", 0, 10);

        assertEquals(1, result.size());
        assertEquals(VALID_ID, result.getFirst().getId());
        assertEquals(4, result.getFirst().getVersion());
        assertProjection("{\"_version\": 1}", iterable);
    }

    @Test
    @DisplayName("readMany — one query for the whole page, results in request order")
    void readManyKeepsRequestOrder() {
        String otherId = "aabbccddeeff112233445577";
        Document first = new Document("_id", new ObjectId(VALID_ID)).append("_version", 1);
        Document second = new Document("_id", new ObjectId(otherId)).append("_version", 1);

        FindIterable<Document> iterable = mock(FindIterable.class);
        when(currentCollection.find(any(Bson.class))).thenReturn(iterable);
        doAnswer(inv -> {
            Consumer<Document> consumer = inv.getArgument(0);
            // Cursor order deliberately differs from the requested order.
            consumer.accept(first);
            consumer.accept(second);
            return null;
        }).when(iterable).forEach(any(Consumer.class));

        var results = storage.readMany(List.of(resourceId(otherId, 1), resourceId(VALID_ID, 1)));

        assertEquals(List.of(otherId, VALID_ID), results.stream().map(IResourceStorage.IResource::getId).toList());
        // The N+1 this replaces: one find() per descriptor in the listing.
        verify(currentCollection, times(1)).find(any(Bson.class));
    }

    @Test
    @DisplayName("readMany — empty input issues no query")
    void readManyEmpty() {
        assertTrue(storage.readMany(List.of()).isEmpty());
        verify(currentCollection, never()).find(any(Bson.class));
    }

    private static IResourceStore.IResourceId resourceId(String id, int version) {
        return new IResourceStore.IResourceId() {
            @Override
            public String getId() {
                return id;
            }

            @Override
            public Integer getVersion() {
                return version;
            }
        };
    }

    // ==================== storeHistoryAnd* ====================

    @Test
    @DisplayName("storeHistoryAndUpdate — archives, then replaces, both majority-acknowledged")
    void storeHistoryAndUpdate() throws Exception {
        when(documentBuilder.toString(any())).thenReturn("{\"data\":\"test\"}");
        var resource = storage.newResource(VALID_ID, 2, "test");
        var history = storage.newHistoryResourceFor(resource, false);

        MongoCollection<Document> durableCurrent = mock(MongoCollection.class);
        MongoCollection<Document> durableHistory = mock(MongoCollection.class);
        when(currentCollection.withWriteConcern(any())).thenReturn(durableCurrent);
        when(historyCollection.withWriteConcern(any())).thenReturn(durableHistory);

        var updateResult = mock(UpdateResult.class);
        when(updateResult.getMatchedCount()).thenReturn(1L);
        when(durableCurrent.replaceOne(any(Bson.class), any(Document.class))).thenReturn(updateResult);

        storage.storeHistoryAndUpdate(history, resource, 1);

        // History FIRST — a failure of the second write must never lose the
        // archived predecessor.
        InOrder inOrder = inOrder(durableHistory, durableCurrent);
        inOrder.verify(durableHistory).insertOne(any(Document.class));
        inOrder.verify(durableCurrent).replaceOne(any(Bson.class), any(Document.class));
    }

    @Test
    @DisplayName("storeHistoryAndUpdate — clears a stale tombstone on the version it just replaced")
    void storeHistoryAndUpdateClearsAStaleTombstone() throws Exception {
        when(documentBuilder.toString(any())).thenReturn("{\"data\":\"test\"}");
        var resource = storage.newResource(VALID_ID, 2, "test");
        var history = storage.newHistoryResourceFor(storage.newResource(VALID_ID, 1, "test"), false);
        MongoCollection<Document> durableCurrent = mock(MongoCollection.class);
        when(currentCollection.withWriteConcern(any())).thenReturn(durableCurrent);
        when(historyCollection.withWriteConcern(any())).thenReturn(mock(MongoCollection.class));
        var updateResult = mock(UpdateResult.class);
        when(updateResult.getMatchedCount()).thenReturn(1L);
        when(durableCurrent.replaceOne(any(Bson.class), any(Document.class))).thenReturn(updateResult);

        storage.storeHistoryAndUpdate(history, resource, 1);

        // A failed delete may have left deleted:true on v1 while v1 was still live; the
        // insert-if-absent archive would keep it, and v1 would read as 404 for ever.
        ArgumentCaptor<Bson> filter = ArgumentCaptor.forClass(Bson.class);
        verify(historyCollection).updateOne(filter.capture(), any(Bson.class));
        String json = filter.getValue().toBsonDocument().toJson();
        assertTrue(json.contains("\"_deleted\": true") && json.contains("\"_version\": 1"), json);
    }

    @Test
    @DisplayName("storeHistoryAndRemove — a delete that fails mid-way takes its tombstone back while the version is still live")
    void failedDeleteDoesNotLeaveAStrayTombstone() throws Exception {
        when(documentBuilder.toString(any())).thenReturn("{\"data\":\"test\"}");
        var history = storage.newHistoryResourceFor(storage.newResource(VALID_ID, 1, "test"), true);
        MongoCollection<Document> durableCurrent = mock(MongoCollection.class);
        MongoCollection<Document> durableHistory = mock(MongoCollection.class);
        when(currentCollection.withWriteConcern(any())).thenReturn(durableCurrent);
        when(historyCollection.withWriteConcern(any())).thenReturn(durableHistory);
        when(durableCurrent.deleteOne(any(Bson.class))).thenThrow(new MongoException("write concern timeout"));
        when(currentCollection.countDocuments(any(Bson.class))).thenReturn(1L);

        assertThrows(MongoException.class, () -> storage.storeHistoryAndRemove(history, VALID_ID, 1));

        verify(durableHistory).updateOne(any(Bson.class), any(Bson.class));
    }

    @Test
    @DisplayName("storeHistoryAndRemove — a delete that failed after removing the row keeps its tombstone")
    void failedDeleteOfAGoneResourceKeepsTheTombstone() throws Exception {
        when(documentBuilder.toString(any())).thenReturn("{\"data\":\"test\"}");
        var history = storage.newHistoryResourceFor(storage.newResource(VALID_ID, 1, "test"), true);
        MongoCollection<Document> durableCurrent = mock(MongoCollection.class);
        MongoCollection<Document> durableHistory = mock(MongoCollection.class);
        when(currentCollection.withWriteConcern(any())).thenReturn(durableCurrent);
        when(historyCollection.withWriteConcern(any())).thenReturn(durableHistory);
        when(durableCurrent.deleteOne(any(Bson.class))).thenThrow(new MongoException("network error"));
        when(currentCollection.countDocuments(any(Bson.class))).thenReturn(0L);

        assertThrows(MongoException.class, () -> storage.storeHistoryAndRemove(history, VALID_ID, 1));

        verify(durableHistory, never()).updateOne(any(Bson.class), any(Bson.class));
    }

    @Test
    @DisplayName("storeHistoryAndUpdate — version mismatch reports a concurrent edit")
    void storeHistoryAndUpdateConcurrentEdit() throws Exception {
        when(documentBuilder.toString(any())).thenReturn("{\"data\":\"test\"}");
        var resource = storage.newResource(VALID_ID, 2, "test");
        var history = storage.newHistoryResourceFor(resource, false);

        MongoCollection<Document> durableCurrent = mock(MongoCollection.class);
        MongoCollection<Document> durableHistory = mock(MongoCollection.class);
        when(currentCollection.withWriteConcern(any())).thenReturn(durableCurrent);
        when(historyCollection.withWriteConcern(any())).thenReturn(durableHistory);

        var updateResult = mock(UpdateResult.class);
        when(updateResult.getMatchedCount()).thenReturn(0L);
        when(durableCurrent.replaceOne(any(Bson.class), any(Document.class))).thenReturn(updateResult);

        assertThrows(IResourceStore.ResourceModifiedException.class, () -> storage.storeHistoryAndUpdate(history, resource, 1));
    }

    @Test
    @DisplayName("storeHistoryAndRemove — tombstones, then deletes the expected version, both majority-acknowledged")
    void storeHistoryAndRemove() throws Exception {
        when(documentBuilder.toString(any())).thenReturn("{\"data\":\"test\"}");
        var resource = storage.newResource(VALID_ID, 1, "test");
        var history = storage.newHistoryResourceFor(resource, true);

        MongoCollection<Document> durableCurrent = mock(MongoCollection.class);
        MongoCollection<Document> durableHistory = mock(MongoCollection.class);
        when(currentCollection.withWriteConcern(any())).thenReturn(durableCurrent);
        when(historyCollection.withWriteConcern(any())).thenReturn(durableHistory);
        when(durableCurrent.deleteOne(any(Bson.class))).thenReturn(DeleteResult.acknowledged(1));

        storage.storeHistoryAndRemove(history, VALID_ID, 1);

        InOrder inOrder = inOrder(durableHistory, durableCurrent);
        // An upsert, not insert-if-absent: an update may already have archived v1
        // without the flag, and a delete that goes through must still leave it.
        inOrder.verify(durableHistory).replaceOne(any(Bson.class), any(Document.class), any(ReplaceOptions.class));
        ArgumentCaptor<Bson> deleteFilter = ArgumentCaptor.forClass(Bson.class);
        inOrder.verify(durableCurrent).deleteOne(deleteFilter.capture());
        var rendered = deleteFilter.getValue().toBsonDocument();
        assertTrue(rendered.toJson().contains("\"_version\": 1"), "the delete must be version-checked: " + rendered.toJson());
        verify(durableHistory, never()).updateOne(any(Bson.class), any(Bson.class));
    }

    @Test
    @DisplayName("storeHistoryAndRemove — a resource an update moved on is refused and its tombstone taken back")
    void storeHistoryAndRemoveRefusesAMovedResource() throws Exception {
        when(documentBuilder.toString(any())).thenReturn("{\"data\":\"test\"}");
        var resource = storage.newResource(VALID_ID, 1, "test");
        var history = storage.newHistoryResourceFor(resource, true);

        MongoCollection<Document> durableCurrent = mock(MongoCollection.class);
        MongoCollection<Document> durableHistory = mock(MongoCollection.class);
        when(currentCollection.withWriteConcern(any())).thenReturn(durableCurrent);
        when(historyCollection.withWriteConcern(any())).thenReturn(durableHistory);
        when(durableCurrent.deleteOne(any(Bson.class))).thenReturn(DeleteResult.acknowledged(0));
        // still live — at v2
        when(currentCollection.countDocuments(any(Bson.class))).thenReturn(1L);

        assertThrows(IResourceStore.ResourceModifiedException.class, () -> storage.storeHistoryAndRemove(history, VALID_ID, 1));

        // v1 is ordinary history of a live resource again, not a tombstone.
        verify(durableHistory).updateOne(any(Bson.class), any(Bson.class));
    }

    @Test
    @DisplayName("storeHistoryAndRemove — a refused delete whose untombstone fails once retries it and still reports the conflict")
    void storeHistoryAndRemoveRetriesAFailedUntombstone() throws Exception {
        when(documentBuilder.toString(any())).thenReturn("{\"data\":\"test\"}");
        var resource = storage.newResource(VALID_ID, 1, "test");
        var history = storage.newHistoryResourceFor(resource, true);

        MongoCollection<Document> durableCurrent = mock(MongoCollection.class);
        MongoCollection<Document> durableHistory = mock(MongoCollection.class);
        when(currentCollection.withWriteConcern(any())).thenReturn(durableCurrent);
        when(historyCollection.withWriteConcern(any())).thenReturn(durableHistory);
        when(durableCurrent.deleteOne(any(Bson.class))).thenReturn(DeleteResult.acknowledged(0));
        when(currentCollection.countDocuments(any(Bson.class))).thenReturn(1L);
        when(durableHistory.updateOne(any(Bson.class), any(Bson.class)))
                .thenThrow(new MongoException("not primary"))
                .thenReturn(UpdateResult.acknowledged(1, 1L, null));

        assertThrows(IResourceStore.ResourceModifiedException.class, () -> storage.storeHistoryAndRemove(history, VALID_ID, 1));

        // Nothing else would clear the flag later: the resource is live at a newer
        // version, so this version is never replaced as current again.
        verify(durableHistory, times(2)).updateOne(any(Bson.class), any(Bson.class));
    }

    @Test
    @DisplayName("storeHistoryAndRemove — a refused delete whose untombstone keeps failing is still a conflict, not a driver error")
    void storeHistoryAndRemoveReportsTheConflictWhenUntombstoneFails() throws Exception {
        when(documentBuilder.toString(any())).thenReturn("{\"data\":\"test\"}");
        var resource = storage.newResource(VALID_ID, 1, "test");
        var history = storage.newHistoryResourceFor(resource, true);

        MongoCollection<Document> durableCurrent = mock(MongoCollection.class);
        MongoCollection<Document> durableHistory = mock(MongoCollection.class);
        when(currentCollection.withWriteConcern(any())).thenReturn(durableCurrent);
        when(historyCollection.withWriteConcern(any())).thenReturn(durableHistory);
        when(durableCurrent.deleteOne(any(Bson.class))).thenReturn(DeleteResult.acknowledged(0));
        when(currentCollection.countDocuments(any(Bson.class))).thenReturn(1L);
        when(durableHistory.updateOne(any(Bson.class), any(Bson.class))).thenThrow(new MongoException("not primary"));

        assertThrows(IResourceStore.ResourceModifiedException.class, () -> storage.storeHistoryAndRemove(history, VALID_ID, 1));

        verify(durableHistory, times(2)).updateOne(any(Bson.class), any(Bson.class));
    }

    @Test
    @DisplayName("storeHistoryAndRemove — a resource a concurrent delete already removed is deleted, as asked")
    void storeHistoryAndRemoveOfAnAlreadyRemovedResource() throws Exception {
        when(documentBuilder.toString(any())).thenReturn("{\"data\":\"test\"}");
        var resource = storage.newResource(VALID_ID, 1, "test");
        var history = storage.newHistoryResourceFor(resource, true);

        MongoCollection<Document> durableCurrent = mock(MongoCollection.class);
        MongoCollection<Document> durableHistory = mock(MongoCollection.class);
        when(currentCollection.withWriteConcern(any())).thenReturn(durableCurrent);
        when(historyCollection.withWriteConcern(any())).thenReturn(durableHistory);
        when(durableCurrent.deleteOne(any(Bson.class))).thenReturn(DeleteResult.acknowledged(0));
        when(currentCollection.countDocuments(any(Bson.class))).thenReturn(0L);

        storage.storeHistoryAndRemove(history, VALID_ID, 1);

        verify(durableHistory, never()).updateOne(any(Bson.class), any(Bson.class));
    }

    @Test
    @DisplayName("replaceHistory — rewrites the addressed history row and reports whether it existed")
    void replaceHistory() throws Exception {
        when(documentBuilder.toString(any())).thenReturn("{\"data\":\"test\"}");
        var history = storage.newHistoryResourceFor(storage.newResource(VALID_ID, 1, "test"), false);
        var matched = mock(UpdateResult.class);
        when(matched.getMatchedCount()).thenReturn(1L, 0L);
        when(historyCollection.replaceOne(any(Bson.class), any(Document.class))).thenReturn(matched);

        assertTrue(storage.replaceHistory(history));
        assertFalse(storage.replaceHistory(history));
        verify(historyCollection, never()).insertOne(any(Document.class));
    }

    @Test
    @DisplayName("an id that cannot be an ObjectId names nothing here — not an IllegalArgumentException")
    void foreignIdsAreNotFound() {
        String uuid = "11111111-2222-3333-4444-555555555555";
        clearInvocations(currentCollection, historyCollection);

        assertEquals(-1, storage.getCurrentVersion(uuid));
        assertNull(storage.read(uuid, 1));
        assertNull(storage.readHistory(uuid, 1));
        assertNull(storage.readHistoryLatest(uuid));
        verifyNoInteractions(currentCollection, historyCollection);
    }

    // ==================== findResourceIdsContaining ====================

    @Test
    @DisplayName("findResourceIdsContaining — returns matching resource IDs")
    void findResourceIdsContaining() {
        Document doc = new Document("_id", new ObjectId(VALID_ID)).append("_version", 1);
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(currentCollection.find(any(Document.class))).thenReturn(iterable);
        when(iterable.projection(any(Bson.class))).thenReturn(iterable);

        doAnswer(inv -> {
            Consumer<Document> consumer = inv.getArgument(0);
            consumer.accept(doc);
            return null;
        }).when(iterable).forEach(any(Consumer.class));

        List<IResourceStore.IResourceId> result = storage.findResourceIdsContaining("field.path", "value");
        assertEquals(1, result.size());
        assertEquals(VALID_ID, result.getFirst().getId());
        assertEquals(1, result.getFirst().getVersion());
        assertProjection("{\"_version\": 1}", iterable);
    }

    // ==================== Resource.getData ====================

    @Test
    @DisplayName("Resource.getData — delegates to documentBuilder")
    void resourceGetData() throws Exception {
        when(documentBuilder.toString(any())).thenReturn("{\"data\":\"test\"}");
        when(documentBuilder.build(any(Document.class), eq(String.class))).thenReturn("parsed-value");

        IResourceStorage.IResource<String> resource = storage.newResource("test");
        assertEquals("parsed-value", resource.getData());
    }

    // ==================== storeIfFieldEquals (deleted vs mismatch)
    // ====================

    @Test
    @DisplayName("storeIfFieldEquals — matched update succeeds, no existence probe")
    void storeIfFieldEqualsSuccess() throws Exception {
        when(documentBuilder.toString(any())).thenReturn("{\"state\":\"AWAITING_APPROVAL\"}");
        IResourceStorage.IResource<String> resource = storage.newResource(VALID_ID, 2, "test");

        var updateResult = mock(UpdateResult.class);
        when(updateResult.getMatchedCount()).thenReturn(1L);
        when(currentCollection.replaceOne(any(Bson.class), any(Document.class))).thenReturn(updateResult);

        assertDoesNotThrow(() -> storage.storeIfFieldEquals(resource, "state", "AWAITING_APPROVAL"));
        // No deleted-vs-mismatch probe when the conditional update matched.
        verify(currentCollection, never()).countDocuments(any(Bson.class));
    }

    @Test
    @DisplayName("storeIfFieldEquals — deleted document → ResourceNotFoundException")
    void storeIfFieldEqualsDeleted() throws Exception {
        when(documentBuilder.toString(any())).thenReturn("{\"state\":\"AWAITING_APPROVAL\"}");
        IResourceStorage.IResource<String> resource = storage.newResource(VALID_ID, 2, "test");

        var updateResult = mock(UpdateResult.class);
        when(updateResult.getMatchedCount()).thenReturn(0L);
        when(currentCollection.replaceOne(any(Bson.class), any(Document.class))).thenReturn(updateResult);
        // No document with that id exists any more → deleted.
        when(currentCollection.countDocuments(any(Bson.class))).thenReturn(0L);

        assertThrows(IResourceStore.ResourceNotFoundException.class,
                () -> storage.storeIfFieldEquals(resource, "state", "AWAITING_APPROVAL"));
    }

    @Test
    @DisplayName("storeIfFieldEquals — field mismatch → ResourceModifiedException")
    void storeIfFieldEqualsMismatch() throws Exception {
        when(documentBuilder.toString(any())).thenReturn("{\"state\":\"AWAITING_APPROVAL\"}");
        IResourceStorage.IResource<String> resource = storage.newResource(VALID_ID, 2, "test");

        var updateResult = mock(UpdateResult.class);
        when(updateResult.getMatchedCount()).thenReturn(0L);
        when(currentCollection.replaceOne(any(Bson.class), any(Document.class))).thenReturn(updateResult);
        // The document exists, but its field value changed under us → mismatch.
        when(currentCollection.countDocuments(any(Bson.class))).thenReturn(1L);

        assertThrows(IResourceStore.ResourceModifiedException.class,
                () -> storage.storeIfFieldEquals(resource, "state", "AWAITING_APPROVAL"));
    }
    @Test
    @DisplayName("storeIfFieldEqualsOrMissing — one atomic filter: field equals the value OR is absent/null")
    void storeIfFieldEqualsOrMissing_filtersEqualsOrNull() throws Exception {
        when(documentBuilder.toString(any())).thenReturn("{\"revision\":\"1\"}");
        IResourceStorage.IResource<String> resource = storage.newResource(VALID_ID, 1, "test");
        var updateResult = mock(UpdateResult.class);
        when(updateResult.getMatchedCount()).thenReturn(1L);
        var filter = ArgumentCaptor.forClass(Bson.class);
        when(currentCollection.replaceOne(filter.capture(), any(Document.class))).thenReturn(updateResult);

        storage.storeIfFieldEqualsOrMissing(resource, "revision", "0");

        String rendered = filter.getValue()
                .toBsonDocument(Document.class, MongoClientSettings.getDefaultCodecRegistry()).toJson();
        // {revision: null} is what matches an ABSENT field in MongoDB; without it a
        // document stored before the field existed would never match.
        assertTrue(rendered.contains("\"$or\""), rendered);
        assertTrue(rendered.contains("\"revision\": \"0\""), rendered);
        assertTrue(rendered.contains("\"revision\": null"), rendered);
        verify(currentCollection, never()).countDocuments(any(Bson.class));
    }

    @Test
    @DisplayName("storeIfFieldEqualsOrMissing — a stamped mismatch is still a ResourceModifiedException")
    void storeIfFieldEqualsOrMissing_mismatch() throws Exception {
        when(documentBuilder.toString(any())).thenReturn("{\"revision\":\"1\"}");
        IResourceStorage.IResource<String> resource = storage.newResource(VALID_ID, 1, "test");
        var updateResult = mock(UpdateResult.class);
        when(updateResult.getMatchedCount()).thenReturn(0L);
        when(currentCollection.replaceOne(any(Bson.class), any(Document.class))).thenReturn(updateResult);
        when(currentCollection.countDocuments(any(Bson.class))).thenReturn(1L);

        assertThrows(IResourceStore.ResourceModifiedException.class,
                () -> storage.storeIfFieldEqualsOrMissing(resource, "revision", "0"));
    }

    // ==================== primaryReads ====================

    @Test
    @DisplayName("primaryReads — reads through collections bound to ReadPreference.primary()")
    void primaryReadsUsesPrimaryReadPreference() {
        MongoCollection<Document> primaryCurrent = mock(MongoCollection.class);
        MongoCollection<Document> primaryHistory = mock(MongoCollection.class);
        when(currentCollection.withReadPreference(ReadPreference.primary())).thenReturn(primaryCurrent);
        when(historyCollection.withReadPreference(ReadPreference.primary())).thenReturn(primaryHistory);
        FindIterable<Document> found = mock(FindIterable.class);
        when(primaryCurrent.find(any(Document.class))).thenReturn(found);
        when(found.projection(any(Bson.class))).thenReturn(found);
        when(found.first())
                .thenReturn(new Document(MongoResourceStorage.ID_FIELD, new ObjectId(VALID_ID)).append(MongoResourceStorage.VERSION_FIELD, 7));

        IResourceStorage<String> view = storage.primaryReads();

        assertNotSame(storage, view);
        assertSame(view, storage.primaryReads(), "the view is built once");
        assertEquals(7, view.getCurrentVersion(VALID_ID));
        verify(primaryCurrent).find(any(Document.class));
        verify(currentCollection, never()).find(any(Document.class));
    }
}
