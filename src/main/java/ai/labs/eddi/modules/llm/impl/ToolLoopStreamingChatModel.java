/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.lifecycle.ConversationEventSink;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import io.micrometer.core.instrument.Metrics;
import org.jboss.logging.Logger;

import java.util.concurrent.TimeoutException;

/**
 * Adapts a {@link StreamingChatModel} to the synchronous {@link ChatModel}
 * contract the tool loop consumes, forwarding partial text tokens to the
 * conversation's {@link ConversationEventSink} as they arrive.
 * <p>
 * This is what makes tool-enabled turns stream token-by-token: the loop in
 * {@link ToolLoopRunner} stays synchronous and keeps its retry, budget,
 * approval-gate and pause/resume semantics untouched, because from its point of
 * view this is just a {@code ChatModel}. Only the transport underneath changed.
 * Tool-call rounds naturally emit little or no text (tool-call deltas are not
 * text partials), so what the client sees live is any interim commentary plus
 * the final answer as the model produces it.
 * <p>
 * <strong>Rounds that carry an API-level JSON response format are not
 * forwarded</strong> — partial JSON is useless to render — but still execute
 * over the streaming transport and return the complete response. The caller
 * decides whether the final text still needs the single-chunk fallback emit by
 * comparing against {@link #lastForwardedText()}; an exact-match comparison,
 * not a boolean, because the loop's last model round is not always the source
 * of the final response (an exhausted iteration budget substitutes a synthetic
 * message) and a JSON round or a buffered provider may forward nothing.
 * <p>
 * Concurrency is {@link AbandonableStreamCall}'s, shared with
 * {@code StreamingLegacyChatExecutor}: one call per round, abandoned on
 * timeout, interrupt or error, so a failed round's late tokens can never
 * interleave with a retry's output on the shared sink.
 * <p>
 * <strong>A round that fails after forwarding text is not retried.</strong> The
 * tool loop retries a failed model round, and a retry streams the round again
 * from its start into the same sink — the client rendered the failed attempt's
 * fragment glued to the retry's full answer (the cascade solved the same
 * problem for its steps by streaming only the last one, finding F9). Tokens
 * cannot be taken back, so such a failure is raised as a
 * {@link PartiallyStreamedRoundException}, which the retry classifies as
 * non-retryable; a round that failed before forwarding anything is retried as
 * before. Earlier rounds are never re-streamed (the loop no longer replays
 * whole attempts), and memory is unaffected — it stores only the final returned
 * text.
 */
class ToolLoopStreamingChatModel implements ChatModel {
    private static final Logger LOGGER = Logger.getLogger(ToolLoopStreamingChatModel.class);

    /**
     * A model round that failed after part of its text had reached the client.
     * Deliberately carries no cause and no provider wording: the retry classifies a
     * failure by its cause chain and message, and this one must read as
     * non-retryable whatever the provider said. The provider's failure is attached
     * as a suppressed exception (not walked by the classifier) and logged.
     * <p>
     * The message is a fixed string for the same reason. It used to carry the
     * number of characters forwarded, and the classifier's last-resort wording test
     * reads a standalone {@code 429}, {@code 502}, {@code 503} or {@code 504} as a
     * transient HTTP status: a round that failed after exactly 503 characters was
     * retried into the same sink. The count and the model type go to the log, which
     * {@link #partiallyStreamed} writes before raising this.
     */
    static final class PartiallyStreamedRoundException extends RuntimeException {
        static final String MESSAGE = "Streaming model round failed after part of its text had been sent to the client; "
                + "not retried, a retry would send that text again";

        PartiallyStreamedRoundException(Throwable providerFailure) {
            super(MESSAGE);
            if (providerFailure != null) {
                addSuppressed(providerFailure);
            }
        }
    }

    private final StreamingChatModel delegate;
    private final ConversationEventSink eventSink;
    private final long timeoutSeconds;
    private final String modelType;

    /**
     * Exactly the text forwarded to the sink by the most recent completed call.
     * Written only by {@link #chat} after its call has completed; the tool loop is
     * single-threaded per conversation turn, so no further synchronization is
     * needed for reads by the caller.
     */
    private volatile String lastForwardedText = "";

    /**
     * Whether ANY earlier round of this turn forwarded text — the trigger for the
     * inter-round separator. Without it, interim commentary and the final answer
     * run together on the live stream ("Let me check…There are 3"). The separator
     * goes to the sink only, never into the per-call forwarded record, so the
     * caller's exact-match suppression still compares pure round text. Written only
     * by a live round's token forwarder, under that round's lock.
     */
    private volatile boolean anyRoundForwarded;

    /**
     * The task's live answer, or null: then tokens go to the sink unchanged. With
     * it, every round's raw text goes through {@link LiveAnswerStream#filter} (the
     * {@code streamTextField} extraction, the inter-round separator, what is on
     * screen), and a JSON-format round is forwarded too when only a text field of
     * it is shown.
     */
    private final LiveAnswerStream answer;

    /**
     * Characters the current round put on the client, after the filter. Written by
     * the round's forwarder under its lock, read after the call ended.
     */
    private volatile int roundShownChars;

    ToolLoopStreamingChatModel(StreamingChatModel delegate, ConversationEventSink eventSink, long timeoutSeconds, String modelType) {
        this(delegate, eventSink, timeoutSeconds, modelType, null);
    }

    ToolLoopStreamingChatModel(StreamingChatModel delegate, ConversationEventSink eventSink, long timeoutSeconds, String modelType,
            LiveAnswerStream answer) {
        this.delegate = delegate;
        this.eventSink = eventSink;
        this.timeoutSeconds = timeoutSeconds;
        this.modelType = modelType;
        this.answer = answer;
    }

    /**
     * The text token-forwarded by the last completed model round — {@code ""} when
     * that round forwarded nothing (JSON format, buffered provider, or a pure
     * tool-call round). Callers compare this against the turn's final response text
     * to decide whether the single-chunk fallback emit is still required.
     */
    String lastForwardedText() {
        return lastForwardedText;
    }

    @Override
    public ChatResponse chat(ChatRequest chatRequest) {
        // Partial JSON is not renderable — run over the streaming transport but
        // do not forward tokens for this round. Unless only its streamTextField is
        // shown: the extractor turns the partial JSON into that field's text.
        boolean jsonRound = chatRequest.responseFormat() != null;
        roundShownChars = 0;
        AbandonableStreamCall call;
        if (answer != null && (!jsonRound || answer.fieldMode())) {
            answer.startRound(!jsonRound);
            call = AbandonableStreamCall.forwardingTo(this::forwardFiltered);
        } else {
            call = jsonRound ? AbandonableStreamCall.discardingPartials() : AbandonableStreamCall.forwardingTo(this::forwardToken);
        }
        delegate.chat(chatRequest, call);

        boolean completed;
        try {
            completed = call.await(timeoutSeconds);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(String.format("[%s] Streaming chat request interrupted", modelType), e);
        }

        if (!completed) {
            // Counted here, when EDDI gives up (L3) — see StreamingLegacyChatExecutor.
            // This class is not CDI-managed, hence the global registry (the idiom
            // ToolContextBudget and LifecycleManager use).
            try {
                Metrics.globalRegistry.counter("eddi.llm.stream.timeouts", "path", "tool_loop").increment();
            } catch (RuntimeException e) {
                LOGGER.debugf("stream-timeout metric emit failed: %s", e.getMessage());
            }
            // Same shape as ObservableChatModel's timeout — including the typed
            // TimeoutException CAUSE, which is what RetryConfiguration
            // .isRetryableError keys on. Without it a provider timeout on the
            // streaming transport would fail the turn immediately while the
            // synchronous path retries with backoff.
            RuntimeException timeout = new RuntimeException(
                    String.format("[%s] Chat request timed out after %dms", modelType, timeoutSeconds * 1000),
                    new TimeoutException("streaming chat exceeded " + timeoutSeconds + "s backstop"));
            throw partiallyStreamed(call, timeout);
        }

        Throwable error = call.error();
        if (error != null) {
            call.abandon();
            throw partiallyStreamed(call, error instanceof RuntimeException re ? re : new RuntimeException(error));
        }

        lastForwardedText = call.forwardedText();
        return call.response();
    }

    /**
     * Forward one partial token of a live round, preceded by the inter-round
     * separator when it is the round's first and an earlier round already forwarded
     * text. Runs under the round's lock.
     */
    private void forwardToken(String token, boolean firstOfRound) {
        try {
            if (firstOfRound && anyRoundForwarded) {
                eventSink.onToken("\n\n");
            }
            eventSink.onToken(token);
        } catch (Exception e) {
            LOGGER.warnf("Error sending token event: %s", e.getMessage());
        }
        anyRoundForwarded = true;
    }

    /**
     * Forward one raw token of a live round through the task's
     * {@link LiveAnswerStream}, which decides what of it is shown (and adds the
     * separator). Runs under the round's lock.
     */
    private void forwardFiltered(String token, boolean firstOfRound) {
        String text = answer.filter(token);
        if (text.isEmpty()) {
            return;
        }
        roundShownChars += text.length();
        try {
            eventSink.onToken(text);
        } catch (Exception e) {
            LOGGER.warnf("Error sending token event: %s", e.getMessage());
        }
    }

    /**
     * {@code failure} as it should leave this round: unchanged when nothing was
     * forwarded (the retry may run the round again), otherwise a
     * {@link PartiallyStreamedRoundException} the retry will not repeat. With a
     * {@link LiveAnswerStream}, what counts is what reached the client, not the raw
     * text the filter held back.
     */
    private RuntimeException partiallyStreamed(AbandonableStreamCall call, RuntimeException failure) {
        int forwardedChars = answer != null ? roundShownChars : call.forwardedText().length();
        if (forwardedChars == 0) {
            return failure;
        }
        LOGGER.warnf("[%s] Streaming model round failed after %d characters were sent to the client; not retrying it: %s", modelType,
                forwardedChars, failure.getMessage());
        return new PartiallyStreamedRoundException(failure);
    }
}
