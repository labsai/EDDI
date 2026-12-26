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
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.VaultGrantChecker;
import ai.labs.eddi.secrets.model.SecretMetadata;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The guard rails of suite-made HITL decisions: resolved secrets never reach
 * the record, live approvals take the approver's rights, the record stays
 * bounded, and every timeout policy and the abandon paths behave.
 */
@DisplayName("AgentTestRunner — HITL safety")
class AgentTestRunnerHitlSafetyTest {

    private static final String RUN_ID = "0123456789abcdef01234567";
    private static final String AGENT_ID = "abcdefabcdefabcdefabcdef";
    private static final String ARGS = "{\"title\":\"Onboarding\"}";
    /**
     * An arbitrary value under an innocent key: nothing name- or shape-based would
     * catch it.
     */
    private static final String TOKEN = "tök-7Qx9Zr2Lm4";

    private static Function<String, Step> agent(HitlTimeoutPolicy policy) {
        return input -> switch (input) {
            case "create" -> Step.of(List.of("propose"), "I will create it.").gating("post_courses", ARGS, policy);
            case "leak" -> Step.of(List.of("leak"), "Your reference is " + TOKEN + ".").returning("post_mail",
                    "{\"body\":{\"echo\":\"" + TOKEN + "\"}}");
            case "leak-gated" -> Step.of(List.of("propose"), "Gated.").gating("post_mail", "{\"memo\":\"" + TOKEN + "\"}", policy);
            case "big" -> Step.of(List.of("big"), "東京の会議室は三部屋あります");
            default -> Step.of(List.of("hi"), "Hi.");
        };
    }

    private static ScriptedEngine engine(HitlTimeoutPolicy policy) throws Exception {
        var engine = new ScriptedEngine(Step.of(List.of("CONVERSATION_START"), "Welcome"), agent(policy));
        engine.resumeScript = (decision, input) -> decision.getVerdict() == HitlDecision.HitlVerdict.APPROVED
                ? Step.of(List.of("created"), "Created.")
                : Step.of(List.of("declined"), "Not created.");
        return engine;
    }

    private static AgentTestRunner runner(ScriptedEngine engine, AgentTestSecrets secrets) {
        return new AgentTestRunner(engine.service, mock(IAgentTestRunStore.class), mock(ConversationPurgeService.class),
                mock(AuditLedgerService.class), new SimpleMeterRegistry(), HitlTimeoutHandlers.of(engine.service, new SimpleMeterRegistry()),
                secrets, 1, 50, 30_000);
    }

    private static AgentTestRun started() {
        return new AgentTestRun(RUN_ID, "bbbbbbbbbbbbbbbbbbbbbbbb", 1, "safety", AGENT_ID, 1, AgentTestRun.Status.RUNNING, "ed", 1L, null, null,
                null, null, null, null, null, null, null, null, false, null, null, null);
    }

    private static AgentTestSuite suite(Defaults defaults, List<ToolMock> mocks, TestCase... cases) {
        return new AgentTestSuite("safety", null, defaults, null, mocks, List.of(cases));
    }

    private static List<ToolMock> mocked() {
        return List.of(new ToolMock("post_courses", null, new MockResponse(201, Map.of("id", "c-42"))),
                new ToolMock("post_mail", null, new MockResponse(200, "sent")));
    }

    private static TestCase oneCase(Turn... turns) {
        return new TestCase("c", null, null, null, List.of(turns));
    }

    private static TurnResult turn(AgentTestRun run, int index) {
        return run.cases().getFirst().attempts().getFirst().turns().get(index);
    }

    private static Defaults live() {
        return new Defaults("live", null, null, null, null);
    }

    @Test
    @DisplayName("a resolved vault value is scrubbed from arguments, gated arguments, captures, outputs and failures — escaped forms too")
    void resolvedSecretNeverReachesTheRecord() throws Exception {
        var engine = engine(HitlTimeoutPolicy.WAIT_INDEFINITELY);
        String escaped = "t\\u00f6k-7Qx9Zr2Lm4"; // the value as JSON written with non-ASCII escaped
        engine.toolCallsWithArgsByInput.put("leak", List.<String[]>of(new String[]{"post_mail", "{\"note\":\"" + TOKEN + "\"}"},
                new String[]{"post_mail", "{\"note\":\"" + escaped + "\"}"}));
        var resolver = mock(SecretResolver.class);
        var checker = mock(VaultGrantChecker.class);
        when(checker.metadataOf(any())).thenReturn(new SecretMetadata("default", "crm-key", null, null, null, null, null, List.of("*")));
        when(resolver.resolveValue(eq("${vault:crm-key}"), any())).thenReturn(TOKEN);
        var leak = new Turn("leak", null, new Expectation(null, null, null, "something else", null, null, null, null, null, null), null,
                Map.of("echo", new Capture("post_mail", "$.body.echo")));
        var gated = new Turn("leak-gated", null, null, new Approval("REJECTED", null, null), null);
        var testCase = new TestCase("c", null, null, null, List.of(leak, gated), null, Map.of("ref", "${vault:crm-key}"));

        AgentTestRun run = runner(engine, new AgentTestSecrets(resolver, checker)).run(started(), suite(null, mocked(), testCase));

        String record = new ObjectMapper().writeValueAsString(run);
        assertFalse(record.contains(TOKEN), record);
        assertFalse(record.contains(escaped), record);
        assertFalse(record.contains("7Qx9Zr2Lm4"), record);
        assertTrue(record.contains(RunRecordSanitizer.REDACTED), record);
        assertEquals("Your reference is " + RunRecordSanitizer.REDACTED + ".", turn(run, 0).output());
        assertEquals(RunRecordSanitizer.REDACTED, turn(run, 0).captured().get("echo"));
    }

    @Test
    @DisplayName("an editor-only starter cannot approve a gated call that would run live; the pause is left, the refusal recorded")
    void editorCannotApproveALiveCall() throws Exception {
        var engine = engine(HitlTimeoutPolicy.WAIT_INDEFINITELY);
        var create = new Turn("create", null, null, new Approval("APPROVED", null, null), null);

        AgentTestRun run = runner(engine, null).run(started(), suite(live(), null, oneCase(create)), RunAuthority.none("ed"));

        assertTrue(engine.decisions.isEmpty(), "no decision reached the engine");
        var approval = turn(run, 0).approvals().getFirst();
        assertTrue(approval.error().contains("may not approve") && approval.error().contains("post_courses"), approval.error());
        assertEquals("AWAITING_HUMAN", turn(run, 0).conversationState());
    }

    @Test
    @DisplayName("an approver may approve a live call; it runs, as through the resume endpoint")
    void approverMayApproveALiveCall() throws Exception {
        var engine = engine(HitlTimeoutPolicy.WAIT_INDEFINITELY);
        var create = new Turn("create", null,
                new Expectation(null, null, null, null, null, List.of(new ToolCallExpectation("post_courses", null)), null, null, null, "READY"),
                new Approval("APPROVED", null, null), null);

        AgentTestRun run = runner(engine, null).run(started(), suite(live(), null, oneCase(create)), new RunAuthority("ann", true));

        assertEquals(AgentTestRun.Status.PASSED, run.status(), () -> String.valueOf(run.cases()));
        assertEquals("ann", engine.decisions.getFirst().getDecidedBy());
        assertEquals("LIVE", turn(run, 0).toolCallDetails().getFirst().outcome());
    }

    @Test
    @DisplayName("an editor-only starter may still reject a live call, and approve a mocked one")
    void editorMayRejectLiveAndApproveMocked() throws Exception {
        var rejecting = engine(HitlTimeoutPolicy.WAIT_INDEFINITELY);
        runner(rejecting, null).run(started(), suite(live(), null, oneCase(new Turn("create", null, null, new Approval("REJECTED", null, null),
                null))), RunAuthority.none("ed"));
        assertEquals(HitlDecision.HitlVerdict.REJECTED, rejecting.decisions.getFirst().getVerdict());

        var approving = engine(HitlTimeoutPolicy.WAIT_INDEFINITELY);
        AgentTestRun run = runner(approving, null).run(started(),
                suite(null, mocked(), oneCase(new Turn("create", null, null, new Approval("APPROVED", null, null), null))),
                RunAuthority.none("ed"));
        assertEquals(HitlDecision.HitlVerdict.APPROVED, approving.decisions.getFirst().getVerdict());
        assertEquals("MOCKED", turn(run, 0).toolCallDetails().getFirst().outcome());
    }

    @Test
    @DisplayName("a perCall key that matches no gated call refuses the decision, naming the pending calls")
    void unknownPerCallKeyIsRefused() throws Exception {
        var engine = engine(HitlTimeoutPolicy.WAIT_INDEFINITELY);
        var create = new Turn("create", null, null,
                new Approval("APPROVED", null, Map.of("post_coursse", new CallApproval("REJECTED", null))), null);

        AgentTestRun run = runner(engine, null).run(started(), suite(null, mocked(), oneCase(create)));

        assertTrue(engine.decisions.isEmpty());
        String error = turn(run, 0).approvals().getFirst().error();
        assertTrue(error.contains("'post_coursse' matched no gated call") && error.contains("post_courses (call-1)"), error);
    }

    @Test
    @DisplayName("past the run's byte budget, free text is replaced by a marker (UTF-8 bytes, not characters)")
    void recordBudgetIsBytes() throws Exception {
        var engine = engine(HitlTimeoutPolicy.WAIT_INDEFINITELY);
        var runner = runner(engine, null);
        // "hello"+"Hi." fit; 14 CJK characters are 42 bytes and do not.
        runner.recordByteBudget = 30;

        AgentTestRun run = runner.run(started(), suite(null, mocked(), oneCase(new Turn("hello", null, null), new Turn("big", null, null))));

        assertEquals("Hi.", turn(run, 0).output());
        assertEquals(RunRecordSanitizer.OVER_BUDGET, turn(run, 1).output());
    }

    @Test
    @DisplayName("TIMEOUT under ABORT cancels the pause through the real handler")
    void timeoutAbort() throws Exception {
        var engine = engine(HitlTimeoutPolicy.ABORT);
        AgentTestRun run = runner(engine, null).run(started(),
                suite(null, mocked(), oneCase(new Turn("create", null, null, new Approval("TIMEOUT", null, null), null))));

        assertTrue(engine.decisions.isEmpty(), "an ABORT is a cancel, not a decision");
        var approval = turn(run, 0).approvals().getFirst();
        assertEquals("ABORT", approval.timeoutPolicy());
        assertEquals("EXECUTION_INTERRUPTED", approval.stateAfter());
        assertNull(approval.error());
        // The handler binds its cancel to the pause it was scheduled for; the
        // fixture applies only a cancel bound to the pause the conversation is on.
        assertEquals(1, engine.cancelledPauseIds.size());
        assertNotEquals("null", engine.cancelledPauseIds.getFirst(), "the ABORT cancel is bound to its pause");
    }

    @Test
    @DisplayName("TIMEOUT under AUTO_APPROVE approves as system:timeout and the gated call runs (against its mock)")
    void timeoutAutoApprove() throws Exception {
        var engine = engine(HitlTimeoutPolicy.AUTO_APPROVE);
        var create = new Turn("create", null,
                new Expectation(null, null, null, "Created", null, List.of(new ToolCallExpectation("post_courses", null)), null, null, null,
                        "READY"),
                new Approval("TIMEOUT", null, null), null);

        AgentTestRun run = runner(engine, null).run(started(), suite(null, mocked(), oneCase(create)));

        assertEquals(AgentTestRun.Status.PASSED, run.status(), () -> String.valueOf(run.cases()));
        assertEquals("system:timeout", engine.decisions.getFirst().getDecidedBy());
        assertEquals(HitlDecision.HitlVerdict.APPROVED, engine.decisions.getFirst().getVerdict());
    }

    @Test
    @DisplayName("a rule pause, stored without a type, is recorded as RULE; approving it in a live suite takes the approver's rights")
    void rulePauseIsRecordedAsRule() throws Exception {
        var engine = new ScriptedEngine(Step.of(List.of("CONVERSATION_START"), "Welcome"),
                input -> Step.of(List.of("PAUSE_CONVERSATION"), "Waiting.").ending(ConversationState.AWAITING_HUMAN));
        var turn = new Turn("anything", null, null, new Approval("APPROVED", null, null), null);

        AgentTestRun run = runner(engine, null).run(started(), suite(live(), null, oneCase(turn)), RunAuthority.none("ed"));

        var approval = turn(run, 0).approvals().getFirst();
        assertEquals("RULE", approval.pauseType());
        assertTrue(approval.error().contains("the rest of the turn"), approval.error());
        assertTrue(engine.decisions.isEmpty());
    }

    @Test
    @DisplayName("a test's TIMEOUT is not counted in the production timeout metric")
    void timeoutIsNotCountedAsAProductionTimeout() throws Exception {
        var engine = engine(HitlTimeoutPolicy.AUTO_REJECT);
        var handlerMetrics = new SimpleMeterRegistry();
        var runner = new AgentTestRunner(engine.service, mock(IAgentTestRunStore.class), mock(ConversationPurgeService.class),
                mock(AuditLedgerService.class), new SimpleMeterRegistry(), HitlTimeoutHandlers.of(engine.service, handlerMetrics), null, 1, 50,
                30_000);

        runner.run(started(), suite(null, mocked(), oneCase(new Turn("create", null, null, new Approval("TIMEOUT", null, null), null))));

        assertEquals(1, engine.decisions.size(), "the policy was applied");
        assertNull(handlerMetrics.find("eddi_hitl_timeout_count").counter());
    }

    @Test
    @DisplayName("a turn that keeps pausing stops at the re-pause cap and says so")
    void rePauseCap() throws Exception {
        var engine = engine(HitlTimeoutPolicy.WAIT_INDEFINITELY);
        engine.resumeScript = (decision, input) -> Step.of(List.of("propose"), "Again.").gating("post_courses", ARGS, null);

        AgentTestRun run = runner(engine, null).run(started(),
                suite(null, mocked(), oneCase(new Turn("create", null, null, new Approval("APPROVED", null, null), null))));

        assertEquals(AgentTestRunner.MAX_APPROVAL_ROUNDS_PER_TURN, engine.decisions.size());
        var last = turn(run, 0).approvals().getLast();
        assertTrue(last.error().contains("stopped deciding"), last.error());
        assertEquals("AWAITING_HUMAN", turn(run, 0).conversationState());
    }

    @Test
    @DisplayName("the turn timeout spans the resume: a resumed turn that runs past it fails the turn")
    void turnTimeoutSpansResumes() throws Exception {
        var engine = engine(HitlTimeoutPolicy.WAIT_INDEFINITELY);
        engine.resumeDelayMs = 3_000;
        var defaults = new Defaults(null, null, null, null, 1);

        AgentTestRun run = runner(engine, null).run(started(),
                suite(defaults, mocked(), oneCase(new Turn("create", null, null, new Approval("APPROVED", null, null), null))));

        assertEquals("timed out", turn(run, 0).failures().getFirst().actual());
    }

    @Test
    @DisplayName("an AUTO_* timeout whose resumed turn outlasts the turn timeout fails the turn instead of waiting on it")
    void timeoutResumeOutlastsTheTurn() throws Exception {
        var engine = engine(HitlTimeoutPolicy.AUTO_REJECT);
        engine.resumeDelayMs = 3_000;
        var defaults = new Defaults(null, null, null, null, 1);

        long start = System.nanoTime();
        AgentTestRun run = runner(engine, null).run(started(),
                suite(defaults, mocked(), oneCase(new Turn("create", null, null, new Approval("TIMEOUT", null, null), null))));

        assertEquals("timed out", turn(run, 0).failures().getFirst().actual());
        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(10));
    }

    @Test
    @DisplayName("a run cancelled while a resumed turn runs abandons the turn and ends CANCELLED")
    void cancelDuringResume() throws Exception {
        var engine = engine(HitlTimeoutPolicy.WAIT_INDEFINITELY);
        engine.resumeDelayMs = 10_000;
        engine.resumesStarted = new CountDownLatch(1);
        engine.releaseResume = new CountDownLatch(1);
        engine.resumeContinuation = new CountDownLatch(1);
        var runner = runner(engine, null);

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var result = executor.submit(() -> runner.run(started(),
                    suite(null, mocked(), oneCase(new Turn("create", null, null, new Approval("APPROVED", null, null), null)))));
            try {
                assertTrue(engine.resumesStarted.await(10, TimeUnit.SECONDS));
                assertTrue(runner.cancel(RUN_ID, "bob"));
                AgentTestRun run = result.get(15, TimeUnit.SECONDS);

                assertEquals(AgentTestRun.Status.CANCELLED, run.status());
                assertEquals("abandoned: the run was cancelled", turn(run, 0).failures().getFirst().actual());
            } finally {
                // The delayed continuation ends with the test, not up to ten seconds later.
                engine.releaseResume.countDown();
                assertTrue(engine.resumeContinuation.await(10, TimeUnit.SECONDS), "the delayed continuation did not end");
            }
        }
    }

    private static final RunAuthority EDITOR = RunAuthority.none("ed");
    private static final RunAuthority APPROVER = new RunAuthority("ann", true);

    private AgentTestRun timeoutRun(ScriptedEngine engine, boolean liveTools, RunAuthority authority) {
        var turn = new Turn("create", null, null, new Approval("TIMEOUT", null, null), null);
        return runner(engine, null).run(started(), suite(liveTools ? live() : null, liveTools ? null : mocked(), oneCase(turn)), authority);
    }

    @Test
    @DisplayName("TIMEOUT under AUTO_APPROVE needs the approver's rights when a gated call would run live: refused, the tool never runs")
    void editorCannotTimeOutIntoALiveApproval() throws Exception {
        var engine = engine(HitlTimeoutPolicy.AUTO_APPROVE);

        AgentTestRun run = timeoutRun(engine, true, EDITOR);

        assertTrue(engine.decisions.isEmpty(), "the timeout never approved");
        var approval = turn(run, 0).approvals().getFirst();
        assertTrue(approval.error().contains("the decision was refused") && approval.error().contains("post_courses"), approval.error());
        assertEquals("AWAITING_HUMAN", turn(run, 0).conversationState());
        assertTrue(turn(run, 0).toolCallDetails() == null || turn(run, 0).toolCallDetails().isEmpty(), "no tool ran");
    }

    @Test
    @DisplayName("an approver may time out into a live approval")
    void approverMayTimeOutIntoALiveApproval() throws Exception {
        var engine = engine(HitlTimeoutPolicy.AUTO_APPROVE);

        AgentTestRun run = timeoutRun(engine, true, APPROVER);

        assertEquals(1, engine.decisions.size());
        assertEquals(HitlDecision.HitlVerdict.APPROVED, engine.decisions.getFirst().getVerdict());
        assertNull(turn(run, 0).approvals().getFirst().error());
    }

    @Test
    @DisplayName("an editor may time out under AUTO_REJECT even in a live suite")
    void editorMayTimeOutIntoARejection() throws Exception {
        var engine = engine(HitlTimeoutPolicy.AUTO_REJECT);

        timeoutRun(engine, true, EDITOR);

        assertEquals(HitlDecision.HitlVerdict.REJECTED, engine.decisions.getFirst().getVerdict());
    }

    @Test
    @DisplayName("an editor may time out into an approval of a mocked call")
    void editorMayTimeOutIntoAMockedApproval() throws Exception {
        var engine = engine(HitlTimeoutPolicy.AUTO_APPROVE);

        AgentTestRun run = timeoutRun(engine, false, EDITOR);

        assertEquals(HitlDecision.HitlVerdict.APPROVED, engine.decisions.getFirst().getVerdict());
        assertEquals("MOCKED", turn(run, 0).toolCallDetails().getFirst().outcome());
    }

    @Test
    @DisplayName("a secret that straddles a field's limit leaves no fragment of 8 or more characters in the record (output, failure, argument, capture)")
    void secretStraddlingALimitLeavesNoFragment() throws Exception {
        String secret = "QQQQwwwwZZZZjjjj";
        // Each secret starts 8 characters before the field's limit, so a cut-then-scrub
        // would keep its first 8 characters.
        String output = "o".repeat(AgentTestRunner.MAX_OUTPUT_CHARS - 8) + secret + " end";
        String argument = "{\"note\":\"" + "a".repeat(AgentTestRunner.MAX_RECORDED_ARGUMENT_CHARS - 9 - 8) + secret + "\"}";
        String captured = "c".repeat(CapturedValues.MAX_RECORDED_CHARS - 8) + secret;
        var engine = new ScriptedEngine(Step.of(List.of("CONVERSATION_START"), "Welcome"),
                input -> Step.of(List.of("leak"), output).returning("post_mail", "{\"body\":{\"echo\":\"" + captured + "\"}}"));
        engine.toolCallsWithArgsByInput.put("leak", List.<String[]>of(new String[]{"post_mail", argument}));
        var resolver = mock(SecretResolver.class);
        var checker = mock(VaultGrantChecker.class);
        when(checker.metadataOf(any())).thenReturn(new SecretMetadata("default", "crm-key", null, null, null, null, null, List.of("*")));
        when(resolver.resolveValue(eq("${vault:crm-key}"), any())).thenReturn(secret);
        var leak = new Turn("leak", null, new Expectation(null, null, null, "something else", null, null, null, null, null, null), null,
                Map.of("echo", new Capture("post_mail", "$.body.echo")));
        var testCase = new TestCase("c", null, null, null, List.of(leak), null, Map.of("ref", "${vault:crm-key}"));

        AgentTestRun run = runner(engine, new AgentTestSecrets(resolver, checker)).run(started(), suite(null, mocked(), testCase));

        String record = new ObjectMapper().writeValueAsString(run);
        for (int i = 0; i + 8 <= secret.length(); i++) {
            assertFalse(record.contains(secret.substring(i, i + 8)), "a fragment of the secret is in the record: " + secret.substring(i, i + 8));
        }
        assertNotNull(turn(run, 0).captured().get("echo"));
        assertNotNull(turn(run, 0).toolCallDetails().getFirst().arguments());
        // The marker itself may be cut by the limit; that leaves no part of the secret.
        assertTrue(record.contains("<redacte"), "the scrub ran");
    }

    private static AgentTestSecrets secretsWithHosts(SecretResolver resolver, List<String> allowedHosts) {
        var checker = mock(VaultGrantChecker.class);
        when(checker.metadataOf(any()))
                .thenReturn(new SecretMetadata("default", "crm-key", null, null, null, null, null, List.of("*"), allowedHosts));
        when(resolver.resolveValue(eq("${vault:crm-key}"), any())).thenReturn(TOKEN);
        return new AgentTestSecrets(resolver, checker);
    }

    @Test
    @DisplayName("a secret limited to particular hosts is not decrypted for a test conversation")
    void hostRestrictedSecretIsRefused() {
        var resolver = mock(SecretResolver.class);
        var secrets = secretsWithHosts(resolver, List.of("api.example.com"));

        var refused = assertThrows(AgentTestSecrets.UnavailableSecretException.class,
                () -> secrets.resolve(Map.of("ref", "${vault:crm-key}"), AGENT_ID));

        assertTrue(refused.getMessage().contains("${vault:crm-key}") && refused.getMessage().contains("allowedHosts"), refused.getMessage());
        verify(resolver, never()).resolveValue(any(), any());
    }

    @Test
    @DisplayName("the restricted secret is named before a run starts, without reading its value")
    void restrictedSecretIsNamedBeforeTheRun() throws Exception {
        var resolver = mock(SecretResolver.class);
        var restricted = runner(engine(HitlTimeoutPolicy.WAIT_INDEFINITELY), secretsWithHosts(resolver, List.of("api.example.com")));
        var open = runner(engine(HitlTimeoutPolicy.WAIT_INDEFINITELY), secretsWithHosts(resolver, List.of()));
        var suite = suite(null, mocked(),
                new TestCase("c", null, null, null, List.of(new Turn("hi", null, null)), null, Map.of("ref", "${vault:crm-key}")));

        String refused = restricted.refusedSecretContext(suite);

        assertTrue(refused.contains("Case 'c'") && refused.contains("${vault:crm-key}") && refused.contains("header"), refused);
        assertNull(open.refusedSecretContext(suite));
        assertNull(open.refusedSecretContext(suite(null, mocked(), oneCase(new Turn("hi", null, null)))));
        verify(resolver, never()).resolveValue(any(), any());
    }

    @Test
    @DisplayName("a secret without a host list resolves, the stored form of an explicit any-host grant included")
    void unrestrictedSecretResolves() throws Exception {
        assertEquals(Map.of("ref", TOKEN),
                secretsWithHosts(mock(SecretResolver.class), List.of()).resolve(Map.of("ref", "${vault:crm-key}"), AGENT_ID));
        assertEquals(Map.of("ref", TOKEN),
                secretsWithHosts(mock(SecretResolver.class), null).resolve(Map.of("ref", "${vault:crm-key}"), AGENT_ID));
    }
}
