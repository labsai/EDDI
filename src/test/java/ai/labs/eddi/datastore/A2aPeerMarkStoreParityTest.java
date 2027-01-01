/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore;

import ai.labs.eddi.datastore.mongo.MongoTestBase;
import ai.labs.eddi.datastore.mongo.codec.JacksonProvider;
import ai.labs.eddi.datastore.postgres.PostgresConversationMemoryStore;
import ai.labs.eddi.datastore.postgres.PostgresTestBase;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.ConversationMemoryStore;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.datastore.serialization.SerializationCustomizer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import de.undercouch.bson4jackson.BsonFactory;
import de.undercouch.bson4jackson.BsonParser;
import org.bson.codecs.RawBsonDocumentCodec;
import org.bson.codecs.configuration.CodecRegistries;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import java.util.function.Supplier;
import java.util.stream.Stream;
import static ai.labs.eddi.engine.memory.ConversationMemoryUtilities.convertConversationMemory;
import static ai.labs.eddi.engine.memory.ConversationMemoryUtilities.convertConversationMemorySnapshot;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The A2A peer mark on both conversation stores: set ahead of the peer's turn
 * by a narrow write, and kept by every later write of a snapshot loaded before
 * it.
 */
class A2aPeerMarkStoreParityTest extends MongoTestBase {

    static Stream<Arguments> conversationStores() {
        // The production codec setup (PersistenceModule): a BSON-aware mapper behind
        // the
        // JacksonProvider, without which the snapshot cannot be written at all.
        Supplier<IConversationMemoryStore> mongo = () -> new ConversationMemoryStore(getDatabase().withCodecRegistry(
                CodecRegistries.fromRegistries(getDatabase().getCodecRegistry(), CodecRegistries.fromCodecs(new RawBsonDocumentCodec()),
                        CodecRegistries.fromProviders(new JacksonProvider(bsonMapper())))));
        Supplier<IConversationMemoryStore> postgres = () -> new PostgresConversationMemoryStore(PostgresTestBase.createDataSourceInstance(),
                jsonSerialization);
        return Stream.of(Arguments.of("mongo", mongo), Arguments.of("postgres", postgres));
    }

    private static ObjectMapper bsonMapper() {
        BsonFactory bsonFactory = new BsonFactory();
        bsonFactory.enable(BsonParser.Feature.HONOR_DOCUMENT_LENGTH);
        var mapper = new ObjectMapper(bsonFactory);
        mapper.registerModule(new JavaTimeModule());
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        new SerializationCustomizer(false).customize(mapper);
        return mapper;
    }

    private static String storeNew(IConversationMemoryStore store) throws Exception {
        var memory = new ConversationMemory(null, "agent-a2a", 1, "peer");
        memory.setConversationState(ConversationState.READY);
        return store.storeConversationMemorySnapshot(convertConversationMemory(memory));
    }

    private static IConversationMemory load(IConversationMemoryStore store, String id) throws Exception {
        return convertConversationMemorySnapshot(store.loadConversationMemorySnapshot(id));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("conversationStores")
    void aTurnLoadedBeforeTheMarkKeepsItWhenItAppends(String name, Supplier<IConversationMemoryStore> supplier) throws Exception {
        var store = supplier.get();
        String id = storeNew(store);
        var memory = load(store, id);
        assertFalse(store.isA2aPeer(id));

        store.markA2aPeer(id);
        assertTrue(store.isA2aPeer(id));
        assertTrue(load(store, id).isA2aPeer());

        ((ConversationMemory) memory).startNextStep();
        var snapshot = convertConversationMemory(memory);
        assertTrue(snapshot.getPersistedStepCount() >= 0, "the append path");
        store.storeConversationMemorySnapshot(snapshot);

        assertTrue(store.isA2aPeer(id));
        assertEquals(2, store.loadConversationMemorySnapshot(id).getConversationSteps().size(), "the turn is stored");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("conversationStores")
    void aFullWriteOfASnapshotLoadedBeforeTheMarkKeepsIt(String name, Supplier<IConversationMemoryStore> supplier) throws Exception {
        var store = supplier.get();
        String id = storeNew(store);
        var stale = store.loadConversationMemorySnapshot(id);
        stale.setPersistedStepCount(ConversationMemorySnapshot.UNKNOWN_PERSISTED_STEP_COUNT);

        store.markA2aPeer(id);
        store.storeConversationMemorySnapshot(stale);

        assertTrue(store.isA2aPeer(id));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("conversationStores")
    void aConditionalWriteKeepsItToo(String name, Supplier<IConversationMemoryStore> supplier) throws Exception {
        var store = supplier.get();
        String id = storeNew(store);
        var stale = store.loadConversationMemorySnapshot(id);

        store.markA2aPeer(id);

        assertTrue(store.storeConversationMemorySnapshotIfState(stale, ConversationState.READY));
        assertTrue(store.isA2aPeer(id));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("conversationStores")
    void anUnknownConversationIsIgnored(String name, Supplier<IConversationMemoryStore> supplier) {
        var store = supplier.get();
        store.markA2aPeer("not-an-id");
        assertFalse(store.isA2aPeer("not-an-id"));
        assertFalse(store.isA2aPeer(null));
    }
}
