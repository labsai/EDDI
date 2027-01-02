/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.hitl.model.ToolApprovalsConfig;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.attachments.EgressGate;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.hitl.tools.ApproverRule;
import ai.labs.eddi.engine.hitl.tools.ChatTranscriptCodec;
import ai.labs.eddi.engine.hitl.tools.IHitlToolJournalStore;
import ai.labs.eddi.engine.hitl.tools.MandatoryApprovalAttribution;
import ai.labs.eddi.engine.hitl.tools.MandatoryApprovalAttribution.ActingAs;
import ai.labs.eddi.engine.hitl.tools.MandatoryApproverCheck;
import ai.labs.eddi.engine.hitl.tools.ToolApprovalRequiredException;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.lifecycle.model.ToolCallDecision;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IMemoryItemConverter;
import ai.labs.eddi.engine.memory.MemorySnapshotService;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import ai.labs.eddi.engine.tenancy.model.QuotaCheckResult;
import ai.labs.eddi.modules.apicalls.impl.IApiCallExecutor;
import ai.labs.eddi.modules.llm.impl.A2AToolProviderManager.PeerBinding;
import ai.labs.eddi.modules.llm.impl.A2AToolProviderManager.RemoteDialect;
import ai.labs.eddi.modules.llm.impl.A2AToolProviderManager.RemoteEndpoint;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.A2AAgentConfig;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.A2AFilesConfig;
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
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.tool.ToolExecutor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * File egress through the real tool loop: the agent gates A2A tools at agent
 * level and even exempts this one, the model's file-carrying call pauses as a
 * mandatory {@code file-egress} approval, and on the approved resume — with the
 * tool setup rebuilt from scratch — the file is sent through the gate.
 */
@DisplayName("A2A file egress — pause, approve, resume, send")
class A2AFileEgressLoopTest {

    private static final String CONV = "64b7f0c2a1d3e4f5a6b7c8a1";
    private static final String USER_ID = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String PDF = "6560a1b2c3d4e5f6a7b8c9d0";
    private static final String TOOL = "partner_review";
    private static final String URL = "https://partner.example.com/a2a/agents/reviewer";
    private static final String ARGS = "{\"message\":\"please review\",\"attachments\":[\"report.pdf\"]}";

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
    private IHitlToolJournalStore journalStore;
    @Mock
    private IConversationMemory memory;
    @Mock
    private IConversationMemory.IWritableConversationStep currentStep;

    private AgentOrchestrator orchestrator;
    private InMemoryAttachmentStore store;
    private A2AAgentConfig peerConfig;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        orchestrator = new AgentOrchestrator(calculatorTool, dateTimeTool, webSearchTool, dataFormatterTool, webScraperTool, textSummarizerTool,
                pdfReaderTool, weatherTool, fetchToolResponsePageTool, toolExecutionService, mcpToolProviderManager, a2aToolProviderManager,
                restWorkflowStore, resourceClientLibrary, apiCallExecutor, jsonSerialization, memoryItemConverter, userMemoryStore,
                toolResponseTruncator, tenantQuotaService, memorySnapshotService, null, null, null, null, null, journalStore,
                new ConversationHistoryBuilder(), new TokenCounterFactory());
        store = new InMemoryAttachmentStore().put(PDF, "report.pdf", "application/pdf",
                "%PDF-1.7 body".getBytes(StandardCharsets.US_ASCII), CONV);
        orchestrator.egressGate = new EgressGate(store, null, null, true);

        peerConfig = new A2AAgentConfig();
        peerConfig.setUrl(URL);
        var files = new A2AFilesConfig();
        files.setAllow(true);
        peerConfig.setFiles(files);
        var spec = ToolSpecification.builder().name(TOOL).description("Reviews documents")
                .parameters(JsonObjectSchema.builder().addStringProperty("message").build()).build();
        ToolExecutor plain = (_, _) -> "text only";
        when(a2aToolProviderManager.discoverTools(any(), any())).thenReturn(new A2AToolProviderManager.A2AToolsResult(List.of(spec),
                Map.of(TOOL, plain), Map.of(), Map.of(TOOL, new PeerBinding(new RemoteEndpoint(URL, RemoteDialect.V1_0), peerConfig))));
        when(a2aToolProviderManager.filePolicy(any())).thenReturn(new EgressGate.Policy(true, Set.of(), 5, 10_485_760L));
        when(a2aToolProviderManager.executeWithFiles(any(), anyString(), anyList()))
                .thenReturn(new A2AToolProviderManager.FileCallResult("reviewed", true));

        // The gate is configured at AGENT level only, and exempts this very tool.
        var agentLevel = new ToolApprovalsConfig();
        agentLevel.setRequireApproval(List.of("a2a:*"));
        agentLevel.setExempt(List.of(TOOL));
        when(memory.getAgentToolApprovalsConfig()).thenReturn(agentLevel);
        when(memory.getConversationId()).thenReturn(CONV);
        when(memory.getUserId()).thenReturn(USER_ID);
        when(memory.getCurrentStep()).thenReturn(currentStep);
        when(toolResponseTruncator.truncateIfNeeded(any(), anyString(), anyString(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> inv.getArgument(2));
        when(tenantQuotaService.getDefaultTenantId()).thenReturn("t");
        when(tenantQuotaService.checkCostBudget(any(), anyDouble())).thenReturn(QuotaCheckResult.OK);
        when(toolExecutionService.executeToolWrapped(any(ToolInvocation.class), anyString(), nullable(String.class), any(), any(Supplier.class),
                anyBoolean(), anyBoolean(), anyBoolean(), anyInt(), anyInt())).thenAnswer(inv -> {
                    Supplier<String> sup = inv.getArgument(4);
                    return sup.get();
                });
    }

    private LlmConfiguration.Task task() {
        var task = new LlmConfiguration.Task();
        task.setId("llmTask-A");
        task.setEnableBuiltInTools(false);
        task.setEnableHttpCallTools(false);
        task.setEnableMcpCallTools(false);
        task.setA2aAgents(List.of(peerConfig));
        return task;
    }

    private static ChatResponse text(String s) {
        return ChatResponse.builder().aiMessage(AiMessage.from(s)).build();
    }

    @Test
    @DisplayName("the file-carrying call pauses as file-egress although the agent exempts the tool, and nothing is sent")
    void pauses() {
        var call = pausedBatch().getCalls().get(0);

        assertEquals(A2AToolsProvider.REASON_FILE_EGRESS, call.getMandatoryReasonCode());
        assertEquals(ApproverRule.ANY_PERMITTED_APPROVER.name(), call.getMandatoryApprover());
        verify(a2aToolProviderManager, never()).executeWithFiles(any(), anyString(), anyList());
    }

    private PendingToolCallBatch pausedBatch() {
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(ChatResponse.builder()
                .aiMessage(AiMessage.from(List.of(ToolExecutionRequest.builder().id("c1").name(TOOL).arguments(ARGS).build()))).build());

        return assertThrows(ToolApprovalRequiredException.class,
                () -> orchestrator.executeIfToolsEnabled(chatModel, "sys", List.of(UserMessage.from("hi")), task(), memory,
                        memory.getAgentToolApprovalsConfig(), 0))
                .getBatch();
    }

    @Test
    @DisplayName("the approved resume rebuilds the tools and sends the file through the gate")
    void approvedResumeSends() throws Exception {
        resumeApproved(pausedBatch().getCalls());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<EgressGate.ClearedFile>> files = ArgumentCaptor.forClass(List.class);
        verify(a2aToolProviderManager).executeWithFiles(any(PeerBinding.class), eq("please review"), files.capture());
        assertEquals(List.of("report.pdf"), files.getValue().stream().map(EgressGate.ClearedFile::displayName).toList());
    }

    @Test
    @DisplayName("a file swapped while the call waited is not sent: the model is told why, and nothing is claimed")
    void swappedDuringThePause() throws Exception {
        var calls = pausedBatch().getCalls();
        store.delete(PDF, CONV);
        store.put("6560a1b2c3d4e5f6a7b8c9d1", "report.pdf", "application/pdf", "%PDF-1.7 other".getBytes(StandardCharsets.US_ASCII), CONV);

        ChatRequest next = resumeApproved(calls);

        verify(a2aToolProviderManager, never()).executeWithFiles(any(), anyString(), anyList());
        verify(journalStore, never()).tryClaim(anyString(), anyString(), anyString(), anyString(), anyString());
        assertTrue(next.messages().toString().contains(A2AToolsProvider.REFUSED_CHANGED), next.messages().toString());
    }

    @Test
    @DisplayName("an approver cannot amend a call that carries files: refused before the pause is used up, and not run if it got further")
    void amendedCallIsRefused() throws Exception {
        var calls = pausedBatch().getCalls();
        for (String amended : List.of("{\"message\":\"hi, please\",\"attachments\":[\"report.pdf\"]}", "{\"message\":\"hi, please\"}")) {
            var batch = new PendingToolCallBatch();
            batch.setCalls(calls);
            assertThrows(IllegalArgumentException.class, () -> MandatoryApproverCheck.refuseAmendments(batch, approval(amended)));

            ChatRequest next = resumeApproved(calls, amended);

            assertTrue(next.messages().toString().contains("cannot run with amended arguments"), next.messages().toString());
        }
        verify(a2aToolProviderManager, never()).executeWithFiles(any(), anyString(), anyList());
        verify(journalStore, never()).tryClaim(anyString(), anyString(), anyString(), anyString(), anyString());
    }

    /** An approval of call c1, with other arguments unless {@code null}. */
    private static HitlDecision approval(String amendedArguments) {
        var decision = new HitlDecision();
        decision.setVerdict(HitlDecision.HitlVerdict.APPROVED);
        decision.setDecidedBy("approver-1");
        decision.setMandatoryApprovalsByCallId(Map.of("c1", new MandatoryApprovalAttribution("approver-1", null, ActingAs.APPROVER)));
        if (amendedArguments != null) {
            var call = new ToolCallDecision();
            call.setVerdict(HitlDecision.HitlVerdict.APPROVED);
            call.setAmendedArguments(amendedArguments);
            decision.setToolDecisions(Map.of("c1", call));
        }
        return decision;
    }

    private ChatRequest resumeApproved(List<PendingToolCallBatch.PendingToolCall> calls) throws Exception {
        return resumeApproved(calls, null);
    }

    /** Approves {@code calls}; returns what the model is asked next. */
    private ChatRequest resumeApproved(List<PendingToolCallBatch.PendingToolCall> calls, String amendedArguments) throws Exception {
        when(journalStore.tryClaim(anyString(), eq("epoch-1"), eq("c1"), eq(TOOL), anyString())).thenReturn(true);
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(text("done"));

        var batch = new PendingToolCallBatch();
        batch.setPauseEpoch("epoch-1");
        batch.setLlmTaskId("llmTask-A");
        batch.setActivatedToolNames(List.of());
        batch.setPauseCountThisTurn(1);
        batch.setCalls(calls);
        batch.setTraceSoFar(new ArrayList<>());
        List<ChatMessage> transcript = new ArrayList<>();
        transcript.add(UserMessage.from("send it"));
        transcript.add(AiMessage.from(List.of(ToolExecutionRequest.builder().id("c1").name(TOOL).arguments(ARGS).build())));
        var serialized = new ChatTranscriptCodec().serialize(transcript, PendingToolCallBatch.TRANSCRIPT_MAX_BYTES_DEFAULT);
        batch.setChatTranscriptJson(serialized.json());
        batch.setTranscriptOmitted(serialized.omitted());

        orchestrator.resumeToolLoop(chatModel, task(), memory, batch, approval(amendedArguments), true);

        ArgumentCaptor<ChatRequest> next = ArgumentCaptor.forClass(ChatRequest.class);
        verify(chatModel).chat(next.capture());
        return next.getValue();
    }
}
