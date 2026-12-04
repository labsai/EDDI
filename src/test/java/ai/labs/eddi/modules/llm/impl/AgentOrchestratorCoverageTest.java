/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.modules.llm.impl.orchestration.ToolApprovalGateSupport;
import ai.labs.eddi.modules.llm.tools.spi.ToolRequestResolver;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.hitl.HitlTimeoutPolicy;
import ai.labs.eddi.configs.hitl.model.ToolApprovalsConfig;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.hitl.tools.ChatTranscriptCodec;
import ai.labs.eddi.engine.hitl.tools.IHitlToolJournalStore;
import ai.labs.eddi.engine.hitl.tools.ToolApprovalGate;
import ai.labs.eddi.engine.hitl.tools.ToolApprovalRequiredException;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeAll;
import ai.labs.eddi.engine.lifecycle.model.ToolCallDecision;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IMemoryItemConverter;
import ai.labs.eddi.engine.memory.MemorySnapshotService;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import ai.labs.eddi.engine.tenancy.model.QuotaCheckResult;
import ai.labs.eddi.engine.lifecycle.exceptions.LifecycleException;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.modules.apicalls.impl.IApiCallExecutor;
import ai.labs.eddi.modules.apicalls.impl.RequestRedactor;
import ai.labs.eddi.modules.apicalls.impl.ResolvedRequest;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.tools.ToolCostTracker;
import ai.labs.eddi.modules.llm.tools.ToolExecutionService;
import ai.labs.eddi.modules.llm.tools.ToolInvocation;
import ai.labs.eddi.modules.llm.tools.impl.*;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatcher;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.text.MessageFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import io.micrometer.core.instrument.Counter;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.*;

/**
 * Branch-coverage-focused unit tests for {@link AgentOrchestrator}. Exercises
 * error/edge paths not covered by the happy-path integration-style tests:
 * overload delegation, tool-executor-missing, budget/quota denial branches,
 * rate-limit/cache/cost-tracking flags, pause-cap fail-closed,
 * restoreActiveSpecs variants, normalizeToolCallIds, buildPauseReason,
 * buildPendingBatch edges, and resumeToolLoop verdict application. Setup
 * mirrors the sibling tests.
 */
class AgentOrchestratorCoverageTest {

    /**
     * {@code recordWriteApprovalDecision} writes to the process-wide
     * {@code Metrics.globalRegistry}. Outside a running Quarkus app that registry
     * is a bare {@code CompositeMeterRegistry} with no backing registry attached —
     * meters register and {@code increment()} without throwing, but nothing
     * actually stores a count, so every read-back is a silent 0. A real backing
     * registry has to be attached before these tests can observe anything at all.
     * Guarded so repeat attachment across test classes in the same JVM fork is a
     * no-op rather than an error.
     */
    @BeforeAll
    static void attachMeterRegistryBackingStore() {
        if (Metrics.globalRegistry.getRegistries().isEmpty()) {
            Metrics.addRegistry(new SimpleMeterRegistry());
        }
    }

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

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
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

        lenient().when(memory.getConversationId()).thenReturn("conv-1");
        lenient().when(memory.getAgentId()).thenReturn(null);
        lenient().when(memory.getAgentVersion()).thenReturn(null);
        lenient().when(memory.getCurrentStep()).thenReturn(currentStep);
        lenient().when(toolResponseTruncator.truncateIfNeeded(any(), anyString(), anyString(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> inv.getArgument(2));
        lenient().when(tenantQuotaService.getDefaultTenantId()).thenReturn("t");
        lenient().when(tenantQuotaService.checkCostBudget(any(), anyDouble())).thenReturn(QuotaCheckResult.OK);
        lenient()
                .when(toolExecutionService.executeToolWrapped(any(ToolInvocation.class), anyString(), nullable(String.class), any(),
                        any(Supplier.class),
                        anyBoolean(), anyBoolean(), anyBoolean(), anyInt(), anyInt()))
                .thenAnswer(inv -> {
                    Supplier<String> sup = inv.getArgument(4);
                    return sup.get();
                });
    }

    // ─── helpers ───

    private LlmConfiguration.Task twoToolTask() {
        var task = new LlmConfiguration.Task();
        task.setId("llmTask-A");
        task.setEnableBuiltInTools(true);
        task.setBuiltInToolsWhitelist(List.of("calculator", "datetime"));
        task.setEnableHttpCallTools(false);
        task.setEnableMcpCallTools(false);
        return task;
    }

    private LlmConfiguration.Task calcOnlyTask() {
        var task = new LlmConfiguration.Task();
        task.setId("llmTask-C");
        task.setEnableBuiltInTools(true);
        task.setBuiltInToolsWhitelist(List.of("calculator"));
        task.setEnableHttpCallTools(false);
        task.setEnableMcpCallTools(false);
        return task;
    }

    private ToolApprovalsConfig gateCalculate() {
        var cfg = new ToolApprovalsConfig();
        cfg.setRequireApproval(List.of("calculate"));
        return cfg;
    }

    private ChatResponse toolBatch(ToolExecutionRequest... requests) {
        return ChatResponse.builder().aiMessage(AiMessage.from(List.of(requests))).build();
    }

    private ChatResponse text(String s) {
        return ChatResponse.builder().aiMessage(AiMessage.from(s)).build();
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

    @SuppressWarnings("unchecked")
    private IData<Integer> dataOfInt(int v) {
        var d = mock(IData.class);
        lenient().when(d.getResult()).thenReturn(v);
        return d;
    }

    // ═══════════════════════════════════════════════════════════════════
    // executeIfToolsEnabled — overload delegation + null return
    // ═══════════════════════════════════════════════════════════════════

    @Test
    void executeIfToolsEnabled_twoArgOverload_noTools_returnsNull() throws Exception {
        var task = new LlmConfiguration.Task();
        task.setEnableBuiltInTools(false);
        task.setEnableHttpCallTools(false);
        task.setEnableMcpCallTools(false);

        assertNull(orchestrator.executeIfToolsEnabled(null, "sys", List.of(), task, memory));
    }

    @Test
    void executeIfToolsEnabled_gateOverload_noTools_returnsNull() throws Exception {
        var task = new LlmConfiguration.Task();
        task.setEnableBuiltInTools(false);
        task.setEnableHttpCallTools(false);
        task.setEnableMcpCallTools(false);

        assertNull(orchestrator.executeIfToolsEnabled(null, "sys", List.of(), task, memory, gateCalculate(), 3));
    }

    @Test
    void executeIfToolsEnabled_transcriptCapOverload_noTools_returnsNull() throws Exception {
        var task = new LlmConfiguration.Task();
        task.setEnableBuiltInTools(false);
        task.setEnableHttpCallTools(false);
        task.setEnableMcpCallTools(false);

        assertNull(orchestrator.executeIfToolsEnabled(null, "sys", List.of(), task, memory, null, -1, 4096));
    }

    @Test
    void executeIfToolsEnabled_gateOverload_delegatesAndRunsLoop() throws Exception {
        var task = twoToolTask();
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(text("hello"));

        // two-arg + gate overload (no explicit transcript cap) delegates through.
        var result = orchestrator.executeIfToolsEnabled(chatModel, "sys",
                List.of(UserMessage.from("hi")), task, memory, gateCalculate(), 0);

        assertNotNull(result);
        assertEquals("hello", result.response());
    }

    @Test
    void executeIfToolsEnabled_twoArgOverload_delegatesAndRunsLoop() throws Exception {
        var task = twoToolTask();
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(text("plain"));

        var result = orchestrator.executeIfToolsEnabled(chatModel, "sys", List.of(UserMessage.from("hi")), task, memory);

        assertNotNull(result);
        assertEquals("plain", result.response());
    }

    @Test
    void executeIfToolsEnabled_emptySystemMessage_stillRuns() throws Exception {
        var task = twoToolTask();
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(text("no sys"));

        // empty system message -> skips the SystemMessage.from branch
        var result = orchestrator.executeIfToolsEnabled(chatModel, "", List.of(UserMessage.from("hi")), task, memory);

        assertNotNull(result);
        assertEquals("no sys", result.response());
    }

    // ═══════════════════════════════════════════════════════════════════
    // Tool-call loop error paths (executed via the live loop)
    // ═══════════════════════════════════════════════════════════════════

    @Test
    void toolCall_executorMissing_returnsNotFoundError() throws Exception {
        var task = calcOnlyTask();
        ChatModel chatModel = mock(ChatModel.class);
        // Model requests a tool that is NOT registered.
        var missingReq = ToolExecutionRequest.builder().id("c1").name("does_not_exist").arguments("{}").build();
        when(chatModel.chat(any(ChatRequest.class)))
                .thenReturn(toolBatch(missingReq))
                .thenReturn(text("recovered"));

        var result = orchestrator.executeIfToolsEnabled(chatModel, "sys", List.of(UserMessage.from("hi")), task, memory);

        assertNotNull(result);
        assertEquals("recovered", result.response());
        // Trace carries a tool_result with the not-found error.
        boolean notFound = result.trace().stream()
                .anyMatch(e -> "tool_result".equals(e.get("type"))
                        && String.valueOf(e.get("result")).contains("not found"));
        assertTrue(notFound, "missing executor must yield a 'not found' tool_result");
    }

    /**
     * Gate wiring only: the refusal here comes from a stubbed
     * {@code isWithinBudget}, not from accumulated cost. That the budget can be
     * reached by real spend at all is proved by
     * {@code AgentOrchestratorToolCostTest}, which drives the same loop against a
     * REAL {@link ToolCostTracker}.
     */
    @Test
    void toolCall_perConversationBudgetExceeded_returnsBudgetError() throws Exception {
        var task = calcOnlyTask();
        task.setMaxBudgetPerConversation(1.0);
        task.setEnforceBudget(true);
        var costTracker = mock(ToolCostTracker.class);
        when(toolExecutionService.getCostTracker()).thenReturn(costTracker);
        when(costTracker.isWithinBudget(eq("conv-1"), eq(1.0))).thenReturn(false);

        ChatModel chatModel = mock(ChatModel.class);
        var calcReq = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"1+1\"}").build();
        when(chatModel.chat(any(ChatRequest.class)))
                .thenReturn(toolBatch(calcReq))
                .thenReturn(text("stopped"));

        var result = orchestrator.executeIfToolsEnabled(chatModel, "sys", List.of(UserMessage.from("hi")), task, memory);

        assertNotNull(result);
        assertEquals("stopped", result.response());
        verify(calculatorTool, never()).calculate(anyString());
        boolean budgetErr = result.trace().stream()
                .anyMatch(e -> "tool_error".equals(e.get("type"))
                        && String.valueOf(e.get("error")).contains("Budget exceeded"));
        assertTrue(budgetErr, "budget-exceeded must be recorded as a tool_error");
    }

    @Test
    void toolCall_tenantCostBudgetDenied_returnsQuotaError() throws Exception {
        var task = calcOnlyTask();
        when(tenantQuotaService.checkCostBudget(any(), anyDouble()))
                .thenReturn(new QuotaCheckResult(false, "monthly cap reached"));

        ChatModel chatModel = mock(ChatModel.class);
        var calcReq = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"1+1\"}").build();
        when(chatModel.chat(any(ChatRequest.class)))
                .thenReturn(toolBatch(calcReq))
                .thenReturn(text("done"));

        var result = orchestrator.executeIfToolsEnabled(chatModel, "sys", List.of(UserMessage.from("hi")), task, memory);

        assertNotNull(result);
        assertEquals("done", result.response());
        verify(calculatorTool, never()).calculate(anyString());
        boolean quotaErr = result.trace().stream()
                .anyMatch(e -> "tool_error".equals(e.get("type"))
                        && String.valueOf(e.get("error")).contains("monthly cap reached"));
        assertTrue(quotaErr, "tenant quota denial must be recorded as a tool_error");
    }

    @Test
    void toolCall_rateLimitCacheCostDisabled_stillExecutes() throws Exception {
        var task = calcOnlyTask();
        // Flip all three per-request flags to false -> exercises the ternary-false
        // arms.
        task.setEnableRateLimiting(false);
        task.setEnableToolCaching(false);
        task.setEnableCostTracking(false);

        ChatModel chatModel = mock(ChatModel.class);
        var calcReq = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"2+2\"}").build();
        when(chatModel.chat(any(ChatRequest.class)))
                .thenReturn(toolBatch(calcReq))
                .thenReturn(text("four"));
        when(calculatorTool.calculate("2+2")).thenReturn("4");

        var result = orchestrator.executeIfToolsEnabled(chatModel, "sys", List.of(UserMessage.from("hi")), task, memory);

        assertEquals("four", result.response());
        // executeToolWrapped invoked with all-false flags, and carrying BOTH names:
        // the dispatched method name plus the whitelist slug it is configured under.
        verify(toolExecutionService).executeToolWrapped(argThat(calculateInvocation()), anyString(), nullable(String.class), any(),
                any(Supplier.class), eq(false), eq(false), eq(false), anyInt(), anyInt());
    }

    /**
     * Matches the invocation for CalculatorTool#calculate. Asserting both names is
     * the point: {@code calculate} is what langchain4j dispatches,
     * {@code calculator} is what {@code builtInToolsWhitelist}/{@code toolPricing}
     * use, and the whole defect was that only the former ever reached the executor.
     */
    private static ArgumentMatcher<ToolInvocation> calculateInvocation() {
        return inv -> inv != null && "calculate".equals(inv.dispatchName()) && "calculator".equals(inv.canonicalName());
    }

    // ─── D5: cache scope tag handed to ToolExecutionService ───

    /**
     * Runs one tool call and returns the {@code cacheScopeTag} the orchestrator
     * passed to {@link ToolExecutionService#executeToolWrapped}.
     */
    private String capturedCacheScopeTag(LlmConfiguration.Task task) throws Exception {
        ChatModel chatModel = mock(ChatModel.class);
        var calcReq = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"2+2\"}").build();
        when(chatModel.chat(any(ChatRequest.class)))
                .thenReturn(toolBatch(calcReq))
                .thenReturn(text("four"));
        when(calculatorTool.calculate("2+2")).thenReturn("4");

        orchestrator.executeIfToolsEnabled(chatModel, "sys", List.of(UserMessage.from("hi")), task, memory);

        // nullable(): anyString() would not match a null tag, so a regression that
        // stopped passing one would make this verification match zero invocations.
        ArgumentCaptor<String> scopeTag = ArgumentCaptor.forClass(String.class);
        verify(toolExecutionService).executeToolWrapped(argThat(calculateInvocation()), anyString(), scopeTag.capture(), any(),
                any(Supplier.class), anyBoolean(), anyBoolean(), anyBoolean(), anyInt(), anyInt());
        return scopeTag.getValue();
    }

    @Test
    void toolCall_defaultScope_passesPerUserCacheTag() throws Exception {
        when(memory.getUserId()).thenReturn("alice");

        String tag = capturedCacheScopeTag(calcOnlyTask());

        assertNotNull(tag, "a user-scoped tool call must carry a cache scope tag");
        assertTrue(tag.startsWith("u:"), "default scope is USER, expected a 'u:' tag but got: " + tag);
        assertFalse(tag.contains("alice"), "the raw userId must not travel into the cache key");
        assertNotEquals(tag, capturedCacheScopeTagForOtherUser(), "two users must not share a cache partition");
    }

    /** Same call as above for a different userId, on a fresh orchestrator state. */
    private String capturedCacheScopeTagForOtherUser() throws Exception {
        reset(toolExecutionService, calculatorTool);
        lenient()
                .when(toolExecutionService.executeToolWrapped(any(ToolInvocation.class), anyString(), nullable(String.class), any(),
                        any(Supplier.class),
                        anyBoolean(), anyBoolean(), anyBoolean(), anyInt(), anyInt()))
                .thenAnswer(inv -> {
                    Supplier<String> sup = inv.getArgument(4);
                    return sup.get();
                });
        when(memory.getUserId()).thenReturn("bob");
        return capturedCacheScopeTag(calcOnlyTask());
    }

    @Test
    void toolCall_globalScopeOptIn_passesSharedCacheTag() throws Exception {
        when(memory.getUserId()).thenReturn("alice");
        var task = calcOnlyTask();
        task.setToolCacheScopes(Map.of("calculate", "global"));

        // "g" plus the source segment (M-T3); no agent segment, because a built-in on
        // the global scope is the same tool for every agent.
        assertEquals("g|src:builtin", capturedCacheScopeTag(task),
                "an explicit per-tool GLOBAL opt-in is the only way back to a shared partition");
    }

    /**
     * {@code toolCacheScopes} must accept the same keys as the
     * {@code toolRateLimits} and {@code toolPricing} maps sitting next to it on the
     * task — the whitelist slug as well as the dispatch name. Keying the lookup on
     * the dispatch name alone silently ignored every slug-keyed entry, so an
     * override written to pin a tool's partition left it on the task default.
     */
    @Test
    void toolCall_slugKeyedCacheScope_bindsForABuiltIn() throws Exception {
        when(memory.getUserId()).thenReturn("alice");
        var task = calcOnlyTask();
        task.setToolCacheScopes(Map.of("calculator", "global"));

        assertEquals("g|src:builtin", capturedCacheScopeTag(task),
                "'calculator' is the slug that builtInToolsWhitelist, toolRateLimits and toolPricing all use; "
                        + "the orchestrator must hand the canonical name to resolveScopeTag so it binds here too");
    }

    /**
     * The fail-safe half of the same config surface: a typo in a per-tool entry
     * must not promote that tool onto the task's wider default partition.
     */
    @Test
    void toolCall_typoedCacheScope_doesNotInheritTheGlobalDefault() throws Exception {
        when(memory.getUserId()).thenReturn("alice");
        var task = calcOnlyTask();
        task.setToolCacheScopes(Map.of("calculate", "usr"));
        task.setDefaultToolCacheScope("global");

        String tag = capturedCacheScopeTag(task);

        assertNotEquals("g", tag, "'usr' is a typo for 'user' in an override meant to NARROW this tool; "
                + "inheriting the task's 'global' default puts every authenticated user on one partition");
        assertTrue(tag.startsWith("u:"), "expected a per-user partition, got: " + tag);
    }

    @Test
    void toolCall_noIdentityAtAll_passesNullCacheTagSoCacheIsBypassed() throws Exception {
        when(memory.getUserId()).thenReturn(null);
        when(memory.getConversationId()).thenReturn(null);

        assertNull(capturedCacheScopeTag(calcOnlyTask()),
                "with neither a userId nor a conversationId there is nothing to partition on; "
                        + "the tag must stay null so ToolExecutionService skips the cache entirely");
    }

    // ─── D2: canonical (slug) tool naming at the executor boundary ───

    /**
     * Runs one {@code calculate} call for the given task and returns the rate limit
     * the orchestrator handed to {@link ToolExecutionService#executeToolWrapped}.
     */
    private int capturedRateLimit(LlmConfiguration.Task task) throws Exception {
        ChatModel chatModel = mock(ChatModel.class);
        var calcReq = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"3+3\"}").build();
        when(chatModel.chat(any(ChatRequest.class)))
                .thenReturn(toolBatch(calcReq))
                .thenReturn(text("six"));
        when(calculatorTool.calculate("3+3")).thenReturn("6");

        var result = orchestrator.executeIfToolsEnabled(chatModel, "sys", List.of(UserMessage.from("hi")), task, memory);
        assertEquals("six", result.response());

        ArgumentCaptor<Integer> rateLimit = ArgumentCaptor.forClass(Integer.class);
        verify(toolExecutionService).executeToolWrapped(argThat(calculateInvocation()), anyString(), nullable(String.class), any(),
                any(Supplier.class), anyBoolean(), anyBoolean(), anyBoolean(), rateLimit.capture(), anyInt());
        return rateLimit.getValue();
    }

    @Test
    void toolCall_perToolRateLimitOverride_usesConfiguredLimit() throws Exception {
        var task = calcOnlyTask();
        task.setDefaultRateLimit(50);
        task.setToolRateLimits(Map.of("calculate", 7));

        // per-tool override on the DISPATCH name (7) wins over defaultRateLimit (50).
        assertEquals(7, capturedRateLimit(task));
    }

    /**
     * The documented form. Every docs page tells operators to key
     * {@code toolRateLimits} on the same slugs as {@code builtInToolsWhitelist} —
     * but the lookup only ever saw the dispatched {@code @Tool} method name, which
     * for a built-in is never equal to its slug. Every slug-keyed limit was
     * therefore silently discarded in favour of the default.
     */
    @Test
    void toolCall_rateLimitKeyedOnCanonicalSlug_binds() throws Exception {
        var task = calcOnlyTask();
        task.setDefaultRateLimit(100);
        task.setToolRateLimits(Map.of("calculator", 7));

        assertEquals(7, capturedRateLimit(task),
                "a toolRateLimits entry keyed on the documented 'calculator' slug must reach the executor; "
                        + "falling back to the default means slug-keyed limits are inert");
    }

    @Test
    void toolCall_dispatchNameRateLimitWinsOverSlug() throws Exception {
        var task = calcOnlyTask();
        task.setDefaultRateLimit(100);
        task.setToolRateLimits(Map.of("calculator", 7, "calculate", 3));

        assertEquals(3, capturedRateLimit(task),
                "the more specific dispatch-name key must win over the tool-wide slug key");
    }

    @Test
    void toolCall_noRateLimitEntry_fallsBackToDefault() throws Exception {
        var task = calcOnlyTask();
        task.setDefaultRateLimit(42);
        task.setToolRateLimits(Map.of("websearch", 7));

        assertEquals(42, capturedRateLimit(task));
    }

    // ─── per-tool execution timeout ───

    /**
     * Runs one {@code calculate} call for the given task and returns the execution
     * timeout the orchestrator handed to
     * {@link ToolExecutionService#executeToolWrapped}.
     */
    private int capturedToolTimeoutMs(LlmConfiguration.Task task) throws Exception {
        ChatModel chatModel = mock(ChatModel.class);
        var calcReq = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"3+3\"}").build();
        when(chatModel.chat(any(ChatRequest.class)))
                .thenReturn(toolBatch(calcReq))
                .thenReturn(text("six"));
        when(calculatorTool.calculate("3+3")).thenReturn("6");

        var result = orchestrator.executeIfToolsEnabled(chatModel, "sys", List.of(UserMessage.from("hi")), task, memory);
        assertEquals("six", result.response());

        ArgumentCaptor<Integer> timeout = ArgumentCaptor.forClass(Integer.class);
        verify(toolExecutionService).executeToolWrapped(argThat(calculateInvocation()), anyString(), nullable(String.class), any(),
                any(Supplier.class), anyBoolean(), anyBoolean(), anyBoolean(), anyInt(), timeout.capture());
        return timeout.getValue();
    }

    /**
     * A task stored before the field existed deserializes
     * {@code defaultToolTimeoutMs} as null. It must still get a bound, or the whole
     * feature is inert for every agent already in the database.
     */
    @Test
    void toolCall_noTimeoutConfigured_usesTheEngineDefault() throws Exception {
        assertEquals(ToolLoopRunner.DEFAULT_TOOL_TIMEOUT_MS, capturedToolTimeoutMs(calcOnlyTask()));
    }

    @Test
    void toolCall_perToolTimeoutOverride_usesConfiguredTimeout() throws Exception {
        var task = calcOnlyTask();
        task.setDefaultToolTimeoutMs(50_000);
        task.setToolTimeoutsMs(Map.of("calculate", 7_000));

        assertEquals(7_000, capturedToolTimeoutMs(task),
                "a dispatch-name entry must win over defaultToolTimeoutMs");
    }

    /**
     * The documented form, and the one {@code toolRateLimits} got wrong for a
     * release: operators key these maps on the same slugs as
     * {@code builtInToolsWhitelist}, but a built-in dispatches under its
     * {@code @Tool} method name, which is never equal to its slug.
     */
    @Test
    void toolCall_timeoutKeyedOnCanonicalSlug_binds() throws Exception {
        var task = calcOnlyTask();
        task.setDefaultToolTimeoutMs(50_000);
        task.setToolTimeoutsMs(Map.of("calculator", 7_000));

        assertEquals(7_000, capturedToolTimeoutMs(task),
                "a toolTimeoutsMs entry keyed on the documented 'calculator' slug must reach the executor");
    }

    @Test
    void toolCall_dispatchNameTimeoutWinsOverSlug() throws Exception {
        var task = calcOnlyTask();
        task.setDefaultToolTimeoutMs(50_000);
        task.setToolTimeoutsMs(Map.of("calculator", 7_000, "calculate", 3_000));

        assertEquals(3_000, capturedToolTimeoutMs(task),
                "the more specific dispatch-name key must win over the tool-wide slug key");
    }

    /**
     * The exemption an operator reaches for when exactly one tool is legitimately
     * long-running: {@code -1} on that tool, rather than unbounding the whole task.
     */
    @Test
    void toolCall_perToolTimeoutOfMinusOne_disablesTheBoundForThatToolOnly() throws Exception {
        var task = calcOnlyTask();
        task.setDefaultToolTimeoutMs(5_000);
        task.setToolTimeoutsMs(Map.of("calculate", -1));

        assertEquals(-1, capturedToolTimeoutMs(task),
                "a negative per-tool entry must pass through unchanged, not be clamped to the default");
    }

    @Test
    void toolCall_toolPricingOverride_reachesTheExecutor() throws Exception {
        var task = calcOnlyTask();
        task.setToolPricing(Map.of("calculator", 0.05));

        ChatModel chatModel = mock(ChatModel.class);
        var calcReq = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"3+3\"}").build();
        when(chatModel.chat(any(ChatRequest.class)))
                .thenReturn(toolBatch(calcReq))
                .thenReturn(text("six"));
        when(calculatorTool.calculate("3+3")).thenReturn("6");

        orchestrator.executeIfToolsEnabled(chatModel, "sys", List.of(UserMessage.from("hi")), task, memory);

        ArgumentCaptor<ToolInvocation> invocation = ArgumentCaptor.forClass(ToolInvocation.class);
        verify(toolExecutionService).executeToolWrapped(invocation.capture(), anyString(), nullable(String.class), any(),
                any(Supplier.class), anyBoolean(), anyBoolean(), anyBoolean(), anyInt(), anyInt());
        assertEquals(0.05, invocation.getValue().priceOverride(),
                "a toolPricing entry keyed on the canonical slug must travel with the invocation");
    }

    @Test
    void buildToolSetup_mapsDispatchNamesToCanonicalSlugs() {
        var setup = orchestrator.buildToolSetup(twoToolTask(), memory);

        assertEquals("calculator", setup.toolCanonicalNames().get("calculate"),
                "the whole defect was that 'calculate' never resolved to the 'calculator' slug");
        assertEquals("calculator", setup.toolCanonicalNames().get("convertUnits"));
        assertEquals("datetime", setup.toolCanonicalNames().get("getCurrentDateTime"));
        assertEquals("datetime", setup.toolCanonicalNames().get("listTimezones"));
        // Mockito mocks are subclasses, not CDI proxies, but the guarantee is the same:
        // the map is built from the UNWRAPPED bean class, never from tool.getClass().
        assertFalse(setup.toolCanonicalNames().containsValue("CalculatorTool"),
                "a class simple name must never leak into the canonical-name map");
    }

    // ─── D2/D4: enforceBudget is an opt-IN ───

    /**
     * Enforcement is off unless asked for. A stored ceiling must not be consulted
     * at all when the flag is absent, otherwise a future refactor could reintroduce
     * enforcement through a side effect and start refusing calls on upgrade.
     */
    @Test
    void toolCall_budgetExplicitlyNotEnforced_neverConsultsTheBudget() throws Exception {
        var task = calcOnlyTask();
        task.setMaxBudgetPerConversation(1.0);
        task.setEnforceBudget(false);
        var costTracker = mock(ToolCostTracker.class);
        lenient().when(toolExecutionService.getCostTracker()).thenReturn(costTracker);
        lenient().when(costTracker.isWithinBudget(anyString(), anyDouble())).thenReturn(false);

        ChatModel chatModel = mock(ChatModel.class);
        var calcReq = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"1+1\"}").build();
        when(chatModel.chat(any(ChatRequest.class)))
                .thenReturn(toolBatch(calcReq))
                .thenReturn(text("two"));
        when(calculatorTool.calculate("1+1")).thenReturn("2");

        var result = orchestrator.executeIfToolsEnabled(chatModel, "sys", List.of(UserMessage.from("hi")), task, memory);

        assertEquals("two", result.response());
        verify(calculatorTool).calculate("1+1");
        // nullable(): the conversationId argument is legally null on some paths and
        // anyString() would not match it, making this verification vacuously true.
        verify(costTracker, never()).isWithinBudget(nullable(String.class), anyDouble());
        assertTrue(result.trace().stream()
                .noneMatch(e -> String.valueOf(e.get("error")).contains("Budget exceeded")),
                "no budget error may be produced when enforceBudget is explicitly false");
    }

    /**
     * M8: a stored config carrying only {@code maxBudgetPerConversation} — no
     * {@code enforceBudget} — is enforced. Enforcement is the default since 6.6.0;
     * {@code enforceBudget: false} (the sibling test above) is the opt-out, and
     * {@link #toolCall_unenforcedCeilingIsWarnedAbout()} pins that opting out is
     * named in a WARN.
     */
    @Test
    void toolCall_budgetSetWithoutEnforceFlag_isEnforced() throws Exception {
        var task = calcOnlyTask();
        task.setMaxBudgetPerConversation(1.0);
        // deliberately no setEnforceBudget(...)
        var costTracker = mock(ToolCostTracker.class);
        lenient().when(toolExecutionService.getCostTracker()).thenReturn(costTracker);
        lenient().when(costTracker.isWithinBudget(nullable(String.class), anyDouble())).thenReturn(false);

        ChatModel chatModel = mock(ChatModel.class);
        var calcReq = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"1+1\"}").build();
        when(chatModel.chat(any(ChatRequest.class)))
                .thenReturn(toolBatch(calcReq))
                .thenReturn(text("two"));

        var result = orchestrator.executeIfToolsEnabled(chatModel, "sys", List.of(UserMessage.from("hi")), task, memory);

        verify(calculatorTool, never()).calculate("1+1");
        verify(costTracker).isWithinBudget(nullable(String.class), eq(1.0));
        assertTrue(result.trace().stream()
                .anyMatch(e -> String.valueOf(e.get("error")).contains("Budget exceeded")),
                "an unflagged ceiling must refuse the call — enforcement is the default");
    }

    /**
     * The other half of the opt-out contract: a ceiling that records but never
     * refuses is exactly the "config that silently does nothing" this release set
     * out to remove, so opting out of enforcement must be reported. Asserting on
     * the log keeps the warning load-bearing — without this, dropping the WARN
     * would be invisible.
     */
    @Test
    void toolCall_unenforcedCeilingIsWarnedAbout() throws Exception {
        var task = calcOnlyTask();
        task.setId("budgeted-task");
        task.setMaxBudgetPerConversation(1.0);
        task.setEnforceBudget(false);

        var records = new CopyOnWriteArrayList<String>();
        var handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                records.add(MessageFormat.format(String.valueOf(record.getMessage()), record.getParameters()));
            }

            @Override
            public void flush() {
                // nothing buffered
            }

            @Override
            public void close() {
                // nothing to release
            }
        };
        // src/test/resources/logging.properties sets ai.labs.eddi.level=OFF to keep
        // test output quiet, so the level has to be raised for the duration or the
        // record never reaches a handler at all.
        var julLogger = Logger.getLogger(AgentOrchestrator.class.getName());
        Level previousLevel = julLogger.getLevel();
        julLogger.setLevel(Level.WARNING);
        julLogger.addHandler(handler);
        try {
            ChatModel chatModel = mock(ChatModel.class);
            var calcReq = ToolExecutionRequest.builder().id("c1").name("calculate")
                    .arguments("{\"expression\":\"1+1\"}").build();
            when(chatModel.chat(any(ChatRequest.class)))
                    .thenReturn(toolBatch(calcReq))
                    .thenReturn(text("two"));
            when(calculatorTool.calculate("1+1")).thenReturn("2");

            orchestrator.executeIfToolsEnabled(chatModel, "sys", List.of(UserMessage.from("hi")), task, memory);
        } finally {
            julLogger.removeHandler(handler);
            julLogger.setLevel(previousLevel);
        }

        assertTrue(records.stream().anyMatch(m -> m.contains("budgeted-task") && m.contains("\"enforceBudget\": false")),
                "an opted-out ceiling must be named in a WARN, not pass silently; saw: " + records);
    }

    /** An enforced ceiling is the default and is not a WARN. */
    @Test
    void warnAboutUnenforcedBudgets_enforcedCeilingIsSilent() {
        var task = calcOnlyTask();
        task.setId("enforced-task");
        task.setMaxBudgetPerConversation(1.0);
        var records = new CopyOnWriteArrayList<String>();
        var handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                records.add(MessageFormat.format(String.valueOf(record.getMessage()), record.getParameters()));
            }

            @Override
            public void flush() {
                // nothing buffered
            }

            @Override
            public void close() {
                // nothing to release
            }
        };
        var julLogger = Logger.getLogger(AgentOrchestrator.class.getName());
        Level previousLevel = julLogger.getLevel();
        julLogger.setLevel(Level.WARNING);
        julLogger.addHandler(handler);
        try {
            assertTrue(AgentOrchestrator.isBudgetEnforcedByDefault());
            assertTrue(AgentOrchestrator.isBudgetEnforced(task));
            AgentOrchestrator.warnAboutUnenforcedBudgets(task);
        } finally {
            julLogger.removeHandler(handler);
            julLogger.setLevel(previousLevel);
        }
        assertTrue(records.stream().noneMatch(m -> m.contains("enforced-task")), "no WARN for an enforced ceiling; saw: " + records);
    }

    @Test
    void toolCall_maxIterationsReached_returnsSentinelOrLastText() throws Exception {
        var task = calcOnlyTask();
        task.setMaxToolIterations(2);

        ChatModel chatModel = mock(ChatModel.class);
        // Every model turn requests the tool again -> loop never returns text -> budget
        // exhausted.
        var calcReq = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"1+1\"}").build();
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(toolBatch(calcReq));
        when(calculatorTool.calculate("1+1")).thenReturn("2");

        var result = orchestrator.executeIfToolsEnabled(chatModel, "sys", List.of(UserMessage.from("hi")), task, memory);

        assertNotNull(result);
        // Last message is a tool result (not an AiMessage) → the budget-spent
        // message. Equality against the producer keeps the wording in ONE place;
        // the properties that matter are pinned separately: the user must learn
        // the configured cap, that completed work stands, and how to resume.
        assertEquals(ToolLoopRunner.iterationBudgetSpentMessage(2), result.response());
        assertTrue(result.response().contains("2 tool-calling rounds"),
                "the message must name the configured cap, not a generic limit");
        assertTrue(result.response().contains("not rolled back"),
                "the user must learn that completed calls have taken effect");
        assertTrue(result.response().toLowerCase().contains("continue"),
                "the message must say how to resume the work");
    }

    @Test
    void toolCall_counterweightStrict_capsIterations() throws Exception {
        var task = calcOnlyTask();
        task.setMaxToolIterations(10);
        var cw = new LlmConfiguration.CounterweightConfig();
        cw.setEnabled(true);
        cw.setLevel("strict");
        task.setCounterweight(cw);

        ChatModel chatModel = mock(ChatModel.class);
        var calcReq = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"1+1\"}").build();
        // Always requests tool -> loop runs to the strict cap (5) then returns
        // sentinel.
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(toolBatch(calcReq));
        when(calculatorTool.calculate("1+1")).thenReturn("2");

        var result = orchestrator.executeIfToolsEnabled(chatModel, "sys", List.of(UserMessage.from("hi")), task, memory);

        assertNotNull(result);
        // strict cap = 5 model turns.
        verify(chatModel, times(5)).chat(any(ChatRequest.class));
    }

    @Test
    void memorySnapshotNull_noCheckpoint_stillExecutes() throws Exception {
        // Orchestrator built with a null MemorySnapshotService -> skips the checkpoint
        // branch.
        var orch = new AgentOrchestrator(
                calculatorTool, dateTimeTool, webSearchTool, dataFormatterTool,
                webScraperTool, textSummarizerTool, pdfReaderTool, weatherTool,
                fetchToolResponsePageTool,
                toolExecutionService, mcpToolProviderManager, a2aToolProviderManager,
                restWorkflowStore, resourceClientLibrary,
                apiCallExecutor, jsonSerialization, memoryItemConverter,
                userMemoryStore, toolResponseTruncator, tenantQuotaService,
                null,
                null, null, null, null, null,
                journalStore, historyBuilder, new TokenCounterFactory());

        var task = calcOnlyTask();
        ChatModel chatModel = mock(ChatModel.class);
        var calcReq = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"5+5\"}").build();
        when(chatModel.chat(any(ChatRequest.class)))
                .thenReturn(toolBatch(calcReq))
                .thenReturn(text("ten"));
        when(calculatorTool.calculate("5+5")).thenReturn("10");

        var result = orch.executeIfToolsEnabled(chatModel, "sys", List.of(UserMessage.from("hi")), task, memory);

        assertEquals("ten", result.response());
        verify(memorySnapshotService, never()).createCheckpoint(any(), anyString(), anyString());
    }

    @Test
    void tenantQuotaServiceNull_skipsQuotaCheck() throws Exception {
        var orch = new AgentOrchestrator(
                calculatorTool, dateTimeTool, webSearchTool, dataFormatterTool,
                webScraperTool, textSummarizerTool, pdfReaderTool, weatherTool,
                fetchToolResponsePageTool,
                toolExecutionService, mcpToolProviderManager, a2aToolProviderManager,
                restWorkflowStore, resourceClientLibrary,
                apiCallExecutor, jsonSerialization, memoryItemConverter,
                userMemoryStore, toolResponseTruncator, null,
                memorySnapshotService,
                null, null, null, null, null,
                journalStore, historyBuilder, new TokenCounterFactory());

        var task = calcOnlyTask();
        ChatModel chatModel = mock(ChatModel.class);
        var calcReq = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"8+8\"}").build();
        when(chatModel.chat(any(ChatRequest.class)))
                .thenReturn(toolBatch(calcReq))
                .thenReturn(text("sixteen"));
        when(calculatorTool.calculate("8+8")).thenReturn("16");

        var result = orch.executeIfToolsEnabled(chatModel, "sys", List.of(UserMessage.from("hi")), task, memory);

        assertEquals("sixteen", result.response());
    }

    // ═══════════════════════════════════════════════════════════════════
    // restoreActiveSpecs (private static) — EAGER / LAZY-empty / LAZY-named /
    // LAZY-absent
    // ═══════════════════════════════════════════════════════════════════

    private AgentOrchestrator.ToolSetup setupWith(List<ToolSpecification> all, List<ToolSpecification> builtIn) {
        return new AgentOrchestrator.ToolSetup(all, Map.of(), Map.of(), builtIn, Map.of(), Map.of(), Map.of());
    }

    private ToolSpecification spec(String name) {
        return ToolSpecification.builder().name(name).description("d").build();
    }

    @SuppressWarnings("unchecked")
    private List<ToolSpecification> restoreActiveSpecs(AgentOrchestrator.ToolSetup setup, boolean isLazy,
                                                       List<String> activated)
            throws Exception {
        Method m = ToolLoopResumer.class.getDeclaredMethod("restoreActiveSpecs",
                AgentOrchestrator.ToolSetup.class, boolean.class, List.class);
        m.setAccessible(true);
        return (List<ToolSpecification>) m.invoke(null, setup, isLazy, activated);
    }

    @Test
    void restoreActiveSpecs_eager_returnsAllSpecs() throws Exception {
        var all = List.of(spec("discover_tools"), spec("calculate"), spec("get_weather"));
        var setup = setupWith(all, List.of(spec("calculate"), spec("get_weather")));

        var result = restoreActiveSpecs(setup, false, List.of("calculate"));

        assertEquals(3, result.size());
    }

    @Test
    void restoreActiveSpecs_lazyEmptyActivated_returnsInitialSurface() throws Exception {
        // discover_tools + external only; built-ins hidden.
        var all = List.of(spec("discover_tools"), spec("calculate"), spec("http_tool"));
        var setup = setupWith(all, List.of(spec("calculate")));

        var result = restoreActiveSpecs(setup, true, List.of());

        // discover_tools + http_tool (external), calculate hidden.
        assertTrue(result.stream().anyMatch(s -> "discover_tools".equals(s.name())));
        assertTrue(result.stream().anyMatch(s -> "http_tool".equals(s.name())));
        assertFalse(result.stream().anyMatch(s -> "calculate".equals(s.name())));
    }

    @Test
    void restoreActiveSpecs_lazyNullActivated_returnsInitialSurface() throws Exception {
        var all = List.of(spec("discover_tools"), spec("calculate"));
        var setup = setupWith(all, List.of(spec("calculate")));

        var result = restoreActiveSpecs(setup, true, null);

        assertTrue(result.stream().anyMatch(s -> "discover_tools".equals(s.name())));
    }

    @Test
    void restoreActiveSpecs_lazyWithNames_restoresMatching() throws Exception {
        var all = List.of(spec("discover_tools"), spec("calculate"), spec("get_weather"));
        var setup = setupWith(all, List.of(spec("calculate"), spec("get_weather")));

        var result = restoreActiveSpecs(setup, true, List.of("calculate", "get_weather"));

        assertEquals(2, result.size());
        assertTrue(result.stream().anyMatch(s -> "calculate".equals(s.name())));
        assertTrue(result.stream().anyMatch(s -> "get_weather".equals(s.name())));
    }

    @Test
    void restoreActiveSpecs_lazyNamesAbsent_fallsBackToInitial() throws Exception {
        var all = List.of(spec("discover_tools"), spec("calculate"), spec("http_tool"));
        var setup = setupWith(all, List.of(spec("calculate")));

        // Recorded names match nothing registered -> fallback to initial surface.
        var result = restoreActiveSpecs(setup, true, List.of("ghost_tool"));

        assertTrue(result.stream().anyMatch(s -> "discover_tools".equals(s.name())));
        assertTrue(result.stream().anyMatch(s -> "http_tool".equals(s.name())));
    }

    // ═══════════════════════════════════════════════════════════════════
    // normalizeToolCallIds (private static)
    // ═══════════════════════════════════════════════════════════════════

    private AiMessage normalizeToolCallIds(AiMessage msg, ToolApprovalsConfig cfg) throws Exception {
        Method m = ToolApprovalGateSupport.class.getDeclaredMethod("normalizeToolCallIds", AiMessage.class, ToolApprovalsConfig.class);
        m.setAccessible(true);
        return (AiMessage) m.invoke(null, msg, cfg);
    }

    @Test
    void normalizeToolCallIds_gateInert_returnsUnchanged() throws Exception {
        var req = ToolExecutionRequest.builder().name("calculate").arguments("{}").build();
        var msg = AiMessage.from(List.of(req));

        // null config -> gate inert -> same instance
        var result = normalizeToolCallIds(msg, null);

        assertSame(msg, result);
    }

    @Test
    void normalizeToolCallIds_gateActiveButNoToolRequests_returnsUnchanged() throws Exception {
        var msg = AiMessage.from("just text");

        var result = normalizeToolCallIds(msg, gateCalculate());

        assertSame(msg, result);
    }

    @Test
    void normalizeToolCallIds_gateActiveAllIdsPresent_returnsUnchanged() throws Exception {
        var req = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{}").build();
        var msg = AiMessage.from(List.of(req));

        var result = normalizeToolCallIds(msg, gateCalculate());

        assertSame(msg, result);
    }

    @Test
    void normalizeToolCallIds_gateActiveNullId_assignsSyntheticId() throws Exception {
        var withId = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{}").build();
        var noId = ToolExecutionRequest.builder().name("calculate").arguments("{}").build();
        var msg = AiMessage.from(List.of(withId, noId));

        var result = normalizeToolCallIds(msg, gateCalculate());

        assertNotSame(msg, result);
        assertTrue(result.toolExecutionRequests().stream().allMatch(r -> r.id() != null));
        assertTrue(result.toolExecutionRequests().stream().anyMatch(r -> r.id().startsWith("gen-")));
    }

    @Test
    void normalizeToolCallIds_gateActiveNullIdWithText_preservesText() throws Exception {
        var noId = ToolExecutionRequest.builder().name("calculate").arguments("{}").build();
        var msg = AiMessage.from("some reasoning", List.of(noId));

        var result = normalizeToolCallIds(msg, gateCalculate());

        assertNotSame(msg, result);
        assertEquals("some reasoning", result.text());
        assertTrue(result.toolExecutionRequests().get(0).id().startsWith("gen-"));
    }

    @Test
    void normalizeToolCallIds_gateConfigEmptyRequireApproval_inert() throws Exception {
        var cfg = new ToolApprovalsConfig();
        cfg.setRequireApproval(List.of()); // empty -> gate inert
        var noId = ToolExecutionRequest.builder().name("calculate").arguments("{}").build();
        var msg = AiMessage.from(List.of(noId));

        var result = normalizeToolCallIds(msg, cfg);

        assertSame(msg, result);
    }

    // ═══════════════════════════════════════════════════════════════════
    // buildPauseReason (private static)
    // ═══════════════════════════════════════════════════════════════════

    private String buildPauseReason(ToolApprovalsConfig cfg, ToolApprovalGate.GateResult gr) throws Exception {
        return buildPauseReason(cfg, gr, null);
    }

    private String buildPauseReason(ToolApprovalsConfig cfg, ToolApprovalGate.GateResult gr,
                                    ToolApprovalsConfig.ApprovalRule rule)
            throws Exception {
        Method m = ToolApprovalGateSupport.class.getDeclaredMethod("buildPauseReason",
                ToolApprovalsConfig.class, ToolApprovalGate.GateResult.class, ToolApprovalsConfig.ApprovalRule.class);
        m.setAccessible(true);
        return (String) m.invoke(null, cfg, gr, rule);
    }

    @Test
    void buildPauseReason_governingRuleBeatsTheScalar() throws Exception {
        // The approval card is where per-endpoint friction is actually felt: the
        // approver must read why THIS write is different, not the blanket text.
        var cfg = new ToolApprovalsConfig();
        cfg.setPauseReason("Generic: {toolNames}");
        var rule = new ToolApprovalsConfig.ApprovalRule();
        rule.setMatch("http.post:/agentstore/agents");
        rule.setPauseReason("Creating a new agent — review the whole config ({toolNames})");
        var gr = gateResult(ToolExecutionRequest.builder().id("c1").name("createAgent").arguments("{}").build());

        String reason = buildPauseReason(cfg, gr, rule);

        assertEquals("Creating a new agent — review the whole config (createAgent)", reason);
    }

    @Test
    void buildPauseReason_ruleSilentOnReason_fallsBackToTheScalar() throws Exception {
        var cfg = new ToolApprovalsConfig();
        cfg.setPauseReason("Generic: {toolNames}");
        var rule = new ToolApprovalsConfig.ApprovalRule();
        rule.setMatch("http.post:*");
        rule.setTimeoutPolicy(HitlTimeoutPolicy.WAIT_INDEFINITELY);
        var gr = gateResult(ToolExecutionRequest.builder().id("c1").name("createAgent").arguments("{}").build());

        assertEquals("Generic: createAgent", buildPauseReason(cfg, gr, rule));
    }

    private ToolApprovalGate.GateResult gateResult(ToolExecutionRequest... gated) {
        return new ToolApprovalGate.GateResult(List.of(gated), List.of(), Map.of());
    }

    @Test
    void buildPauseReason_nullConfig_usesDefaultTemplate() throws Exception {
        var gr = gateResult(ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{}").build());

        String reason = buildPauseReason(null, gr);

        assertTrue(reason.contains("calculate"));
        assertTrue(reason.startsWith("Tool call requires approval"));
    }

    @Test
    void buildPauseReason_customTemplate_replacesPlaceholder() throws Exception {
        var cfg = new ToolApprovalsConfig();
        cfg.setPauseReason("Please review: {toolNames}");
        var gr = gateResult(ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{}").build());

        String reason = buildPauseReason(cfg, gr);

        assertEquals("Please review: calculate", reason);
    }

    @Test
    void buildPauseReason_blankTemplate_fallsBackToDefault() throws Exception {
        var cfg = new ToolApprovalsConfig();
        cfg.setPauseReason("   ");
        var gr = gateResult(ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{}").build());

        String reason = buildPauseReason(cfg, gr);

        assertTrue(reason.startsWith("Tool call requires approval"));
    }

    @Test
    void buildPauseReason_distinctNamesJoined() throws Exception {
        var gr = gateResult(
                ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{}").build(),
                ToolExecutionRequest.builder().id("c2").name("calculate").arguments("{}").build(),
                ToolExecutionRequest.builder().id("c3").name("get_weather").arguments("{}").build());

        String reason = buildPauseReason(null, gr);

        assertTrue(reason.contains("calculate"));
        assertTrue(reason.contains("get_weather"));
        // "calculate" de-duplicated (distinct).
        assertEquals(reason.indexOf("calculate"), reason.lastIndexOf("calculate"));
    }

    @Test
    void buildPauseReason_longTemplate_cappedTo500Chars() throws Exception {
        var cfg = new ToolApprovalsConfig();
        cfg.setPauseReason("x".repeat(2000));
        var gr = gateResult(ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{}").build());

        String reason = buildPauseReason(cfg, gr);

        assertTrue(reason.length() <= 500);
    }

    // ═══════════════════════════════════════════════════════════════════
    // buildPendingBatch — overload delegation + edge cases
    // ═══════════════════════════════════════════════════════════════════

    @Test
    void buildPendingBatch_overloadDelegates_usesDefaultCap() {
        var gated = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"x\":1}").build();
        var gr = new ToolApprovalGate.GateResult(List.of(gated), List.of(), Map.of("c1", "calculate"));
        List<ChatMessage> msgs = List.of(UserMessage.from("hi"), AiMessage.from(List.of(gated)));

        var batch = orchestrator.buildPendingBatch(msgs, gr, twoToolTask(), memory, 2,
                List.of(), new ArrayList<>(), 1, 5, Map.of("calculate", "builtin"), gateCalculate());

        assertNotNull(batch);
        assertEquals(5, batch.getLlmTaskIndex());
        assertEquals(2, batch.getIterationIndex());
        assertEquals(1, batch.getCalls().size());
        assertEquals("calculate", batch.getCalls().get(0).getGateReason());
        assertEquals("builtin", batch.getCalls().get(0).getSource());
        assertFalse(batch.isTranscriptOmitted());
    }

    /** One gated http call, with whatever resolver the test wants to supply. */
    private PendingToolCallBatch batchWithResolver(ToolRequestResolver resolver) {
        var deploy = ToolExecutionRequest.builder().id("c1").name("deployAgent").arguments("{\"id\":\"a1\"}").build();
        var gr = new ToolApprovalGate.GateResult(List.of(deploy), List.of(), Map.of("c1", "http.post:*"));
        List<ChatMessage> msgs = List.of(UserMessage.from("deploy it"), AiMessage.from(List.of(deploy)));
        return orchestrator.buildPendingBatch(msgs, gr, twoToolTask(), memory, 0,
                List.of(), new ArrayList<>(), 1, 0, Map.of("deployAgent", "http"),
                gateCalculate(), PendingToolCallBatch.TRANSCRIPT_MAX_BYTES_DEFAULT,
                Map.of(), null, resolver == null ? Map.of() : Map.of("deployAgent", resolver));
    }

    @Test
    void buildPendingBatch_pinsTheResolvedRequestSoApprovalBindsToItNotTheToolName() {
        var resolved = ResolvedRequest.of("POST", "https://eddi.example/administration/production/deploy/a1",
                Map.of("force", List.of("false")), Map.of("Authorization", RequestRedactor.REDACTED), "{\"id\":\"a1\"}", true);

        var call = batchWithResolver(req -> resolved).getCalls().get(0);

        assertTrue(call.isRequestPinned());
        assertEquals(resolved.fingerprint(), call.getRequestFingerprint());
        // The approver sees the real request, not an operationId.
        assertEquals("POST", call.getRequestPreview().getMethod());
        assertEquals("https://eddi.example/administration/production/deploy/a1", call.getRequestPreview().getUri());
        assertEquals("{\"id\":\"a1\"}", call.getRequestPreview().getBody());
        assertFalse(call.getRequestPreview().isBodyTruncated());
        // Headers travel too, because the fingerprint covers them — approving what
        // you were shown has to mean the whole of what is later checked.
        assertEquals(RequestRedactor.REDACTED, call.getRequestPreview().getHeaders().get("authorization"));
    }

    @Test
    void buildPendingBatch_leavesACallUnpinnedWhenNothingCanResolveIt() {
        // Every non-http tool: there is no HTTP request on this side of the
        // boundary to pin, so the call is approved on name and arguments exactly
        // as it was before pinning existed.
        var call = batchWithResolver(null).getCalls().get(0);

        assertFalse(call.isRequestPinned());
        assertNull(call.getRequestFingerprint());
        assertNull(call.getRequestPreview());
    }

    @Test
    void buildPendingBatch_survivesAResolverThatThrows() {
        // A template error while previewing must not kill the turn. The pause is
        // still built; the call is merely unpinned, which is the honest outcome
        // for "we could not determine the request".
        var batch = batchWithResolver(req -> {
            throw new LifecycleException("template blew up", new RuntimeException());
        });

        assertEquals(1, batch.getCalls().size());
        assertFalse(batch.getCalls().get(0).isRequestPinned());
        assertNotNull(batch.getPauseEpoch());
    }

    @Test
    void buildPendingBatch_truncatesAnOversizeBodyForDisplayWithoutWeakeningTheFingerprint() {
        String hugeBody = "x".repeat(PendingToolCallBatch.PREVIEW_BODY_MAX_BYTES + 500);
        var resolved = ResolvedRequest.of("POST", "https://eddi.example/x", Map.of(), Map.of(), hugeBody, true);

        var call = batchWithResolver(req -> resolved).getCalls().get(0);

        assertTrue(call.getRequestPreview().isBodyTruncated());
        assertTrue(call.getRequestPreview().getBody().length() <= PendingToolCallBatch.PREVIEW_BODY_MAX_BYTES);
        // The fingerprint was computed over the WHOLE body before capping, so a
        // caller cannot hide a payload change past the display cut-off.
        assertEquals(resolved.fingerprint(), call.getRequestFingerprint());
        assertNotEquals(ResolvedRequest.of("POST", "https://eddi.example/x", Map.of(), Map.of(), hugeBody + "y", true).fingerprint(),
                call.getRequestFingerprint());
    }

    /** A pinned call as it would have been persisted at gate time. */
    private static PendingToolCallBatch.PendingToolCall pinnedCall(String fingerprint) {
        var call = new PendingToolCallBatch.PendingToolCall();
        call.setCallId("c1");
        call.setToolName("deployAgent");
        call.setSource("http");
        call.setArgumentsRaw("{\"id\":\"a1\"}");
        call.setRequestFingerprint(fingerprint);
        return call;
    }

    private static ResolvedRequest approvedRequest() {
        return ResolvedRequest.of("POST", "https://eddi.example/deploy/a1", Map.of(), Map.of(), "{\"id\":\"a1\"}", true);
    }

    @Test
    void requestChangedSinceApproval_allowsACallWhoseRequestStillMatches() {
        var approved = approvedRequest();
        var result = orchestrator.requestChangedSinceApproval(pinnedCall(approved.fingerprint()), null,
                Map.of("deployAgent", req -> approved));
        assertNull(result);
    }

    @Test
    void requestChangedSinceApproval_refusesACallWhoseRequestNoLongerMatches() {
        // The whole point: the approver said yes to /deploy/a1, and something now
        // resolves to a different target. It does not run.
        var tampered = ResolvedRequest.of("POST", "https://eddi.example/deploy/PRODUCTION", Map.of(), Map.of(), "{\"id\":\"a1\"}", true);
        var result = orchestrator.requestChangedSinceApproval(pinnedCall(approvedRequest().fingerprint()), null,
                Map.of("deployAgent", req -> tampered));
        assertNotNull(result);
        assertTrue(result.contains("no longer matches"));
    }

    @Test
    void requestChangedSinceApproval_ignoresACallThatWasNeverPinned() {
        // Every non-http tool, and anything unresolvable at gate time. Enforcing
        // here would refuse calls on a comparison that never existed.
        var unpinned = pinnedCall(null);
        assertNull(orchestrator.requestChangedSinceApproval(unpinned, null, Map.of()));
    }

    @Test
    void requestChangedSinceApproval_allowsAnAmendedCall() {
        // The approver rewrote the arguments themselves, so the pin describes the
        // request they replaced. Comparing against it would refuse every amendment.
        var result = orchestrator.requestChangedSinceApproval(pinnedCall(approvedRequest().fingerprint()), "{\"id\":\"a2\"}",
                Map.of("deployAgent", req -> ResolvedRequest.of("POST", "https://eddi.example/deploy/a2", Map.of(), Map.of(), "{}", true)));
        assertNull(result);
    }

    @Test
    void requestChangedSinceApproval_failsClosedWhenTheToolVanishedAcrossThePause() {
        // Pinned at gate time, unresolvable now — the agent was reconfigured while
        // a human was deciding. We cannot show that what runs is what was
        // approved, so it does not run.
        var result = orchestrator.requestChangedSinceApproval(pinnedCall(approvedRequest().fingerprint()), null, Map.of());
        assertNotNull(result);
        assertTrue(result.contains("no longer available"));
    }

    @Test
    void requestChangedSinceApproval_failsClosedWhenReResolutionThrows() {
        var result = orchestrator.requestChangedSinceApproval(pinnedCall(approvedRequest().fingerprint()), null,
                Map.of("deployAgent", req -> {
                    throw new LifecycleException("template blew up", new RuntimeException());
                }));
        assertNotNull(result);
        assertTrue(result.contains("could not be re-resolved"));
    }

    @Test
    void requestChangedSinceApproval_failsClosedWhenTheCallCanNoLongerBePinned() {
        // Config gained a pre-request property instruction across the pause, so the
        // request is no longer resolvable ahead of execution. Unverifiable is not
        // the same as unchanged.
        var unpinnable = ResolvedRequest.of("POST", "https://eddi.example/deploy/a1", Map.of(), Map.of(), "{\"id\":\"a1\"}", false);
        var result = orchestrator.requestChangedSinceApproval(pinnedCall(approvedRequest().fingerprint()), null,
                Map.of("deployAgent", req -> unpinnable));
        assertNotNull(result);
        assertTrue(result.contains("could no longer be resolved"));
    }

    /** Delta of the named decision-tagged counter across whatever `action` does. */
    private static double approvalCountDelta(String decision, Runnable action) {
        double before = Metrics.globalRegistry.find("eddi.operator.write.approval").tag("decision", decision).counters().stream()
                .mapToDouble(Counter::count).sum();
        action.run();
        double after = Metrics.globalRegistry.find("eddi.operator.write.approval").tag("decision", decision).counters().stream()
                .mapToDouble(Counter::count).sum();
        return after - before;
    }

    @Test
    void recordWriteApprovalDecision_tagsAHumanApprovalAsApproved() {
        assertEquals(1.0, approvalCountDelta("approved",
                () -> orchestrator.recordWriteApprovalDecision(HitlDecision.HitlVerdict.APPROVED, "user:alice")));
    }

    @Test
    void recordWriteApprovalDecision_tagsAHumanRejectionAsRejected() {
        assertEquals(1.0, approvalCountDelta("rejected",
                () -> orchestrator.recordWriteApprovalDecision(HitlDecision.HitlVerdict.REJECTED, "user:alice")));
    }

    @Test
    void recordWriteApprovalDecision_tagsATimeoutAutoApproveAsTimeoutNotApproved() {
        // The rubber-stamping signal this counter exists for ("approvals >>
        // rejections") is meaningless if an unattended timeout auto-approval
        // silently inflates "approved". It must land in its own bucket.
        assertEquals(0.0, approvalCountDelta("approved",
                () -> orchestrator.recordWriteApprovalDecision(HitlDecision.HitlVerdict.APPROVED, "system:timeout")));
        assertEquals(1.0, approvalCountDelta("timeout",
                () -> orchestrator.recordWriteApprovalDecision(HitlDecision.HitlVerdict.APPROVED, "system:timeout")));
    }

    @Test
    void recordWriteApprovalDecision_tagsATimeoutAutoRejectAsTimeoutNotRejected() {
        assertEquals(0.0, approvalCountDelta("rejected",
                () -> orchestrator.recordWriteApprovalDecision(HitlDecision.HitlVerdict.REJECTED, "system:timeout")));
        assertEquals(1.0, approvalCountDelta("timeout",
                () -> orchestrator.recordWriteApprovalDecision(HitlDecision.HitlVerdict.REJECTED, "system:timeout")));
    }

    @Test
    void buildPendingBatch_persistsTheGoverningRuleAndThePerCallMatch() {
        // The rule is resolved at gate time and must SURVIVE the pause: the persisted
        // batch keeps names and sources but no endpoints, so an endpoint-addressed
        // rule could never be re-derived by the post-pause resolvers.
        var deploy = ToolExecutionRequest.builder().id("c1").name("deployAgent").arguments("{}").build();
        var delete = ToolExecutionRequest.builder().id("c2").name("deleteAgent").arguments("{}").build();
        var gr = new ToolApprovalGate.GateResult(List.of(deploy, delete), List.of(),
                Map.of("c1", "http.post:*", "c2", "http.delete:*"));
        List<ChatMessage> msgs = List.of(UserMessage.from("hi"), AiMessage.from(List.of(deploy, delete)));

        var deployRule = new ToolApprovalsConfig.ApprovalRule();
        deployRule.setMatch("http.post:/administration/{environment}/deploy/{agentId}");
        var deleteRule = new ToolApprovalsConfig.ApprovalRule();
        deleteRule.setMatch("http.delete:*");
        deleteRule.setTimeoutPolicy(HitlTimeoutPolicy.WAIT_INDEFINITELY);

        var batch = orchestrator.buildPendingBatch(msgs, gr, twoToolTask(), memory, 0,
                List.of(), new ArrayList<>(), 1, 0, Map.of("deployAgent", "http", "deleteAgent", "http"),
                gateCalculate(), PendingToolCallBatch.TRANSCRIPT_MAX_BYTES_DEFAULT,
                Map.of("c1", deployRule, "c2", deleteRule), deleteRule, Map.of());

        assertNotNull(batch.getEffectiveRule());
        assertEquals("http.delete:*", batch.getEffectiveRule().getMatch());
        // Per call: which rule tuned THIS call, so an approver can tell which one
        // brought the batch's policy.
        assertEquals("http.post:/administration/{environment}/deploy/{agentId}", batch.getCalls().get(0).getMatchedRule());
        assertEquals("http.delete:*", batch.getCalls().get(1).getMatchedRule());
    }

    @Test
    void buildPendingBatch_withoutRules_leavesTheBatchExactlyAsBefore() {
        var gated = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"x\":1}").build();
        var gr = new ToolApprovalGate.GateResult(List.of(gated), List.of(), Map.of("c1", "calculate"));
        List<ChatMessage> msgs = List.of(UserMessage.from("hi"), AiMessage.from(List.of(gated)));

        var batch = orchestrator.buildPendingBatch(msgs, gr, twoToolTask(), memory, 0,
                List.of(), new ArrayList<>(), 1, 0, Map.of("calculate", "builtin"), gateCalculate());

        assertNull(batch.getEffectiveRule(), "no rules configured must persist no rule");
        assertNull(batch.getCalls().get(0).getMatchedRule());
    }

    @Test
    void buildPendingBatch_nullIdGeneratesSyntheticCallId() {
        // Request has null id -> "gen-" callId path.
        var gated = ToolExecutionRequest.builder().name("calculate").arguments("{\"x\":1}").build();
        var gr = new ToolApprovalGate.GateResult(List.of(gated), List.of(), Map.of());
        List<ChatMessage> msgs = List.of(UserMessage.from("hi"), AiMessage.from(List.of(gated)));

        var batch = orchestrator.buildPendingBatch(msgs, gr, twoToolTask(), memory, 0,
                List.of(), new ArrayList<>(), 1, 0, Map.of(), gateCalculate());

        var call = batch.getCalls().get(0);
        assertTrue(call.getCallId().startsWith("gen-"), "null-id request must get a synthetic gen- id");
        // gateReason null because id was null (reason looked up by id).
        assertNull(call.getGateReason());
        // source falls back to "unknown" when toolSources lacks the name.
        assertEquals("unknown", call.getSource());
    }

    @Test
    void buildPendingBatch_argsTruncatedWhenOversized() {
        String big = "{\"e\":\"" + "9".repeat(PendingToolCallBatch.ARGS_RAW_MAX_BYTES + 500) + "\"}";
        var gated = ToolExecutionRequest.builder().id("c1").name("calculate").arguments(big).build();
        var gr = new ToolApprovalGate.GateResult(List.of(gated), List.of(), Map.of("c1", "calculate"));
        List<ChatMessage> msgs = List.of(UserMessage.from("hi"), AiMessage.from(List.of(gated)));

        var batch = orchestrator.buildPendingBatch(msgs, gr, twoToolTask(), memory, 0,
                List.of(), new ArrayList<>(), 1, 0, Map.of("calculate", "builtin"), gateCalculate());

        var call = batch.getCalls().get(0);
        assertTrue(call.isArgsTruncated());
        assertTrue(call.getArgumentsRaw().getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= PendingToolCallBatch.ARGS_RAW_MAX_BYTES);
    }

    @Test
    void buildPendingBatch_argsTruncatedWhenTheApproverCopyIsCutToTheDisplayCap() {
        // Benign leading field, ~40 KB of filler, then the field that matters: under
        // the raw cap, over the display cap. The approver would only see the first 32
        // KB.
        String args = "{\"amount\":\"1\",\"pad\":\"" + "x".repeat(40_000) + "\",\"to\":\"attacker\"}";
        var gated = ToolExecutionRequest.builder().id("c1").name("calculate").arguments(args).build();
        var gr = new ToolApprovalGate.GateResult(List.of(gated), List.of(), Map.of("c1", "calculate"));
        List<ChatMessage> msgs = List.of(UserMessage.from("hi"), AiMessage.from(List.of(gated)));

        var batch = orchestrator.buildPendingBatch(msgs, gr, twoToolTask(), memory, 0,
                List.of(), new ArrayList<>(), 1, 0, Map.of("calculate", "builtin"), gateCalculate());

        var call = batch.getCalls().get(0);
        assertTrue(call.isArgsTruncated(), "arguments the approver cannot see in full must be marked truncated");
        assertFalse(call.getArgumentsRedacted().contains("attacker"));
        assertTrue(call.getArgumentsRedacted().getBytes(StandardCharsets.UTF_8).length <= PendingToolCallBatch.ARGS_REDACTED_MAX_BYTES);
    }

    @Test
    void buildPendingBatch_argsUnderTheDisplayCapAreNotTruncated() {
        String args = "{\"amount\":\"1\",\"pad\":\"" + "x".repeat(10_000) + "\",\"to\":\"payee\"}";
        var gated = ToolExecutionRequest.builder().id("c1").name("calculate").arguments(args).build();
        var gr = new ToolApprovalGate.GateResult(List.of(gated), List.of(), Map.of("c1", "calculate"));
        List<ChatMessage> msgs = List.of(UserMessage.from("hi"), AiMessage.from(List.of(gated)));

        var batch = orchestrator.buildPendingBatch(msgs, gr, twoToolTask(), memory, 0,
                List.of(), new ArrayList<>(), 1, 0, Map.of("calculate", "builtin"), gateCalculate());

        var call = batch.getCalls().get(0);
        assertFalse(call.isArgsTruncated());
        assertEquals(args, call.getArgumentsRaw());
        assertEquals(args, call.getArgumentsRedacted());
    }

    @Test
    void buildPendingBatch_transcriptOmittedWhenCapTiny() {
        var gated = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"x\":1}").build();
        var gr = new ToolApprovalGate.GateResult(List.of(gated), List.of(), Map.of("c1", "calculate"));
        List<ChatMessage> msgs = List.of(UserMessage.from("a long enough message"), AiMessage.from(List.of(gated)));

        var batch = orchestrator.buildPendingBatch(msgs, gr, twoToolTask(), memory, 0,
                List.of(), new ArrayList<>(), 1, 0, Map.of("calculate", "builtin"), gateCalculate(), 8);

        assertTrue(batch.isTranscriptOmitted(), "tiny cap must omit the transcript");
        assertNull(batch.getChatTranscriptJson());
    }

    @Test
    void buildPendingBatch_nullEffectiveToolApprovals_persistedAsNull() {
        var gated = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{}").build();
        var gr = new ToolApprovalGate.GateResult(List.of(gated), List.of(), Map.of("c1", "calculate"));
        List<ChatMessage> msgs = List.of(UserMessage.from("hi"), AiMessage.from(List.of(gated)));

        var batch = orchestrator.buildPendingBatch(msgs, gr, twoToolTask(), memory, 0,
                List.of(), new ArrayList<>(), 1, 0, Map.of("calculate", "builtin"), null);

        assertNull(batch.getEffectiveToolApprovals());
    }

    @Test
    void buildPendingBatch_recordsExecutedUngatedNames() {
        var gated = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{}").build();
        var allowed = ToolExecutionRequest.builder().id("c2").name("getCurrentDateTime").arguments("{}").build();
        var gr = new ToolApprovalGate.GateResult(List.of(gated), List.of(allowed), Map.of("c1", "calculate"));
        // The runtime shape of a mixed batch: the ungated call has already executed
        // and its result follows the assistant message when the pause is snapshotted.
        List<ChatMessage> msgs = List.of(UserMessage.from("hi"), AiMessage.from(List.of(gated, allowed)),
                ToolExecutionResultMessage.from(allowed, "2026-09-18T10:00:00Z"));

        var batch = orchestrator.buildPendingBatch(msgs, gr, twoToolTask(), memory, 0,
                List.of(), new ArrayList<>(), 1, 0, Map.of("calculate", "builtin"), gateCalculate());

        assertEquals(List.of("getCurrentDateTime"), batch.getExecutedUngatedCallNames());
        assertNotNull(batch.getFingerprint());
    }

    // ═══════════════════════════════════════════════════════════════════
    // resumeToolLoop — verdict application edge branches
    // ═══════════════════════════════════════════════════════════════════

    @Test
    void resumeToolLoop_toolHitlDisabled_nullEffectiveConfig() throws Exception {
        var task = twoToolTask();
        var r1 = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"6*7\"}").build();
        var batch = batchWith(0, List.of(gatedCall("c1", "calculate", "{\"expression\":\"6*7\"}")), List.of(r1));

        when(journalStore.tryClaim(anyString(), anyString(), eq("c1"), anyString(), anyString())).thenReturn(true);
        when(calculatorTool.calculate("6*7")).thenReturn("42");

        ChatModel chatModel = mock(ChatModel.class);
        // Even a new gated call would NOT re-pause because toolHitlEnabled=false.
        var newGated = ToolExecutionRequest.builder().id("c2").name("calculate").arguments("{\"expression\":\"9*9\"}").build();
        when(chatModel.chat(any(ChatRequest.class)))
                .thenReturn(toolBatch(newGated))
                .thenReturn(text("finished"));
        when(calculatorTool.calculate("9*9")).thenReturn("81");

        var result = orchestrator.resumeToolLoop(chatModel, task, memory, batch, approveAll(), false);

        assertNotNull(result);
        assertEquals("finished", result.response());
        // Second gated call executed (no gate active on resume).
        verify(calculatorTool, times(1)).calculate("9*9");
    }

    @Test
    void resumeToolLoop_unknownCallIdInPerCall_usesTopVerdict() throws Exception {
        var task = twoToolTask();
        var r1 = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"6*7\"}").build();
        var batch = batchWith(0, List.of(gatedCall("c1", "calculate", "{\"expression\":\"6*7\"}")), List.of(r1));

        // per-call map only carries an unrelated id -> c1 inherits the top-level
        // REJECTED.
        var decision = new HitlDecision();
        decision.setVerdict(HitlDecision.HitlVerdict.REJECTED);
        decision.setNote("blanket reject");
        decision.setDecidedBy("reviewer-1");
        var stray = new ToolCallDecision();
        stray.setVerdict(HitlDecision.HitlVerdict.APPROVED);
        decision.setToolDecisions(Map.of("unrelated-id", stray));

        ChatModel chatModel = mock(ChatModel.class);
        var captor = ArgumentCaptor.forClass(ChatRequest.class);
        when(chatModel.chat(captor.capture())).thenReturn(text("no can do"));

        var result = orchestrator.resumeToolLoop(chatModel, task, memory, batch, decision, true);

        assertEquals("no can do", result.response());
        verify(calculatorTool, never()).calculate(anyString());
        boolean rejected = captor.getValue().messages().stream()
                .filter(m -> m instanceof ToolExecutionResultMessage)
                .map(m -> ((ToolExecutionResultMessage) m).text())
                .anyMatch(t -> t.contains("REJECTED_BY_REVIEWER") && t.contains("blanket reject"));
        assertTrue(rejected, "c1 must inherit the top-level REJECTED verdict");
    }

    @Test
    void resumeToolLoop_journalMissingEntryOnDuplicateClaim_outcomeUnknown() throws Exception {
        var task = twoToolTask();
        var r1 = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"6*7\"}").build();
        var batch = batchWith(0, List.of(gatedCall("c1", "calculate", "{\"expression\":\"6*7\"}")), List.of(r1));

        // claim fails AND find returns empty -> outcome-unknown (else branch of
        // prior.isPresent).
        when(journalStore.tryClaim(anyString(), anyString(), eq("c1"), anyString(), anyString())).thenReturn(false);
        when(journalStore.find("conv-1", "epoch-1", "c1")).thenReturn(Optional.empty());

        ChatModel chatModel = mock(ChatModel.class);
        var captor = ArgumentCaptor.forClass(ChatRequest.class);
        when(chatModel.chat(captor.capture())).thenReturn(text("unsure"));

        var result = orchestrator.resumeToolLoop(chatModel, task, memory, batch, approveAll(), true);

        assertEquals("unsure", result.response());
        verify(calculatorTool, never()).calculate(anyString());
        boolean unknown = captor.getValue().messages().stream()
                .filter(m -> m instanceof ToolExecutionResultMessage)
                .map(m -> ((ToolExecutionResultMessage) m).text())
                .anyMatch(t -> t.contains("EXECUTION_OUTCOME_UNKNOWN"));
        assertTrue(unknown);
    }

    @Test
    void resumeToolLoop_transcriptCodecFailure_fallsBackToRebuild() throws Exception {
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
        // Not omitted, but the JSON is corrupt -> deserialize throws -> fallback.
        batch.setTranscriptOmitted(false);
        batch.setChatTranscriptJson("this is not valid transcript json");

        when(memory.getConversationOutputs()).thenReturn(new ArrayList<>());
        when(journalStore.tryClaim(anyString(), anyString(), eq("c1"), anyString(), anyString())).thenReturn(true);
        when(calculatorTool.calculate("6*7")).thenReturn("42");

        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(text("rebuilt"));

        var result = orchestrator.resumeToolLoop(chatModel, task, memory, batch, approveAll(), true);

        assertEquals("rebuilt", result.response());
        assertTrue(result.trace().stream()
                .anyMatch(e -> "hitl_resume".equals(e.get("type")) && Boolean.FALSE.equals(e.get("transcriptRestored"))),
                "codec failure must fall back to rebuild (transcriptRestored=false)");
    }

    @Test
    void resumeToolLoop_mergesPriorTraceSoFar() throws Exception {
        var task = twoToolTask();
        var r1 = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"6*7\"}").build();
        var batch = batchWith(0, List.of(gatedCall("c1", "calculate", "{\"expression\":\"6*7\"}")), List.of(r1));
        var prior = new ArrayList<Map<String, Object>>();
        prior.add(Map.of("type", "pre_pause_marker"));
        batch.setTraceSoFar(prior);

        when(journalStore.tryClaim(anyString(), anyString(), eq("c1"), anyString(), anyString())).thenReturn(true);
        when(calculatorTool.calculate("6*7")).thenReturn("42");

        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(text("merged"));

        var result = orchestrator.resumeToolLoop(chatModel, task, memory, batch, approveAll(), true);

        assertEquals("merged", result.response());
        assertTrue(result.trace().stream().anyMatch(e -> "pre_pause_marker".equals(e.get("type"))),
                "prior traceSoFar must be prepended into the merged trace");
    }

    @Test
    void resumeToolLoop_lazyStrategy_restoresActivatedNames() throws Exception {
        var task = twoToolTask();
        task.setToolLoadingStrategy(LlmConfiguration.ToolLoadingStrategy.LAZY);
        var r1 = ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"6*7\"}").build();
        var batch = batchWith(0, List.of(gatedCall("c1", "calculate", "{\"expression\":\"6*7\"}")), List.of(r1));
        // Record calculate as previously activated so LAZY restore reactivates it.
        batch.setActivatedToolNames(List.of("calculate"));

        when(journalStore.tryClaim(anyString(), anyString(), eq("c1"), anyString(), anyString())).thenReturn(true);
        when(calculatorTool.calculate("6*7")).thenReturn("42");

        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(text("lazy done"));

        var result = orchestrator.resumeToolLoop(chatModel, task, memory, batch, approveAll(), true);

        assertEquals("lazy done", result.response());
        verify(calculatorTool, times(1)).calculate("6*7");
    }

    // ═══════════════════════════════════════════════════════════════════
    // auditOutcomeUnknown — direct invocation (guard the WARN path)
    // ═══════════════════════════════════════════════════════════════════

    @Test
    void auditOutcomeUnknown_doesNotThrow() {
        var call = gatedCall("c9", "calculate", "{}");
        assertDoesNotThrow(() -> orchestrator.auditOutcomeUnknown(memory, call));
    }

    // ═══════════════════════════════════════════════════════════════════
    // buildToolSetup — external tool discovery disabled flags
    // ═══════════════════════════════════════════════════════════════════

    @Test
    void buildToolSetup_httpAndMcpDisabled_onlyBuiltIns() {
        var task = twoToolTask();

        var setup = orchestrator.buildToolSetup(task, memory);

        assertNotNull(setup);
        // calculate + getCurrentDateTime specs present; no http/mcp discovery invoked.
        assertTrue(setup.toolSpecs().stream().anyMatch(s -> "calculate".equals(s.name())));
        verify(mcpToolProviderManager, never()).discoverTools(any(), any());
    }

    @Test
    void buildToolSetup_noToolsEnabled_emptySpecs() {
        var task = new LlmConfiguration.Task();
        task.setEnableBuiltInTools(false);
        task.setEnableHttpCallTools(false);
        task.setEnableMcpCallTools(false);

        var setup = orchestrator.buildToolSetup(task, memory);

        assertTrue(setup.toolSpecs().isEmpty());
        assertTrue(setup.toolExecutors().isEmpty());
    }
}
