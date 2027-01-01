/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.pricing.ModelPriceCatalogs;
import ai.labs.eddi.engine.pricing.PriceCatalogSnapshot;
import ai.labs.eddi.engine.pricing.model.UnpricedPolicy;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.shared.RetryConfiguration;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.engine.hitl.tools.ToolApprovalRequiredException;
import ai.labs.eddi.engine.lifecycle.exceptions.LifecycleException;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.IDataFactory;
import ai.labs.eddi.engine.memory.IMemoryItemConverter;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.ConversationProperties;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.tenancy.ITenantQuotaStore;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import ai.labs.eddi.engine.tenancy.model.QuotaCheckResult;
import ai.labs.eddi.modules.apicalls.impl.IApiCallExecutor;
import ai.labs.eddi.modules.apicalls.impl.PrePostUtils;
import ai.labs.eddi.modules.llm.guardrails.GuardrailService;
import ai.labs.eddi.modules.llm.guardrails.impl.JsonObjectGuardrail;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.GuardrailConfig;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.ResponseValidation;
import ai.labs.eddi.modules.templating.ITemplatingEngine;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.function.Predicate;

import static org.mockito.ArgumentMatchers.anyDouble;
import static ai.labs.eddi.engine.memory.MemoryKeys.ACTIONS;
import static ai.labs.eddi.engine.memory.MemoryKeys.AUDIT_COST;
import static ai.labs.eddi.engine.memory.MemoryKeys.AUDIT_TOKEN_USAGE;
import static ai.labs.eddi.engine.memory.MemoryKeys.LLM_SPEND_REFUSED_PREFIX;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.doubleThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.MockitoAnnotations.openMocks;

/**
 * The pre-model-call spend gate ({@link LlmSpendGate}) through the whole LLM
 * task, and the cost evidence the tenant budget charges.
 */
@DisplayName("LlmTask — spend gate")
class LlmTaskSpendGateTest {

    private static final String AGENT = "aaaaaaaaaaaaaaaaaaaaaaaa";

    @Mock
    private IResourceClientLibrary resourceClientLibrary;
    @Mock
    private IDataFactory dataFactory;
    @Mock
    private IMemoryItemConverter memoryItemConverter;
    @Mock
    private ITemplatingEngine templatingEngine;
    @Mock
    private PrePostUtils prePostUtils;
    @Mock
    private ChatModelRegistry chatModelRegistry;
    @Mock
    private RagContextProvider ragContextProvider;
    @Mock
    private PromptSnippetService promptSnippetService;
    @Mock
    private GlobalVariableResolver globalVariableResolver;
    @Mock
    private ConversationSummarizer conversationSummarizer;
    @Mock
    private CounterweightService counterweightService;
    @Mock
    private IdentityMaskingService identityMaskingService;
    @Mock
    private AgentOrchestrator agentOrchestrator;
    @Mock
    private IConversationMemory memory;
    @Mock
    private IWritableConversationStep currentStep;

    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
    private final Map<String, Object> templateData = new HashMap<>();
    private TenantQuotaService tenantQuotaService;
    private LlmTask llmTask;

    @BeforeEach
    void setUp() throws Exception {
        openMocks(this);
        lenient().when(promptSnippetService.getAll()).thenReturn(Map.of());
        lenient().when(promptSnippetService.getForAgent(any())).thenReturn(Map.of());
        lenient().when(globalVariableResolver.getTemplateData()).thenReturn(Map.of());
        lenient().when(globalVariableResolver.resolveValue(anyString())).thenAnswer(inv -> inv.getArgument(0));
        lenient().when(counterweightService.apply(anyString(), any(), any(), any())).thenAnswer(inv -> inv.getArgument(0));
        lenient().when(identityMaskingService.apply(anyString(), any())).thenAnswer(inv -> inv.getArgument(0));
        lenient().when(dataFactory.createData(anyString(), any())).thenAnswer(inv -> {
            IData<?> d = mock(IData.class);
            lenient().when(d.getResult()).thenAnswer(x -> inv.getArgument(1));
            return d;
        });
        lenient().when(memory.getCurrentStep()).thenReturn(currentStep);
        lenient().when(memory.getAgentId()).thenReturn(AGENT);
        lenient().when(memory.getAgentVersion()).thenReturn(3);
        var actionData = mock(IData.class);
        lenient().when(currentStep.getLatestData(ACTIONS)).thenReturn(actionData);
        lenient().when(actionData.getResult()).thenReturn(List.of("action1"));
        lenient().when(memoryItemConverter.convert(memory)).thenReturn(templateData);
        lenient().when(templatingEngine.processTemplate(anyString(), any())).thenAnswer(inv -> inv.getArgument(0));
        var inputData = mock(IData.class);
        lenient().when(currentStep.getLatestData("input")).thenReturn(inputData);
        lenient().when(inputData.getResult()).thenReturn("question");
        lenient().when(memory.getConversationProperties()).thenReturn(new ConversationProperties(memory));
        var output = new ConversationOutput();
        output.put("input", "question");
        lenient().when(memory.getConversationOutputs()).thenReturn(List.of(output));

        llmTask = new LlmTask(resourceClientLibrary, dataFactory, memoryItemConverter, templatingEngine, new JsonSerialization(new ObjectMapper()),
                prePostUtils, chatModelRegistry, mock(IApiCallExecutor.class), mock(IAgentStore.class), mock(IWorkflowStore.class),
                ragContextProvider, new TokenCounterFactory(), conversationSummarizer, promptSnippetService, globalVariableResolver,
                counterweightService, identityMaskingService, agentOrchestrator, new ConversationHistoryBuilder(), meterRegistry,
                new CallerIdentityContext(null, null));
        tenantQuotaService = mock(TenantQuotaService.class);
        lenient().when(tenantQuotaService.getDefaultTenantId()).thenReturn("default");
        lenient().when(tenantQuotaService.checkCostBudget(eq("default"), anyDouble())).thenReturn(QuotaCheckResult.OK);
        llmTask.spendGate = new LlmSpendGate(tenantQuotaService, meterRegistry);
    }

    private static LlmConfiguration.Task task() {
        var t = new LlmConfiguration.Task();
        t.setId("taskA");
        t.setType("openai");
        t.setActions(List.of("action1"));
        var params = new HashMap<String, String>();
        params.put("apiKey", "key");
        params.put("modelName", "base-model");
        params.put("systemMessage", "You are helpful.");
        params.put("addToOutput", "true");
        t.setParameters(params);
        var retry = new RetryConfiguration();
        retry.setMaxAttempts(1);
        t.setRetry(retry);
        return t;
    }

    private void run(LlmConfiguration.Task task) throws Exception {
        llmTask.execute(memory, new LlmConfiguration(List.of(task)));
    }

    /** A model that answers "hi" and reports 1000 input / 500 output tokens. */
    private static final class CountingModel implements ChatModel {
        int calls;

        @Override
        public ChatResponse doChat(ChatRequest request) {
            calls++;
            return ChatResponse.builder().aiMessage(AiMessage.from("hi")).tokenUsage(new TokenUsage(1000, 500)).build();
        }
    }

    @Test
    @DisplayName("tenant budget spent: the model is not called, the fallback is served without failing the turn, and the step says why")
    void spentTenantBudgetSkipsTheModel() throws Exception {
        var model = new CountingModel();
        when(chatModelRegistry.getOrCreate(anyString(), any(), any())).thenReturn(model);
        when(tenantQuotaService.checkCostBudget(eq("default"), anyDouble()))
                .thenReturn(QuotaCheckResult.denied("Monthly cost budget ($1.00) exceeded"));
        var task = task();
        var v = new ResponseValidation();
        v.setFallbackMessage("Budget reached, please contact support.");
        task.setResponseValidation(v);

        run(task); // default onError (error) — must not throw

        assertEquals(0, model.calls);
        assertEquals("Budget reached, please contact support.", templateData.get("taskA"));
        verify(dataFactory).createData(eq(LLM_SPEND_REFUSED_PREFIX + "taskA"),
                argThat(r -> r instanceof Map<?, ?> m && LlmSpendGate.REASON_TENANT_BUDGET.equals(m.get("reason"))));
        assertEquals(1.0, meterRegistry.counter(LlmSpendGate.METRIC, "reason", LlmSpendGate.REASON_TENANT_BUDGET).count());
    }

    @Test
    @DisplayName("a quota store that cannot answer refuses the model call too (fail closed, like the tool-call gate)")
    void unavailableAccountingRefuses() throws Exception {
        var model = new CountingModel();
        when(chatModelRegistry.getOrCreate(anyString(), any(), any())).thenReturn(model);
        when(tenantQuotaService.checkCostBudget(eq("default"), anyDouble())).thenReturn(ITenantQuotaStore.accountingUnavailable());

        run(task());

        assertEquals(0, model.calls);
        assertEquals(ResponseValidation.DEFAULT_FALLBACK_MESSAGE, templateData.get("taskA"));
        assertEquals(1.0, meterRegistry.counter(LlmSpendGate.METRIC, "reason", LlmSpendGate.REASON_TENANT_ACCOUNTING_UNAVAILABLE).count());
    }

    @Test
    @DisplayName("a used-up tenant budget does not invite a retry and says nothing about amounts")
    void budgetRefusalDoesNotInviteARetry() throws Exception {
        when(tenantQuotaService.checkCostBudget(eq("default"), anyDouble()))
                .thenReturn(QuotaCheckResult.denied("Monthly cost budget ($1.00) exceeded"));

        run(task());

        assertUsageLimitText(templateData.get("taskA"));
    }

    @Test
    @DisplayName("a fallbackMessage that renders blank gets the usage limit text on a budget refusal too")
    void blankConfiguredMessageOnBudgetRefusal() throws Exception {
        when(tenantQuotaService.checkCostBudget(eq("default"), anyDouble()))
                .thenReturn(QuotaCheckResult.denied("Monthly cost budget ($1.00) exceeded"));
        when(templatingEngine.processTemplate(eq("{blank}"), any())).thenReturn(" ");
        var task = task();
        var v = new ResponseValidation();
        v.setFallbackMessage("{blank}");
        task.setResponseValidation(v);

        run(task);

        assertUsageLimitText(templateData.get("taskA"));
    }

    private static void assertUsageLimitText(Object served) {
        String text = String.valueOf(served);
        assertTrue(text.contains("usage limit"), text);
        assertFalse(text.toLowerCase(Locale.ROOT).contains("try again"), text);
        assertFalse(text.contains("$"), text);
    }

    @Test
    @DisplayName("within budget the model is called as before, and nothing is refused")
    void withinBudgetCallsTheModel() throws Exception {
        var model = new CountingModel();
        when(chatModelRegistry.getOrCreate(anyString(), any(), any())).thenReturn(model);

        run(task());

        assertEquals(1, model.calls);
        assertEquals("hi", templateData.get("taskA"));
        verify(dataFactory, never()).createData(eq(LLM_SPEND_REFUSED_PREFIX + "taskA"), any());
    }

    @Test
    @DisplayName("strict pricing (REFUSE): an unpriced model is not called and the fallback says unpriced_model")
    void strictPricingRefusesAnUnpricedModel() throws Exception {
        var model = new CountingModel();
        when(chatModelRegistry.getOrCreate(anyString(), any(), any())).thenReturn(model);
        ModelPriceCatalogs.publish(PriceCatalogSnapshot.EMPTY.withFloor(UnpricedPolicy.REFUSE));
        try {
            run(task());
        } finally {
            ModelPriceCatalogs.publish(null);
        }

        assertEquals(0, model.calls);
        verify(dataFactory).createData(eq(LLM_SPEND_REFUSED_PREFIX + "taskA"),
                argThat(r -> r instanceof Map<?, ?> m && UnpricedCallPolicy.REASON.equals(m.get("reason"))));
    }

    @Test
    @DisplayName("strict pricing (REFUSE): an explicitly priced task still calls its model")
    void strictPricingLetsAPricedModelThrough() throws Exception {
        var model = new CountingModel();
        when(chatModelRegistry.getOrCreate(anyString(), any(), any())).thenReturn(model);
        var task = task();
        task.setInputPricePer1M(0.0);
        ModelPriceCatalogs.publish(PriceCatalogSnapshot.EMPTY.withFloor(UnpricedPolicy.REFUSE));
        try {
            run(task);
        } finally {
            ModelPriceCatalogs.publish(null);
        }

        assertEquals(1, model.calls);
    }

    @Test
    @DisplayName("audit:cost is recorded with the audit ledger OFF — it is what the tenant budget charges")
    void costIsRecordedWithoutTheAuditLedger() throws Exception {
        var model = new CountingModel();
        when(chatModelRegistry.getOrCreate(anyString(), any(), any())).thenReturn(model);
        assertNull(memory.getAuditCollector(), "precondition: ledger off");
        var task = task();
        task.setInputPricePer1M(1.0);
        task.setOutputPricePer1M(2.0);

        run(task);

        // 1000 in x $1/1M + 500 out x $2/1M = $0.002
        verify(dataFactory).createData(eq(AUDIT_COST), doubleThat(d -> Math.abs(d - 0.002) < 1e-12));
    }

    @Test
    @DisplayName("conversation ceiling reached: the model is not called and the tenant budget is not even asked")
    void conversationCeilingSkipsTheModel() throws Exception {
        var model = new CountingModel();
        when(chatModelRegistry.getOrCreate(anyString(), any(), any())).thenReturn(model);
        when(memory.getConversationCostCeilingUsd()).thenReturn(OptionalDouble.of(0.10));
        IConversationMemory.IConversationStepStack steps = mock(IConversationMemory.IConversationStepStack.class);
        IData<Object> spent = mock(IData.class);
        when(spent.getResult()).thenReturn(0.10);
        when(steps.getExactDataPerStep(AUDIT_COST)).thenReturn(List.of(spent));
        when(memory.getAllSteps()).thenReturn(steps);

        run(task());

        assertEquals(0, model.calls);
        assertUsageLimitText(templateData.get("taskA"));
        verify(dataFactory).createData(eq(LLM_SPEND_REFUSED_PREFIX + "taskA"),
                argThat(r -> r instanceof Map<?, ?> m && LlmSpendGate.REASON_CONVERSATION_CEILING.equals(m.get("reason"))));
        verify(tenantQuotaService, never()).checkCostBudget(anyString(), anyDouble());
    }

    @Test
    @DisplayName("no ceiling configured: the model is called and the conversation's cost is never summed")
    void noCeilingNeverWalksTheSteps() throws Exception {
        var model = new CountingModel();
        when(chatModelRegistry.getOrCreate(anyString(), any(), any())).thenReturn(model);
        IConversationMemory.IConversationStepStack steps = mock(IConversationMemory.IConversationStepStack.class);
        when(memory.getAllSteps()).thenReturn(steps);

        run(task());

        assertEquals(1, model.calls);
        verify(steps, never()).getExactDataPerStep(AUDIT_COST);
    }

    // === E4: every attempt after the first is checked too ===

    /**
     * Prices at which one CountingModel call costs $0.002 (1000 x $1/1M + 500 x
     * $2/1M).
     */
    private static LlmConfiguration.Task priced(LlmConfiguration.Task task) {
        task.setInputPricePer1M(1.0);
        task.setOutputPricePer1M(2.0);
        return task;
    }

    @SuppressWarnings("unchecked")
    private void conversation(double ceiling, double alreadySpent) {
        when(memory.getConversationCostCeilingUsd()).thenReturn(OptionalDouble.of(ceiling));
        IConversationMemory.IConversationStepStack steps = mock(IConversationMemory.IConversationStepStack.class);
        IData<Object> spent = mock(IData.class);
        when(spent.getResult()).thenReturn(alreadySpent);
        when(steps.getExactDataPerStep(AUDIT_COST)).thenReturn(List.of(spent));
        when(memory.getAllSteps()).thenReturn(steps);
    }

    /**
     * A model that answers with nothing and reports 1000 input / 500 output tokens.
     */
    private static final class EmptyModel implements ChatModel {
        int calls;

        @Override
        public ChatResponse doChat(ChatRequest request) {
            calls++;
            return ChatResponse.builder().aiMessage(AiMessage.from("")).tokenUsage(new TokenUsage(1000, 500)).build();
        }
    }

    private static LlmConfiguration.Task reaskingOnEmpty() {
        var task = priced(task());
        var v = new ResponseValidation();
        v.setEnabled(true);
        v.setOnEmpty("retry");
        v.setMaxRetries(1);
        task.setResponseValidation(v);
        return task;
    }

    @Test
    @DisplayName("a same-model re-ask is refused once the first attempt's own cost reaches the ceiling (it is not in audit:cost yet)")
    void reaskRefusedByTheCeiling() throws Exception {
        var model = new EmptyModel();
        when(chatModelRegistry.getOrCreate(anyString(), any(), any())).thenReturn(model);
        // $0.001 recorded + the first attempt's $0.002 = $0.003 >= $0.0025
        conversation(0.0025, 0.001);

        run(reaskingOnEmpty());

        assertEquals(1, model.calls);
        assertEquals(1.0, meterRegistry.counter(LlmSpendGate.METRIC, "reason", LlmSpendGate.REASON_CONVERSATION_CEILING).count());
        assertEquals(1.0, meterRegistry.counter("eddi.llm.recovery", "action", "retry", "outcome", FormatRetryRunner.SKIPPED_SPEND, "trigger",
                "empty").count());
    }

    @Test
    @DisplayName("within the ceiling the re-ask is sent as before")
    void reaskWithinTheCeiling() throws Exception {
        var model = new EmptyModel();
        when(chatModelRegistry.getOrCreate(anyString(), any(), any())).thenReturn(model);
        conversation(1.00, 0.001);

        run(reaskingOnEmpty());

        assertEquals(2, model.calls);
    }

    private LlmConfiguration.Task repromptingJsonTask() {
        llmTask.guardrailService = new GuardrailService(List.of(new JsonObjectGuardrail()), meterRegistry);
        var task = priced(task());
        var cfg = new GuardrailConfig();
        cfg.setType("json-object");
        cfg.setAction("reprompt");
        cfg.setMaxRetries(1);
        cfg.setBlockMessage("Could not produce a valid answer.");
        task.setOutputGuardrails(List.of(cfg));
        return task;
    }

    @Test
    @DisplayName("a guardrail reprompt is refused once the answer's own cost reaches the ceiling: the answer is blocked, no second call")
    void repromptRefusedByTheCeiling() throws Exception {
        var model = new CountingModel();
        when(chatModelRegistry.getOrCreate(anyString(), any(), any())).thenReturn(model);
        // the primary call passes ($0.001 < $0.0025); its $0.002 makes $0.003 before
        // the reprompt
        conversation(0.0025, 0.001);

        run(repromptingJsonTask());

        assertEquals(1, model.calls);
        assertEquals("Could not produce a valid answer.", templateData.get("taskA"));
        assertEquals(1.0, meterRegistry.counter(LlmSpendGate.METRIC, "reason", LlmSpendGate.REASON_CONVERSATION_CEILING).count());
    }

    @Test
    @DisplayName("a guardrail reprompt is refused once the tenant budget is spent mid-turn")
    void repromptRefusedByTheTenantBudget() throws Exception {
        var model = new CountingModel();
        when(chatModelRegistry.getOrCreate(anyString(), any(), any())).thenReturn(model);
        // allowed for the primary call, spent by the time the reprompt would start
        when(tenantQuotaService.checkCostBudget(eq("default"), anyDouble())).thenReturn(QuotaCheckResult.OK,
                QuotaCheckResult.denied("Monthly cost budget ($1.00) exceeded"));

        run(repromptingJsonTask());

        assertEquals(1, model.calls);
        assertEquals("Could not produce a valid answer.", templateData.get("taskA"));
        assertEquals(1.0, meterRegistry.counter(LlmSpendGate.METRIC, "reason", LlmSpendGate.REASON_TENANT_BUDGET).count());
    }

    @Test
    @DisplayName("within the ceiling the reprompt is sent as before")
    void repromptWithinTheCeiling() throws Exception {
        var model = new CountingModel();
        when(chatModelRegistry.getOrCreate(anyString(), any(), any())).thenReturn(model);
        conversation(1.00, 0.001);

        run(repromptingJsonTask());

        assertEquals(2, model.calls);
    }

    /** A pause whose run spent 1000 input tokens and $0.025 before it. */
    private static ToolApprovalRequiredException pauseWithSpend(PendingToolCallBatch batch) {
        var pause = new ToolApprovalRequiredException("approve", batch);
        pause.addSpend(Map.of("inputTokens", 1000), 0.025);
        return pause;
    }

    @Test
    @DisplayName("a tool loop that pauses: what it spent so far goes on the step's audit:cost and audit:token_usage")
    void pauseRecordsTheSpendSoFar() throws Exception {
        when(chatModelRegistry.getOrCreate(anyString(), any(), any())).thenReturn(new CountingModel());
        when(agentOrchestrator.executeIfToolsEnabled(any(), any(), any(), any(), any(), any(), anyInt(), anyInt(), any()))
                .thenThrow(pauseWithSpend(new PendingToolCallBatch()));

        assertThrows(ToolApprovalRequiredException.class, () -> run(task()));

        // The pause snapshot persists the step, so the resume's preflight, loop
        // ceiling and total all read this.
        verify(dataFactory).createData(eq(AUDIT_COST), doubleThat(d -> Math.abs(d - 0.025) < 1e-12));
        verify(dataFactory).createData(eq(AUDIT_TOKEN_USAGE),
                argThat(u -> u instanceof Map<?, ?> m && Long.valueOf(1000).equals(m.get("inputTokens"))));
    }

    @Test
    @DisplayName("a resume that pauses again records its own segment once, not twice")
    void rePauseRecordsItsSegmentOnce() throws Exception {
        when(chatModelRegistry.getOrCreate(anyString(), any(), any())).thenReturn(new CountingModel());
        var batch = new PendingToolCallBatch();
        batch.setLlmTaskId("taskA");
        batch.setLlmTaskIndex(0);
        when(memory.getHitlPendingToolCalls()).thenReturn(batch);
        when(memory.getHitlResumeDecision()).thenReturn(mock(HitlDecision.class));
        when(agentOrchestrator.resumeToolLoop(any(), any(), any(), any(), any(), anyBoolean(), any()))
                .thenThrow(pauseWithSpend(new PendingToolCallBatch()));

        assertThrows(ToolApprovalRequiredException.class, () -> run(task()));

        verify(dataFactory, times(1)).createData(eq(AUDIT_COST), any());
    }

    // === One spend point for every exit (review finding #2) ===

    @Test
    @DisplayName("a model phase that fails: what it spent before failing goes on the step's audit:cost and audit:token_usage")
    void failureRecordsTheSpendSoFar() throws Exception {
        when(chatModelRegistry.getOrCreate(anyString(), any(), any())).thenReturn(new CountingModel());
        when(agentOrchestrator.executeIfToolsEnabled(any(), any(), any(), any(), any(), any(), anyInt(), anyInt(), any()))
                .thenThrow(UnrecordedSpend.attach(new LifecycleException("round 7 failed"), Map.of("inputTokens", 2000), 0.02, 0.01));

        assertThrows(LifecycleException.class, () -> run(task()));

        // TurnCostMeter charges the failed turn's step from this, and the next turn's
        // maxCostPerConversationUsd check counts it.
        verify(dataFactory).createData(eq(AUDIT_COST), doubleThat(d -> Math.abs(d - 0.03) < 1e-12));
        verify(dataFactory).createData(eq(AUDIT_TOKEN_USAGE),
                argThat(u -> u instanceof Map<?, ?> m && Long.valueOf(2000).equals(m.get("inputTokens"))));
    }

    @Test
    @DisplayName("the rolling summary's call is priced and recorded like any other paid call")
    void summaryCallIsPriced() throws Exception {
        when(chatModelRegistry.getOrCreate(anyString(), any(), any())).thenReturn(new CountingModel());
        var task = task();
        task.setInputPricePer1M(0.01);
        var summary = new LlmConfiguration.ConversationSummaryConfig();
        summary.setEnabled(true);
        task.setConversationSummary(summary);
        when(conversationSummarizer.updateIfNeeded(any(), any(), any(), any(), any(), any()))
                .thenReturn(Map.of("inputTokens", 1_000_000, "outputTokens", 0));

        run(task);

        verify(dataFactory).createData(eq(AUDIT_COST), doubleThat(d -> Math.abs(d - 0.01) < 1e-12));
    }

    @Test
    @DisplayName("a summary retry's spend check counts the first summary call, which is not recorded yet: refused when it would cross the ceiling")
    void summaryRetryCheckCountsTheFirstCall() throws Exception {
        when(chatModelRegistry.getOrCreate(anyString(), any(), any())).thenReturn(new CountingModel());
        // $1.00 ceiling, $0.90 recorded; at $1 per 1M input tokens the first summary
        // call costs $0.20 (crosses) or $0.05 (does not)
        conversation(1.00, 0.90);
        var task = task();
        task.setInputPricePer1M(1.0);
        var summary = new LlmConfiguration.ConversationSummaryConfig();
        summary.setEnabled(true);
        task.setConversationSummary(summary);
        var answers = new ArrayList<Boolean>();
        when(conversationSummarizer.updateIfNeeded(any(), any(), any(), any(), any(), any())).thenAnswer(inv -> {
            Predicate<Map<String, Object>> admit = inv.getArgument(5);
            answers.add(admit.test(Map.of()));
            answers.add(admit.test(Map.of("inputTokens", 200_000, "outputTokens", 0)));
            answers.add(admit.test(Map.of("inputTokens", 50_000, "outputTokens", 0)));
            return Map.of("inputTokens", 250_000, "outputTokens", 0);
        });

        run(task);

        assertEquals(List.of(true, false, true), answers,
                "first call admitted; a retry after a $0.20 first call refused ($1.10), after a $0.05 one admitted ($0.95)");
        // the update's usage (both calls) is recorded once, at its own price: the
        // admission only checked the first call's cost, it did not record it
        verify(dataFactory, times(1)).createData(eq(AUDIT_COST), doubleThat(d -> Math.abs(d - 0.25) < 1e-9));
    }
}
