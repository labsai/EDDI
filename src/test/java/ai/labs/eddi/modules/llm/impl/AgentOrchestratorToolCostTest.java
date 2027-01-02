/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.shared.RetryConfiguration;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.hitl.tools.IHitlToolJournalStore;
import ai.labs.eddi.engine.lifecycle.exceptions.LifecycleException;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IMemoryItemConverter;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import ai.labs.eddi.engine.tenancy.model.QuotaCheckResult;
import ai.labs.eddi.modules.apicalls.impl.IApiCallExecutor;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.tools.ToolCacheService;
import ai.labs.eddi.modules.llm.tools.ToolCostTracker;
import ai.labs.eddi.modules.llm.tools.ToolExecutionService;
import ai.labs.eddi.modules.llm.tools.ToolRateLimiter;
import ai.labs.eddi.modules.llm.tools.impl.*;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.ChatResponseMetadata;
import dev.langchain4j.model.output.TokenUsage;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * End-to-end cost accounting through the real dispatch loop, with a REAL
 * {@link ToolCostTracker} and a REAL {@link ToolExecutionService} rather than
 * mocks.
 *
 * <p>
 * This is the only test in the suite that can prove
 * {@code maxBudgetPerConversation} is capable of binding at all. Every existing
 * budget test stubs {@code isWithinBudget} to return {@code false} on a mock,
 * so the refusal it observes comes from the stub — it would pass just as
 * happily against the shipped behaviour, in which every built-in priced at
 * $0.00 and no amount of tool calling could ever move the conversation total
 * off zero.
 * </p>
 */
@DisplayName("AgentOrchestrator — real tool cost accounting")
class AgentOrchestratorToolCostTest {

    private static final String CONVERSATION_ID = "conv-cost";

    /** WebSearchTool#searchWeb costs $0.001 per call under the websearch slug. */
    private static final double SEARCH_PRICE = 0.001;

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
    private IHitlToolJournalStore journalStore;
    @Mock
    private IConversationMemory memory;
    @Mock
    private IConversationMemory.IWritableConversationStep currentStep;

    private ToolCostTracker costTracker;
    private ToolExecutionService toolExecutionService;
    private AgentOrchestrator orchestrator;

    @BeforeEach
    void setUp() throws Exception {
        MockitoAnnotations.openMocks(this);

        // Real cost/rate-limit machinery; only the cache is stubbed out (it needs an
        // ICacheFactory and contributes nothing to pricing).
        costTracker = new ToolCostTracker();
        setField(costTracker, "meterRegistry", new SimpleMeterRegistry());
        costTracker.init();

        ToolRateLimiter rateLimiter = new ToolRateLimiter();
        setField(rateLimiter, "meterRegistry", new SimpleMeterRegistry());
        rateLimiter.init();

        ToolCacheService cacheService = mock(ToolCacheService.class);
        lenient().when(cacheService.get(anyString(), anyString(), anyString())).thenReturn(null);

        toolExecutionService = new ToolExecutionService();
        setField(toolExecutionService, "cacheService", cacheService);
        setField(toolExecutionService, "rateLimiter", rateLimiter);
        setField(toolExecutionService, "costTracker", costTracker);
        setField(toolExecutionService, "meterRegistry", new SimpleMeterRegistry());
        toolExecutionService.init();

        orchestrator = new AgentOrchestrator(
                calculatorTool, dateTimeTool, webSearchTool, dataFormatterTool,
                webScraperTool, textSummarizerTool, pdfReaderTool, weatherTool,
                fetchToolResponsePageTool,
                toolExecutionService, mcpToolProviderManager, a2aToolProviderManager,
                restWorkflowStore, resourceClientLibrary,
                apiCallExecutor, jsonSerialization, memoryItemConverter,
                userMemoryStore, toolResponseTruncator, tenantQuotaService,
                null,
                null, null, null, null, null,
                journalStore, new ConversationHistoryBuilder(), new TokenCounterFactory());

        lenient().when(memory.getConversationId()).thenReturn(CONVERSATION_ID);
        lenient().when(memory.getCurrentStep()).thenReturn(currentStep);
        lenient().when(toolResponseTruncator.truncateIfNeeded(any(), anyString(), anyString(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> inv.getArgument(2));
        lenient().when(tenantQuotaService.getDefaultTenantId()).thenReturn("t");
        lenient().when(tenantQuotaService.checkCostBudget(any(), anyDouble()))
                .thenReturn(QuotaCheckResult.OK);
        lenient().when(webSearchTool.searchWeb("eddi", 3)).thenReturn("hits");
    }

    private static void setField(Object target, String fieldName, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(target, value);
    }

    private LlmConfiguration.Task webSearchTask() {
        var task = new LlmConfiguration.Task();
        task.setId("llmTask-cost");
        task.setEnableBuiltInTools(true);
        task.setBuiltInToolsWhitelist(List.of("websearch"));
        task.setEnableHttpCallTools(false);
        task.setEnableMcpCallTools(false);
        return task;
    }

    private static ToolExecutionRequest searchRequest() {
        return ToolExecutionRequest.builder().id("c1").name("searchWeb")
                .arguments("{\"query\":\"eddi\",\"maxResults\":3}").build();
    }

    private static ChatResponse toolBatch() {
        return ChatResponse.builder().aiMessage(AiMessage.from(searchRequest())).build();
    }

    private static ChatResponse text(String t) {
        return ChatResponse.builder().aiMessage(AiMessage.from(t)).build();
    }

    /**
     * The core regression. Before the canonical-name fix this assertion read
     * {@code 0.0} no matter how many searches ran, because the price table is keyed
     * on {@code websearch} while the live path only ever passed {@code searchWeb}.
     */
    @Test
    @DisplayName("priced built-in calls accumulate a non-zero conversation cost")
    void pricedToolCallsAccumulateCost() throws Exception {
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class)))
                .thenReturn(toolBatch())
                .thenReturn(toolBatch())
                .thenReturn(toolBatch())
                .thenReturn(text("done"));

        var result = orchestrator.executeIfToolsEnabled(chatModel, "sys", List.of(UserMessage.from("hi")),
                webSearchTask(), memory);

        assertEquals("done", result.response());
        verify(webSearchTool, times(3)).searchWeb("eddi", 3);

        var conversationCosts = costTracker.getConversationCosts(CONVERSATION_ID);
        assertNotNull(conversationCosts, "three priced tool calls must have produced a conversation cost entry");
        assertTrue(conversationCosts.getTotalCost() > 0.0,
                "a conversation total of exactly 0.0 means every built-in still prices as an unknown tool, "
                        + "and maxBudgetPerConversation can never bind");
        assertEquals(3 * SEARCH_PRICE, conversationCosts.getTotalCost(), 1e-9);
    }

    /**
     * With real prices flowing, the ceiling finally does something.
     * {@code isWithinBudget} uses {@code <=} and is checked BEFORE the call, so the
     * crossing call is allowed and the next one is refused: $0.0015 admits two
     * $0.001 searches and blocks the third.
     */
    @Test
    @DisplayName("enforceBudget stops tool calls once the accumulated real cost passes the ceiling")
    void enforcedBudgetBlocksOnRealAccumulatedCost() throws Exception {
        var task = webSearchTask();
        task.setMaxBudgetPerConversation(0.0015);
        task.setEnforceBudget(true);
        task.setMaxToolIterations(5);

        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(toolBatch());

        var result = orchestrator.executeIfToolsEnabled(chatModel, "sys", List.of(UserMessage.from("hi")), task, memory);

        assertNotNull(result);
        verify(webSearchTool, times(2)).searchWeb("eddi", 3);
        assertEquals(2 * SEARCH_PRICE, costTracker.getConversationCosts(CONVERSATION_ID).getTotalCost(), 1e-9);
        assertTrue(result.trace().stream()
                .anyMatch(e -> "tool_error".equals(e.get("type"))
                        && String.valueOf(e.get("error")).contains("Budget exceeded")),
                "the third call must be refused by the accumulated cost, not by a stub");
    }

    /**
     * M8: the same ceiling with no {@code enforceBudget} is enforced, against real
     * accumulated cost — enforcement is the default and {@code false} is the
     * opt-out. (Until 6.6.0 this test pinned the opposite: an unflagged ceiling
     * refused nothing, so every stored ceiling was advisory.)
     */
    @Test
    @DisplayName("a ceiling with no enforceBudget flag is enforced by default")
    void ceilingWithoutFlagIsEnforced() throws Exception {
        var task = webSearchTask();
        task.setMaxBudgetPerConversation(0.0015);
        task.setMaxToolIterations(5);
        // deliberately no setEnforceBudget(...)

        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(toolBatch());

        var result = orchestrator.executeIfToolsEnabled(chatModel, "sys", List.of(UserMessage.from("hi")), task, memory);

        assertNotNull(result);
        verify(webSearchTool, times(2)).searchWeb("eddi", 3);
        assertTrue(result.trace().stream()
                .anyMatch(e -> "tool_error".equals(e.get("type"))
                        && String.valueOf(e.get("error")).contains("Budget exceeded")),
                "an unflagged ceiling must refuse the third call — enforcement is the default");
    }

    /**
     * Same ceiling, same spend, {@code enforceBudget: false} — every call runs.
     * Explicitly opting out must behave identically to leaving the flag unset.
     */
    @Test
    @DisplayName("enforceBudget:false makes the same ceiling refuse nothing")
    void explicitlyUnenforcedBudgetRefusesNothing() throws Exception {
        var task = webSearchTask();
        task.setMaxBudgetPerConversation(0.0015);
        task.setEnforceBudget(false);
        task.setMaxToolIterations(5);

        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(toolBatch());

        var result = orchestrator.executeIfToolsEnabled(chatModel, "sys", List.of(UserMessage.from("hi")), task, memory);

        assertNotNull(result);
        verify(webSearchTool, times(5)).searchWeb("eddi", 3);
        assertTrue(result.trace().stream()
                .noneMatch(e -> String.valueOf(e.get("error")).contains("Budget exceeded")),
                "an explicitly unenforced ceiling must never refuse a call, however far the real cost exceeds it");
    }

    /**
     * {@code toolPricing} is keyed on the same slugs as
     * {@code builtInToolsWhitelist}, and it reaches the tracker through the same
     * canonical resolution as the default table.
     */
    @Test
    @DisplayName("a toolPricing override changes the accumulated cost")
    void toolPricingOverrideChangesAccumulatedCost() throws Exception {
        var task = webSearchTask();
        task.setToolPricing(Map.of("websearch", 0.05));

        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class)))
                .thenReturn(toolBatch())
                .thenReturn(text("done"));

        orchestrator.executeIfToolsEnabled(chatModel, "sys", List.of(UserMessage.from("hi")), task, memory);

        assertEquals(0.05, costTracker.getConversationCosts(CONVERSATION_ID).getTotalCost(), 1e-9);
    }

    /**
     * The audit ledger's dollar figure is assembled from this metadata key. It has
     * to be the cost THIS model call added, not the conversation running total —
     * otherwise a turn with several LLM tasks bills the earlier tasks' tools again
     * on every later one.
     */
    @Test
    @DisplayName("responseMetadata carries the tool-cost delta of this call, not the conversation total")
    void responseMetadataCarriesToolCostDelta() throws Exception {
        ChatModel firstCall = mock(ChatModel.class);
        when(firstCall.chat(any(ChatRequest.class)))
                .thenReturn(toolBatch())
                .thenReturn(toolBatch())
                .thenReturn(text("done"));

        var first = orchestrator.executeIfToolsEnabled(firstCall, "sys", List.of(UserMessage.from("hi")),
                webSearchTask(), memory);
        assertEquals(2 * SEARCH_PRICE, (Double) first.responseMetadata().get("toolCostUsd"), 1e-9);

        // Second call on the SAME conversation: the tracker total is now 3 searches,
        // but this call only added one.
        ChatModel secondCall = mock(ChatModel.class);
        when(secondCall.chat(any(ChatRequest.class)))
                .thenReturn(toolBatch())
                .thenReturn(text("done"));

        var second = orchestrator.executeIfToolsEnabled(secondCall, "sys", List.of(UserMessage.from("hi")),
                webSearchTask(), memory);
        assertEquals(3 * SEARCH_PRICE, costTracker.getConversationCosts(CONVERSATION_ID).getTotalCost(), 1e-9);
        assertEquals(SEARCH_PRICE, (Double) second.responseMetadata().get("toolCostUsd"), 1e-9);
    }

    @Test
    @DisplayName("toolCostUsd is 0.0 when the conversation was never cost-tracked")
    void toolCostDeltaIsZeroWhenNothingTracked() throws Exception {
        // Tools are offered but the model never calls one, so ToolCostTracker has no
        // entry for this conversation and getConversationCosts returns null.
        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(text("done"));

        var result = orchestrator.executeIfToolsEnabled(chatModel, "sys", List.of(UserMessage.from("hi")),
                webSearchTask(), memory);

        assertNotNull(result);
        assertEquals(0.0, (Double) result.responseMetadata().get("toolCostUsd"), 1e-9);
    }

    /**
     * A retry resends only the model request that failed. The tokens of the failed
     * request were never reported (it threw), so the total is exactly the
     * successful calls' tokens — neither the tool round that already succeeded
     * twice, nor a phantom for the failed attempt.
     */
    @Test
    @DisplayName("a retried model call reports each successful call's tokens exactly once")
    void retriedModelCallDoesNotDoubleCountTokens() throws Exception {
        var task = webSearchTask();
        var retry = new RetryConfiguration();
        retry.setMaxAttempts(2);
        retry.setBackoffDelayMs(1L);
        task.setRetry(retry);

        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class)))
                // iteration 0: one accounted model call that asks for a tool
                .thenReturn(usage(toolBatch(), 10, 20, 30))
                // iteration 1: a retryable failure ...
                .thenThrow(new RuntimeException("rate limit exceeded"))
                // ... and the retry of THAT request answers
                .thenReturn(usage(text("done"), 1, 2, 3));

        var result = orchestrator.executeIfToolsEnabled(chatModel, "sys", List.of(UserMessage.from("hi")), task, memory);

        assertEquals("done", result.response());
        @SuppressWarnings("unchecked")
        var tokenUsage = (Map<String, Object>) result.responseMetadata().get("tokenUsage");
        assertNotNull(tokenUsage);
        assertEquals(11, tokenUsage.get("inputTokens"));
        assertEquals(22, tokenUsage.get("outputTokens"));
        assertEquals(33, tokenUsage.get("totalTokens"));
    }

    /**
     * H11a. The retry used to wrap the whole tool loop, so a retryable failure on a
     * LATER model call restarted from the initial messages and re-executed every
     * tool the earlier iterations had already run. With the cache off — the
     * deployment where nothing masks it — that was a second real call and a second
     * charge. Now only the failed request is resent, with the tool result already
     * in its transcript.
     */
    @Test
    @DisplayName("a retryable failure after a tool ran does not execute or charge that tool again")
    void retryAfterToolRunDoesNotReplayTheTool() throws Exception {
        var task = webSearchTask();
        task.setEnableToolCaching(false);
        var retry = new RetryConfiguration();
        retry.setMaxAttempts(3);
        retry.setBackoffDelayMs(1L);
        task.setRetry(retry);

        ChatModel chatModel = mock(ChatModel.class);
        List<List<ChatMessage>> seen = new ArrayList<>();
        int[] failuresLeft = {2};
        // A model that behaves like a real one: asked from the user message, it
        // calls the tool; shown the tool result, it answers. The first two requests
        // that carry the result fail transiently. A whole-turn retry would restart
        // from the user message, get the tool call again and run it a second time.
        when(chatModel.chat(any(ChatRequest.class))).thenAnswer(inv -> {
            List<ChatMessage> sent = ((ChatRequest) inv.getArgument(0)).messages();
            seen.add(List.copyOf(sent));
            if (!(sent.getLast() instanceof ToolExecutionResultMessage)) {
                return toolBatch();
            }
            if (failuresLeft[0]-- > 0) {
                throw new RuntimeException("503 service unavailable");
            }
            return text("done");
        });

        var result = orchestrator.executeIfToolsEnabled(chatModel, "sys", List.of(UserMessage.from("hi")), task, memory);

        assertEquals("done", result.response());
        verify(webSearchTool, times(1)).searchWeb("eddi", 3);
        assertEquals(SEARCH_PRICE, costTracker.getConversationCosts(CONVERSATION_ID).getTotalCost(), 1e-9);
        assertEquals(1, result.trace().stream().filter(e -> "tool_call".equals(e.get("type"))).count(),
                "the trace must record the one real call, not a replay");
        // Every retry resent the transcript WITH the tool result, not the initial
        // messages.
        assertEquals(4, seen.size());
        for (int i = 1; i < 4; i++) {
            assertTrue(seen.get(i).get(seen.get(i).size() - 1) instanceof ToolExecutionResultMessage,
                    "request " + i + " must continue from the tool result");
        }
    }

    /**
     * Retries exhausted: the turn fails with the same message shape as before, and
     * the tool that ran is still not replayed.
     */
    @Test
    @DisplayName("exhausted retries fail the turn without replaying earlier tools")
    void exhaustedRetriesFailWithoutReplay() {
        var task = webSearchTask();
        task.setEnableToolCaching(false);
        var retry = new RetryConfiguration();
        retry.setMaxAttempts(2);
        retry.setBackoffDelayMs(1L);
        task.setRetry(retry);

        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class)))
                .thenReturn(toolBatch())
                .thenThrow(new RuntimeException("rate limit exceeded"));

        var ex = assertThrows(LifecycleException.class,
                () -> orchestrator.executeIfToolsEnabled(chatModel, "sys", List.of(UserMessage.from("hi")), task, memory));

        assertTrue(ex.getMessage().contains("Agent execution failed"), ex.getMessage());
        verify(webSearchTool, times(1)).searchWeb("eddi", 3);
        verify(chatModel, times(3)).chat(any(ChatRequest.class));
    }

    private static ChatResponse usage(ChatResponse response, int in, int out, int total) {
        return ChatResponse.builder().aiMessage(response.aiMessage())
                .metadata(ChatResponseMetadata.builder().tokenUsage(new TokenUsage(in, out, total)).build())
                .build();
    }

    @Test
    @DisplayName("a stored toolPricing value above the maximum is charged at the maximum, never as written and never as free")
    void toolPricingAboveTheMaximumIsClamped() throws Exception {
        var task = webSearchTask();
        task.setToolPricing(Map.of("websearch", 1e12));

        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class)))
                .thenReturn(toolBatch())
                .thenReturn(text("done"));

        orchestrator.executeIfToolsEnabled(chatModel, "sys", List.of(UserMessage.from("hi")), task, memory);

        var costs = costTracker.getConversationCosts(CONVERSATION_ID);
        assertEquals(100.0 * costs.getToolCallCount(), costs.getTotalCost(), 1e-9);
        assertTrue(costs.getToolCallCount() > 0);
    }

    /**
     * An operator-supplied negative price must not credit the conversation — that
     * would make any budget ceiling unreachable by design.
     */
    @Test
    @DisplayName("a negative toolPricing value is clamped rather than credited")
    void negativeToolPricingIsClamped() throws Exception {
        var task = webSearchTask();
        task.setToolPricing(Map.of("websearch", -1.0));

        ChatModel chatModel = mock(ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class)))
                .thenReturn(toolBatch())
                .thenReturn(text("done"));

        orchestrator.executeIfToolsEnabled(chatModel, "sys", List.of(UserMessage.from("hi")), task, memory);

        assertEquals(0.0, costTracker.getConversationCosts(CONVERSATION_ID).getTotalCost(), 1e-9);
    }
}
