/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.lifecycle.ConversationEventSink;
import ai.labs.eddi.engine.lifecycle.TaskId;
import ai.labs.eddi.engine.lifecycle.ToolDisplay;

import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A sink that forwards every event to {@code delegate} and remembers whether
 * any text token went out.
 * <p>
 * The cascade wraps the live final step's sink in one. When that step is
 * abandoned by the cascade's own timeout, no exception from the stream says
 * whether text already reached the client (a provider can forward text and then
 * block inside its call), and an earlier step's answer must not replace text
 * the client has already rendered.
 * <p>
 * Abandoning the step does not stop a provider that ignores interruption, so
 * the cascade {@link #fence() fences} the sink when it decides: from then on
 * nothing is forwarded, and the fence and each forward are mutually exclusive
 * (a per-sink lock, uncontended on the token path), so the answer it returns —
 * whether text went out — stays true for the rest of the step's life. A token
 * cannot slip out between the check and the earlier answer that replaces the
 * step.
 * <p>
 * Every method of {@link ConversationEventSink}, the defaults included, is
 * overridden: a default left out would drop that event for the wrapped stream.
 * {@code TextObservingEventSinkTest} checks the list against the interface.
 */
final class TextObservingEventSink implements ConversationEventSink {

    private final ConversationEventSink delegate;
    private final ReentrantLock lock = new ReentrantLock();
    private volatile boolean forwardedText;
    private boolean fenced;

    TextObservingEventSink(ConversationEventSink delegate) {
        this.delegate = delegate;
    }

    /** Whether a non-empty token was forwarded through this sink. */
    boolean forwardedText() {
        return forwardedText;
    }

    /**
     * Stops all forwarding and reports whether a non-empty token went out before.
     * Waits only for a forward in progress (one non-blocking hand-over to the
     * stream).
     */
    boolean fence() {
        lock.lock();
        try {
            fenced = true;
            return forwardedText;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Runs {@code forward} unless the sink is fenced, exclusive with
     * {@link #fence}.
     */
    private void forward(Runnable forward) {
        lock.lock();
        try {
            if (!fenced) {
                forward.run();
            }
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void onToken(String token) {
        lock.lock();
        try {
            if (fenced) {
                return;
            }
            if (token != null && !token.isEmpty()) {
                forwardedText = true;
            }
            delegate.onToken(token);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void onTaskStart(TaskId taskId, String taskType, int index) {
        forward(() -> delegate.onTaskStart(taskId, taskType, index));
    }

    @Override
    public void onTaskComplete(TaskId taskId, String taskType, long durationMs, Map<String, Object> summary) {
        forward(() -> delegate.onTaskComplete(taskId, taskType, durationMs, summary));
    }

    @Override
    public void onCascadeStepStart(int stepIndex, String modelType, String modelName, int totalSteps) {
        forward(() -> delegate.onCascadeStepStart(stepIndex, modelType, modelName, totalSteps));
    }

    @Override
    public void onCascadeEscalation(int fromStep, int toStep, double confidence, double threshold, String reason, long durationMs) {
        forward(() -> delegate.onCascadeEscalation(fromStep, toStep, confidence, threshold, reason, durationMs));
    }

    @Override
    public void onLlmRetry(String reason, int attempt) {
        forward(() -> delegate.onLlmRetry(reason, attempt));
    }

    @Override
    public void onGuardrailTriggered(String type, String phase, String action, String taskId) {
        forward(() -> delegate.onGuardrailTriggered(type, phase, action, taskId));
    }

    @Override
    public void onTaskFailed(TaskId taskId, String taskType, long durationMs, String errorType, String errorSummary) {
        forward(() -> delegate.onTaskFailed(taskId, taskType, durationMs, errorType, errorSummary));
    }

    @Override
    public void onToolCall(String toolName) {
        forward(() -> delegate.onToolCall(toolName));
    }

    @Override
    public void onToolCall(String toolName, String callId, ToolDisplay display) {
        forward(() -> delegate.onToolCall(toolName, callId, display));
    }

    @Override
    public void onToolResult(String toolName, String callId, String status, long durationMs) {
        forward(() -> delegate.onToolResult(toolName, callId, status, durationMs));
    }

    @Override
    public void onToolResult(String toolName, String callId, String status, long durationMs, String summary) {
        forward(() -> delegate.onToolResult(toolName, callId, status, durationMs, summary));
    }

    @Override
    public void onTurnStarted(String streamingClientDisconnect) {
        forward(() -> delegate.onTurnStarted(streamingClientDisconnect));
    }

    @Override
    public void onTurnBound(Object turn) {
        forward(() -> delegate.onTurnBound(turn));
    }

    @Override
    public void onCancelRequested() {
        forward(() -> delegate.onCancelRequested());
    }

    @Override
    public void onGenerationFinished() {
        forward(() -> delegate.onGenerationFinished());
    }

    @Override
    public void onComplete() {
        forward(() -> delegate.onComplete());
    }

    @Override
    public void onError(Throwable error) {
        forward(() -> delegate.onError(error));
    }
}
