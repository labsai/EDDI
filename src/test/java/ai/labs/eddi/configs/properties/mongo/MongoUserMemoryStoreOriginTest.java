/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.properties.mongo;

import ai.labs.eddi.configs.properties.model.Properties;
import ai.labs.eddi.configs.properties.model.Property.Visibility;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import com.mongodb.MongoClientSettings;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.result.UpdateResult;
import org.bson.BsonDocument;
import org.bson.BsonObjectId;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The origin taint of a memory entry on MongoDB: every value write records its
 * writer's taint, and an untainted reader's recall leaves tainted entries out
 * in the query.
 */
@SuppressWarnings("unchecked")
@DisplayName("MongoUserMemoryStore — entry origin")
class MongoUserMemoryStoreOriginTest {

    private static final ObjectId OID = new ObjectId("aabbccddeeff112233445566");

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

    private static String render(Bson bson) {
        return bson.toBsonDocument(BsonDocument.class, MongoClientSettings.getDefaultCodecRegistry()).toJson();
    }

    private static UserMemoryEntry entry(String origin) {
        return new UserMemoryEntry(null, "user-1", "lang", "de", "fact", Visibility.self, "agent-1", List.of(), "conv-1", false, 0, null, null)
                .withOrigin(origin);
    }

    private String lastUpdate() {
        var update = ArgumentCaptor.forClass(Bson.class);
        verify(collection, atLeastOnce()).updateOne(any(Bson.class), update.capture(), any(UpdateOptions.class));
        return render(update.getValue());
    }

    @Test
    @DisplayName("a tainted write records its origin; an untainted one clears it")
    void upsertRecordsTheWritersOrigin() throws Exception {
        when(collection.updateOne(any(Bson.class), any(Bson.class), any(UpdateOptions.class)))
                .thenReturn(UpdateResult.acknowledged(0, 0L, new BsonObjectId(OID)));

        store.upsert(entry("email"));
        assertTrue(lastUpdate().contains("\"origin\": \"email\""), lastUpdate());

        store.upsert(entry(null));
        assertTrue(lastUpdate().contains("\"origin\": null"), "an untainted rewrite clears the taint: " + lastUpdate());
    }

    @Test
    @DisplayName("insertIfAbsent records the origin of the inserted entry")
    void insertIfAbsentRecordsTheOrigin() throws Exception {
        when(collection.updateOne(any(Bson.class), any(Bson.class), any(UpdateOptions.class)))
                .thenReturn(UpdateResult.acknowledged(0, 0L, new BsonObjectId(OID)));

        store.insertIfAbsent(entry("email"));

        assertTrue(lastUpdate().contains("\"origin\": \"email\""), lastUpdate());
    }

    @Test
    @DisplayName("the flat property merge records the writer's origin")
    void mergePropertiesRecordsTheOrigin() throws Exception {
        var properties = new Properties();
        properties.put("lang", "de");

        store.mergeProperties("user-1", properties, "email");
        assertTrue(lastUpdate().contains("\"origin\": \"email\""), lastUpdate());

        store.mergeProperties("user-1", properties);
        assertTrue(lastUpdate().contains("\"origin\": null"), lastUpdate());
    }

    @Test
    @DisplayName("an untainted recall leaves tainted entries out in the query; a tainted one reads them all")
    void recallFiltersByOriginInTheQuery() {
        Bson visibility = Filters.eq("userId", "user-1");

        String untainted = render(MongoUserMemoryStore.withOriginFilter(visibility, false));
        assertTrue(untainted.contains("\"origin\": null"), untainted);

        String tainted = render(MongoUserMemoryStore.withOriginFilter(visibility, true));
        assertFalse(tainted.contains("origin"), tainted);
    }

    @Test
    @DisplayName("a stored origin reads back; one of an unexpected type reads as tainted, never as untainted or a failure")
    void storedOriginReadsBack() throws Exception {
        FindIterable<Document> found = mock(FindIterable.class);
        when(collection.find(any(Bson.class))).thenReturn(found);
        var doc = new Document("_id", OID).append("userId", "user-1").append("key", "lang").append("value", "de")
                .append("visibility", "self").append("updatedAt", Instant.EPOCH.toString()).append("origin", true);
        when(found.first()).thenReturn(doc);

        UserMemoryEntry read = store.findEntryById(OID.toHexString()).orElseThrow();
        assertTrue(read.isTainted());
        assertEquals("true", read.origin());

        doc.remove("origin");
        assertNull(store.findEntryById(OID.toHexString()).orElseThrow().origin(), "an entry stored before origins is untainted");
    }
}
