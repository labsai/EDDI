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
import ai.labs.eddi.engine.memory.DelegationCharges;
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
import static org.junit.jupiter.api.Assertions.assertTrue;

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
        ledger.letGo(allowance, false);
        assertEquals(0.8, DelegationLedger.outstanding(callerTurn(callerId, 2)).totalUsd(), 1e-9, backend + ": still running");

        var next = (ConversationMemory) ConversationMemoryUtilities
                .convertConversationMemorySnapshot(conversations.loadConversationMemorySnapshot(calleeId));
        next.startNextStep();
        step(next, allowance, 0.3);
        next.setConversationState(ConversationState.READY);
        conversations.storeConversationMemorySnapshot(ConversationMemoryUtilities.convertConversationMemory(next));

        assertEquals(0.35, DelegationLedger.outstanding(callerTurn(callerId, 3)).totalUsd(), 1e-9, backend + ": finished");
    }

    private static String save(IConversationMemoryStore conversations, ConversationMemory memory) throws Exception {
        memory.setConversationState(ConversationState.READY);
        return conversations.storeConversationMemorySnapshot(ConversationMemoryUtilities.convertConversationMemory(memory));
    }

    /** The conversation as its next turn finds it. */
    private static ConversationMemory load(IConversationMemoryStore conversations, String id) throws Exception {
        var memory = (ConversationMemory) ConversationMemoryUtilities
                .convertConversationMemorySnapshot(conversations.loadConversationMemorySnapshot(id));
        memory.startNextStep();
        return memory;
    }

    private static void charge(ConversationMemory memory, String allowance, double usd) {
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.AUDIT_DELEGATED_COST, usd));
        DelegationCharges.record(memory.getCurrentStep(), allowance, usd);
    }

    private static double outstanding(IConversationMemoryStore conversations, String id) throws Exception {
        return DelegationLedger.outstanding(load(conversations, id)).totalUsd();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("conversationStores")
    @DisplayName("a finished delegation counts until the caller is stored with its charge, then its record goes")
    void countsUntilTheChargeIsStored(String backend, Supplier<IConversationMemoryStore> conversationStore,
                                      Supplier<IDelegationAllowanceStore> allowanceStore)
            throws Exception {
        IConversationMemoryStore conversations = conversationStore.get();
        IDelegationAllowanceStore allowances = allowanceStore.get();
        var ledger = new DelegationLedger(allowances, conversations, Duration.ofHours(1), Clock.systemUTC());
        DelegationLedger.install(ledger);
        String callerId = save(conversations, new ConversationMemory("agent-a", 1, "user-1"));

        ConversationMemory refused = load(conversations, callerId);
        String first = ledger.open(refused, 0.8);
        ledger.started(first, "gone");
        charge(refused, first, 0.3);
        ledger.finished(refused, first, "gone", 0.3);
        assertEquals(0.3, outstanding(conversations, callerId), 1e-9, backend + ": the turn that charged it was not stored");

        ConversationMemory stored = load(conversations, callerId);
        String second = ledger.open(stored, 0.5);
        charge(stored, second, 0.2);
        ledger.finished(stored, second, "gone", 0.2);
        save(conversations, stored);
        assertEquals(2, allowances.findByCaller(callerId).size());
        assertEquals(0.3, outstanding(conversations, callerId), 1e-9, backend + ": only what the steps do not carry");
        assertEquals(1, allowances.findByCaller(callerId).size(), backend + ": the charged record is gone");

        ConversationMemory third = load(conversations, callerId);
        String last = ledger.open(third, 0.4);
        charge(third, last, 0.1);
        ledger.finished(third, last, "gone", 0.1);
        var snapshot = ConversationMemoryUtilities.convertConversationMemory(third);
        conversations.storeConversationMemorySnapshot(snapshot);
        DelegationLedger.callerStored(third, snapshot);
        assertTrue(allowances.find(last).isEmpty(), backend + ": removed with the store");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("conversationStores")
    @DisplayName("a callee deleted before the caller stored its charge is not counted twice")
    void settledBeforeTheCharge(String backend, Supplier<IConversationMemoryStore> conversationStore,
                                Supplier<IDelegationAllowanceStore> allowanceStore)
            throws Exception {
        IConversationMemoryStore conversations = conversationStore.get();
        var ledger = new DelegationLedger(allowanceStore.get(), conversations, Duration.ofHours(1), Clock.systemUTC());
        DelegationLedger.install(ledger);
        String callerId = save(conversations, new ConversationMemory("agent-a", 1, "user-1"));
        ConversationMemory caller = load(conversations, callerId);
        String allowance = ledger.open(caller, 0.8);
        var callee = new ConversationMemory("agent-b", 1, "user-1");
        callee.startNextStep();
        step(callee, allowance, 0.5);
        String calleeId = save(conversations, callee);
        ledger.started(allowance, calleeId);

        ledger.conversationDeleted(calleeId);
        assertEquals(0.5, outstanding(conversations, callerId), 1e-9, backend + ": settled, nothing charged yet");
        charge(caller, allowance, 0.3);
        ledger.letGo(allowance, true);
        save(conversations, caller);

        assertEquals(0.2, outstanding(conversations, callerId), 1e-9, backend + ": 0.3 of the 0.5 is on the caller's steps");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("conversationStores")
    @DisplayName("a deleted callee's open delegation counts for the caller until it is done")
    void deletedCalleeWithAnOpenDelegation(String backend, Supplier<IConversationMemoryStore> conversationStore,
                                           Supplier<IDelegationAllowanceStore> allowanceStore)
            throws Exception {
        IConversationMemoryStore conversations = conversationStore.get();
        IDelegationAllowanceStore allowances = allowanceStore.get();
        var ledger = new DelegationLedger(allowances, conversations, Duration.ofHours(1), Clock.systemUTC());
        DelegationLedger.install(ledger);
        String callerId = save(conversations, new ConversationMemory("agent-a", 1, "user-1"));
        String outer = ledger.open(load(conversations, callerId), 0.8);
        String calleeId = save(conversations, new ConversationMemory("agent-b", 1, "user-1"));
        ConversationMemory callee = load(conversations, calleeId);
        step(callee, outer, 0.1);
        String inner = ledger.open(callee, 0.6);
        String nestedId = save(conversations, new ConversationMemory("agent-c", 1, "user-1"));
        ledger.started(inner, nestedId);
        charge(callee, inner, 0.05);
        save(conversations, callee);
        ledger.started(outer, calleeId);

        ledger.conversationDeleted(calleeId);
        conversations.deleteConversationMemorySnapshot(calleeId);
        assertEquals(0.1 + 0.05 + 0.55, outstanding(conversations, callerId), 1e-9, backend + ": the nested one can still spend");

        ConversationMemory nested = load(conversations, nestedId);
        step(nested, inner, 0.2);
        save(conversations, nested);
        assertEquals(0.1 + 0.2, outstanding(conversations, callerId), 1e-9, backend + ": it spent 0.2");
        assertTrue(allowances.find(inner).isEmpty());
    }
}
