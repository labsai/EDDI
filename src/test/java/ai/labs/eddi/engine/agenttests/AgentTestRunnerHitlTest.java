/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.agenttests;

import ai.labs.eddi.configs.agenttests.model.AgentTestSuite;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.Approval;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.CallApproval;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.Capture;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.Defaults;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.Expectation;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.MockResponse;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.TestCase;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.ToolCallExpectation;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.ToolMock;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.Turn;
import ai.labs.eddi.configs.hitl.HitlTimeoutPolicy;
import ai.labs.eddi.engine.agenttests.ScriptedEngine.Step;
import ai.labs.eddi.engine.agenttests.model.AgentTestRun;
import ai.labs.eddi.engine.agenttests.model.AgentTestRun.TurnResult;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.internal.HitlTimeoutHandlers;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.memory.ConversationPurgeService;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.VaultGrantChecker;
import ai.labs.eddi.secrets.model.SecretMetadata;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * Suites that decide HITL pauses. The agent is the scripted engine: a turn that
 * proposes {@code post_courses} pauses for approval (a TOOL_CALL pause with the
 * call's arguments in the batch, as the real gate stores it), and the resume
 * runs the approved calls through the real mock registry, as the resumed tool
 * loop does.
 */
@DisplayName("AgentTestRunner — HITL decisions")
class AgentTestRunnerHitlTest {

    private static final String RUN_ID = "0123456789abcdef01234567";
    private static final String AGENT_ID = "abcdefabcdefabcdefabcdef";
    private static final String CREATE_ARGS = "{\"title\":\"Onboarding\",\"seats\":30}";
    private static final String CREATED = "{\"httpCode\":201,\"body\":{\"data\":{\"course\":{\"id\":\"c-42\"}}}}";

    /** Turn 1 proposes the gated call; turn 2 adds sessions to the course. */
    private static final Function<String, Step> AGENT = input -> switch (input) {
        case "create the onboarding program" -> Step.of(List.of("propose"), "I will create it.").gating("post_courses", CREATE_ARGS,
                HitlTimeoutPolicy.AUTO_REJECT);
        case "wait forever" -> Step.of(List.of("propose"), "I will create it.").gating("post_courses", CREATE_ARGS,
                HitlTimeoutPolicy.WAIT_INDEFINITELY);
        case "two at once" -> Step.of(List.of("propose"), "Two calls.").gating("post_courses", CREATE_ARGS, null).gating("post_mail",
                "{\"to\":\"team\"}", null);
        case "add sessions" -> Step.of(List.of("sessions"), "Added 25 sessions.");
        case "hello" -> Step.of(List.of("greet"), "Hi.");
        default -> Step.of(List.of("fallback"), "Sorry?");
    };

    private static ScriptedEngine engine() throws Exception {
        var engine = new ScriptedEngine(Step.of(List.of("CONVERSATION_START"), "Welcome"), AGENT);
        engine.resumeScript = (decision, input) -> switch (decision.getVerdict()) {
            case APPROVED -> Step.of(List.of("created"), "Created the course.").returning("post_courses", CREATED);
            case REJECTED -> Step.of(List.of("declined"), "I could not create it: " + decision.getNote()
                    + ("system:timeout".equals(decision.getDecidedBy()) ? " (the approval timed out)" : ""));
        };
        engine.toolCallsWithArgsByInput.put("add sessions", List.<String[]>of(new String[]{"post_sessions", "{\"courseId\":\"c-42\",\"count\":25}"}));
        return engine;
    }

    private static AgentTestRunner runner(ScriptedEngine engine) {
        return runner(engine, null);
    }

    private static AgentTestRunner runner(ScriptedEngine engine, AgentTestSecrets secrets) {
        return new AgentTestRunner(engine.service, mock(IAgentTestRunStore.class), mock(ConversationPurgeService.class),
                mock(AuditLedgerService.class), new SimpleMeterRegistry(),
                HitlTimeoutHandlers.of(engine.service, new SimpleMeterRegistry()), secrets, 1, 50, 30_000);
    }

    private static final String VAULT_REF = "${vault:crm-test-key}";
    private static final String PLAINTEXT = "Pl4intext-0nly-1n-memory";

    /**
     * Secrets backed by a vault holding {@link #VAULT_REF}, granted to
     * {@code allowedAgents}.
     */
    private static AgentTestSecrets vault(SecretResolver resolver, List<String> allowedAgents) {
        var checker = mock(VaultGrantChecker.class);
        when(checker.metadataOf(any())).thenReturn(new SecretMetadata("default", "crm-test-key", null, null, null, null, null, allowedAgents));
        when(resolver.resolveValue(eq(VAULT_REF), any())).thenReturn(PLAINTEXT);
        return new AgentTestSecrets(resolver, checker);
    }

    private static AgentTestRun started() {
        return new AgentTestRun(RUN_ID, "bbbbbbbbbbbbbbbbbbbbbbbb", 1, "hitl", AGENT_ID, 1, AgentTestRun.Status.RUNNING, "alice", 1L, null, null,
                null, null, null, null, null, null, null, null, false, null, null, null);
    }

    private static List<ToolMock> mocks() {
        return List.of(new ToolMock("post_courses", null, new MockResponse(201, Map.of("data", Map.of("course", Map.of("id", "c-42"))))),
                new ToolMock("post_sessions", null, new MockResponse(200, Map.of("ok", true))),
                new ToolMock("post_mail", null, new MockResponse(200, "sent")));
    }

    private static AgentTestSuite suite(Defaults defaults, TestCase... cases) {
        return new AgentTestSuite("hitl", null, defaults, null, mocks(), List.of(cases));
    }

    private static Expectation expect(List<ToolCallExpectation> toolCalled, List<String> toolNotCalled, String outputContains,
                                      String state, List<ToolCallExpectation> approvalRequested) {
        return new Expectation(null, null, null, outputContains, null, toolCalled, toolNotCalled, null, null, state, approvalRequested, null);
    }

    private static TurnResult turn(AgentTestRun run, int caseIndex, int turnIndex) {
        return run.cases().get(caseIndex).attempts().getFirst().turns().get(turnIndex);
    }

    @Test
    @DisplayName("approved: the gated call is resumed through the engine's resume, executes against its mock, and the expectations see it")
    void approvedCallExecutes() throws Exception {
        var engine = engine();
        var create = new Turn("create the onboarding program", null,
                expect(List.of(new ToolCallExpectation("post_courses", null)), null, "Created", "READY",
                        List.of(new ToolCallExpectation("post_courses", Map.of("title", "Onboarding", "seats", Map.of("gte", 21))))),
                new Approval("APPROVED", "go ahead", null), null);

        AgentTestRun run = runner(engine).run(started(), suite(null, new TestCase("approve", null, null, null, List.of(create))));

        assertEquals(AgentTestRun.Status.PASSED, run.status(), () -> String.valueOf(run.cases()));
        HitlDecision decision = engine.decisions.getFirst();
        assertEquals(HitlDecision.HitlVerdict.APPROVED, decision.getVerdict());
        assertEquals("go ahead", decision.getNote());
        assertEquals("alice", decision.getDecidedBy(), "decided as the run's starter, a person, not system:* or the synthetic owner");
        assertNotNull(decision.getPauseId(), "bound to the pause it was made for");
        assertNotNull(decision.getPlanHash(), "and to its plan (the scripted engine refuses a person's decision without it)");
        TurnResult result = turn(run, 0, 0);
        assertEquals(List.of("post_courses"), result.toolCalls(), "the call that ran after the approval");
        var approval = result.approvals().getFirst();
        assertEquals("TOOL_CALL", approval.pauseType());
        assertEquals("APPROVED", approval.decision());
        assertEquals("READY", approval.stateAfter());
        assertEquals(CREATE_ARGS, approval.calls().getFirst().arguments());
        assertEquals("APPROVED", approval.calls().getFirst().decision());
        assertEquals(CREATE_ARGS, result.toolCallDetails().getFirst().arguments());
        assertEquals("MOCKED", result.toolCallDetails().getFirst().outcome());
    }

    @Test
    @DisplayName("rejected: the agent gets the rejection with the note, and the gated call never executes")
    void rejectedCallNeverExecutes() throws Exception {
        var engine = engine();
        var create = new Turn("create the onboarding program", null,
                expect(null, List.of("post_courses"), "not this quarter", "READY", List.of(new ToolCallExpectation("post_courses", null))),
                new Approval("REJECTED", "not this quarter", null), null);

        AgentTestRun run = runner(engine).run(started(), suite(null, new TestCase("reject", null, null, null, List.of(create))));

        assertEquals(AgentTestRun.Status.PASSED, run.status(), () -> String.valueOf(run.cases()));
        assertEquals(HitlDecision.HitlVerdict.REJECTED, engine.decisions.getFirst().getVerdict());
        TurnResult result = turn(run, 0, 0);
        assertEquals(List.of(), result.toolCalls(), "nothing ran");
        assertNull(result.toolCallDetails());
        assertEquals("REJECTED", result.approvals().getFirst().calls().getFirst().decision());
    }

    @Test
    @DisplayName("timeout: the pause's real timeout policy decides it (AUTO_REJECT, as system:timeout), without waiting")
    void timeoutRunsTheRealPolicy() throws Exception {
        var engine = engine();
        var create = new Turn("create the onboarding program", null,
                expect(null, List.of("post_courses"), "timed out", "READY", List.of(new ToolCallExpectation("post_courses", null))),
                new Approval("TIMEOUT", null, null), null);

        long start = System.nanoTime();
        AgentTestRun run = runner(engine).run(started(), suite(null, new TestCase("timeout", null, null, null, List.of(create))));

        assertEquals(AgentTestRun.Status.PASSED, run.status(), () -> String.valueOf(run.cases()));
        assertTrue(System.nanoTime() - start < 20_000_000_000L, "no wall-clock wait");
        HitlDecision decision = engine.decisions.getFirst();
        assertEquals("system:timeout", decision.getDecidedBy(), "the timeout handler's decision, not the runner's");
        assertEquals(HitlDecision.HitlVerdict.REJECTED, decision.getVerdict());
        assertNotNull(decision.getPauseId());
        var approval = turn(run, 0, 0).approvals().getFirst();
        assertEquals("TIMEOUT", approval.decision());
        assertEquals("AUTO_REJECT", approval.timeoutPolicy());
        assertEquals("READY", approval.stateAfter());
    }

    @Test
    @DisplayName("timeout under WAIT_INDEFINITELY: nothing decides the pause, which the turn reports")
    void timeoutUnderWaitIndefinitely() throws Exception {
        var engine = engine();
        var wait = new Turn("wait forever", null, expect(null, null, null, "AWAITING_HUMAN", null), new Approval("TIMEOUT", null, null), null);

        AgentTestRun run = runner(engine).run(started(), suite(null, new TestCase("wait", null, null, null, List.of(wait))));

        assertEquals(AgentTestRun.Status.PASSED, run.status(), () -> String.valueOf(run.cases()));
        assertTrue(engine.decisions.isEmpty());
        var approval = turn(run, 0, 0).approvals().getFirst();
        assertEquals("WAIT_INDEFINITELY", approval.timeoutPolicy());
        assertEquals("AWAITING_HUMAN", approval.stateAfter());
        assertNull(approval.error(), "nothing to apply is not a failure to apply");
    }

    @Test
    @DisplayName("capture: the id an approved call returned is carried into the next turn's argsSubset")
    void captureIsCarriedIntoTheNextTurn() throws Exception {
        var engine = engine();
        var create = new Turn("create the onboarding program", null, null, null, Map.of("createdId", new Capture("post_courses",
                "$.body.data.course.id")));
        var sessions = new Turn("add sessions", null,
                expect(List.of(new ToolCallExpectation("post_sessions", Map.of("courseId", "${createdId}", "count", Map.of("gt", 20)))), null,
                        null, null, null));
        // A suite-wide default approves every pause.
        var defaults = new Defaults(null, null, null, null, null, new Approval("APPROVED", null, null), null);

        AgentTestRun run = runner(engine).run(started(), suite(defaults, new TestCase("carry", null, null, null, List.of(create, sessions))));

        assertEquals(AgentTestRun.Status.PASSED, run.status(), () -> String.valueOf(run.cases()));
        assertEquals(Map.of("createdId", "c-42"), turn(run, 0, 0).captured());
    }

    @Test
    @DisplayName("capture: a later turn that used another id fails, naming what it expected")
    void captureMismatchFails() throws Exception {
        var engine = engine();
        engine.toolCallsWithArgsByInput.put("add sessions", List.<String[]>of(new String[]{"post_sessions", "{\"courseId\":\"c-1\",\"count\":25}"}));
        var create = new Turn("create the onboarding program", null, null, new Approval("APPROVED", null, null),
                Map.of("createdId", new Capture(null, "$.body.data.course.id")));
        var sessions = new Turn("add sessions", null,
                expect(List.of(new ToolCallExpectation("post_sessions", Map.of("courseId", "${createdId}"))), null, null, null, null));

        AgentTestRun run = runner(engine).run(started(), suite(null, new TestCase("carry", null, null, null, List.of(create, sessions))));

        assertEquals(AgentTestRun.Status.FAILED, run.status());
        assertEquals("toolCalled", turn(run, 0, 1).failures().getFirst().expectation());
    }

    @Test
    @DisplayName("perCall: one call approved and one rejected, keyed by tool name and sent by call id")
    void perCallDecisions() throws Exception {
        var engine = engine();
        var both = new Turn("two at once", null, expect(List.of(new ToolCallExpectation("post_courses", null)), List.of("post_mail"), null,
                null, null), new Approval("APPROVED", "mail later", Map.of("post_mail", new CallApproval("REJECTED", null))), null);

        AgentTestRun run = runner(engine).run(started(), suite(null, new TestCase("mixed", null, null, null, List.of(both))));

        assertEquals(AgentTestRun.Status.PASSED, run.status(), () -> String.valueOf(run.cases()));
        var toolDecisions = engine.decisions.getFirst().getToolDecisions();
        assertEquals(Map.of("call-2", HitlDecision.HitlVerdict.REJECTED),
                Map.of("call-2", toolDecisions.get("call-2").getVerdict()));
        assertEquals(1, toolDecisions.size());
    }

    @Test
    @DisplayName("a fixture marker is sent as secret context on every turn and again with the decision, unresolved")
    void secretContextIsSentAgainOnResume() throws Exception {
        var engine = engine();
        var resolver = mock(SecretResolver.class);
        var create = new Turn("create the onboarding program", null, null, new Approval("APPROVED", null, null), null);
        var testCase = new TestCase("secret", null, null, null, List.of(create), null, Map.of("userToken", "fixture-test-token"));

        runner(engine, vault(resolver, List.of("*"))).run(started(), suite(null, testCase));

        var sent = engine.contexts.getFirst().get("userToken");
        assertEquals(Boolean.TRUE, sent.getSecret());
        assertEquals("fixture-test-token", sent.getValue());
        var resent = engine.decisions.getFirst().getContext().get("userToken");
        assertEquals("fixture-test-token", resent.getValue());
        assertEquals(Boolean.TRUE, resent.getSecret());
        verify(resolver, never()).resolveValue(anyString(), any());
    }

    @Test
    @DisplayName("a vault reference is resolved in memory for the agent, sent, re-sent on resume, and never reaches the run record")
    void vaultReferenceIsResolvedButNeverRecorded() throws Exception {
        var engine = engine();
        var resolver = mock(SecretResolver.class);
        var create = new Turn("create the onboarding program", null, null, new Approval("APPROVED", null, null), null);
        var testCase = new TestCase("vault", null, null, null, List.of(create, new Turn("add sessions", null, null)), null,
                Map.of("userToken", VAULT_REF));

        AgentTestRun run = runner(engine, vault(resolver, List.of(AGENT_ID))).run(started(), suite(null, testCase));

        assertEquals(AgentTestRun.Status.PASSED, run.status(), () -> String.valueOf(run.cases()));
        // Both turns and the resume send the resolved value; the start does too
        // (resolved each time).
        assertTrue(engine.contexts.stream().allMatch(c -> PLAINTEXT.equals(c.get("userToken").getValue())));
        assertEquals(PLAINTEXT, engine.decisions.getFirst().getContext().get("userToken").getValue());
        verify(resolver, atLeast(3)).resolveValue(VAULT_REF, SecretAccess.agent(AGENT_ID));
        // Every lookup, the resume's included, is made as the tested agent: one made
        // under
        // any other access would pass the count above.
        verify(resolver, never()).resolveValue(eq(VAULT_REF), argThat(access -> !SecretAccess.agent(AGENT_ID).equals(access)));
        String record = new ObjectMapper().writeValueAsString(run);
        assertFalse(record.contains(PLAINTEXT), "the run record never holds the resolved value");
    }

    @Test
    @DisplayName("a vault reference not granted to the agent under test fails the case clearly, and nothing is sent")
    void ungrantedVaultReferenceFailsTheCase() throws Exception {
        var engine = engine();
        var resolver = mock(SecretResolver.class);
        var testCase = new TestCase("ungranted", null, null, null, List.of(new Turn("hello", null, null)), null,
                Map.of("userToken", VAULT_REF));

        AgentTestRun run = runner(engine, vault(resolver, List.of("another-agent"))).run(started(), suite(null, testCase));

        assertEquals(AgentTestRun.Status.FAILED, run.status());
        String error = run.cases().getFirst().attempts().getFirst().error();
        assertTrue(error.contains("secretContext.userToken") && error.contains("not granted"), error);
        verify(resolver, never()).resolveValue(anyString(), any());
        verify(engine.service, never()).startConversation(any(), anyString(), anyString(), any());
        assertFalse(new ObjectMapper().writeValueAsString(run).contains(PLAINTEXT));
    }

    @Test
    @DisplayName("a grant the resolver refuses for the agent under test fails the case as not granted, and nothing is sent (#1179)")
    void grantRefusedAtResolutionFailsTheCase() throws Exception {
        // The metadata read before still admitted the agent; the grant was narrowed
        // before the value was read, and the resolver — asked for the agent under
        // test — refuses it.
        var engine = engine();
        var resolver = mock(SecretResolver.class);
        var secrets = vault(resolver, List.of(AGENT_ID));
        when(resolver.resolveValue(VAULT_REF, SecretAccess.agent(AGENT_ID)))
                .thenThrow(new SecretResolver.SecretNotGrantedException("not granted"));
        var testCase = new TestCase("narrowed", null, null, null, List.of(new Turn("hello", null, null)), null,
                Map.of("userToken", VAULT_REF));

        AgentTestRun run = runner(engine, secrets).run(started(), suite(null, testCase));

        assertEquals(AgentTestRun.Status.FAILED, run.status());
        String error = run.cases().getFirst().attempts().getFirst().error();
        assertTrue(error.contains("secretContext.userToken") && error.contains("not granted to the agent under test"), error);
        verify(engine.service, never()).startConversation(any(), anyString(), anyString(), any());
    }

    @Test
    @DisplayName("a vault reference that does not resolve is never sent as its literal text")
    void unresolvedVaultReferenceIsNotSentLiterally() throws Exception {
        var engine = engine();
        var resolver = mock(SecretResolver.class);
        var secrets = vault(resolver, List.of("*"));
        when(resolver.resolveValue(eq(VAULT_REF), any())).thenReturn(VAULT_REF); // the resolver's pass-through
        var testCase = new TestCase("missing", null, null, null, List.of(new Turn("hello", null, null)), null,
                Map.of("userToken", VAULT_REF));

        AgentTestRun run = runner(engine, secrets).run(started(), suite(null, testCase));

        assertTrue(run.cases().getFirst().attempts().getFirst().error().contains("could not be resolved"));
        verify(engine.service, never()).startConversation(any(), anyString(), anyString(), any());
    }

    @Test
    @DisplayName("an approval expectation without a decision observes the pause and leaves it waiting")
    void observedButUndecided() throws Exception {
        var engine = engine();
        var create = new Turn("create the onboarding program", null,
                expect(null, null, null, "AWAITING_HUMAN", List.of(new ToolCallExpectation("post_courses", Map.of("title", "Onboarding")))));

        AgentTestRun run = runner(engine).run(started(), suite(null, new TestCase("observe", null, null, null, List.of(create))));

        assertEquals(AgentTestRun.Status.PASSED, run.status(), () -> String.valueOf(run.cases()));
        verify(engine.service, never()).resumeConversation(anyString(), any(), any(), any(), any(), any());
        var approval = turn(run, 0, 0).approvals().getFirst();
        assertNull(approval.decision());
        assertEquals(CREATE_ARGS, approval.calls().getFirst().arguments());
    }

    @Test
    @DisplayName("approvalRequested fails when the gated arguments differ; noApprovalRequested fails on a pause")
    void approvalExpectationsFail() throws Exception {
        var engine = engine();
        var wrongArgs = new Turn("create the onboarding program", null,
                expect(null, null, null, null, List.of(new ToolCallExpectation("post_courses", Map.of("title", "Offboarding")))));
        var noPause = new Turn("create the onboarding program", null,
                new Expectation(null, null, null, null, null, null, null, null, null, null, null, true), new Approval("APPROVED", null, null),
                null);
        var quiet = new Turn("hello", null, new Expectation(null, null, null, null, null, null, null, null, null, null, null, true));

        AgentTestRun run = runner(engine).run(started(),
                suite(null, new TestCase("args", null, null, null, List.of(wrongArgs)), new TestCase("pause", null, null, null, List.of(noPause)),
                        new TestCase("quiet", null, null, null, List.of(quiet))));

        assertEquals("approvalRequested", turn(run, 0, 0).failures().getFirst().expectation());
        assertEquals("noApprovalRequested", turn(run, 1, 0).failures().getFirst().expectation());
        assertTrue(turn(run, 2, 0).passed());
    }

    @Test
    @DisplayName("maxOutputChars bounds the recorded output")
    void outputTruncationIsConfigurable() throws Exception {
        var engine = engine();
        var defaults = new Defaults(null, null, null, null, null, null, 5);

        AgentTestRun run = runner(engine).run(started(),
                suite(defaults, new TestCase("short", null, null, null, List.of(new Turn("hello", null, null)))));

        assertEquals("Hi.", turn(run, 0, 0).output());
        var engine2 = engine();
        AgentTestRun cut = runner(engine2).run(started(),
                suite(defaults, new TestCase("cut", null, null, null, List.of(new Turn("add sessions", null, null)))));
        assertEquals("Added…", turn(cut, 0, 0).output());
    }

    @Test
    @DisplayName("recorded arguments are secret-redacted")
    void recordedArgumentsAreRedacted() throws Exception {
        var engine = engine();
        engine.toolCallsWithArgsByInput.put("hello",
                List.<String[]>of(new String[]{"post_mail", "{\"to\":\"team\",\"apiKey\":\"sk-live-0123456789abcdefghijklmnop\"}"}));

        AgentTestRun run = runner(engine).run(started(),
                suite(null, new TestCase("redact", null, null, null, List.of(new Turn("hello", null, null)))));

        String recorded = turn(run, 0, 0).toolCallDetails().getFirst().arguments();
        assertFalse(recorded.contains("sk-live-0123456789abcdefghijklmnop"), recorded);
        assertTrue(recorded.contains("team"), recorded);
    }

    @Test
    @DisplayName("a refused decision is recorded and the turn is judged on the paused state")
    void refusedDecisionIsRecorded() throws Exception {
        var engine = engine();
        doThrow(new IllegalStateException("Agent not deployed")).when(engine.service).resumeConversation(anyString(),
                any(), any(), any(), any(), any());
        var create = new Turn("create the onboarding program", null, expect(null, null, null, "AWAITING_HUMAN", null),
                new Approval("APPROVED", null, null), null);

        AgentTestRun run = runner(engine).run(started(), suite(null, new TestCase("refused", null, null, null, List.of(create))));

        var approval = turn(run, 0, 0).approvals().getFirst();
        assertTrue(approval.error().contains("Agent not deployed"), approval.error());
        assertEquals(ConversationState.AWAITING_HUMAN.name(), turn(run, 0, 0).conversationState());
    }
}
