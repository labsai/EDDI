/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.configs.shared.RetryConfiguration;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.engine.lifecycle.ConversationEventSink;
import ai.labs.eddi.engine.lifecycle.exceptions.LifecycleException;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.CascadeStep;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.JudgeModelConfig;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.ModelCascadeConfig;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.HttpException;
import dev.langchain4j.exception.RateLimitException;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.chat.response.ChatResponseMetadata;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Tests for the enterprise-hardening behaviors of
 * {@link CascadingModelExecutor}: judge model reachability, cost computation,
 * Micrometer metrics, returnBestAcrossSteps, and cost/token trace enrichment.
 */
@DisplayName("CascadingModelExecutor — Enterprise")
class CascadingModelExecutorEnterpriseTest {

    private static IConversationMemory memory() {
        IConversationMemory memory = mock(IConversationMemory.class);
        when(memory.getEventSink()).thenReturn(null);
        return memory;
    }

    private static LlmConfiguration.Task task() {
        var task = new LlmConfiguration.Task();
        task.setId("t");
        task.setType("openai");
        var retry = new RetryConfiguration();
        retry.setMaxAttempts(1);
        task.setRetry(retry);
        return task;
    }

    private static List<ChatMessage> messages() {
        var m = new ArrayList<ChatMessage>();
        m.add(SystemMessage.from("sys"));
        m.add(UserMessage.from("hi"));
        return m;
    }

    private static ChatModel modelReturning(String text) {
        ChatModel model = mock(ChatModel.class);
        when(model.chat(anyList())).thenReturn(ChatResponse.builder().aiMessage(AiMessage.from(text)).build());
        return model;
    }

    private CascadingModelExecutor.CascadeResult run(ChatModelRegistry registry, ModelCascadeConfig cascade, MeterRegistry meterRegistry)
            throws LifecycleException {
        GlobalVariableResolver resolver = mock(GlobalVariableResolver.class);
        when(resolver.resolveValue(anyString())).thenAnswer(inv -> inv.getArgument(0));
        var executor = new CascadingModelExecutor(registry, resolver, null, new LegacyChatExecutor(), new StreamingLegacyChatExecutor(),
                meterRegistry, new CallerIdentityContext(null, null));
        return executor.execute(cascade, messages(), "sys", Map.of("apiKey", "k"), task(), memory(), mock(AgentOrchestrator.class), Map.of(), false,
                false, false);
    }

    // ─── judge_model reachability ────────────────────────────────────

    @Test
    @DisplayName("judge_model strategy — judge model rates confidence")
    void judgeModel_reachable() throws Exception {
        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("judge_model");
        var judge = new JudgeModelConfig();
        judge.setType("judgeProvider");
        cascade.setJudgeModel(judge);

        var step = new CascadeStep();
        step.setType("openai");
        cascade.setSteps(List.of(step));

        ChatModel stepModel = modelReturning("The capital of France is Paris.");
        ChatModel judgeModel = modelReturning("{\"confidence\": 0.93}");

        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(eq("openai"), anyMap(), any())).thenReturn(stepModel);
        when(registry.getOrCreate(eq("judgeProvider"), anyMap(), any())).thenReturn(judgeModel);

        var result = run(registry, cascade, null);

        assertEquals(0.93, result.confidence(), 0.001, "confidence should come from the judge model");
        verify(judgeModel).chat(anyList());
    }

    @Test
    @DisplayName("judge_model strategy but judge build fails — fails towards escalation (0.0), the heuristic only on opt-in")
    void judgeModel_buildFails_escalatesUnlessOptedIn() throws Exception {
        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("judge_model");
        var judge = new JudgeModelConfig();
        judge.setType("brokenJudge");
        cascade.setJudgeModel(judge);

        var step = new CascadeStep();
        step.setType("openai");
        cascade.setSteps(List.of(step));

        ChatModel stepModel = modelReturning("A full and confident answer with plenty of detail here.");
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(eq("openai"), anyMap(), any())).thenReturn(stepModel);
        when(registry.getOrCreate(eq("brokenJudge"), anyMap(), any())).thenThrow(new ChatModelRegistry.UnsupportedLlmTaskException("no such judge"));

        // Not the heuristic's accepting default 0.8: no judge means no acceptance.
        assertEquals(0.0, run(registry, cascade, null).confidence(), 0.001);

        // Opted in: heuristic on a decent-length answer with no red flags → default
        // 0.8.
        var heuristic = new LlmConfiguration.HeuristicConfig();
        heuristic.setFallbackWhenJudgeUnavailable(true);
        cascade.setHeuristic(heuristic);
        assertEquals(0.8, run(registry, cascade, null).confidence(), 0.001);
    }

    // ─── returnBestAcrossSteps ───────────────────────────────────────

    @Test
    @DisplayName("returnBestAcrossSteps=true — earlier higher-scoring step wins over accepted last step")
    void returnBestAcrossSteps_returnsEarlierBetter() throws Exception {
        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("heuristic");
        cascade.setReturnBestAcrossSteps(true);

        var step1 = new CascadeStep();
        step1.setType("cheap");
        step1.setConfidenceThreshold(0.99); // force escalation despite good answer

        var step2 = new CascadeStep();
        step2.setType("expensive"); // last — always accepted
        cascade.setSteps(List.of(step1, step2));

        // step1: confident (heuristic 0.8), step2: hedging (heuristic 0.4)
        ChatModel cheap = modelReturning("A thorough, confident, well-structured answer to the question.");
        ChatModel expensive = modelReturning("I'm not sure, I don't know.");
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(eq("cheap"), anyMap(), any())).thenReturn(cheap);
        when(registry.getOrCreate(eq("expensive"), anyMap(), any())).thenReturn(expensive);

        var result = run(registry, cascade, null);
        assertEquals(0, result.stepUsed(), "earlier step (higher confidence) should be returned");
    }

    @Test
    @DisplayName("returnBestAcrossSteps with a live answer — the streamed last step is retracted and the earlier, better answer returned")
    void returnBestAcrossSteps_liveAnswerRetractsStreamedLastStep() throws Exception {
        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("heuristic");
        cascade.setReturnBestAcrossSteps(true);
        var step1 = new CascadeStep();
        step1.setType("cheap");
        step1.setConfidenceThreshold(0.99);
        var step2 = new CascadeStep();
        step2.setType("expensive"); // last — streamed live
        cascade.setSteps(List.of(step1, step2));

        String hedging = "I'm not sure, I don't know.";
        StreamingChatModel expensiveStream = mock(StreamingChatModel.class);
        doAnswer(inv -> {
            StreamingChatResponseHandler h = inv.getArgument(1);
            h.onPartialResponse(hedging);
            h.onCompleteResponse(ChatResponse.builder().aiMessage(AiMessage.from(hedging))
                    .metadata(ChatResponseMetadata.builder().finishReason(FinishReason.STOP).build()).build());
            return null;
        }).when(expensiveStream).chat(any(ChatRequest.class), any(StreamingChatResponseHandler.class));
        ChatModel cheap = modelReturning("A thorough, confident, well-structured answer to the question.");
        ChatModel unusedBuffered = modelReturning("unused-buffered");
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(eq("cheap"), anyMap(), any())).thenReturn(cheap);
        when(registry.getOrCreate(eq("expensive"), anyMap(), any())).thenReturn(unusedBuffered);
        when(registry.getOrCreateStreaming(eq("expensive"), anyMap(), any())).thenReturn(expensiveStream);

        var sink = mock(ConversationEventSink.class);
        when(sink.canRetractStreamedText()).thenReturn(true);
        IConversationMemory memory = mock(IConversationMemory.class);
        when(memory.getEventSink()).thenReturn(sink);
        var liveAnswer = new LiveAnswerStream(sink, "t", null, true, null);
        GlobalVariableResolver resolver = mock(GlobalVariableResolver.class);
        when(resolver.resolveValue(anyString())).thenAnswer(inv -> inv.getArgument(0));
        var executor = new CascadingModelExecutor(registry, resolver, null, new LegacyChatExecutor(), new StreamingLegacyChatExecutor(), null,
                new CallerIdentityContext(null, null));

        var result = executor.execute(cascade, messages(), "sys", Map.of("apiKey", "k"), task(), memory, mock(AgentOrchestrator.class),
                Map.of(), false, false, true, null, -1, 1_000_000, null, null, null, false, null, liveAnswer);

        assertEquals(0, result.stepUsed(), "the earlier step (higher confidence) is returned");
        assertFalse(result.streamedLive(), "the caller shows the returned answer: nothing of it streamed");
        verify(sink).onToken(hedging);
        verify(sink).onStreamRetracted(LiveAnswerStream.RETRACT_REPLACED, "t", hedging.length());
        assertFalse(liveAnswer.shown());
    }

    @Test
    @DisplayName("returnBestAcrossSteps=false (default) — last accepted step wins")
    void returnBestAcrossSteps_defaultLastWins() throws Exception {
        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("heuristic");

        var step1 = new CascadeStep();
        step1.setType("cheap");
        step1.setConfidenceThreshold(0.99);

        var step2 = new CascadeStep();
        step2.setType("expensive");
        cascade.setSteps(List.of(step1, step2));

        ChatModel cheap = modelReturning("A thorough, confident, well-structured answer to the question.");
        ChatModel expensive = modelReturning("I'm not sure, I don't know.");
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(eq("cheap"), anyMap(), any())).thenReturn(cheap);
        when(registry.getOrCreate(eq("expensive"), anyMap(), any())).thenReturn(expensive);

        var result = run(registry, cascade, null);
        assertEquals(1, result.stepUsed(), "last step should be accepted by default");
    }

    // ─── Metrics ─────────────────────────────────────────────────────

    @Test
    @DisplayName("Micrometer metrics — executions and accepted-step counters recorded")
    void metrics_recorded() throws Exception {
        var meterRegistry = new SimpleMeterRegistry();

        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("none");
        var step = new CascadeStep();
        step.setType("openai");
        cascade.setSteps(List.of(step));

        ChatModel model = modelReturning("ok");
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(anyString(), anyMap(), any())).thenReturn(model);

        run(registry, cascade, meterRegistry);

        assertEquals(1.0, meterRegistry.find("eddi.llm.cascade.executions").counter().count(), 0.001);
        assertEquals(1.0, meterRegistry.find("eddi.llm.cascade.accepted.step").tag("step", "0").counter().count(), 0.001);
    }

    // ─── Failure class on error escalations ──────────────────────────

    private static final String GEMINI_DAILY_QUOTA = "{\"error\":{\"code\":429,\"status\":\"RESOURCE_EXHAUSTED\",\"message\":\"quota\","
            + "\"details\":[{\"@type\":\"type.googleapis.com/google.rpc.QuotaFailure\",\"violations\":[{\"quotaId\":"
            + "\"GenerateRequestsPerDayPerProjectPerModel-FreeTier\"}]}]}}";

    private CascadingModelExecutor.CascadeResult runFailingThenOk(Exception failure, MeterRegistry meterRegistry) throws Exception {
        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("none");
        var first = new CascadeStep();
        first.setType("openai");
        first.setConfidenceThreshold(0.5);
        var second = new CascadeStep();
        second.setType("anthropic");
        cascade.setSteps(List.of(first, second));

        ChatModel failing = mock(ChatModel.class);
        when(failing.chat(anyList())).thenThrow(failure);
        ChatModel recovered = modelReturning("recovered");
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(eq("openai"), anyMap(), any())).thenReturn(failing);
        when(registry.getOrCreate(eq("anthropic"), anyMap(), any())).thenReturn(recovered);
        return run(registry, cascade, meterRegistry);
    }

    @Test
    @DisplayName("an escalation by quota exhaustion records the failure class in the trace and a counter; status/error keep their shape")
    void errorEscalation_recordsFailureClass() throws Exception {
        var meterRegistry = new SimpleMeterRegistry();

        var result = runFailingThenOk(new RateLimitException(new HttpException(429, GEMINI_DAILY_QUOTA)), meterRegistry);

        assertEquals("recovered", result.response());
        var entry = result.trace().get(0);
        assertEquals("QUOTA_EXHAUSTED", entry.get("failureClass"));
        assertEquals("error", entry.get("status"), "a quota 429 is not a retryable_error");
        assertTrue(entry.containsKey("error") && entry.containsKey("durationMs"), "existing trace fields are untouched");
        assertFalse(entry.containsKey("retryAfterMs"));
        assertEquals(1.0, meterRegistry.find("eddi.llm.failure").tag("class", "QUOTA_EXHAUSTED").tag("model", "openai").counter().count(), 0.001);
    }

    @Test
    @DisplayName("a transient escalation records TRANSIENT and the provider's delay hint when there is one")
    void errorEscalation_recordsRetryAfter() throws Exception {
        var meterRegistry = new SimpleMeterRegistry();
        String rateLimit = "{\"error\":{\"code\":429,\"status\":\"RESOURCE_EXHAUSTED\",\"details\":[{\"@type\":"
                + "\"type.googleapis.com/google.rpc.RetryInfo\",\"retryDelay\":\"13s\"}]}}";

        var result = runFailingThenOk(new RateLimitException(new HttpException(429, rateLimit)), meterRegistry);

        var entry = result.trace().get(0);
        assertEquals("RATE_LIMITED", entry.get("failureClass"));
        assertEquals("retryable_error", entry.get("status"));
        assertEquals(13_000L, entry.get("retryAfterMs"));
        assertEquals(1.0, meterRegistry.find("eddi.llm.failure").tag("class", "RATE_LIMITED").counter().count(), 0.001);
    }

    // ─── Trace enrichment ────────────────────────────────────────────

    @Test
    @DisplayName("trace includes costUsd (0 when no pricing) and status")
    void trace_includesCostAndStatus() throws Exception {
        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("none");
        var step = new CascadeStep();
        step.setType("openai");
        cascade.setSteps(List.of(step));

        ChatModel model = modelReturning("answer");
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(anyString(), anyMap(), any())).thenReturn(model);

        var result = run(registry, cascade, null);
        var entry = result.trace().get(0);
        assertTrue(entry.containsKey("costUsd"), "trace should carry per-step costUsd");
        assertEquals(0.0, ((Number) entry.get("costUsd")).doubleValue(), 0.0001);
        assertEquals("accepted", entry.get("status"));
        assertEquals(0.0, result.runCostUsd(), 0.0001);
    }

    // ─── computeCost ─────────────────────────────────────────────────

    @Test
    @DisplayName("computeCost — step price applied to token usage")
    void computeCost_appliesPricing() {
        var step = new CascadeStep();
        step.setInputPricePer1M(1.0);
        step.setOutputPricePer1M(2.0);
        var cascade = new ModelCascadeConfig();

        double cost = CascadingModelExecutor.computeCost(step, cascade, Map.of("inputTokens", 1_000_000, "outputTokens", 500_000));
        // 1M input * $1/1M + 0.5M output * $2/1M = 1.0 + 1.0 = 2.0
        assertEquals(2.0, cost, 0.0001);
    }

    @Test
    @DisplayName("computeCost — cascade default used when step has no price")
    void computeCost_cascadeDefault() {
        var step = new CascadeStep();
        var cascade = new ModelCascadeConfig();
        cascade.setInputPricePer1M(3.0);
        cascade.setOutputPricePer1M(0.0);

        double cost = CascadingModelExecutor.computeCost(step, cascade, Map.of("inputTokens", 2_000_000, "outputTokens", 1_000_000));
        assertEquals(6.0, cost, 0.0001);
    }

    @Test
    @DisplayName("computeCost — zero when no pricing or no tokens")
    void computeCost_zeroWithoutPricingOrTokens() {
        var step = new CascadeStep();
        var cascade = new ModelCascadeConfig();
        assertEquals(0.0, CascadingModelExecutor.computeCost(step, cascade, Map.of("inputTokens", 100, "outputTokens", 100)), 0.0001);

        step.setInputPricePer1M(5.0);
        assertEquals(0.0, CascadingModelExecutor.computeCost(step, cascade, null), 0.0001);
    }

    @Test
    @DisplayName("computeCost — only input price set")
    void computeCost_onlyInputPrice() {
        var step = new CascadeStep();
        step.setInputPricePer1M(4.0);
        assertEquals(4.0, CascadingModelExecutor.computeCost(step, new ModelCascadeConfig(), Map.of("inputTokens", 1_000_000, "outputTokens", 999)),
                0.0001);
    }

    @Test
    @DisplayName("computeCost — only output price set")
    void computeCost_onlyOutputPrice() {
        var step = new CascadeStep();
        step.setOutputPricePer1M(4.0);
        assertEquals(4.0, CascadingModelExecutor.computeCost(step, new ModelCascadeConfig(), Map.of("inputTokens", 999, "outputTokens", 1_000_000)),
                0.0001);
    }

    // ─── live-stream mid-failure after text ──────────────────────────

    @Test
    @DisplayName("live-streamed final step fails mid-stream after text → the turn fails, no earlier answer replaces the streamed text")
    void streamingFinalStepFailsMidStream_failsTheTurn() throws Exception {
        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("heuristic"); // non-structured → the last step is eligible for live streaming
        var step0 = new CascadeStep();
        step0.setType("cheap");
        step0.setConfidenceThreshold(0.9); // step0 hedges (heuristic ≈ 0.4) → escalates, becomes buffered best
        var step1 = new CascadeStep();
        step1.setType("expensive"); // last step → streamed live
        cascade.setSteps(List.of(step0, step1));

        // step0: buffered, hedging response → low heuristic confidence → escalate +
        // become best.
        ChatModel cheap = modelReturning("I'm not sure, I don't know.");

        // step1: live-streamed, emits a partial token then errors mid-stream.
        StreamingChatModel expensiveStream = mock(StreamingChatModel.class);
        doAnswer(inv -> {
            StreamingChatResponseHandler h = inv.getArgument(1);
            h.onPartialResponse("partial ");
            h.onError(new RuntimeException("provider blew up mid-stream"));
            return null;
        }).when(expensiveStream).chat(any(ChatRequest.class), any(StreamingChatResponseHandler.class));

        ChatModel expensiveBuffered = modelReturning("unused-buffered");
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(eq("cheap"), anyMap(), any())).thenReturn(cheap);
        when(registry.getOrCreate(eq("expensive"), anyMap(), any())).thenReturn(expensiveBuffered);
        when(registry.getOrCreateStreaming(eq("expensive"), anyMap(), any())).thenReturn(expensiveStream);

        // A non-null event sink makes allowLiveStreaming meaningful.
        var sink = mock(ConversationEventSink.class);
        IConversationMemory memory = mock(IConversationMemory.class);
        when(memory.getEventSink()).thenReturn(sink);

        GlobalVariableResolver resolver = mock(GlobalVariableResolver.class);
        when(resolver.resolveValue(anyString())).thenAnswer(inv -> inv.getArgument(0));
        var executor = new CascadingModelExecutor(registry, resolver, null, new LegacyChatExecutor(), new StreamingLegacyChatExecutor(), null,
                new CallerIdentityContext(null, null));

        // The last (streamed) step failed after its partial text reached the client. An
        // earlier step's answer cannot replace that text there (an OpenAI-compatible
        // client keeps the deltas it got and receives no snapshot), so the turn fails
        // like
        // any stream that broke off after text, instead of storing an answer the client
        // never saw.
        var failure = assertThrows(LifecycleException.class,
                () -> executor.execute(cascade, messages(), "sys", Map.of("apiKey", "k"), task(), memory, mock(AgentOrchestrator.class),
                        Map.of(), false, false, /* allowLiveStreaming */ true));
        assertTrue(failure.getMessage().contains("after part of its answer was streamed"), failure.getMessage());
    }

    @Test
    @DisplayName("a live final step whose provider throws from its call after forwarding text fails the turn")
    void streamingFinalStepThrowsAfterText_failsTheTurn() throws Exception {
        // No onError: the provider forwards text, then its own call throws. Whatever
        // the
        // stream makes of that exception, text reached the client, so an earlier step's
        // answer cannot replace it.
        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("heuristic");
        var step0 = new CascadeStep();
        step0.setType("cheap");
        step0.setConfidenceThreshold(0.9);
        var step1 = new CascadeStep();
        step1.setType("expensive");
        cascade.setSteps(List.of(step0, step1));

        ChatModel cheap = modelReturning("I'm not sure, I don't know.");
        StreamingChatModel expensiveStream = mock(StreamingChatModel.class);
        doAnswer(inv -> {
            StreamingChatResponseHandler h = inv.getArgument(1);
            h.onPartialResponse("partial ");
            throw new IllegalStateException("provider client broke after the first chunk");
        }).when(expensiveStream).chat(any(ChatRequest.class), any(StreamingChatResponseHandler.class));
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(eq("cheap"), anyMap(), any())).thenReturn(cheap);
        ChatModel unusedBuffered = modelReturning("unused-buffered");
        when(registry.getOrCreate(eq("expensive"), anyMap(), any())).thenReturn(unusedBuffered);
        when(registry.getOrCreateStreaming(eq("expensive"), anyMap(), any())).thenReturn(expensiveStream);
        var sink = mock(ConversationEventSink.class);
        IConversationMemory memory = mock(IConversationMemory.class);
        when(memory.getEventSink()).thenReturn(sink);
        GlobalVariableResolver resolver = mock(GlobalVariableResolver.class);
        when(resolver.resolveValue(anyString())).thenAnswer(inv -> inv.getArgument(0));
        var executor = new CascadingModelExecutor(registry, resolver, null, new LegacyChatExecutor(), new StreamingLegacyChatExecutor(), null,
                new CallerIdentityContext(null, null));

        var failure = assertThrows(LifecycleException.class,
                () -> executor.execute(cascade, messages(), "sys", Map.of("apiKey", "k"), task(), memory, mock(AgentOrchestrator.class),
                        Map.of(), false, false, /* allowLiveStreaming */ true));
        assertTrue(failure.getMessage().contains("after part of its answer was streamed"), failure.getMessage());
        verify(sink).onToken("partial ");
    }

    @Test
    @DisplayName("a live final step that streams text and then blocks past the cascade's timeout fails the turn")
    void streamingFinalStepTimesOutAfterText_failsTheTurn() throws Exception {
        // The provider forwards text and then blocks inside its own call, so the
        // bridge never reaches its await and no stream exception reports the text:
        // only the cascade's outer step timeout ends it. Takes about the 1 s backstop
        // plus the cascade's 5 s margin.
        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("heuristic");
        var step0 = new CascadeStep();
        step0.setType("cheap");
        step0.setConfidenceThreshold(0.9);
        var step1 = new CascadeStep();
        step1.setType("expensive");
        cascade.setSteps(List.of(step0, step1));

        ChatModel cheap = modelReturning("I'm not sure, I don't know.");
        StreamingChatModel expensiveStream = mock(StreamingChatModel.class);
        doAnswer(inv -> {
            StreamingChatResponseHandler h = inv.getArgument(1);
            h.onPartialResponse("partial ");
            try {
                Thread.sleep(60_000);
            } catch (InterruptedException cancelled) {
                Thread.currentThread().interrupt();
            }
            return null;
        }).when(expensiveStream).chat(any(ChatRequest.class), any(StreamingChatResponseHandler.class));
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(eq("cheap"), anyMap(), any())).thenReturn(cheap);
        ChatModel unusedBuffered = modelReturning("unused-buffered");
        when(registry.getOrCreate(eq("expensive"), anyMap(), any())).thenReturn(unusedBuffered);
        when(registry.getOrCreateStreaming(eq("expensive"), anyMap(), any())).thenReturn(expensiveStream);
        var sink = mock(ConversationEventSink.class);
        IConversationMemory memory = mock(IConversationMemory.class);
        when(memory.getEventSink()).thenReturn(sink);
        GlobalVariableResolver resolver = mock(GlobalVariableResolver.class);
        when(resolver.resolveValue(anyString())).thenAnswer(inv -> inv.getArgument(0));
        var executor = new CascadingModelExecutor(registry, resolver, null, new LegacyChatExecutor(), new StreamingLegacyChatExecutor(), null,
                new CallerIdentityContext(null, null));
        var task = task();
        task.setStreamingTimeoutSeconds(1);

        var failure = assertThrows(LifecycleException.class,
                () -> executor.execute(cascade, messages(), "sys", Map.of("apiKey", "k"), task, memory, mock(AgentOrchestrator.class),
                        Map.of(), false, false, /* allowLiveStreaming */ true));
        assertTrue(failure.getMessage().contains("timed out after part of its answer was streamed"), failure.getMessage());
        verify(sink).onToken("partial ");
    }

    @Test
    @DisplayName("a live final step that ignores the cancel and sends its first token after the timeout cannot reach the client")
    void streamingFinalStepLateTokenAfterTimeout_isFenced() throws Exception {
        // The provider blocks inside its own call, deaf to interruption, so the
        // cascade's outer step timeout abandons it before any text and falls back to
        // step 0. Only then does the provider send its first token: it must not reach
        // the client next to the earlier answer. Takes about the 1 s backstop plus the
        // cascade's 5 s margin.
        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("heuristic");
        var step0 = new CascadeStep();
        step0.setType("cheap");
        step0.setConfidenceThreshold(0.9);
        var step1 = new CascadeStep();
        step1.setType("expensive");
        cascade.setSteps(List.of(step0, step1));

        var release = new CountDownLatch(1);
        var emitted = new CountDownLatch(1);
        ChatModel cheap = modelReturning("I'm not sure, I don't know.");
        StreamingChatModel expensiveStream = mock(StreamingChatModel.class);
        doAnswer(inv -> {
            StreamingChatResponseHandler h = inv.getArgument(1);
            while (true) {
                try {
                    if (release.await(30, TimeUnit.SECONDS)) {
                        break;
                    }
                } catch (InterruptedException ignored) {
                    // deaf to the cascade's cancel
                }
            }
            try {
                h.onPartialResponse("late token");
            } finally {
                emitted.countDown();
            }
            return null;
        }).when(expensiveStream).chat(any(ChatRequest.class), any(StreamingChatResponseHandler.class));
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(eq("cheap"), anyMap(), any())).thenReturn(cheap);
        ChatModel unusedBuffered = modelReturning("unused-buffered");
        when(registry.getOrCreate(eq("expensive"), anyMap(), any())).thenReturn(unusedBuffered);
        when(registry.getOrCreateStreaming(eq("expensive"), anyMap(), any())).thenReturn(expensiveStream);
        var sink = mock(ConversationEventSink.class);
        IConversationMemory memory = mock(IConversationMemory.class);
        when(memory.getEventSink()).thenReturn(sink);
        GlobalVariableResolver resolver = mock(GlobalVariableResolver.class);
        when(resolver.resolveValue(anyString())).thenAnswer(inv -> inv.getArgument(0));
        var executor = new CascadingModelExecutor(registry, resolver, null, new LegacyChatExecutor(), new StreamingLegacyChatExecutor(), null,
                new CallerIdentityContext(null, null));
        var task = task();
        task.setStreamingTimeoutSeconds(1);

        try {
            var result = executor.execute(cascade, messages(), "sys", Map.of("apiKey", "k"), task, memory, mock(AgentOrchestrator.class),
                    Map.of(), false, false, /* allowLiveStreaming */ true);
            assertEquals(0, result.stepUsed(), "no text went out before the timeout: the earlier answer stands");
        } finally {
            release.countDown();
        }
        assertTrue(emitted.await(10, TimeUnit.SECONDS), "the provider sent its late token");
        verify(sink, never()).onToken("late token");
    }

    @Test
    @DisplayName("a live final step that fails before sending any text still falls back to the best earlier answer")
    void streamingFinalStepFailsBeforeText_fallsBackToBest() throws Exception {
        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("heuristic");
        var step0 = new CascadeStep();
        step0.setType("cheap");
        step0.setConfidenceThreshold(0.9);
        var step1 = new CascadeStep();
        step1.setType("expensive");
        cascade.setSteps(List.of(step0, step1));

        ChatModel cheap = modelReturning("I'm not sure, I don't know.");
        StreamingChatModel expensiveStream = mock(StreamingChatModel.class);
        doAnswer(inv -> {
            StreamingChatResponseHandler h = inv.getArgument(1);
            h.onError(new RuntimeException("provider refused before streaming"));
            return null;
        }).when(expensiveStream).chat(any(ChatRequest.class), any(StreamingChatResponseHandler.class));
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(eq("cheap"), anyMap(), any())).thenReturn(cheap);
        ChatModel unusedBuffered = modelReturning("unused-buffered");
        when(registry.getOrCreate(eq("expensive"), anyMap(), any())).thenReturn(unusedBuffered);
        when(registry.getOrCreateStreaming(eq("expensive"), anyMap(), any())).thenReturn(expensiveStream);
        IConversationMemory memory = mock(IConversationMemory.class);
        when(memory.getEventSink()).thenReturn(mock(ConversationEventSink.class));
        GlobalVariableResolver resolver = mock(GlobalVariableResolver.class);
        when(resolver.resolveValue(anyString())).thenAnswer(inv -> inv.getArgument(0));
        var executor = new CascadingModelExecutor(registry, resolver, null, new LegacyChatExecutor(), new StreamingLegacyChatExecutor(), null,
                new CallerIdentityContext(null, null));

        var result = executor.execute(cascade, messages(), "sys", Map.of("apiKey", "k"), task(), memory, mock(AgentOrchestrator.class),
                Map.of(), false, false, /* allowLiveStreaming */ true);

        assertEquals(0, result.stepUsed(), "nothing of the failed step reached the client: the earlier answer stands");
        assertEquals("I'm not sure, I don't know.", result.response());
    }

    @Test
    @DisplayName("the live final step's finish-reason default follows the step's provider, not the task's")
    void liveFinalStepUsesTheStepsProvider() throws Exception {
        StreamingSettings.override(new StreamingSettings(null, 30));
        try {
            var cascade = new ModelCascadeConfig();
            cascade.setEnabled(true);
            cascade.setEvaluationStrategy("heuristic");
            var step0 = new CascadeStep();
            step0.setType("cheap");
            step0.setConfidenceThreshold(0.9);
            var step1 = new CascadeStep();
            // A lenient provider under a strict task ("openai"): its streams may end
            // without a finish reason.
            step1.setType("ollama");
            cascade.setSteps(List.of(step0, step1));

            ChatModel cheap = modelReturning("I'm not sure, I don't know.");
            StreamingChatModel lenientStream = mock(StreamingChatModel.class);
            doAnswer(inv -> {
                StreamingChatResponseHandler h = inv.getArgument(1);
                h.onPartialResponse("The answer is 42.");
                h.onCompleteResponse(ChatResponse.builder().aiMessage(AiMessage.from("The answer is 42.")).build());
                return null;
            }).when(lenientStream).chat(any(ChatRequest.class), any(StreamingChatResponseHandler.class));
            ChatModelRegistry registry = mock(ChatModelRegistry.class);
            when(registry.getOrCreate(eq("cheap"), anyMap(), any())).thenReturn(cheap);
            ChatModel unusedBuffered = modelReturning("unused-buffered");
            when(registry.getOrCreate(eq("ollama"), anyMap(), any())).thenReturn(unusedBuffered);
            when(registry.getOrCreateStreaming(eq("ollama"), anyMap(), any())).thenReturn(lenientStream);
            IConversationMemory memory = mock(IConversationMemory.class);
            when(memory.getEventSink()).thenReturn(mock(ConversationEventSink.class));
            GlobalVariableResolver resolver = mock(GlobalVariableResolver.class);
            when(resolver.resolveValue(anyString())).thenAnswer(inv -> inv.getArgument(0));
            var executor = new CascadingModelExecutor(registry, resolver, null, new LegacyChatExecutor(), new StreamingLegacyChatExecutor(),
                    null, new CallerIdentityContext(null, null));

            var result = executor.execute(cascade, messages(), "sys", Map.of("apiKey", "k"), task(), memory, mock(AgentOrchestrator.class),
                    Map.of(), false, false, /* allowLiveStreaming */ true);

            assertEquals(1, result.stepUsed(), "a complete lenient-provider stream is the step's answer, not a broken stream");
            assertEquals("The answer is 42.", result.response());
        } finally {
            StreamingSettings.override(null);
        }
    }

    @Test
    @DisplayName("streamed final step that times out before any text falls back to best")
    void streamingFinalStepTimesOut_fallsBackToBest() throws Exception {
        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("heuristic");
        var step0 = new CascadeStep();
        step0.setType("cheap");
        step0.setConfidenceThreshold(0.9); // hedges → escalates, becomes buffered best
        var step1 = new CascadeStep();
        step1.setType("expensive"); // last step → streamed live
        cascade.setSteps(List.of(step0, step1));

        ChatModel cheap = modelReturning("I'm not sure, I don't know.");

        // step1 streams nothing and never completes → the executor's internal timeout
        // fires and returns empty text rather than throwing.
        StreamingChatModel expensiveStream = mock(StreamingChatModel.class);
        doAnswer(inv -> null).when(expensiveStream).chat(any(ChatRequest.class), any(StreamingChatResponseHandler.class));

        ChatModel expensiveBuffered = modelReturning("unused-buffered");
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(eq("cheap"), anyMap(), any())).thenReturn(cheap);
        when(registry.getOrCreate(eq("expensive"), anyMap(), any())).thenReturn(expensiveBuffered);
        when(registry.getOrCreateStreaming(eq("expensive"), anyMap(), any())).thenReturn(expensiveStream);

        var sink = mock(ConversationEventSink.class);
        IConversationMemory memory = mock(IConversationMemory.class);
        when(memory.getEventSink()).thenReturn(sink);

        GlobalVariableResolver resolver = mock(GlobalVariableResolver.class);
        when(resolver.resolveValue(anyString())).thenAnswer(inv -> inv.getArgument(0));

        // 1s streaming timeout so the test does not wait for the 120s default.
        var task = task();
        task.setStreamingTimeoutSeconds(1);

        var executor = new CascadingModelExecutor(registry, resolver, null, new LegacyChatExecutor(), new StreamingLegacyChatExecutor(), null,
                new CallerIdentityContext(null, null));
        var result = executor.execute(cascade, messages(), "sys", Map.of("apiKey", "k"), task, memory, mock(AgentOrchestrator.class),
                Map.of(), false, false, /* allowLiveStreaming */ true);

        // A timed-out final step must not beat a real earlier answer just because
        // executeCapturing returns text instead of throwing on timeout.
        assertEquals(0, result.stepUsed(), "best (step0) must be returned when the final streamed step times out");
        assertEquals("I'm not sure, I don't know.", result.response());
    }

    @Test
    @DisplayName("cascade carries the winning step's validation metadata (truncation) to the caller")
    void winningStepValidationMetadata_isPropagated() throws Exception {
        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("heuristic");
        var step0 = new CascadeStep();
        step0.setType("cheap"); // single step → always accepted
        cascade.setSteps(List.of(step0));

        // A confident-sounding but token-limit-truncated response.
        ChatModel cheap = mock(ChatModel.class);
        when(cheap.chat(anyList())).thenReturn(ChatResponse.builder()
                .aiMessage(AiMessage.from("The full answer is definitely that we should"))
                .metadata(ChatResponseMetadata.builder()
                        .finishReason(FinishReason.LENGTH).build())
                .build());

        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(eq("cheap"), anyMap(), any())).thenReturn(cheap);

        GlobalVariableResolver resolver = mock(GlobalVariableResolver.class);
        when(resolver.resolveValue(anyString())).thenAnswer(inv -> inv.getArgument(0));
        var executor = new CascadingModelExecutor(registry, resolver, null, new LegacyChatExecutor(), new StreamingLegacyChatExecutor(), null,
                new CallerIdentityContext(null, null));

        var result = executor.execute(cascade, messages(), "sys", Map.of("apiKey", "k"), task(), mock(IConversationMemory.class),
                mock(AgentOrchestrator.class), Map.of(), false, false, false);

        // Without this, responseValidation.onTruncation is unreachable whenever
        // modelCascade is enabled — a truncated answer reaches the user silently
        // even with action "error" configured.
        assertNotNull(result.responseMetadata(), "cascade must expose the winning step's response metadata");
        assertEquals("truncated", result.responseMetadata().get("warning"));
        assertEquals("LENGTH", result.responseMetadata().get("finishReason"));
    }

    // ─── run-total token usage across escalated steps ────────────────

    private static ChatModel modelReturning(String text, int in, int out, int total) {
        ChatModel model = mock(ChatModel.class);
        when(model.chat(anyList())).thenReturn(ChatResponse.builder().aiMessage(AiMessage.from(text))
                .metadata(ChatResponseMetadata.builder()
                        .tokenUsage(new TokenUsage(in, out, total)).build())
                .build());
        return model;
    }

    /**
     * {@code runCostUsd} has always been a run total while {@code tokenUsage}
     * reported only the accepted step, so an escalating cascade produced a ledger
     * entry whose token counts contradicted its own dollar figure — and
     * under-reported the tokens of every model that was tried and discarded.
     */
    @Test
    @DisplayName("tokenUsage is the sum over every attempted step, not the accepted one")
    void tokenUsageAccumulatedAcrossEscalatedSteps() throws Exception {
        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("heuristic");
        var cheap = new CascadeStep();
        cheap.setType("cheap");
        cheap.setConfidenceThreshold(0.9);
        var mid = new CascadeStep();
        mid.setType("mid");
        mid.setConfidenceThreshold(0.9);
        var strong = new CascadeStep();
        strong.setType("strong"); // last step → always accepted
        cascade.setSteps(List.of(cheap, mid, strong));

        ChatModel cheapModel = modelReturning("I'm not sure, I don't know.", 10, 1, 11);
        ChatModel midModel = modelReturning("Hmm, maybe? I don't know.", 20, 2, 22);
        ChatModel strongModel = modelReturning("The answer is 42. This is definitely correct and complete.", 30, 3, 33);

        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(eq("cheap"), anyMap(), any())).thenReturn(cheapModel);
        when(registry.getOrCreate(eq("mid"), anyMap(), any())).thenReturn(midModel);
        when(registry.getOrCreate(eq("strong"), anyMap(), any())).thenReturn(strongModel);

        var result = run(registry, cascade, new SimpleMeterRegistry());

        assertEquals(2, result.stepUsed(), "the last step must be the accepted one");
        assertNotNull(result.tokenUsage());
        assertEquals(60L, ((Number) result.tokenUsage().get("inputTokens")).longValue(),
                "all three attempted steps' input tokens must be totalled");
        assertEquals(6L, ((Number) result.tokenUsage().get("outputTokens")).longValue());
        assertEquals(66L, ((Number) result.tokenUsage().get("totalTokens")).longValue());
    }

    @Test
    @DisplayName("a step that reports no token usage leaves the run total untouched")
    void stepWithoutTokenUsageDoesNotZeroTheRunTotal() throws Exception {
        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("heuristic");
        var cheap = new CascadeStep();
        cheap.setType("cheap");
        cheap.setConfidenceThreshold(0.9);
        var strong = new CascadeStep();
        strong.setType("strong");
        cascade.setSteps(List.of(cheap, strong));

        ChatModel cheapModel = modelReturning("I'm not sure, I don't know.", 10, 1, 11);
        // No metadata at all — a provider that reports nothing.
        ChatModel strongModel = modelReturning("The answer is 42. This is definitely correct and complete.");

        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(eq("cheap"), anyMap(), any())).thenReturn(cheapModel);
        when(registry.getOrCreate(eq("strong"), anyMap(), any())).thenReturn(strongModel);

        var result = run(registry, cascade, new SimpleMeterRegistry());

        assertNotNull(result.tokenUsage());
        assertEquals(10L, ((Number) result.tokenUsage().get("inputTokens")).longValue());
        assertEquals(11L, ((Number) result.tokenUsage().get("totalTokens")).longValue());
    }
}
