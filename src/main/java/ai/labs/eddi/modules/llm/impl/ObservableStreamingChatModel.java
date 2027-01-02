/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.secrets.ResolvedCredentials;
import ai.labs.eddi.engine.runtime.LogRecordRedactor;
import ai.labs.eddi.modules.llm.pricing.ReportedUsage;
import ai.labs.eddi.modules.llm.pricing.UsageMetering;
import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.chat.Capability;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.CompleteToolCall;
import dev.langchain4j.model.chat.response.PartialResponse;
import dev.langchain4j.model.chat.response.PartialResponseContext;
import dev.langchain4j.model.chat.response.PartialThinking;
import dev.langchain4j.model.chat.response.PartialThinkingContext;
import dev.langchain4j.model.chat.response.PartialToolCall;
import dev.langchain4j.model.chat.response.PartialToolCallContext;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import org.jboss.logging.Logger;

import java.util.Collection;
import java.util.List;
import java.util.Set;

/**
 * Streaming counterpart to {@link ObservableChatModel}: adds provider-agnostic
 * request/response logging and telemetry to any {@link StreamingChatModel}.
 * Applied by {@link ChatModelRegistry} to every streaming model it builds.
 * <p>
 * <strong>Deliberately no timeout here.</strong> {@link ObservableChatModel}
 * bounds a synchronous call with {@code Future.get}, which is the right shape
 * for a single request/response. It is the wrong shape for a stream: an overall
 * wall-clock bound kills a healthy long answer, and cancelling the awaiting
 * thread does not stop the provider's callback thread. A streaming task is
 * bounded at two other, streaming-appropriate places instead:
 * <ul>
 * <li>the {@code timeout} parameter, which every streaming builder passes to
 * its HTTP client as the request/read timeout — for the JDK client that is the
 * time to the first response headers, so it detects a provider that never
 * answers without truncating one that answers slowly;</li>
 * <li>{@code streamingTimeoutSeconds}, the overall backstop
 * {@code StreamingLegacyChatExecutor} applies to the whole stream, which
 * defaults so that it never fires before the configured {@code timeout}.</li>
 * </ul>
 */
class ObservableStreamingChatModel implements StreamingChatModel {
    private static final Logger LOGGER = Logger.getLogger(ObservableStreamingChatModel.class);

    private final StreamingChatModel delegate;
    private final String modelType;
    private final boolean logRequests;
    private final boolean logResponses;
    private final List<ChatModelListener> listeners;

    /** Whether requests are logged; for tests of the registry's wiring. */
    boolean logsRequests() {
        return logRequests;
    }

    /** Whether responses are logged; for tests of the registry's wiring. */
    boolean logsResponses() {
        return logResponses;
    }

    ObservableStreamingChatModel(StreamingChatModel delegate, String modelType, boolean logRequests, boolean logResponses,
            ChatModelListener telemetryListener) {
        this(delegate, modelType, logRequests, logResponses, telemetryListener, null);
    }

    ObservableStreamingChatModel(StreamingChatModel delegate, String modelType, boolean logRequests, boolean logResponses,
            ChatModelListener telemetryListener, String telemetryProvider) {
        this.delegate = delegate;
        this.modelType = modelType;
        this.logRequests = logRequests;
        this.logResponses = logResponses;

        // EDDI's listener only, for the same reason as ObservableChatModel: doChat
        // forwards to delegate.chat(), so the delegate dispatches its own listeners.
        this.listeners = telemetryListener == null
                ? List.of()
                : List.of(LlmTelemetryListener.forModelType(telemetryListener, modelType, telemetryProvider));
    }

    /**
     * {@code doChat} is the override, not either {@code chat} overload, and that
     * placement is load-bearing.
     * <p>
     * {@code StreamingChatModel.chat(ChatRequest, ChatRequestOptions, handler)} is
     * where the interface reads {@link #listeners()} and fires
     * {@code onRequest}/{@code onResponse}/{@code onError} around {@code doChat}.
     * An earlier revision of this class overrode <em>both</em> {@code chat}
     * overloads, which meant that default never ran, this decorator's
     * {@code listeners()} was never consulted, and EDDI's telemetry listener never
     * fired on a streaming turn at all — silently, because nothing asserted a
     * callback.
     * <p>
     * Forwarding to {@code delegate.chat(...)} rather than
     * {@code delegate.doChat(...)} is the same constraint the synchronous decorator
     * documents: a {@link StreamingChatModel} may implement either, and
     * re-dispatching to the wrong one hits the interface default and blows up with
     * "Not implemented". Jlama and Vertex Gemini both override {@code chat}. The
     * delegate therefore dispatches its own listeners, which is why
     * {@link #listeners()} carries only EDDI's.
     */
    /**
     * The credentials this model was built with, and where a failure is pinned to
     * them — as on {@link ObservableChatModel}. Set once by the registry before the
     * model is published.
     */
    private volatile ResolvedCredentials credentialStore;
    private volatile Set<String> credentials = Set.of();

    /** See {@link ObservableChatModel}'s method of the same name. */
    ObservableStreamingChatModel pinFailuresTo(ResolvedCredentials store, Collection<String> values) {
        this.credentials = values == null ? Set.of() : Set.copyOf(values);
        this.credentialStore = store;
        return this;
    }

    @Override
    public void doChat(ChatRequest request, StreamingChatResponseHandler handler) {
        logRequest(request);
        try {
            delegate.chat(request, metering(observing(handler), request));
        } catch (RuntimeException e) {
            ResolvedCredentials.pin(credentialStore, e, credentials);
            throw e;
        }
    }

    /**
     * Meters the complete response's token usage (see {@link UsageMetering}) before
     * anything downstream — EDDI's listener included — sees it. Every other
     * callback is forwarded as is, context variants included, because this wrapper
     * is always applied.
     */
    private StreamingChatResponseHandler metering(StreamingChatResponseHandler handler, ChatRequest request) {
        ReportedUsage.Origin origin = ReportedUsage.Origin.current();
        return new StreamingChatResponseHandler() {
            @Override
            public void onPartialResponse(String partialResponse) {
                handler.onPartialResponse(partialResponse);
            }

            @Override
            public void onPartialResponse(PartialResponse partialResponse, PartialResponseContext context) {
                handler.onPartialResponse(partialResponse, context);
            }

            @Override
            public void onPartialThinking(PartialThinking partialThinking) {
                handler.onPartialThinking(partialThinking);
            }

            @Override
            public void onPartialThinking(PartialThinking partialThinking, PartialThinkingContext context) {
                handler.onPartialThinking(partialThinking, context);
            }

            @Override
            public void onPartialToolCall(PartialToolCall partialToolCall) {
                handler.onPartialToolCall(partialToolCall);
            }

            @Override
            public void onPartialToolCall(PartialToolCall partialToolCall, PartialToolCallContext context) {
                handler.onPartialToolCall(partialToolCall, context);
            }

            @Override
            public void onCompleteToolCall(CompleteToolCall completeToolCall) {
                handler.onCompleteToolCall(completeToolCall);
            }

            @Override
            public void onUnmappedRawEvent(Object rawEvent) {
                handler.onUnmappedRawEvent(rawEvent);
            }

            @Override
            public void onCompleteResponse(ChatResponse completeResponse) {
                handler.onCompleteResponse(UsageMetering.meter(completeResponse, modelType, request, origin));
            }

            @Override
            public void onError(Throwable error) {
                // First, before any handler logs or stores it: the failure carries this
                // model's credentials from here on.
                ResolvedCredentials.pin(credentialStore, error, credentials);
                handler.onError(error);
            }
        };
    }

    private void logRequest(ChatRequest request) {
        if (logRequests && LOGGER.isDebugEnabled()) {
            // DEBUG and redacted, as in ObservableChatModel: the last message is the
            // user's own text (L12 of the 2026-10-15 security review).
            var messages = request.messages();
            var lastMsg = messages.isEmpty() ? "<empty>" : messages.getLast().toString();
            LOGGER.debugf("[%s] Streaming chat request: %d messages, last: \"%s\"", modelType, messages.size(),
                    truncate(LogRecordRedactor.rewrite(lastMsg), 200));
        }
    }

    private StreamingChatResponseHandler observing(StreamingChatResponseHandler handler) {
        if (!logResponses) {
            return handler;
        }

        long startMs = System.currentTimeMillis();
        var accumulated = new StringBuilder();

        return new StreamingChatResponseHandler() {
            @Override
            public void onPartialResponse(String partialResponse) {
                accumulate(partialResponse);
                handler.onPartialResponse(partialResponse);
            }

            // The context variants and the non-text partials are forwarded as they
            // came: the context carries the provider's StreamingHandle, which the
            // streaming contract uses to stop a cancelled stream, and thinking and
            // tool-call deltas are what keep a long silent round from looking idle.
            // The interface defaults would drop the context, and the non-text partials
            // altogether, whenever response logging is on.
            @Override
            public void onPartialResponse(PartialResponse partialResponse, PartialResponseContext context) {
                accumulate(partialResponse != null ? partialResponse.text() : null);
                handler.onPartialResponse(partialResponse, context);
            }

            @Override
            public void onPartialThinking(PartialThinking partialThinking) {
                handler.onPartialThinking(partialThinking);
            }

            @Override
            public void onPartialThinking(PartialThinking partialThinking, PartialThinkingContext context) {
                handler.onPartialThinking(partialThinking, context);
            }

            @Override
            public void onPartialToolCall(PartialToolCall partialToolCall) {
                handler.onPartialToolCall(partialToolCall);
            }

            @Override
            public void onPartialToolCall(PartialToolCall partialToolCall, PartialToolCallContext context) {
                handler.onPartialToolCall(partialToolCall, context);
            }

            @Override
            public void onCompleteToolCall(CompleteToolCall completeToolCall) {
                handler.onCompleteToolCall(completeToolCall);
            }

            // A provider event langchain4j does not map (Bedrock's tool-call input
            // deltas, for one) still shows the stream is alive.
            @Override
            public void onUnmappedRawEvent(Object rawEvent) {
                handler.onUnmappedRawEvent(rawEvent);
            }

            private void accumulate(String partialResponse) {
                if (partialResponse != null) {
                    synchronized (accumulated) {
                        accumulated.append(partialResponse);
                    }
                }
            }

            @Override
            public void onCompleteResponse(ChatResponse completeResponse) {
                // DEBUG, like the request line (model output about the user's conversation).
                LOGGER.debugf("[%s] Streaming chat response (%dms): \"%s\"", modelType,
                        System.currentTimeMillis() - startMs, truncate(LogRecordRedactor.rewrite(snapshot()), 500));
                handler.onCompleteResponse(completeResponse);
            }

            @Override
            public void onError(Throwable error) {
                LOGGER.infof("[%s] Streaming chat error after %dms (%d chars streamed): %s", modelType,
                        System.currentTimeMillis() - startMs, snapshot().length(),
                        error != null ? ResolvedCredentials.scrubFailure(credentialStore, error, error.getMessage()) : "<null>");
                handler.onError(error);
            }

            private String snapshot() {
                synchronized (accumulated) {
                    return accumulated.toString();
                }
            }
        };
    }

    @Override
    public ChatRequestParameters defaultRequestParameters() {
        return delegate.defaultRequestParameters();
    }

    /**
     * EDDI's telemetry listener, and only that — mirroring
     * {@link ObservableChatModel#listeners()}, and for the same reason:
     * {@link #doChat} forwards to {@code delegate.chat}, so the delegate dispatches
     * its own listeners. Carrying them here as well would fire each of them twice.
     */
    @Override
    public List<ChatModelListener> listeners() {
        return listeners;
    }

    @Override
    public ModelProvider provider() {
        return delegate.provider();
    }

    @Override
    public Set<Capability> supportedCapabilities() {
        return delegate.supportedCapabilities();
    }

    private static String truncate(String text, int maxLen) {
        if (text == null)
            return "<null>";
        return text.length() <= maxLen ? text : text.substring(0, maxLen) + "…";
    }

    /**
     * Wraps a StreamingChatModel with request/response logging and telemetry.
     * <p>
     * <b>Always wraps</b>, for the same reason as {@link ObservableChatModel#wrap}:
     * returning the bare model when no logging flag is set left the default path
     * with nowhere to attach a listener, and so with no telemetry at all.
     * <p>
     * {@code timeout} deliberately does not trigger wrapping — see the class
     * javadoc; it is honoured by the provider's own streaming HTTP client and by
     * the executor's overall backstop.
     */
    static StreamingChatModel wrap(StreamingChatModel model, String modelType, String logReq, String logResp,
                                   ChatModelListener telemetryListener) {
        return wrap(model, modelType, logReq, logResp, telemetryListener, null);
    }

    /**
     * As
     * {@link #wrap(StreamingChatModel, String, String, String, ChatModelListener)},
     * reporting {@code telemetryProvider} (when non-null) as the provider name.
     */
    static StreamingChatModel wrap(StreamingChatModel model, String modelType, String logReq, String logResp,
                                   ChatModelListener telemetryListener, String telemetryProvider) {
        boolean logRequests = Boolean.parseBoolean(logReq);
        boolean logResponses = Boolean.parseBoolean(logResp);

        return new ObservableStreamingChatModel(model, modelType, logRequests, logResponses, telemetryListener, telemetryProvider);
    }
}
