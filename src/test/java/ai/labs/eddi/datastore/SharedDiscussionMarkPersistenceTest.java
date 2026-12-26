/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore;

import ai.labs.eddi.datastore.mongo.MongoTestBase;
import ai.labs.eddi.datastore.mongo.codec.JacksonProvider;
import ai.labs.eddi.datastore.postgres.PostgresConversationMemoryStore;
import ai.labs.eddi.datastore.postgres.PostgresTestBase;
import ai.labs.eddi.datastore.serialization.SerializationCustomizer;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.ConversationMemoryStore;
import ai.labs.eddi.engine.memory.ConversationMemoryUtilities;
import ai.labs.eddi.engine.memory.DiscussionAudience;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.model.Context;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import de.undercouch.bson4jackson.BsonFactory;
import de.undercouch.bson4jackson.BsonParser;
import org.bson.codecs.RawBsonDocumentCodec;
import org.bson.codecs.configuration.CodecRegistries;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Whether a conversation may be continued from a discussion is read from its
 * stored steps, so what a turn recorded must come back from either store as it
 * was written.
 */
@DisplayName("Shared-discussion mark — read back from MongoDB and PostgreSQL")
class SharedDiscussionMarkPersistenceTest extends MongoTestBase {

    private static ObjectMapper bsonMapper() {
        BsonFactory bsonFactory = new BsonFactory();
        bsonFactory.enable(BsonParser.Feature.HONOR_DOCUMENT_LENGTH);
        var mapper = new ObjectMapper(bsonFactory);
        mapper.registerModule(new JavaTimeModule());
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        new SerializationCustomizer(false).customize(mapper);
        return mapper;
    }

    static Stream<Arguments> conversationStores() {
        Supplier<IConversationMemoryStore> mongo = () -> new ConversationMemoryStore(getDatabase().withCodecRegistry(
                CodecRegistries.fromRegistries(getDatabase().getCodecRegistry(), CodecRegistries.fromCodecs(new RawBsonDocumentCodec()),
                        CodecRegistries.fromProviders(new JacksonProvider(bsonMapper())))));
        Supplier<IConversationMemoryStore> postgres = () -> new PostgresConversationMemoryStore(PostgresTestBase.createDataSourceInstance(),
                jsonSerialization);
        return Stream.of(Arguments.of("mongo", mongo), Arguments.of("postgres", postgres));
    }

    private static ConversationMemory twoHandedOverTurns() {
        var memory = new ConversationMemory("agent-shared", 1, "alice");
        handOver(memory);
        DiscussionAudience.markShared(memory, true);
        memory.startNextStep();
        handOver(memory);
        return memory;
    }

    private static void handOver(ConversationMemory memory) {
        memory.getCurrentStep().storeData(new Data<>("context:" + DiscussionAudience.CONTEXT_KEY, new Context(Context.ContextType.string, "gc-1")));
    }

    private static boolean sharedAfterTheStore(IConversationMemoryStore store, ConversationMemory memory) throws Exception {
        String id = store.storeConversationMemorySnapshot(ConversationMemoryUtilities.convertConversationMemory(memory));
        var loaded = store.loadConversationMemorySnapshot(id);
        boolean shared = DiscussionAudience.everyTurnSharedWith(loaded, Set.of("gc-1"));
        // The turn-side check runs on the live memory built from the snapshot.
        var live = ConversationMemoryUtilities.convertConversationMemory(ConversationMemoryUtilities.convertConversationMemorySnapshot(loaded));
        assertTrue(shared == DiscussionAudience.everyTurnSharedWith(live, Set.of("gc-1")));
        return shared;
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("conversationStores")
    void theMarkSurvivesTheStore(String backend, Supplier<IConversationMemoryStore> factory) throws Exception {
        var store = factory.get();

        var shared = twoHandedOverTurns();
        DiscussionAudience.markShared(shared, true);
        assertTrue(sharedAfterTheStore(store, shared), backend);

        assertFalse(sharedAfterTheStore(store, twoHandedOverTurns()), backend + ": the second turn recorded nothing");

        var partly = twoHandedOverTurns();
        DiscussionAudience.markShared(partly, false);
        DiscussionAudience.markShared(partly, true);
        assertFalse(sharedAfterTheStore(store, partly), backend + ": the second turn began with only the starter");
    }

    /**
     * The same for a member's own conversation, before and after somebody joined.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("conversationStores")
    void aMembersTurnsSurviveTheStore(String backend, Supplier<IConversationMemoryStore> factory) throws Exception {
        var store = factory.get();
        for (boolean sharedFromTheStart : new boolean[]{true, false}) {
            var memory = new ConversationMemory("agent-member", 1, "alice");
            memberTurn(memory, sharedFromTheStart);
            memory.startNextStep();
            memberTurn(memory, true);

            String id = store.storeConversationMemorySnapshot(ConversationMemoryUtilities.convertConversationMemory(memory));
            var loaded = store.loadConversationMemorySnapshot(id);

            assertEquals(sharedFromTheStart, DiscussionAudience.everyMemberTurnSharedWith(loaded, Set.of("gc-1")), backend);
        }
    }

    private static void memberTurn(ConversationMemory memory, boolean shared) {
        memory.getCurrentStep().storeData(new Data<>("context:groupConversationId", new Context(Context.ContextType.string, "gc-1")));
        DiscussionAudience.markShared(memory, shared);
    }
}
