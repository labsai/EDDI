/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.mongo;

import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.mongo.codec.JacksonProvider;
import ai.labs.eddi.datastore.serialization.SerializationCustomizer;
import ai.labs.eddi.engine.internal.ConversationEndHarness;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.ConversationMemoryStore;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.model.Deployment;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Updates;
import com.mongodb.event.CommandListener;
import com.mongodb.event.CommandStartedEvent;
import de.undercouch.bson4jackson.BsonFactory;
import de.undercouch.bson4jackson.BsonParser;
import org.bson.BsonValue;
import org.bson.codecs.BsonValueCodecProvider;
import org.bson.codecs.DocumentCodecProvider;
import org.bson.codecs.IterableCodecProvider;
import org.bson.codecs.MapCodecProvider;
import org.bson.codecs.RawBsonDocumentCodec;
import org.bson.codecs.ValueCodecProvider;
import org.bson.codecs.configuration.CodecRegistry;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static ai.labs.eddi.engine.memory.ConversationMemoryUtilities.convertConversationMemory;
import static ai.labs.eddi.engine.memory.ConversationMemoryUtilities.convertConversationMemorySnapshot;
import static org.bson.codecs.configuration.CodecRegistries.fromCodecs;
import static org.bson.codecs.configuration.CodecRegistries.fromProviders;
import static org.bson.codecs.configuration.CodecRegistries.fromRegistries;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;

/**
 * The end of a conversation against a real MongoDB: the state swap, the HITL
 * clean-up it decides, and the commands an end sends to the conversation
 * collection.
 */
class MongoConversationEndTest extends MongoTestBase {

    private static final String DB_NAME = "eddi_conversation_end_test";
    private static final String COLLECTION = "conversationmemories";

    private static final List<String> commands = new CopyOnWriteArrayList<>();
    private static MongoClient codecAwareClient;
    private static MongoDatabase conversationDatabase;
    private static ConversationMemoryStore store;

    @BeforeAll
    static void initStore() {
        BsonFactory bsonFactory = new BsonFactory();
        bsonFactory.enable(BsonParser.Feature.HONOR_DOCUMENT_LENGTH);
        var bsonMapper = new ObjectMapper(bsonFactory);
        bsonMapper.registerModule(new JavaTimeModule());
        bsonMapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        new SerializationCustomizer(false).customize(bsonMapper);
        CodecRegistry codecRegistry = fromRegistries(MongoClientSettings.getDefaultCodecRegistry(), fromCodecs(new RawBsonDocumentCodec()),
                fromProviders(new ValueCodecProvider(), new BsonValueCodecProvider(), new DocumentCodecProvider(), new IterableCodecProvider(),
                        new MapCodecProvider(), new JacksonProvider(bsonMapper)));
        // A proxy, not a class: Quarkus registers every CommandListener class it finds
        // on
        // the test classpath as a bean of the application the @QuarkusTest ITs boot.
        CommandListener counter = (CommandListener) Proxy.newProxyInstance(CommandListener.class.getClassLoader(),
                new Class<?>[]{CommandListener.class}, (proxy, method, args) -> {
                    if (method.getDeclaringClass() == Object.class) {
                        return switch (method.getName()) {
                            case "hashCode" -> System.identityHashCode(proxy);
                            case "equals" -> proxy == args[0];
                            default -> "conversation command counter";
                        };
                    }
                    if (method.getName().equals("commandStarted") && args[0] instanceof CommandStartedEvent event) {
                        BsonValue target = event.getCommand().isEmpty() ? null : event.getCommand().get(event.getCommandName());
                        if (DB_NAME.equals(event.getDatabaseName()) && target != null && target.isString()
                                && COLLECTION.equals(target.asString().getValue())) {
                            commands.add(event.getCommandName());
                        }
                    }
                    return null;
                });
        var settings = MongoClientSettings.builder().applyConnectionString(new ConnectionString(MONGO.getConnectionString()))
                .codecRegistry(codecRegistry).addCommandListener(counter).build();
        codecAwareClient = MongoClients.create(settings);
        conversationDatabase = codecAwareClient.getDatabase(DB_NAME);
        store = new ConversationMemoryStore(conversationDatabase);
    }

    @AfterAll
    static void closeStore() {
        if (codecAwareClient != null) {
            codecAwareClient.close();
        }
    }

    @BeforeEach
    void clean() {
        conversationDatabase.getCollection(COLLECTION).drop();
        commands.clear();
    }

    @Test
    @DisplayName("ending a paused conversation: the swap returns AWAITING_HUMAN, the approval is audited and its bookmark cleared")
    void endingAPausedConversation() throws Exception {
        String id = ConversationEndHarness.seed(store, ConversationState.AWAITING_HUMAN);
        var harness = new ConversationEndHarness(store);

        harness.service.endConversation(id, "user:alice");

        assertEquals(ConversationState.ENDED, store.getConversationState(id));
        assertNull(store.loadConversationMemorySnapshot(id).getHitlPauseReason(), "the bookmark is cleared");
        assertEquals(1, harness.hitlApprovalAudits(), "the terminated approval is audited");
        String other = ConversationEndHarness.seed(store, ConversationState.AWAITING_HUMAN);
        assertEquals(ConversationState.AWAITING_HUMAN, store.swapConversationState(other, ConversationState.ENDED));
    }

    @Test
    @DisplayName("a pause committed while the end runs is seen by the swap: audited and cleared")
    void pauseCommittedDuringTheEndIsCleanedUp() throws Exception {
        String id = ConversationEndHarness.seed(store, ConversationState.READY);
        var harness = new ConversationEndHarness(ConversationEndHarness.pauseDuringTheEnd(store, id));

        harness.service.endConversation(id, "user:alice");

        assertEquals(ConversationState.ENDED, store.getConversationState(id));
        assertNull(store.loadConversationMemorySnapshot(id).getHitlPauseReason(), "the bookmark is cleared");
        assertEquals(1, harness.hitlApprovalAudits(), "the terminated approval is audited");
    }

    @Test
    @DisplayName("the window the swap closes: read-then-write misses a pause committed between the two")
    void readThenWriteMissesThatPause() throws Exception {
        String id = ConversationEndHarness.seed(store, ConversationState.READY);
        IConversationMemoryStore asBefore = ConversationEndHarness.endingAsBefore(ConversationEndHarness.pauseDuringTheEnd(store, id));
        var harness = new ConversationEndHarness(asBefore);

        harness.service.endConversation(id, "user:alice");

        assertEquals(ConversationState.ENDED, store.getConversationState(id));
        assertEquals(ConversationEndHarness.PAUSE_REASON, store.loadConversationMemorySnapshot(id).getHitlPauseReason(),
                "the old order leaves the bookmark behind");
        assertEquals(0, harness.hitlApprovalAudits(), "and audits nothing");
    }

    @Test
    @DisplayName("commands an end of a plain conversation sends to the conversation collection: before and after")
    void commandsPerEnd() throws Exception {
        String before = ConversationEndHarness.seed(store, ConversationState.READY);
        commands.clear();
        new ConversationEndHarness(ConversationEndHarness.endingAsBefore(store)).service.endConversation(before, "user:alice");
        List<String> beforeCommands = List.copyOf(commands);

        String after = ConversationEndHarness.seed(store, ConversationState.READY);
        commands.clear();
        new ConversationEndHarness(store).service.endConversation(after, "user:alice");
        List<String> afterCommands = List.copyOf(commands);

        System.out.println("END-COUNT mongo conversationmemories before=" + beforeCommands + " after=" + afterCommands);
        assertEquals(List.of("find", "update"), beforeCommands);
        assertEquals(List.of("findAndModify"), afterCommands);
    }
    @Test
    @DisplayName("a previous state this version does not know: ENDED is stored, the cache updated, the schedule disarmed, nothing thrown")
    void unknownPreviousStateCompletesTheEnd() throws Exception {
        String id = ConversationEndHarness.seed(store, ConversationState.READY);
        conversationDatabase.getCollection(COLLECTION).updateOne(Filters.eq("_id", new ObjectId(id)),
                Updates.set("conversationState", "NEWER_PAUSE_STATE"));
        var harness = new ConversationEndHarness(store);

        assertDoesNotThrow(() -> harness.service.endConversation(id, "user:alice"));

        assertEquals(ConversationState.ENDED, store.getConversationState(id));
        verify(harness.stateCache).put(id, ConversationState.ENDED);
        verify(harness.scheduleStore).deleteSchedulesByName(anyString());
        assertEquals(0, harness.hitlApprovalAudits(), "an unknown state is not treated as a pause");
        String other = ConversationEndHarness.seed(store, ConversationState.READY);
        conversationDatabase.getCollection(COLLECTION).updateOne(Filters.eq("_id", new ObjectId(other)),
                Updates.set("conversationState", "NEWER_PAUSE_STATE"));
        assertNull(store.swapConversationState(other, ConversationState.ENDED));
        assertEquals(ConversationState.ENDED, store.getConversationState(other));
    }

    @Test
    @DisplayName("a pause that tries to commit after ENDED is stored is refused, by the full replace and by the append")
    void pauseAfterTheEndIsRefused() throws Exception {
        String id = ConversationEndHarness.seed(store, ConversationState.READY);
        var replace = store.loadConversationMemorySnapshot(id);
        replace.setConversationState(ConversationState.AWAITING_HUMAN);
        replace.setHitlPauseReason(ConversationEndHarness.PAUSE_REASON);
        var turn = (ConversationMemory) convertConversationMemorySnapshot(store.loadConversationMemorySnapshot(id));
        turn.startNextStep();
        turn.getCurrentStep().storeData(new Data<>("input", "delete"));
        turn.getCurrentStep().addConversationOutputString("input", "delete");
        turn.setConversationState(ConversationState.AWAITING_HUMAN);
        turn.setHitlPauseReason(ConversationEndHarness.PAUSE_REASON);
        var append = convertConversationMemory(turn);
        append.setEnvironment(Deployment.Environment.production);

        new ConversationEndHarness(store).service.endConversation(id, "user:alice");

        assertThrows(IResourceStore.ResourceStoreException.class, () -> store.storeConversationMemorySnapshot(replace));
        assertThrows(IResourceStore.ResourceStoreException.class, () -> store.storeConversationMemorySnapshot(append));
        var stored = store.loadConversationMemorySnapshot(id);
        assertEquals(ConversationState.ENDED, stored.getConversationState());
        assertNull(stored.getHitlPauseReason());
        assertEquals(1, stored.getConversationSteps().size(), "the refused append added nothing");
    }

    @Test
    @DisplayName("a pause commit and an end on two threads: whichever lands first, the clean-up matches it (20 rounds, both orders)")
    void concurrentPauseAndEnd() throws Exception {
        int pauseFirst = 0;
        for (int round = 0; round < 20; round++) {
            // Every other round the end starts a few milliseconds late, so both orders
            // occur.
            var outcome = ConversationEndHarness.racePauseAgainstEnd(store, round % 2 == 0 ? 0 : 5L + round);
            assertEquals(ConversationState.ENDED, outcome.state(), "round " + round);
            assertNull(outcome.pauseReason(), "round " + round + ": no pause is left on an ended conversation");
            assertEquals(outcome.pauseStored() ? 1 : 0, outcome.audits(), "round " + round + ": audited exactly when the pause landed first");
            pauseFirst += outcome.pauseStored() ? 1 : 0;
        }
        System.out.println("RACE mongo pauseFirst=" + pauseFirst + " endFirst=" + (20 - pauseFirst));
        assertTrue(pauseFirst > 0 && pauseFirst < 20, "both orders occurred: " + pauseFirst + " of 20 with the pause first");
    }
}
