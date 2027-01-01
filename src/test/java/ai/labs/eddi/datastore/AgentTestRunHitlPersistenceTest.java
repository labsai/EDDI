/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore;

import ai.labs.eddi.datastore.mongo.MongoResourceStorage;
import ai.labs.eddi.datastore.mongo.MongoTestBase;
import ai.labs.eddi.datastore.postgres.PostgresResourceStorage;
import ai.labs.eddi.datastore.postgres.PostgresTestBase;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import ai.labs.eddi.engine.agenttests.AgentTestRunStore;
import ai.labs.eddi.engine.agenttests.IAgentTestRunStore;
import ai.labs.eddi.engine.agenttests.model.AgentTestRun;
import ai.labs.eddi.engine.agenttests.model.AgentTestRun.ApprovalRecord;
import ai.labs.eddi.engine.agenttests.model.AgentTestRun.AttemptResult;
import ai.labs.eddi.engine.agenttests.model.AgentTestRun.CaseResult;
import ai.labs.eddi.engine.agenttests.model.AgentTestRun.GatedCall;
import ai.labs.eddi.engine.agenttests.model.AgentTestRun.ToolCallDetail;
import ai.labs.eddi.engine.agenttests.model.AgentTestRun.TurnResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

/**
 * The run record's HITL fields through the real stores: what a run recorded
 * about its pauses, the gated arguments and the captured values must load back
 * from MongoDB and PostgreSQL alike — arguments as the JSON text they were
 * recorded as (keys with {@code $} and {@code .} included, which a stored map
 * could not carry), and an old record without the fields must load with them
 * absent.
 */
@DisplayName("Agent test run — HITL fields survive the store (MongoDB and PostgreSQL)")
class AgentTestRunHitlPersistenceTest extends MongoTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger();

    static Stream<Arguments> stores() {
        Supplier<IAgentTestRunStore> mongo = () -> new AgentTestRunStore(new IResourceStorageFactory() {
            @Override
            public <T> IResourceStorage<T> create(String name, IDocumentBuilder builder, Class<T> type, String... indexes) {
                return new MongoResourceStorage<>(getDatabase(), "agenttestruns" + SEQ.incrementAndGet(), documentBuilder, type, indexes);
            }
        }, documentBuilder);
        Supplier<IAgentTestRunStore> postgres = () -> new AgentTestRunStore(new IResourceStorageFactory() {
            @Override
            public <T> IResourceStorage<T> create(String name, IDocumentBuilder builder, Class<T> type, String... indexes) {
                return new PostgresResourceStorage<>(PostgresTestBase.createDataSourceInstance().get(), "agenttestruns" + SEQ.incrementAndGet(),
                        jsonSerialization, type, indexes);
            }
        }, documentBuilder);
        return Stream.of(Arguments.of("mongo", mongo), Arguments.of("postgres", postgres));
    }

    private static AgentTestRun run(List<TurnResult> turns) {
        var attempt = new AttemptResult(1, null, true, 0.01, 10, "READY", List.of(), turns, null);
        var testCase = new CaseResult("hitl", 1, 1.0, 1, true, List.of(attempt));
        return new AgentTestRun(null, "bbbbbbbbbbbbbbbbbbbbbbbb", 1, "s", "abcdefabcdefabcdefabcdef", 2, AgentTestRun.Status.PASSED, "alice", 1000L,
                2000L, 1000L, 0.01, 1.0, false, List.of("m"), 1, 1, 0, List.of(testCase), false, null, "node/boot", 2000L);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("stores")
    @DisplayName("tool call details, approvals and captures load back unchanged")
    void hitlFieldsRoundTrip(String backend, Supplier<IAgentTestRunStore> factory) throws Exception {
        var store = factory.get();
        String awkwardArgs = "{\"$where\":\"x\",\"a.b\":1.50,\"title\":\"Café\"}";
        var gated = new GatedCall("call-1", "post_courses", awkwardArgs, null, "APPROVED");
        var approval = new ApprovalRecord("TOOL_CALL", "1700000000001", List.of(gated, new GatedCall("call-2", "post_mail", null, true, "REJECTED")),
                "APPROVED", null, "READY", null);
        var timeout = new ApprovalRecord("TOOL_CALL", "1700000000002", null, "TIMEOUT", "AUTO_REJECT", "READY", null);
        var turn = new TurnResult(1, "create", true, 0.01, 10, List.of("created"), "Created.", List.of("post_courses"), "READY", null,
                List.of(new ToolCallDetail("post_courses", awkwardArgs, null, "MOCKED"), new ToolCallDetail("post_x", null, true, "LIVE")),
                List.of(approval, timeout), Map.of("createdId", "c-42"));
        var original = run(List.of(turn));

        String id = store.create(original);
        AgentTestRun loaded = store.read(id);

        assertEquals(original.withId(id), loaded, backend);
        var loadedTurn = loaded.cases().getFirst().attempts().getFirst().turns().getFirst();
        assertEquals(awkwardArgs, loadedTurn.toolCallDetails().getFirst().arguments(), backend + ": arguments are kept as their text");
        assertEquals("AUTO_REJECT", loadedTurn.approvals().get(1).timeoutPolicy(), backend);
        assertEquals(Map.of("createdId", "c-42"), loadedTurn.captured(), backend);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("stores")
    @DisplayName("who cancelled a run is found and replaced after the run was closed for another reason")
    void cancellerOfAClosedRun(String backend, Supplier<IAgentTestRunStore> factory) throws Exception {
        var store = factory.get();
        String id = store.create(run(List.of()).withCancellation(AgentTestRun.cancelledText("bob"), "bob").aborted("closed", 3000L));

        assertEquals(List.of(id), store.listNaming("bob", 10).stream().map(AgentTestRun::id).toList(), backend);
        assertEquals(1, store.pseudonymize("bob", "pseudonym"), backend);
        assertEquals("pseudonym", store.read(id).cancelledBy(), backend);
        assertEquals("closed", store.read(id).error(), backend);
        assertEquals(List.of(), store.listNaming("bob", 10), backend);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("stores")
    @DisplayName("a run closed by an erasure is found until its conversations are deleted")
    void closedRunAwaitsItsCleanup(String backend, Supplier<IAgentTestRunStore> factory) throws Exception {
        var store = factory.get();
        store.create(run(List.of()));
        String id = store.create(new AgentTestRun(null, "bbbbbbbbbbbbbbbbbbbbbbbb", 1, "s", "abcdefabcdefabcdefabcdef", 2,
                AgentTestRun.Status.RUNNING, "bob", 1000L, null, null, null, 1.0, null, null, null, null, null, null, false, null, "node/boot",
                2000L));
        assertEquals(1, store.pseudonymize("bob", "pseudonym"), backend);

        List<AgentTestRun> awaiting = store.listAwaitingCleanup(10);
        assertEquals(List.of(id), awaiting.stream().map(AgentTestRun::id).toList(), backend);
        AgentTestRun closed = awaiting.getFirst();
        assertEquals("pseudonym", closed.startedBy(), backend);

        store.updateIfWithoutHeartbeat(closed.withoutPendingCleanup(), closed);

        assertEquals(List.of(), store.listAwaitingCleanup(10), backend);
        assertEquals("pseudonym", store.read(id).startedBy(), backend);
        assertThrows(IResourceStore.ResourceModifiedException.class, () -> store.updateIfWithoutHeartbeat(closed, closed), backend);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("stores")
    @DisplayName("a running run is kept beside newer finished ones, and pruned after it ended")
    void runningRunIsPrunedAfterItEnded(String backend, Supplier<IAgentTestRunStore> factory) throws Exception {
        var store = factory.get();
        String agentId = "123456123456123456123456";
        String running = store.create(new AgentTestRun(null, "bbbbbbbbbbbbbbbbbbbbbbbb", 1, "s", agentId, 2, AgentTestRun.Status.RUNNING, "bob",
                1000L, null, null, null, 1.0, null, null, null, null, null, null, false, null, "node/boot", 2000L));
        store.create(new AgentTestRun(null, "bbbbbbbbbbbbbbbbbbbbbbbb", 1, "s", agentId, 2, AgentTestRun.Status.PASSED, "bob", 1500L, 2000L, 500L,
                0.0, 1.0, false, List.of(), 0, 0, 0, List.of(), false, null, "node/boot", 2000L));

        assertEquals(0, store.pruneOlderRuns(agentId, 1), backend);
        AgentTestRun closed = store.read(running).aborted("closed", 3000L).withoutPendingCleanup();
        store.updateIfHeartbeat(closed, 2000L);

        assertEquals(1, store.pruneOlderRuns(agentId, 1), backend);
        assertThrows(IResourceStore.ResourceNotFoundException.class, () -> store.read(running), backend);
    }

    static Stream<Arguments> storages() {
        String collection = "agenttestruns" + SEQ.incrementAndGet();
        return Stream.of(Arguments.of("mongo", new MongoResourceStorage<>(getDatabase(), collection, documentBuilder, AgentTestRun.class)),
                Arguments.of("postgres", new PostgresResourceStorage<>(PostgresTestBase.createDataSourceInstance().get(), collection,
                        jsonSerialization, AgentTestRun.class)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("storages")
    @DisplayName("a run marked for clean-up after pruning has read it is kept with its mark")
    void runMarkedWhilePruningIsKept(String backend, IResourceStorage<AgentTestRun> real) throws Exception {
        var storage = spy(real);
        var store = new AgentTestRunStore(new IResourceStorageFactory() {
            @Override
            @SuppressWarnings("unchecked")
            public <T> IResourceStorage<T> create(String name, IDocumentBuilder builder, Class<T> type, String... indexes) {
                return (IResourceStorage<T>) storage;
            }
        }, documentBuilder);
        AgentTestRun ended = run(List.of());
        String marked = store.create(ended);
        store.create(new AgentTestRun(null, ended.suiteId(), 1, "s", ended.agentId(), 2, AgentTestRun.Status.PASSED, "alice", 5000L, 6000L, 1000L,
                0.0, 1.0, false, List.of(), 0, 0, 0, List.of(), false, null, "node/boot", 6000L));
        var once = new AtomicBoolean(true);
        doAnswer(call -> {
            var read = call.callRealMethod();
            if (once.getAndSet(false)) {
                store.updateIfHeartbeat(ended.withId(marked).withPendingCleanup().withHeartbeat(2001L), 2000L);
            }
            return read;
        }).when(storage).read(marked, 1);

        assertEquals(0, store.pruneOlderRuns(ended.agentId(), 1), backend);

        assertEquals(List.of(marked), store.listAwaitingCleanup(10).stream().map(AgentTestRun::id).toList(), backend);
        AgentTestRun cleaned = store.read(marked).withoutPendingCleanup();
        store.updateIfHeartbeat(cleaned, 2001L);
        assertEquals(1, store.pruneOlderRuns(ended.agentId(), 1), backend);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("stores")
    @DisplayName("a turn without the new fields loads with them absent")
    void oldTurnLoads(String backend, Supplier<IAgentTestRunStore> factory) throws Exception {
        var store = factory.get();
        var turn = new TurnResult(1, "hi", true, 0.0, 5, List.of("greet"), "Hi.", List.of(), "READY", null);
        String id = store.create(run(List.of(turn)));

        var loadedTurn = store.read(id).cases().getFirst().attempts().getFirst().turns().getFirst();
        assertEquals(turn, loadedTurn, backend);
        assertNull(loadedTurn.toolCallDetails(), backend);
        assertNull(loadedTurn.approvals(), backend);
        assertNull(loadedTurn.captured(), backend);
    }
}
