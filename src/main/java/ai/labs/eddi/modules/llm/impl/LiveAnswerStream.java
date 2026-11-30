/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.lifecycle.ConversationEventSink;
import ai.labs.eddi.engine.lifecycle.TaskId;
import ai.labs.eddi.engine.lifecycle.ToolDisplay;
import io.micrometer.core.instrument.MeterRegistry;
import org.jboss.logging.Logger;

import java.util.Map;

/**
 * What one LLM task streams to the client for its answer in one turn, when that
 * answer may still be replaced after it streamed — the shared piece behind
 * {@code streamTextField} and the {@code retract} mode of output guardrails.
 * Every streaming path (legacy streaming, the tool loop's bridge, a cascade's
 * live last step, the HITL resume) hands its raw tokens to the same instance,
 * so the rules live here once:
 * <ul>
 * <li><b>Filter.</b> With a {@code streamTextField}, only the decoded string
 * value of that top-level field reaches the client
 * ({@link StreamTextFieldExtractor}, one per model call); everything else is
 * held back. Without one, tokens pass unchanged.</li>
 * <li><b>Track.</b> It knows whether anything of the current answer is on the
 * client's screen, so no path emits it twice and a fallback never lands on top
 * of streamed text.</li>
 * <li><b>Retract.</b> When the answer is replaced (a re-ask, an output
 * guardrail's rewrite or block, a fallback), {@link #retract} sends
 * {@code stream_retracted} — once per streamed answer, only if something was
 * shown, and only to a sink that can take text back
 * ({@link ConversationEventSink#canRetractStreamedText()}). A sink that cannot
 * never gets such an answer streamed in the first place: {@link #live()} is
 * false and the task buffers, as before.</li>
 * </ul>
 * Thread-safety: tokens arrive on the provider's callback thread (under the
 * stream call's lock), the rest on the task's thread; every state access is
 * synchronized on this instance.
 */
final class LiveAnswerStream {

    private static final Logger LOGGER = Logger.getLogger(LiveAnswerStream.class);

    /** {@code stream_retracted} reasons. */
    static final String RETRACT_RETRY = "retry";
    static final String RETRACT_GUARDRAIL = "guardrail";
    static final String RETRACT_FALLBACK = "fallback";

    /** {@code eddi.llm.stream.text_field} outcomes. */
    static final String OUTCOME_STREAMED = "streamed";
    static final String OUTCOME_SINGLE_CHUNK = "single_chunk";
    static final String OUTCOME_NOT_FOUND = "not_found";

    static final String METER_TEXT_FIELD = "eddi.llm.stream.text_field";
    static final String METER_RETRACTED = "eddi.llm.stream.retracted";

    /** What tool rounds put between their texts on the live stream. */
    static final String ROUND_SEPARATOR = "\n\n";

    private final ConversationEventSink sink;
    private final String taskId;
    private final String field;
    private final boolean live;
    private final MeterRegistry meterRegistry;
    private final ConversationEventSink liveSink;

    // guarded by this
    private StreamTextFieldExtractor extractor;
    private boolean roundShown;
    private boolean shown;
    private boolean fieldShown;
    private boolean fieldShownLive;
    private boolean fieldShownOnce;
    private boolean outcomeRecorded;

    /**
     * @param sink
     *            the turn's event sink; not null
     * @param field
     *            the {@code streamTextField}, or null to pass tokens unchanged
     * @param live
     *            whether the answer may stream as it arrives ({@link #live()})
     */
    LiveAnswerStream(ConversationEventSink sink, String taskId, String field, boolean live, MeterRegistry meterRegistry) {
        this.sink = sink;
        this.taskId = taskId;
        this.field = field == null || field.isBlank() ? null : field;
        this.live = live;
        this.meterRegistry = meterRegistry;
        this.liveSink = new FilteringSink();
        startRound(false);
    }

    /**
     * Whether the answer may be streamed while the model writes it. False means
     * buffered: the task emits the final answer once ({@link #emitWhole}).
     */
    boolean live() {
        return live;
    }

    /** Whether only a {@code streamTextField} is streamed. */
    boolean fieldMode() {
        return field != null;
    }

    /** The {@code streamTextField}, or null. */
    String field() {
        return field;
    }

    /**
     * The turn's sink with this stream's filter on its tokens — for an executor
     * that writes tokens to a sink (legacy streaming, a cascade step). Every other
     * event passes through unchanged.
     */
    ConversationEventSink liveSink() {
        return liveSink;
    }

    /**
     * A new model call (or tool round) begins: a fresh extractor for its raw text.
     *
     * @param passLeadingProse
     *            return text before the JSON as it is (a tool round without an
     *            API-level JSON format, whose interim commentary streams today)
     */
    synchronized void startRound(boolean passLeadingProse) {
        extractor = field != null ? new StreamTextFieldExtractor(field, passLeadingProse) : null;
        roundShown = false;
    }

    /**
     * The text one raw token puts on the client: the filtered text, preceded by the
     * round separator when it is this round's first and an earlier round already
     * showed text. Empty when nothing is to be shown. Records it as shown.
     */
    synchronized String filter(String raw) {
        String text = extractor != null ? extractor.feed(raw) : raw == null ? "" : raw;
        if (text.isEmpty()) {
            return "";
        }
        if (!roundShown && shown) {
            text = ROUND_SEPARATOR + text;
        }
        roundShown = true;
        shown = true;
        if (extractor != null && extractor.emittedFieldText()) {
            fieldShown = true;
            fieldShownLive = true;
        }
        return text;
    }

    /** Whether any text of the current answer is on the client. */
    synchronized boolean shown() {
        return shown;
    }

    /**
     * Whether text of the {@code streamTextField} is on the client (not prose
     * alone).
     */
    synchronized boolean fieldShown() {
        return fieldShown;
    }

    /**
     * Shows {@code text} as one chunk (the buffered answer, a replacement, a
     * fallback). Null or empty shows nothing.
     */
    void emitWhole(String text) {
        if (text == null || text.isEmpty()) {
            return;
        }
        synchronized (this) {
            if (shown && !roundShown) {
                text = ROUND_SEPARATOR + text;
            }
            shown = true;
            roundShown = true;
        }
        send(text);
    }

    /**
     * Field mode, once the reply is parsed: shows the {@code streamTextField} of
     * the parsed (and rescued) object as one chunk when none of it was streamed —
     * the field turned up only after a repair, the answer was buffered, or a
     * replacement follows a retraction. Never the raw JSON: no string value, no
     * text.
     */
    void emitFieldOf(Object parsed) {
        if (field == null || !(parsed instanceof Map<?, ?> map) || !(map.get(field) instanceof String value) || value.isEmpty()) {
            return;
        }
        synchronized (this) {
            if (fieldShown) {
                return;
            }
            fieldShown = true;
        }
        emitWhole(value);
    }

    /**
     * Withdraws what was shown of the current answer: sends
     * {@code stream_retracted} and resets, so what replaces it starts afresh.
     *
     * @param reason
     *            {@link #RETRACT_RETRY}, {@link #RETRACT_GUARDRAIL} or
     *            {@link #RETRACT_FALLBACK}
     * @param cause
     *            the metric's {@code cause} tag: the re-ask trigger or the
     *            guardrail type
     * @return whether anything was retracted
     */
    boolean retract(String reason, String cause) {
        synchronized (this) {
            if (!shown) {
                return false;
            }
            shown = false;
            roundShown = false;
            if (fieldShown) {
                fieldShownOnce = true;
            }
            fieldShown = false;
        }
        if (!sink.canRetractStreamedText()) {
            // live() is false for such a sink, so nothing should have been shown; the
            // final snapshot is authoritative either way.
            return false;
        }
        try {
            sink.onStreamRetracted(reason, taskId);
        } catch (RuntimeException e) {
            LOGGER.warnf("Error sending stream_retracted event: %s", e.getMessage());
        }
        if (meterRegistry != null) {
            meterRegistry.counter(METER_RETRACTED, "reason", reason, "cause", cause == null || cause.isBlank() ? "none" : cause).increment();
        }
        return true;
    }

    /**
     * Field mode: counts how the field reached the client this turn, once —
     * {@code streamed} (live), {@code single_chunk} (once the reply was complete)
     * or {@code not_found} (never: absent, not a string, or a fallback answered).
     */
    void recordFieldOutcome() {
        if (field == null || meterRegistry == null) {
            return;
        }
        String outcome;
        synchronized (this) {
            if (outcomeRecorded) {
                return;
            }
            outcomeRecorded = true;
            outcome = fieldShownLive ? OUTCOME_STREAMED : fieldShown || fieldShownOnce ? OUTCOME_SINGLE_CHUNK : OUTCOME_NOT_FOUND;
        }
        meterRegistry.counter(METER_TEXT_FIELD, "outcome", outcome).increment();
    }

    private void send(String text) {
        try {
            sink.onToken(text);
        } catch (RuntimeException e) {
            LOGGER.warnf("Error sending token event: %s", e.getMessage());
        }
    }

    /**
     * The turn's sink, with this stream's filter on its tokens; every other event
     * is delegated unchanged.
     */
    private final class FilteringSink implements ConversationEventSink {

        @Override
        public void onToken(String token) {
            String text = filter(token);
            if (!text.isEmpty()) {
                sink.onToken(text);
            }
        }

        @Override
        public void onTaskStart(TaskId id, String taskType, int index) {
            sink.onTaskStart(id, taskType, index);
        }

        @Override
        public void onTaskComplete(TaskId id, String taskType, long durationMs, Map<String, Object> summary) {
            sink.onTaskComplete(id, taskType, durationMs, summary);
        }

        @Override
        public void onCascadeStepStart(int stepIndex, String modelType, String modelName, int totalSteps) {
            sink.onCascadeStepStart(stepIndex, modelType, modelName, totalSteps);
        }

        @Override
        public void onCascadeEscalation(int fromStep, int toStep, double confidence, double threshold, String reason, long durationMs) {
            sink.onCascadeEscalation(fromStep, toStep, confidence, threshold, reason, durationMs);
        }

        @Override
        public void onLlmRetry(String reason, int attempt) {
            sink.onLlmRetry(reason, attempt);
        }

        @Override
        public boolean canRetractStreamedText() {
            return sink.canRetractStreamedText();
        }

        @Override
        public void onStreamRetracted(String reason, String retractedTaskId) {
            sink.onStreamRetracted(reason, retractedTaskId);
        }

        @Override
        public void onGuardrailTriggered(String type, String phase, String action, String guardedTaskId) {
            sink.onGuardrailTriggered(type, phase, action, guardedTaskId);
        }

        @Override
        public void onTaskFailed(TaskId id, String taskType, long durationMs, String errorType, String errorSummary) {
            sink.onTaskFailed(id, taskType, durationMs, errorType, errorSummary);
        }

        @Override
        public void onToolCall(String toolName) {
            sink.onToolCall(toolName);
        }

        @Override
        public void onToolCall(String toolName, String callId, ToolDisplay display) {
            sink.onToolCall(toolName, callId, display);
        }

        @Override
        public void onToolResult(String toolName, String callId, String status, long durationMs) {
            sink.onToolResult(toolName, callId, status, durationMs);
        }

        @Override
        public void onToolResult(String toolName, String callId, String status, long durationMs, String summary) {
            sink.onToolResult(toolName, callId, status, durationMs, summary);
        }

        @Override
        public void onComplete() {
            sink.onComplete();
        }

        @Override
        public void onError(Throwable error) {
            sink.onError(error);
        }
    }
}
