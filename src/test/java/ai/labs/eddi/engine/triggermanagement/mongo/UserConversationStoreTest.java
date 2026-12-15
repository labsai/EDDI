/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.triggermanagement.mongo;

import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.IResourceStore.ResourceAlreadyExistsException;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.triggermanagement.model.UserConversation;
import com.mongodb.MongoWriteException;
import com.mongodb.ReadPreference;
import com.mongodb.ServerAddress;
import com.mongodb.WriteError;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.result.DeleteResult;
import com.mongodb.client.result.UpdateResult;
import org.bson.BsonDocument;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SuppressWarnings("unchecked")
class UserConversationStoreTest {

    private MongoCollection<Document> collection;
    private IDocumentBuilder documentBuilder;
    private IJsonSerialization jsonSerialization;
    private UserConversationStore store;

    @BeforeEach
    void setUp() throws Exception {
        MongoDatabase database = mock(MongoDatabase.class);
        collection = mock(MongoCollection.class);
        documentBuilder = mock(IDocumentBuilder.class);
        jsonSerialization = mock(IJsonSerialization.class);

        when(database.getCollection("userconversations")).thenReturn(collection);
        // The claim path reads the primary; in these tests it is the same collection.
        lenient().when(collection.withReadPreference(ReadPreference.primary())).thenReturn(collection);
        store = new UserConversationStore(database, jsonSerialization, documentBuilder);
    }

    @Test
    @DisplayName("constructor — creates an index on conversationId (backs the reverse HITL-resume lookup)")
    void constructorCreatesConversationIdIndex() {
        // readUserConversationByConversationId queries by conversationId alone;
        // without a dedicated index, every reverse lookup after a HITL resume is a
        // full collection scan.
        verify(collection).createIndex(eq(Indexes.ascending("conversationId")));
    }

    // ==================== readUserConversation ====================

    @Test
    @DisplayName("readUserConversation — returns conversation when found")
    void readUserConversationFound() throws Exception {
        Document doc = new Document("intent", "greeting").append("userId", "user-1");
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(collection.find(any(Document.class))).thenReturn(iterable);
        when(iterable.first()).thenReturn(doc);

        UserConversation expected = new UserConversation("greeting", "user-1",
                Deployment.Environment.production, "agent-1", "conv-1");
        when(documentBuilder.build(doc, UserConversation.class)).thenReturn(expected);

        UserConversation result = store.readUserConversation("greeting", "user-1");
        assertNotNull(result);
        assertEquals("greeting", result.getIntent());
    }

    /**
     * The claim path decides on this read whether to end a conversation, so it must
     * not come from a lagging secondary (the client reads the nearest member).
     */
    @Test
    @DisplayName("readUserConversationFromPrimary — reads with primary read preference")
    void readUserConversationFromPrimaryReadsThePrimary() throws Exception {
        MongoCollection<Document> primary = mock(MongoCollection.class);
        when(collection.withReadPreference(ReadPreference.primary())).thenReturn(primary);
        Document doc = new Document("intent", "greeting").append("userId", "user-1");
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(primary.find(any(Document.class))).thenReturn(iterable);
        when(iterable.first()).thenReturn(doc);
        UserConversation expected = new UserConversation("greeting", "user-1", Deployment.Environment.production, "agent-1", "conv-1");
        when(documentBuilder.build(doc, UserConversation.class)).thenReturn(expected);

        assertSame(expected, store.readUserConversationFromPrimary("greeting", "user-1"));
        verify(collection, never()).find(any(Document.class));
    }

    @Test
    @DisplayName("readUserConversation — returns null when not found")
    void readUserConversationNotFound() throws Exception {
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(collection.find(any(Document.class))).thenReturn(iterable);
        when(iterable.first()).thenReturn(null);

        assertNull(store.readUserConversation("missing", "user-1"));
    }

    // ==================== createUserConversation ====================

    @Test
    @DisplayName("createUserConversation — creates when no existing")
    void createUserConversationNew() throws Exception {
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(collection.find(any(Document.class))).thenReturn(iterable);
        when(iterable.first()).thenReturn(null);

        when(jsonSerialization.serialize(any())).thenReturn("{}");
        when(jsonSerialization.deserialize("{}", Document.class)).thenReturn(new Document());

        UserConversation uc = new UserConversation("greeting", "user-1",
                Deployment.Environment.production, "agent-1", "conv-1");

        assertDoesNotThrow(() -> store.createUserConversation(uc));
        verify(collection).insertOne(any(Document.class));
    }

    @Test
    @DisplayName("createUserConversation — throws ResourceAlreadyExistsException when existing")
    void createUserConversationDuplicate() {
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(collection.find(any(Document.class))).thenReturn(iterable);
        when(iterable.first()).thenReturn(new Document("intent", "greeting"));

        UserConversation uc = new UserConversation("greeting", "user-1",
                Deployment.Environment.production, "agent-1", "conv-1");

        assertThrows(ResourceAlreadyExistsException.class, () -> store.createUserConversation(uc));
    }

    // ==================== deleteUserConversation ====================

    @Test
    @DisplayName("deleteUserConversation — deletes by intent and userId")
    void deleteUserConversation() {
        when(collection.deleteOne(any(Document.class))).thenReturn(mock(DeleteResult.class));
        store.deleteUserConversation("greeting", "user-1");
        verify(collection).deleteOne(any(Document.class));
    }

    /**
     * The read-then-insert is not atomic: a concurrent create for the same key
     * lands in between and the unique index rejects this insert. Callers resolve a
     * create race on ResourceAlreadyExistsException; a raw MongoWriteException
     * failed the turn instead.
     */
    @Test
    @DisplayName("createUserConversation — a duplicate-key insert is reported as already existing")
    void createUserConversationDuplicateKeyRace() throws Exception {
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(collection.find(any(Document.class))).thenReturn(iterable);
        when(iterable.first()).thenReturn(null);
        when(jsonSerialization.serialize(any())).thenReturn("{}");
        when(jsonSerialization.deserialize("{}", Document.class)).thenReturn(new Document());
        doThrow(new MongoWriteException(new WriteError(11000, "E11000 duplicate key error", new BsonDocument()), new ServerAddress()))
                .when(collection).insertOne(any(Document.class));

        UserConversation uc = new UserConversation("greeting", "user-1",
                Deployment.Environment.production, "agent-1", "conv-1");

        assertThrows(ResourceAlreadyExistsException.class, () -> store.createUserConversation(uc));
    }

    @Test
    @DisplayName("createUserConversation — any other write error still propagates")
    void createUserConversationOtherWriteError() throws Exception {
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(collection.find(any(Document.class))).thenReturn(iterable);
        when(iterable.first()).thenReturn(null);
        when(jsonSerialization.serialize(any())).thenReturn("{}");
        when(jsonSerialization.deserialize("{}", Document.class)).thenReturn(new Document());
        doThrow(new MongoWriteException(new WriteError(2, "bad value", new BsonDocument()), new ServerAddress()))
                .when(collection).insertOne(any(Document.class));

        UserConversation uc = new UserConversation("greeting", "user-1",
                Deployment.Environment.production, "agent-1", "conv-1");

        assertThrows(MongoWriteException.class, () -> store.createUserConversation(uc));
    }

    // ==================== createOrAdopt ====================

    /** The insert path's serialization, stubbed so insertOne is reached. */
    private void givenInsertableDocument() throws Exception {
        when(jsonSerialization.serialize(any())).thenReturn("{}");
        when(jsonSerialization.deserialize("{}", Document.class)).thenReturn(new Document());
    }

    @Test
    @DisplayName("createOrAdopt — no conflict: the candidate is stored and returned")
    void createOrAdoptStoresTheCandidate() throws Exception {
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(collection.find(any(Document.class))).thenReturn(iterable);
        when(iterable.first()).thenReturn(null);
        givenInsertableDocument();
        UserConversation candidate = new UserConversation("greeting", "user-1", Deployment.Environment.production, "agent-1", "conv-own");

        assertSame(candidate, store.createOrAdopt(candidate));
        verify(collection).insertOne(any(Document.class));
    }

    /**
     * Two first messages race: both read no mapping, the other insert lands first
     * and the unique index rejects this one. The loser gets the stored mapping
     * back, so both talk to one conversation.
     */
    @Test
    @DisplayName("createOrAdopt — duplicate key: the mapping that won is returned")
    void createOrAdoptAdoptsTheWinnerOnDuplicateKey() throws Exception {
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(collection.find(any(Document.class))).thenReturn(iterable);
        Document winnerDoc = new Document("intent", "greeting").append("userId", "user-1");
        // The pre-insert read still sees nothing; the read after the collision sees the
        // winner.
        when(iterable.first()).thenReturn(null).thenReturn(winnerDoc);
        givenInsertableDocument();
        doThrow(new MongoWriteException(new WriteError(11000, "E11000 duplicate key error", new BsonDocument()), new ServerAddress()))
                .when(collection).insertOne(any(Document.class));
        UserConversation winner = new UserConversation("greeting", "user-1", Deployment.Environment.production, "agent-1", "conv-winner");
        when(documentBuilder.build(winnerDoc, UserConversation.class)).thenReturn(winner);

        UserConversation result = store.createOrAdopt(
                new UserConversation("greeting", "user-1", Deployment.Environment.production, "agent-1", "conv-own"));

        assertSame(winner, result);
    }

    @Test
    @DisplayName("createOrAdopt — the winner is gone again before it can be read: a store error, not null")
    void createOrAdoptFailsWhenTheWinnerVanished() throws Exception {
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(collection.find(any(Document.class))).thenReturn(iterable);
        when(iterable.first()).thenReturn(null);
        givenInsertableDocument();
        doThrow(new MongoWriteException(new WriteError(11000, "E11000 duplicate key error", new BsonDocument()), new ServerAddress()))
                .when(collection).insertOne(any(Document.class));

        assertThrows(IResourceStore.ResourceStoreException.class, () -> store.createOrAdopt(
                new UserConversation("greeting", "user-1", Deployment.Environment.production, "agent-1", "conv-own")));
    }

    // ==================== confirmThreadParticipation ====================

    @Test
    @DisplayName("confirmThreadParticipation — one update that unsets the marker, only on a marked mapping")
    void confirmThreadParticipationUnsetsTheMarker() throws Exception {
        UpdateResult result = mock(UpdateResult.class);
        when(result.getModifiedCount()).thenReturn(1L);
        when(collection.updateOne(any(Document.class), any(Document.class))).thenReturn(result);

        assertTrue(store.confirmThreadParticipation("channel:slack:C1:a:1.1", "user-1"));

        ArgumentCaptor<Document> filter = ArgumentCaptor.forClass(Document.class);
        ArgumentCaptor<Document> update = ArgumentCaptor.forClass(Document.class);
        verify(collection).updateOne(filter.capture(), update.capture());
        assertEquals(new Document("intent", "channel:slack:C1:a:1.1").append("userId", "user-1").append("silentObserver", true),
                filter.getValue());
        assertEquals(new Document("$unset", new Document("silentObserver", "")), update.getValue());
        verify(collection, never()).deleteOne(any(Document.class));
    }

    @Test
    @DisplayName("confirmThreadParticipation — reports false when no marked mapping matched")
    void confirmThreadParticipationNoMatch() throws Exception {
        UpdateResult result = mock(UpdateResult.class);
        when(result.getModifiedCount()).thenReturn(0L);
        when(collection.updateOne(any(Document.class), any(Document.class))).thenReturn(result);

        assertFalse(store.confirmThreadParticipation("channel:slack:C1:a:1.1", "user-1"));
    }

    // ==================== deleteUserConversationIfMatches ====================

    @Test
    @DisplayName("deleteUserConversationIfMatches — filters on the conversation id as well as the key")
    void deleteIfMatchesFiltersOnConversationId() throws Exception {
        DeleteResult deleteResult = mock(DeleteResult.class);
        when(deleteResult.getDeletedCount()).thenReturn(1L);
        when(collection.deleteOne(any(Document.class))).thenReturn(deleteResult);

        assertTrue(store.deleteUserConversationIfMatches("greeting", "user-1", "conv-ended"));

        ArgumentCaptor<Document> filter = ArgumentCaptor.forClass(Document.class);
        verify(collection).deleteOne(filter.capture());
        assertEquals(new Document("intent", "greeting").append("userId", "user-1").append("conversationId", "conv-ended"),
                filter.getValue());
    }

    @Test
    @DisplayName("deleteUserConversationIfMatches — reports false when the mapping names another conversation")
    void deleteIfMatchesNoMatch() throws Exception {
        DeleteResult deleteResult = mock(DeleteResult.class);
        when(deleteResult.getDeletedCount()).thenReturn(0L);
        when(collection.deleteOne(any(Document.class))).thenReturn(deleteResult);

        assertFalse(store.deleteUserConversationIfMatches("greeting", "user-1", "conv-ended"));
    }

    @Test
    @DisplayName("deleteUserConversationIfMatches — a driver failure is a ResourceStoreException")
    void deleteIfMatchesWrapsFailure() {
        when(collection.deleteOne(any(Document.class))).thenThrow(new IllegalStateException("down"));

        assertThrows(IResourceStore.ResourceStoreException.class,
                () -> store.deleteUserConversationIfMatches("greeting", "user-1", "conv-ended"));
    }

    // ==================== deleteAllForUser ====================

    @Test
    @DisplayName("deleteAllForUser — returns deleted count")
    void deleteAllForUser() {
        DeleteResult deleteResult = mock(DeleteResult.class);
        when(deleteResult.getDeletedCount()).thenReturn(3L);
        when(collection.deleteMany(any(Document.class))).thenReturn(deleteResult);

        assertEquals(3L, store.deleteAllForUser("user-1"));
    }

    // ==================== getAllForUser ====================

    @Test
    @DisplayName("getAllForUser — returns all conversations for user")
    void getAllForUser() throws Exception {
        Document doc = new Document("intent", "greeting").append("userId", "user-1");
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(collection.find(any(Document.class))).thenReturn(iterable);

        UserConversation uc = new UserConversation("greeting", "user-1",
                Deployment.Environment.production, "agent-1", "conv-1");
        when(documentBuilder.build(any(Document.class), eq(UserConversation.class))).thenReturn(uc);

        doAnswer(inv -> {
            Consumer<Document> consumer = inv.getArgument(0);
            consumer.accept(doc);
            return null;
        }).when(iterable).forEach(any(Consumer.class));

        List<UserConversation> result = store.getAllForUser("user-1");
        assertEquals(1, result.size());
    }

    @Test
    @DisplayName("getAllForUser — wraps IOException in ResourceStoreException")
    void getAllForUserError() throws Exception {
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(collection.find(any(Document.class))).thenReturn(iterable);

        when(documentBuilder.build(any(Document.class), eq(UserConversation.class)))
                .thenThrow(new IOException("parse fail"));

        doAnswer(inv -> {
            Consumer<Document> consumer = inv.getArgument(0);
            consumer.accept(new Document());
            return null;
        }).when(iterable).forEach(any(Consumer.class));

        assertThrows(IResourceStore.ResourceStoreException.class, () -> store.getAllForUser("user-1"));
    }
}
