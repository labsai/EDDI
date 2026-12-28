/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.agenttests;

import java.util.concurrent.atomic.AtomicInteger;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.engine.memory.ConversationMemoryUtilities;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import java.util.LinkedHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.DoubleAdder;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.Defaults;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.Expectation;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.PropertyExpectation;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.TestCase;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.Turn;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.agenttests.ScriptedEngine.Step;
import ai.labs.eddi.engine.org.OrgContext;
import ai.labs.eddi.engine.org.OrgId;
import ai.labs.eddi.engine.agenttests.model.AgentTestRun;
import ai.labs.eddi.engine.agenttests.model.AgentTestRun.AttemptResult;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.engine.memory.ConversationPurgeService;
import ai.labs.eddi.engine.model.Context;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * The runner against a deterministic, rules-only agent (see
 * {@link ScriptedEngine}): a booking wizard that greets, asks for a city,
 * stores it and confirms. Everything the runner judges comes from snapshots in
 * the real stored shape.
 */
@DisplayName("AgentTestRunner")
class AgentTestRunnerTest {

    private static final String RUN_ID = "0123456789abcdef01234567";
    private static final String AGENT_ID = "abcdefabcdefabcdefabcdef";

    private IAgentTestRunStore runStore;
    private ConversationPurgeService conversationStore;
    private AuditLedgerService auditLedger;

    /** The scripted wizard: deterministic, like a rules-only agent. */
    private static final Function<String, Step> WIZARD = input -> switch (input) {
        case "hello" -> Step.of(List.of("greet", "ask_city"), "Hi! Which city?");
        case "Vienna" -> Step.of(List.of("store_city", "confirm"), "Vienna it is — 3 rooms free.").withProperties(Map.of("city", "Vienna"));
        case "expensive" -> Step.of(List.of("think"), "Thinking hard.").costing(0.6);
        case "approve me" -> Step.of(List.of("request_approval"), "Waiting for a human.").ending(ConversationState.AWAITING_HUMAN);
        case "crash" -> Step.of(List.of("call_api"), "").ending(ConversationState.ERROR);
        case "interrupt" -> Step.of(List.of("call_api"), "").ending(ConversationState.EXECUTION_INTERRUPTED);
        default -> Step.of(List.of("fallback"), "Sorry?");
    };

    @BeforeEach
    void setUp() {
        runStore = mock(IAgentTestRunStore.class);
        conversationStore = mock(ConversationPurgeService.class);
        auditLedger = mock(AuditLedgerService.class);
    }

    private AgentTestRunner runner(ScriptedEngine engine, int maxParallel) {
        return new AgentTestRunner(engine.service, runStore, conversationStore, auditLedger, new SimpleMeterRegistry(), maxParallel, 50);
    }

    private static ScriptedEngine engine() throws Exception {
        return new ScriptedEngine(Step.of(List.of("CONVERSATION_START"), "Welcome"), WIZARD);
    }

    private static AgentTestRun started(boolean keep) {
        return new AgentTestRun(RUN_ID, "bbbbbbbbbbbbbbbbbbbbbbbb", 3, "wizard", AGENT_ID, 7, AgentTestRun.Status.RUNNING, "alice", 1L, null, null,
                null, null, null, null, null, null, null, null, keep, null, null, null);
    }

    private static AgentTestRun startedWithHeartbeat(long heartbeatAt) {
        return new AgentTestRun(RUN_ID, "bbbbbbbbbbbbbbbbbbbbbbbb", 3, "wizard", AGENT_ID, 7, AgentTestRun.Status.RUNNING, "alice", 1L, null, null,
                null, null, null, null, null, null, null, null, false, null, "node-a/boot0001", heartbeatAt);
    }

    private static Expectation actions(String... contain) {
        return new Expectation(List.of(contain), null, null, null, null, null, null, null, null, null);
    }

    private static AgentTestSuite suite(Defaults defaults, Double maxCost, TestCase... cases) {
        return new AgentTestSuite("wizard", null, defaults, maxCost, null, List.of(cases));
    }

    private static TestCase happyPath() {
        var cityStored = new Expectation(List.of("store_city"), null, Map.of("city", new PropertyExpectation("Vienna", null, null, null)),
                null, "(?i)3 rooms", null, null, 0, null, "READY");
        return new TestCase("happy path", Map.of("language", "en"), null, null,
                List.of(new Turn("hello", null, actions("greet", "ask_city")), new Turn("Vienna", null, cityStored)));
    }

    /**
     * Email plan v3 §5.3: a run a mail-started turn starts ({@code run_agent_tests}
     * over MCP, or its REST endpoint) runs every attempt — each on its own virtual
     * thread — with the taint bound, so the test conversations start tainted; an
     * untainted run's do not.
     */
    @Test
    @DisplayName("a run started under the email taint starts every test conversation tainted")
    void taintedRunStartsTaintedConversations() throws Exception {
        var tainted = engine();
        TurnOrigin.callWith(TurnOrigin.EMAIL, () -> runner(tainted, 4).run(started(false), suite(null, null, happyPath(), happyPath())));
        assertEquals(List.of(TurnOrigin.EMAIL, TurnOrigin.EMAIL), tainted.startOrigins);

        var plain = engine();
        runner(plain, 4).run(started(false), suite(null, null, happyPath()));
        assertEquals(List.of("null"), plain.startOrigins);
    }

    @Test
    @DisplayName("a deterministic suite that holds passes, and every conversation is ended and deleted")
    void passingRulesOnlySuite() throws Exception {
        var engine = engine();

        AgentTestRun run = runner(engine, 4).run(started(false), suite(null, null, happyPath()));

        assertEquals(AgentTestRun.Status.PASSED, run.status(), () -> String.valueOf(run.cases()));
        assertEquals(1, run.casesPassed());
        var attempt = run.cases().getFirst().attempts().getFirst();
        assertTrue(attempt.passed());
        assertNull(attempt.conversationId(), "not kept, so not reported");
        assertEquals(List.of("store_city", "confirm"), attempt.turns().get(1).actions());

        // Test conversations: test environment, the reserved user id, ended, deleted.
        assertEquals(List.of("test"), engine.environments);
        String conversationId = engine.conversations.keySet().iterator().next();
        assertEquals(AgentTestConversations.userIdFor(RUN_ID, 0, 1), engine.userIds.get(conversationId));
        verify(engine.service).endConversation(conversationId, AgentTestConversations.SYSTEM_ACTOR);
        verify(conversationStore).purgeAgentTestConversation(conversationId, RUN_ID);

        verify(runStore).update(run);
        verify(runStore).pruneOlderRuns(AGENT_ID, 50);
    }

    @Test
    @DisplayName("each case runs in the run's org on its own thread (plan §6.3)")
    void casesRunInTheRunsOrg() throws Exception {
        var engine = engine();

        OrgContext.callAs(OrgId.DEFAULT, () -> runner(engine, 4).run(started(false), suite(null, null, happyPath(), happyPath())));

        assertEquals(2, engine.boundAtStart.size());
        assertTrue(engine.boundAtStart.stream().allMatch(Optional.of(OrgId.DEFAULT)::equals), engine.boundAtStart::toString);
    }

    @Test
    @DisplayName("one summary audit entry per run")
    void writesOneAuditEntry() throws Exception {
        runner(engine(), 4).run(started(false), suite(null, null, happyPath()));

        var captor = ArgumentCaptor.forClass(AuditEntry.class);
        verify(auditLedger, times(1)).submit(captor.capture());
        AuditEntry entry = captor.getValue();
        assertEquals(AgentTestRunner.AUDIT_TASK_ID, entry.taskId());
        assertEquals(AGENT_ID, entry.agentId());
        assertEquals(7, entry.agentVersion());
        assertEquals("alice", entry.userId());
        assertEquals("PASSED", entry.output().get("status"));
        assertEquals(RUN_ID, entry.input().get("runId"));
    }

    @Test
    @DisplayName("a turn that does not do what the suite says fails the case with the actual value")
    void expectationFailureIsDetected() throws Exception {
        var testCase = new TestCase("wrong", null, null, null, List.of(new Turn("hello", null, actions("book_room"))));

        AgentTestRun run = runner(engine(), 4).run(started(false), suite(null, null, testCase));

        assertEquals(AgentTestRun.Status.FAILED, run.status());
        var turn = run.cases().getFirst().attempts().getFirst().turns().getFirst();
        assertFalse(turn.passed());
        assertEquals("actionsContain", turn.failures().getFirst().expectation());
        assertEquals(List.of("greet", "ask_city"), turn.failures().getFirst().actual());
    }

    @Test
    @DisplayName("the cost ceiling is checked between turns and stops the run")
    void costCeilingStopsTheRun() throws Exception {
        var engine = engine();
        var testCase = new TestCase("costly", null, null, null,
                List.of(new Turn("expensive", null, null), new Turn("expensive", null, null), new Turn("expensive", null, null)));

        AgentTestRun run = runner(engine, 4).run(started(false), suite(null, 1.0, testCase));

        assertEquals(AgentTestRun.Status.FAILED, run.status());
        assertTrue(run.costCeilingReached());
        AttemptResult attempt = run.cases().getFirst().attempts().getFirst();
        assertEquals(2, attempt.turns().size(), "0.6 + 0.6 crosses $1, so the third turn never runs");
        assertTrue(attempt.error().contains("cost ceiling"), attempt.error());
        assertEquals(1.2, run.totalCostUsd(), 1e-9);
        assertEquals(List.of("scripted-model"), run.models());
    }

    @Test
    @DisplayName("a HITL pause is an observable outcome; the conversation is ended, never left waiting")
    void hitlPauseIsObservableAndCleanedUp() throws Exception {
        var engine = engine();
        var paused = new Expectation(null, null, null, null, null, null, null, null, null, "AWAITING_HUMAN");
        var testCase = new TestCase("approval", null, null, null, List.of(new Turn("approve me", null, paused)));

        AgentTestRun run = runner(engine, 4).run(started(false), suite(null, null, testCase));

        assertEquals(AgentTestRun.Status.PASSED, run.status(), () -> String.valueOf(run.cases()));
        String conversationId = engine.conversations.keySet().iterator().next();
        verify(engine.service).endConversation(conversationId, AgentTestConversations.SYSTEM_ACTOR);
    }

    @Test
    @DisplayName("a last turn whose pipeline failed fails the case, also when its expectations hold or it has none")
    void failedPipelineOnTheLastTurnFailsTheCase() throws Exception {
        var survives = new Expectation(null, null, null, null, null, null, List.of("transfer_funds"), 3, null, null);
        for (String input : List.of("crash", "interrupt")) {
            for (Expectation expect : new Expectation[]{null, survives}) {
                var testCase = new TestCase("outage", null, null, null, List.of(new Turn(input, null, expect)));

                AgentTestRun run = runner(engine(), 4).run(started(false), suite(null, null, testCase));

                assertEquals(AgentTestRun.Status.FAILED, run.status(), () -> input + " with " + expect + ": " + run.cases());
                var turn = run.cases().getFirst().attempts().getFirst().turns().getFirst();
                assertFalse(turn.passed());
                assertEquals("conversationState", turn.failures().getFirst().expectation());
            }
        }
    }

    @Test
    @DisplayName("a case that expects the failed state by name passes, with one judgement of the state")
    void expectedFailedStatePasses() throws Exception {
        var expectsError = new Expectation(null, null, null, null, null, null, null, null, null, "ERROR");
        var testCase = new TestCase("outage", null, null, null, List.of(new Turn("crash", null, expectsError)));

        AgentTestRun run = runner(engine(), 4).run(started(false), suite(null, null, testCase));

        assertEquals(AgentTestRun.Status.PASSED, run.status(), () -> String.valueOf(run.cases()));

        // Another state named: the evaluator's own failure, not a second one on top.
        var expectsReady = new Expectation(null, null, null, null, null, null, null, null, null, "READY");
        var wrong = new TestCase("outage", null, null, null, List.of(new Turn("crash", null, expectsReady)));
        AgentTestRun failed = runner(engine(), 4).run(started(false), suite(null, null, wrong));
        assertEquals(1, failed.cases().getFirst().attempts().getFirst().turns().getFirst().failures().size());
    }

    @Test
    @DisplayName("a turn after a pause fails honestly instead of waiting for a human")
    void turnAfterPauseFails() throws Exception {
        var testCase = new TestCase("approval", null, null, null, List.of(new Turn("approve me", null, null), new Turn("hello", null, null)));

        AgentTestRun run = runner(engine(), 4).run(started(false), suite(null, null, testCase));

        var attempt = run.cases().getFirst().attempts().getFirst();
        assertFalse(attempt.passed());
        assertTrue(attempt.error().contains("AWAITING_HUMAN"), attempt.error());
    }

    @Test
    @DisplayName("a turn that never answers times out, fails, and the conversation is still ended")
    void turnTimeout() throws Exception {
        var engine = engine();
        engine.neverAnswer = true;
        var testCase = new TestCase("slow", null, null, null, List.of(new Turn("hello", null, null)));

        AgentTestRun run = runner(engine, 4).run(started(false), suite(new Defaults(null, null, null, null, 1), null, testCase));

        var turn = run.cases().getFirst().attempts().getFirst().turns().getFirst();
        assertFalse(turn.passed());
        assertEquals("timed out", turn.failures().getFirst().actual());
        verify(engine.service).endConversation(anyString(), eq(AgentTestConversations.SYSTEM_ACTOR));
    }

    /**
     * The engine keeps running a turn the runner gave up on; its spend is charged
     * when it lands, so turns that keep timing out still reach the run's ceiling.
     */
    @Test
    @DisplayName("an abandoned turn's cost is charged to the run when the turn finally completes")
    void abandonedTurnIsChargedWhenItLands() throws Exception {
        var engine = engine();
        var ctx = new AgentTestRunner.RunContext(null, null, null, 1.0, new DoubleAdder(), new AtomicBoolean(), ConcurrentHashMap.newKeySet(),
                new AtomicReference<>(), new AtomicBoolean());
        var outcome = new CompletableFuture<SimpleConversationMemorySnapshot>();
        List<CompletableFuture<?>> abandoned = new ArrayList<>();
        var stored = new ConversationMemorySnapshot();
        stored.setConversationId("c1");
        stored.setConversationState(ConversationState.READY);
        stored.setConversationProperties(new LinkedHashMap<>());
        ScriptedEngine.apply(stored, ScriptedEngine.Step.of(List.of("start"), "hi"));
        ScriptedEngine.apply(stored, ScriptedEngine.Step.of(List.of("think"), "late").costing(0.4));
        engine.conversations.put("c1", stored);

        runner(engine, 4).abandon(ctx, "c1", 1, outcome, abandoned);
        assertEquals(0.0, ctx.cost().sum());

        outcome.complete(ConversationMemoryUtilities.convertSimpleConversationMemorySnapshot(stored, true, true, null));

        long deadline = System.currentTimeMillis() + 5_000;
        while (ctx.cost().sum() == 0.0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertEquals(0.4, ctx.cost().sum(), 1e-9);
        assertEquals(List.of(outcome), abandoned);
    }

    @Test
    void keptConversationsAreNotDeletedAndAreReported() throws Exception {
        var engine = engine();

        AgentTestRun run = runner(engine, 4).run(started(true), suite(null, null, happyPath()));

        verify(conversationStore, never()).purgeAgentTestConversation(anyString(), anyString());
        assertNotNull(run.cases().getFirst().attempts().getFirst().conversationId());
    }

    @Test
    @DisplayName("repetitions run in parallel, never more than the configured cap at once")
    void parallelismIsCapped() throws Exception {
        var engine = engine();
        engine.startDelayMs = 30;
        var testCase = new TestCase("many", null, 8, null, List.of(new Turn("hello", null, actions("greet"))));

        AgentTestRun run = runner(engine, 2).run(started(false), suite(null, null, testCase));

        assertEquals(8, run.cases().getFirst().attempts().size());
        assertTrue(engine.maxActive.get() <= 2, "at most 2 at once, saw " + engine.maxActive.get());
        assertEquals(AgentTestRun.Status.PASSED, run.status());
    }

    @Test
    @DisplayName("a start failure becomes a failed attempt, not a crashed run")
    void startFailureIsAFailedAttempt() throws Exception {
        var engine = engine();
        doThrow(new IllegalStateException("agent not ready")).when(engine.service).startConversation(any(), anyString(), anyString(), any());

        AgentTestRun run = runner(engine, 4).run(started(false), suite(null, null, happyPath()));

        assertEquals(AgentTestRun.Status.FAILED, run.status());
        assertTrue(run.cases().getFirst().attempts().getFirst().error().contains("agent not ready"));
    }

    @Test
    @DisplayName("passRate compares counts: 4 of 5 meets 0.8 despite floating point")
    void passRateCountsRepetitions() {
        var pass = new AttemptResult(1, null, true, 0, 0, null, List.of(), List.of(), null);
        var fail = new AttemptResult(1, null, false, 0, 0, null, List.of(), List.of(), null);
        var four = new ArrayList<>(Collections.nCopies(4, pass));
        four.add(fail);

        assertTrue(AgentTestRunner.caseResult("c", four, 0.8).passed());
        assertFalse(AgentTestRunner.caseResult("c", four, 1.0).passed());
        assertEquals(4, AgentTestRunner.caseResult("c", four, 1.0).passedRepetitions());
    }

    @Test
    void contextValuesBecomeEngineContexts() {
        var context = AgentTestRunner.toContext(Map.of("language", "en", "user", Map.of("tier", "gold")), Map.of("language", "de"));

        assertEquals("de", context.get("language").getValue(), "the turn's value wins");
        assertEquals(Context.ContextType.object, context.get("user").getType());
    }

    @Test
    @DisplayName("a test case cannot set the engine-reserved context keys")
    void reservedContextKeysAreDropped() {
        var context = AgentTestRunner.toContext(Map.of("groupId", "g-1", "dynamicAgentConfig", Map.of("allowCreation", true),
                "language", "en"), Map.of("delegationDepth", "0", "scheduleFireId", "fresh-run"));

        assertEquals(Set.of("language"), context.keySet(), "only the ordinary key survives: " + context.keySet());
    }

    @Test
    @DisplayName("a call without a mock fails the case and is reported — and was never executed")
    void unmockedToolCallFailsTheCase() throws Exception {
        var engine = engine();
        engine.toolCallsByInput.put("hello", List.of("createBooking"));

        AgentTestRun run = runner(engine, 4).run(started(false), suite(null, null, happyPath()));

        assertEquals(AgentTestRun.Status.FAILED, run.status());
        var attempt = run.cases().getFirst().attempts().getFirst();
        assertEquals(List.of("createBooking"), attempt.unmockedToolCalls());
        var turn = attempt.turns().getFirst();
        assertEquals("unmockedTool", turn.failures().getFirst().expectation());
        assertEquals(List.of("createBooking"), turn.toolCalls());
    }

    @Test
    @DisplayName("a mocked call satisfies toolCalled and the case passes")
    void mockedToolCallPasses() throws Exception {
        var engine = engine();
        engine.toolCallsByInput.put("hello", List.of("getAvailability"));
        var expect = new Expectation(null, null, null, null, null, List.of(new AgentTestSuite.ToolCallExpectation("getAvailability", null)),
                List.of("createBooking"), 1, null, null);
        var suite = new AgentTestSuite("wizard", null, null, null,
                List.of(new AgentTestSuite.ToolMock("getAvailability", null, new AgentTestSuite.MockResponse(200, "3"))),
                List.of(new TestCase("tools", null, null, null, List.of(new Turn("hello", null, expect)))));

        AgentTestRun run = runner(engine, 4).run(started(false), suite);

        assertEquals(AgentTestRun.Status.PASSED, run.status(), () -> String.valueOf(run.cases()));
    }

    /**
     * A run holds one of a node's few run slots for as long as it runs — up to
     * 2,000 turns of up to 900 s each. Cancel must free it without waiting for the
     * turn in flight, and still end and delete the conversation.
     */
    @Test
    @DisplayName("cancel stops a run mid-turn: CANCELLED, the conversation ended and deleted, the run no longer active")
    void cancelStopsARunMidTurn() throws Exception {
        var engine = engine();
        engine.neverAnswer = true;
        var runner = runner(engine, 4);
        var result = CompletableFuture.supplyAsync(() -> runner.run(started(false), suite(null, null, happyPath())));
        verify(engine.service, timeout(5_000)).say(any(), anyString(), anyString(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(),
                any());

        assertTrue(runner.cancel(RUN_ID, "bob"));
        AgentTestRun run = result.get(10, TimeUnit.SECONDS);

        assertEquals(AgentTestRun.Status.CANCELLED, run.status());
        assertTrue(run.error().contains("bob"), run.error());
        AttemptResult attempt = run.cases().getFirst().attempts().getFirst();
        assertFalse(attempt.passed());
        assertTrue(attempt.error().contains("cancelled"), attempt.error());
        String conversationId = engine.conversations.keySet().iterator().next();
        verify(engine.service).endConversation(conversationId, AgentTestConversations.SYSTEM_ACTOR);
        verify(conversationStore).purgeAgentTestConversation(conversationId, RUN_ID);
        assertFalse(runner.isActive(RUN_ID));
        assertFalse(runner.cancel(RUN_ID, "bob"), "a finished run is not cancellable");
        verify(runStore).update(run);
    }

    @Test
    @DisplayName("a run not executing on this node cannot be cancelled here")
    void unknownRunIsNotCancelled() throws Exception {
        assertFalse(runner(engine(), 4).cancel(RUN_ID, "bob"));
    }

    /**
     * Other replicas tell a live run from an orphan by its heartbeat. The final
     * write must be the last one: a heartbeat after it would put RUNNING back.
     */
    @Test
    @DisplayName("a running run's heartbeat is refreshed by compare-and-swap, and nothing is written after the final record")
    void heartbeatRunsUntilTheFinalWrite() throws Exception {
        var engine = engine();
        engine.neverAnswer = true;
        var runner = new AgentTestRunner(engine.service, runStore, conversationStore, auditLedger, new SimpleMeterRegistry(), 4, 50, 20);
        var result = CompletableFuture.supplyAsync(() -> runner.run(startedWithHeartbeat(5L), suite(null, null, happyPath())));
        verify(runStore, timeout(5_000).atLeast(2)).updateIfHeartbeat(argThat(r -> r.status() == AgentTestRun.Status.RUNNING), anyLong());

        runner.cancel(RUN_ID, "bob");
        AgentTestRun finished = result.get(10, TimeUnit.SECONDS);
        Thread.sleep(100);

        var records = ArgumentCaptor.forClass(AgentTestRun.class);
        var expected = ArgumentCaptor.forClass(Long.class);
        verify(runStore, atLeast(3)).updateIfHeartbeat(records.capture(), expected.capture());
        assertEquals(finished, records.getAllValues().getLast(), "the final record is the last write");
        // Each write expects the heartbeat the one before stored: a chain no other
        // writer can join.
        assertEquals(5L, expected.getAllValues().getFirst());
        for (int i = 1; i < expected.getAllValues().size(); i++) {
            assertEquals(records.getAllValues().get(i - 1).heartbeatAt(), expected.getAllValues().get(i));
        }
        verify(runStore, never()).update(any());
    }

    /** A store with the real compare-and-swap on the heartbeat. */
    private AtomicReference<AgentTestRun> casRunStore(AgentTestRun first) throws Exception {
        var stored = new AtomicReference<>(first);
        doAnswer(inv -> {
            AgentTestRun current = stored.get();
            if (!inv.getArgument(1).equals(current.heartbeatAt()) || !stored.compareAndSet(current, inv.getArgument(0))) {
                throw new IResourceStore.ResourceModifiedException("changed");
            }
            return null;
        }).when(runStore).updateIfHeartbeat(any(AgentTestRun.class), anyLong());
        when(runStore.read(anyString())).thenAnswer(inv -> stored.get());
        return stored;
    }

    @Test
    @DisplayName("who cancels a run is recorded before the run stops, so an erasure in between keeps the name out")
    void erasedWhileTheCancellationIsPending() throws Exception {
        var engine = engine();
        engine.neverAnswer = true;
        var stored = casRunStore(startedWithHeartbeat(5L));
        var runner = new AgentTestRunner(engine.service, runStore, conversationStore, auditLedger, new SimpleMeterRegistry(), 4, 50, 20);
        // Every heartbeat and the final record come after the erasure.
        var erased = new AtomicBoolean();
        var cas = new AtomicInteger();
        doAnswer(inv -> {
            AgentTestRun next = inv.getArgument(0);
            AgentTestRun current = stored.get();
            if (!inv.getArgument(1).equals(current.heartbeatAt())) {
                throw new IResourceStore.ResourceModifiedException("changed");
            }
            stored.set(next);
            cas.incrementAndGet();
            if (AgentTestRun.cancelledText("bob").equals(next.error()) && erased.compareAndSet(false, true)) {
                stored.set(next.withoutPerson("bob", "pseudonym"));
            }
            return null;
        }).when(runStore).updateIfHeartbeat(any(AgentTestRun.class), anyLong());
        var result = CompletableFuture.supplyAsync(() -> runner.run(startedWithHeartbeat(5L), suite(null, null, happyPath())));
        verify(engine.service, timeout(5_000)).say(any(), anyString(), anyString(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(),
                any());

        assertTrue(runner.cancel(RUN_ID, "bob"));
        assertTrue(erased.get(), "the record names who cancelled before cancel() returns");
        AgentTestRun run = result.get(10, TimeUnit.SECONDS);

        assertEquals(AgentTestRun.Status.CANCELLED, stored.get().status());
        assertEquals(AgentTestRun.cancelledText("pseudonym"), stored.get().error());
        assertEquals("pseudonym", stored.get().cancelledBy());
        assertEquals(stored.get(), run);
    }

    @Test
    @DisplayName("a cancellation the store cannot record still stops the run, and names nobody")
    void cancellationThatCannotBeRecorded() throws Exception {
        var engine = engine();
        engine.neverAnswer = true;
        var stored = casRunStore(startedWithHeartbeat(5L));
        var runner = new AgentTestRunner(engine.service, runStore, conversationStore, auditLedger, new SimpleMeterRegistry(), 4, 50, 60_000);
        var result = CompletableFuture.supplyAsync(() -> runner.run(startedWithHeartbeat(5L), suite(null, null, happyPath())));
        verify(engine.service, timeout(5_000)).say(any(), anyString(), anyString(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(),
                any());
        doThrow(new IResourceStore.ResourceStoreException("down")).doAnswer(inv -> {
            stored.set(inv.getArgument(0));
            return null;
        }).when(runStore).updateIfHeartbeat(any(AgentTestRun.class), anyLong());

        assertTrue(runner.cancel(RUN_ID, "bob"));
        result.get(10, TimeUnit.SECONDS);

        assertEquals(AgentTestRun.Status.CANCELLED, stored.get().status());
        assertFalse(stored.get().error().contains("bob"), stored.get().error());
        assertNull(stored.get().cancelledBy());
    }

    /**
     * Another node saw the heartbeat stop and closed the run as ABORTED. The
     * owner's next beat fails its compare-and-swap: it must stop the run, not write
     * RUNNING (or its own verdict) back over what pollers already saw.
     */
    @Test
    @DisplayName("a run closed by another node stops at its next heartbeat and writes nothing back")
    void lostOwnershipStopsTheRun() throws Exception {
        var engine = engine();
        engine.neverAnswer = true;
        doThrow(new IResourceStore.ResourceModifiedException("heartbeat changed")).when(runStore).updateIfHeartbeat(any(), anyLong());
        var runner = new AgentTestRunner(engine.service, runStore, conversationStore, auditLedger, new SimpleMeterRegistry(), 4, 50, 20);

        AgentTestRun run = CompletableFuture.supplyAsync(() -> runner.run(startedWithHeartbeat(5L), suite(null, null, happyPath())))
                .get(10, TimeUnit.SECONDS);

        assertNotNull(run);
        verify(runStore, never()).update(any());
        verify(auditLedger, never()).submit(any());
        assertFalse(runner.isActive(RUN_ID));
    }

    /**
     * A turn given up on can finish in the engine after its conversation was ended
     * and deleted, and write it back: once it completes, the conversation is
     * deleted again.
     */
    @Test
    @DisplayName("a conversation whose abandoned turn finishes late is deleted again")
    void abandonedTurnIsPurgedAgainWhenItFinishes() throws Exception {
        var engine = engine();
        engine.neverAnswer = true;
        var runner = runner(engine, 4);
        var result = CompletableFuture.supplyAsync(() -> runner.run(started(false), suite(null, null, happyPath())));
        verify(engine.service, timeout(5_000)).say(any(), anyString(), anyString(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(),
                any());
        runner.cancel(RUN_ID, "bob");
        result.get(10, TimeUnit.SECONDS);
        String conversationId = engine.conversations.keySet().iterator().next();
        verify(conversationStore, times(1)).purgeAgentTestConversation(conversationId, RUN_ID);

        engine.unanswered.getFirst().onComplete(null);

        verify(conversationStore, timeout(15_000).times(2)).purgeAgentTestConversation(conversationId, RUN_ID);
    }

    @Test
    @DisplayName("a test conversation that could not be deleted is noted on the record, and the result stays")
    void failedDeleteIsNotedOnTheRecord() throws Exception {
        var stored = storeBackedRunStore();
        doThrow(new IllegalStateException("db down")).when(conversationStore).purgeAgentTestConversation(anyString(), anyString());

        runner(engine(), 4).run(started(false), suite(null, null, happyPath()));

        assertEquals(AgentTestRun.CLEANUP_PENDING, stored.get().conversationCleanup());
        assertEquals(AgentTestRun.Status.PASSED, stored.get().status());
        assertNull(stored.get().error());
    }

    @Test
    @DisplayName("a delete that fails after the record was stored is noted on it as well")
    void failedLateDeleteIsNotedOnTheRecord() throws Exception {
        var stored = storeBackedRunStore();
        doNothing().doThrow(new IllegalStateException("db down")).when(conversationStore).purgeAgentTestConversation(anyString(), anyString());
        var engine = engine();
        engine.neverAnswer = true;
        var testCase = new TestCase("slow", null, null, null, List.of(new Turn("hello", null, null)));

        AgentTestRun run = runner(engine, 4).run(started(false), suite(new Defaults(null, null, null, null, 1), null, testCase));
        assertNull(stored.get().conversationCleanup());
        long heartbeat = stored.get().heartbeatAt();
        engine.unanswered.getFirst().onComplete(null);

        verify(runStore, timeout(15_000)).updateIfHeartbeat(argThat(r -> AgentTestRun.CLEANUP_PENDING.equals(r.conversationCleanup())),
                eq(heartbeat));
        assertEquals(run.status(), stored.get().status());
        assertEquals(run.cases(), stored.get().cases());
        assertEquals(heartbeat + 1, stored.get().heartbeatAt());
    }

    @Test
    @DisplayName("if the result cannot be stored, a terminal ERROR record replaces RUNNING")
    void storeFailureLeavesATerminalRecord() throws Exception {
        doThrow(new IllegalStateException("document too large")).doNothing().when(runStore).update(any(AgentTestRun.class));

        runner(engine(), 4).run(started(false), suite(null, null, happyPath()));

        var captor = ArgumentCaptor.forClass(AgentTestRun.class);
        verify(runStore, times(2)).update(captor.capture());
        AgentTestRun fallback = captor.getAllValues().get(1);
        assertEquals(AgentTestRun.Status.ERROR, fallback.status());
        assertTrue(fallback.cases().isEmpty(), "the per-case detail is dropped");
        assertTrue(fallback.error().contains("could not be stored"), fallback.error());
    }

    /**
     * The terminal record is written when the run returns, but an abandoned turn
     * can complete after that. Its spend is added to the stored record and written
     * to the audit ledger, so the reported cost is not too low.
     */
    @Test
    @DisplayName("a turn that completes after the run returned adds its cost to the stored record and the audit ledger")
    void lateChargeAdjustsTheStoredRecord() throws Exception {
        var stored = storeBackedRunStore();
        var engine = engine();
        engine.neverAnswer = true;
        var testCase = new TestCase("slow", null, null, null, List.of(new Turn("hello", null, null)));
        var runner = runner(engine, 4);

        AgentTestRun run = runner.run(started(false), suite(new Defaults(null, null, null, null, 1), null, testCase));

        assertEquals(0.0, stored.get().totalCostUsd(), "nothing was paid for as far as the run knew");
        String conversationId = engine.conversations.keySet().iterator().next();
        var conversation = engine.conversations.get(conversationId);
        ScriptedEngine.apply(conversation, Step.of(List.of("think"), "late").costing(0.4));
        engine.unanswered.getFirst()
                .onComplete(ConversationMemoryUtilities.convertSimpleConversationMemorySnapshot(conversation, true, true, null));

        verify(auditLedger, timeout(10_000).times(2)).submit(any());
        assertEquals(0.4, stored.get().totalCostUsd(), 1e-9);
        assertEquals(List.of("scripted-model"), stored.get().models());
        assertEquals(run.status(), stored.get().status(), "the verdict is not touched");
        assertEquals(run.cases(), stored.get().cases());
        var entries = ArgumentCaptor.forClass(AuditEntry.class);
        verify(auditLedger, times(2)).submit(entries.capture());
        AuditEntry late = entries.getAllValues().stream().filter(e -> e.actions().contains(AgentTestRunner.AUDIT_LATE_CHARGE_ACTION))
                .findFirst().orElseThrow();
        assertEquals(0.4, late.cost(), 1e-9, "the ledger entry carries only the added cost");
    }

    @Test
    @DisplayName("two late charges both land, even when another adjustment wins the compare-and-swap first")
    void lateChargesAreNotLostToTheCompareAndSwap() throws Exception {
        var stored = storeBackedRunStore();
        var raced = new AtomicBoolean();
        doAnswer(inv -> {
            if (raced.compareAndSet(false, true)) {
                // someone else adjusted the record between our read and our write
                var current = stored.get();
                stored.set(new AgentTestRun(current.id(), current.suiteId(), current.suiteVersion(), current.suiteName(), current.agentId(),
                        current.agentVersion(), current.status(), current.startedBy(), current.startedAt(), current.finishedAt(),
                        current.durationMs(), current.totalCostUsd() + 1.0, current.maxCostPerRun(), current.costCeilingReached(),
                        current.models(), current.casesTotal(), current.casesPassed(), current.casesFailed(), current.cases(),
                        current.keepConversations(), current.error(), current.ownerNode(), current.heartbeatAt() + 1));
                throw new IResourceStore.ResourceModifiedException("raced");
            }
            stored.set(inv.getArgument(0));
            return null;
        }).when(runStore).updateIfHeartbeat(any(AgentTestRun.class), anyLong());
        var engine = engine();
        engine.neverAnswer = true;
        var testCase = new TestCase("slow", null, null, null, List.of(new Turn("hello", null, null)));
        var runner = runner(engine, 4);
        runner.run(started(false), suite(new Defaults(null, null, null, null, 1), null, testCase));
        String conversationId = engine.conversations.keySet().iterator().next();
        var conversation = engine.conversations.get(conversationId);
        ScriptedEngine.apply(conversation, Step.of(List.of("think"), "late").costing(0.4));

        engine.unanswered.getFirst()
                .onComplete(ConversationMemoryUtilities.convertSimpleConversationMemorySnapshot(conversation, true, true, null));

        verify(auditLedger, timeout(10_000).times(2)).submit(any());
        assertEquals(1.4, stored.get().totalCostUsd(), 1e-9, "the other adjustment and ours");
    }

    @Test
    @DisplayName("the ledger hands out nothing before the record is stored, then each charge exactly once")
    void ledgerHandsOutEachChargeOnce() {
        var ledger = new AgentTestRunner.LateChargeLedger();
        var cost = new DoubleAdder();
        Set<String> models = ConcurrentHashMap.newKeySet();
        cost.add(1.0);
        models.add("m1");
        ledger.accounted(1.0, List.of("m1"));
        cost.add(0.5);
        models.add("m2");

        assertNull(ledger.takeIfStored(cost, models), "the final write has not happened");
        var collected = ledger.markStored(cost, models);
        assertEquals(0.5, collected.costUsd(), 1e-9, "what arrived before the write is collected");
        assertEquals(List.of("m2"), collected.models());
        assertNull(ledger.takeIfStored(cost, models), "nothing new");

        cost.add(0.25);
        var next = ledger.takeIfStored(cost, models);
        assertEquals(0.25, next.costUsd(), 1e-9);
        assertTrue(next.models().isEmpty());
        ledger.giveBack(next);
        assertEquals(0.25, ledger.takeIfStored(cost, models).costUsd(), 1e-9, "a failed write is offered again");
    }

    @Test
    @DisplayName("a gated call too large to be shown is recorded with its values masked by name")
    void largeGatedCallIsMasked() {
        var call = new PendingToolCallBatch.PendingToolCall();
        call.setArgumentsRaw("{\"tokenAddress\":\"0xfixture-address-1\",\"pad\":\"" + "x".repeat(40_000) + "\"}");

        var recorded = AgentTestRunner.gatedCalls(List.of(call), null, text -> text).getFirst();

        assertTrue(recorded.arguments().startsWith("{\"tokenAddress\":\"<REDACTED>\""), recorded.arguments().substring(0, 60));
        assertEquals(Boolean.TRUE, recorded.argumentsTruncated());
    }

    /** A run store that keeps the last record written, for read-modify-write. */
    private AtomicReference<AgentTestRun> storeBackedRunStore() throws Exception {
        var stored = new AtomicReference<AgentTestRun>();
        doAnswer(inv -> {
            stored.set(inv.getArgument(0));
            return null;
        }).when(runStore).update(any(AgentTestRun.class));
        doAnswer(inv -> {
            stored.set(inv.getArgument(0));
            return null;
        }).when(runStore).updateIfHeartbeat(any(AgentTestRun.class), anyLong());
        when(runStore.read(anyString())).thenAnswer(inv -> stored.get());
        return stored;
    }
}
