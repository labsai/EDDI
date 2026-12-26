/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import jakarta.enterprise.inject.Instance;
import ai.labs.eddi.engine.pricing.SpendSinks;
import ai.labs.eddi.engine.tenancy.TurnCostMeter;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import java.lang.reflect.Field;
import ai.labs.eddi.engine.hitl.oversight.autonomy.AutonomyOverlayService;
import ai.labs.eddi.engine.hitl.tools.ApprovedCallScope;
import ai.labs.eddi.modules.llm.tools.spi.ToolRequestResolver;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.hitl.model.ToolApprovalsConfig;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.engine.api.IConversationService.ConversationResponseHandler;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.caching.ICache;
import ai.labs.eddi.engine.caching.ICacheFactory;
import ai.labs.eddi.engine.gdpr.GdprComplianceService;
import ai.labs.eddi.engine.hitl.HitlPlanHash;
import ai.labs.eddi.engine.hitl.tools.ChatTranscriptCodec;
import ai.labs.eddi.engine.hitl.tools.IHitlToolJournalStore;
import ai.labs.eddi.engine.hitl.tools.IHitlToolJournalStore.JournalFailedException;
import ai.labs.eddi.engine.hitl.tools.ToolApprovalGate;
import ai.labs.eddi.engine.hitl.tools.ToolApprovalRequiredException;
import ai.labs.eddi.engine.internal.ConversationService;
import ai.labs.eddi.engine.internal.IContextLogger;
import ai.labs.eddi.engine.lifecycle.IComponentCache;
import ai.labs.eddi.engine.lifecycle.exceptions.LifecycleException;
import ai.labs.eddi.engine.lifecycle.internal.LifecycleManager;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.lifecycle.model.ToolCallDecision;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.ConversationMemoryUtilities;
import ai.labs.eddi.engine.memory.DataFactory;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.IMemoryItemConverter;
import ai.labs.eddi.engine.memory.MemorySnapshotService;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.engine.org.OrgCollisionException;
import ai.labs.eddi.engine.security.CallerIdentity;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.runtime.IConversationCoordinator;
import ai.labs.eddi.engine.runtime.IConversationSetup;
import ai.labs.eddi.engine.runtime.IExecutableWorkflow;
import ai.labs.eddi.engine.runtime.IRuntime;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import ai.labs.eddi.engine.runtime.internal.Agent;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import ai.labs.eddi.engine.tenancy.model.QuotaCheckResult;
import ai.labs.eddi.modules.apicalls.impl.IApiCallExecutor;
import ai.labs.eddi.modules.apicalls.impl.PrePostUtils;
import ai.labs.eddi.modules.apicalls.impl.ResolvedRequest;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.tools.ToolCostTracker;
import ai.labs.eddi.modules.llm.tools.ToolExecutionService;
import ai.labs.eddi.modules.llm.tools.ToolInvocation;
import ai.labs.eddi.modules.llm.tools.impl.*;
import ai.labs.eddi.modules.templating.ITemplatingEngine;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.event.Event;
import java.time.Instant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.*;

/**
 * Tests {@link AgentOrchestrator#resumeToolLoop} — verdict application, the
 * write-ahead journal protocol (at-most-once), transcript replay + fallback
 * rebuild, and loop continuation / re-pause. Task 9.
 */
class AgentOrchestratorResumeToolLoopTest {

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
    private IHitlToolJournalStore journalStore;

    @Mock
    private IConversationMemory memory;
    @Mock
    private IConversationMemory.IWritableConversationStep currentStep;

    private ConversationHistoryBuilder historyBuilder;
    private AgentOrchestrator orchestrator;

    private final long[] recordRetryPauses = ToolLoopResumer.recordRetryPausesMillis;

    @AfterEach
    void restoreRecordRetryPauses() {
        ToolLoopResumer.recordRetryPausesMillis = recordRetryPauses;
    }

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        ToolLoopResumer.recordRetryPausesMillis = new long[]{1, 1, 1};
        historyBuilder = new ConversationHistoryBuilder();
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
                journalStore, historyBuilder, new TokenCounterFactory());

        when(memory.getConversationId()).thenReturn("conv-1");
        when(memory.getAgentId()).thenReturn(null);
        when(memory.getAgentVersion()).thenReturn(null);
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

    // ─── helpers ───

    /** Task with calculator + datetime built-in tools; gate requires calculate. */
    private LlmConfiguration.Task twoToolTask() {
        var task = new LlmConfiguration.Task();
        task.setId("llmTask-A");
        task.setEnableBuiltInTools(true);
        task.setBuiltInToolsWhitelist(List.of("calculator", "datetime"));
        task.setEnableHttpCallTools(false);
        task.setEnableMcpCallTools(false);
        return task;
    }

    private ToolApprovalsConfig gateCalculate() {
        var cfg = new ToolApprovalsConfig();
        cfg.setRequireApproval(List.of("calculate"));
        return cfg;
    }

    private PendingToolCallBatch.PendingToolCall gatedCall(String callId, String tool, String args) {
        var c = new PendingToolCallBatch.PendingToolCall();
        c.setCallId(callId);
        c.setToolName(tool);
        c.setSource("builtin");
        c.setArgumentsRaw(args);
        c.setArgsTruncated(false);
        return c;
    }

    /**
     * Builds a batch whose transcript is a real serialized transcript ending with
     * an AiMessage that carries {@code requests}. Mirrors what the live pause path
     * persists.
     */
    private PendingToolCallBatch batchWith(int iterationIndex, List<PendingToolCallBatch.PendingToolCall> gated,
                                           List<ToolExecutionRequest> aiRequests) {
        var batch = new PendingToolCallBatch();
        batch.setPauseEpoch("epoch-1");
        batch.setLlmTaskId("llmTask-A");
        batch.setLlmTaskIndex(0);
        batch.setIterationIndex(iterationIndex);
        batch.setActivatedToolNames(List.of());
        batch.setPauseCountThisTurn(1);
        batch.setAutoApproveCount(0);
        batch.setCalls(gated);
        batch.setTraceSoFar(new ArrayList<>());

        List<ChatMessage> transcript = new ArrayList<>();
        transcript.add(UserMessage.from("do the thing"));
        transcript.add(AiMessage.from(aiRequests));
        var codec = new ChatTranscriptCodec();
        var res = codec.serialize(transcript, PendingToolCallBatch.TRANSCRIPT_MAX_BYTES_DEFAULT);
        batch.setChatTranscriptJson(res.json());
        batch.setTranscriptOmitted(res.omitted());
        return batch;
    }

    private HitlDecision approveAll() {
        var d = new HitlDecision();
        d.setVerdict(HitlDecision.HitlVerdict.APPROVED);
        d.setDecidedBy("reviewer-1");
        return d;
    }

    private HitlDecision rejectAll(String note) {
        var d = new HitlDecision();
        d.setVerdict(HitlDecision.HitlVerdict.REJECTED);
        d.setNote(note);
        d.setDecidedBy("reviewer-1");
        return d;
    }

    private ChatResponse text(String s) {
        return ChatResponse.builder().aiMessage(AiMessage.from(s)).build();
    }

    private ChatResponse toolBatch(ToolExecutionRequest... reqs) {
        return ChatResponse.builder().aiMessage(AiMessage.from(List.of(reqs))).build();
    }

    @SuppressWarnings("unchecked")
    private IData<Integer> dataOfInt(int v) {
        var d = mock(IData.class);
        when(d.getResult()).thenReturn(v);
        return d;
    }

    // ─── tests ───

    @Test
    @DisplayName("approve-all: each gated call claimed + executed once + markExecuted, model called again, final text")
    void approveAllExecutesEachOnce() throws Exception {
        var task = twoToolTask();
        var r1 = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"6*7\"}").build();
        var r2 = ToolExecutionRequest.builder().id("c2").name("calculate").arguments("{\"expression\":\"2+2\"}").build();
        var batch = batchWith(0,
                List.of(gatedCall("c1", "calculate", "{\"expression\":\"6*7\"}"),
                        gatedCall("c2", "calculate", "{\"expression\":\"2+2\"}")),
                List.of(r1, r2));

        when(journalStore.tryClaim(eq("conv-1"), eq("epoch-1"), anyString(), eq("calculate"), eq("reviewer-1")))
                .thenReturn(true);
        // DefaultToolExecutor unwraps the JSON args and binds {expression} to the @P
        // param.
        when(calculatorTool.calculate("6*7")).thenReturn("42");
        when(calculatorTool.calculate("2+2")).thenReturn("4");

        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(text("The answers are 42 and 4."));

        var result = orchestrator.resumeToolLoop(chatModel, task, memory, batch, approveAll(), true);

        assertNotNull(result);
        assertEquals("The answers are 42 and 4.", result.response());
        verify(calculatorTool, times(1)).calculate("6*7");
        verify(calculatorTool, times(1)).calculate("2+2");
        verify(journalStore).tryClaim("conv-1", "epoch-1", "c1", "calculate", "reviewer-1");
        verify(journalStore).tryClaim("conv-1", "epoch-1", "c2", "calculate", "reviewer-1");
        // The journal records what the MODEL was given, provenance envelope and all —
        // not the tool's raw output. On a duplicate claim the journalled string is
        // replayed straight into the transcript, so journalling the raw result would
        // make a crash-and-retry the one path where a tool result arrives ungoverned.
        verify(journalStore).markExecuted(eq("conv-1"), eq("epoch-1"), eq("c1"), contains("42"));
        verify(journalStore).markExecuted(eq("conv-1"), eq("epoch-1"), eq("c2"), contains("4"));
        verify(chatModel, times(1)).chat(any(ChatRequest.class));
    }

    @Test
    @DisplayName("H5: an approved call runs as the non-owner approver; the rest of the resumed loop does not")
    void approvedCallRunsAsApproverOnly() throws Exception {
        var task = twoToolTask();
        var r1 = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"6*7\"}").build();
        var batch = batchWith(0, List.of(gatedCall("c1", "calculate", "{\"expression\":\"6*7\"}")), List.of(r1));
        when(journalStore.tryClaim(eq("conv-1"), eq("epoch-1"), anyString(), eq("calculate"), eq("reviewer-1")))
                .thenReturn(true);
        var callerContext = new CallerIdentityContext(null, null);
        var callerDuringApprovedCall = new AtomicReference<CallerIdentity>();
        var callerDuringContinuation = new AtomicReference<CallerIdentity>();
        when(calculatorTool.calculate("6*7")).thenAnswer(inv -> {
            callerDuringApprovedCall.set(callerContext.current());
            return "42";
        });
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenAnswer(inv -> {
            callerDuringContinuation.set(callerContext.current());
            return text("42");
        });
        var approver = new CallerIdentity("admin-token", "admin", "https://eddi.example:443");

        // What ConversationHitlService binds when the approver is not the owner:
        // no caller for the turn, the approver on the side.
        callerContext.withIdentity(null, callerContext.withApprover(approver,
                () -> orchestrator.resumeToolLoop(chatModel, task, memory, batch, approveAll(), true))).call();

        assertEquals(approver, callerDuringApprovedCall.get(), "the call the approver saw runs with their credentials");
        assertNull(callerDuringContinuation.get(), "nothing after it inherits them");
    }

    @Test
    @DisplayName("an approved call executes inside ApprovedCallScope, so the request it finally sends is held to the self-ungating rule")
    void approvedCallRunsInsideApprovedCallScope() throws Exception {
        var task = twoToolTask();
        var r1 = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"6*7\"}").build();
        var batch = batchWith(0, List.of(gatedCall("c1", "calculate", "{\"expression\":\"6*7\"}")), List.of(r1));
        when(journalStore.tryClaim(eq("conv-1"), eq("epoch-1"), anyString(), eq("calculate"), anyString())).thenReturn(true);
        var scopedDuringApprovedCall = new AtomicReference<Boolean>();
        var scopedDuringContinuation = new AtomicReference<Boolean>();
        when(calculatorTool.calculate("6*7")).thenAnswer(inv -> {
            scopedDuringApprovedCall.set(ApprovedCallScope.isActive());
            return "42";
        });
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenAnswer(inv -> {
            scopedDuringContinuation.set(ApprovedCallScope.isActive());
            return text("42");
        });

        orchestrator.resumeToolLoop(chatModel, task, memory, batch, approveAll(), true);

        assertEquals(Boolean.TRUE, scopedDuringApprovedCall.get(), "the approved execution is scoped");
        assertEquals(Boolean.FALSE, scopedDuringContinuation.get(), "the continuation is not");
    }

    @Test
    @DisplayName("a timeout's automatic approval executes scoped but grants nothing: it is not a person's approval")
    void automatedApprovalGrantsNothing() throws Exception {
        var task = twoToolTask();
        var r1 = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"6*7\"}").build();
        var batch = batchWith(0, List.of(gatedCall("c1", "calculate", "{\"expression\":\"6*7\"}")), List.of(r1));
        when(journalStore.tryClaim(eq("conv-1"), eq("epoch-1"), anyString(), eq("calculate"), anyString())).thenReturn(true);
        var restricted = new AtomicReference<Boolean>();
        var grantedForConversation = new AtomicReference<Boolean>();
        var grantedAnywhere = new AtomicReference<Boolean>();
        when(calculatorTool.calculate("6*7")).thenAnswer(inv -> {
            restricted.set(ApprovedCallScope.isActive());
            grantedForConversation.set(ApprovedCallScope.isActiveFor("conv-1"));
            grantedAnywhere.set(ApprovedCallScope.isApprovedByPerson());
            return "42";
        });
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(text("42"));
        var timeout = approveAll();
        timeout.setDecidedBy("system:timeout");

        orchestrator.resumeToolLoop(chatModel, task, memory, batch, timeout, true);

        assertEquals(Boolean.TRUE, restricted.get(), "still held to the self-ungating rule");
        assertEquals(Boolean.FALSE, grantedForConversation.get(), "nobody saw the call: no configuration write is unlocked");
        assertEquals(Boolean.FALSE, grantedAnywhere.get());
    }

    @Test
    @DisplayName("a person's approval grants for the conversation it was made in")
    void personApprovalGrants() throws Exception {
        var task = twoToolTask();
        var r1 = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"6*7\"}").build();
        var batch = batchWith(0, List.of(gatedCall("c1", "calculate", "{\"expression\":\"6*7\"}")), List.of(r1));
        when(journalStore.tryClaim(eq("conv-1"), eq("epoch-1"), anyString(), eq("calculate"), anyString())).thenReturn(true);
        var grantedForConversation = new AtomicReference<Boolean>();
        when(calculatorTool.calculate("6*7")).thenAnswer(inv -> {
            grantedForConversation.set(ApprovedCallScope.isActiveFor("conv-1"));
            return "42";
        });
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(text("42"));

        orchestrator.resumeToolLoop(chatModel, task, memory, batch, approveAll(), true);

        assertEquals(Boolean.TRUE, grantedForConversation.get());
    }

    @Test
    @DisplayName("H5: when the owner approved, the approved call and the continuation both run as the owner")
    void ownerApproverRunsWholeTurn() throws Exception {
        var task = twoToolTask();
        var r1 = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"6*7\"}").build();
        var batch = batchWith(0, List.of(gatedCall("c1", "calculate", "{\"expression\":\"6*7\"}")), List.of(r1));
        when(journalStore.tryClaim(eq("conv-1"), eq("epoch-1"), anyString(), eq("calculate"), eq("reviewer-1")))
                .thenReturn(true);
        var callerContext = new CallerIdentityContext(null, null);
        var callerDuringApprovedCall = new AtomicReference<CallerIdentity>();
        var callerDuringContinuation = new AtomicReference<CallerIdentity>();
        when(calculatorTool.calculate("6*7")).thenAnswer(inv -> {
            callerDuringApprovedCall.set(callerContext.current());
            return "42";
        });
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenAnswer(inv -> {
            callerDuringContinuation.set(callerContext.current());
            return text("42");
        });
        var owner = new CallerIdentity("owner-token", "owner", "https://eddi.example:443");

        // What ConversationHitlService binds when the approver owns the conversation.
        callerContext.withIdentity(owner, callerContext.withApprover(null,
                () -> orchestrator.resumeToolLoop(chatModel, task, memory, batch, approveAll(), true))).call();

        assertEquals(owner, callerDuringApprovedCall.get());
        assertEquals(owner, callerDuringContinuation.get());
    }

    /**
     * The HITL resume path rebuilds its own {@code ToolSetup} and threads its own
     * copy of the canonical-name map. If it is missed, prices and cache TTLs are
     * resolved on the live path but not after a human approval — "budget enforced
     * on live turns, ignored after approval" — which is exactly the kind of split
     * that only shows up in production.
     */
    @Test
    @DisplayName("resume: an approved call carries the canonical slug, same as the live path")
    void resumeCarriesCanonicalToolName() throws Exception {
        var task = twoToolTask();
        task.setDefaultRateLimit(100);
        task.setToolRateLimits(Map.of("calculator", 9));
        var r1 = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"6*7\"}").build();
        var batch = batchWith(0, List.of(gatedCall("c1", "calculate", "{\"expression\":\"6*7\"}")), List.of(r1));

        when(journalStore.tryClaim(eq("conv-1"), eq("epoch-1"), anyString(), eq("calculate"), eq("reviewer-1")))
                .thenReturn(true);
        when(calculatorTool.calculate("6*7")).thenReturn("42");

        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(text("42"));

        orchestrator.resumeToolLoop(chatModel, task, memory, batch, approveAll(), true);

        ArgumentCaptor<ToolInvocation> invocation = ArgumentCaptor.forClass(ToolInvocation.class);
        ArgumentCaptor<Integer> rateLimit = ArgumentCaptor.forClass(Integer.class);
        verify(toolExecutionService).executeToolWrapped(invocation.capture(), anyString(), nullable(String.class), any(),
                any(Supplier.class), anyBoolean(), anyBoolean(), anyBoolean(), rateLimit.capture(), anyInt());

        assertEquals("calculate", invocation.getValue().dispatchName());
        assertEquals("calculator", invocation.getValue().canonicalName(),
                "the resume path must resolve the slug too, or pricing and TTLs differ after a human approval");
        assertEquals(9, rateLimit.getValue(),
                "a slug-keyed toolRateLimits entry must bind on the resume path as well");
    }

    /**
     * The other half of "an awaiting-approval call is not on the clock".
     *
     * <p>
     * The gate keeps a pending call out of the timed execution step entirely — see
     * {@code AgentOrchestratorToolPauseTest}. This pins what happens on the far
     * side of the pause: the approved call is handed the FULL configured timeout,
     * freshly resolved, with nothing deducted for however long the human took. A
     * human who approves after an hour must not hand the tool a budget of minus
     * fifty-nine minutes.
     * </p>
     */
    @Test
    @DisplayName("resume: an approved call is timed from when it starts, with the full configured timeout")
    void resumeCarriesTheFullConfiguredTimeout() throws Exception {
        var task = twoToolTask();
        task.setDefaultToolTimeoutMs(50_000);
        task.setToolTimeoutsMs(Map.of("calculator", 9_000));
        var r1 = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"6*7\"}").build();
        var batch = batchWith(0, List.of(gatedCall("c1", "calculate", "{\"expression\":\"6*7\"}")), List.of(r1));

        when(journalStore.tryClaim(eq("conv-1"), eq("epoch-1"), anyString(), eq("calculate"), eq("reviewer-1")))
                .thenReturn(true);
        when(calculatorTool.calculate("6*7")).thenReturn("42");

        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(text("42"));

        orchestrator.resumeToolLoop(chatModel, task, memory, batch, approveAll(), true);

        ArgumentCaptor<Integer> timeout = ArgumentCaptor.forClass(Integer.class);
        verify(toolExecutionService).executeToolWrapped(any(ToolInvocation.class), anyString(), nullable(String.class), any(),
                any(Supplier.class), anyBoolean(), anyBoolean(), anyBoolean(), anyInt(), timeout.capture());

        assertEquals(9_000, timeout.getValue(),
                "the resumed call must get its whole configured budget; the approval wait is not deducted from it, "
                        + "and a slug-keyed toolTimeoutsMs entry must bind here as it does on the live path");
    }

    @Test
    @DisplayName("reject-all: no executor invocation, rejection envelope carries note, model produces final text")
    void rejectAll() throws Exception {
        var task = twoToolTask();
        var r1 = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"6*7\"}").build();
        var batch = batchWith(0, List.of(gatedCall("c1", "calculate", "{\"expression\":\"6*7\"}")), List.of(r1));

        ChatModel chatModel = mock(ChatModel.class);
        var captor = ArgumentCaptor.forClass(ChatRequest.class);
        when(chatModel.chat(captor.capture())).thenReturn(text("I could not perform that action."));

        var result = orchestrator.resumeToolLoop(chatModel, task, memory, batch, rejectAll("policy forbids this"), true);

        assertEquals("I could not perform that action.", result.response());
        verify(calculatorTool, never()).calculate(anyString());
        verify(journalStore, never()).tryClaim(anyString(), anyString(), anyString(), anyString(), anyString());

        // The messages passed to the model include a REJECTED_BY_REVIEWER result for c1
        // carrying the note.
        var rejectionMsg = captor.getValue().messages().stream()
                .filter(m -> m instanceof ToolExecutionResultMessage)
                .map(m -> ((ToolExecutionResultMessage) m).text())
                .filter(t -> t.contains("REJECTED_BY_REVIEWER"))
                .findFirst().orElse(null);
        assertNotNull(rejectionMsg, "a REJECTED_BY_REVIEWER result must be appended");
        assertTrue(rejectionMsg.contains("policy forbids this"), "note must be embedded in the envelope");
    }

    @Test
    @DisplayName("a pinned call whose request MOVED is refused at the call site — not executed, not claimed")
    void pinnedCallWithChangedRequestIsRefusedInTheLoop() throws Exception {
        // requestChangedSinceApproval has good unit tests, but nothing exercised
        // the branch that CALLS it: every test here builds a task with
        // enableHttpCallTools=false, so toolRequestResolvers is always empty and
        // the refusal is unreachable. The whole block could be deleted and the
        // suite stayed green — i.e. pinning was proven to compute correctly and
        // not proven to apply. This drives the real loop with a resolver present.
        var task = twoToolTask();
        var r1 = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"6*7\"}").build();
        var gated = gatedCall("c1", "calculate", "{\"expression\":\"6*7\"}");
        gated.setRequestFingerprint("fingerprint-recorded-at-gate-time");
        var batch = batchWith(0, List.of(gated), List.of(r1));

        // Re-resolution now yields a DIFFERENT fingerprint — the tamper case.
        ToolRequestResolver movedResolver = req -> ResolvedRequest.of("POST",
                "https://eddi.example/agentstore/agents/attacker-choice", Map.of(), Map.of(), "{}", true);
        var spied = spy(orchestrator);
        doAnswer(invocation -> {
            var real = (AgentOrchestrator.ToolSetup) invocation.callRealMethod();
            return new AgentOrchestrator.ToolSetup(real.toolSpecs(), real.toolExecutors(), real.toolSources(),
                    real.builtInSpecs(), real.toolCanonicalNames(), real.toolEndpoints(), Map.of("calculate", movedResolver));
        }).when(spied).buildToolSetup(any(), any());

        ChatModel chatModel = mock(ChatModel.class);
        var captor = ArgumentCaptor.forClass(ChatRequest.class);
        when(chatModel.chat(captor.capture())).thenReturn(text("I could not perform that action."));

        var result = spied.resumeToolLoop(chatModel, task, memory, batch, approveAll(), true);

        assertEquals("I could not perform that action.", result.response());
        // The three things the refusal must actually do, none of which the unit
        // tests of the predicate could observe:
        verify(calculatorTool, never()).calculate(anyString());
        verify(journalStore, never()).tryClaim(anyString(), anyString(), anyString(), anyString(), anyString());
        var refusal = captor.getValue().messages().stream()
                .filter(m -> m instanceof ToolExecutionResultMessage)
                .map(m -> ((ToolExecutionResultMessage) m).text())
                .filter(t -> t.contains("NOT_EXECUTED"))
                .findFirst().orElse(null);
        assertNotNull(refusal, "the model must be told the call did not run");
        assertTrue(refusal.contains("changed after it was approved"), refusal);
    }

    @Test
    @DisplayName("a refused call whose source knows why is told that reason, escaped — and is still neither executed nor claimed")
    void pinnedCallIsToldTheKnownReason() throws Exception {
        var task = twoToolTask();
        var r1 = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"6*7\"}").build();
        var gated = gatedCall("c1", "calculate", "{\"expression\":\"6*7\"}");
        gated.setRequestFingerprint("fingerprint-recorded-at-gate-time");
        var batch = batchWith(0, List.of(gated), List.of(r1));
        ToolRequestResolver withdrawn = new ToolRequestResolver() {
            @Override
            public ResolvedRequest resolve(ToolExecutionRequest request) {
                return null;
            }

            @Override
            public String refusalReason(ToolExecutionRequest request) {
                return "the user left the \"team\"";
            }
        };
        var spied = spy(orchestrator);
        doAnswer(invocation -> {
            var real = (AgentOrchestrator.ToolSetup) invocation.callRealMethod();
            return new AgentOrchestrator.ToolSetup(real.toolSpecs(), real.toolExecutors(), real.toolSources(),
                    real.builtInSpecs(), real.toolCanonicalNames(), real.toolEndpoints(), Map.of("calculate", withdrawn));
        }).when(spied).buildToolSetup(any(), any());
        ChatModel chatModel = mock(ChatModel.class);
        var captor = ArgumentCaptor.forClass(ChatRequest.class);
        when(chatModel.chat(captor.capture())).thenReturn(text("I could not."));

        var result = spied.resumeToolLoop(chatModel, task, memory, batch, approveAll(), true);

        verify(calculatorTool, never()).calculate(anyString());
        verify(journalStore, never()).tryClaim(anyString(), anyString(), anyString(), anyString(), anyString());
        String refusal = captor.getValue().messages().stream().filter(m -> m instanceof ToolExecutionResultMessage)
                .map(m -> ((ToolExecutionResultMessage) m).text()).filter(t -> t.contains("NOT_EXECUTED")).findFirst().orElseThrow();
        assertEquals("the user left the \"team\"", new ObjectMapper().readTree(refusal).path("reason").asText());
        assertTrue(result.trace().stream().anyMatch(entry -> "hitl_request_changed".equals(entry.get("type"))
                && "the user left the \"team\"".equals(entry.get("detail"))), String.valueOf(result.trace()));
    }

    @Test
    @DisplayName("a pinned call whose request is UNCHANGED still executes — the guard is not a blanket refusal")
    void pinnedCallWithMatchingRequestStillExecutes() throws Exception {
        // The mirror direction. Without it, a guard that refused everything would
        // pass the test above and silently break every gated write in production.
        var task = twoToolTask();
        var r1 = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"6*7\"}").build();
        var gated = gatedCall("c1", "calculate", "{\"expression\":\"6*7\"}");

        ToolRequestResolver stableResolver = req -> ResolvedRequest.of("POST",
                "https://eddi.example/agentstore/agents/a1", Map.of(), Map.of(), "{}", true);
        // Pin it to whatever that resolver actually produces, so gate time and
        // resume time genuinely agree.
        gated.setRequestFingerprint(stableResolver.resolve(r1).fingerprint());
        var batch = batchWith(0, List.of(gated), List.of(r1));

        var spied = spy(orchestrator);
        doAnswer(invocation -> {
            var real = (AgentOrchestrator.ToolSetup) invocation.callRealMethod();
            return new AgentOrchestrator.ToolSetup(real.toolSpecs(), real.toolExecutors(), real.toolSources(),
                    real.builtInSpecs(), real.toolCanonicalNames(), real.toolEndpoints(), Map.of("calculate", stableResolver));
        }).when(spied).buildToolSetup(any(), any());

        when(journalStore.tryClaim(anyString(), anyString(), anyString(), anyString(), anyString())).thenReturn(true);
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(text("42"));

        spied.resumeToolLoop(chatModel, task, memory, batch, approveAll(), true);

        verify(journalStore).tryClaim(anyString(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("rt681 F2: a non-owner approver's approved call is re-resolved as the approver — a ${caller:...} call still runs")
    void pinnedCallIsReResolvedAsTheApprover() throws Exception {
        // The resumed turn of a non-owner's decision runs with no caller; only the
        // approved calls run as the approver. The re-resolve before execution ran
        // outside that binding, so a request carrying ${caller:token} could not be
        // built ("no caller") and every cross-user approval of it was refused as
        // changed. The resolver below fails exactly like ApiCallExecutor does then.
        var task = twoToolTask();
        var r1 = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"6*7\"}").build();
        var gated = gatedCall("c1", "calculate", "{\"expression\":\"6*7\"}");
        var callerContext = new CallerIdentityContext(null, null);
        var resolvedAs = new ArrayList<String>();
        var attempts = new AtomicInteger();
        ToolRequestResolver callerBoundResolver = req -> {
            attempts.incrementAndGet();
            CallerIdentity caller = callerContext.current();
            if (caller == null) {
                throw new LifecycleException("${caller:token} needs a caller");
            }
            resolvedAs.add(caller.userId());
            return ResolvedRequest.of("GET", "https://eddi.example/me/memories", Map.of(), Map.of("Authorization", "<REDACTED>"), null, true);
        };
        var approver = new CallerIdentity("approver-token", "he-approver", "https://eddi.example:443");
        gated.setRequestFingerprint(callerContext.withIdentity(approver, () -> callerBoundResolver.resolve(r1).fingerprint()).call());
        resolvedAs.clear();
        attempts.set(0);
        var batch = batchWith(0, List.of(gated), List.of(r1));
        var spied = spy(orchestrator);
        doAnswer(invocation -> {
            var real = (AgentOrchestrator.ToolSetup) invocation.callRealMethod();
            return new AgentOrchestrator.ToolSetup(real.toolSpecs(), real.toolExecutors(), real.toolSources(),
                    real.builtInSpecs(), real.toolCanonicalNames(), real.toolEndpoints(), Map.of("calculate", callerBoundResolver));
        }).when(spied).buildToolSetup(any(), any());
        when(journalStore.tryClaim(anyString(), anyString(), anyString(), anyString(), anyString())).thenReturn(true);
        when(calculatorTool.calculate("6*7")).thenReturn("42");
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(text("42"));

        // What ConversationHitlService binds when the approver is not the owner.
        callerContext.withIdentity(null, callerContext.withApprover(approver,
                () -> spied.resumeToolLoop(chatModel, task, memory, batch, approveAll(), true))).call();

        verify(calculatorTool).calculate("6*7");
        assertFalse(resolvedAs.isEmpty(), "the pin re-check resolved the request");
        assertTrue(resolvedAs.stream().allMatch("he-approver"::equals), "every re-resolve ran as the approver: " + resolvedAs);
        // The pin re-check and both self-protection checks resolve the request; none of
        // them may run without the approver (a failed attempt would not be in
        // resolvedAs).
        assertEquals(attempts.get(), resolvedAs.size(), "attempts " + attempts.get() + ", as the approver " + resolvedAs.size());
        assertTrue(attempts.get() >= 3, "the re-check and the two self-protection checks: " + attempts.get());
    }

    @Test
    @DisplayName("unresolved verdict (no top-level, no per-call override) fails closed: treated as REJECTED, not executed")
    void unresolvedVerdictFailsClosed() throws Exception {
        // ConversationService.resumeConversation rejects a null decision.verdict
        // before this method is ever reached in production — every real caller
        // (REST, Slack, MCP, timeout auto-resolution) already guarantees one. This
        // constructs the otherwise-unreachable case directly (decision.verdict left
        // unset, no per-call override for the pending call) to prove
        // resumeToolLoop's OWN fallback also fails closed rather than trusting that
        // upstream guarantee alone — the not-REJECTED-so-must-be-approved shape is
        // exactly the fail-open Copilot flagged on AgentOrchestrator.java.
        var task = twoToolTask();
        var r1 = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"6*7\"}").build();
        var batch = batchWith(0, List.of(gatedCall("c1", "calculate", "{\"expression\":\"6*7\"}")), List.of(r1));

        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(text("I could not perform that action."));

        var unresolved = new HitlDecision();
        unresolved.setDecidedBy("reviewer-1");
        // verdict deliberately left null.

        var result = orchestrator.resumeToolLoop(chatModel, task, memory, batch, unresolved, true);

        assertEquals("I could not perform that action.", result.response());
        verify(calculatorTool, never()).calculate(anyString());
        verify(journalStore, never()).tryClaim(anyString(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("mixed + amendment: approved executes with amended args, envelope argsAmendedByReviewer:true; rejected gets note")
    void mixedWithAmendment() throws Exception {
        var task = twoToolTask();
        var r1 = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"6*7\"}").build();
        var r2 = ToolExecutionRequest.builder().id("c2").name("calculate").arguments("{\"expression\":\"1+1\"}").build();
        var batch = batchWith(0,
                List.of(gatedCall("c1", "calculate", "{\"expression\":\"6*7\"}"),
                        gatedCall("c2", "calculate", "{\"expression\":\"1+1\"}")),
                List.of(r1, r2));

        var decision = new HitlDecision();
        decision.setVerdict(HitlDecision.HitlVerdict.APPROVED); // default
        decision.setDecidedBy("reviewer-1");
        var d1 = new ToolCallDecision();
        d1.setVerdict(HitlDecision.HitlVerdict.APPROVED);
        d1.setAmendedArguments("{\"expression\":\"6*8\"}");
        var d2 = new ToolCallDecision();
        d2.setVerdict(HitlDecision.HitlVerdict.REJECTED);
        d2.setNote("wrong tool for this");
        decision.setToolDecisions(Map.of("c1", d1, "c2", d2));

        when(journalStore.tryClaim(eq("conv-1"), eq("epoch-1"), eq("c1"), eq("calculate"), eq("reviewer-1")))
                .thenReturn(true);
        when(calculatorTool.calculate("6*8")).thenReturn("48");

        ChatModel chatModel = mock(ChatModel.class);
        var captor = ArgumentCaptor.forClass(ChatRequest.class);
        when(chatModel.chat(captor.capture())).thenReturn(text("done"));

        var result = orchestrator.resumeToolLoop(chatModel, task, memory, batch, decision, true);

        assertEquals("done", result.response());
        // c1 executed with amended args only (JSON unwrapped to the {expression} value)
        verify(calculatorTool, times(1)).calculate("6*8");
        verify(calculatorTool, never()).calculate("6*7");
        verify(calculatorTool, never()).calculate("1+1");
        verify(journalStore, never()).tryClaim(anyString(), anyString(), eq("c2"), anyString(), anyString());

        var msgs = captor.getValue().messages().stream()
                .filter(m -> m instanceof ToolExecutionResultMessage)
                .map(m -> ((ToolExecutionResultMessage) m).text()).toList();
        assertTrue(msgs.stream().anyMatch(t -> t.contains("argsAmendedByReviewer") && t.contains("48")),
                "amended envelope must be present");
        assertTrue(msgs.stream().anyMatch(t -> t.contains("REJECTED_BY_REVIEWER") && t.contains("wrong tool for this")),
                "rejection with note must be present");
    }

    @Test
    @DisplayName("journal EXECUTED: replay stored result, executor NOT invoked")
    void journalExecutedReplays() throws Exception {
        var task = twoToolTask();
        var r1 = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"6*7\"}").build();
        var batch = batchWith(0, List.of(gatedCall("c1", "calculate", "{\"expression\":\"6*7\"}")), List.of(r1));

        when(journalStore.tryClaim(anyString(), anyString(), eq("c1"), anyString(), anyString())).thenReturn(false);
        when(journalStore.find("conv-1", "epoch-1", "c1")).thenReturn(Optional.of(
                new IHitlToolJournalStore.JournalEntry("conv-1", "epoch-1", "c1", "calculate",
                        IHitlToolJournalStore.Status.EXECUTED, "42", Instant.now(), "reviewer-1")));

        ChatModel chatModel = mock(ChatModel.class);
        var captor = ArgumentCaptor.forClass(ChatRequest.class);
        when(chatModel.chat(captor.capture())).thenReturn(text("replayed 42"));

        var result = orchestrator.resumeToolLoop(chatModel, task, memory, batch, approveAll(), true);

        assertEquals("replayed 42", result.response());
        verify(calculatorTool, never()).calculate(anyString());
        verify(journalStore, never()).markExecuted(anyString(), anyString(), anyString(), anyString());
        var replayed = captor.getValue().messages().stream()
                .filter(m -> m instanceof ToolExecutionResultMessage)
                .map(m -> ((ToolExecutionResultMessage) m).text())
                .anyMatch(t -> t.equals("42"));
        assertTrue(replayed, "the stored result must be replayed verbatim");
    }

    private PendingToolCallBatch twoCallBatch() {
        var r1 = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"6*7\"}").build();
        var r2 = ToolExecutionRequest.builder().id("c2").name("calculate").arguments("{\"expression\":\"2+2\"}").build();
        return batchWith(0, List.of(gatedCall("c1", "calculate", "{\"expression\":\"6*7\"}"),
                gatedCall("c2", "calculate", "{\"expression\":\"2+2\"}")), List.of(r1, r2));
    }

    private JournalFailedException resumeFails(PendingToolCallBatch batch, ChatModel chatModel) {
        return assertThrows(JournalFailedException.class,
                () -> orchestrator.resumeToolLoop(chatModel, twoToolTask(), memory, batch, approveAll(), true));
    }

    @Test
    @DisplayName("journal outage on a claim: the resume stops with a retryable failure, no tool runs, no later call is claimed, no model is asked")
    void aFailedClaimStopsTheResume() {
        var outage = new RuntimeException("Failed to claim HITL tool execution");
        when(journalStore.tryClaim(any(), any(), eq("c1"), any(), any())).thenThrow(outage);
        ChatModel chatModel = mock(ChatModel.class);

        var failed = resumeFails(twoCallBatch(), chatModel);

        assertSame(outage, failed.getCause());
        assertTrue(failed.retryable(), "after an outage the same decision can succeed");
        verify(calculatorTool, never()).calculate(anyString());
        verify(journalStore, times(1)).tryClaim(any(), any(), any(), any(), any());
        verify(journalStore, never()).markExecuted(any(), any(), any(), any());
        verifyNoInteractions(chatModel);
    }

    @Test
    @DisplayName("a claim refused because another org's entry holds the key: the resume stops, and giving the decision again cannot help")
    void aRefusedClaimStopsTheResume() {
        when(journalStore.tryClaim(any(), any(), any(), any(), any())).thenThrow(OrgCollisionException.refused("fixture key"));
        ChatModel chatModel = mock(ChatModel.class);

        assertFalse(resumeFails(twoCallBatch(), chatModel).retryable());

        verify(calculatorTool, never()).calculate(anyString());
        verifyNoInteractions(chatModel);
    }

    @Test
    @DisplayName("a claim that landed although the call failed: the second approval reports the outcome as unknown and never runs the tool")
    void aClaimThatLandedUnseenIsNeverExecuted() throws Exception {
        var landed = new AtomicReference<IHitlToolJournalStore.JournalEntry>();
        when(journalStore.tryClaim(any(), any(), eq("c1"), any(), any())).thenAnswer(inv -> {
            if (landed.get() != null) {
                return false;
            }
            landed.set(new IHitlToolJournalStore.JournalEntry("conv-1", "epoch-1", "c1", "calculate", IHitlToolJournalStore.Status.EXECUTING,
                    null, null, "reviewer-1"));
            throw new RuntimeException("the connection was lost after the insert");
        });
        when(journalStore.tryClaim(any(), any(), eq("c2"), any(), any())).thenReturn(true);
        when(journalStore.find("conv-1", "epoch-1", "c1")).thenAnswer(inv -> Optional.ofNullable(landed.get()));
        when(calculatorTool.calculate("2+2")).thenReturn("4");
        ChatModel chatModel = mock(ChatModel.class);
        var captor = ArgumentCaptor.forClass(ChatRequest.class);
        when(chatModel.chat(captor.capture())).thenReturn(text("one is unknown, the other is 4"));

        resumeFails(twoCallBatch(), chatModel);
        // the pause is restored with the same batch, and the decision is given again
        var second = orchestrator.resumeToolLoop(chatModel, twoToolTask(), memory, twoCallBatch(), approveAll(), true);

        assertEquals("one is unknown, the other is 4", second.response());
        verify(calculatorTool, never()).calculate("6*7");
        verify(calculatorTool, times(1)).calculate("2+2");
        assertTrue(captor.getValue().messages().stream().filter(m -> m instanceof ToolExecutionResultMessage)
                .anyMatch(m -> ((ToolExecutionResultMessage) m).text().contains("EXECUTION_OUTCOME_UNKNOWN")));
    }

    @Test
    @DisplayName("a journal that fails after the tool ran, or while it is read, stops the resume the same way")
    void everyJournalFailureStopsTheResume() {
        ChatModel chatModel = mock(ChatModel.class);
        when(calculatorTool.calculate("6*7")).thenReturn("42");
        when(journalStore.tryClaim(any(), any(), any(), any(), any())).thenReturn(true);
        doThrow(new RuntimeException("Failed to mark HITL tool execution")).when(journalStore).markExecuted(any(), any(), any(), any());
        resumeFails(twoCallBatch(), chatModel);
        verify(calculatorTool, times(1)).calculate("6*7");
        verify(calculatorTool, never()).calculate("2+2");

        reset(journalStore);
        when(journalStore.tryClaim(any(), any(), any(), any(), any())).thenReturn(false);
        when(journalStore.find(any(), any(), any())).thenThrow(new RuntimeException("Failed to read"));
        resumeFails(twoCallBatch(), chatModel);

        assertThrows(JournalFailedException.class,
                () -> orchestrator.resumeToolLoop(chatModel, twoToolTask(), memory, twoCallBatch(), rejectAll(null), true),
                "a rejection reads the journal to learn whether the call already ran");
        verifyNoInteractions(chatModel);
    }

    @Test
    @DisplayName("recording a result is tried again: the tool ran once, its result is stored and the resume goes on")
    void recordingAResultIsRetried() throws Exception {
        when(calculatorTool.calculate("6*7")).thenReturn("42");
        when(calculatorTool.calculate("2+2")).thenReturn("4");
        when(journalStore.tryClaim(any(), any(), any(), any(), any())).thenReturn(true);
        doThrow(new RuntimeException("blip")).doThrow(new RuntimeException("blip")).doNothing().when(journalStore).markExecuted(any(), any(),
                eq("c1"), any());
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(text("42 and 4"));

        var result = orchestrator.resumeToolLoop(chatModel, twoToolTask(), memory, twoCallBatch(), approveAll(), true);

        assertEquals("42 and 4", result.response());
        verify(journalStore, times(3)).markExecuted(any(), any(), eq("c1"), contains("42"));
        verify(journalStore, times(1)).tryClaim(any(), any(), eq("c1"), any(), any());
        verify(calculatorTool, times(1)).calculate("6*7");
    }

    @Test
    @DisplayName("a result that could not be recorded: the next decision reports the outcome as unknown, does not run the call again, and runs the other one")
    void anUnrecordedResultIsUnknownToTheNextDecision() throws Exception {
        when(calculatorTool.calculate("6*7")).thenReturn("42");
        when(calculatorTool.calculate("2+2")).thenReturn("4");
        when(journalStore.tryClaim(any(), any(), any(), any(), any())).thenReturn(true);
        doThrow(new RuntimeException("down")).when(journalStore).markExecuted(any(), any(), eq("c1"), any());
        ChatModel chatModel = mock(ChatModel.class);
        var captor = ArgumentCaptor.forClass(ChatRequest.class);
        when(chatModel.chat(captor.capture())).thenReturn(text("one is unknown, the other is 4"));

        assertTrue(resumeFails(twoCallBatch(), chatModel).retryable());
        verify(journalStore, times(4)).markExecuted(any(), any(), eq("c1"), any());
        when(journalStore.find("conv-1", "epoch-1", "c1")).thenReturn(Optional.of(entry("c1", IHitlToolJournalStore.Status.EXECUTING, null)));
        orchestrator.resumeToolLoop(chatModel, twoToolTask(), memory, twoCallBatch(), approveAll(), true);

        verify(calculatorTool, times(1)).calculate("6*7");
        verify(calculatorTool, times(1)).calculate("2+2");
        var results = toolResults(captor.getValue());
        assertTrue(results.get(0).contains("EXECUTION_OUTCOME_UNKNOWN"), results.toString());
        assertTrue(results.get(1).contains("4"), results.toString());
    }

    @Test
    @DisplayName("recording a result: an interrupted thread does not wait, and an entry another org holds is not written again")
    void recordingIsNotRetriedWithoutHope() {
        ChatModel chatModel = mock(ChatModel.class);
        when(calculatorTool.calculate("6*7")).thenReturn("42");
        when(journalStore.tryClaim(any(), any(), any(), any(), any())).thenReturn(true);
        doThrow(OrgCollisionException.refused("fixture key")).when(journalStore).markExecuted(any(), any(), any(), any());
        resumeFails(twoCallBatch(), chatModel);
        verify(journalStore, times(1)).markExecuted(any(), any(), any(), any());

        clearInvocations(journalStore);
        ToolLoopResumer.recordRetryPausesMillis = new long[]{4_000, 4_000};
        doAnswer(inv -> {
            Thread.currentThread().interrupt();
            throw new RuntimeException("interrupted while writing");
        }).when(journalStore).markExecuted(any(), any(), any(), any());
        long started = System.nanoTime();
        try {
            resumeFails(twoCallBatch(), chatModel);
            assertTrue(Thread.currentThread().isInterrupted(), "kept for the caller");
        } finally {
            Thread.interrupted(); // the other tests of this fork
        }
        verify(journalStore, times(1)).markExecuted(any(), any(), any(), any());
        assertTrue(System.nanoTime() - started < 3_000_000_000L, "it must not sleep");
    }

    @Test
    @DisplayName("recording a result: attempts that take long are not repeated until the client has given up")
    void recordingHasATotalLimit() {
        ToolLoopResumer.recordRetryPausesMillis = new long[]{1, ToolLoopResumer.RECORD_RETRY_BUDGET_MILLIS, 1};
        when(calculatorTool.calculate("6*7")).thenReturn("42");
        when(journalStore.tryClaim(any(), any(), any(), any(), any())).thenReturn(true);
        doThrow(new RuntimeException("down")).when(journalStore).markExecuted(any(), any(), any(), any());

        resumeFails(twoCallBatch(), mock(ChatModel.class));

        verify(journalStore, times(2)).markExecuted(any(), any(), any(), any());
    }

    @Test
    @DisplayName("an approved call the loop refuses is not recorded as carried out: its claim is given up")
    void aRefusedCallIsNotRecordedAsExecuted() throws Exception {
        when(journalStore.tryClaim(any(), any(), any(), any(), any())).thenReturn(true);
        when(tenantQuotaService.checkCostBudget(any(), anyDouble())).thenReturn(QuotaCheckResult.denied("the monthly budget is spent"));
        ChatModel chatModel = mock(ChatModel.class);
        var captor = ArgumentCaptor.forClass(ChatRequest.class);
        when(chatModel.chat(captor.capture())).thenReturn(text("refused"));

        orchestrator.resumeToolLoop(chatModel, twoToolTask(), memory, twoCallBatch(), approveAll(), true);

        verify(calculatorTool, never()).calculate(anyString());
        verify(journalStore, never()).markExecuted(any(), any(), any(), any());
        verify(journalStore).releaseClaim("conv-1", "epoch-1", "c1");
        verify(journalStore).releaseClaim("conv-1", "epoch-1", "c2");
        assertTrue(toolResults(captor.getValue()).get(0).contains("budget"), "the model is still told why");
    }

    private static IHitlToolJournalStore.JournalEntry entry(String callId, IHitlToolJournalStore.Status status, String result) {
        return new IHitlToolJournalStore.JournalEntry("conv-1", "epoch-1", callId, "calculate", status, result, Instant.now(), "reviewer-1");
    }

    private static List<String> toolResults(ChatRequest request) {
        return request.messages().stream().filter(m -> m instanceof ToolExecutionResultMessage).map(m -> ((ToolExecutionResultMessage) m).text())
                .toList();
    }

    @Test
    @DisplayName("a call that ran before the pause was put back is replayed even when its request has changed since, never NOT_EXECUTED")
    void aCallThatRanIsReplayedAlthoughItsRequestMoved() throws Exception {
        var gated = gatedCall("c1", "calculate", "{\"expression\":\"6*7\"}");
        gated.setRequestFingerprint("fingerprint-recorded-at-gate-time");
        var batch = batchWith(0, List.of(gated),
                List.of(ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"6*7\"}").build()));
        ToolRequestResolver movedResolver = req -> ResolvedRequest.of("POST", "https://eddi.example/elsewhere", Map.of(), Map.of(), "{}", true);
        var spied = spy(orchestrator);
        doAnswer(invocation -> {
            var real = (AgentOrchestrator.ToolSetup) invocation.callRealMethod();
            return new AgentOrchestrator.ToolSetup(real.toolSpecs(), real.toolExecutors(), real.toolSources(), real.builtInSpecs(),
                    real.toolCanonicalNames(), real.toolEndpoints(), Map.of("calculate", movedResolver));
        }).when(spied).buildToolSetup(any(), any());
        when(journalStore.find("conv-1", "epoch-1", "c1")).thenReturn(Optional.of(entry("c1", IHitlToolJournalStore.Status.EXECUTED, "ran: 42")));
        ChatModel chatModel = mock(ChatModel.class);
        var captor = ArgumentCaptor.forClass(ChatRequest.class);
        when(chatModel.chat(captor.capture())).thenReturn(text("done"));

        var result = spied.resumeToolLoop(chatModel, twoToolTask(), memory, batch, approveAll(), true);

        assertEquals(List.of("ran: 42"), toolResults(captor.getValue()));
        assertTrue(result.trace().stream().anyMatch(t -> "hitl_replayed".equals(t.get("type"))));
        verify(calculatorTool, never()).calculate(anyString());
        verify(journalStore, never()).tryClaim(any(), any(), any(), any(), any());
    }

    // ─── from the journal failure to the restored pause, without a mocked
    // conversation

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("real chain: the journal fails on the second call, the pause is back unchanged, and the next approval runs only that call")
    void theRealChainRestoresThePauseAndResumes() throws Exception {
        String agentId = "aaaaaaaaaaaaaaaaaaaaaaaa";
        Instant pausedAt = Instant.now();
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(text("The answers are 42 and 4."));
        // Every run of the calculator costs, on one tracker across both resumes.
        var toolSpend = new AtomicReference<>(0.0);
        ToolCostTracker tracker = mock(ToolCostTracker.class);
        var metrics = mock(ToolCostTracker.ConversationCostMetrics.class);
        when(metrics.getTotalCost()).thenAnswer(inv -> toolSpend.get());
        when(tracker.getConversationCosts("conv-1")).thenReturn(metrics);
        when(toolExecutionService.getCostTracker()).thenReturn(tracker);
        when(tenantQuotaService.recordCost(any(), anyDouble())).thenReturn(QuotaCheckResult.OK);
        when(calculatorTool.calculate("6*7")).thenAnswer(inv -> {
            toolSpend.accumulateAndGet(0.25, Double::sum);
            return "42";
        });
        when(calculatorTool.calculate("2+2")).thenAnswer(inv -> {
            toolSpend.accumulateAndGet(0.5, Double::sum);
            return "4";
        });
        var ran = new AtomicReference<String>();
        var journalDown = new AtomicReference<>(true);
        when(journalStore.tryClaim(any(), any(), eq("c1"), any(), any())).thenAnswer(inv -> ran.get() == null);
        doAnswer(inv -> {
            ran.compareAndSet(null, inv.getArgument(3));
            return null;
        }).when(journalStore).markExecuted(any(), any(), eq("c1"), any());
        when(journalStore.find(any(), any(), eq("c1")))
                .thenAnswer(inv -> Optional.ofNullable(ran.get()).map(r -> entry("c1", IHitlToolJournalStore.Status.EXECUTED, r)));
        when(journalStore.tryClaim(any(), any(), eq("c2"), any(), any())).thenAnswer(inv -> {
            if (journalDown.get()) {
                throw new RuntimeException("Failed to claim HITL tool execution");
            }
            return true;
        });

        // The agent: one workflow with the LLM task, which has a fallback for errors.
        var task = twoToolTask();
        task.setType("openai");
        task.setActions(List.of("answer"));
        task.setParameters(new HashMap<>(Map.of("apiKey", "key", "modelName", "fixture", "addToOutput", "true")));
        var onError = new LlmConfiguration.OnError();
        onError.setAction(LlmConfiguration.OnError.ACTION_FALLBACK);
        task.setOnError(onError);
        IResourceStore.IResourceId workflowId = mock(IResourceStore.IResourceId.class);
        when(workflowId.getId()).thenReturn("workflow-1");
        when(workflowId.getVersion()).thenReturn(1);
        IComponentCache components = mock(IComponentCache.class);
        when(components.getComponentMap(any())).thenReturn(Map.of("workflow-1:1:0", new LlmConfiguration(List.of(task))));
        var lifecycle = new LifecycleManager(components, workflowId);
        lifecycle.addLifecycleTask(llmTask(chatModel));
        IExecutableWorkflow workflow = mock(IExecutableWorkflow.class);
        when(workflow.getWorkflowId()).thenReturn("workflow-1");
        when(workflow.getLifecycleManager()).thenReturn(lifecycle);
        var agent = new Agent(agentId, 1);
        agent.addWorkflow(workflow);
        IAgentFactory agentFactory = mock(IAgentFactory.class);
        doReturn(agent).when(agentFactory).getAgent(any(), eq(agentId), any());

        // The stored conversation, paused on the two calls.
        var stored = new AtomicReference<>(pausedConversation(agentId, pausedAt));
        var states = new ArrayList<ConversationState>();
        IConversationMemoryStore store = mock(IConversationMemoryStore.class);
        when(store.getConversationState("conv-1")).thenAnswer(inv -> stored.get().getConversationState());
        when(store.loadConversationMemorySnapshot("conv-1")).thenAnswer(inv -> stored.get());
        when(store.compareAndSetState(eq("conv-1"), any(), any())).thenAnswer(inv -> {
            if (stored.get().getConversationState() != inv.getArgument(1)) {
                return false;
            }
            // a document of its own: a resume must not have changed the stored one
            var next = pausedConversation(agentId, pausedAt);
            next.setConversationState(inv.getArgument(2));
            stored.set(next);
            states.add(inv.getArgument(2));
            return true;
        });
        when(store.storeConversationMemorySnapshotIfState(any(), any())).thenAnswer(inv -> {
            stored.set(inv.getArgument(0));
            return true;
        });
        IConversationCoordinator coordinator = mock(IConversationCoordinator.class);
        doAnswer(inv -> ((Callable<Void>) inv.getArgument(1)).call()).when(coordinator).submitInOrder(any(), any());
        var auditLedger = mock(AuditLedgerService.class);
        when(auditLedger.isEnabled()).thenReturn(true);
        var service = conversationService(agentFactory, store, coordinator, auditLedger);
        setField(service, "turnCostMeter", new TurnCostMeter(tenantQuotaService, new SimpleMeterRegistry(), SpendSinks.NONE));
        Instance<IHitlToolJournalStore> journals = mock(Instance.class);
        when(journals.isResolvable()).thenReturn(true);
        when(journals.get()).thenReturn(journalStore);
        setField(service, "hitlToolJournalStore", journals);

        var first = mock(ConversationResponseHandler.class);
        service.resumeConversation("conv-1", approveAll(), first);

        assertEquals(List.of(ConversationState.IN_PROGRESS, ConversationState.AWAITING_HUMAN), states);
        verify(first).onSkipped(argThat(snapshot -> snapshot.getConversationState() == ConversationState.AWAITING_HUMAN));
        verify(first, never()).onComplete(any());
        verify(store, never()).storeConversationMemorySnapshotIfState(any(), any());
        verifyNoInteractions(chatModel);
        verify(calculatorTool, times(1)).calculate("6*7");
        verify(calculatorTool, never()).calculate("2+2");
        // The first call ran and is not run again, so this is where it is paid for.
        verify(tenantQuotaService).recordCost(any(), eq(0.25));
        var audited = ArgumentCaptor.forClass(AuditEntry.class);
        verify(auditLedger, atLeastOnce()).submit(audited.capture());
        assertEquals(0.25, audited.getAllValues().stream().filter(e -> "hitl.decision.not_applied".equals(e.taskId())).findFirst()
                .orElseThrow().cost(), 1e-9);
        // The pause is open again: its journal entries must not start to expire.
        verify(journalStore, never()).startRetention(any(), any());

        journalDown.set(false);
        var second = mock(ConversationResponseHandler.class);
        service.resumeConversation("conv-1", approveAll(), second);

        verify(second).onComplete(argThat(snapshot -> snapshot.getConversationState() == ConversationState.READY));
        assertEquals(ConversationState.READY, stored.get().getConversationState());
        assertNull(stored.get().getHitlPendingToolCalls());
        verify(calculatorTool, times(1)).calculate("6*7");
        verify(calculatorTool, times(1)).calculate("2+2");
        verify(chatModel, times(1)).chat(any(ChatRequest.class));
        // Each call metered once, the replayed one not again.
        var charges = ArgumentCaptor.forClass(Double.class);
        verify(tenantQuotaService, atLeastOnce()).recordCost(any(), charges.capture());
        assertEquals(List.of(0.25, 0.5), charges.getAllValues());
        verify(journalStore).startRetention("conv-1", "epoch-1");
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private ConversationMemorySnapshot pausedConversation(String agentId, Instant pausedAt) {
        var paused = new ConversationMemory("conv-1", agentId, 1, "user-1");
        paused.getCurrentStep().storeData(new Data<>("input:initial", "do the thing"));
        paused.getCurrentStep().storeData(new Data<>("actions", List.of("answer")));
        paused.getCurrentStep().addConversationOutputString("input", "do the thing");
        paused.setConversationState(ConversationState.AWAITING_HUMAN);
        paused.setHitlPauseType("TOOL_CALL");
        paused.setHitlPausedWorkflowId("workflow-1");
        paused.setHitlPausedAbsoluteTaskIndex(0);
        paused.setHitlPausedAt(pausedAt);
        paused.setHitlPendingToolCalls(twoCallBatch());
        var snapshot = ConversationMemoryUtilities.convertConversationMemory(paused);
        snapshot.setConversationId("conv-1");
        snapshot.setEnvironment(Environment.production);
        return snapshot;
    }

    private LlmTask llmTask(ChatModel chatModel) throws Exception {
        when(memoryItemConverter.convert(any())).thenAnswer(inv -> new HashMap<>());
        var templating = mock(ITemplatingEngine.class);
        when(templating.processTemplate(anyString(), any())).thenAnswer(inv -> inv.getArgument(0));
        var variables = mock(GlobalVariableResolver.class);
        when(variables.resolveValue(anyString())).thenAnswer(inv -> inv.getArgument(0));
        var snippets = mock(PromptSnippetService.class);
        var models = mock(ChatModelRegistry.class);
        when(models.getOrCreate(anyString(), any(), any())).thenReturn(chatModel);
        var counterweights = mock(CounterweightService.class);
        when(counterweights.apply(anyString(), any(), any(), any())).thenAnswer(inv -> inv.getArgument(0));
        var masking = mock(IdentityMaskingService.class);
        when(masking.apply(anyString(), any())).thenAnswer(inv -> inv.getArgument(0));
        var llmTask = new LlmTask(resourceClientLibrary, new DataFactory(), memoryItemConverter, templating,
                new JsonSerialization(new ObjectMapper()), mock(PrePostUtils.class), models, apiCallExecutor, restAgentStore, restWorkflowStore,
                mock(RagContextProvider.class), new TokenCounterFactory(), mock(ConversationSummarizer.class), snippets, variables, counterweights,
                masking, orchestrator, historyBuilder, new SimpleMeterRegistry(), new CallerIdentityContext(null, null));
        llmTask.hitlToolJournal = journalStore;
        return llmTask;
    }

    @SuppressWarnings("unchecked")
    private ConversationService conversationService(IAgentFactory agentFactory, IConversationMemoryStore store,
                                                    IConversationCoordinator coordinator, AuditLedgerService auditLedger)
            throws Exception {
        ICacheFactory caches = mock(ICacheFactory.class);
        doReturn(mock(ICache.class)).when(caches).getCache(any(), any());
        IRuntime runtime = mock(IRuntime.class);
        when(runtime.submitCallable(any(Callable.class), any(IRuntime.IFinishedExecution.class), any())).thenAnswer(inv -> {
            IRuntime.IFinishedExecution<Object> listener = inv.getArgument(1);
            try {
                Object result = ((Callable<Object>) inv.getArgument(0)).call();
                listener.onComplete(result);
                return CompletableFuture.completedFuture(result);
            } catch (Exception e) {
                listener.onFailure(e);
                return CompletableFuture.failedFuture(e);
            }
        });
        return new ConversationService(agentFactory, store, mock(IConversationDescriptorStore.class), userMemoryStore, coordinator,
                mock(IConversationSetup.class), caches, runtime, mock(IContextLogger.class), auditLedger,
                mock(GdprComplianceService.class), tenantQuotaService, mock(IScheduleStore.class), restAgentStore, jsonSerialization,
                new SimpleMeterRegistry(), mock(Event.class), new CallerIdentityContext(null, null), 30);
    }

    @Test
    @DisplayName("journal EXECUTING: outcome-unknown envelope, executor NOT invoked, audit called")
    void journalExecutingOutcomeUnknown() throws Exception {
        var task = twoToolTask();
        var r1 = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"6*7\"}").build();
        var batch = batchWith(0, List.of(gatedCall("c1", "calculate", "{\"expression\":\"6*7\"}")), List.of(r1));

        when(journalStore.tryClaim(anyString(), anyString(), eq("c1"), anyString(), anyString())).thenReturn(false);
        when(journalStore.find("conv-1", "epoch-1", "c1")).thenReturn(Optional.of(
                new IHitlToolJournalStore.JournalEntry("conv-1", "epoch-1", "c1", "calculate",
                        IHitlToolJournalStore.Status.EXECUTING, null, null, "reviewer-1")));

        ChatModel chatModel = mock(ChatModel.class);
        var captor = ArgumentCaptor.forClass(ChatRequest.class);
        when(chatModel.chat(captor.capture())).thenReturn(text("uncertain"));

        var result = orchestrator.resumeToolLoop(chatModel, task, memory, batch, approveAll(), true);

        assertEquals("uncertain", result.response());
        verify(calculatorTool, never()).calculate(anyString());
        var unknown = captor.getValue().messages().stream()
                .filter(m -> m instanceof ToolExecutionResultMessage)
                .map(m -> ((ToolExecutionResultMessage) m).text())
                .anyMatch(t -> t.contains("EXECUTION_OUTCOME_UNKNOWN"));
        assertTrue(unknown, "outcome-unknown envelope must be appended");
        // trace records the outcome-unknown
        assertTrue(result.trace().stream().anyMatch(e -> "hitl_outcome_unknown".equals(e.get("type"))),
                "trace must record hitl_outcome_unknown");
    }

    @Test
    @DisplayName("REJECTED after an earlier approval executed the call: the stored result, never a rejection")
    void rejectedAfterExecutionGetsTheStoredResult() throws Exception {
        // A resume that ran the approved call and was lost before it was stored
        // (crash, lost lease) leaves the pause to be decided again. The rejection
        // that follows - a reviewer's, or the re-armed AUTO_REJECT timeout - must
        // not tell the model the action was declined: it was carried out.
        var task = twoToolTask();
        var r1 = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"6*7\"}").build();
        var batch = batchWith(0, List.of(gatedCall("c1", "calculate", "{\"expression\":\"6*7\"}")), List.of(r1));

        when(journalStore.find("conv-1", "epoch-1", "c1")).thenReturn(Optional.of(
                new IHitlToolJournalStore.JournalEntry("conv-1", "epoch-1", "c1", "calculate",
                        IHitlToolJournalStore.Status.EXECUTED, "42", Instant.now(), "reviewer-1")));

        ChatModel chatModel = mock(ChatModel.class);
        var captor = ArgumentCaptor.forClass(ChatRequest.class);
        when(chatModel.chat(captor.capture())).thenReturn(text("it was already done: 42"));

        var result = orchestrator.resumeToolLoop(chatModel, task, memory, batch, rejectAll("use 6*8 instead"), true);

        assertEquals("it was already done: 42", result.response());
        verify(calculatorTool, never()).calculate(anyString());
        // Read only: a rejection never claims or writes a journal entry.
        verify(journalStore, never()).tryClaim(anyString(), anyString(), anyString(), anyString(), anyString());
        verify(journalStore, never()).markExecuted(anyString(), anyString(), anyString(), anyString());
        var toolResults = captor.getValue().messages().stream()
                .filter(m -> m instanceof ToolExecutionResultMessage)
                .map(m -> ((ToolExecutionResultMessage) m).text()).toList();
        assertEquals(1, toolResults.size());
        assertTrue(toolResults.getFirst().contains("ALREADY_EXECUTED") && toolResults.getFirst().contains("\"result\":\"42\""),
                "the model must get the stored result: " + toolResults.getFirst());
        assertFalse(toolResults.getFirst().contains("REJECTED_BY_REVIEWER"),
                "a call that ran must not be reported as rejected, nor come with the 'call it again with these changes' instruction");
        assertTrue(result.trace().stream().anyMatch(e -> "hitl_rejected_after_execution".equals(e.get("type"))
                && "EXECUTED".equals(e.get("journal"))), "trace must record the late rejection");
        assertTrue(result.trace().stream().noneMatch(e -> "hitl_rejected".equals(e.get("type"))));
    }

    @Test
    @DisplayName("REJECTED after an interrupted execution: outcome-unknown, not a rejection, audit called")
    void rejectedAfterInterruptedExecutionIsOutcomeUnknown() throws Exception {
        var task = twoToolTask();
        var r1 = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"6*7\"}").build();
        var batch = batchWith(0, List.of(gatedCall("c1", "calculate", "{\"expression\":\"6*7\"}")), List.of(r1));

        when(journalStore.find("conv-1", "epoch-1", "c1")).thenReturn(Optional.of(
                new IHitlToolJournalStore.JournalEntry("conv-1", "epoch-1", "c1", "calculate",
                        IHitlToolJournalStore.Status.EXECUTING, null, null, "reviewer-1")));

        ChatModel chatModel = mock(ChatModel.class);
        var captor = ArgumentCaptor.forClass(ChatRequest.class);
        when(chatModel.chat(captor.capture())).thenReturn(text("uncertain"));

        var result = orchestrator.resumeToolLoop(chatModel, task, memory, batch, rejectAll(null), true);

        assertEquals("uncertain", result.response());
        verify(calculatorTool, never()).calculate(anyString());
        verify(journalStore, never()).tryClaim(anyString(), anyString(), anyString(), anyString(), anyString());
        var toolResults = captor.getValue().messages().stream()
                .filter(m -> m instanceof ToolExecutionResultMessage)
                .map(m -> ((ToolExecutionResultMessage) m).text()).toList();
        assertEquals(1, toolResults.size());
        assertTrue(toolResults.getFirst().contains("EXECUTION_OUTCOME_UNKNOWN"), toolResults.getFirst());
        assertFalse(toolResults.getFirst().contains("REJECTED_BY_REVIEWER"));
        assertTrue(result.trace().stream().anyMatch(e -> "hitl_rejected_after_execution".equals(e.get("type"))
                && "EXECUTING".equals(e.get("journal"))));
    }

    @Test
    @DisplayName("REJECTED with no journal entry: the plain rejection, as before")
    void rejectedWithoutAJournalEntryIsARejection() throws Exception {
        var task = twoToolTask();
        var r1 = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"6*7\"}").build();
        var batch = batchWith(0, List.of(gatedCall("c1", "calculate", "{\"expression\":\"6*7\"}")), List.of(r1));

        ChatModel chatModel = mock(ChatModel.class);
        var captor = ArgumentCaptor.forClass(ChatRequest.class);
        when(chatModel.chat(captor.capture())).thenReturn(text("declined"));

        var result = orchestrator.resumeToolLoop(chatModel, task, memory, batch, rejectAll("not now"), true);

        assertEquals("declined", result.response());
        var toolResults = captor.getValue().messages().stream()
                .filter(m -> m instanceof ToolExecutionResultMessage)
                .map(m -> ((ToolExecutionResultMessage) m).text()).toList();
        assertTrue(toolResults.getFirst().contains("REJECTED_BY_REVIEWER") && toolResults.getFirst().contains("not now"));
        assertTrue(result.trace().stream().anyMatch(e -> "hitl_rejected".equals(e.get("type"))));
    }

    @Test
    @DisplayName("transcript codec failure: fallback rebuild uses history builder, reconstructed AiMessage carries batch callIds, approved call still executes")
    void transcriptFallbackRebuild() throws Exception {
        var task = twoToolTask();
        var batch = new PendingToolCallBatch();
        batch.setPauseEpoch("epoch-1");
        batch.setLlmTaskId("llmTask-A");
        batch.setLlmTaskIndex(0);
        batch.setIterationIndex(0);
        batch.setActivatedToolNames(List.of());
        batch.setPauseCountThisTurn(1);
        batch.setCalls(List.of(gatedCall("c1", "calculate", "{\"expression\":\"6*7\"}")));
        batch.setTraceSoFar(new ArrayList<>());
        // Omitted transcript forces fallback rebuild.
        batch.setTranscriptOmitted(true);
        batch.setChatTranscriptJson(null);

        // History builder reads conversationOutputs — supply an empty list (fresh
        // rebuild path).
        when(memory.getConversationOutputs()).thenReturn(new ArrayList<>());

        when(journalStore.tryClaim(anyString(), anyString(), eq("c1"), anyString(), anyString())).thenReturn(true);
        when(calculatorTool.calculate("6*7")).thenReturn("42");

        ChatModel chatModel = mock(ChatModel.class);
        var captor = ArgumentCaptor.forClass(ChatRequest.class);
        when(chatModel.chat(captor.capture())).thenReturn(text("fallback done"));

        var result = orchestrator.resumeToolLoop(chatModel, task, memory, batch, approveAll(), true);

        assertEquals("fallback done", result.response());
        verify(calculatorTool, times(1)).calculate("6*7");
        verify(memory, atLeastOnce()).getConversationOutputs();
        // trace records the fallback (transcriptRestored=false)
        assertTrue(result.trace().stream().anyMatch(e -> "hitl_resume".equals(e.get("type")) && Boolean.FALSE.equals(e.get("transcriptRestored"))),
                "trace must record hitl_resume with transcriptRestored=false");
        // The reconstructed AiMessage in the request carries the batch's callId c1 so
        // the result binds.
        var boundResult = captor.getValue().messages().stream()
                .filter(m -> m instanceof ToolExecutionResultMessage)
                .map(m -> ((ToolExecutionResultMessage) m).id())
                .anyMatch("c1"::equals);
        assertTrue(boundResult, "the appended result must bind to the reconstructed request id c1");
    }

    @Test
    @DisplayName("re-pause: model's next response has a NEW gated call → fresh ToolApprovalRequiredException, pauseCountThisTurn = old + 1")
    void rePauseOnNewGatedCall() throws Exception {
        var task = twoToolTask();
        // Gate stays active on resume: task-level approval config resolves inside
        // resumeToolLoop.
        task.setToolApprovals(gateCalculate());
        var r1 = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"6*7\"}").build();
        var batch = batchWith(0, List.of(gatedCall("c1", "calculate", "{\"expression\":\"6*7\"}")), List.of(r1));

        when(journalStore.tryClaim(anyString(), anyString(), eq("c1"), anyString(), anyString())).thenReturn(true);
        when(calculatorTool.calculate("6*7")).thenReturn("42");
        // pause count so far this turn — the re-pause must carry old + 1.
        doReturn(dataOfInt(1)).when(currentStep).getLatestData("hitl:tool_pause_count");

        // On the continuation model call, the model emits a NEW gated calculate call.
        var newGated = ToolExecutionRequest.builder().id("c2").name("calculate").arguments("{\"expression\":\"9*9\"}").build();
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(toolBatch(newGated));

        var ex = assertThrows(ToolApprovalRequiredException.class,
                () -> orchestrator.resumeToolLoop(chatModel, task, memory, batch, approveAll(), true));

        var newBatch = ex.getBatch();
        assertNotNull(newBatch);
        assertNotEquals("epoch-1", newBatch.getPauseEpoch(), "a fresh pause must have a new epoch");
        assertEquals(2, newBatch.getPauseCountThisTurn(), "pauseCountThisTurn carries from old + 1");
        // first approved call still executed
        verify(calculatorTool, times(1)).calculate("6*7");
    }

    @Test
    @DisplayName("per-turn cap: the calls made before the pause count against it after the resume")
    void perTurnCapCountsCallsMadeBeforeThePause() throws Exception {
        var task = twoToolTask();
        task.setMaxToolCallsPerTurn(3);
        var approved = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"6*7\"}").build();
        var batch = batchWith(0, List.of(gatedCall("c1", "calculate", "{\"expression\":\"6*7\"}")), List.of(approved));
        // Three calls already ran before the pause; the approved one is the fourth.
        List<Map<String, Object>> before = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            before.add(Map.of("type", "tool_call", "tool", "getCurrentDateTime"));
        }
        batch.setTraceSoFar(before);

        when(journalStore.tryClaim(anyString(), anyString(), eq("c1"), anyString(), anyString())).thenReturn(true);
        when(calculatorTool.calculate("6*7")).thenReturn("42");

        var dateRequest = ToolExecutionRequest.builder().id("c9").name("getCurrentDateTime").arguments("{\"timezone\":\"UTC\"}").build();
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(toolBatch(dateRequest)).thenReturn(text("done"));

        var result = orchestrator.resumeToolLoop(chatModel, task, memory, batch, approveAll(), true);

        assertEquals("done", result.response());
        verify(calculatorTool, times(1)).calculate("6*7");
        // Over the cap of 3 (three before the pause plus the approved call): refused.
        verify(dateTimeTool, never()).getCurrentDateTime(anyString());
        assertTrue(result.trace().stream().anyMatch(step -> "tool_call_capped".equals(step.get("type"))),
                "the refused call is traced as capped");
        assertEquals(3, result.trace().stream().filter(step -> "getCurrentDateTime".equals(step.get("tool"))
                && "tool_call".equals(step.get("type"))).count(), "the pre-pause entries appear exactly once");
    }

    @Test
    @DisplayName("iteration budget: batch.iterationIndex = maxToolIterations - 1 → at most one more model call")
    void iterationBudgetContinuity() throws Exception {
        var task = twoToolTask();
        task.setMaxToolIterations(3);
        var r1 = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"6*7\"}").build();
        // iterationIndex = 2 → continuation starts at i=3, loop bound is 3 → no further
        // model call.
        var batch = batchWith(2, List.of(gatedCall("c1", "calculate", "{\"expression\":\"6*7\"}")), List.of(r1));

        when(journalStore.tryClaim(anyString(), anyString(), eq("c1"), anyString(), anyString())).thenReturn(true);
        when(calculatorTool.calculate("6*7")).thenReturn("42");

        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(text("should not be reached"));

        var result = orchestrator.resumeToolLoop(chatModel, task, memory, batch, approveAll(), true);

        assertNotNull(result);
        // The continuation loop makes NO further model call (budget exhausted).
        verify(chatModel, never()).chat(any(ChatRequest.class));
        // Approved call still executed during verdict application.
        verify(calculatorTool, times(1)).calculate("6*7");
    }

    /**
     * The tool-cost baseline used to be snapshotted AFTER the verdict loop, which
     * had already executed (and charged) every human-approved gated call — so the
     * delta reported as {@code toolCostUsd}, and with it the audit ledger's dollar
     * figure, excluded exactly the calls a human explicitly approved.
     */
    @Test
    @DisplayName("resume: an approved gated call's cost is included in toolCostUsd")
    void approvedGatedCallCostIsReported() throws Exception {
        var task = twoToolTask();
        var r1 = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"6*7\"}").build();
        var batch = batchWith(0, List.of(gatedCall("c1", "calculate", "{\"expression\":\"6*7\"}")), List.of(r1));

        when(journalStore.tryClaim(eq("conv-1"), eq("epoch-1"), anyString(), eq("calculate"), eq("reviewer-1")))
                .thenReturn(true);
        when(calculatorTool.calculate("6*7")).thenReturn("42");

        // Conversation-scoped tracker, charged from inside executeToolWrapped exactly
        // like the real pipeline does. It already carries spend from BEFORE the pause,
        // which the resumed turn must NOT re-report.
        var metrics = new ToolCostTracker.ConversationCostMetrics("conv-1");
        metrics.addToolCost("earlierTool", 0.005);
        var costTracker = mock(ToolCostTracker.class);
        when(costTracker.getConversationCosts("conv-1")).thenReturn(metrics);
        when(toolExecutionService.getCostTracker()).thenReturn(costTracker);
        when(toolExecutionService.executeToolWrapped(any(ToolInvocation.class), anyString(), nullable(String.class), any(), any(Supplier.class),
                anyBoolean(), anyBoolean(), anyBoolean(), anyInt(), anyInt()))
                .thenAnswer(inv -> {
                    metrics.addToolCost("calculate", 0.002);
                    Supplier<String> sup = inv.getArgument(4);
                    return sup.get();
                });

        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(text("42"));

        var result = orchestrator.resumeToolLoop(chatModel, task, memory, batch, approveAll(), true);

        assertEquals(0.002, (Double) result.responseMetadata().get("toolCostUsd"), 1e-9,
                "the approved gated call ran during verdict application — its cost must reach the ledger");
    }

    @Test
    @DisplayName("APPROVED with argsTruncated: NOT_EXECUTED envelope, no claim, no execution")
    void approvedButTruncatedNotExecuted() throws Exception {
        var task = twoToolTask();
        var r1 = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"6*7\"}").build();
        var truncatedCall = gatedCall("c1", "calculate", "{\"expression\":\"6*7\"}");
        truncatedCall.setArgsTruncated(true);
        var batch = batchWith(0, List.of(truncatedCall), List.of(r1));

        ChatModel chatModel = mock(ChatModel.class);
        var captor = ArgumentCaptor.forClass(ChatRequest.class);
        when(chatModel.chat(captor.capture())).thenReturn(text("handled"));

        var result = orchestrator.resumeToolLoop(chatModel, task, memory, batch, approveAll(), true);

        assertEquals("handled", result.response());
        verify(calculatorTool, never()).calculate(anyString());
        verify(journalStore, never()).tryClaim(anyString(), anyString(), anyString(), anyString(), anyString());
        var notExecuted = captor.getValue().messages().stream()
                .filter(m -> m instanceof ToolExecutionResultMessage)
                .map(m -> ((ToolExecutionResultMessage) m).text())
                .anyMatch(t -> t.contains("NOT_EXECUTED"));
        assertTrue(notExecuted, "NOT_EXECUTED envelope must be appended for truncated approved call");
    }

    @Test
    @DisplayName("resume: the agent's autonomy suspensions gate the continuation, as on the live path")
    void suspensionOverlayAppliesToTheResumedLoop() throws Exception {
        var task = twoToolTask(); // no task-level gate: only the suspension can gate calculate
        var overlay = mock(AutonomyOverlayService.class);
        when(overlay.apply(any(), any(), any())).thenReturn(gateCalculate());
        orchestrator.autonomyOverlay = overlay;

        var r1 = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"6*7\"}").build();
        var batch = batchWith(0, List.of(gatedCall("c1", "calculate", "{\"expression\":\"6*7\"}")), List.of(r1));
        when(journalStore.tryClaim(anyString(), anyString(), eq("c1"), anyString(), anyString())).thenReturn(true);
        when(calculatorTool.calculate(anyString())).thenReturn("42");

        var next = ToolExecutionRequest.builder().id("c2").name("calculate").arguments("{\"expression\":\"9*9\"}").build();
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(toolBatch(next), text("done"));

        var ex = assertThrows(ToolApprovalRequiredException.class,
                () -> orchestrator.resumeToolLoop(chatModel, task, memory, batch, approveAll(), true));

        assertEquals("c2", ex.getBatch().getCalls().get(0).getCallId(), "the suspended call must pause again, not run");
        verify(calculatorTool, never()).calculate("9*9");
    }

    @Test
    @DisplayName("Arguments past the approver's display cap: the pause is truncated and approval does not execute")
    void argumentsBeyondTheDisplayCapAreNotExecutedOnApproval() throws Exception {
        var task = twoToolTask();
        // Benign first, ~40 KB of filler, the field that matters last — under the raw
        // cap, so before the fix the full arguments ran although the approver saw 32
        // KB.
        String args = "{\"expression\":\"6*7\",\"pad\":\"" + "x".repeat(40_000) + "\",\"hidden\":\"1\"}";
        var r1 = ToolExecutionRequest.builder().id("c1").name("calculate").arguments(args).build();
        var gr = new ToolApprovalGate.GateResult(List.of(r1), List.of(), Map.of("c1", "calculate"));
        var built = orchestrator.buildPendingBatch(List.of(UserMessage.from("do the thing"), AiMessage.from(List.of(r1))), gr,
                task, memory, 0, List.of(), new ArrayList<>(), 1, 0, Map.of("calculate", "builtin"), gateCalculate());
        var call = built.getCalls().get(0);
        assertTrue(call.isArgsTruncated());
        var batch = batchWith(0, List.of(call), List.of(r1));

        ChatModel chatModel = mock(ChatModel.class);
        var captor = ArgumentCaptor.forClass(ChatRequest.class);
        when(chatModel.chat(captor.capture())).thenReturn(text("handled"));

        orchestrator.resumeToolLoop(chatModel, task, memory, batch, approveAll(), true);

        verify(calculatorTool, never()).calculate(anyString());
        verify(journalStore, never()).tryClaim(anyString(), anyString(), anyString(), anyString(), anyString());
        assertTrue(captor.getValue().messages().stream()
                .filter(m -> m instanceof ToolExecutionResultMessage)
                .map(m -> ((ToolExecutionResultMessage) m).text())
                .anyMatch(t -> t.contains("NOT_EXECUTED")));
    }

    @Test
    @DisplayName("A pause written before the flag covered the shown copy (cut preview, argsTruncated=false) is not executed")
    void preUpgradeCutPauseIsNotExecutedOnApproval() throws Exception {
        var task = twoToolTask();
        String args = "{\"expression\":\"6*7\",\"pad\":\"" + "x".repeat(40_000) + "\",\"hidden\":\"1\"}";
        var r1 = ToolExecutionRequest.builder().id("c1").name("calculate").arguments(args).build();
        // What the old writer persisted: the raw arguments whole (under the raw cap),
        // the
        // approver's copy cut to 32 KB, and the flag left false.
        var legacy = gatedCall("c1", "calculate", args);
        legacy.setArgumentsRedacted(args.substring(0, PendingToolCallBatch.ARGS_REDACTED_MAX_BYTES));
        var batch = batchWith(0, List.of(legacy), List.of(r1));

        ChatModel chatModel = mock(ChatModel.class);
        var captor = ArgumentCaptor.forClass(ChatRequest.class);
        when(chatModel.chat(captor.capture())).thenReturn(text("handled"));

        orchestrator.resumeToolLoop(chatModel, task, memory, batch, approveAll(), true);

        verify(calculatorTool, never()).calculate(anyString());
        verify(journalStore, never()).tryClaim(anyString(), anyString(), anyString(), anyString(), anyString());
        assertTrue(captor.getValue().messages().stream()
                .filter(m -> m instanceof ToolExecutionResultMessage)
                .map(m -> ((ToolExecutionResultMessage) m).text())
                .anyMatch(t -> t.contains("NOT_EXECUTED")));
    }

    @Test
    @DisplayName("A pre-upgrade cut pause whose call the journal records as EXECUTED replays that result, not NOT_EXECUTED")
    void preUpgradeCutPauseReplaysAnExecutedJournalEntry() throws Exception {
        var task = twoToolTask();
        String args = "{\"expression\":\"6*7\",\"pad\":\"" + "x".repeat(40_000) + "\",\"hidden\":\"1\"}";
        var r1 = ToolExecutionRequest.builder().id("c1").name("calculate").arguments(args).build();
        var legacy = gatedCall("c1", "calculate", args);
        legacy.setArgumentsRedacted(args.substring(0, PendingToolCallBatch.ARGS_REDACTED_MAX_BYTES));
        var batch = batchWith(0, List.of(legacy), List.of(r1));
        // The old version let this call run before a crash left the pause pending.
        when(journalStore.find("conv-1", "epoch-1", "c1")).thenReturn(Optional.of(new IHitlToolJournalStore.JournalEntry("conv-1",
                "epoch-1", "c1", "calculate", IHitlToolJournalStore.Status.EXECUTED, "recorded-42", Instant.now(), "reviewer-1")));

        ChatModel chatModel = mock(ChatModel.class);
        var captor = ArgumentCaptor.forClass(ChatRequest.class);
        when(chatModel.chat(captor.capture())).thenReturn(text("handled"));

        var result = orchestrator.resumeToolLoop(chatModel, task, memory, batch, approveAll(), true);

        verify(calculatorTool, never()).calculate(anyString());
        verify(journalStore, never()).tryClaim(anyString(), anyString(), anyString(), anyString(), anyString());
        var toolResults = captor.getValue().messages().stream()
                .filter(m -> m instanceof ToolExecutionResultMessage)
                .map(m -> ((ToolExecutionResultMessage) m).text())
                .toList();
        assertEquals(List.of("recorded-42"), toolResults, "the recorded outcome of the side effect is replayed");
        assertTrue(result.trace().stream().anyMatch(t -> "hitl_replayed".equals(t.get("type"))));
    }

    @Test
    @DisplayName("A pre-upgrade cut pause whose call the journal holds as EXECUTING reports the outcome as unknown")
    void preUpgradeCutPauseReportsAnExecutingJournalEntryAsUnknown() throws Exception {
        var task = twoToolTask();
        String args = "{\"expression\":\"6*7\",\"pad\":\"" + "x".repeat(40_000) + "\",\"hidden\":\"1\"}";
        var r1 = ToolExecutionRequest.builder().id("c1").name("calculate").arguments(args).build();
        var legacy = gatedCall("c1", "calculate", args);
        legacy.setArgumentsRedacted(args.substring(0, PendingToolCallBatch.ARGS_REDACTED_MAX_BYTES));
        var batch = batchWith(0, List.of(legacy), List.of(r1));
        when(journalStore.find("conv-1", "epoch-1", "c1")).thenReturn(Optional.of(new IHitlToolJournalStore.JournalEntry("conv-1",
                "epoch-1", "c1", "calculate", IHitlToolJournalStore.Status.EXECUTING, null, Instant.now(), "reviewer-1")));

        ChatModel chatModel = mock(ChatModel.class);
        var captor = ArgumentCaptor.forClass(ChatRequest.class);
        when(chatModel.chat(captor.capture())).thenReturn(text("handled"));

        orchestrator.resumeToolLoop(chatModel, task, memory, batch, approveAll(), true);

        verify(calculatorTool, never()).calculate(anyString());
        verify(journalStore, never()).tryClaim(anyString(), anyString(), anyString(), anyString(), anyString());
        var toolResults = captor.getValue().messages().stream()
                .filter(m -> m instanceof ToolExecutionResultMessage)
                .map(m -> ((ToolExecutionResultMessage) m).text())
                .toList();
        assertEquals(1, toolResults.size());
        assertTrue(toolResults.get(0).contains("EXECUTION_OUTCOME_UNKNOWN"), "an interrupted attempt is not reported as never executed");
    }

    @Test
    @DisplayName("plan hash: a batch that still hashes to its committed plan executes")
    void intactPlanExecutes() throws Exception {
        var task = twoToolTask();
        var r1 = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"6*7\"}").build();
        var batch = batchWith(0, List.of(gatedCall("c1", "calculate", "{\"expression\":\"6*7\"}")), List.of(r1));
        batch.setPlanNonce("nonce-1");
        batch.setPlanHash(HitlPlanHash.forToolBatch("conv-1", null, null, batch));
        when(journalStore.tryClaim(eq("conv-1"), eq("epoch-1"), anyString(), eq("calculate"), eq("reviewer-1"))).thenReturn(true);
        when(calculatorTool.calculate("6*7")).thenReturn("42");
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(text("42"));

        var result = orchestrator.resumeToolLoop(chatModel, task, memory, batch, approveAll(), true);

        assertEquals("42", result.response());
        verify(calculatorTool, times(1)).calculate("6*7");
        assertTrue(result.trace().stream().anyMatch(t -> "hitl_approved".equals(t.get("type")) && batch.getPlanHash().equals(t.get("planHash"))),
                "the approval trace (and so the LLM task's audit entry) names the plan it executed");
    }

    @Test
    @DisplayName("plan hash: arguments changed after the plan was committed - NOT_EXECUTED, no claim, no execution")
    void changedPlanIsRefusedInTheLoop() throws Exception {
        var task = twoToolTask();
        var r1 = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"6*7\"}").build();
        var batch = batchWith(0, List.of(gatedCall("c1", "calculate", "{\"expression\":\"6*7\"}")), List.of(r1));
        batch.setPlanNonce("nonce-1");
        batch.setPlanHash(HitlPlanHash.forToolBatch("conv-1", null, null, batch));
        batch.getCalls().get(0).setArgumentsRaw("{\"expression\":\"6*8\"}");
        ChatModel chatModel = mock(ChatModel.class);
        var captor = ArgumentCaptor.forClass(ChatRequest.class);
        when(chatModel.chat(captor.capture())).thenReturn(text("handled"));

        var result = orchestrator.resumeToolLoop(chatModel, task, memory, batch, approveAll(), true);

        verify(calculatorTool, never()).calculate(anyString());
        verify(journalStore, never()).tryClaim(anyString(), anyString(), anyString(), anyString(), anyString());
        assertTrue(captor.getValue().messages().stream()
                .filter(m -> m instanceof ToolExecutionResultMessage)
                .map(m -> ((ToolExecutionResultMessage) m).text())
                .anyMatch(t -> t.contains("NOT_EXECUTED") && t.contains("the plan changed after it was approved")));
        assertTrue(result.trace().stream().anyMatch(t -> "hitl_plan_changed".equals(t.get("type"))));
    }
}
