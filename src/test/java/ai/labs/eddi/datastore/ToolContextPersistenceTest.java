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
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.modules.llm.impl.ToolContextProbe;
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

import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The cross-turn tool context is built from traces a turn stored, read back on
 * a LATER turn — after the conversation went through a store. An in-memory test
 * would pass with a loader that dropped a trace's timestamp, a boolean flag, or
 * the source/endpoint a call records; this one stores the conversation in
 * MongoDB and in PostgreSQL, loads it, and requires the same block as the
 * in-memory build.
 */
@DisplayName("Tool context — built after a store round trip (MongoDB and PostgreSQL)")
class ToolContextPersistenceTest extends MongoTestBase {

    private static final String TRACE_KEY = "langchain:trace:openai:taskA";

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

    private static Map<String, Object> entry(Object... kv) {
        if (kv.length % 2 != 0) {
            throw new IllegalArgumentException("entry() needs key/value pairs, got " + kv.length + " arguments");
        }
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    /**
     * Turn 0 creates (an http POST, flagged with source and endpoint), turn 1 fails
     * a read; turn 2 is current.
     */
    private static ConversationMemory conversation() {
        var memory = new ConversationMemory("agent-toolctx", 1, "user-toolctx");
        List<Map<String, Object>> create = new ArrayList<>(List.of(
                entry("type", "tool_call", "tool", "create_item", "callId", "c1", "arguments", "{\"title\":\"Onboarding\"}", "source", "http",
                        "endpoint", "post:/api/items"),
                entry("type", "tool_result", "tool", "create_item", "callId", "c1", "result",
                        "{\"httpCode\":200,\"body\":{\"item\":{\"id\":\"item-persisted-01\",\"imageUrl\":\"u\"}}}"),
                entry("type", "answer", "tool", "reply")));
        memory.getCurrentStep().storeData(new Data<>(TRACE_KEY, create, null, new Date(1_795_555_380_000L)));
        memory.startNextStep();
        List<Map<String, Object>> read = new ArrayList<>(List.of(
                entry("type", "tool_call", "tool", "get_item", "callId", "c2", "arguments", "{\"itemId\":\"item-persisted-01\"}"),
                entry("type", "tool_result", "tool", "get_item", "callId", "c2", "result", "upstream said no", "failed",
                        true)));
        memory.getCurrentStep().storeData(new Data<>(TRACE_KEY, read, null, new Date(1_795_555_440_000L)));
        memory.startNextStep();
        return memory;
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("conversationStores")
    void sameBlockAfterTheStore(String backend, Supplier<IConversationMemoryStore> factory) throws Exception {
        var original = conversation();
        String inMemory = ToolContextProbe.block(original, "openai", "taskA", 1);
        assertNotNull(inMemory);

        var store = factory.get();
        String conversationId = store.storeConversationMemorySnapshot(ConversationMemoryUtilities.convertConversationMemory(original));
        var loaded = ConversationMemoryUtilities.convertConversationMemorySnapshot(store.loadConversationMemorySnapshot(conversationId));
        String afterStore = ToolContextProbe.block(loaded, "openai", "taskA", 1);

        assertEquals(ToolContextProbe.withoutEnvelopeIds(inMemory), ToolContextProbe.withoutEnvelopeIds(afterStore),
                backend + ": the block a later turn builds is the one the conversation had");
        // maxTurns is 1: turn 0 is outside the window and is there only because its
        // recorded endpoint (http.post:...) matched the default pin after the store.
        assertTrue(afterStore.contains("turn 0 · 2026-11-24T21:23Z · create_item {\"title\":\"Onboarding\"} → ok"), afterStore);
        assertTrue(afterStore.contains("item-persisted-01"), afterStore);
        // The result alone would classify as a success: only the stored failed flag
        // says otherwise, so a loader that dropped it would show "→ ok".
        assertTrue(afterStore.contains("get_item {\"itemId\":\"item-persisted-01\"} → failed\n  upstream said no"), afterStore);
    }
}
