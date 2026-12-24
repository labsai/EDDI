/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.channels.model.EmailControl;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.ParameterizedTest;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.hitl.model.ToolApprovalsConfig;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.hitl.tools.IHitlToolJournalStore;
import ai.labs.eddi.engine.hitl.tools.ToolApprovalRequiredException;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.IMemoryItemConverter;
import ai.labs.eddi.engine.memory.MemorySnapshotService;
import ai.labs.eddi.engine.hitl.tools.ChatTranscriptCodec;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.lifecycle.model.ToolCallDecision;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.Kind;
import ai.labs.eddi.integrations.email.sendout.SendMailTool;
import dev.langchain4j.data.message.ChatMessage;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import ai.labs.eddi.engine.security.EmailApprovalGate;
import ai.labs.eddi.engine.security.SendOutGrant;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import ai.labs.eddi.engine.tenancy.model.QuotaCheckResult;
import ai.labs.eddi.integrations.email.sendout.SendMailToolsProvider;
import ai.labs.eddi.integrations.email.sendout.SendOutTestSupport;
import ai.labs.eddi.modules.apicalls.impl.IApiCallExecutor;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.tools.ToolExecutionService;
import ai.labs.eddi.modules.llm.tools.ToolInvocation;
import ai.labs.eddi.modules.llm.tools.impl.*;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Map;
import java.util.List;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.ArgumentMatchers.eq;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The email approval gate inside the live tool loop (email plan v3 §8.1): for a
 * mail turn whose target is on {@code actions}, a call not in
 * {@code readOnlyTools} pauses whatever the agent's {@code exempt} says, a
 * question is answered without approval, and an untainted turn is unaffected.
 */
class AgentOrchestratorEmailGateTest {

    @Mock
    private CalculatorTool calculatorTool;
    @Mock
    private DateTimeTool dateTimeTool;
    @Mock
    private WebSearchTool webSearchTool;
    @Mock
    private DataFormatterTool dataFormatterTool;
    @Mock
    private WebScraperTool webScraperTool;
    @Mock
    private TextSummarizerTool textSummarizerTool;
    @Mock
    private PdfReaderTool pdfReaderTool;
    @Mock
    private WeatherTool weatherTool;
    @Mock
    private FetchToolResponsePageTool fetchToolResponsePageTool;
    @Mock
    private ToolExecutionService toolExecutionService;
    @Mock
    private McpToolProviderManager mcpToolProviderManager;
    @Mock
    private A2AToolProviderManager a2aToolProviderManager;
    @Mock
    private IAgentStore restAgentStore;
    @Mock
    private IWorkflowStore restWorkflowStore;
    @Mock
    private IResourceClientLibrary resourceClientLibrary;
    @Mock
    private IApiCallExecutor apiCallExecutor;
    @Mock
    private IJsonSerialization jsonSerialization;
    @Mock
    private IMemoryItemConverter memoryItemConverter;
    @Mock
    private IUserMemoryStore userMemoryStore;
    @Mock
    private ToolResponseTruncator toolResponseTruncator;
    @Mock
    private TenantQuotaService tenantQuotaService;
    @Mock
    private MemorySnapshotService memorySnapshotService;
    @Mock
    private IConversationMemory memory;
    @Mock
    private IConversationMemory.IWritableConversationStep currentStep;
    @Mock
    private IHitlToolJournalStore journalStore;

    private AgentOrchestrator orchestrator;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        orchestrator = new AgentOrchestrator(
                calculatorTool, dateTimeTool, webSearchTool, dataFormatterTool,
                webScraperTool, textSummarizerTool, pdfReaderTool, weatherTool,
                fetchToolResponsePageTool,
                toolExecutionService, mcpToolProviderManager, a2aToolProviderManager,
                restWorkflowStore, resourceClientLibrary,
                apiCallExecutor, jsonSerialization, memoryItemConverter,
                userMemoryStore, toolResponseTruncator, tenantQuotaService,
                memorySnapshotService,
                null, null, null, null, null,
                journalStore, new ConversationHistoryBuilder(), new TokenCounterFactory());

        when(memory.getConversationId()).thenReturn("conv-1");
        when(memory.getCurrentStep()).thenReturn(currentStep);
        when(toolResponseTruncator.truncateIfNeeded(any(), anyString(), anyString(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> inv.getArgument(2));
        when(tenantQuotaService.getDefaultTenantId()).thenReturn("t");
        when(tenantQuotaService.checkCostBudget(any(), anyDouble())).thenReturn(QuotaCheckResult.OK);
        when(toolExecutionService.executeToolWrapped(any(ToolInvocation.class), anyString(), nullable(String.class), any(), any(Supplier.class),
                anyBoolean(), anyBoolean(), anyBoolean(), anyInt(), anyInt()))
                .thenAnswer(inv -> {
                    Supplier<String> sup = inv.getArgument(4);
                    return sup.get();
                });
    }

    /**
     * A mail turn whose target is on {@code actions} with these read-only tools.
     */
    private void mailTurn(String... readOnlyTools) {
        when(memory.getOrigin()).thenReturn(TurnOrigin.EMAIL);
        IData<Object> gate = new Data<>("context:" + EmailApprovalGate.CONTEXT_KEY,
                EmailApprovalGate.contextValue("actions", List.of(readOnlyTools), false, null, null));
        when(currentStep.getData("context:" + EmailApprovalGate.CONTEXT_KEY)).thenReturn(gate);
    }

    private static LlmConfiguration.Task twoToolTask() {
        var task = new LlmConfiguration.Task();
        task.setId("llmTask-A");
        task.setEnableBuiltInTools(true);
        task.setBuiltInToolsWhitelist(List.of("calculator", "datetime"));
        task.setEnableHttpCallTools(false);
        task.setEnableMcpCallTools(false);
        return task;
    }

    /**
     * An agent gate that requires approval for every builtin tool but exempts both.
     */
    private static ToolApprovalsConfig agentExemptingBoth() {
        var cfg = new ToolApprovalsConfig();
        cfg.setRequireApproval(List.of("builtin:*"));
        cfg.setExempt(List.of("calculate", "getCurrentDateTime"));
        return cfg;
    }

    private static ChatResponse toolBatch(ToolExecutionRequest... requests) {
        return ChatResponse.builder().aiMessage(AiMessage.from(List.of(requests))).build();
    }

    private static ChatResponse text(String answer) {
        return ChatResponse.builder().aiMessage(AiMessage.from(answer)).build();
    }

    private static ToolExecutionRequest calculate() {
        return ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"6*7\"}").build();
    }

    private static ToolExecutionRequest dateTime() {
        return ToolExecutionRequest.builder().id("c2").name("getCurrentDateTime").arguments("{\"timezone\":\"UTC\"}").build();
    }

    @Test
    @DisplayName("actions: a question is answered without approval")
    void questionAnsweredWithoutApproval() {
        mailTurn();
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(text("The answer is 42."));

        assertDoesNotThrow(() -> orchestrator.executeIfToolsEnabled(chatModel, "sys", List.of(UserMessage.from("what is it?")), twoToolTask(),
                memory, agentExemptingBoth(), 0));
    }

    @Test
    @DisplayName("actions: a call the agent exempts still pauses; a read-only call in the batch runs")
    void exemptCallPauses() {
        mailTurn("getCurrentDateTime");
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(toolBatch(calculate(), dateTime()));

        var pause = assertThrows(ToolApprovalRequiredException.class, () -> orchestrator.executeIfToolsEnabled(chatModel, "sys",
                List.of(UserMessage.from("hi")), twoToolTask(), memory, agentExemptingBoth(), 0));

        verify(calculatorTool, never()).calculate(anyString());
        verify(dateTimeTool, times(1)).getCurrentDateTime(anyString());
        assertEquals(1, pause.getBatch().getCalls().size());
        assertEquals("calculate", pause.getBatch().getCalls().get(0).getToolName());
        assertEquals(EmailApprovalGate.GATE_REASON, pause.getBatch().getCalls().get(0).getGateReason());
    }

    @Test
    @DisplayName("actions: the gate pauses even when the agent has no toolApprovals at all")
    void pausesWithoutAgentConfig() {
        mailTurn();
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(toolBatch(calculate()));

        assertThrows(ToolApprovalRequiredException.class, () -> orchestrator.executeIfToolsEnabled(chatModel, "sys",
                List.of(UserMessage.from("hi")), twoToolTask(), memory, null, 0));
        verify(calculatorTool, never()).calculate(anyString());
    }

    /**
     * An agent without toolApprovals leaves the call-id normaliser inert, and some
     * providers send no id, a blank one or the same one twice. The email gate keys
     * its reason (and with it the AUTO_REJECT expiry) and the per-call decision by
     * id, so its calls are normalised whenever it is armed.
     */
    @Test
    @DisplayName("actions without an agent gate: calls without an id, with a blank or a repeated one are each the email gate's own")
    void idlessCallsAreAddressable() {
        mailTurn();
        ChatModel chatModel = mock(ChatModel.class);
        var noId = ToolExecutionRequest.builder().name("calculate").arguments("{\"expression\":\"6*7\"}").build();
        var blank = ToolExecutionRequest.builder().id("").name("calculate").arguments("{\"expression\":\"1+1\"}").build();
        var first = ToolExecutionRequest.builder().id("call_1").name("calculate").arguments("{\"expression\":\"2+2\"}").build();
        var repeated = ToolExecutionRequest.builder().id("call_1").name("calculate").arguments("{\"expression\":\"3+3\"}").build();
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(toolBatch(noId, blank, first, repeated));

        var pause = assertThrows(ToolApprovalRequiredException.class, () -> orchestrator.executeIfToolsEnabled(chatModel, "sys",
                List.of(UserMessage.from("hi")), twoToolTask(), memory, null, 0));

        var calls = pause.getBatch().getCalls();
        assertEquals(4, calls.size());
        assertTrue(calls.stream().allMatch(call -> call.getCallId() != null && !call.getCallId().isBlank()));
        assertEquals(4, calls.stream().map(call -> call.getCallId()).distinct().count(), "each call can be decided on its own");
        assertTrue(calls.stream().allMatch(call -> EmailApprovalGate.GATE_REASON.equals(call.getGateReason())),
                "so the pause is recognised as the email gate's and gets its expiry");
        verify(calculatorTool, never()).calculate(anyString());
    }

    @Test
    @DisplayName("an untainted turn with the same agent config runs both calls")
    void untaintedUnaffected() {
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(toolBatch(calculate(), dateTime()), text("done"));

        assertDoesNotThrow(() -> orchestrator.executeIfToolsEnabled(chatModel, "sys", List.of(UserMessage.from("hi")), twoToolTask(), memory,
                agentExemptingBoth(), 0));
        verify(calculatorTool, times(1)).calculate(anyString());
        verify(dateTimeTool, times(1)).getCurrentDateTime(anyString());
    }

    /** A mail a reviewer released without an aligned pass (v3 plan §7.3). */
    private void releasedAnonymousTurn(String... readOnlyTools) {
        when(memory.getOrigin()).thenReturn(TurnOrigin.EMAIL);
        IData<Object> gate = new Data<>("context:" + EmailApprovalGate.CONTEXT_KEY,
                EmailApprovalGate.contextValue("none", List.of(readOnlyTools), false, null, null, null, true));
        when(currentStep.getData("context:" + EmailApprovalGate.CONTEXT_KEY)).thenReturn(gate);
    }

    @Test
    @DisplayName("released unauthenticated mail: a call outside readOnlyTools is refused, not paused - even under policy none - and a "
            + "read-only call runs")
    void releasedAnonymousMailIsReadOnly() {
        releasedAnonymousTurn("getCurrentDateTime");
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(toolBatch(calculate(), dateTime()), text("done"));

        assertDoesNotThrow(() -> orchestrator.executeIfToolsEnabled(chatModel, "sys", List.of(UserMessage.from("hi")), twoToolTask(), memory,
                agentExemptingBoth(), 0));

        verify(calculatorTool, never()).calculate(anyString());
        verify(dateTimeTool, times(1)).getCurrentDateTime(anyString());
    }

    @Test
    @DisplayName("released unauthenticated mail: what the agent's own gate gates is refused too - no approver can widen it")
    void releasedAnonymousMailNeverPauses() {
        releasedAnonymousTurn();
        var cfg = new ToolApprovalsConfig();
        cfg.setRequireApproval(List.of("builtin:*"));
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(toolBatch(calculate()), text("done"));

        assertDoesNotThrow(() -> orchestrator.executeIfToolsEnabled(chatModel, "sys", List.of(UserMessage.from("hi")), twoToolTask(), memory, cfg,
                0));
        verify(calculatorTool, never()).calculate(anyString());
    }

    /**
     * A mail turn holding the send-out grant, on a target whose gate is
     * {@code none}, of an agent with no {@code toolApprovals}.
     */
    private SendOutTestSupport sendOutTurn() {
        var support = new SendOutTestSupport();
        orchestrator.sendMailToolsProvider = new SendMailToolsProvider(support.service);
        when(memory.getOrigin()).thenReturn(TurnOrigin.EMAIL);
        when(memory.getUserId()).thenReturn("email:" + SendOutTestSupport.INTEGRATION + ":" + SendOutTestSupport.REQUESTER);
        when(memory.getAgentId()).thenReturn(SendOutTestSupport.AGENT);
        IData<Object> gate = new Data<>("context:" + EmailApprovalGate.CONTEXT_KEY,
                EmailApprovalGate.contextValue("none", List.of(), false, null, null));
        when(currentStep.getData("context:" + EmailApprovalGate.CONTEXT_KEY)).thenReturn(gate);
        IData<Object> grant = new Data<>("context:" + SendOutGrant.CONTEXT_KEY,
                SendOutGrant.contextValue(SendOutTestSupport.INTEGRATION, SendOutTestSupport.REQUESTER, "row-1",
                        SendOutTestSupport.AGENT, "run-1"));
        when(currentStep.getData("context:" + SendOutGrant.CONTEXT_KEY)).thenReturn(grant);
        return support;
    }

    private static ToolExecutionRequest sendMail(String recipient) {
        return ToolExecutionRequest.builder().id("s1").name("sendMail")
                .arguments(SendOutTestSupport.args(recipient, "Offer", "Here it is.")).build();
    }

    @Test
    @DisplayName("send-out: an external sendMail pauses under its own gate, pinned, with no toolApprovals and gate none; nothing is sent")
    void sendMailPausesOnItsOwn() throws Exception {
        var support = sendOutTurn();
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(toolBatch(sendMail(SendOutTestSupport.JANE)));

        var pause = assertThrows(ToolApprovalRequiredException.class, () -> orchestrator.executeIfToolsEnabled(chatModel, "sys",
                List.of(UserMessage.from("send Jane the offer")), twoToolTask(), memory, null, 0));

        var call = pause.getBatch().getCalls().get(0);
        assertEquals("sendMail", call.getToolName());
        assertEquals(SendOutGrant.GATE_REASON, call.getGateReason());
        assertEquals(64, call.getRequestFingerprint().length(), "the approval is pinned to recipient, subject and body");
        verify(support.transport, never()).send(anyString(), any(), any(), anyString());
    }

    @Test
    @DisplayName("send-out: an unlisted recipient is refused in the loop without a pause, and nothing is sent")
    void unlistedRecipientNoPause() throws Exception {
        var support = sendOutTurn();
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(toolBatch(sendMail("mallory@evil.example")), text("I could not send it."));

        assertDoesNotThrow(() -> orchestrator.executeIfToolsEnabled(chatModel, "sys", List.of(UserMessage.from("send it")), twoToolTask(),
                memory, null, 0));
        verify(support.transport, never()).send(anyString(), any(), any(), anyString());
    }

    @Test
    @DisplayName("send-out: blank and repeated call ids are made unique, so each sendMail pauses under its own id")
    void blankAndDuplicateIds() throws Exception {
        sendOutTurn();
        ChatModel chatModel = mock(ChatModel.class);
        var a = ToolExecutionRequest.builder().id("").name("sendMail").arguments(SendOutTestSupport.args(SendOutTestSupport.JANE, "A", "a")).build();
        var b = ToolExecutionRequest.builder().id("").name("sendMail").arguments(SendOutTestSupport.args(SendOutTestSupport.JANE, "B", "b")).build();
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(toolBatch(a, b));

        var pause = assertThrows(ToolApprovalRequiredException.class, () -> orchestrator.executeIfToolsEnabled(chatModel, "sys",
                List.of(UserMessage.from("send both")), twoToolTask(), memory, null, 0));

        var calls = pause.getBatch().getCalls();
        assertEquals(2, calls.size());
        assertTrue(!calls.get(0).getCallId().isBlank() && !calls.get(1).getCallId().isBlank(), "no blank id");
        assertNotEquals(calls.get(0).getCallId(), calls.get(1).getCallId(), "two calls, two ids");
    }

    /** A paused, pinned sendMail as the live path persists it. */
    private PendingToolCallBatch sendOutPause(ToolExecutionRequest request, String fingerprint) {
        var call = new PendingToolCallBatch.PendingToolCall();
        call.setCallId(request.id());
        call.setToolName("sendMail");
        call.setSource("email");
        call.setArgumentsRaw(request.arguments());
        call.setArgsTruncated(false);
        call.setGateReason(SendOutGrant.GATE_REASON);
        call.setRequestFingerprint(fingerprint);
        var batch = new PendingToolCallBatch();
        batch.setPauseEpoch("epoch-1");
        batch.setLlmTaskId("llmTask-A");
        batch.setLlmTaskIndex(0);
        batch.setIterationIndex(0);
        batch.setActivatedToolNames(List.of());
        batch.setPauseCountThisTurn(1);
        batch.setAutoApproveCount(0);
        batch.setCalls(List.of(call));
        batch.setTraceSoFar(new ArrayList<>());
        List<ChatMessage> transcript = new ArrayList<>();
        transcript.add(UserMessage.from("send Jane the offer"));
        transcript.add(AiMessage.from(List.of(request)));
        var res = new ChatTranscriptCodec().serialize(transcript, PendingToolCallBatch.TRANSCRIPT_MAX_BYTES_DEFAULT);
        batch.setChatTranscriptJson(res.json());
        batch.setTranscriptOmitted(res.omitted());
        return batch;
    }

    private static HitlDecision approved(Map<String, ToolCallDecision> perCall) {
        var decision = new HitlDecision();
        decision.setVerdict(HitlDecision.HitlVerdict.APPROVED);
        decision.setDecidedBy("approver-1");
        decision.setToolDecisions(perCall);
        return decision;
    }

    /**
     * The pin the live path records for {@code request}, from the tool's own
     * resolver.
     */
    private String pinOf(SendOutTestSupport support, ToolExecutionRequest request) throws Exception {
        return new SendMailTool(support.service, memory).resolver().resolve(request).fingerprint();
    }

    @Test
    @DisplayName("send-out resume: the approved mail is sent exactly once through ToolLoopResumer, and a re-approval does not send again")
    void resumeSendsOnce() throws Exception {
        var support = sendOutTurn();
        var request = sendMail(SendOutTestSupport.JANE);
        when(journalStore.tryClaim(eq("conv-1"), eq("epoch-1"), eq("s1"), eq("sendMail"), anyString())).thenReturn(true, false);
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(text("Sent."));

        orchestrator.resumeToolLoop(chatModel, twoToolTask(), memory, sendOutPause(request, pinOf(support, request)), approved(null), true);
        orchestrator.resumeToolLoop(chatModel, twoToolTask(), memory, sendOutPause(request, pinOf(support, request)), approved(null), true);

        verify(support.transport, times(1)).send(eq(SendOutTestSupport.INTEGRATION), any(), any(), eq(SendOutTestSupport.JANE));
        assertEquals(1, support.ledger.countByThreadSince(SendOutTestSupport.INTEGRATION, "sendout", Kind.SENDOUT, Instant.EPOCH));
    }

    @Test
    @DisplayName("send-out resume: an approver who changes the recipient sends nothing")
    void resumeAmendedRecipientRefused() throws Exception {
        var support = sendOutTurn();
        var request = sendMail(SendOutTestSupport.JANE);
        when(journalStore.tryClaim(eq("conv-1"), eq("epoch-1"), eq("s1"), eq("sendMail"), anyString())).thenReturn(true);
        var amend = new ToolCallDecision();
        amend.setVerdict(HitlDecision.HitlVerdict.APPROVED);
        amend.setAmendedArguments(SendOutTestSupport.args("joe@customer.com", "Offer", "Here it is."));
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(text("Not sent."));

        orchestrator.resumeToolLoop(chatModel, twoToolTask(), memory, sendOutPause(request, pinOf(support, request)), approved(Map.of("s1", amend)),
                true);

        verify(support.transport, never()).send(anyString(), any(), any(), anyString());
    }

    private static void copyRequester(SendOutTestSupport support, boolean on) {
        support.sendOut(new EmailControl.SendOut(true, List.of("*@customer.com", BOB), null, "never", null, on, null, null),
                List.of("company.com"));
    }

    private static final String BOB = "bob@company.com";

    /** The pause the tool loop itself produces for {@code request}. */
    private PendingToolCallBatch livePause(ToolExecutionRequest request) {
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(toolBatch(request));
        var pause = assertThrows(ToolApprovalRequiredException.class, () -> orchestrator.executeIfToolsEnabled(chatModel, "sys",
                List.of(UserMessage.from("send it")), twoToolTask(), memory, null, 0));
        pause.getBatch().setPauseEpoch("epoch-1");
        return pause.getBatch();
    }

    private void resume(PendingToolCallBatch batch, Map<String, ToolCallDecision> perCall) throws Exception {
        when(journalStore.tryClaim(eq("conv-1"), eq("epoch-1"), eq("s1"), eq("sendMail"), anyString())).thenReturn(true);
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(text("Done."));
        orchestrator.resumeToolLoop(chatModel, twoToolTask(), memory, batch, approved(perCall), true);
    }

    private static void sent(SendOutTestSupport support, String recipient, int expected) throws Exception {
        verify(support.transport, times(expected)).send(eq(SendOutTestSupport.INTEGRATION), any(), any(), eq(recipient));
    }

    /** Of the three, only a copy that was shown and is still switched on leaves. */
    @ParameterizedTest(name = "copy shown: {0}, switched on at the resume: {1}")
    @CsvSource({"true,true,1", "false,true,0", "true,false,0", "false,false,0"})
    @DisplayName("send-out resume: switching copyRequester while the approval waits never refuses the mail nor adds a copy nobody was shown")
    void resumeAfterCopySwitched(boolean shown, boolean now, int copies) throws Exception {
        var support = sendOutTurn();
        copyRequester(support, shown);
        var batch = livePause(sendMail(SendOutTestSupport.JANE));
        copyRequester(support, now);

        resume(batch, null);

        sent(support, SendOutTestSupport.JANE, 1);
        sent(support, SendOutTestSupport.REQUESTER, copies);
    }

    @Test
    @DisplayName("send-out resume: an edited mail follows the same rule for the copy")
    void resumeAmendedAfterCopySwitchedOn() throws Exception {
        var support = sendOutTurn();
        copyRequester(support, false);
        var batch = livePause(sendMail(SendOutTestSupport.JANE));
        copyRequester(support, true);
        var amend = new ToolCallDecision();
        amend.setVerdict(HitlDecision.HitlVerdict.APPROVED);
        amend.setAmendedArguments(SendOutTestSupport.args(SendOutTestSupport.JANE, "Offer", "Edited."));

        resume(batch, Map.of("s1", amend));

        sent(support, SendOutTestSupport.JANE, 1);
        sent(support, SendOutTestSupport.REQUESTER, 0);
    }

    @Test
    @DisplayName("send-out resume: a pause without a stored preview still sends the mail, without a copy")
    void resumeWithoutPreview() throws Exception {
        var support = sendOutTurn();
        var batch = livePause(sendMail(SendOutTestSupport.JANE));
        batch.getCalls().get(0).setRequestPreview(null);

        resume(batch, null);

        sent(support, SendOutTestSupport.JANE, 1);
        sent(support, SendOutTestSupport.REQUESTER, 0);
    }

    /**
     * SHA-256 over the NUL-separated recipient, subject and body of
     * {@link #sendMail}, as releases before the copy handling pinned it.
     */
    private static final String PIN_BEFORE_THE_UPGRADE = "8af973200dce50687121324cb37a18edf8da1070793208058a0561bf4f382257";

    @Test
    @DisplayName("send-out resume: a call that paused before the upgrade holds the same pin and is sent")
    void resumePinFromBeforeTheUpgrade() throws Exception {
        var support = sendOutTurn();
        var batch = livePause(sendMail(SendOutTestSupport.JANE));
        assertEquals(PIN_BEFORE_THE_UPGRADE, batch.getCalls().get(0).getRequestFingerprint(), "an older node can resume it too");
        batch.getCalls().get(0).setRequestFingerprint(PIN_BEFORE_THE_UPGRADE);

        resume(batch, null);

        sent(support, SendOutTestSupport.JANE, 1);
        sent(support, SendOutTestSupport.REQUESTER, 1);
    }

    @ParameterizedTest
    @CsvSource({"joe@customer.com,Offer,Here it is.", "jane@customer.com,Another offer,Here it is.", "jane@customer.com,Offer,Something else."})
    @DisplayName("send-out resume: an unedited mail that is not the approved one is refused")
    void resumeChangedMailRefused(String recipient, String subject, String body) throws Exception {
        var support = sendOutTurn();
        var batch = livePause(sendMail(SendOutTestSupport.JANE));
        batch.getCalls().get(0).setArgumentsRaw(SendOutTestSupport.args(recipient, subject, body));

        resume(batch, null);

        verify(support.transport, never()).send(anyString(), any(), any(), anyString());
    }

    @Test
    @DisplayName("send-out resume: an approved repeat with the first run's call id and text is sent once")
    void resumeApprovedRepeat() throws Exception {
        var support = sendOutTurn();
        copyRequester(support, false);
        var request = sendMail(BOB);
        var firstRun = new SendOutGrant.Grant(SendOutTestSupport.INTEGRATION, SendOutTestSupport.REQUESTER, "row-1", SendOutTestSupport.AGENT,
                "run-0");
        support.service.send(firstRun, SendOutTestSupport.AGENT, "conv-1", "s1",
                support.service.check(firstRun, SendOutTestSupport.AGENT, request.arguments()));
        sent(support, BOB, 1);
        var batch = livePause(request);

        resume(batch, null);
        sent(support, BOB, 2);

        // The journal is keyed by the pause; the ledger holds on its own too.
        resume(batch, null);
        sent(support, BOB, 2);
    }
}
