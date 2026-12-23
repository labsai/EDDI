/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.lifecycle.exceptions.AgentConfigurationRefusal;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.configs.shared.RetryConfiguration;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.engine.hitl.tools.ToolApprovalRequiredException;
import ai.labs.eddi.engine.lifecycle.ConversationEventSink;
import ai.labs.eddi.engine.lifecycle.exceptions.LifecycleException;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.CascadeStep;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.ModelCascadeConfig;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.modules.templating.ITemplatingEngine;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.ChatResponseMetadata;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.output.TokenUsage;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import java.net.ConnectException;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Coverage-focused tests for the newer {@link CascadingModelExecutor} paths:
 * agent mode, live streaming of the final step, cost/duration ceilings, timeout
 * escalation, and the convertToObject/jsonMode downgrade.
 */
@DisplayName("CascadingModelExecutor — Coverage")
class CascadingModelExecutorCoverageTest {

    private static IConversationMemory memory(ConversationEventSink sink) {
        IConversationMemory memory = mock(IConversationMemory.class);
        when(memory.getEventSink()).thenReturn(sink);
        return memory;
    }

    private static LlmConfiguration.Task task() {
        var task = new LlmConfiguration.Task();
        task.setId("t");
        task.setType("openai");
        task.setParameters(Map.of("apiKey", "test-key"));
        var retry = new RetryConfiguration();
        retry.setMaxAttempts(1);
        retry.setBackoffDelayMs(1L);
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

    private static ChatModel modelWithTokens(String text, int in, int out) {
        ChatModel model = mock(ChatModel.class);
        ChatResponseMetadata md = mock(ChatResponseMetadata.class);
        when(md.finishReason()).thenReturn(null);
        when(md.tokenUsage()).thenReturn(new TokenUsage(in, out, in + out));
        ChatResponse resp = mock(ChatResponse.class);
        when(resp.aiMessage()).thenReturn(AiMessage.from(text));
        when(resp.metadata()).thenReturn(md);
        when(model.chat(anyList())).thenReturn(resp);
        return model;
    }

    private CascadingModelExecutor executor(ChatModelRegistry registry, MeterRegistry mr) {
        GlobalVariableResolver resolver = mock(GlobalVariableResolver.class);
        when(resolver.resolveValue(anyString())).thenAnswer(inv -> inv.getArgument(0));
        return new CascadingModelExecutor(registry, resolver, null, new LegacyChatExecutor(), new StreamingLegacyChatExecutor(), mr,
                new CallerIdentityContext(null, null));
    }

    // Same as executor(...) but wired with a real (mock) templating engine so the
    // step-parameter templating path in templateParams() is actually exercised.
    private CascadingModelExecutor executorWithTemplating(ChatModelRegistry registry, ITemplatingEngine templatingEngine) {
        GlobalVariableResolver resolver = mock(GlobalVariableResolver.class);
        when(resolver.resolveValue(anyString())).thenAnswer(inv -> inv.getArgument(0));
        return new CascadingModelExecutor(registry, resolver, templatingEngine, new LegacyChatExecutor(), new StreamingLegacyChatExecutor(), null,
                new CallerIdentityContext(null, null));
    }

    // ─── Agent mode ──────────────────────────────────────────────────

    @Test
    @DisplayName("agent mode — uses orchestrator result and propagates agentResult")
    void agentMode_usesOrchestrator() throws Exception {
        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("none");
        var step = new CascadeStep();
        step.setType("openai");
        cascade.setSteps(List.of(step));

        var task = task();
        task.setEnableBuiltInTools(true); // → isAgentMode() == true

        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(anyString(), anyMap(), any())).thenReturn(mock(ChatModel.class));

        AgentOrchestrator orchestrator = mock(AgentOrchestrator.class);
        when(orchestrator.executeIfToolsEnabled(any(), anyString(), anyList(), any(), any(), any(), anyInt(), anyInt(), any(), any()))
                .thenReturn(new AgentOrchestrator.ExecutionResult("agent answer", List.of(Map.of("type", "tool_call"))));

        var result = executor(registry, null).execute(cascade, messages(), "sys", Map.of("apiKey", "k"), task, memory(null), orchestrator,
                Map.of(), false, false, false);

        assertEquals("agent answer", result.response());
        assertNotNull(result.agentResult());
    }

    @Test
    @DisplayName("answerMode tool with no other tool — every step runs the tool loop, so the reply tool is offered")
    void answerToolMode_withoutOtherTools_usesOrchestrator() throws Exception {
        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("none");
        var step = new CascadeStep();
        step.setType("openai");
        cascade.setSteps(List.of(step));

        var task = task();
        task.setAnswerMode("tool");
        assertFalse(task.isAgentMode(), "no other tool: not agent mode");

        ChatModel model = modelReturning("legacy answer");
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(anyString(), anyMap(), any())).thenReturn(model);

        AgentOrchestrator orchestrator = mock(AgentOrchestrator.class);
        when(orchestrator.executeIfToolsEnabled(any(), anyString(), anyList(), any(), any(), any(), anyInt(), anyInt(), any(), any()))
                .thenReturn(new AgentOrchestrator.ExecutionResult("{\"htmlResponseText\":\"hi\"}", List.of()));

        var result = executor(registry, null).execute(cascade, messages(), "sys", Map.of("apiKey", "k"), task, memory(null), orchestrator,
                Map.of(), false, true, false);

        assertEquals("{\"htmlResponseText\":\"hi\"}", result.response());
        assertNotNull(result.agentResult());
        verify(model, never()).chat(anyList());
    }

    @Test
    @DisplayName("agent mode + structured_output — downgraded (no wrapper), evaluated heuristically")
    void agentMode_structuredOutputDowngraded() throws Exception {
        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("structured_output");
        var step1 = new CascadeStep();
        step1.setType("openai");
        step1.setConfidenceThreshold(0.9);
        var step2 = new CascadeStep();
        step2.setType("openai");
        cascade.setSteps(List.of(step1, step2));

        var task = task();
        task.setEnableBuiltInTools(true);

        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(anyString(), anyMap(), any())).thenReturn(mock(ChatModel.class));

        AgentOrchestrator orchestrator = mock(AgentOrchestrator.class);
        // Hedging → heuristic ~0.4 < 0.9 → escalate to step 2 (last, accepted).
        when(orchestrator.executeIfToolsEnabled(any(), anyString(), anyList(), any(), any(), any(), anyInt(), anyInt(), any(), any()))
                .thenReturn(new AgentOrchestrator.ExecutionResult("I'm not sure, I don't know.", List.of()));

        var result = executor(registry, null).execute(cascade, messages(), "sys", Map.of("apiKey", "k"), task, memory(null), orchestrator,
                Map.of(), false, false, false);

        assertEquals(1, result.stepUsed());
    }

    @Test
    @DisplayName("agent mode + structured_output with a judge that has no type — downgraded to the heuristic, not to a judge that never exists")
    void agentMode_structuredOutputWithATypelessJudge_usesTheHeuristic() throws Exception {
        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("structured_output");
        // Only prices, no type: no judge can be built from this.
        cascade.setJudgeModel(new LlmConfiguration.JudgeModelConfig());
        var step1 = new CascadeStep();
        step1.setType("openai");
        step1.setConfidenceThreshold(0.5);
        var step2 = new CascadeStep();
        step2.setType("openai");
        cascade.setSteps(List.of(step1, step2));

        var task = task();
        task.setEnableBuiltInTools(true);

        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(anyString(), anyMap(), any())).thenReturn(mock(ChatModel.class));

        AgentOrchestrator orchestrator = mock(AgentOrchestrator.class);
        when(orchestrator.executeIfToolsEnabled(any(), anyString(), anyList(), any(), any(), any(), anyInt(), anyInt(), any(), any()))
                .thenReturn(new AgentOrchestrator.ExecutionResult("The capital of France is Paris.", List.of()));

        var result = executor(registry, null).execute(cascade, messages(), "sys", Map.of("apiKey", "k"), task, memory(null), orchestrator,
                Map.of(), false, false, false);

        assertEquals(0, result.stepUsed(), "a confident answer is accepted by the heuristic, not escalated at confidence 0.0");
    }

    @Test
    @DisplayName("agent mode with no tools active — falls back to legacy execution")
    void agentMode_noToolsFallsBackToLegacy() throws Exception {
        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("none");
        var step = new CascadeStep();
        step.setType("openai");
        cascade.setSteps(List.of(step));

        var task = task();
        task.setEnableBuiltInTools(true);

        ChatModel model = modelReturning("legacy answer");
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(anyString(), anyMap(), any())).thenReturn(model);

        AgentOrchestrator orchestrator = mock(AgentOrchestrator.class);
        when(orchestrator.executeIfToolsEnabled(any(), anyString(), anyList(), any(), any(), any(), anyInt(), anyInt(), any(), any()))
                .thenReturn(null); // no
        // tools

        var result = executor(registry, null).execute(cascade, messages(), "sys", Map.of("apiKey", "k"), task, memory(null), orchestrator,
                Map.of(), false, false, false);

        assertEquals("legacy answer", result.response());
        assertNull(result.agentResult());
    }

    @Test
    @DisplayName("agent-mode step throws ToolApprovalRequiredException — rethrown, never demoted to escalation")
    void agentMode_toolApprovalRequired_rethrown() throws Exception {
        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEnableInAgentMode(true);
        cascade.setEvaluationStrategy("none");
        // Two steps: a pause on the FIRST must NOT be swallowed into escalation.
        var step1 = new CascadeStep();
        step1.setType("openai");
        step1.setConfidenceThreshold(0.5);
        var step2 = new CascadeStep();
        step2.setType("anthropic");
        cascade.setSteps(List.of(step1, step2));

        var task = task();
        task.setEnableBuiltInTools(true); // → isAgentMode() == true

        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(anyString(), anyMap(), any())).thenReturn(mock(ChatModel.class));

        var pause = new ToolApprovalRequiredException("needs human approval", null);
        AgentOrchestrator orchestrator = mock(AgentOrchestrator.class);
        doThrow(pause).when(orchestrator)
                .executeIfToolsEnabled(any(), anyString(), anyList(), any(), any(), any(), anyInt(), anyInt(), any(), any());

        var thrown = assertThrows(ToolApprovalRequiredException.class,
                () -> executor(registry, null).execute(cascade, messages(), "sys", Map.of("apiKey", "k"), task, memory(null),
                        orchestrator, Map.of(), false, false, false));

        assertSame(pause, thrown, "the exact pause signal must propagate unchanged (not demoted to a failed step)");
    }

    // ─── Live streaming of the final step ────────────────────────────

    @Test
    @DisplayName("final step streamed live — tokens emitted, streamedLive=true, no double emit")
    void streaming_finalStepLive() throws Exception {
        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("none");
        var step = new CascadeStep();
        step.setType("openai");
        cascade.setSteps(List.of(step));

        var sink = mock(ConversationEventSink.class);

        StreamingChatModel streaming = mock(StreamingChatModel.class);
        doAnswer(inv -> {
            StreamingChatResponseHandler h = inv.getArgument(1);
            h.onPartialResponse("Hello ");
            h.onPartialResponse("world");
            h.onCompleteResponse(ChatResponse.builder().aiMessage(AiMessage.from("Hello world"))
                    .metadata(ChatResponseMetadata.builder().finishReason(FinishReason.STOP).build()).build());
            return null;
        }).when(streaming).chat(any(ChatRequest.class), any(StreamingChatResponseHandler.class));

        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(anyString(), anyMap(), any())).thenReturn(mock(ChatModel.class));
        when(registry.getOrCreateStreaming(anyString(), anyMap(), any())).thenReturn(streaming);

        var result = executor(registry, null).execute(cascade, messages(), "sys", Map.of("apiKey", "k"), task(), memory(sink),
                mock(AgentOrchestrator.class), Map.of(), false, false, /* allowLiveStreaming */ true);

        assertEquals("Hello world", result.response());
        assertTrue(result.streamedLive(), "final step should be streamed live");
        verify(sink, times(2)).onToken(anyString());
    }

    @Test
    @DisplayName("returnBestAcrossSteps does NOT supersede a live-streamed final step (avoids stream mismatch)")
    void returnBestAcrossSteps_keepsStreamedFinalStep() throws Exception {
        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("heuristic");
        cascade.setReturnBestAcrossSteps(true);

        var step1 = new CascadeStep();
        step1.setType("cheap");
        step1.setConfidenceThreshold(0.99); // confident (0.8) but forced to escalate
        var step2 = new CascadeStep();
        step2.setType("expensive"); // last — streamed live
        cascade.setSteps(List.of(step1, step2));

        var sink = mock(ConversationEventSink.class);

        ChatModel cheap = modelReturning("A thorough, confident, well-structured answer to the question.");
        StreamingChatModel expensiveStream = mock(StreamingChatModel.class);
        doAnswer(inv -> {
            StreamingChatResponseHandler h = inv.getArgument(1);
            h.onPartialResponse("I'm not sure, I don't know."); // hedging → heuristic ~0.4
            h.onCompleteResponse(ChatResponse.builder().aiMessage(AiMessage.from("I'm not sure, I don't know."))
                    .metadata(ChatResponseMetadata.builder().finishReason(FinishReason.STOP).build()).build());
            return null;
        }).when(expensiveStream).chat(any(ChatRequest.class), any(StreamingChatResponseHandler.class));

        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(eq("cheap"), anyMap(), any())).thenReturn(cheap);
        when(registry.getOrCreate(eq("expensive"), anyMap(), any())).thenReturn(mock(ChatModel.class));
        when(registry.getOrCreateStreaming(eq("expensive"), anyMap(), any())).thenReturn(expensiveStream);

        var result = executor(registry, null).execute(cascade, messages(), "sys", Map.of("apiKey", "k"), task(), memory(sink),
                mock(AgentOrchestrator.class), Map.of(), false, false, /* allowLiveStreaming */ true);

        assertEquals(1, result.stepUsed(), "the streamed final step must be kept, not superseded by the earlier better step");
        assertTrue(result.streamedLive());
    }

    @Test
    @DisplayName("live-streamed step is NOT cancelled by a tiny per-step timeout (runs to completion)")
    void streaming_ignoresPerStepTimeout() throws Exception {
        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("none");
        var step = new CascadeStep();
        step.setType("openai");
        step.setTimeoutMs(5L); // tiny — would cancel a buffered call, must NOT cancel the stream
        cascade.setSteps(List.of(step));

        var sink = mock(ConversationEventSink.class);
        StreamingChatModel streaming = mock(StreamingChatModel.class);
        doAnswer(inv -> {
            StreamingChatResponseHandler h = inv.getArgument(1);
            Thread.sleep(120); // slower than the 5ms per-step timeout
            h.onPartialResponse("streamed answer");
            h.onCompleteResponse(ChatResponse.builder().aiMessage(AiMessage.from("streamed answer"))
                    .metadata(ChatResponseMetadata.builder().finishReason(FinishReason.STOP).build()).build());
            return null;
        }).when(streaming).chat(any(ChatRequest.class), any(StreamingChatResponseHandler.class));

        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(anyString(), anyMap(), any())).thenReturn(mock(ChatModel.class));
        when(registry.getOrCreateStreaming(anyString(), anyMap(), any())).thenReturn(streaming);

        var result = executor(registry, null).execute(cascade, messages(), "sys", Map.of("apiKey", "k"), task(), memory(sink),
                mock(AgentOrchestrator.class), Map.of(), false, false, /* allowLiveStreaming */ true);

        assertEquals("streamed answer", result.response(), "the tiny per-step timeout must not cancel the live stream");
        assertTrue(result.streamedLive());
    }

    @Test
    @DisplayName("streaming allowed but provider has no streaming model — falls back to buffered")
    void streaming_noStreamingModel_buffered() throws Exception {
        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("none");
        var step = new CascadeStep();
        step.setType("openai");
        cascade.setSteps(List.of(step));

        var sink = mock(ConversationEventSink.class);
        ChatModel model = modelReturning("buffered answer");
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(anyString(), anyMap(), any())).thenReturn(model);
        when(registry.getOrCreateStreaming(anyString(), anyMap(), any())).thenReturn(null); // no streaming support

        var result = executor(registry, null).execute(cascade, messages(), "sys", Map.of("apiKey", "k"), task(), memory(sink),
                mock(AgentOrchestrator.class), Map.of(), false, false, true);

        assertEquals("buffered answer", result.response());
        assertFalse(result.streamedLive());
    }

    // ─── Cost ceiling ────────────────────────────────────────────────

    @Test
    @DisplayName("cost ceiling — stops escalating and returns best; metric recorded")
    void costCeiling_stopsEscalation() throws Exception {
        var meter = new SimpleMeterRegistry();

        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("heuristic");
        cascade.setMaxCostPerRun(1.0);

        var step1 = new CascadeStep();
        step1.setType("openai");
        step1.setConfidenceThreshold(0.99); // force escalation
        step1.setInputPricePer1M(1.0);
        step1.setOutputPricePer1M(1.0);

        var step2 = new CascadeStep();
        step2.setType("anthropic");
        cascade.setSteps(List.of(step1, step2));

        // step0: 1M+1M tokens @ $1/1M each = $2 > $1 ceiling.
        ChatModel model0 = modelWithTokens("A confident and complete first answer to the question.", 1_000_000, 1_000_000);
        ChatModel model1 = modelReturning("second");
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(eq("openai"), anyMap(), any())).thenReturn(model0);
        when(registry.getOrCreate(eq("anthropic"), anyMap(), any())).thenReturn(model1);

        var result = executor(registry, meter).execute(cascade, messages(), "sys", Map.of("apiKey", "k"), task(), memory(null),
                mock(AgentOrchestrator.class), Map.of(), false, false, false);

        assertEquals(0, result.stepUsed(), "cost ceiling should stop before step 2");
        assertEquals(2.0, result.runCostUsd(), 0.001);
        assertEquals(1.0, meter.find("eddi.llm.cascade.ceiling.exceeded").tag("kind", "cost").counter().count(), 0.001);
        verify(model1, never()).chat(anyList());
    }

    // ─── Timeout escalation + duration ceiling ───────────────────────

    @Test
    @DisplayName("step timeout — escalates to next step")
    void timeout_escalates() throws Exception {
        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("none");

        var step1 = new CascadeStep();
        step1.setType("slow");
        step1.setConfidenceThreshold(0.5);
        step1.setTimeoutMs(30L);

        var step2 = new CascadeStep();
        step2.setType("fast");
        step2.setTimeoutMs(5000L);
        cascade.setSteps(List.of(step1, step2));

        ChatModel slow = mock(ChatModel.class);
        when(slow.chat(anyList())).thenAnswer(inv -> {
            Thread.sleep(500);
            return ChatResponse.builder().aiMessage(AiMessage.from("late")).build();
        });
        ChatModel fast = modelReturning("on time");
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(eq("slow"), anyMap(), any())).thenReturn(slow);
        when(registry.getOrCreate(eq("fast"), anyMap(), any())).thenReturn(fast);

        var result = executor(registry, null).execute(cascade, messages(), "sys", Map.of("apiKey", "k"), task(),
                memory(mock(ConversationEventSink.class)),
                mock(AgentOrchestrator.class), Map.of(), false, false, false);

        assertEquals(1, result.stepUsed());
        assertEquals("on time", result.response());
        assertEquals("timeout", result.trace().get(0).get("status"));
    }

    // The duration-ceiling tests drive the cascade's clock by hand: each model
    // advances it as it answers, so the ceiling depends on the steps' simulated
    // durations alone and never on how fast a CI runner schedules a thread. The
    // budgets are seconds, so the real-time bound on each step's future (capped to
    // the remaining budget) is far longer than any instantly-answering mock needs.
    // A 50-60 ms real budget used to cap step 0's own timeout and time it out on a
    // loaded runner.

    private static ChatModel modelAdvancing(AtomicLong clock, long elapseMs, String text) {
        ChatModel model = mock(ChatModel.class);
        when(model.chat(anyList())).thenAnswer(inv -> {
            clock.addAndGet(elapseMs);
            return ChatResponse.builder().aiMessage(AiMessage.from(text)).build();
        });
        return model;
    }

    @Test
    @DisplayName("a streaming lookup that finds no streaming model is not subtracted twice: the buffered model still gets the rest of the budget")
    void streamingLookupTimeIsTakenOffTheBufferedStepOnce() throws Exception {
        var clock = new AtomicLong(1_000_000L);
        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("none");
        cascade.setMaxTotalDurationMs(1_000L);
        var only = new CascadeStep();
        only.setType("only");
        only.setTimeoutMs(30_000L);
        cascade.setSteps(List.of(only));
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        // 600 of the 1000 ms are spent finding out that the provider cannot stream.
        when(registry.getOrCreateStreaming(eq("only"), anyMap(), any())).thenAnswer(inv -> {
            clock.addAndGet(600L);
            return null;
        });
        // Built before the stubbing: a mock created inside thenReturn(...) breaks it.
        ChatModel buffered = modelReturning("A complete answer from the buffered model.");
        when(registry.getOrCreate(eq("only"), anyMap(), any())).thenReturn(buffered);
        var executor = executor(registry, null);
        executor.setClock(clock::get);

        var result = executor.execute(cascade, messages(), "sys", Map.of("apiKey", "k"), task(), memory(mock(ConversationEventSink.class)),
                mock(AgentOrchestrator.class), Map.of(), false, false, true);

        assertEquals("A complete answer from the buffered model.", result.response(), "400 ms were left, not -200");
    }

    @Test
    @DisplayName("duration ceiling — a slow first step exhausts the budget, best is returned")
    void durationCeiling_returnsBest() throws Exception {
        var clock = new AtomicLong(1_000_000L);

        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("heuristic");
        cascade.setMaxTotalDurationMs(10_000L);

        var step1 = new CascadeStep();
        step1.setType("a");
        step1.setConfidenceThreshold(0.99); // escalate
        step1.setTimeoutMs(30_000L);

        var step2 = new CascadeStep();
        step2.setType("b");
        step2.setTimeoutMs(30_000L);
        cascade.setSteps(List.of(step1, step2));

        // step0 answers, but takes 15 s of the 10 s budget → the ceiling fires
        // before step1 and the best (step0) is returned; step1 is never called.
        ChatModel a = modelAdvancing(clock, 15_000L, "A decent first answer with enough length to score well.");
        ChatModel b = modelReturning("never used");
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(eq("a"), anyMap(), any())).thenReturn(a);
        when(registry.getOrCreate(eq("b"), anyMap(), any())).thenReturn(b);

        var executor = executor(registry, null);
        executor.setClock(clock::get);
        var result = executor.execute(cascade, messages(), "sys", Map.of("apiKey", "k"), task(), memory(null),
                mock(AgentOrchestrator.class), Map.of(), false, false, false);

        assertEquals(0, result.stepUsed(), "best (step 0) is returned once the duration budget is spent");
        assertEquals("A decent first answer with enough length to score well.", result.response());
        assertEquals(15_000L, ((Number) result.trace().get(0).get("durationMs")).longValue(), "the step is timed on the cascade's clock");
        verify(b, never()).chat(anyList());
    }

    @Test
    @DisplayName("duration ceiling — deterministic: budget spent by a slow middle step, best (step 0) returned; metric recorded")
    void durationCeiling_deterministicReturnsBestAndRecordsMetric() throws Exception {
        var meter = new SimpleMeterRegistry();
        var clock = new AtomicLong(1_000_000L);

        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("heuristic");
        cascade.setMaxTotalDurationMs(20_000L);

        // step0: answers after 12 s, but its threshold forces an escalation, so it
        // becomes the best-so-far result (stepUsed == 0).
        var step0 = new CascadeStep();
        step0.setType("a");
        step0.setConfidenceThreshold(0.99);
        step0.setTimeoutMs(30_000L);

        // step1: its 30 s timeout is capped to the 8 s left of the budget; it spends
        // exactly those 8 s and fails, so elapsed == maxTotalDurationMs at step2's
        // pre-step check — the boundary the ceiling must treat as spent.
        var step1 = new CascadeStep();
        step1.setType("b");
        step1.setConfidenceThreshold(0.99);
        step1.setTimeoutMs(30_000L);

        // step2: never reached — the duration ceiling returns before it starts.
        var step2 = new CascadeStep();
        step2.setType("c");
        step2.setTimeoutMs(30_000L);
        cascade.setSteps(List.of(step0, step1, step2));

        ChatModel a = modelAdvancing(clock, 12_000L, "A confident and complete first answer to the question.");
        ChatModel b = mock(ChatModel.class);
        when(b.chat(anyList())).thenAnswer(inv -> {
            clock.addAndGet(8_000L);
            throw new IllegalStateException("provider stalled");
        });
        ChatModel c = modelReturning("never used");
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(eq("a"), anyMap(), any())).thenReturn(a);
        when(registry.getOrCreate(eq("b"), anyMap(), any())).thenReturn(b);
        when(registry.getOrCreate(eq("c"), anyMap(), any())).thenReturn(c);

        var executor = executor(registry, meter);
        executor.setClock(clock::get);
        var result = executor.execute(cascade, messages(), "sys", Map.of("apiKey", "k"), task(), memory(null),
                mock(AgentOrchestrator.class), Map.of(), false, false, false);

        assertEquals(0, result.stepUsed(), "duration ceiling returns the best (step 0)");
        assertEquals("A confident and complete first answer to the question.", result.response());
        assertEquals(1.0, meter.find("eddi.llm.cascade.ceiling.exceeded").tag("kind", "duration").counter().count(), 0.001,
                "the duration ceiling metric must be recorded once");
        // step1's model timeout was clamped to the 8 s the budget had left, not its
        // own 30 s (step0 had the full 20 s).
        assertEquals(20_000L, result.trace().get(0).get("modelTimeoutClampedMs"));
        assertEquals(8_000L, result.trace().get(1).get("modelTimeoutClampedMs"));
        verify(c, never()).chat(anyList());
    }

    // ─── convertToObject downgrade + jsonMode ────────────────────────

    @Test
    @DisplayName("convertToObject=true — structured_output downgraded, jsonMode honored")
    void convertToObject_downgradesAndUsesJsonMode() throws Exception {
        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("structured_output");
        var step = new CascadeStep();
        step.setType("openai");
        cascade.setSteps(List.of(step));

        // Stub both the JSON-mode (ChatRequest) and plain (List) calls.
        ChatModel model = mock(ChatModel.class);
        var resp = ChatResponse.builder().aiMessage(AiMessage.from("{\"answer\":\"ok\"}")).build();
        when(model.chat(any(ChatRequest.class))).thenReturn(resp);
        when(model.chat(anyList())).thenReturn(resp);
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(anyString(), anyMap(), any())).thenReturn(model);

        var result = executor(registry, null).execute(cascade, messages(), "sys", Map.of("apiKey", "k"), task(), memory(null),
                mock(AgentOrchestrator.class), Map.of(), /* jsonMode */ true, /* convertToObject */ true, false);

        // Response is NOT unwrapped by the confidence wrapper (structured_output was
        // downgraded).
        assertEquals("{\"answer\":\"ok\"}", result.response());
        verify(model).chat(any(ChatRequest.class));
    }

    // ─── unknown strategy runtime path ───────────────────────────────

    @Test
    @DisplayName("strategy 'parallel' at runtime — runs sequentially without error")
    void parallelStrategy_runsSequentially() throws Exception {
        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setStrategy("parallel");
        cascade.setEvaluationStrategy("none");
        var step = new CascadeStep();
        step.setType("openai");
        cascade.setSteps(List.of(step));

        ChatModel model = modelReturning("ok");
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(anyString(), anyMap(), any())).thenReturn(model);

        var result = executor(registry, null).execute(cascade, messages(), "sys", Map.of("apiKey", "k"), task(), memory(null),
                mock(AgentOrchestrator.class), Map.of(), false, false, false);
        assertEquals("ok", result.response());
    }

    @Test
    @DisplayName("step error (not last) with event sink — 'error' escalation event emitted")
    void error_escalatesWithSink() throws Exception {
        var sink = mock(ConversationEventSink.class);
        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("none");

        var step1 = new CascadeStep();
        step1.setType("bad");
        step1.setConfidenceThreshold(0.5);
        step1.setTimeoutMs(5000L);
        var step2 = new CascadeStep();
        step2.setType("good");
        step2.setTimeoutMs(5000L);
        cascade.setSteps(List.of(step1, step2));

        ChatModel bad = mock(ChatModel.class);
        when(bad.chat(anyList())).thenThrow(new RuntimeException("boom")); // non-retryable → 'error'
        ChatModel good = modelReturning("recovered");
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(eq("bad"), anyMap(), any())).thenReturn(bad);
        when(registry.getOrCreate(eq("good"), anyMap(), any())).thenReturn(good);

        var result = executor(registry, null).execute(cascade, messages(), "sys", Map.of("apiKey", "k"), task(), memory(sink),
                mock(AgentOrchestrator.class), Map.of(), false, false, false);

        assertEquals(1, result.stepUsed());
        assertEquals("recovered", result.response());
        verify(sink).onCascadeEscalation(eq(0), eq(1), anyDouble(), anyDouble(), eq("error"), anyLong());
    }

    @Test
    @DisplayName("retryable error (rate limit) not last — classified 'retryable_error' and escalates")
    void retryableError_escalates() throws Exception {
        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("none");

        var step1 = new CascadeStep();
        step1.setType("limited");
        step1.setConfidenceThreshold(0.5);
        step1.setTimeoutMs(5000L);
        var step2 = new CascadeStep();
        step2.setType("ok");
        step2.setTimeoutMs(5000L);
        cascade.setSteps(List.of(step1, step2));

        ChatModel limited = mock(ChatModel.class);
        when(limited.chat(anyList())).thenThrow(new RuntimeException("429 rate limit exceeded"));
        ChatModel ok = modelReturning("recovered");
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(eq("limited"), anyMap(), any())).thenReturn(limited);
        when(registry.getOrCreate(eq("ok"), anyMap(), any())).thenReturn(ok);

        var result = executor(registry, null).execute(cascade, messages(), "sys", Map.of("apiKey", "k"), task(), memory(null),
                mock(AgentOrchestrator.class), Map.of(), false, false, false);

        assertEquals(1, result.stepUsed());
        assertEquals("retryable_error", result.trace().get(0).get("status"));
    }

    @Test
    @DisplayName("typed transient exception (ConnectException) not last — classified retryable and escalates")
    void typedRetryableError_escalates() throws Exception {
        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("none");

        var step1 = new CascadeStep();
        step1.setType("down");
        step1.setConfidenceThreshold(0.5);
        step1.setTimeoutMs(5000L);
        var step2 = new CascadeStep();
        step2.setType("up");
        step2.setTimeoutMs(5000L);
        cascade.setSteps(List.of(step1, step2));

        ChatModel down = mock(ChatModel.class);
        // Wrap the checked ConnectException as a cause (message itself does not match).
        when(down.chat(anyList())).thenThrow(new RuntimeException("network fault", new ConnectException("refused")));
        ChatModel up = modelReturning("recovered");
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(eq("down"), anyMap(), any())).thenReturn(down);
        when(registry.getOrCreate(eq("up"), anyMap(), any())).thenReturn(up);

        var result = executor(registry, null).execute(cascade, messages(), "sys", Map.of("apiKey", "k"), task(), memory(null),
                mock(AgentOrchestrator.class), Map.of(), false, false, false);

        assertEquals(1, result.stepUsed());
        assertEquals("retryable_error", result.trace().get(0).get("status"));
    }

    // ─── step-param templating + credential skip ─────────────────────

    @Test
    @DisplayName("step params — templated values are resolved, credential keys skip the template engine")
    void templateParams_resolvesValues_skipsCredentialKeys() throws Exception {
        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("none");
        var step = new CascadeStep();
        step.setType("openai");
        // A templated model name AND a credential — the credential must NOT be
        // templated.
        step.setParameters(Map.of("model", "{properties.tier}", "apiKey", "secret-key"));
        cascade.setSteps(List.of(step));

        ITemplatingEngine templatingEngine = mock(ITemplatingEngine.class);
        when(templatingEngine.processTemplate(eq("{properties.tier}"), anyMap())).thenReturn("gpt-4o");

        ChatModel model = modelReturning("answer");
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(anyString(), anyMap(), any())).thenReturn(model);

        var templateData = Map.<String, Object>of("properties", Map.of("tier", "gpt-4o"));
        var result = executorWithTemplating(registry, templatingEngine).execute(cascade, messages(), "sys", Map.of("apiKey", "k"), task(),
                memory(null), mock(AgentOrchestrator.class), templateData, false, false, false);

        assertEquals("answer", result.response());
        // The templated model name flows into the trace (resolveModelName picks the
        // "model" key).
        assertEquals("gpt-4o", result.trace().get(0).get("model"), "templated model name should be resolved for the trace");
        // The template engine ran for the model value...
        verify(templatingEngine).processTemplate(eq("{properties.tier}"), anyMap());
        // ...but NEVER for the credential value — apiKey is in TEMPLATE_SKIP_PARAMS.
        verify(templatingEngine, never()).processTemplate(eq("secret-key"), anyMap());
    }

    @Test
    @DisplayName("a named OpenAI-compatible step without a model traces the preset default, not the bare type")
    void compatibleProviderStepTracesPresetDefaultModel() throws Exception {
        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("none");
        var step = new CascadeStep();
        step.setType("xai");
        cascade.setSteps(List.of(step));

        ChatModel answering = modelReturning("answer");
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(anyString(), anyMap(), any())).thenReturn(answering);

        var result = executor(registry, null).execute(cascade, messages(), "sys", Map.of("apiKey", "k"), task(), memory(null),
                mock(AgentOrchestrator.class), Map.of(), false, false, false);

        assertEquals("grok-4.7", result.trace().get(0).get("model"));
    }

    @Test
    @DisplayName("review #2: a vault reference conversation data put into a cascade step parameter is refused, never resolved")
    void stepParams_injectedVaultReference_refused() throws Exception {
        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("none");
        var step = new CascadeStep();
        step.setType("openai");
        step.setParameters(Map.of("modelName", "{context.tier}"));
        cascade.setSteps(List.of(step));

        ITemplatingEngine templatingEngine = mock(ITemplatingEngine.class);
        when(templatingEngine.processTemplate(eq("{context.tier}"), anyMap())).thenReturn("${vault:other-agent-key}");
        ChatModelRegistry registry = mock(ChatModelRegistry.class);

        var failure = assertThrows(IllegalArgumentException.class, () -> executorWithTemplating(registry, templatingEngine).execute(cascade,
                messages(), "sys", Map.of("apiKey", "k"), task(), memory(null), mock(AgentOrchestrator.class), Map.of("context", Map.of()),
                false, false, false));

        assertTrue(failure.getMessage().contains("Cascade step 0 parameter 'modelName' contains the reference ${vault:other-agent-key}"),
                failure.getMessage());
        verify(registry, never()).getOrCreate(anyString(), anyMap(), any());
    }

    @Test
    @DisplayName("review #2: the judge's parameters go through the same guard, and a refusal is not hidden by the heuristic fallback")
    void judgeParams_injectedVaultReference_refused() throws Exception {
        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("judge_model");
        var judge = new LlmConfiguration.JudgeModelConfig();
        judge.setType("judgeProvider");
        judge.setParameters(Map.of("modelName", "{context.judge}"));
        cascade.setJudgeModel(judge);
        var step = new CascadeStep();
        step.setType("openai");
        cascade.setSteps(List.of(step));

        ITemplatingEngine templatingEngine = mock(ITemplatingEngine.class);
        when(templatingEngine.processTemplate(eq("{context.judge}"), anyMap())).thenReturn("${vars:credential}");
        ChatModelRegistry registry = mock(ChatModelRegistry.class);

        assertThrows(IllegalArgumentException.class, () -> executorWithTemplating(registry, templatingEngine).execute(cascade, messages(),
                "sys", Map.of("apiKey", "k"), task(), memory(null), mock(AgentOrchestrator.class), Map.of("context", Map.of()), false, false,
                false));
        verify(registry, never()).getOrCreate(eq("judgeProvider"), anyMap(), any());
    }

    private ModelCascadeConfig cascadeJudgedThroughVariable(Boolean fallbackWhenJudgeUnavailable) {
        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("judge_model");
        var judge = new LlmConfiguration.JudgeModelConfig();
        judge.setType("${vars:judgeProvider}");
        cascade.setJudgeModel(judge);
        if (fallbackWhenJudgeUnavailable != null) {
            var heuristic = new LlmConfiguration.HeuristicConfig();
            heuristic.setFallbackWhenJudgeUnavailable(fallbackWhenJudgeUnavailable);
            cascade.setHeuristic(heuristic);
        }
        var step = new CascadeStep();
        step.setType("openai");
        cascade.setSteps(List.of(step));
        return cascade;
    }

    private CascadingModelExecutor executorWithJudgeVariable(ChatModelRegistry registry, String judgeProvider) {
        GlobalVariableResolver resolver = mock(GlobalVariableResolver.class);
        when(resolver.resolveValue(anyString())).thenAnswer(inv -> inv.getArgument(0));
        when(resolver.resolveValue("${vars:judgeProvider}")).thenReturn(judgeProvider);
        return new CascadingModelExecutor(registry, resolver, null, new LegacyChatExecutor(), new StreamingLegacyChatExecutor(), null,
                new CallerIdentityContext(null, null));
    }

    @Test
    @DisplayName("a judge whose type reaches a restricted provider only through a variable fails the cascade instead of leaving every answer unjudged")
    void judgeTypeRefusedThroughVariable_failsTheCascade() throws Exception {
        ChatModel model = modelReturning("answer");
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(anyString(), anyMap(), any())).thenReturn(model);

        var failure = assertThrows(LifecycleException.class,
                () -> executorWithJudgeVariable(registry, "bedrock").execute(cascadeJudgedThroughVariable(null), messages(), "sys",
                        Map.of("apiKey", "k"), task(), memory(null), mock(AgentOrchestrator.class), Map.of(), false, false, false));

        assertTrue(failure.getMessage().contains("restricted provider"), failure.getMessage());
        // Refused before any step ran: no answer was produced to go out unjudged.
        verify(model, never()).chat(anyList());
    }

    @Test
    @DisplayName("with heuristic.fallbackWhenJudgeUnavailable the operator chose the heuristic for an unavailable judge, so the refused judge does not fail the cascade")
    void judgeTypeRefusedThroughVariable_heuristicFallbackRuns() throws Exception {
        ChatModel model = modelReturning("answer");
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(anyString(), anyMap(), any())).thenReturn(model);
        // The refused judge's type reaches the registry unresolved, which rejects it as
        // an unsupported type — so no judge is built and the heuristic scores.
        when(registry.getOrCreate(eq("${vars:judgeProvider}"), anyMap(), any()))
                .thenThrow(new ChatModelRegistry.UnsupportedLlmTaskException("Type \"${vars:judgeProvider}\" is not supported"));
        ModelCascadeConfig cascade = cascadeJudgedThroughVariable(true);

        var result = executorWithJudgeVariable(registry, "bedrock").execute(cascade, messages(), "sys", Map.of("apiKey", "k"), task(),
                memory(null), mock(AgentOrchestrator.class), Map.of(), false, false, false);

        assertEquals("answer", result.response());
        assertEquals(ConfidenceEvaluator.evaluateHeuristic("answer", cascade.getHeuristic()).confidence(), result.confidence(), 1e-9,
                "scored by the heuristic");
        // The step's one call; no judge call.
        verify(model, times(1)).chat(anyList());
        verify(registry, never()).getOrCreate(eq("bedrock"), anyMap(), any());
    }

    @Test
    @DisplayName("a judge whose key the agent is not granted is refused loudly, and the heuristic scores only when the author opted in")
    void judgeGrantRefused_heuristicOnlyWithTheOptIn() throws Exception {
        ChatModel model = modelReturning("answer");
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(anyString(), anyMap(), any())).thenReturn(model);
        when(registry.getOrCreate(eq("ollama"), anyMap(), any())).thenThrow(new SecretResolver.SecretNotGrantedException("not granted"));

        assertThrows(SecretResolver.SecretNotGrantedException.class,
                () -> executorWithJudgeVariable(registry, "ollama").execute(cascadeJudgedThroughVariable(null), messages(), "sys",
                        Map.of("apiKey", "k"), task(), memory(null), mock(AgentOrchestrator.class), Map.of(), false, false, false));
        verify(model, never()).chat(anyList());

        ModelCascadeConfig optedIn = cascadeJudgedThroughVariable(true);
        var result = executorWithJudgeVariable(registry, "ollama").execute(optedIn, messages(), "sys", Map.of("apiKey", "k"), task(),
                memory(null), mock(AgentOrchestrator.class), Map.of(), false, false, false);
        assertEquals("answer", result.response());
        assertEquals(ConfidenceEvaluator.evaluateHeuristic("answer", optedIn.getHeuristic()).confidence(), result.confidence(), 1e-9);
    }

    @Test
    @DisplayName("a judge an editor could re-point through a variable fails the cascade, and the heuristic scores only when the author opted in (#1621)")
    void judgePointedThroughVariable_heuristicOnlyWithTheOptIn() throws Exception {
        ChatModel model = modelReturning("answer");
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(anyString(), anyMap(), any())).thenReturn(model);
        when(registry.getOrCreate(eq("ollama"), anyMap(), any())).thenThrow(new RestrictedProviderPointing.SteerableException("steerable"));

        var failure = assertThrows(LifecycleException.class,
                () -> executorWithJudgeVariable(registry, "ollama").execute(cascadeJudgedThroughVariable(null), messages(), "sys",
                        Map.of("apiKey", "k"), task(), memory(null), mock(AgentOrchestrator.class), Map.of(), false, false, false));
        assertTrue(failure.getMessage().contains("steerable"), failure.getMessage());
        assertInstanceOf(RestrictedProviderPointing.SteerableException.class, AgentConfigurationRefusal.find(failure));
        verify(model, never()).chat(anyList());

        ModelCascadeConfig optedIn = cascadeJudgedThroughVariable(true);
        var result = executorWithJudgeVariable(registry, "ollama").execute(optedIn, messages(), "sys", Map.of("apiKey", "k"), task(),
                memory(null), mock(AgentOrchestrator.class), Map.of(), false, false, false);
        assertEquals("answer", result.response());
    }

    private CascadingModelExecutor executorWithJudgeVariableReading(ChatModelRegistry registry, GlobalVariableResolver resolver) {
        return new CascadingModelExecutor(registry, resolver, null, new LegacyChatExecutor(), new StreamingLegacyChatExecutor(), null,
                new CallerIdentityContext(null, null));
    }

    private static GlobalVariableResolver resolverReadingJudgeProvider(String first, String then) {
        GlobalVariableResolver resolver = mock(GlobalVariableResolver.class);
        when(resolver.resolveValue(anyString())).thenAnswer(inv -> inv.getArgument(0));
        when(resolver.resolveValue("${vars:judgeProvider}")).thenReturn(first, then);
        return resolver;
    }

    @Test
    @DisplayName("the judge's variable is read once: a value written after the refusal check is not the one built")
    void judgeType_readOnce_buildUsesTheCheckedValue() throws Exception {
        ChatModel model = modelReturning("answer");
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(anyString(), anyMap(), any())).thenReturn(model);
        GlobalVariableResolver resolver = resolverReadingJudgeProvider("ollama", "bedrock");

        executorWithJudgeVariableReading(registry, resolver).execute(cascadeJudgedThroughVariable(null), messages(), "sys",
                Map.of("apiKey", "k"), task(), memory(null), mock(AgentOrchestrator.class), Map.of(), false, false, false);

        verify(resolver, times(1)).resolveValue("${vars:judgeProvider}");
        verify(registry).getOrCreate(eq("ollama"), anyMap(), any());
        verify(registry, never()).getOrCreate(eq("${vars:judgeProvider}"), anyMap(), any());
    }

    @Test
    @DisplayName("the judge's variable is read once: a refusal is not undone by a value written after the check")
    void judgeType_readOnce_refusalStands() throws Exception {
        ChatModel model = modelReturning("answer");
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(anyString(), anyMap(), any())).thenReturn(model);
        GlobalVariableResolver resolver = resolverReadingJudgeProvider("bedrock", "ollama");

        assertThrows(LifecycleException.class,
                () -> executorWithJudgeVariableReading(registry, resolver).execute(cascadeJudgedThroughVariable(null), messages(), "sys",
                        Map.of("apiKey", "k"), task(), memory(null), mock(AgentOrchestrator.class), Map.of(), false, false, false));

        verify(resolver, times(1)).resolveValue("${vars:judgeProvider}");
        verify(registry, never()).getOrCreate(eq("ollama"), anyMap(), any());
        verify(model, never()).chat(anyList());
    }

    @Test
    @DisplayName("a judge whose variable names an ordinary provider is built as before")
    void judgeTypeThroughVariableToOrdinaryProvider_isBuilt() throws Exception {
        ChatModel model = modelReturning("answer");
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(anyString(), anyMap(), any())).thenReturn(model);

        executorWithJudgeVariable(registry, "ollama").execute(cascadeJudgedThroughVariable(null), messages(), "sys", Map.of("apiKey", "k"), task(),
                memory(null), mock(AgentOrchestrator.class), Map.of(), false, false, false);

        verify(registry).getOrCreate(eq("ollama"), anyMap(), any());
    }

    @Test
    @DisplayName("step params — a TemplateEngineException falls back to the raw parameter value")
    void templateParams_templateEngineException_fallsBackToRawValue() throws Exception {
        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("none");
        var step = new CascadeStep();
        step.setType("openai");
        step.setParameters(Map.of("model", "{properties.tier}"));
        cascade.setSteps(List.of(step));

        ITemplatingEngine templatingEngine = mock(ITemplatingEngine.class);
        when(templatingEngine.processTemplate(eq("{properties.tier}"), anyMap()))
                .thenThrow(new ITemplatingEngine.TemplateEngineException("boom", null));

        ChatModel model = modelReturning("answer");
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(anyString(), anyMap(), any())).thenReturn(model);

        var templateData = Map.<String, Object>of("properties", Map.of("tier", "gpt-4o"));
        var result = executorWithTemplating(registry, templatingEngine).execute(cascade, messages(), "sys", Map.of("apiKey", "k"), task(),
                memory(null), mock(AgentOrchestrator.class), templateData, false, false, false);

        assertEquals("answer", result.response());
        // Template processing failed → the raw, un-rendered value is used as the
        // fallback.
        assertEquals("{properties.tier}", result.trace().get(0).get("model"), "raw value should be used when templating fails");
    }
}
