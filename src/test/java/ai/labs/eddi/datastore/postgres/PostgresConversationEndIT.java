/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.datastore.serialization.SerializationCustomizer;
import ai.labs.eddi.engine.internal.ConversationEndHarness;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.model.Deployment;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

import static ai.labs.eddi.engine.memory.ConversationMemoryUtilities.convertConversationMemory;
import static ai.labs.eddi.engine.memory.ConversationMemoryUtilities.convertConversationMemorySnapshot;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;

/**
 * The end of a conversation against a real PostgreSQL: the state swap, the HITL
 * clean-up it decides, and the statements an end runs on
 * {@code conversation_memories}.
 */
@DisplayName("PostgreSQL: ending a conversation")
class PostgresConversationEndIT extends PostgresTestBase {

    private static final List<String> statements = new CopyOnWriteArrayList<>();
    private static PostgresConversationMemoryStore store;

    @BeforeAll
    static void init() {
        store = new PostgresConversationMemoryStore(createDataSourceInstance(counting(createDataSource())),
                new JsonSerialization(SerializationCustomizer.configureObjectMapper(new ObjectMapper(), false)));
    }

    @BeforeEach
    void reset() {
        statements.clear();
    }

    /**
     * Records the first word of every statement prepared on conversation_memories.
     */
    private static DataSource counting(DataSource real) {
        return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[]{DataSource.class},
                (proxy, method, args) -> {
                    Object result = invokeUnwrapped(real, method, args);
                    if (result instanceof Connection connection) {
                        return Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                                (p, m, a) -> {
                                    if ((m.getName().equals("prepareStatement") || m.getName().equals("prepareCall")) && a != null
                                            && a[0] instanceof String sql && sql.contains("conversation_memories")) {
                                        statements.add(sql.strip().split("\\s+")[0].toUpperCase(Locale.ROOT));
                                    }
                                    return invokeUnwrapped(connection, m, a);
                                });
                    }
                    return result;
                });
    }

    private static Object invokeUnwrapped(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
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
    @DisplayName("statements an end of a plain conversation runs on conversation_memories: before and after")
    void statementsPerEnd() throws Exception {
        String before = ConversationEndHarness.seed(store, ConversationState.READY);
        statements.clear();
        new ConversationEndHarness(ConversationEndHarness.endingAsBefore(store)).service.endConversation(before, "user:alice");
        List<String> beforeStatements = List.copyOf(statements);

        String after = ConversationEndHarness.seed(store, ConversationState.READY);
        statements.clear();
        new ConversationEndHarness(store).service.endConversation(after, "user:alice");
        List<String> afterStatements = List.copyOf(statements);

        System.out.println("END-COUNT postgres conversation_memories before=" + beforeStatements + " after=" + afterStatements);
        assertEquals(List.of("SELECT", "UPDATE"), beforeStatements);
        assertEquals(List.of("WITH"), afterStatements);
    }
    private static void setRawState(String id, String state) throws Exception {
        try (var conn = createDataSource().getConnection();
                var ps = conn.prepareStatement("UPDATE conversation_memories SET conversation_state = ?, "
                        + "data = jsonb_set(data, '{conversationState}', to_jsonb(?::text)) WHERE id = ?::uuid")) {
            ps.setString(1, state);
            ps.setString(2, state);
            ps.setString(3, id);
            ps.executeUpdate();
        }
    }

    @Test
    @DisplayName("a previous state this version does not know: ENDED is stored, the cache updated, the schedule disarmed, nothing thrown")
    void unknownPreviousStateCompletesTheEnd() throws Exception {
        String id = ConversationEndHarness.seed(store, ConversationState.READY);
        setRawState(id, "NEWER_PAUSE_STATE");
        var harness = new ConversationEndHarness(store);

        assertDoesNotThrow(() -> harness.service.endConversation(id, "user:alice"));

        assertEquals(ConversationState.ENDED, store.getConversationState(id));
        verify(harness.stateCache).put(id, ConversationState.ENDED);
        verify(harness.scheduleStore).deleteSchedulesByName(anyString());
        assertEquals(0, harness.hitlApprovalAudits(), "an unknown state is not treated as a pause");
        String other = ConversationEndHarness.seed(store, ConversationState.READY);
        setRawState(other, "NEWER_PAUSE_STATE");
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
        System.out.println("RACE postgres pauseFirst=" + pauseFirst + " endFirst=" + (20 - pauseFirst));
        assertTrue(pauseFirst > 0 && pauseFirst < 20, "both orders occurred: " + pauseFirst + " of 20 with the pause first");
    }
}
