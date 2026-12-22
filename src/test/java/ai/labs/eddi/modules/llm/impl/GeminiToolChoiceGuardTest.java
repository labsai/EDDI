/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.shared.RetryConfiguration;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.hitl.tools.IHitlToolJournalStore;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IMemoryItemConverter;
import ai.labs.eddi.engine.memory.MemorySnapshotService;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import ai.labs.eddi.engine.tenancy.model.QuotaCheckResult;
import ai.labs.eddi.modules.apicalls.impl.IApiCallExecutor;
import ai.labs.eddi.modules.llm.capability.JsonResponseFormatPolicy;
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
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.HttpException;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ToolChoice;
import dev.langchain4j.model.chat.request.json.JsonEnumSchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonReferenceSchema;
import dev.langchain4j.model.chat.request.json.JsonSchemaElement;
import dev.langchain4j.model.chat.request.json.JsonEnumSchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.response.ChatResponse;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The Gemini forced-tool-call guard: the proactive downgrade over the grammar
 * budget and the one reactive retry on Gemini's "too many states" 400, both
 * directly and through the real tool loop and re-ask.
 */
@DisplayName("GeminiToolChoiceGuard — forced tool call on Gemini")
class GeminiToolChoiceGuardTest {

    /** The error body Gemini returned on a real deployment. */
    private static final String TOO_MANY_STATES_BODY = "{ \"error\": { \"code\": 400, \"message\": \"The specified schema produces a "
            + "constraint that has too many states for serving. Typical causes of this error are schemas with lots of text (for "
            + "example, very long property or enum names), schemas with long array length limits (especially when nested), or "
            + "schemas using complex value matchers (for example, integers or numbers with minimum/maximum bounds or strings with "
            + "complex formats like date-time)\", \"status\": \"INVALID_ARGUMENT\" } }";

    private static final String SCHEMA = "{\"type\":\"object\",\"properties\":{\"htmlResponseText\":{\"type\":\"string\"}},"
            + "\"required\":[\"htmlResponseText\"]}";
    private static final String ANSWER = "{\"htmlResponseText\":\"<p>Done</p>\"}";

    private SimpleMeterRegistry meters;

    @BeforeEach
    void registerMeters() {
        meters = new SimpleMeterRegistry();
        Metrics.addRegistry(meters);
    }

    @AfterEach
    void removeMeters() {
        Metrics.removeRegistry(meters);
    }

    private double outcome(String outcome) {
        var counter = meters.find(AnswerTool.METRIC).tag("outcome", outcome).counter();
        return counter != null ? counter.count() : 0.0;
    }

    private static LlmConfiguration.Task task(Integer budget) {
        var task = new LlmConfiguration.Task();
        task.setId("guard-task");
        task.setToolChoiceGrammarBudget(budget);
        return task;
    }

    /** {@code count} tools of 10 name characters and one 10-character property. */
    private static List<ToolSpecification> surface(int count) {
        List<ToolSpecification> specs = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            specs.add(ToolSpecification.builder().name(String.format("tool_%05d", i))
                    .parameters(JsonObjectSchema.builder().addStringProperty("property_0").build()).build());
        }
        return specs;
    }

    // ─── proactive ───

    @Test
    @DisplayName("Gemini: REQUIRED under the budget, AUTO over it (default budget 5000); counted once per run")
    void requiredUnderAutoOver() {
        var guard = GeminiToolChoiceGuard.forRun(task(null), "gemini");
        assertEquals(ToolChoice.REQUIRED, guard.choose(ToolChoice.REQUIRED, surface(250))); // 5,000
        assertEquals(ToolChoice.AUTO, guard.choose(ToolChoice.REQUIRED, surface(251))); // 5,020
        assertEquals(ToolChoice.AUTO, guard.choose(ToolChoice.REQUIRED, surface(400)));
        assertEquals(1.0, outcome(GeminiToolChoiceGuard.OUTCOME_DOWNGRADED), "one run, one count");

        var configured = GeminiToolChoiceGuard.forRun(task(100), "gemini");
        assertEquals(ToolChoice.REQUIRED, configured.choose(ToolChoice.REQUIRED, surface(5)));
        assertEquals(ToolChoice.AUTO, configured.choose(ToolChoice.REQUIRED, surface(6)));
    }

    @Test
    @DisplayName("other providers, a non-forced choice, and a budget of 0 or -1 are never downgraded")
    void noDowngrade() {
        for (String provider : List.of("openai", "anthropic", "azure-openai", "mistral")) {
            assertEquals(ToolChoice.REQUIRED, GeminiToolChoiceGuard.forRun(task(10), provider).choose(ToolChoice.REQUIRED, surface(400)),
                    provider);
        }
        assertNull(GeminiToolChoiceGuard.forRun(task(10), "gemini").choose(null, surface(400)));
        assertEquals(ToolChoice.REQUIRED, GeminiToolChoiceGuard.forRun(task(0), "gemini").choose(ToolChoice.REQUIRED, surface(400)));
        assertEquals(ToolChoice.REQUIRED, GeminiToolChoiceGuard.forRun(task(-1), "gemini").choose(ToolChoice.REQUIRED, surface(400)));
        assertEquals(0.0, outcome(GeminiToolChoiceGuard.OUTCOME_DOWNGRADED));
    }

    @Test
    @DisplayName("a surface past the depth limit is downgraded even with the largest budget")
    void depthLimitDowngradesUnderTheLargestBudget() {
        var definitions = new HashMap<String, JsonSchemaElement>();
        for (int i = 0; i < 200; i++) {
            definitions.put("D" + i, i == 199
                    ? JsonEnumSchema.builder().enumValues("end").build()
                    : JsonObjectSchema.builder().addProperty("n", JsonReferenceSchema.builder().reference("D" + (i + 1)).build()).build());
        }
        var deep = ToolSpecification.builder().name("deep").parameters(JsonObjectSchema.builder()
                .addProperty("root", JsonReferenceSchema.builder().reference("D0").build()).definitions(definitions).build()).build();

        assertEquals(ToolChoice.AUTO, GeminiToolChoiceGuard.forRun(task(Integer.MAX_VALUE), "gemini").choose(ToolChoice.REQUIRED, List.of(deep)));
    }

    // ─── reactive ───

    /** A model that runs {@code answer} on each request and records it. */
    private static final class StubModel implements ChatModel {
        final List<ChatRequest> requests = new ArrayList<>();
        private final Function<ChatRequest, ChatResponse> answer;

        StubModel(Function<ChatRequest, ChatResponse> answer) {
            this.answer = answer;
        }

        @Override
        public ChatResponse doChat(ChatRequest request) {
            requests.add(request);
            return answer.apply(request);
        }
    }

    private static ChatResponse text(String text) {
        return ChatResponse.builder().aiMessage(AiMessage.from(text)).build();
    }

    /** Refuses a forced call with Gemini's 400, answers otherwise. */
    private static StubModel refusesForcedCall() {
        return new StubModel(request -> {
            if (request.toolChoice() == ToolChoice.REQUIRED) {
                throw new HttpException(400, TOO_MANY_STATES_BODY);
            }
            return text("ok");
        });
    }

    private static ChatRequest forcedRequest() {
        return ChatRequest.builder().messages(UserMessage.from("hi")).toolSpecifications(surface(3)).toolChoice(ToolChoice.REQUIRED).build();
    }

    @Test
    @DisplayName("the Gemini 400 'too many states' is retried once with AUTO, which succeeds; the run then stays on AUTO")
    void reactiveRetry() {
        var model = refusesForcedCall();
        var guard = GeminiToolChoiceGuard.forRun(task(-1), "gemini");

        var response = guard.chat(model, forcedRequest());

        assertEquals("ok", response.aiMessage().text());
        assertEquals(List.of(ToolChoice.REQUIRED, ToolChoice.AUTO), model.requests.stream().map(ChatRequest::toolChoice).toList());
        assertEquals(model.requests.get(0).toolSpecifications(), model.requests.get(1).toolSpecifications(), "the same request otherwise");
        assertEquals(model.requests.get(0).messages(), model.requests.get(1).messages());
        assertEquals(1.0, outcome(GeminiToolChoiceGuard.OUTCOME_DOWNGRADE_RETRY));
        // Even with downgrading switched off, a run that was refused once stays on
        // auto.
        assertEquals(ToolChoice.AUTO, guard.choose(ToolChoice.REQUIRED, surface(1)));
    }

    @Test
    @DisplayName("at most one retry: a second refusal is rethrown, never looped")
    void retriesOnlyOnce() {
        var model = new StubModel(request -> {
            throw new HttpException(400, TOO_MANY_STATES_BODY);
        });
        var guard = GeminiToolChoiceGuard.forRun(task(null), "gemini");

        var failure = assertThrows(HttpException.class, () -> guard.chat(model, forcedRequest()));

        assertTrue(failure.getMessage().contains("too many states"));
        assertEquals(2, model.requests.size());
    }

    @Test
    @DisplayName("other 400s, other providers and non-forced requests are rethrown untouched, with no retry")
    void otherFailuresAreNotRetried() {
        var other400 = new HttpException(400, "{ \"error\": { \"code\": 400, \"message\": \"Invalid JSON payload\" } }");
        var model = new StubModel(request -> {
            throw other400;
        });
        assertSame(other400, assertThrows(HttpException.class,
                () -> GeminiToolChoiceGuard.forRun(task(null), "gemini").chat(model, forcedRequest())));
        assertEquals(1, model.requests.size());

        var states = refusesForcedCall();
        assertThrows(HttpException.class, () -> GeminiToolChoiceGuard.forRun(task(null), "openai").chat(states, forcedRequest()));
        assertEquals(1, states.requests.size());

        var notForced = new StubModel(request -> {
            throw new HttpException(400, TOO_MANY_STATES_BODY);
        });
        var autoRequest = forcedRequest().toBuilder().toolChoice(ToolChoice.AUTO).build();
        assertThrows(HttpException.class, () -> GeminiToolChoiceGuard.forRun(task(null), "gemini").chat(notForced, autoRequest));
        assertEquals(1, notForced.requests.size());
        assertEquals(0.0, outcome(GeminiToolChoiceGuard.OUTCOME_DOWNGRADE_RETRY));
    }

    @Test
    @DisplayName("under the outer retry, a transient failure of the auto resend does not send the forced request again")
    void outerRetrySendsAutoDirectly() throws Exception {
        int[] autoCalls = new int[1];
        var model = new StubModel(request -> {
            if (request.toolChoice() == ToolChoice.REQUIRED) {
                throw new HttpException(400, TOO_MANY_STATES_BODY);
            }
            if (autoCalls[0]++ == 0) {
                throw new HttpException(503, "{ \"error\": { \"code\": 503, \"message\": \"The model is overloaded.\" } }");
            }
            return text("ok");
        });
        var task = task(-1);
        var retry = new RetryConfiguration();
        retry.setMaxAttempts(3);
        retry.setBackoffDelayMs(1L);
        task.setRetry(retry);
        var guard = GeminiToolChoiceGuard.forRun(task, "gemini");
        var request = forcedRequest();

        var response = AgentExecutionHelper.executeWithRetry(() -> guard.chat(model, request), task, "test");

        assertEquals("ok", response.aiMessage().text());
        assertEquals(List.of(ToolChoice.REQUIRED, ToolChoice.AUTO, ToolChoice.AUTO), model.requests.stream().map(ChatRequest::toolChoice).toList(),
                "the refused forced request is sent once, not once per outer attempt");
        assertEquals(1.0, outcome(GeminiToolChoiceGuard.OUTCOME_DOWNGRADE_RETRY));
    }

    @Test
    @DisplayName("the classification is narrow: the message must say 'too many states' and be a 400")
    void classification() {
        assertTrue(GeminiToolChoiceGuard.isTooManyStates(new HttpException(400, TOO_MANY_STATES_BODY)));
        assertTrue(GeminiToolChoiceGuard.isTooManyStates(new RuntimeException("wrapped", new HttpException(400, TOO_MANY_STATES_BODY))));
        assertFalse(GeminiToolChoiceGuard.isTooManyStates(new HttpException(400, "Invalid JSON payload")));
        assertFalse(GeminiToolChoiceGuard.isTooManyStates(new HttpException(500, "too many states")));
        assertFalse(GeminiToolChoiceGuard.isTooManyStates(null));
    }

    // ─── through the tool loop and the re-ask ───

    private AgentOrchestrator orchestrator;
    private ToolExecutionService toolExecutionService;
    private CalculatorTool calculatorTool;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUpOrchestrator() {
        toolExecutionService = mock(ToolExecutionService.class);
        calculatorTool = mock(CalculatorTool.class);
        var truncator = mock(ToolResponseTruncator.class);
        var tenantQuotaService = mock(TenantQuotaService.class);
        orchestrator = new AgentOrchestrator(calculatorTool, mock(DateTimeTool.class), mock(WebSearchTool.class), mock(DataFormatterTool.class),
                mock(WebScraperTool.class), mock(TextSummarizerTool.class), mock(PdfReaderTool.class), mock(WeatherTool.class),
                mock(FetchToolResponsePageTool.class), toolExecutionService, mock(McpToolProviderManager.class), mock(A2AToolProviderManager.class),
                mock(IWorkflowStore.class), mock(IResourceClientLibrary.class), mock(IApiCallExecutor.class), mock(IJsonSerialization.class),
                mock(IMemoryItemConverter.class), mock(IUserMemoryStore.class), truncator, tenantQuotaService, mock(MemorySnapshotService.class),
                null, null, null, null, null, mock(IHitlToolJournalStore.class), new ConversationHistoryBuilder(), new TokenCounterFactory());
        when(truncator.truncateIfNeeded(any(), anyString(), anyString(), any(), any(), any(), any(), any())).thenAnswer(inv -> inv.getArgument(2));
        when(tenantQuotaService.getDefaultTenantId()).thenReturn("t");
        when(tenantQuotaService.checkCostBudget(any(), anyDouble())).thenReturn(QuotaCheckResult.OK);
        when(toolExecutionService.executeToolWrapped(any(ToolInvocation.class), anyString(), nullable(String.class), any(), any(Supplier.class),
                anyBoolean(), anyBoolean(), anyBoolean(), anyInt(), anyInt())).thenAnswer(inv -> ((Supplier<?>) inv.getArgument(4)).get());
        when(calculatorTool.calculate(anyString())).thenReturn("42");
    }

    private IConversationMemory memory() {
        var memory = mock(IConversationMemory.class);
        when(memory.getConversationId()).thenReturn("conv-1");
        when(memory.getCurrentStep()).thenReturn(mock(IConversationMemory.IWritableConversationStep.class));
        return memory;
    }

    private static LlmConfiguration.Task answerTask(Integer budget) {
        var task = new LlmConfiguration.Task();
        task.setId("answer-task");
        task.setType("gemini");
        task.setEnableBuiltInTools(true);
        task.setBuiltInToolsWhitelist(List.of("calculator", "datetime"));
        task.setEnableHttpCallTools(false);
        task.setEnableMcpCallTools(false);
        task.setAnswerMode("tool");
        task.setMaxToolContextTokens(-1);
        task.setToolChoiceGrammarBudget(budget);
        Map<String, String> parameters = new HashMap<>();
        parameters.put("convertToObject", "true");
        parameters.put("responseSchema", SCHEMA);
        task.setParameters(parameters);
        return task;
    }

    private AgentOrchestrator.ExecutionResult run(ChatModel model, LlmConfiguration.Task task, String provider) throws Exception {
        return orchestrator.executeIfToolsEnabled(model, "sys", List.of(UserMessage.from("hi")), task, memory(), null, 0,
                PendingToolCallBatch.TRANSCRIPT_MAX_BYTES_DEFAULT, JsonResponseFormatPolicy.of(true, provider, null, SCHEMA));
    }

    private static ToolExecutionRequest calculate() {
        return ToolExecutionRequest.builder().id("c1").name("calculate").arguments("{\"expression\":\"6*7\"}").build();
    }

    @Test
    @DisplayName("tool loop: a surface over the budget is sent AUTO on Gemini, and a plain-text answer still comes back")
    void loopDowngradesOverBudget() throws Exception {
        var model = new StubModel(request -> text(ANSWER));

        var result = run(model, answerTask(10), "gemini");

        assertEquals(ToolChoice.AUTO, model.requests.get(0).toolChoice());
        assertEquals(ANSWER, result.response(), "the text answer goes on to the invalid-JSON handling as with answerToolChoice auto");

        var under = new StubModel(request -> text(ANSWER));
        run(under, answerTask(null), "gemini");
        assertEquals(ToolChoice.REQUIRED, under.requests.get(0).toolChoice());

        var openai = new StubModel(request -> text(ANSWER));
        run(openai, answerTask(10), "openai");
        assertEquals(ToolChoice.REQUIRED, openai.requests.get(0).toolChoice(), "other providers are unaffected");
    }

    @Test
    @DisplayName("tool loop: the refused request is resent once with AUTO, tools already run are not run again")
    void loopRetriesWithoutRerunningTools() throws Exception {
        var model = new StubModel(request -> {
            if (request.messages().size() <= 2) {
                return ChatResponse.builder().aiMessage(AiMessage.from(List.of(calculate()))).build();
            }
            if (request.toolChoice() == ToolChoice.REQUIRED) {
                throw new HttpException(400, TOO_MANY_STATES_BODY);
            }
            return ChatResponse.builder().aiMessage(AiMessage.from(List.of(ToolExecutionRequest.builder().id("r1").name("reply")
                    .arguments(ANSWER).build()))).build();
        });

        var result = run(model, answerTask(-1), "gemini");

        assertEquals(ANSWER, result.response());
        assertEquals(List.of(ToolChoice.REQUIRED, ToolChoice.REQUIRED, ToolChoice.AUTO),
                model.requests.stream().map(ChatRequest::toolChoice).toList());
        verify(calculatorTool, times(1)).calculate(anyString());
        assertEquals(1.0, outcome(GeminiToolChoiceGuard.OUTCOME_DOWNGRADE_RETRY));
    }

    @Test
    @DisplayName("final-answer re-ask: the whole tool list is held to the budget and retried once on the 400")
    void reaskIsGuarded() throws Exception {
        var policy = JsonResponseFormatPolicy.of(true, "gemini", null, SCHEMA);
        var overBudget = new StubModel(request -> text(ANSWER));
        orchestrator.reaskFinalAnswer(overBudget, List.of(UserMessage.from("again")), null, answerTask(10), memory(), policy);
        assertEquals(ToolChoice.AUTO, overBudget.requests.get(0).toolChoice());

        var refused = refusesForcedCall();
        var result = orchestrator.reaskFinalAnswer(refused, List.of(UserMessage.from("again")), null, answerTask(-1), memory(), policy);
        assertEquals("ok", result.response());
        assertEquals(List.of(ToolChoice.REQUIRED, ToolChoice.AUTO), refused.requests.stream().map(ChatRequest::toolChoice).toList());
    }
}
