/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.lifecycle.ConversationEventSink;
import ai.labs.eddi.engine.lifecycle.TaskId;
import ai.labs.eddi.engine.lifecycle.ToolDisplay;

import java.util.Map;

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
 * Every method of {@link ConversationEventSink}, the defaults included, is
 * overridden: a default left out would drop that event for the wrapped stream.
 * {@code TextObservingEventSinkTest} checks the list against the interface.
 */
final class TextObservingEventSink implements ConversationEventSink {

    private final ConversationEventSink delegate;
    private volatile boolean forwardedText;

    TextObservingEventSink(ConversationEventSink delegate) {
        this.delegate = delegate;
    }

    /** Whether a non-empty token was forwarded through this sink. */
    boolean forwardedText() {
        return forwardedText;
    }

    @Override
    public void onToken(String token) {
        if (token != null && !token.isEmpty()) {
            forwardedText = true;
        }
        delegate.onToken(token);
    }

    @Override
    public void onTaskStart(TaskId taskId, String taskType, int index) {
        delegate.onTaskStart(taskId, taskType, index);
    }

    @Override
    public void onTaskComplete(TaskId taskId, String taskType, long durationMs, Map<String, Object> summary) {
        delegate.onTaskComplete(taskId, taskType, durationMs, summary);
    }

    @Override
    public void onCascadeStepStart(int stepIndex, String modelType, String modelName, int totalSteps) {
        delegate.onCascadeStepStart(stepIndex, modelType, modelName, totalSteps);
    }

    @Override
    public void onCascadeEscalation(int fromStep, int toStep, double confidence, double threshold, String reason, long durationMs) {
        delegate.onCascadeEscalation(fromStep, toStep, confidence, threshold, reason, durationMs);
    }

    @Override
    public void onLlmRetry(String reason, int attempt) {
        delegate.onLlmRetry(reason, attempt);
    }

    @Override
    public void onGuardrailTriggered(String type, String phase, String action, String taskId) {
        delegate.onGuardrailTriggered(type, phase, action, taskId);
    }

    @Override
    public void onTaskFailed(TaskId taskId, String taskType, long durationMs, String errorType, String errorSummary) {
        delegate.onTaskFailed(taskId, taskType, durationMs, errorType, errorSummary);
    }

    @Override
    public void onToolCall(String toolName) {
        delegate.onToolCall(toolName);
    }

    @Override
    public void onToolCall(String toolName, String callId, ToolDisplay display) {
        delegate.onToolCall(toolName, callId, display);
    }

    @Override
    public void onToolResult(String toolName, String callId, String status, long durationMs) {
        delegate.onToolResult(toolName, callId, status, durationMs);
    }

    @Override
    public void onToolResult(String toolName, String callId, String status, long durationMs, String summary) {
        delegate.onToolResult(toolName, callId, status, durationMs, summary);
    }

    @Override
    public void onTurnStarted(String streamingClientDisconnect) {
        delegate.onTurnStarted(streamingClientDisconnect);
    }

    @Override
    public void onTurnBound(Object turn) {
        delegate.onTurnBound(turn);
    }

    @Override
    public void onCancelRequested() {
        delegate.onCancelRequested();
    }

    @Override
    public void onGenerationFinished() {
        delegate.onGenerationFinished();
    }

    @Override
    public void onComplete() {
        delegate.onComplete();
    }

    @Override
    public void onError(Throwable error) {
        delegate.onError(error);
    }
}
