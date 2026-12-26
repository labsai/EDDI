/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.properties.mongo;

import org.bson.BsonString;
import org.bson.BsonInt32;
import org.bson.BsonDocument;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.WriteError;
import com.mongodb.ServerAddress;
import com.mongodb.MongoWriteException;
import org.mockito.ArgumentCaptor;
import com.mongodb.MongoCommandException;
import com.mongodb.MongoClientSettings;
import java.util.Set;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.properties.IUserMemoryStore.RecallWindow;
import ai.labs.eddi.configs.properties.model.Properties;
import ai.labs.eddi.configs.properties.model.Property.Visibility;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.result.DeleteResult;
import com.mongodb.client.result.UpdateResult;
import org.bson.BsonObjectId;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.ParameterizedTest;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import com.mongodb.client.model.UpdateOptions;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SuppressWarnings("unchecked")
class MongoUserMemoryStoreTest {

    private static final String TEST_USER = "user-1";
    private static final String TEST_AGENT = "agent-1";
    private static final ObjectId TEST_OID = new ObjectId("aabbccddeeff112233445566");

    private MongoCollection<Document> collection;
    private MongoUserMemoryStore store;

    @BeforeEach
    void setUp() {
        MongoDatabase database = mock(MongoDatabase.class);
        collection = mock(MongoCollection.class);
        when(database.getCollection("usermemories")).thenReturn(collection);
        IdentityIndexStubs.stubInstalledIdentityIndexes(collection);
        store = new MongoUserMemoryStore(database);
    }

    // ==================== id contract ====================

    /**
     * An entry id that is not an ObjectId (a UUID-text id from the PostgreSQL
     * store, a typo) names no entry: not found, delete is a no-op, no query. It
     * used to reach {@code new ObjectId(id)} and throw IllegalArgumentException,
     * which REST answers with 400 where the PostgreSQL store answers 404.
     */
    @ParameterizedTest
    @ValueSource(strings = {"xyz", "------------------", "", "00000000-0000-4000-8000-000000000000"})
    @DisplayName("an entry id that is not an ObjectId names no entry")
    void malformedEntryIdIsNotFound(String id) throws Exception {
        clearInvocations(collection);

        assertEquals(Optional.empty(), store.findEntryById(id));
        store.deleteEntry(id);

        verifyNoInteractions(collection);
    }

    // ==================== reserved keys (H9c) ====================

    @Test
    @DisplayName("upsert — refuses a reserved _gdpr_ key before touching the collection")
    void upsert_refusesReservedKey() {
        var forged = new UserMemoryEntry(null, TEST_USER, "_gdpr_processing_restricted", "true", "fact",
                Visibility.self, TEST_AGENT, List.of(), null, false, 0, null, null);

        assertThrows(IUserMemoryStore.ReservedMemoryKeyException.class, () -> store.upsert(forged));
        verify(collection, never()).updateOne(any(Bson.class), any(Bson.class), any(UpdateOptions.class));
    }

    @Test
    @DisplayName("upsertReserved — writes a reserved key, refuses any other")
    void upsertReserved_onlyAcceptsReservedKeys() {
        when(collection.updateOne(any(Bson.class), any(Bson.class), any(UpdateOptions.class)))
                .thenReturn(UpdateResult.acknowledged(0, 0L, new BsonObjectId(TEST_OID)));
        // self visibility only to keep the mock minimal (a global write reads first)
        var flag = new UserMemoryEntry(null, TEST_USER, "_gdpr_processing_restricted", "true", "gdpr",
                Visibility.self, TEST_AGENT, List.of(), null, false, 0, null, null);
        var ordinary = new UserMemoryEntry(null, TEST_USER, "favorite_color", "blue", "preference",
                Visibility.self, TEST_AGENT, List.of(), null, false, 0, null, null);

        assertEquals(TEST_OID.toHexString(), assertDoesNotThrow(() -> store.upsertReserved(flag)));
        assertThrows(IllegalArgumentException.class, () -> store.upsertReserved(ordinary));
    }

    @Test
    @DisplayName("mergeProperties — a reserved key refuses the whole merge, nothing is written")
    void mergeProperties_refusesReservedKeyBeforeWriting() {
        var properties = new Properties();
        properties.put("language", "en");
        properties.put("_gdpr_processing_restricted", "false");

        assertThrows(IUserMemoryStore.ReservedMemoryKeyException.class, () -> store.mergeProperties(TEST_USER, properties));
        verify(collection, never()).updateOne(any(Bson.class), any(Bson.class), any(UpdateOptions.class));
    }

    // ==================== upsertIfOwnedBy ====================

    private static UserMemoryEntry globalEntry(String key, String owner) {
        return new UserMemoryEntry(null, TEST_USER, key, "v", "fact", Visibility.global, owner, List.of(), "conv-1", false, 0, null, null);
    }

    private static MongoWriteException duplicateKey() {
        return new MongoWriteException(new WriteError(11000, "E11000 duplicate key error", new BsonDocument()), new ServerAddress());
    }

    @Test
    @DisplayName("builds a unique partial index on global (userId, key)")
    void buildsGlobalKeyIndex() {
        var options = ArgumentCaptor.forClass(IndexOptions.class);
        verify(collection, atLeastOnce()).createIndex(any(Bson.class), options.capture());
        IndexOptions global = options.getAllValues().stream().filter(o -> "idx_um_upsert_global".equals(o.getName())).findFirst()
                .orElseThrow();
        assertTrue(global.isUnique());
        assertEquals(new BsonDocument("visibility", new BsonString("global")),
                global.getPartialFilterExpression().toBsonDocument(BsonDocument.class, MongoClientSettings.getDefaultCodecRegistry()));
    }

    @Test
    @DisplayName("upsertIfOwnedBy — filters the upsert on the writer as owner")
    void upsertIfOwnedBy_filtersOnOwner() {
        when(collection.updateOne(any(Bson.class), any(Bson.class), any(UpdateOptions.class)))
                .thenReturn(UpdateResult.acknowledged(0, 0L, new BsonObjectId(TEST_OID)));

        assertTrue(assertDoesNotThrow(() -> store.upsertIfOwnedBy(globalEntry("lang", TEST_AGENT), TEST_AGENT)));

        var filter = ArgumentCaptor.forClass(Bson.class);
        var options = ArgumentCaptor.forClass(UpdateOptions.class);
        verify(collection).updateOne(filter.capture(), any(Bson.class), options.capture());
        String rendered = filter.getValue().toBsonDocument(BsonDocument.class, MongoClientSettings.getDefaultCodecRegistry())
                .toJson();
        assertTrue(rendered.contains("\"sourceAgentId\": \"agent-1\""), rendered);
        assertTrue(rendered.contains("\"visibility\": \"global\""), rendered);
        assertTrue(options.getValue().isUpsert());
    }

    @Test
    @DisplayName("upsertIfOwnedBy — a duplicate-key refusal means another agent holds the key")
    void upsertIfOwnedBy_duplicateKeyIsARefusal() {
        when(collection.updateOne(any(Bson.class), any(Bson.class), any(UpdateOptions.class))).thenThrow(duplicateKey());

        assertFalse(assertDoesNotThrow(() -> store.upsertIfOwnedBy(globalEntry("lang", TEST_AGENT), TEST_AGENT)));
        verify(collection, times(1)).updateOne(any(Bson.class), any(Bson.class), any(UpdateOptions.class));
    }

    @Test
    @DisplayName("upsertIfOwnedBy — other write errors propagate")
    void upsertIfOwnedBy_otherWriteErrorsPropagate() {
        when(collection.updateOne(any(Bson.class), any(Bson.class), any(UpdateOptions.class))).thenThrow(
                new MongoWriteException(new WriteError(121, "Document failed validation", new BsonDocument()), new ServerAddress()));

        assertThrows(MongoWriteException.class, () -> store.upsertIfOwnedBy(globalEntry("lang", TEST_AGENT), TEST_AGENT));
    }

    @Test
    @DisplayName("upsertIfOwnedBy — without the unique index, falls back to refusing a key another agent holds")
    void upsertIfOwnedBy_fallbackWithoutUniqueIndex() {
        MongoDatabase database = mock(MongoDatabase.class);
        MongoCollection<Document> degraded = mock(MongoCollection.class);
        when(database.getCollection("usermemories")).thenReturn(degraded);
        // Skips the startup merge; this test is about the store's own global-index
        // build failing, which the stub below simulates.
        IdentityIndexStubs.stubInstalledIdentityIndexes(degraded);
        when(degraded.createIndex(any(Bson.class), argThat((IndexOptions o) -> o != null && "idx_um_upsert_global".equals(o.getName()))))
                .thenThrow(new MongoCommandException(new BsonDocument("code", new BsonInt32(11000)), new ServerAddress()));
        var degradedStore = new MongoUserMemoryStore(database);

        FindIterable<Document> iterable = mock(FindIterable.class);
        when(degraded.find(any(Bson.class))).thenReturn(iterable);
        MongoCursor<Document> cursor = mock(MongoCursor.class);
        doReturn(cursor).when(iterable).iterator();
        when(cursor.hasNext()).thenReturn(true, false);
        when(cursor.next()).thenReturn(new Document("sourceAgentId", "agent-OTHER"));

        assertFalse(assertDoesNotThrow(() -> degradedStore.upsertIfOwnedBy(globalEntry("lang", TEST_AGENT), TEST_AGENT)));
        verify(degraded, never()).updateOne(any(Bson.class), any(Bson.class), any(UpdateOptions.class));
    }

    @Test
    @DisplayName("insertIfAbsent — losing the insert race on a global key reports 'already there', not an error")
    void insertIfAbsent_duplicateKeyMeansAlreadyThere() {
        when(collection.updateOne(any(Bson.class), any(Bson.class), any(UpdateOptions.class))).thenThrow(duplicateKey());

        assertNull(assertDoesNotThrow(() -> store.insertIfAbsent(globalEntry("lang", TEST_AGENT))));
    }

    @Test
    @DisplayName("upsert — a lost insert race on a global key is retried as an update")
    void upsert_retriesDuplicateKeyOnce() {
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(collection.find(any(Bson.class))).thenReturn(iterable);
        when(iterable.first()).thenReturn(null, new Document("_id", TEST_OID).append("sourceAgentId", TEST_AGENT));
        when(collection.updateOne(any(Bson.class), any(Bson.class), any(UpdateOptions.class))).thenThrow(duplicateKey())
                .thenReturn(UpdateResult.acknowledged(1, 1L, null));

        assertEquals(TEST_OID.toHexString(), assertDoesNotThrow(() -> store.upsert(globalEntry("lang", TEST_AGENT))));
        verify(collection, times(2)).updateOne(any(Bson.class), any(Bson.class), any(UpdateOptions.class));
    }

    // ==================== readProperties ====================

    @Test
    @DisplayName("readProperties — returns null when no global entries")
    void readPropertiesEmpty() throws Exception {
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(collection.find(any(Bson.class))).thenReturn(iterable);
        MongoCursor<Document> cursor = mock(MongoCursor.class);
        doReturn(cursor).when(iterable).iterator();
        when(cursor.hasNext()).thenReturn(false);

        Properties result = store.readProperties(TEST_USER);
        assertNull(result);
    }

    @Test
    @DisplayName("readProperties — returns properties map with entries")
    void readPropertiesWithData() throws Exception {
        Document doc = new Document("key", "lang").append("value", "en");
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(collection.find(any(Bson.class))).thenReturn(iterable);
        MongoCursor<Document> cursor = mock(MongoCursor.class);
        doReturn(cursor).when(iterable).iterator();
        when(cursor.hasNext()).thenReturn(true, false);
        when(cursor.next()).thenReturn(doc);

        Properties result = store.readProperties(TEST_USER);
        assertNotNull(result);
        assertEquals("en", result.get("lang"));
    }

    // ==================== mergeProperties ====================

    @Test
    @DisplayName("mergeProperties — upserts each property")
    void mergeProperties() throws Exception {
        Properties props = new Properties();
        props.put("key1", "val1");
        props.put("key2", "val2");

        when(collection.updateOne(any(Bson.class), any(Bson.class), any())).thenReturn(mock(UpdateResult.class));
        store.mergeProperties(TEST_USER, props);
        verify(collection, times(2)).updateOne(any(Bson.class), any(Bson.class), any());
    }

    @Test
    @DisplayName("mergeProperties — skips empty properties")
    void mergePropertiesEmpty() throws Exception {
        store.mergeProperties(TEST_USER, new Properties());
        verify(collection, never()).updateOne(any(Bson.class), any(Bson.class),
                any(UpdateOptions.class));
    }

    @Test
    @DisplayName("mergeProperties — skips _id and userId keys")
    void mergePropertiesSkipsReserved() throws Exception {
        Properties props = new Properties();
        props.put("_id", "should-skip");
        props.put("userId", "should-skip");
        props.put("valid", "keep");

        when(collection.updateOne(any(Bson.class), any(Bson.class), any())).thenReturn(mock(UpdateResult.class));
        store.mergeProperties(TEST_USER, props);
        verify(collection, times(1)).updateOne(any(Bson.class), any(Bson.class), any());
    }

    // ==================== deleteProperties ====================

    @Test
    @DisplayName("deleteProperties — deletes global entries for user")
    void deleteProperties() throws Exception {
        when(collection.deleteMany(any(Bson.class))).thenReturn(mock(DeleteResult.class));
        store.deleteProperties(TEST_USER);
        verify(collection).deleteMany(any(Bson.class));
    }

    // ==================== upsert ====================

    @Test
    @DisplayName("upsert — returns upserted ID for new entry")
    void upsertNew() throws Exception {
        UpdateResult updateResult = mock(UpdateResult.class);
        when(updateResult.getUpsertedId()).thenReturn(new BsonObjectId(TEST_OID));
        when(collection.updateOne(any(Bson.class), any(Bson.class), any())).thenReturn(updateResult);

        UserMemoryEntry entry = new UserMemoryEntry(null, TEST_USER, "myKey", "myVal", "cat",
                Visibility.self, TEST_AGENT, List.of(), null, false, 0, null, null);

        String id = store.upsert(entry);
        assertEquals(TEST_OID.toHexString(), id);
    }

    @Test
    @DisplayName("upsert — returns existing ID for update")
    void upsertExisting() throws Exception {
        UpdateResult updateResult = mock(UpdateResult.class);
        when(updateResult.getUpsertedId()).thenReturn(null);
        when(collection.updateOne(any(Bson.class), any(Bson.class), any())).thenReturn(updateResult);

        Document existingDoc = new Document("_id", TEST_OID);
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(collection.find(any(Bson.class))).thenReturn(iterable);
        when(iterable.first()).thenReturn(existingDoc);

        UserMemoryEntry entry = new UserMemoryEntry(null, TEST_USER, "myKey", "myVal", "cat",
                Visibility.self, TEST_AGENT, List.of(), null, false, 0, null, null);

        String id = store.upsert(entry);
        assertEquals(TEST_OID.toHexString(), id);
    }

    @Test
    @DisplayName("upsert — global visibility logs cross-agent overwrite")
    void upsertGlobalCrossAgent() throws Exception {
        // Existing entry from a different agent
        Document existingDoc = new Document("_id", TEST_OID).append("sourceAgentId", "other-agent");
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(collection.find(any(Bson.class))).thenReturn(iterable);
        when(iterable.first()).thenReturn(existingDoc);

        UpdateResult updateResult = mock(UpdateResult.class);
        when(updateResult.getUpsertedId()).thenReturn(null);
        when(collection.updateOne(any(Bson.class), any(Bson.class), any())).thenReturn(updateResult);

        UserMemoryEntry entry = new UserMemoryEntry(null, TEST_USER, "myKey", "myVal", "cat",
                Visibility.global, TEST_AGENT, List.of(), null, false, 0, null, null);

        // Should not throw, just log
        assertDoesNotThrow(() -> store.upsert(entry));
    }

    // ==================== deleteEntry ====================

    @Test
    @DisplayName("deleteEntry — deletes by ObjectId")
    void deleteEntry() throws Exception {
        when(collection.deleteOne(any(Bson.class))).thenReturn(mock(DeleteResult.class));
        store.deleteEntry(TEST_OID.toHexString());
        verify(collection).deleteOne(any(Bson.class));
    }

    // ==================== findEntryById ====================

    @Test
    @DisplayName("findEntryById — returns entry when found")
    void findEntryByIdFound() throws Exception {
        Instant now = Instant.parse("2024-01-01T00:00:00Z");
        Document doc = createMemoryDoc(TEST_OID, "key1", "val1", Visibility.self, now);
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(collection.find(any(Bson.class))).thenReturn(iterable);
        when(iterable.first()).thenReturn(doc);

        Optional<UserMemoryEntry> result = store.findEntryById(TEST_OID.toHexString());
        assertTrue(result.isPresent());
        assertEquals("key1", result.get().key());
    }

    @Test
    @DisplayName("findEntryById — returns empty when not found")
    void findEntryByIdNotFound() throws Exception {
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(collection.find(any(Bson.class))).thenReturn(iterable);
        when(iterable.first()).thenReturn(null);

        Optional<UserMemoryEntry> result = store.findEntryById(TEST_OID.toHexString());
        assertFalse(result.isPresent());
    }

    // ==================== getVisibleEntries ====================

    @Test
    @DisplayName("getVisibleEntries — returns entries with most_recent ordering")
    void getVisibleEntriesRecentOrder() throws Exception {
        Instant now = Instant.parse("2024-01-01T00:00:00Z");
        Document doc = createMemoryDoc(TEST_OID, "key1", "val1", Visibility.self, now);

        FindIterable<Document> iterable = mock(FindIterable.class);
        when(collection.find(any(Bson.class))).thenReturn(iterable);
        when(iterable.sort(any())).thenReturn(iterable);
        when(iterable.limit(anyInt())).thenReturn(iterable);
        MongoCursor<Document> cursor = mock(MongoCursor.class);
        doReturn(cursor).when(iterable).iterator();
        when(cursor.hasNext()).thenReturn(true, false);
        when(cursor.next()).thenReturn(doc);

        List<UserMemoryEntry> result = store.getVisibleEntries(TEST_USER, TEST_AGENT, null, "most_recent", 10);
        assertEquals(1, result.size());
    }

    @Test
    @DisplayName("getVisibleEntries — most_accessed ordering increments access count in ONE batched write")
    void getVisibleEntriesMostAccessed() throws Exception {
        Instant now = Instant.parse("2024-01-01T00:00:00Z");
        Document doc = createMemoryDoc(TEST_OID, "key1", "val1", Visibility.self, now);

        FindIterable<Document> iterable = mock(FindIterable.class);
        when(collection.find(any(Bson.class))).thenReturn(iterable);
        when(iterable.sort(any())).thenReturn(iterable);
        when(iterable.limit(anyInt())).thenReturn(iterable);
        MongoCursor<Document> cursor = mock(MongoCursor.class);
        doReturn(cursor).when(iterable).iterator();
        when(cursor.hasNext()).thenReturn(true, false);
        when(cursor.next()).thenReturn(doc);
        when(collection.updateMany(any(Bson.class), any(Bson.class))).thenReturn(mock(UpdateResult.class));

        List<UserMemoryEntry> result = store.getVisibleEntries(TEST_USER, TEST_AGENT, null, "most_accessed", 10);
        assertEquals(1, result.size());
        verify(collection).updateMany(any(Bson.class), any(Bson.class));
        verify(collection, never()).updateOne(any(Bson.class), any(Bson.class));
    }

    // ==================== filterEntries ====================

    @Test
    @DisplayName("filterEntries — returns all entries when query is blank")
    void filterEntriesBlankQuery() throws Exception {
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(collection.find(any(Bson.class))).thenReturn(iterable);
        when(iterable.sort(any())).thenReturn(iterable);
        MongoCursor<Document> cursor = mock(MongoCursor.class);
        doReturn(cursor).when(iterable).iterator();
        when(cursor.hasNext()).thenReturn(false);

        List<UserMemoryEntry> result = store.filterEntries(TEST_USER, "");
        assertTrue(result.isEmpty());
    }

    // ==================== getEntriesByCategory ====================

    @Test
    @DisplayName("getEntriesByCategory — returns entries matching category")
    void getEntriesByCategory() throws Exception {
        Instant now = Instant.parse("2024-01-01T00:00:00Z");
        Document doc = createMemoryDoc(TEST_OID, "key1", "val1", Visibility.self, now);

        FindIterable<Document> iterable = mock(FindIterable.class);
        when(collection.find(any(Bson.class))).thenReturn(iterable);
        when(iterable.sort(any())).thenReturn(iterable);
        MongoCursor<Document> cursor = mock(MongoCursor.class);
        doReturn(cursor).when(iterable).iterator();
        when(cursor.hasNext()).thenReturn(true, false);
        when(cursor.next()).thenReturn(doc);

        List<UserMemoryEntry> result = store.getEntriesByCategory(TEST_USER, "preferences");
        assertEquals(1, result.size());
    }

    // ==================== getByKey ====================

    @Test
    @DisplayName("getByKey — returns entry when found")
    void getByKeyFound() throws Exception {
        Instant now = Instant.parse("2024-01-01T00:00:00Z");
        Document doc = createMemoryDoc(TEST_OID, "lang", "en", Visibility.global, now);
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(collection.find(any(Bson.class))).thenReturn(iterable);
        when(iterable.first()).thenReturn(doc);

        Optional<UserMemoryEntry> result = store.getByKey(TEST_USER, "lang");
        assertTrue(result.isPresent());
        assertEquals("lang", result.get().key());
    }

    // ==================== getAllEntries ====================

    @Test
    @DisplayName("getAllEntries — returns all entries for user")
    void getAllEntries() throws Exception {
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(collection.find(any(Bson.class))).thenReturn(iterable);
        when(iterable.sort(any())).thenReturn(iterable);
        MongoCursor<Document> cursor = mock(MongoCursor.class);
        doReturn(cursor).when(iterable).iterator();
        when(cursor.hasNext()).thenReturn(false);

        List<UserMemoryEntry> result = store.getAllEntries(TEST_USER);
        assertTrue(result.isEmpty());
    }

    // ==================== deleteAllForUser ====================

    @Test
    @DisplayName("deleteAllForUser — GDPR delete")
    void deleteAllForUser() throws Exception {
        DeleteResult deleteResult = mock(DeleteResult.class);
        when(deleteResult.getDeletedCount()).thenReturn(5L);
        when(collection.deleteMany(any(Bson.class))).thenReturn(deleteResult);

        store.deleteAllForUser(TEST_USER);
        verify(collection).deleteMany(any(Bson.class));
    }

    // ==================== countEntries ====================

    @Test
    @DisplayName("countEntries — returns count")
    void countEntries() throws Exception {
        when(collection.countDocuments(any(Bson.class))).thenReturn(42L);
        assertEquals(42L, store.countEntries(TEST_USER));
    }

    // ==================== deleteOlderThan ====================

    @Test
    @DisplayName("deleteOlderThan — retention cleanup excluding GDPR keys")
    void deleteOlderThan() throws Exception {
        DeleteResult deleteResult = mock(DeleteResult.class);
        when(deleteResult.getDeletedCount()).thenReturn(10L);
        when(collection.deleteMany(any(Bson.class))).thenReturn(deleteResult);

        long deleted = store.deleteOlderThan(30);
        assertEquals(10L, deleted);
    }

    // ==================== Helper ====================

    private Document createMemoryDoc(ObjectId oid, String key, Object value, Visibility vis, Instant timestamp) {
        return new Document("_id", oid)
                .append("userId", TEST_USER)
                .append("key", key)
                .append("value", value)
                .append("category", "preferences")
                .append("visibility", vis.name())
                .append("sourceAgentId", TEST_AGENT)
                .append("groupIds", List.of())
                .append("sourceConversationId", null)
                .append("conflicted", false)
                .append("accessCount", 0)
                .append("createdAt", timestamp.toString())
                .append("updatedAt", timestamp.toString());
    }

    // ==================== insertIfAbsent ====================

    @Test
    @DisplayName("insertIfAbsent — one upserting updateOne whose update is $setOnInsert only, so an existing value is never replaced")
    void insertIfAbsentNeverReplaces() throws Exception {
        UpdateResult updateResult = mock(UpdateResult.class);
        when(updateResult.getUpsertedId()).thenReturn(null); // an entry was already there
        when(collection.updateOne(any(Bson.class), any(Bson.class), any(UpdateOptions.class))).thenReturn(updateResult);

        String inserted = store.insertIfAbsent(new UserMemoryEntry(null, TEST_USER, "lang", "OLD-v5", "legacy", Visibility.global, null,
                List.of(), null, false, 0, null, null));

        assertNull(inserted, "an entry was already there");
        var update = ArgumentCaptor.forClass(Bson.class);
        var options = ArgumentCaptor.forClass(UpdateOptions.class);
        verify(collection).updateOne(any(Bson.class), update.capture(), options.capture());
        var json = update.getValue().toBsonDocument(BsonDocument.class, MongoClientSettings.getDefaultCodecRegistry());
        assertEquals(Set.of("$setOnInsert"), json.keySet(), json.toJson());
        assertTrue(options.getValue().isUpsert());
    }

    @Test
    @DisplayName("insertIfAbsent — refuses a reserved _gdpr_ key like upsert does, and never reaches the collection")
    void insertIfAbsentRefusesReservedKeys() {
        var reserved = new UserMemoryEntry(null, TEST_USER, "_gdpr_processing_restricted", "false", "legacy", Visibility.global, null,
                List.of(), null, false, 0, null, null);

        assertThrows(IUserMemoryStore.ReservedMemoryKeyException.class, () -> store.insertIfAbsent(reserved));
        verify(collection, never()).updateOne(any(Bson.class), any(Bson.class), any(UpdateOptions.class));
    }

    @Test
    @DisplayName("insertIfAbsent — reports an insert when the upsert created the document")
    void insertIfAbsentInserts() throws Exception {
        UpdateResult updateResult = mock(UpdateResult.class);
        when(updateResult.getUpsertedId()).thenReturn(new BsonObjectId(TEST_OID));
        when(collection.updateOne(any(Bson.class), any(Bson.class), any(UpdateOptions.class))).thenReturn(updateResult);

        assertEquals(TEST_OID.toHexString(),
                store.insertIfAbsent(new UserMemoryEntry(null, TEST_USER, "lang", "de", "legacy", Visibility.global, null, List.of(), null,
                        false, 0, null, null)));
    }

    // === Compare-and-set writes (Dream must not lose a concurrent update) ===

    private static UserMemoryEntry consolidated() {
        return new UserMemoryEntry(null, "user-1", "coffee", "black, no sugar", "preference", Visibility.self, "agent-1", List.of(),
                "dream-consolidation", false, 0, Instant.now(), Instant.now());
    }

    @Test
    @DisplayName("deleteEntryIfUnchanged — one conditional deleteOne on id AND the updatedAt that was read")
    void deleteEntryIfUnchanged_isConditionalOnUpdatedAt() throws Exception {
        String id = new ObjectId().toHexString();
        Instant readAt = Instant.parse("2026-10-01T10:00:00.123456Z");
        DeleteResult deleted = mock(DeleteResult.class);
        when(deleted.getDeletedCount()).thenReturn(1L, 0L);
        when(collection.deleteOne(any(Bson.class))).thenReturn(deleted);

        assertTrue(store.deleteEntryIfUnchanged(id, readAt));
        assertFalse(store.deleteEntryIfUnchanged(id, readAt), "a row written since is not deleted");

        ArgumentCaptor<Bson> filter = ArgumentCaptor.forClass(Bson.class);
        verify(collection, times(2)).deleteOne(filter.capture());
        String json = filter.getValue().toBsonDocument(BsonDocument.class, MongoClientSettings.getDefaultCodecRegistry()).toJson();
        assertTrue(json.contains(id), json);
        assertTrue(json.contains("\"updatedAt\": \"2026-10-01T10:00:00.123456Z\""), json);
        verify(collection, never()).deleteOne(eq(new Document("_id", new ObjectId(id))));
    }

    @Test
    @DisplayName("replaceIfUnchanged — overwrites the value only while updatedAt is the one that was read")
    void replaceIfUnchanged_isConditionalOnUpdatedAt() throws Exception {
        String id = new ObjectId().toHexString();
        Instant readAt = Instant.parse("2026-10-01T10:00:00Z");
        UpdateResult result = mock(UpdateResult.class);
        when(result.getModifiedCount()).thenReturn(0L);
        when(collection.updateOne(any(Bson.class), any(Bson.class))).thenReturn(result);

        assertFalse(store.replaceIfUnchanged(id, consolidated(), readAt));

        ArgumentCaptor<Bson> filter = ArgumentCaptor.forClass(Bson.class);
        verify(collection).updateOne(filter.capture(), any(Bson.class));
        String json = filter.getValue().toBsonDocument(BsonDocument.class, MongoClientSettings.getDefaultCodecRegistry()).toJson();
        assertTrue(json.contains("\"updatedAt\": \"2026-10-01T10:00:00Z\""), json);
        verify(collection, never()).updateOne(any(Bson.class), any(Bson.class), any(UpdateOptions.class));
    }

    @Test
    @DisplayName("replaceIfUnchanged — refuses a reserved key like upsert")
    void replaceIfUnchanged_refusesReservedKeys() {
        var reserved = new UserMemoryEntry(null, "user-1", "_gdpr_processing_restricted", true, "gdpr", Visibility.global, null, List.of(),
                null, false, 0, Instant.now(), Instant.now());
        assertThrows(IUserMemoryStore.ReservedMemoryKeyException.class,
                () -> store.replaceIfUnchanged(new ObjectId().toHexString(), reserved, Instant.now()));
    }

    // ==================== the group's entries ====================

    private FindIterable<Document> oneDocument(Document doc) {
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(collection.find(any(Bson.class))).thenReturn(iterable);
        when(iterable.sort(any())).thenReturn(iterable);
        when(iterable.limit(anyInt())).thenReturn(iterable);
        MongoCursor<Document> cursor = mock(MongoCursor.class);
        doReturn(cursor).when(iterable).iterator();
        when(cursor.hasNext()).thenReturn(true, false);
        when(cursor.next()).thenReturn(doc);
        return iterable;
    }

    @ParameterizedTest
    @ValueSource(strings = {"note", "", "   "})
    @DisplayName("searchGroupEntries — one bounded page, a blank query included, and no access count is raised")
    void searchGroupEntriesIsBoundedAndCountsNothing(String query) throws Exception {
        FindIterable<Document> iterable = oneDocument(
                createMemoryDoc(TEST_OID, "team_note", "val1", Visibility.group, Instant.parse("2024-01-01T00:00:00Z")));

        List<UserMemoryEntry> result = store.searchGroupEntries(TEST_USER, TEST_AGENT, List.of("g1"), query, false, false);

        assertEquals(1, result.size());
        verify(iterable).limit(IUserMemoryStore.MAX_FILTER_RESULTS);
        verify(collection, never()).updateMany(any(Bson.class), any(Bson.class));
        verify(collection, never()).updateOne(any(Bson.class), any(Bson.class));
    }

    @Test
    @DisplayName("searchGroupEntries — a query without a letter or digit matches nothing and asks nothing; no groups: nothing")
    void searchGroupEntriesWithoutATermOrAGroup() throws Exception {
        clearInvocations(collection);

        assertTrue(store.searchGroupEntries(TEST_USER, TEST_AGENT, List.of("g1"), "?!", false, false).isEmpty());
        assertTrue(store.searchGroupEntries(TEST_USER, TEST_AGENT, List.of(), "note", false, false).isEmpty());
        assertTrue(store.getGroupEntries(TEST_USER, TEST_AGENT, null, "most_accessed", 10, false, false).isEmpty());

        verifyNoInteractions(collection);
    }

    @Test
    @DisplayName("getGroupEntries — most_accessed keeps its two-query window over the group's entries and counts only what it returned")
    void getGroupEntriesMostAccessedKeepsTheWindow() throws Exception {
        FindIterable<Document> iterable = oneDocument(
                createMemoryDoc(TEST_OID, "team_note", "val1", Visibility.group, Instant.parse("2024-01-01T00:00:00Z")));
        when(collection.updateMany(any(Bson.class), any(Bson.class))).thenReturn(mock(UpdateResult.class));

        List<UserMemoryEntry> result = store.getGroupEntries(TEST_USER, TEST_AGENT, List.of("g1"), "most_accessed", 10, false, false);

        assertEquals(1, result.size());
        // The access query and the reserved recency query, each with a limit of its
        // own: never unbounded.
        var window = RecallWindow.forMaxEntries(10);
        verify(iterable).limit(window.accessSlots());
        verify(iterable).limit(window.recencySlots());
        ArgumentCaptor<Bson> filters = ArgumentCaptor.forClass(Bson.class);
        verify(collection, times(2)).find(filters.capture());
        for (Bson filter : filters.getAllValues()) {
            String json = filter.toBsonDocument(BsonDocument.class, MongoClientSettings.getDefaultCodecRegistry()).toJson();
            assertTrue(json.contains("{\"visibility\": \"group\"}"), json);
        }
        verify(collection).updateMany(any(Bson.class), any(Bson.class));
    }
}
