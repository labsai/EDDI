/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.agenttests;

import ai.labs.eddi.configs.hitl.HitlTimeoutPolicy;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.configs.properties.model.Property;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IConversationService.ConversationResponseHandler;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.lifecycle.model.ToolCallDecision;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.memory.ConversationMemoryUtilities;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ConversationStepSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ResultSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.WorkflowRunSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.org.OrgContext;
import ai.labs.eddi.engine.org.OrgId;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.engine.model.InputData;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.Function;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A stand-in for the conversation engine behind a mocked
 * {@link IConversationService}: a deterministic, rules-only "agent" whose every
 * turn is a scripted function of the input. The snapshots it hands out have the
 * real stored shape — steps of workflow results keyed {@code actions},
 * {@code audit:cost}, {@code audit:tool_calls}, conversation outputs and
 * properties — so the runner reads them exactly as it reads real memory.
 */
final class ScriptedEngine {

    /** What one turn of the scripted agent does. */
    record Step(List<String> actions, String output, Map<String, String> setProperties, double cost, ConversationState state,
            List<Map<String, Object>> toolCalls, List<String[]> gated, HitlTimeoutPolicy timeoutPolicy) {

        static Step of(List<String> actions, String output) {
            return new Step(actions, output, Map.of(), 0.0, ConversationState.READY, List.of(), List.of(), null);
        }

        Step withProperties(Map<String, String> properties) {
            return new Step(actions, output, properties, cost, state, toolCalls, gated, timeoutPolicy);
        }

        Step costing(double usd) {
            return new Step(actions, output, setProperties, usd, state, toolCalls, gated, timeoutPolicy);
        }

        Step ending(ConversationState newState) {
            return new Step(actions, output, setProperties, cost, newState, toolCalls, gated, timeoutPolicy);
        }

        Step calling(String tool, String argumentsJson) {
            var calls = new ArrayList<>(toolCalls);
            var call = new LinkedHashMap<String, Object>();
            call.put("type", "tool_call");
            call.put("tool", tool);
            call.put("arguments", argumentsJson);
            calls.add(call);
            return new Step(actions, output, setProperties, cost, state, calls, gated, timeoutPolicy);
        }

        /** A {@code tool_result} entry in the step's LLM trace. */
        Step returning(String tool, String resultJson) {
            var calls = new ArrayList<>(toolCalls);
            var result = new LinkedHashMap<String, Object>();
            result.put("type", "tool_result");
            result.put("tool", tool);
            result.put("result", resultJson);
            calls.add(result);
            return new Step(actions, output, setProperties, cost, state, calls, gated, timeoutPolicy);
        }

        /**
         * The turn pauses for approval of this call (a TOOL_CALL pause), under the
         * given effective timeout policy.
         */
        Step gating(String tool, String argumentsJson, HitlTimeoutPolicy policy) {
            var pending = new ArrayList<>(gated);
            pending.add(new String[]{tool, argumentsJson});
            return new Step(actions, output, setProperties, cost, ConversationState.AWAITING_HUMAN, toolCalls, pending, policy);
        }
    }

    /**
     * What the agent does after a decision: (decision, the paused turn's input) to
     * the rest of the turn.
     */
    volatile BiFunction<HitlDecision, String, Step> resumeScript = (decision, input) -> Step.of(List.of("resumed"), "Resumed.");
    /** Every decision the engine received, in order. */
    final List<HitlDecision> decisions = new CopyOnWriteArrayList<>();
    /**
     * Tool calls with arguments the agent makes on a given input, through the real
     * mock registry.
     */
    final Map<String, List<String[]>> toolCallsWithArgsByInput = new ConcurrentHashMap<>();
    private final Map<String, String> pausedInputs = new ConcurrentHashMap<>();
    /** Every pause starts at a new millisecond, so each has its own pause id. */
    private static final AtomicLong PAUSE_CLOCK = new AtomicLong(1_700_000_000_000L);

    final IConversationService service = mock(IConversationService.class);
    final Map<String, ConversationMemorySnapshot> conversations = new ConcurrentHashMap<>();
    final Map<String, String> userIds = new ConcurrentHashMap<>();
    final List<String> environments = new ArrayList<>();
    /**
     * The origin taint bound on the thread of each conversation start ("null":
     * none).
     */
    final List<String> startOrigins = new CopyOnWriteArrayList<>();
    final AtomicInteger active = new AtomicInteger();
    final AtomicInteger maxActive = new AtomicInteger();
    private final AtomicInteger ids = new AtomicInteger();
    /** Tools the "agent" calls on a given input, through the real mock registry. */
    final Map<String, List<String>> toolCallsByInput = new ConcurrentHashMap<>();
    volatile boolean neverAnswer;
    /** The handlers of turns that were never answered, to answer them late. */
    final List<ConversationResponseHandler> unanswered = new CopyOnWriteArrayList<>();
    volatile long startDelayMs;
    /**
     * The org binding each conversation was started under, on its case's thread.
     */
    final List<Optional<OrgId>> boundAtStart = new CopyOnWriteArrayList<>();

    ScriptedEngine(Step onStart, Function<String, Step> script) throws Exception {
        when(service.startConversation(any(), anyString(), anyString(), any())).thenAnswer(inv -> {
            boundAtStart.add(OrgContext.current());
            startOrigins.add(String.valueOf(TurnOrigin.current()));
            int now = active.incrementAndGet();
            maxActive.accumulateAndGet(now, Math::max);
            try {
                if (startDelayMs > 0) {
                    Thread.sleep(startDelayMs);
                }
                synchronized (environments) {
                    environments.add(((Environment) inv.getArgument(0)).name());
                }
                String id = String.format("%024x", ids.incrementAndGet());
                var snapshot = new ConversationMemorySnapshot();
                snapshot.setConversationId(id);
                snapshot.setUserId(inv.getArgument(2));
                snapshot.setConversationState(ConversationState.READY);
                snapshot.setConversationProperties(new LinkedHashMap<>());
                apply(snapshot, onStart);
                conversations.put(id, snapshot);
                userIds.put(id, inv.getArgument(2));
                return new IConversationService.ConversationResult(id, URI.create("eddi://conversation/" + id));
            } finally {
                active.decrementAndGet();
            }
        });

        doAnswer(inv -> {
            String conversationId = inv.getArgument(2);
            InputData input = inv.getArgument(6);
            ConversationResponseHandler handler = inv.getArgument(8);
            if (neverAnswer) {
                unanswered.add(handler);
                return null;
            }
            var snapshot = conversations.get(conversationId);
            var memory = mock(IConversationMemory.class);
            when(memory.getUserId()).thenReturn(snapshot.getUserId());
            for (String tool : toolCallsByInput.getOrDefault(input.getInput(), List.of())) {
                ToolMockRegistry.interceptToolCall(memory, tool, "{}", "http");
            }
            for (String[] call : toolCallsWithArgsByInput.getOrDefault(input.getInput(), List.of())) {
                ToolMockRegistry.interceptToolCall(memory, call[0], call[1], "http");
            }
            pausedInputs.put(conversationId, input.getInput());
            contexts.add(input.getContext());
            apply(snapshot, script.apply(input.getInput()));
            // What ConversationService hands the handler: the real conversion of the turn.
            handler.onComplete(ConversationMemoryUtilities.convertSimpleConversationMemorySnapshot(snapshot, inv.<Boolean>getArgument(3),
                    inv.<Boolean>getArgument(4), null));
            return null;
        }).when(service).say(any(), anyString(), anyString(), anyBoolean(), anyBoolean(), isNull(), any(InputData.class), eq(false),
                any(ConversationResponseHandler.class));

        when(service.getConversationMemorySnapshot(anyString())).thenAnswer(inv -> conversations.get(inv.<String>getArgument(0)));
        when(service.getConversationState(anyString())).thenAnswer(inv -> conversations.get(inv.<String>getArgument(0)).getConversationState());
        doAnswer(inv -> {
            conversations.get(inv.<String>getArgument(0)).setConversationState(ConversationState.ENDED);
            return null;
        }).when(service).endConversation(anyString(), anyString());

        // The resume REST /resume calls: refused unless paused on the named pause;
        // approved calls run through the real mock registry, as the resumed tool
        // loop's do; the rest of the turn is the resume script's.
        doAnswer(inv -> {
            ConversationResponseHandler handler = inv.getArgument(2);
            Boolean detailed = inv.getArgument(3);
            Boolean currentOnly = inv.getArgument(4);
            if (resumeDelayMs > 0) {
                // Admitted now, run later — as the engine runs a resumed turn.
                String conversationId = inv.getArgument(0);
                HitlDecision decision = inv.getArgument(1);
                admit(conversationId, decision);
                resumesStarted.countDown(); // only once the pause is consumed
                var continuation = resumeContinuation;
                Thread.ofVirtual().start(() -> {
                    try {
                        releaseResume.await(resumeDelayMs, TimeUnit.MILLISECONDS);
                        var snapshot = continueAfter(conversationId, decision);
                        if (handler != null) {
                            handler.onComplete(ConversationMemoryUtilities.convertSimpleConversationMemorySnapshot(snapshot, detailed,
                                    currentOnly, null));
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        continuation.countDown();
                    }
                });
                return null;
            }
            resumesStarted.countDown();
            var snapshot = resume(inv.getArgument(0), inv.getArgument(1));
            if (handler != null) {
                handler.onComplete(ConversationMemoryUtilities.convertSimpleConversationMemorySnapshot(snapshot, detailed, currentOnly, null));
            }
            return null;
        }).when(service).resumeConversation(anyString(), any(HitlDecision.class), nullable(ConversationResponseHandler.class), any(), any(),
                any());
        // The form the timeout handler calls: no reply; the CAS happens before it
        // returns, the rest of the turn after it (when resumeDelayMs is set).
        doAnswer(inv -> {
            String conversationId = inv.getArgument(0);
            HitlDecision decision = inv.getArgument(1);
            if (resumeDelayMs > 0) {
                admit(conversationId, decision);
                Thread.ofVirtual().start(() -> {
                    try {
                        releaseResume.await(resumeDelayMs, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException e) {
                        return;
                    }
                    continueAfter(conversationId, decision);
                });
                return null;
            }
            resume(conversationId, decision);
            return null;
        }).when(service).resumeConversation(anyString(), any(HitlDecision.class), isNull());
        when(service.cancelPausedConversation(anyString(), anyString(), nullable(String.class))).thenAnswer(inv -> {
            var snapshot = conversations.get(inv.<String>getArgument(0));
            if (snapshot.getConversationState() != ConversationState.AWAITING_HUMAN) {
                return IConversationService.CancelOutcome.NOTHING_TO_CANCEL;
            }
            // Bound to one pause, as the engine's contract says: a cancel decided for
            // another (earlier) pause finds nothing to cancel.
            String pauseId = inv.getArgument(2);
            if (pauseId != null && !pauseId.equals(HitlDecision.pauseIdOf(snapshot.getHitlPausedAt()))) {
                return IConversationService.CancelOutcome.NOTHING_TO_CANCEL;
            }
            cancelledPauseIds.add(String.valueOf(pauseId));
            snapshot.setConversationState(ConversationState.EXECUTION_INTERRUPTED);
            return IConversationService.CancelOutcome.CANCELLED;
        });
    }

    /** The pause id of every cancel that applied ("null" for an unbound one). */
    final List<String> cancelledPauseIds = new CopyOnWriteArrayList<>();

    /** Context of every say, in order. */
    final List<Map<String, Context>> contexts = new CopyOnWriteArrayList<>();

    /** A slow resume: admitted at once, the rest of the turn after this delay. */
    volatile long resumeDelayMs;
    /** Counts down on every resume call with a reply handler. */
    volatile CountDownLatch resumesStarted = new CountDownLatch(1);
    /**
     * Counted down by a test to let a delayed continuation end now rather than
     * after its delay.
     */
    volatile CountDownLatch releaseResume = new CountDownLatch(1);
    /**
     * Counted down when the delayed continuation of a resume has ended, however it
     * ended.
     */
    volatile CountDownLatch resumeContinuation = new CountDownLatch(1);

    private ConversationMemorySnapshot resume(String conversationId, HitlDecision decision) {
        admit(conversationId, decision);
        return continueAfter(conversationId, decision);
    }

    /**
     * The checks the engine makes before it consumes a pause — state, pause id and,
     * for a person's decision, the plan hash — then the state change.
     */
    private void admit(String conversationId, HitlDecision decision) {
        var snapshot = conversations.get(conversationId);
        if (snapshot.getConversationState() != ConversationState.AWAITING_HUMAN) {
            throw new IllegalStateException("Conversation is not in AWAITING_HUMAN state (current: " + snapshot.getConversationState() + ")");
        }
        if (!decision.appliesToPause(snapshot.getHitlPausedAt())) {
            throw new IConversationService.PauseMismatchException("the pause changed");
        }
        boolean automated = decision.getDecidedBy() != null && decision.getDecidedBy().startsWith("system:");
        if (!automated && !Objects.equals(decision.getPlanHash(), snapshot.getHitlPlanHash())) {
            throw new IConversationService.PlanMismatchException("the plan changed: " + decision.getPlanHash());
        }
        decisions.add(decision);
        snapshot.setConversationState(ConversationState.IN_PROGRESS);
    }

    private ConversationMemorySnapshot continueAfter(String conversationId, HitlDecision decision) {
        var snapshot = conversations.get(conversationId);
        if (snapshot.getConversationState() == ConversationState.ENDED) {
            return snapshot; // ended meanwhile: the late turn does not write back
        }
        var memory = mock(IConversationMemory.class);
        when(memory.getUserId()).thenReturn(snapshot.getUserId());
        PendingToolCallBatch batch = snapshot.getHitlPendingToolCalls();
        if (batch != null) {
            for (var call : batch.getCalls()) {
                ToolCallDecision own = decision.getToolDecisions() != null ? decision.getToolDecisions().get(call.getCallId()) : null;
                var verdict = own != null ? own.getVerdict() : decision.getVerdict();
                if (verdict == HitlDecision.HitlVerdict.APPROVED) {
                    ToolMockRegistry.interceptToolCall(memory, call.getToolName(), call.getArgumentsRaw(), "http");
                }
            }
        }
        // The resumed turn continues the paused step: it replaces it.
        snapshot.getConversationSteps().removeLast();
        snapshot.getConversationOutputs().removeLast();
        snapshot.setHitlPendingToolCalls(null);
        snapshot.setHitlPausedAt(null);
        snapshot.setHitlPauseType(null);
        apply(snapshot, resumeScript.apply(decision, pausedInputs.get(conversationId)));
        return snapshot;
    }

    static void apply(ConversationMemorySnapshot snapshot, Step step) {
        var results = new ArrayList<ResultSnapshot>();
        results.add(new ResultSnapshot(MemoryKeys.ACTIONS.key(), step.actions(), null, new Date(), null, true));
        if (step.cost() > 0) {
            results.add(new ResultSnapshot(MemoryKeys.AUDIT_COST, step.cost(), null, new Date(), null, false));
            results.add(new ResultSnapshot(MemoryKeys.AUDIT_MODEL_NAME, "scripted-model", null, new Date(), null, false));
        }
        if (!step.toolCalls().isEmpty()) {
            results.add(new ResultSnapshot(MemoryKeys.AUDIT_TOOL_CALLS, Map.of("calls", step.toolCalls()), null, new Date(), null, false));
        }
        var workflow = new WorkflowRunSnapshot();
        workflow.setLifecycleTasks(results);
        var stepSnapshot = new ConversationStepSnapshot();
        stepSnapshot.setWorkflows(List.of(workflow));
        snapshot.getConversationSteps().add(stepSnapshot);

        var output = new ConversationOutput();
        output.put("actions", step.actions());
        if (step.output() != null) {
            output.put("output", List.of(Map.of("type", "text", "text", step.output())));
        }
        snapshot.getConversationOutputs().add(output);

        step.setProperties().forEach((name, value) -> snapshot.getConversationProperties().put(name,
                new Property(name, value, Property.Scope.conversation)));
        snapshot.setConversationState(step.state());
        if (step.state() == ConversationState.AWAITING_HUMAN) {
            snapshot.setHitlPausedAt(Instant.ofEpochMilli(PAUSE_CLOCK.incrementAndGet()));
            snapshot.setHitlPlanHash("plan-" + snapshot.getHitlPausedAt().toEpochMilli());
            snapshot.setHitlTimeoutPolicy(step.timeoutPolicy());
            if (step.gated().isEmpty()) {
                // As the engine stores a rule's PAUSE_CONVERSATION: without a type.
                snapshot.setHitlPauseType(null);
            } else {
                snapshot.setHitlPauseType("TOOL_CALL");
                var batch = new PendingToolCallBatch();
                var calls = new ArrayList<PendingToolCallBatch.PendingToolCall>();
                for (String[] gatedCall : step.gated()) {
                    var call = new PendingToolCallBatch.PendingToolCall();
                    call.setCallId("call-" + (calls.size() + 1));
                    call.setToolName(gatedCall[0]);
                    call.setSource("http");
                    call.setArgumentsRaw(gatedCall[1]);
                    call.setArgumentsRedacted(gatedCall[1]);
                    calls.add(call);
                }
                batch.setCalls(calls);
                snapshot.setHitlPendingToolCalls(batch);
            }
        }
    }
}
