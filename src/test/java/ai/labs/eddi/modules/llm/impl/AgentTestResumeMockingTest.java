/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.agenttests.model.AgentTestSuite;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.MockResponse;
import ai.labs.eddi.configs.agenttests.model.AgentTestSuite.ToolMock;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.agenttests.AgentTestConversations;
import ai.labs.eddi.engine.agenttests.ToolMockRegistry;
import ai.labs.eddi.engine.hitl.tools.ChatTranscriptCodec;
import ai.labs.eddi.engine.hitl.tools.IHitlToolJournalStore;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IMemoryItemConverter;
import ai.labs.eddi.engine.memory.MemorySnapshotService;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import ai.labs.eddi.engine.tenancy.model.QuotaCheckResult;
import ai.labs.eddi.modules.apicalls.impl.IApiCallExecutor;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.tools.ToolExecutionService;
import ai.labs.eddi.modules.llm.tools.ToolInvocation;
import ai.labs.eddi.modules.llm.tools.impl.CalculatorTool;
import ai.labs.eddi.modules.llm.tools.impl.DataFormatterTool;
import ai.labs.eddi.modules.llm.tools.impl.DateTimeTool;
import ai.labs.eddi.modules.llm.tools.impl.FetchToolResponsePageTool;
import ai.labs.eddi.modules.llm.tools.impl.PdfReaderTool;
import ai.labs.eddi.modules.llm.tools.impl.TextSummarizerTool;
import ai.labs.eddi.modules.llm.tools.impl.WeatherTool;
import ai.labs.eddi.modules.llm.tools.impl.WebScraperTool;
import ai.labs.eddi.modules.llm.tools.impl.WebSearchTool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The agent-test runner relies on two facts of the real resume path, which its
 * own tests (against a scripted engine) cannot prove: an approved gated call of
 * a test conversation is answered by the suite's mock — and recorded for the
 * turn it belongs to, so {@code toolCalled} sees it — and a rejected one never
 * reaches the registry or the tool at all.
 */
@DisplayName("Resumed tool loop of an agent-test conversation")
class AgentTestResumeMockingTest {

    private static final String USER_ID = AgentTestConversations.userIdFor("0123456789abcdef01234567", 0, 1);

    private final CalculatorTool calculatorTool = mock(CalculatorTool.class);
    private final IHitlToolJournalStore journalStore = mock(IHitlToolJournalStore.class);
    private final IConversationMemory memory = mock(IConversationMemory.class);
    private AgentOrchestrator orchestrator;
    private ToolMockRegistry.Session session;

    @BeforeEach
    void setUp() {
        var toolExecutionService = mock(ToolExecutionService.class);
        var toolResponseTruncator = mock(ToolResponseTruncator.class);
        var tenantQuotaService = mock(TenantQuotaService.class);
        orchestrator = new AgentOrchestrator(calculatorTool, mock(DateTimeTool.class), mock(WebSearchTool.class), mock(DataFormatterTool.class),
                mock(WebScraperTool.class), mock(TextSummarizerTool.class), mock(PdfReaderTool.class), mock(WeatherTool.class),
                mock(FetchToolResponsePageTool.class), toolExecutionService, mock(McpToolProviderManager.class),
                mock(A2AToolProviderManager.class), mock(IWorkflowStore.class), mock(IResourceClientLibrary.class),
                mock(IApiCallExecutor.class), mock(IJsonSerialization.class), mock(IMemoryItemConverter.class), mock(IUserMemoryStore.class),
                toolResponseTruncator, tenantQuotaService, mock(MemorySnapshotService.class), null, null, null, null, null, journalStore,
                new ConversationHistoryBuilder(), new TokenCounterFactory());
        when(memory.getConversationId()).thenReturn("conv-1");
        when(memory.getUserId()).thenReturn(USER_ID);
        when(memory.getCurrentStep()).thenReturn(mock(IConversationMemory.IWritableConversationStep.class));
        when(toolResponseTruncator.truncateIfNeeded(any(), anyString(), anyString(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> inv.getArgument(2));
        when(tenantQuotaService.getDefaultTenantId()).thenReturn("t");
        when(tenantQuotaService.checkCostBudget(any(), anyDouble())).thenReturn(QuotaCheckResult.OK);
        when(toolExecutionService.executeToolWrapped(any(ToolInvocation.class), anyString(), nullable(String.class), any(), any(Supplier.class),
                anyBoolean(), anyBoolean(), anyBoolean(), anyInt(), anyInt())).thenAnswer(inv -> inv.<Supplier<String>>getArgument(4).get());
        when(journalStore.tryClaim(anyString(), anyString(), anyString(), anyString(), anyString())).thenReturn(true);

        var suite = new AgentTestSuite("s", null, null, null,
                List.of(new ToolMock("calculate", null, new MockResponse(200, "MOCKED-42"))), List.of());
        session = new ToolMockRegistry.Session(suite);
        session.startTurn(1);
        ToolMockRegistry.register(USER_ID, session);
    }

    @AfterEach
    void tearDown() {
        ToolMockRegistry.unregister(USER_ID);
    }

    private static LlmConfiguration.Task calculatorTask() {
        var task = new LlmConfiguration.Task();
        task.setId("llmTask-A");
        task.setEnableBuiltInTools(true);
        task.setBuiltInToolsWhitelist(List.of("calculator"));
        task.setEnableHttpCallTools(false);
        task.setEnableMcpCallTools(false);
        return task;
    }

    private static PendingToolCallBatch pausedOn(String args) {
        var call = new PendingToolCallBatch.PendingToolCall();
        call.setCallId("c1");
        call.setToolName("calculate");
        call.setSource("builtin");
        call.setArgumentsRaw(args);
        call.setArgumentsRedacted(args);
        var batch = new PendingToolCallBatch();
        batch.setPauseEpoch("epoch-1");
        batch.setLlmTaskId("llmTask-A");
        batch.setLlmTaskIndex(0);
        batch.setIterationIndex(0);
        batch.setActivatedToolNames(List.of());
        batch.setPauseCountThisTurn(1);
        batch.setCalls(new ArrayList<>(List.of(call)));
        batch.setTraceSoFar(new ArrayList<>());
        List<ChatMessage> transcript = List.of(UserMessage.from("compute"),
                AiMessage.from(List.of(ToolExecutionRequest.builder().id("c1").name("calculate").arguments(args).build())));
        batch.setChatTranscriptJson(new ChatTranscriptCodec().serialize(transcript, PendingToolCallBatch.TRANSCRIPT_MAX_BYTES_DEFAULT).json());
        return batch;
    }

    private static HitlDecision decided(HitlDecision.HitlVerdict verdict) {
        var decision = new HitlDecision();
        decision.setVerdict(verdict);
        decision.setNote("reviewed");
        decision.setDecidedBy(USER_ID);
        return decision;
    }

    @Test
    @DisplayName("approved: the call is answered by the suite's mock and recorded for the turn; the tool itself never runs")
    void approvedCallIsMockedAndRecorded() throws Exception {
        ChatModel model = mock(ChatModel.class);
        when(model.chat(any(ChatRequest.class))).thenReturn(ChatResponse.builder().aiMessage(AiMessage.from("Done.")).build());

        orchestrator.resumeToolLoop(model, calculatorTask(), memory, pausedOn("{\"expression\":\"6*7\"}"),
                decided(HitlDecision.HitlVerdict.APPROVED), true);

        verify(calculatorTool, never()).calculate(anyString());
        var calls = session.callsOfTurn(1);
        assertEquals(1, calls.size(), String.valueOf(calls));
        assertEquals("calculate", calls.getFirst().tool());
        assertEquals("{\"expression\":\"6*7\"}", calls.getFirst().arguments());
        assertEquals(ToolMockRegistry.Outcome.MOCKED, calls.getFirst().outcome());
    }

    @Test
    @DisplayName("rejected: the call reaches neither the registry nor the tool")
    void rejectedCallNeverExecutes() throws Exception {
        ChatModel model = mock(ChatModel.class);
        when(model.chat(any(ChatRequest.class))).thenReturn(ChatResponse.builder().aiMessage(AiMessage.from("Not done.")).build());

        orchestrator.resumeToolLoop(model, calculatorTask(), memory, pausedOn("{\"expression\":\"6*7\"}"),
                decided(HitlDecision.HitlVerdict.REJECTED), true);

        verify(calculatorTool, never()).calculate(anyString());
        assertTrue(session.calls().isEmpty(), String.valueOf(session.calls()));
        verify(journalStore, never()).tryClaim(anyString(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("the mock answer is what the model receives for the approved call")
    void mockAnswerReachesTheModel() throws Exception {
        ChatModel model = mock(ChatModel.class);
        var requests = new ArrayList<ChatRequest>();
        when(model.chat(any(ChatRequest.class))).thenAnswer(inv -> {
            requests.add(inv.getArgument(0));
            return ChatResponse.builder().aiMessage(AiMessage.from("Done.")).build();
        });

        orchestrator.resumeToolLoop(model, calculatorTask(), memory, pausedOn("{\"expression\":\"6*7\"}"),
                decided(HitlDecision.HitlVerdict.APPROVED), true);

        String seen = String.valueOf(requests.getFirst().messages());
        assertTrue(seen.contains("MOCKED-42"), seen);
    }
}
