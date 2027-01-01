/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.lifecycle.ConversationEventSink;
import ai.labs.eddi.engine.lifecycle.TaskId;
import ai.labs.eddi.engine.lifecycle.ToolDisplay;
import ai.labs.eddi.engine.memory.RestrictedTaskErrors;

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
 * nothing is forwarded. Each forward is admitted under a per-sink lock
 * (uncontended on the token path) that also records whether it carries text;
 * the delegate is called after the lock is released, so a fence never waits
 * behind a delegate blocked on client I/O (the {@code /v1} writer flushes each
 * frame to the client's socket). The fence's answer is therefore exact about
 * admission: {@code false} means no text was or ever will be forwarded, and
 * {@code true} means text was admitted — at most the forwards admitted before
 * the fence can still be completing, and the cascade fails the turn in that
 * case anyway. A token cannot slip out between the fence's answer and the
 * earlier answer that replaces the step.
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

    /** The sink this one forwards to. */
    ConversationEventSink delegate() {
        return delegate;
    }

    /** Whether a non-empty token was forwarded through this sink. */
    boolean forwardedText() {
        return forwardedText;
    }

    /**
     * Stops all forwarding and reports whether a non-empty token was admitted
     * before. Never waits for the delegate: it waits only for another thread's
     * admission check (a field read and write), not for that forward's write to the
     * client, which may still complete after this returns when this returns
     * {@code true}.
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
     * Runs {@code forward} unless the sink is fenced. The admission is exclusive
     * with {@link #fence}; the forward itself runs outside the lock.
     */
    private void forward(Runnable forward) {
        if (admit(false)) {
            forward.run();
        }
    }

    /**
     * Whether a forward may go out, decided under the lock: never once fenced, and
     * a forward carrying text is recorded before the lock is released, so a fence
     * that follows reports it.
     */
    private boolean admit(boolean carriesText) {
        lock.lock();
        try {
            if (fenced) {
                return false;
            }
            if (carriesText) {
                forwardedText = true;
            }
            return true;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void onToken(String token) {
        if (admit(token != null && !token.isEmpty())) {
            delegate.onToken(token);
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
    public boolean canRetractStreamedText() {
        return delegate.canRetractStreamedText();
    }

    /**
     * Forwarded like any event. What was forwarded stays recorded: a failure after
     * text still fails the turn even when that text was later withdrawn.
     */
    @Override
    public void onStreamRetracted(String reason, String taskId, int chars) {
        forward(() -> delegate.onStreamRetracted(reason, taskId, chars));
    }

    @Override
    public void onGuardrailTriggered(String type, String phase, String action, String taskId) {
        forward(() -> delegate.onGuardrailTriggered(type, phase, action, taskId));
    }

    @Override
    public void onAttachmentProgress(String fileName, String state, int pagesDone, int pagesTotal) {
        forward(() -> delegate.onAttachmentProgress(fileName, state, pagesDone, pagesTotal));
    }

    @Override
    public void onTaskFailed(TaskId taskId, String taskType, long durationMs, String errorType, String errorSummary) {
        forward(() -> delegate.onTaskFailed(taskId, taskType, durationMs, errorType, errorSummary));
    }

    @Override
    public void onTaskFailed(TaskId taskId, String taskType, long durationMs, String errorType, String errorSummary,
                             RestrictedTaskErrors.Failure restricted) {
        forward(() -> delegate.onTaskFailed(taskId, taskType, durationMs, errorType, errorSummary, restricted));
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
