/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.lifecycle.ConversationEventSink;
import ai.labs.eddi.engine.lifecycle.TaskId;
import ai.labs.eddi.engine.lifecycle.ToolDisplay;
import ai.labs.eddi.engine.memory.RestrictedTaskErrors;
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
 * guardrail's rewrite or block, a fallback, a kept answer that is not the one
 * previewed), {@link #retract} sends {@code stream_retracted} with how many
 * characters this task showed — once per streamed answer, only if something was
 * shown, and only to a sink that can take text back
 * ({@link ConversationEventSink#canRetractStreamedText()}). A sink that cannot
 * never gets such an answer streamed in the first place: {@link #live()} is
 * false and the task buffers, as before.</li>
 * </ul>
 * Thread-safety: tokens arrive on the provider's callback thread (under the
 * stream call's lock), the rest on the task's thread; every state access is
 * synchronized on this instance. Token delivery and {@code stream_retracted}
 * are also ordered by a delivery lock, so a retraction waits for a token
 * already admitted (it goes to the same client, after it) while
 * {@link #fence()} never waits on the client.
 */
final class LiveAnswerStream {

    private static final Logger LOGGER = Logger.getLogger(LiveAnswerStream.class);

    /** {@code stream_retracted} reasons. */
    static final String RETRACT_RETRY = "retry";
    static final String RETRACT_GUARDRAIL = "guardrail";
    static final String RETRACT_FALLBACK = "fallback";
    /**
     * The answer that is kept is not the one the preview showed: the parsed reply's
     * field differs from the streamed one, a cascade returns an earlier step's
     * answer ({@code returnBestAcrossSteps}), or validation rejected the answer and
     * the turn fails without one ({@link #CAUSE_REJECTED}), or the model call
     * failed and no fallback is served ({@link #CAUSE_FAILED}), or a tool call
     * paused the turn for approval ({@link #CAUSE_PAUSED}).
     */
    static final String RETRACT_REPLACED = "replaced";
    /**
     * {@link #RETRACT_REPLACED}'s cause when validation rejected the answer and the
     * turn fails without a fallback: nothing replaces the preview.
     */
    static final String CAUSE_REJECTED = "rejected";
    /**
     * {@link #RETRACT_REPLACED}'s cause when the model call failed after the
     * preview streamed and the turn fails without a fallback: nothing replaces the
     * preview.
     */
    static final String CAUSE_FAILED = "failed";
    /**
     * {@link #RETRACT_REPLACED}'s cause when a tool round that streamed the field
     * also asked for a tool call that needs approval: the turn pauses, and the
     * resumed turn streams its own answer on a new stream.
     */
    static final String CAUSE_PAUSED = "paused";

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
    /**
     * Orders what this stream writes to the client: a filtered token is delivered
     * under it, and {@code stream_retracted} is sent under it, so a token admitted
     * before a retraction reaches the client before that retraction, never after
     * it. Separate from the state monitor, so {@link #fence()} and every state read
     * never wait on a client write. Lock order: this lock, then the state monitor.
     */
    private final Object deliveryLock = new Object();

    // guarded by this
    /**
     * Field mode on a task with {@code addToOutput: "false"}: a tool round's
     * interim commentary (the prose around its JSON) is held back too, as it is
     * without a {@code streamTextField} on such a task — only the field streams.
     */
    private boolean proseHeld;
    private StreamTextFieldExtractor extractor;
    /** Whether the current round shows prose before its JSON. */
    private boolean roundPassesProse;
    /**
     * Set when the cascade gives up on the live step: no raw token is shown any
     * more, so one still on its way through the filter cannot reach the client
     * after an earlier answer was chosen.
     */
    private boolean fenced;
    private boolean roundShown;
    private boolean shown;
    /**
     * UTF-16 code units this task put on the client since the last retraction,
     * separators included — what {@code stream_retracted} tells the client to
     * remove (Java {@code String.length()} equals JavaScript's).
     */
    private int shownChars;
    /** What the current round showed, for comparing with a rescued field. */
    private final StringBuilder roundText = new StringBuilder();
    private boolean fieldShown;
    /**
     * Whether field text on the client came from the current round's stream (not a
     * single chunk): what {@link #emitFieldOf} compares with the parsed field.
     */
    private boolean roundFieldStreamed;
    private boolean fieldShownLive;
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
     * Field mode only: holds back a tool round's interim commentary as well, so
     * only the field's text streams — for a task with {@code addToOutput: "false"},
     * whose output its {@code postResponse} decides and whose commentary never
     * streamed. Call before the first round.
     */
    synchronized LiveAnswerStream holdingProse() {
        proseHeld = field != null;
        startRound(false);
        return this;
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
     * The live answer whose {@link #liveSink()} {@code sink} is, or null — for a
     * streaming bridge handed that sink, which must judge a failure by what the
     * filter showed, not by the raw text it forwarded.
     */
    static LiveAnswerStream owning(ConversationEventSink sink) {
        if (sink instanceof TextObservingEventSink observing) {
            // a cascade's live step observes the filtering sink it forwards to
            return owning(observing.delegate());
        }
        return sink instanceof FilteringSink filtering ? filtering.owner() : null;
    }

    /** What the current round put on the client, separators excluded. */
    synchronized String roundShownText() {
        return roundText.toString();
    }

    /**
     * A new model call (or tool round) begins: a fresh extractor for its raw text.
     *
     * @param passLeadingProse
     *            return text before the JSON as it is (a tool round without an
     *            API-level JSON format, whose interim commentary streams today)
     */
    synchronized void startRound(boolean passLeadingProse) {
        roundPassesProse = passLeadingProse && !proseHeld;
        extractor = field != null ? new StreamTextFieldExtractor(field, roundPassesProse) : null;
        roundShown = false;
        roundText.setLength(0);
        // A field an earlier round showed (a tool round's interim text) is not this
        // answer's: the final field is still to be shown, after a separator, when
        // this round does not stream it.
        fieldShown = false;
        roundFieldStreamed = false;
        fieldShownLive = false;
    }

    /**
     * The cascade gave up on the live step: from now on no raw token is shown
     * ({@link #filter} returns nothing), and the answer tells whether text of it
     * was shown before. Exact about admission without waiting on the client: a
     * token that passed the filter before is counted, any later one is dropped.
     */
    synchronized boolean fence() {
        fenced = true;
        return shown;
    }

    /**
     * The text one raw token puts on the client: the filtered text, preceded by the
     * round separator when it is this round's first and an earlier round already
     * showed text. Empty when nothing is to be shown. Records it as shown.
     */
    synchronized String filter(String raw) {
        if (fenced) {
            return "";
        }
        String text = normalizeLineBreaks(extractor != null ? extractor.feed(raw) : raw == null ? "" : raw);
        if (text.isEmpty()) {
            return "";
        }
        roundText.append(text);
        if (!roundShown && shown) {
            text = ROUND_SEPARATOR + text;
        }
        roundShown = true;
        shown = true;
        shownChars += text.length();
        if (extractor != null && extractor.emittedFieldText()) {
            fieldShown = true;
            roundFieldStreamed = true;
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
        text = normalizeLineBreaks(text);
        synchronized (this) {
            roundText.append(text);
            if (shown && !roundShown) {
                text = ROUND_SEPARATOR + text;
            }
            shown = true;
            roundShown = true;
            shownChars += text.length();
        }
        send(text);
    }

    /**
     * Field mode: what the client would be shown of a complete raw reply — the
     * field's decoded text, as the stream extracts it ({@code ""} when absent),
     * with the prose around the JSON when the current round shows it (a tool round
     * without a JSON format). Plain mode: the reply itself.
     */
    String visibleText(String rawReply) {
        if (field == null) {
            return rawReply;
        }
        boolean passProse;
        synchronized (this) {
            passProse = roundPassesProse;
        }
        return rawReply == null ? "" : new StreamTextFieldExtractor(field, passProse).feed(rawReply);
    }

    /** Whether a streamed field and a parsed one read the same on the client. */
    private static boolean sameText(String streamed, String parsed) {
        return normalizeLineBreaks(streamed).strip().equals(normalizeLineBreaks(parsed).strip());
    }

    /** UTF-16 code units shown since the last retraction, separators included. */
    synchronized int shownChars() {
        return shownChars;
    }

    /**
     * Field mode, once the reply is parsed: shows the {@code streamTextField} of
     * the parsed (and rescued) object as one chunk when none of it was streamed —
     * the field turned up only after a repair, the answer was buffered, or a
     * replacement follows a retraction. Never the raw JSON: no string value, no
     * text.
     * <p>
     * A streamed field the parsed object does not hold as it was shown — the parser
     * kept another object of the reply, or a later duplicate key — is retracted
     * ({@link #RETRACT_REPLACED}) and the parsed field, if any, shown instead. A
     * reply that did not parse into an object is stored as its raw text, which
     * holds what streamed, so that preview stays.
     */
    void emitFieldOf(Object parsed) {
        // A raw reply (unparsed: a String) holds what streamed. A parsed root that is
        // not an object (an array) has no top-level field: a preview streamed from it
        // is stale like a missing field.
        if (field == null || parsed instanceof String) {
            return;
        }
        String value = parsed instanceof Map<?, ?> map && map.get(field) instanceof String text && !text.isEmpty() ? text : null;
        boolean stale;
        synchronized (this) {
            stale = roundFieldStreamed && (value == null || extractor == null || !sameText(extractor.fieldText(), value));
            if (fieldShown && !stale) {
                return;
            }
        }
        if (stale && !retract(RETRACT_REPLACED, "parse")) {
            // a client that cannot take text back keeps what it has
            return;
        }
        if (value == null) {
            return;
        }
        String missing = null;
        synchronized (this) {
            if (fieldShown) {
                return;
            }
            fieldShown = true;
            // A round that streamed prose the parser then wrapped into the field (a tool
            // round without a JSON format answering in plain text, onInvalidJson "wrap")
            // already shows this value: send only what it lacks, never the text twice.
            String round = roundText.toString().strip();
            String wanted = normalizeLineBreaks(value).strip();
            if (!round.isEmpty() && (round.startsWith(wanted) || wanted.startsWith(round))) {
                if (wanted.length() <= round.length()) {
                    return;
                }
                missing = wanted.substring(round.length());
                roundText.append(missing);
                shownChars += missing.length();
            } else if (!round.isEmpty()) {
                // other text is on screen: the field follows it after a separator
                roundShown = false;
            }
        }
        if (missing != null) {
            send(missing);
            return;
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
        synchronized (deliveryLock) {
            return retractInOrder(reason, cause);
        }
    }

    /**
     * {@link #retract}, under the delivery lock: a token admitted before it has
     * reached the client, and none is delivered until the event has gone out.
     */
    private boolean retractInOrder(String reason, String cause) {
        int chars;
        synchronized (this) {
            // A client that cannot take text back keeps what it has: the stream stays as
            // it is (nothing is reset), so nothing is appended to it as a replacement.
            if (!shown || !sink.canRetractStreamedText()) {
                return false;
            }
            chars = shownChars;
            shown = false;
            roundShown = false;
            shownChars = 0;
            roundText.setLength(0);
            fieldShown = false;
            roundFieldStreamed = false;
            // the field that streamed live no longer stands: the outcome is what replaces
            // it
            fieldShownLive = false;
        }
        try {
            sink.onStreamRetracted(reason, taskId, chars);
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
     * or {@code not_found} (no field stands on the client: absent, not a string, a
     * fallback answered, or a field shown earlier was retracted and nothing
     * replaced it).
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
            outcome = fieldShownLive ? OUTCOME_STREAMED : fieldShown ? OUTCOME_SINGLE_CHUNK : OUTCOME_NOT_FOUND;
        }
        meterRegistry.counter(METER_TEXT_FIELD, "outcome", outcome).increment();
    }

    /**
     * The text as the client receives it: the SSE transport turns {@code \r\n} and
     * a bare {@code \r} into {@code \n} (a data line cannot carry either), so the
     * stream sends and counts that form — otherwise {@code chars} of a
     * {@code stream_retracted} would exceed what the client got and take part of an
     * earlier task's text with it.
     */
    static String normalizeLineBreaks(String text) {
        return text.indexOf('\r') < 0 ? text : text.replace("\r\n", "\n").replace('\r', '\n');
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

        LiveAnswerStream owner() {
            return LiveAnswerStream.this;
        }

        @Override
        public void onToken(String token) {
            synchronized (deliveryLock) {
                String text = filter(token);
                if (!text.isEmpty()) {
                    sink.onToken(text);
                }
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
        public void onStreamRetracted(String reason, String retractedTaskId, int chars) {
            sink.onStreamRetracted(reason, retractedTaskId, chars);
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
        public void onTaskFailed(TaskId id, String taskType, long durationMs, String errorType, String errorSummary,
                                 RestrictedTaskErrors.Failure restricted) {
            sink.onTaskFailed(id, taskType, durationMs, errorType, errorSummary, restricted);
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
        public void onTurnStarted(String streamingClientDisconnect) {
            sink.onTurnStarted(streamingClientDisconnect);
        }

        @Override
        public void onTurnBound(Object turn) {
            sink.onTurnBound(turn);
        }

        @Override
        public void onCancelRequested() {
            sink.onCancelRequested();
        }

        @Override
        public void onGenerationFinished() {
            sink.onGenerationFinished();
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
