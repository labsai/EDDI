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
import ai.labs.eddi.engine.delegation.DelegationLedger;
import ai.labs.eddi.engine.delegation.IDelegationAllowanceStore;
import ai.labs.eddi.engine.delegation.MongoDelegationAllowanceStore;
import ai.labs.eddi.engine.delegation.PostgresDelegationAllowanceStore;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.ConversationMemoryStore;
import ai.labs.eddi.engine.memory.ConversationMemoryUtilities;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.security.ClientContextGuard;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import de.undercouch.bson4jackson.BsonFactory;
import de.undercouch.bson4jackson.BsonParser;
import org.bson.codecs.RawBsonDocumentCodec;
import org.bson.codecs.configuration.CodecRegistries;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Clock;
import java.time.Duration;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * A delegation is settled from what the callee's stored conversation says, so
 * the marker on its steps and their cost have to survive the real stores.
 */
@DisplayName("Delegation allowance - settled from a stored callee (MongoDB and PostgreSQL)")
class DelegationSettlementPersistenceTest extends MongoTestBase {

    /** The BSON-backed mapper production's PersistenceModule gives the codec. */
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
        return Stream.of(
                Arguments.of("mongo", mongo, (Supplier<IDelegationAllowanceStore>) () -> new MongoDelegationAllowanceStore(getDatabase())),
                Arguments.of("postgres", postgres,
                        (Supplier<IDelegationAllowanceStore>) () -> new PostgresDelegationAllowanceStore(
                                PostgresTestBase.createDataSourceInstance())));
    }

    @AfterEach
    void uninstall() {
        DelegationLedger.install(null);
    }

    private static ConversationMemory callerTurn(String id, int turn) {
        var memory = new ConversationMemory(id, "agent-a", 1, "user-1");
        for (int i = 0; i < turn; i++) {
            memory.startNextStep();
        }
        return memory;
    }

    private static void step(ConversationMemory callee, String allowanceId, double usd) {
        callee.getCurrentStep().storeData(new Data<>("context:" + ClientContextGuard.KEY_DELEGATION_ALLOWANCE,
                new Context(Context.ContextType.string, allowanceId)));
        callee.getCurrentStep().storeData(new Data<>(MemoryKeys.AUDIT_COST, usd));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("conversationStores")
    @DisplayName("held while only the start turn is stored, settled at the stored spend after the message turn")
    void settledFromTheStoredCallee(String backend, Supplier<IConversationMemoryStore> conversationStore,
                                    Supplier<IDelegationAllowanceStore> allowanceStore)
            throws Exception {
        IConversationMemoryStore conversations = conversationStore.get();
        var ledger = new DelegationLedger(allowanceStore.get(), conversations, Duration.ofHours(1), Clock.systemUTC());
        DelegationLedger.install(ledger);
        String callerId = new ObjectId().toString();
        String allowance = ledger.open(callerTurn(callerId, 1), 0.8);

        var callee = new ConversationMemory("agent-b", 1, "user-1");
        step(callee, allowance, 0.05);
        callee.setConversationState(ConversationState.READY);
        String calleeId = conversations.storeConversationMemorySnapshot(ConversationMemoryUtilities.convertConversationMemory(callee));
        assertNotNull(calleeId);
        ledger.started(allowance, calleeId);
        ledger.letGo(allowance, 0.05, false);
        assertEquals(0.75, DelegationLedger.outstanding(callerTurn(callerId, 2)).totalUsd(), 1e-9, backend + ": still running");

        var next = (ConversationMemory) ConversationMemoryUtilities
                .convertConversationMemorySnapshot(conversations.loadConversationMemorySnapshot(calleeId));
        next.startNextStep();
        step(next, allowance, 0.3);
        next.setConversationState(ConversationState.READY);
        conversations.storeConversationMemorySnapshot(ConversationMemoryUtilities.convertConversationMemory(next));

        assertEquals(0.3, DelegationLedger.outstanding(callerTurn(callerId, 3)).totalUsd(), 1e-9, backend + ": finished");
    }
}
