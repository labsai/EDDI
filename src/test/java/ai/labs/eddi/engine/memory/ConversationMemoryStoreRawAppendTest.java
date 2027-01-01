/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory;

import ai.labs.eddi.configs.properties.model.Property;
import ai.labs.eddi.datastore.bootstrap.PersistenceModule;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.perf.ConversationCorpus;
import com.mongodb.ReadPreference;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import org.bson.BsonArray;
import org.bson.BsonBinaryWriter;
import org.bson.BsonDocument;
import org.bson.BsonInt32;
import org.bson.BsonInvalidOperationException;
import org.bson.BsonNull;
import org.bson.BsonString;
import org.bson.Document;
import org.bson.RawBsonDocument;
import org.bson.codecs.BsonDocumentCodec;
import org.bson.codecs.configuration.CodecRegistry;
import org.bson.io.BasicOutputBuffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static ai.labs.eddi.engine.memory.ConversationMemoryUtilities.convertConversationMemory;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The append's update is cut out of the snapshot's encoded bytes instead of
 * being built from a decoded tree. The server must receive exactly the update
 * it received before, so the document after the append is byte-for-byte the
 * same: this compares the wire bytes of both updates, and the tail size the
 * merged retry re-checks, over realistic conversations and the edge shapes
 * ($unset of cleared fields, a fenced write, a multi-step tail).
 */
@SuppressWarnings("unchecked")
class ConversationMemoryStoreRawAppendTest {

    private CodecRegistry registry;
    private ConversationMemoryStore store;

    @BeforeEach
    void setUp() {
        registry = PersistenceModule.createCodecRegistry(PersistenceModule.createBsonObjectMapper());
        MongoDatabase database = mock(MongoDatabase.class);
        when(database.withReadPreference(ReadPreference.primary())).thenReturn(database);
        MongoCollection<Document> documents = mock(MongoCollection.class);
        MongoCollection<ConversationMemorySnapshot> objects = mock(MongoCollection.class);
        when(database.getCollection("conversationmemories", Document.class)).thenReturn(documents);
        when(database.getCollection("conversationmemories", ConversationMemorySnapshot.class)).thenReturn(objects);
        when(objects.getCodecRegistry()).thenReturn(registry);
        store = new ConversationMemoryStore(database);
    }

    record Shape(String name, int steps, int baseline, Long fenceToken, Consumer<ConversationMemorySnapshot> edit) {
        @Override
        public String toString() {
            return name;
        }
    }

    static Stream<Shape> shapes() {
        return Stream.of(
                new Shape("one new step of ten", 10, 9, null, s -> {
                }),
                new Shape("one new step of eighty", 80, 79, null, s -> {
                }),
                new Shape("three new steps", 12, 9, null, s -> {
                }),
                new Shape("fenced write", 10, 9, 7L, s -> {
                }),
                new Shape("HITL bookmark set", 4, 3, null, s -> {
                    s.setConversationState(ConversationState.AWAITING_HUMAN);
                    s.setHitlPauseReason("approval needed");
                    s.setHitlPausedAt(Instant.parse("2026-12-16T10:15:30.123Z"));
                    s.setEndReason("none");
                }),
                new Shape("cleared fields are unset", 3, 2, 3L, s -> {
                    s.setUserId(null);
                    s.setOrigin(null);
                    s.getConversationProperties().clear();
                    s.getPendingLongTermWrites().clear();
                }),
                new Shape("non-ASCII names and values, supplementary characters", 4, 3, null, s -> {
                    s.getConversationProperties().put("gr\u00f6\u00dfe-\ud83d\ude00",
                            new Property("gr\u00f6\u00dfe-\ud83d\ude00", "\u043a\u043b\u044e\u0447 \ud834\udd1e \u4e2d\u6587",
                                    Property.Scope.conversation));
                    s.getConversationOutputs().getLast().put("\u043a\u043b\u044e\u0447-\ud834\udd1e", "\ud83d\ude00 caf\u00e9");
                    s.setUserId("\u00fcser-\ud83d\udc4d");
                }));
    }

    @Test
    @DisplayName("a missing or non-array step/output element fails as BsonDocument.getArray failed on the tree")
    void missingAndNonArrayTails() {
        var arrays = new BsonDocument("schemaVersion", new BsonInt32(3)).append("conversationSteps", new BsonArray())
                .append("conversationOutputs", new BsonArray());
        for (String key : List.of("conversationSteps", "conversationOutputs")) {
            var missing = arrays.clone();
            missing.remove(key);
            assertSameFailure(missing);
            var notArray = arrays.clone();
            notArray.put(key, BsonNull.VALUE);
            assertSameFailure(notArray);
            var document = arrays.clone();
            document.put(key, new BsonDocument("0", new BsonString("x")));
            assertSameFailure(document);
        }
    }

    private static void assertSameFailure(BsonDocument encoded) {
        var tree = assertThrows(BsonInvalidOperationException.class, () -> ConversationMemoryStore.treeAppendUpdate(encoded, null));
        var raw = assertThrows(BsonInvalidOperationException.class,
                () -> ConversationMemoryStore.rawAppendUpdate(new RawBsonDocument(encoded, new BsonDocumentCodec()), null));
        assertEquals(tree.getMessage(), raw.getMessage(), encoded.toJson());
    }

    @Test
    @DisplayName("a top-level key encoded twice fails in the store, naming the key, instead of at the server")
    void duplicateTopLevelKey() {
        BasicOutputBuffer out = new BasicOutputBuffer();
        try (BsonBinaryWriter writer = new BsonBinaryWriter(out)) {
            writer.writeStartDocument();
            writer.writeString("userId", "first");
            writer.writeStartArray("conversationSteps");
            writer.writeEndArray();
            writer.writeStartArray("conversationOutputs");
            writer.writeEndArray();
            writer.writeString("userId", "second");
            writer.writeEndDocument();
        }
        var raw = new RawBsonDocument(out.toByteArray());
        var failure = assertThrows(IllegalStateException.class, () -> ConversationMemoryStore.rawAppendUpdate(raw, null));
        assertTrue(failure.getMessage().contains("'userId'"), failure.getMessage());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("shapes")
    @DisplayName("the raw update is byte-for-byte the update built from the tree, and the tail size matches")
    void rawUpdateEqualsTreeUpdate(Shape shape) {
        var memory = ConversationCorpus.memory(shape.steps(), shape.steps());
        memory.setPersistedStepCount(shape.baseline());
        ConversationMemorySnapshot snapshot = convertConversationMemory(memory);
        snapshot.setFenceToken(shape.fenceToken());
        shape.edit().accept(snapshot);

        BsonDocument tree = store.encodeWithTailOnly(snapshot, shape.baseline());
        BsonDocument treeUpdate = ConversationMemoryStore.treeAppendUpdate(tree, shape.fenceToken()).toBsonDocument(BsonDocument.class,
                registry);
        var raw = ConversationMemoryStore.rawAppendUpdate(store.encodeWithTailOnlyRaw(snapshot, shape.baseline()), shape.fenceToken());

        assertArrayEquals(bytes(new RawBsonDocument(treeUpdate, new BsonDocumentCodec(registry))), bytes(raw.update()),
                () -> "tree: " + treeUpdate.toJson() + "\nraw:  " + raw.update().toJson());
        assertEquals(ConversationMemoryStore.treeTailBytes(tree), raw.tailBytes());
        // The snapshot is left as it was given.
        assertEquals(shape.steps(), snapshot.getConversationSteps().size());
        assertEquals(shape.steps(), snapshot.getConversationOutputs().size());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("shapes")
    @DisplayName("the update unsets exactly the top-level keys the encoding left out")
    void unsetsTheOmittedKeys(Shape shape) {
        var memory = ConversationCorpus.memory(shape.steps(), 1);
        memory.setPersistedStepCount(shape.baseline());
        ConversationMemorySnapshot snapshot = convertConversationMemory(memory);
        shape.edit().accept(snapshot);
        var raw = ConversationMemoryStore.rawAppendUpdate(store.encodeWithTailOnlyRaw(snapshot, shape.baseline()), shape.fenceToken());
        BsonDocument tree = store.encodeWithTailOnly(snapshot, shape.baseline());
        List<String> expected = ConversationMemorySnapshot.TOP_LEVEL_KEYS.stream()
                .filter(key -> !tree.containsKey(key))
                .filter(key -> !List.of("_id", "_rev", "_histRev", "_fence", "conversationSteps", "conversationOutputs",
                        // Only ever set, never unset: see IConversationMemoryStore#markA2aPeer.
                        "a2aPeer",
                        // Only a withdrawal writes it: see
                        // IConversationMemoryStore#withdrawContinuations.
                        "continuationWithdrawal").contains(key))
                .toList();
        BsonDocument unset = raw.update().containsKey("$unset") ? raw.update().getDocument("$unset") : new BsonDocument();
        assertEquals(expected, List.copyOf(unset.keySet()));
    }

    private static byte[] bytes(RawBsonDocument document) {
        ByteBuffer buffer = document.getByteBuffer().asNIO();
        byte[] bytes = new byte[buffer.remaining()];
        buffer.get(bytes);
        return Arrays.copyOf(bytes, bytes.length);
    }
}
