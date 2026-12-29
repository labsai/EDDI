/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.engine.runtime.ConversationQueueRefusedException;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IConversationService.AgentMismatchException;
import ai.labs.eddi.engine.api.IConversationService.AgentNotReadyException;
import ai.labs.eddi.engine.api.IConversationService.ConversationAwaitingApprovalException;
import ai.labs.eddi.engine.api.IConversationService.ConversationEndedException;
import ai.labs.eddi.engine.api.IConversationService.ConversationNotFoundException;
import ai.labs.eddi.engine.api.IConversationService.InputTooLargeException;
import ai.labs.eddi.engine.api.IConversationService.StreamingResponseHandler;
import ai.labs.eddi.engine.api.IRestAgentEngineStreaming;
import ai.labs.eddi.engine.gdpr.ProcessingRestrictedException;
import ai.labs.eddi.engine.gdpr.ProcessingRestrictionUnavailableException;
import ai.labs.eddi.engine.gdpr.ProcessingRestrictionUnavailableExceptionMapper;
import ai.labs.eddi.engine.exception.InputTooLargeExceptionMapper;
import ai.labs.eddi.engine.memory.ConversationTooLargeException;
import ai.labs.eddi.engine.memory.TurnFinishReason;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.org.OrgBound;
import ai.labs.eddi.engine.tenancy.QuotaAccountingUnavailableException;
import ai.labs.eddi.engine.tenancy.QuotaExceededException;
import ai.labs.eddi.engine.tenancy.rest.QuotaAccountingUnavailableExceptionMapper;

import ai.labs.eddi.engine.lifecycle.TaskId;
import ai.labs.eddi.engine.lifecycle.ToolDisplay;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.memory.RestrictedTaskErrors;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.model.TurnError;
import ai.labs.eddi.engine.security.ClientContextGuard;
import ai.labs.eddi.engine.security.ConfigurationDetailAudience;
import ai.labs.eddi.engine.security.ConversationAccessGuard;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.sse.Sse;
import jakarta.ws.rs.sse.SseEventSink;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * SSE streaming implementation — maps ConversationService streaming events to
 * JAX-RS SSE events.
 * <p>
 * Event types:
 * <ul>
 * <li>{@code task_start} — lifecycle task began execution</li>
 * <li>{@code task_complete} — lifecycle task finished</li>
 * <li>{@code token} — LLM response token</li>
 * <li>{@code cascade_step_start} — a multi-model cascade step began
 * ({@code stepIndex}, {@code modelType}, {@code modelName},
 * {@code totalSteps})</li>
 * <li>{@code cascade_escalation} — a cascade step was rejected and escalated
 * ({@code fromStep}, {@code toStep}, {@code confidence}, {@code threshold},
 * {@code reason}, {@code durationMs})</li>
 * <li>{@code llm_retry} — the LLM task re-asked the same model after an
 * unusable reply ({@code reason}, {@code attempt})</li>
 * <li>{@code stream_retracted} — the text an LLM task streamed for its answer
 * is withdrawn; the client clears it from the reply ({@code reason}:
 * {@code retry}, {@code guardrail} or {@code fallback}; {@code taskId};
 * {@code chars}, how many UTF-16 code units to remove from the reply's
 * end)</li>
 * <li>{@code guardrail_triggered} — an input, output or tool-call guardrail
 * fired ({@code type}, {@code phase}, {@code action}, {@code taskId})</li>
 * <li>{@code tool_call} / {@code tool_result} — one tool call started /
 * finished: name, call id, status and duration, never arguments or raw results
 * ({@code tool_result} adds {@code ok} and a redacted, bounded {@code summary};
 * a designer's {@code toolDisplay} may add a label and a few allow-listed
 * argument values to {@code tool_call})</li>
 * <li>{@code hitl_resume} — {@code /resume/stream} only: the decision was
 * committed</li>
 * <li>{@code approval_required} — the turn ended waiting for a human; sent just
 * before {@code done}</li>
 * <li>{@code task_failed} — a lifecycle task failed ({@code taskId},
 * {@code taskType}, {@code durationMs}, {@code errorType} — the
 * {@code FailureClass} name — and {@code error}, the redacted digest the turn's
 * {@code error.message} also carries). Not sent for a cancelled turn.</li>
 * <li>{@code cancelled} — the turn was cancelled and discarded
 * ({@code conversationState}, {@code persisted: false}); sent just before
 * {@code done}</li>
 * <li>{@code done} — the final event: a reduced snapshot
 * ({@code conversationState}, {@code hitlPausedAt},
 * {@code conversationOutputs}, {@code finishReason} and {@code error}, all but
 * the first when present; {@code finishReason} is {@code length},
 * {@code content_filter} or {@code empty} and is absent for a plain complete
 * answer; a cancelled turn's done carries no outputs); the full snapshot is
 * available from the conversation GET endpoint</li>
 * <li>{@code error} — error during processing</li>
 * </ul>
 */
@ApplicationScoped
@OrgBound
public class RestAgentEngineStreaming implements IRestAgentEngineStreaming {

    private static final Logger LOGGER = Logger.getLogger(RestAgentEngineStreaming.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * Audit actor recorded when a turn is cancelled because the SSE client went
     * away.
     */
    static final String CANCELLED_BY_CLIENT_DISCONNECT = "system:client-disconnect";

    /**
     * Default for {@code eddi.streaming.cancel-on-client-disconnect}.
     *
     * @see #cancelOnClientDisconnect
     */
    static final String DEFAULT_CANCEL_ON_CLIENT_DISCONNECT = "true";

    /**
     * Default for {@code eddi.streaming.keepalive-interval-seconds}.
     *
     * @see #keepAliveIntervalSeconds
     */
    static final int DEFAULT_KEEPALIVE_INTERVAL = 15;

    /** {@link #DEFAULT_KEEPALIVE_INTERVAL} as the config annotation needs it. */
    static final String DEFAULT_KEEPALIVE_INTERVAL_SECONDS = "" + DEFAULT_KEEPALIVE_INTERVAL;

    /** The SSE comment text of a keep-alive frame ({@code : keep-alive}). */
    static final String KEEPALIVE_COMMENT = SseChannel.KEEPALIVE_COMMENT;

    private final IConversationService conversationService;
    private final ConversationAccessGuard conversationAccessGuard;

    /**
     * Whether a vanished SSE client cancels the turn it was streaming
     * ({@code eddi.streaming.cancel-on-client-disconnect}, default {@code true}).
     *
     * <p>
     * <strong>Enabled</strong> (default) stops generation the moment the client is
     * gone, which is the whole point: closing the tab at token 5 of 4000 otherwise
     * still runs — and bills — the full completion and may escalate through every
     * cascade model on the way. The trade-off is that a cancelled turn is
     * DISCARDED, not saved: {@code ConversationService} deliberately skips
     * persistence for a cancelled turn (a partial snapshot must never overwrite a
     * newer or terminal state), so the user's own message and everything produced
     * so far are lost and the conversation settles on
     * {@code EXECUTION_INTERRUPTED}. That state is recoverable — the next
     * {@code say} runs a fresh turn — but the dropped turn has to be re-sent.
     * </p>
     *
     * <p>
     * <strong>Disabled</strong> lets the turn run to completion and persist even
     * though nobody is reading the stream, so a transient drop (proxy idle timeout,
     * a phone switching from Wi-Fi to cellular) costs the generation but never
     * loses the exchange — the client sees the full answer when it reloads the
     * conversation. Deployments on flaky mobile networks, or ones where a lost turn
     * is more expensive than a wasted completion, should turn this off.
     * </p>
     *
     * <p>
     * This is the deployment default. An agent overrides it for its own
     * conversations with {@code streamingClientDisconnect} ({@code cancel} or
     * {@code finish}), delivered with the turn when it starts — a disconnect never
     * reads a store. Once the turn has finished generating, a disconnect never
     * cancels it.
     * </p>
     */
    private final boolean cancelOnClientDisconnect;

    /**
     * Whether a vanished client of a {@code /resume/stream} cancels the resumed
     * turn ({@code eddi.streaming.resume-cancel-on-client-disconnect}, default
     * {@code false}). Governs the resume stream only; {@code /stream} keeps
     * {@link #cancelOnClientDisconnect}.
     *
     * <p>
     * Off by default because a resume is a deliberate human decision: a phone that
     * drops the connection right after Approve must not cancel a turn whose
     * approved tool calls may already have run, discarding the turn and its trace
     * while the side effects stay. The resumed turn finishes and persists, and the
     * client reads the outcome when it reconnects. Turn it on to stop generation
     * when nobody is watching, accepting that the turn is then lost, as on
     * {@code /stream}.
     * </p>
     */
    @Inject
    @ConfigProperty(name = "eddi.streaming.resume-cancel-on-client-disconnect", defaultValue = "false")
    boolean resumeCancelOnClientDisconnect;

    /**
     * How long a turn's stream may stay silent before EDDI writes an SSE comment
     * line ({@code : keep-alive}) on it
     * ({@code eddi.streaming.keepalive-interval-seconds}, default 15; {@code 0}
     * turns it off).
     *
     * <p>
     * A turn can go a minute without a single event: a model working out a tool
     * call or a structured reply emits no tokens until it is done. Load balancers
     * and proxies close a connection that carries no bytes for their idle timeout
     * (60 s on an AWS ALB by default), and with {@code cancel-on-client-disconnect}
     * on, that close also discards the turn. The comment line keeps bytes moving;
     * SSE clients ignore comments by definition, so no consumer has to know about
     * it. It is only written when nothing else was sent for the whole interval, so
     * a stream of tokens carries no extra frames. Once the turn has written an
     * event of its own, a tick that finds the sink closed is treated like any other
     * send to a vanished client, so a dropped connection is noticed during the
     * silent stretch too. Before that the turn may still be queued behind another
     * turn of the same conversation, so the tick only stops; the turn's own first
     * event handles the disconnect, as it always did.
     * </p>
     */
    private final int keepAliveIntervalSeconds;

    /**
     * {@code systemRuntime.agentTimeoutInSeconds}: how long the watchdog waits for
     * a turn before it gives up on it.
     *
     * <p>
     * The keep-alive tick uses it as a backstop. A turn the watchdog gave up on
     * normally ends its stream itself, with the error its interrupted pipeline
     * reports. A body that swallowed the interrupt and hangs never does, and REST
     * has its {@code 408} for that case while a stream had nothing: it stayed open,
     * kept warm by the keep-alive, for as long as the body hung. So once the turn
     * has written its first event, a stream that then carries none of the turn's
     * events for this timeout plus one keep-alive interval is ended with an
     * {@code error} event, code {@code turn_timeout}. A live turn cannot reach
     * that: the watchdog bounds it at this timeout from its start. A turn still
     * queued has written no event yet, so its wait is never cut. With the
     * keep-alive off ({@code 0}) nothing ticks, and the backstop is off too.
     * </p>
     */
    private final int agentTimeoutSeconds;

    /**
     * The {@code code} of the error event that ends a stream the backstop gave up
     * on.
     */
    static final String TURN_TIMEOUT_CODE = "turn_timeout";

    /** The event sent before {@code done} for a turn that was cancelled. */
    static final String EVENT_CANCELLED = "cancelled";

    /**
     * The shared SSE transport — one keep-alive thread for every stream, the
     * disconnect executor, the per-stream buffering limits, the node's stream
     * capacity and the stream meters ({@link SseStreams}). Field-injected with an
     * unmetered default so the directly constructed unit tests keep it non-null.
     */
    @Inject
    SseStreams sseStreams = SseStreams.unmetered();

    /**
     * Removes the engine-reserved keys from client-supplied context. Field-injected
     * with the strict default so directly constructed unit tests keep it non-null
     * (CDI overwrites it with the configured bean in production).
     */
    @Inject
    ClientContextGuard clientContextGuard = ClientContextGuard.strict();

    /**
     * With {@link #resourceAccessGuard}, decides who is told the full text of a
     * failure that names a vault reference; nullable in unit tests, where nobody
     * is.
     */
    @Inject
    SecurityIdentity identity;

    @Inject
    ResourceAccessGuard resourceAccessGuard;

    /**
     * Admits a streamed resume with the plain {@code /resume}'s checks; nullable in
     * unit tests that never resume.
     */
    @Inject
    RestAgentEngine restAgentEngine;

    /**
     * Reads the {@value #RETRACTABLE_PARAM} query parameter of the active request;
     * nullable in unit tests (then no client can retract).
     */
    @Inject
    CurrentVertxRequest currentVertxRequest;

    /**
     * Query parameter by which a client of {@code /stream} and
     * {@code /resume/stream} declares that it handles {@code stream_retracted}.
     * Without it the turn is streamed as before this event existed: an answer that
     * may still be replaced (a re-asking {@code streamTextField} task, a
     * {@code retract} output guardrail) is buffered and sent once, so a client that
     * ignores unknown events never shows withdrawn text with its replacement
     * appended.
     */
    static final String RETRACTABLE_PARAM = "retractable";

    /** Reads {@code X-EDDI-Turn-Deadline-Ms}; nullable in unit tests. */
    @Inject
    TurnDeadlineHeaderReader turnDeadlineHeaderReader;

    /**
     * Reads {@code Idempotency-Key} / {@code X-EDDI-Request-Id}; nullable in unit
     * tests.
     */
    @Inject
    IdempotencyKeyHeaderReader idempotencyKeyHeaderReader;

    @Inject
    public RestAgentEngineStreaming(IConversationService conversationService,
            ConversationAccessGuard conversationAccessGuard,
            @ConfigProperty(name = "eddi.streaming.cancel-on-client-disconnect",
                            defaultValue = DEFAULT_CANCEL_ON_CLIENT_DISCONNECT) boolean cancelOnClientDisconnect,
            @ConfigProperty(name = "eddi.streaming.keepalive-interval-seconds",
                            defaultValue = DEFAULT_KEEPALIVE_INTERVAL_SECONDS) int keepAliveIntervalSeconds,
            @ConfigProperty(name = "systemRuntime.agentTimeoutInSeconds") int agentTimeoutSeconds) {
        this.conversationService = conversationService;
        this.conversationAccessGuard = conversationAccessGuard;
        this.cancelOnClientDisconnect = cancelOnClientDisconnect;
        this.keepAliveIntervalSeconds = Math.max(0, keepAliveIntervalSeconds);
        this.agentTimeoutSeconds = agentTimeoutSeconds;
    }

    /**
     * Convenience constructor for the direct-construction unit tests — applies the
     * shipped default for {@code systemRuntime.agentTimeoutInSeconds} (60).
     */
    RestAgentEngineStreaming(IConversationService conversationService,
            ConversationAccessGuard conversationAccessGuard, boolean cancelOnClientDisconnect, int keepAliveIntervalSeconds) {
        this(conversationService, conversationAccessGuard, cancelOnClientDisconnect, keepAliveIntervalSeconds, 60);
    }

    /**
     * Convenience constructor for the direct-construction unit tests — applies the
     * shipped default for {@code eddi.streaming.keepalive-interval-seconds}.
     */
    RestAgentEngineStreaming(IConversationService conversationService,
            ConversationAccessGuard conversationAccessGuard, boolean cancelOnClientDisconnect) {
        this(conversationService, conversationAccessGuard, cancelOnClientDisconnect,
                DEFAULT_KEEPALIVE_INTERVAL);
    }

    /**
     * Convenience constructor for the direct-construction unit tests — applies the
     * shipped defaults for both streaming settings.
     */
    RestAgentEngineStreaming(IConversationService conversationService,
            ConversationAccessGuard conversationAccessGuard) {
        this(conversationService, conversationAccessGuard, Boolean.parseBoolean(DEFAULT_CANCEL_ON_CLIENT_DISCONNECT));
    }

    @Override
    public void sayStreaming(String conversationId, Boolean returnDetailed, Boolean returnCurrentStepOnly, List<String> returningFields,
                             InputData inputData, SseEventSink eventSink, Sse sse) {

        final String safeConversationId = sanitize(conversationId);

        // A node at capacity answers a plain 503 before the sink is touched and
        // before the ownership check reads the database for a turn it will refuse.
        conversationService.refuseIfAtCapacity(conversationId);

        // The stream slot comes before the ownership check and its database read: a
        // node at its stream capacity answers 503 without touching the store. Every
        // refusal below gives the slot back. The sink is not written to until the
        // turn is admitted, so the refusals still surface as plain HTTP errors.
        final SseStream stream = new SseStream(conversationId, safeConversationId, eventSink, sse, cancelOnClientDisconnect, true);
        try {
            admitTurn(conversationId, inputData);
        } catch (Throwable refusal) {
            stream.releaseIfUnused();
            throw refusal;
        }
        // Admitted. This thread writes the response head now, before the turn's
        // thread can: see SseChannel.openResponse.
        stream.openResponse();
        stream.startKeepAlive();

        try {
            conversationService.sayStreaming(conversationId, returnDetailed, returnCurrentStepOnly, returningFields, inputData,
                    turnHandler(stream, safeConversationId, false, clientAcceptsRetraction()));
        } catch (Throwable e) {
            // Throwable, not Exception: an Error here must not leak the slot either. A
            // path that already claimed the terminal frame closes the stream itself.
            if (!stream.tryMarkTerminal()) {
                return;
            }
            try {
                stream.send("error", e instanceof Exception exception
                        ? buildKnownConditionOrOpaqueErrorEvent("Failed to start streaming for conversation " + safeConversationId,
                                exception)
                        : logAndBuildOpaqueErrorEvent("Failed to start streaming for conversation " + safeConversationId, e));
            } finally {
                stream.close(SseChannel.CloseReason.FAILED);
            }
        }
    }

    /**
     * The checks a {@code /stream} turn passes before its stream says anything —
     * each refusal is the plain HTTP error the non-streaming twin answers.
     */
    private void admitTurn(String conversationId, InputData inputData) {
        // Same owner-or-admin gate the non-streaming twin applies (RestAgentEngine)
        // — without it, anyone who learns a conversationId could drive a turn under
        // its owner's identity. Runs BEFORE the sink is touched so the denial
        // surfaces as a plain 403 rather than an SSE 'error' event on a 200 stream.
        // ConversationService re-checks: this layer is defence in depth.
        // Owner or admin, plus the agent USE re-check every turn gets (L4).
        conversationAccessGuard.requireConversationTurnAccess(conversationId);

        // The input cap, before the sink for the same reason: an oversized input is the
        // 413 InputTooLargeExceptionMapper answers, not an SSE 'error' event on a 200
        // stream. ConversationService re-checks, and the catch below still maps it.
        conversationService.requireInputWithinLimit(inputData);
        // Untyped context entries, likewise a plain 400 before the stream opens.
        RestAgentEngine.requireTypedContext(inputData.getContext());
        // Oversized context: the same 413, also before the stream opens.
        clientContextGuard.requireWithinLimits(inputData.getContext());

        // Engine-reserved context keys are only ever set by EDDI itself — see
        // ClientContextGuard. Same boundary as the non-streaming twin.
        clientContextGuard.strip(inputData);
        if (turnDeadlineHeaderReader != null) {
            turnDeadlineHeaderReader.apply(inputData);
        }
        if (idempotencyKeyHeaderReader != null) {
            try {
                idempotencyKeyHeaderReader.apply(inputData);
            } catch (TurnIdempotencyService.InvalidIdempotencyKeyException e) {
                // Before the sink is touched, like the input cap: a plain 400, not an
                // 'error' event on a 200 stream.
                throw new BadRequestException(e.getMessage(), Response.status(Response.Status.BAD_REQUEST)
                        .type(MediaType.APPLICATION_JSON).entity(RestAgentEngine.errorBody(
                                new TurnError("INVALID_IDEMPOTENCY_KEY", false, null, e.getMessage())))
                        .build());
            }
        }
    }

    @Override
    public void resumeStreaming(String conversationId, HitlDecision decision, Boolean returnDetailed, Boolean returnCurrentStepOnly,
                                List<String> returningFields, SseEventSink eventSink, Sse sse) {
        final String safeConversationId = sanitize(conversationId);
        final SseStream stream = new SseStream(conversationId, safeConversationId, eventSink, sse, resumeCancelOnClientDisconnect, false);

        // Admission is the plain /resume's, unchanged: the access checks, the decision
        // checks and the pre-commit refusals (400/403/404/409/503, a pause that is no
        // longer current, a secret-context error) all happen here, BEFORE the sink is
        // touched, so each surfaces as the plain HTTP error it is on /resume rather
        // than as an 'error' event on a 200 stream. The resumed turn is submitted
        // inside this call, after the last of those checks but with a refusal still
        // possible (a submit that is rejected), so the stream is held: the turn's
        // events wait until this thread has written the response head.
        stream.holdUntilOpened();
        Response refusal;
        try {
            refusal = restAgentEngine.resumeStreaming(conversationId, decision,
                    turnHandler(stream, safeConversationId, true, clientAcceptsRetraction()), returnDetailed, returnCurrentStepOnly,
                    returningFields);
        } catch (RuntimeException | Error e) {
            // An Error too: the unused slot is released whatever ends the admission.
            stream.releaseIfUnused();
            throw e;
        }
        if (refusal != null) {
            stream.releaseIfUnused();
            throw new WebApplicationException(refusal);
        }
        // The decision is committed: write the response head and what the turn has
        // produced meanwhile, and only now keep the connection warm. A turn that
        // already finished stops the tick itself (it sees the terminal flag).
        stream.openResponse();
        stream.startKeepAlive();
    }

    /**
     * Whether the active request opted in to {@code stream_retracted}
     * ({@value #RETRACTABLE_PARAM}{@code =true}). Read on the request thread,
     * before the turn runs; false without an active request.
     */
    boolean clientAcceptsRetraction() {
        if (currentVertxRequest == null) {
            return false;
        }
        try {
            RoutingContext current = currentVertxRequest.getCurrent();
            return current != null && Boolean.parseBoolean(current.request().getParam(RETRACTABLE_PARAM));
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * The events of one streamed turn, written to {@code stream}. Shared by a say
     * and a resume; a resume additionally announces its accepted decision and
     * answers a dropped resume with a typed error.
     */
    private StreamingResponseHandler turnHandler(SseStream stream, String safeConversationId, boolean resume, boolean retractable) {
        // Captured on the request thread; the events are written on the pipeline's.
        var audience = ConfigurationDetailAudience.of(identity, resourceAccessGuard);
        return new StreamingResponseHandler() {
            @Override
            public void onTurnStarted(String streamingClientDisconnect) {
                stream.applyAgentPolicy(streamingClientDisconnect);
            }

            @Override
            public void onTurnBound(Object turn) {
                stream.turn = turn;
            }

            @Override
            public void onCancelRequested() {
                stream.cancelRequested = true;
            }

            @Override
            public void onGenerationFinished() {
                stream.generationFinished = true;
            }

            @Override
            public void onTaskStart(TaskId taskId, String taskType, int index) {
                stream.send("task_start",
                        String.format("{\"taskId\":\"%s\",\"taskType\":\"%s\",\"index\":%d}", taskId.getIdentifier(), taskType, index));
            }

            @Override
            public void onToolCall(String toolName) {
                stream.send("tool_call",
                        String.format("{\"tool\":\"%s\"}", escapeJson(toolName)));
            }

            @Override
            public void onToolCall(String toolName, String callId, ToolDisplay display) {
                // Name, call id and - only when the designer configured toolDisplay - a
                // label and a few allow-listed argument values. Never the arguments.
                String displayName = display != null ? display.displayName() : null;
                Map<String, String> fields = display != null && !display.fields().isEmpty() ? display.fields() : null;
                stream.sendJson("tool_call", new ToolCallEvent(toolName, callId, displayName, fields));
            }

            @Override
            public void onToolResult(String toolName, String callId, String status, long durationMs) {
                onToolResult(toolName, callId, status, durationMs, "");
            }

            @Override
            public void onToolResult(String toolName, String callId, String status, long durationMs, String summary) {
                // The summary arrives redacted and bounded from the tool loop
                // (ToolTraceRedaction.summary), the same redaction as toolTrace.
                stream.sendJson("tool_result", new ToolResultEvent(toolName, callId, status, durationMs,
                        "ok".equals(status), summary == null ? "" : summary));
            }

            @Override
            public void onResumeAccepted(String pauseId, HitlDecision.HitlVerdict verdict) {
                stream.sendJson("hitl_resume", new HitlResumeEvent(pauseId, verdict != null ? verdict.name() : null));
            }

            @Override
            public void onSkipped(SimpleConversationMemorySnapshot snapshot) {
                if (!resume) {
                    onComplete(snapshot);
                    return;
                }
                // The accepted resume was dropped before it ran (cancelled, ended, busy):
                // the plain /resume answers 410/409 for this; a stream that is already
                // open says so as a typed error, with the codes the say stream uses.
                if (!stream.tryMarkTerminal()) {
                    return;
                }
                try {
                    stream.send("error", skippedResumeErrorEvent(snapshot));
                } finally {
                    stream.close(SseChannel.CloseReason.FAILED);
                }
            }

            @Override
            public void onTaskComplete(TaskId taskId, String taskType, long durationMs, Map<String, Object> summary) {
                var sb = new StringBuilder();
                sb.append(String.format("{\"taskId\":\"%s\",\"taskType\":\"%s\",\"durationMs\":%d", taskId.getIdentifier(), taskType,
                        durationMs));
                if (summary.containsKey("actions")) {
                    sb.append(",\"actions\":").append(toJsonArray(summary.get("actions")));
                }
                if (summary.containsKey("toolTrace")) {
                    try {
                        sb.append(",\"toolTrace\":").append(
                                MAPPER.writeValueAsString(summary.get("toolTrace")));
                    } catch (Exception ex) {
                        LOGGER.debugf("Failed to serialize toolTrace: %s", ex.getMessage());
                    }
                }
                if (summary.containsKey("confidence")) {
                    sb.append(",\"confidence\":").append(summary.get("confidence"));
                }
                sb.append("}");
                stream.send("task_complete", sb.toString());
            }

            @Override
            public void onToken(String token) {
                stream.send("token", token);
            }

            @Override
            public void onCascadeStepStart(int stepIndex, String modelType, String modelName, int totalSteps) {
                stream.sendJson("cascade_step_start",
                        new CascadeStepStartEvent(stepIndex, modelType, modelName, totalSteps));
            }

            @Override
            public void onCascadeEscalation(int fromStep, int toStep, double confidence, double threshold, String reason,
                                            long durationMs) {
                stream.sendJson("cascade_escalation",
                        new CascadeEscalationEvent(fromStep, toStep, finite(confidence), finite(threshold), reason, durationMs));
            }

            @Override
            public void onLlmRetry(String reason, int attempt) {
                stream.sendJson("llm_retry", new LlmRetryEvent(reason, attempt));
            }

            @Override
            public boolean canRetractStreamedText() {
                // Only a client that opted in (?retractable=true; the EDDI clients do)
                // handles stream_retracted; any other gets a replaceable answer buffered.
                return retractable;
            }

            @Override
            public void onStreamRetracted(String reason, String taskId, int chars) {
                stream.sendJson("stream_retracted", new StreamRetractedEvent(reason, taskId, chars));
            }

            @Override
            public void onGuardrailTriggered(String type, String phase, String action, String taskId) {
                stream.sendJson("guardrail_triggered", new GuardrailTriggeredEvent(type, phase, action, taskId));
            }

            @Override
            public void onAttachmentProgress(String fileName, String state, int pagesDone, int pagesTotal) {
                stream.sendJson("attachment_progress", new AttachmentProgressEvent(fileName, state, pagesDone, pagesTotal));
            }

            @Override
            public void onComplete(SimpleConversationMemorySnapshot snapshot) {
                // A turn that ran but was not stored never ends a stream with done, even
                // when it reaches this callback as a snapshot (a request waiting on the
                // idempotency key of a turn another request owned).
                if (snapshot != null && TurnNotStored.isNotStored(snapshot.getError())) {
                    onError(new TurnNotStored.TurnNotStoredException(snapshot.getError(), snapshot));
                    return;
                }
                // One terminal event per stream: the backstop or a shutdown may have
                // claimed it first; that path writes its frame and closes the stream, and
                // this one must not cut it off. The claimant's close sits in a finally
                // that starts right at the claim.
                if (!stream.tryMarkTerminal()) {
                    return;
                }
                SseChannel.CloseReason closeReason = SseChannel.CloseReason.FAILED;
                try {
                    closeReason = closeReasonOf(snapshot.getConversationState());
                    if (snapshot.getConversationState() == ConversationState.EXECUTION_INTERRUPTED) {
                        if (!stream.cancelRequested) {
                            closeReason = SseChannel.CloseReason.FAILED;
                            // Interrupted without anyone asking: the agent-timeout watchdog
                            // or a lost cluster lease gave up on the turn. That is not
                            // "cancelled" — the client did not stop it and may simply send
                            // the same input again. The turn was discarded, so no done.
                            stream.send("error", typedError("The turn was interrupted before it finished and was not stored",
                                    TURN_TIMEOUT_CODE, true));
                            return;
                        }
                        // A cancelled turn (/cancel, or a disconnect that cancels) is
                        // discarded, not stored: say so with its own event before done, as
                        // the group stream does, so a client can tell "stopped" from
                        // "answered".
                        stream.sendJson(EVENT_CANCELLED, new CancelledEvent(String.valueOf(snapshot.getConversationState()), false));
                    }
                    // A turn that ends waiting for a human says so, with the id the
                    // decision must name, before the final snapshot.
                    if (snapshot.getConversationState() == ConversationState.AWAITING_HUMAN) {
                        var pending = snapshot.getHitlPendingToolCalls();
                        int callCount = pending != null && pending.getCalls() != null ? pending.getCalls().size() : 0;
                        stream.sendJson("approval_required", new ApprovalRequiredEvent(
                                HitlDecision.pauseIdOf(snapshot.getHitlPausedAt()), snapshot.getHitlPauseType(), callCount));
                    }
                    // Send the final snapshot as JSON
                    stream.send("done", toJson(audience.render(snapshot)));
                } finally {
                    stream.close(closeReason);
                }
            }

            @Override
            public void onError(Throwable error) {
                if (!stream.tryMarkTerminal()) {
                    return;
                }
                try {
                    if (error instanceof ConversationStepRunner.TurnLeaseLostException) {
                        // Another node took the conversation over; this turn was discarded and
                        // is never stored (the REST twin answers 409 busy), so sending it again
                        // is safe. Expected in a cluster, not an internal error.
                        LOGGER.warnf("Turn stream of conversation %s ended: the node lost the conversation's lease; the turn "
                                + "was discarded", safeConversationId);
                        stream.send("error", typedError("The server handling this turn lost the conversation and discarded the "
                                + "turn; send it again", TURN_TIMEOUT_CODE, true));
                        return;
                    }
                    stream.send("error", error instanceof TurnNotStored.TurnNotStoredException notStored
                            ? notStoredErrorEvent(notStored)
                            : logAndBuildOpaqueErrorEvent("Streaming error for conversation " + safeConversationId, error));
                } finally {
                    stream.close(SseChannel.CloseReason.FAILED);
                }
            }

            @Override
            public void onTaskFailed(TaskId taskId, String taskType, long durationMs,
                                     String errorType, String errorSummary, RestrictedTaskErrors.Failure restricted) {
                onTaskFailed(taskId, taskType, durationMs, errorType, audience.sees(restricted.agentId()) ? restricted.summary() : errorSummary);
            }

            @Override
            public void onTaskFailed(TaskId taskId, String taskType, long durationMs,
                                     String errorType, String errorSummary) {
                stream.send("task_failed",
                        String.format("{\"taskId\":\"%s\",\"taskType\":\"%s\",\"durationMs\":%d,\"errorType\":\"%s\",\"error\":\"%s\"}",
                                escapeJson(taskId.getIdentifier()), escapeJson(taskType), durationMs,
                                escapeJson(errorType), escapeJson(errorSummary)));
            }
        };
    }

    /**
     * Maps the known client conditions {@code sayStreaming} rejects synchronously
     * to a typed {@code error} event — {@code {"message":…,"code":…}} — instead of
     * the opaque internal-error shape.
     * <p>
     * These are not internal errors: the non-streaming twin
     * ({@code RestAgentEngine}) gives each a proper status
     * (409/410/404/429/403/503) with a client-safe body, and before this method the
     * SAME condition on the streaming path surfaced as {@code {"message":"Internal
     * server error"}} — observed live when a message was sent into an
     * AWAITING_HUMAN conversation: the backend refused correctly and the client
     * rendered an opaque 500-style blob with no way to react.
     * <p>
     * Per exception, the message mirrors exactly what the twin already discloses —
     * echoed for the conditions whose message is a fixed safe template
     * (awaiting-approval, quota, GDPR restriction), replaced by the twin's fixed
     * text for those whose message names deployment internals (agent-not-ready
     * carries environment and agentId; mismatch carries ids). No new disclosure
     * either way. Everything else stays opaque via
     * {@link #logAndBuildOpaqueErrorEvent}: those paths' messages can name
     * collections, hosts and replica-set members.
     * <p>
     * The {@code code} field is the machine-readable part clients key on —
     * {@code awaiting_approval} is what lets the Manager re-render the approval
     * banner instead of an error blob when input races an undecided pause.
     */
    private String buildKnownConditionOrOpaqueErrorEvent(String context, Exception e) {
        String code;
        String message;
        if (e instanceof ConversationAwaitingApprovalException) {
            code = "awaiting_approval";
            message = e.getMessage();
        } else if (e instanceof ConversationNotFoundException) {
            // The twin answers 404 here. This message is a fixed template carrying
            // only the caller's own (sanitized) conversationId, so it is echoed
            // rather than replaced — no new disclosure.
            code = "conversation_not_found";
            message = e.getMessage();
        } else if (e instanceof InputTooLargeException) {
            // The twin answers 413. The message names only the length and the
            // documented limit, so it is echoed.
            code = InputTooLargeExceptionMapper.ERROR_CODE;
            message = e.getMessage();
        } else if (e instanceof ConversationEndedException) {
            code = "conversation_ended";
            message = "Conversation has ended";
        } else if (e instanceof ConversationTooLargeException) {
            // S6: refused before it ran — the twin answers 507. A fixed text: the
            // exception's own message names sizes and the property, not secrets, but
            // the client needs only the decision.
            code = "conversation_too_large";
            message = TurnNotStored.conversationFull().message();
        } else if (e instanceof AgentNotReadyException) {
            code = "agent_not_ready";
            message = "Agent is not deployed or not ready";
        } else if (e instanceof AgentMismatchException) {
            code = "agent_mismatch";
            message = "Agent version mismatch";
        } else if (e instanceof QuotaAccountingUnavailableException quotaUnavailable) {
            // The order relative to QuotaExceededException is irrelevant (they are
            // unrelated types), but the distinction is the one RestAgentEngine draws: the
            // store
            // could not answer, so this is not the tenant being over a limit. The
            // message is this class's own fixed text and names nothing internal, so
            // it is echoed rather than replaced — through the mapper's accessor, so a
            // thrower that supplies no message produces the same sentence here as on
            // the other two surfaces instead of "message":"".
            code = "quota_accounting_unavailable";
            message = QuotaAccountingUnavailableExceptionMapper.messageOf(quotaUnavailable);
        } else if (e instanceof QuotaExceededException) {
            code = "quota_exceeded";
            message = e.getMessage();
        } else if (e instanceof ProcessingRestrictedException) {
            code = "processing_restricted";
            message = e.getMessage();
        } else if (e instanceof ProcessingRestrictionUnavailableException restrictionUnavailable) {
            // The twin answers 503 restriction_status_unavailable. Without this
            // branch a store failover reached the client as
            // {"message":"Internal server error"} on every streamed turn, with an
            // ERROR stack trace per turn behind it — the honest-503 fix had landed on
            // the synchronous start endpoint only. The message is a fixed template
            // naming no deployment internals, so it is echoed rather than replaced —
            // through the mapper's accessor, so a thrower that supplies no message
            // produces the same sentence here as on the other two surfaces instead of
            // an empty one.
            code = "restriction_status_unavailable";
            message = ProcessingRestrictionUnavailableExceptionMapper.messageOf(restrictionUnavailable);
        } else if (e instanceof RejectedExecutionException) {
            // The node is draining for shutdown, or its coordinator / in-flight capacity
            // is spent: the turn never ran, so it is safe to send again (the REST twin
            // answers 503 capacity_exceeded). A fixed text: the exception's message is
            // not this class's own.
            code = CAPACITY_EXCEEDED_CODE;
            message = "The server cannot take this turn right now; send it again";
        } else {
            return logAndBuildOpaqueErrorEvent(context, e);
        }
        // WARN, not ERROR with stack trace: the request was rejected by design. A
        // coordinator refusal has its WARN line from the coordinator already.
        if (e instanceof ConversationQueueRefusedException) {
            LOGGER.debugf("%s: %s", context, e.getMessage());
        } else {
            LOGGER.warnf("%s: %s", context, e.getMessage());
        }
        return typedError(message, code);
    }

    /**
     * Log the failure detail at ERROR under a fresh correlation id and return the
     * only thing safe to push down the stream: a fixed message plus that id.
     * <p>
     * Same treatment {@code RestAgentManagement.logAndBuildOpaqueMessage} applies
     * to the non-streaming twin, and for the same reason — {@code sayStreaming}
     * loads the conversation snapshot, so sneaky-thrown
     * {@code ResourceStoreException}s reach these catches and their messages name
     * collections, hosts and replica-set members. Echoing them turned any failing
     * stream into deployment reconnaissance, over a channel a browser renders
     * directly.
     *
     * @return the JSON body of the {@code error} SSE event
     */
    private static String logAndBuildOpaqueErrorEvent(String context, Throwable error) {
        String correlationId = UUID.randomUUID().toString();
        LOGGER.errorf(error, "%s [correlationId=%s]: %s", context, correlationId,
                error != null ? error.getMessage() : "null");
        return String.format("{\"message\":\"Internal server error\",\"code\":\"%s\",\"retryable\":false,\"correlationId\":\"%s\"}",
                INTERNAL_ERROR_CODE, correlationId);
    }

    /**
     * The terminal event of a streamed turn that ran but was not stored (A1): its
     * tokens are already on the wire, so instead of {@code done} the stream ends
     * with {@code {"message":…,"code":"turn_not_stored","reason":…,"retryable":…}}.
     * The message is the reason's fixed text, never the driver's. Not one of the
     * pre-turn refusal codes: the turn did run, so a client keeps the user's
     * message and shows the error in place of the answer.
     */
    String notStoredErrorEvent(TurnNotStored.TurnNotStoredException notStored) {
        TurnNotStored.Reason reason = TurnNotStored.reasonOf(notStored.getError());
        TurnError error = notStored.getError() != null ? notStored.getError() : reason.error();
        return String.format("{\"message\":\"%s\",\"code\":\"turn_not_stored\",\"reason\":\"%s\",\"retryable\":%s}",
                escapeJson(error.message()), reason.tag(), error.retryable());
    }

    /**
     * Prefix every line of an SSE payload with one space.
     * <p>
     * The SSE grammar is {@code field ":" [ space ] value}, and a consumer strips a
     * single leading space from each {@code data:} line — it cannot tell a
     * separator space from the payload's own first character. RESTEasy Reactive
     * writes {@code data:} with NO separator, so a payload that begins with a space
     * arrives one space short.
     * <p>
     * That is not cosmetic for a token stream. The model emits {@code "-"} then
     * {@code " alpha"}; the client reassembled {@code "-alpha"}, which is no longer
     * a Markdown list item, and words split across tokens ran together ("quota
     * enforcement" → "quotaenforcement"). Whole replies rendered as one mangled
     * paragraph.
     * <p>
     * Padding every line — not just the first — is what makes it correct: RESTEasy
     * emits one {@code data:} line per {@code \n}, so an indented continuation line
     * would otherwise lose a space of its own indentation. The consumer strips
     * exactly the space added here and the payload survives byte for byte.
     * Spec-compliant clients are unaffected by the change; this only makes EDDI's
     * output match what they already assume.
     */
    static String padDataLines(String data) {
        if (data == null || data.isEmpty()) {
            return data;
        }
        // \r is a line break to RESTEasy's SSE serializer too (SseUtil starts a
        // new data: line on either), so a payload with a bare \r would get an
        // UNPADDED continuation line. Normalise \r\n and \r to \n first; the
        // consumer reassembles data lines with \n regardless, so the
        // normalisation is invisible to it.
        String normalised = data.replace("\r\n", "\n").replace('\r', '\n');
        return " " + normalised.replace("\n", "\n ");
    }

    /**
     * Per-request SSE stream: it owns the sink and, crucially, notices when the
     * client is gone.
     * <p>
     * <strong>Why the send path is the disconnect detector.</strong> The endpoint
     * receives only {@link SseEventSink} and {@link Sse}. A JAX-RS
     * {@code ConnectionCallback} is not an option here: RESTEasy Reactive's
     * {@code AsyncResponseImpl.register} stores connection callbacks in a request
     * property that <em>nothing in the server ever reads</em>, so registering one
     * would be dead code that silently cancels nothing. What IS reliable is
     * {@code SseEventSink.isClosed()} — RESTEasy Reactive implements it as
     * {@code serverResponse().closed()}, which Vert.x flips as soon as the client
     * drops the connection. Every outbound frame therefore re-checks it, which
     * makes a disconnect observable at the very next token/task boundary.
     * <p>
     * On the first such observation before the terminal frame, the in-flight turn
     * is cancelled through {@code IConversationService.cancelConversation}, which
     * sets the cooperative cancel flag on the live conversation memory. Without it,
     * closing the tab at token 5 of 4000 still ran — and billed — the whole
     * completion, and could escalate through every cascade model on the way. A
     * cancelled turn is DISCARDED rather than saved — see
     * {@link RestAgentEngineStreaming#cancelOnClientDisconnect} for the full
     * semantics and the config switch that turns this off.
     * <p>
     * The cancel is issued at most once. Its in-memory part (the turn's cancel
     * flag) is raised by whoever noticed the disconnect, so the turn stops spending
     * at once; its store part runs on the bounded {@code clientGoneExecutor}: a
     * token send runs on the provider's callback thread under the model call's
     * lock, where a store compare-and-set must not run, and a keep-alive tick runs
     * on the thread every stream shares. Neither touches the Vert.x event loop.
     */
    private final class SseStream {
        private final String conversationId;
        private final String safeConversationId;
        private final SseChannel channel;
        /** Guarantees the disconnect cancel is signalled at most once per stream. */
        private final AtomicBoolean cancelSignalled = new AtomicBoolean();

        /**
         * Whether this stream's vanished client cancels the turn it was following: the
         * deployment default until the turn starts, then the agent's
         * {@code streamingClientDisconnect} when it sets one and
         * {@link #agentMayOverride}. Delivered with the turn ({@code onTurnStarted}),
         * so a disconnect never reads a store.
         */
        private volatile boolean cancelOnDisconnect;

        /**
         * Whether the conversation's agent may override {@link #cancelOnDisconnect}
         * ({@code streamingClientDisconnect}); the {@code /stream} turn, not a resume.
         */
        private final boolean agentMayOverride;

        /**
         * The pipeline is done generating — the turn is being stored. A client that
         * leaves from here on no longer cancels it: the answer exists, and discarding
         * it would lose work already paid for.
         */
        private volatile boolean generationFinished;

        /**
         * Somebody asked for the turn to stop ({@code /cancel}, a cancelling
         * disconnect, a GDPR stop). Only then does an interrupted turn end with
         * {@code cancelled}; otherwise it timed out.
         */
        private volatile boolean cancelRequested;

        /**
         * Opens the stream on the shared transport, or refuses it with {@code 503} when
         * the node is at its stream capacity — before the sink is touched.
         */
        private SseStream(String conversationId, String safeConversationId, SseEventSink eventSink, Sse sse, boolean cancelOnDisconnect,
                boolean agentMayOverride) {
            this.cancelOnDisconnect = cancelOnDisconnect;
            this.agentMayOverride = agentMayOverride;
            this.conversationId = conversationId;
            this.safeConversationId = safeConversationId;
            // The backstop (see agentTimeoutSeconds): a turn the watchdog gave up on
            // whose body never returned is ended after the timeout plus one interval of
            // silence. Ticked by the keep-alive, so off with it.
            long backstopSeconds = agentTimeoutSeconds > 0 ? (long) agentTimeoutSeconds + keepAliveIntervalSeconds : 0L;
            this.channel = sseStreams.open(SseStreams.Kind.AGENT, "conversation " + safeConversationId, eventSink, sse,
                    keepAliveIntervalSeconds, backstopSeconds, this::onClientGone, this::sendTurnTimeout);
            this.channel.onClientGoneNow(this::onClientGoneNow);
        }

        /** Applies the agent's {@code streamingClientDisconnect} for this turn. */
        void applyAgentPolicy(String streamingClientDisconnect) {
            if (agentMayOverride) {
                cancelOnDisconnect = resolveCancelOnDisconnect(streamingClientDisconnect, cancelOnDisconnect);
            }
        }

        /** Starts the keep-alive tick for this stream, unless it is turned off. */
        void startKeepAlive() {
            channel.startKeepAlive();
        }

        /** See {@link SseChannel#openResponse()}. */
        void openResponse() {
            channel.openResponse();
        }

        /** See {@link SseChannel#holdUntilOpened()}. */
        void holdUntilOpened() {
            channel.holdUntilOpened();
        }

        /** See {@link SseChannel#tryMarkTerminal()}. */
        boolean tryMarkTerminal() {
            return channel.tryMarkTerminal();
        }

        void send(String eventName, String data) {
            channel.send(eventName, data);
        }

        /**
         * Serialize a typed event payload to JSON via Jackson and send it. Falls back
         * to an empty object on the (unexpected) serialization failure so a single bad
         * payload cannot break the stream.
         */
        void sendJson(String eventName, Object payload) {
            channel.sendJson(eventName, payload);
        }

        void close(SseChannel.CloseReason reason) {
            channel.close(reason);
        }

        /**
         * Frees the slot of a stream that was refused before it wrote anything; the
         * plain HTTP error that follows is written by the framework.
         */
        void releaseIfUnused() {
            // A held stream has put nothing on the wire, whatever its turn produced.
            if (channel.isHeld() || !channel.eventSent()) {
                channel.releaseUnused();
            }
        }

        /**
         * Ends a stream whose turn sent nothing for longer than the agent timeout, with
         * an {@code error} event the client can act on. Called by the transport's
         * backstop, which closes the stream afterwards; nothing is cancelled here.
         * <p>
         * {@code retryable} is {@code false} on purpose: this layer cannot know what
         * became of the turn. Usually the watchdog abandoned it, but a turn that was
         * merely slow to report may still be stored — resending the input could run it
         * twice. The client reads the conversation first.
         */
        private void sendTurnTimeout() {
            LOGGER.warnf("Turn stream of conversation %s carried no event of its turn for longer than "
                    + "systemRuntime.agentTimeoutInSeconds (%d s) plus one keep-alive interval — ending it with a %s error",
                    safeConversationId, agentTimeoutSeconds, TURN_TIMEOUT_CODE);
            channel.send("error", typedError("The turn did not report back within the agent timeout; "
                    + "read the conversation to see whether it was stored before sending it again", TURN_TIMEOUT_CODE, false));
        }

        /**
         * The turn this stream follows, as the service reported it
         * ({@code onTurnBound}); {@code null} until the turn is about to run. The
         * disconnect cancel is bound to it: it never reaches a later turn of the same
         * conversation.
         */
        private volatile Object turn;

        /**
         * The turn {@link #onClientGoneNow} decided to cancel: the queued store part
         * acts on that turn only, and only while it still runs. {@code null}: nothing
         * to do.
         */
        private volatile Object cancelledTurn;

        /**
         * The client is no longer reading this stream (or could not keep up). Decides —
         * once, and never for a stream that already delivered its terminal frame —
         * whether the turn it was waiting on is cancelled, and if so raises the turn's
         * cancel flag at once: a map lookup and a flag, safe on a provider callback or
         * the shared tick thread. The turn stops spending now, even when the store work
         * of the cancel ({@link #onClientGone}) waits behind thousands of others after
         * a proxy restart.
         * <p>
         * Skipped when the effective disconnect policy is {@code finish}, or when the
         * turn already finished generating: the turn then finishes and persists
         * normally. See {@link RestAgentEngineStreaming#cancelOnClientDisconnect} for
         * the trade-off.
         */
        private void onClientGoneNow() {
            if (channel.isTerminal() || !cancelSignalled.compareAndSet(false, true)) {
                return;
            }
            if (generationFinished) {
                LOGGER.infof("SSE client disconnected from conversation %s after its turn finished generating — "
                        + "the turn is stored as usual", safeConversationId);
                return;
            }
            if (!cancelOnDisconnect) {
                LOGGER.infof("SSE client disconnected from conversation %s — letting the turn finish and persist "
                        + "(cancel on client disconnect is disabled for this stream)", safeConversationId);
                return;
            }
            Object followed = turn;
            if (followed == null) {
                // No turn has been bound to this stream yet: there is nothing of its own to
                // cancel, and cancelling "whatever runs in the conversation" could stop an
                // earlier turn this one is queued behind.
                LOGGER.infof("SSE client disconnected from conversation %s before its turn started — nothing to cancel",
                        safeConversationId);
                return;
            }
            LOGGER.infof("SSE client disconnected from conversation %s — cancelling the in-flight turn; "
                    + "its output is discarded and the conversation settles on EXECUTION_INTERRUPTED",
                    safeConversationId);
            cancelledTurn = followed;
            try {
                conversationService.signalLocalTurn(conversationId, followed);
            } catch (RuntimeException e) {
                LOGGER.debugf("Raising the cancel flag of conversation %s failed: %s", safeConversationId, e.getMessage());
            }
        }

        /**
         * The store part of a disconnect cancel (the compare-and-set a cancelled resume
         * leaves to its canceller, the withdrawal of queued continuations). Runs on the
         * transport's bounded disconnect executor, possibly long after the disconnect:
         * it is bound to the turn {@link #onClientGoneNow} decided to cancel, and does
         * nothing once that turn no longer runs, so it can never reach a turn or a
         * pause that started after it.
         */
        private void onClientGone() {
            Object target = cancelledTurn;
            if (target == null) {
                return;
            }
            try {
                conversationService.cancelLocalTurn(conversationId, target, CANCELLED_BY_CLIENT_DISCONNECT);
            } catch (Exception e) {
                LOGGER.warnf("Failed to cancel conversation %s after client disconnect: %s",
                        safeConversationId, e.getMessage());
            }
        }
    }

    /**
     * Payload of {@code tool_call}: the tool and the model's call id, plus - only
     * for a tool the designer gave a {@code toolDisplay} - a label and the values
     * of its allow-listed arguments.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private record ToolCallEvent(String tool, String callId, String displayName, Map<String, String> display) {
    }

    /**
     * Payload of {@code tool_result}: how the call ended (call id, status,
     * duration), {@code ok} for {@code status == "ok"}, and the start of its
     * redacted result (B6) — never the raw result.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private record ToolResultEvent(String tool, String callId, String status, long durationMs, boolean ok, String summary) {
    }

    /** Payload of {@code hitl_resume}. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private record HitlResumeEvent(String pauseId, String verdict) {
    }

    /** Payload of {@code approval_required}. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private record ApprovalRequiredEvent(String pauseId, String pauseType, int callCount) {
    }

    /**
     * Payload of {@code cancelled}: the state the conversation settles on and
     * whether the turn was stored (it is not: a cancelled turn is discarded).
     */
    private record CancelledEvent(String conversationState, boolean persisted) {
    }

    /**
     * The typed error for a resume that was accepted and then dropped. Codes match
     * the ones the say stream uses for the same conditions.
     */
    private String skippedResumeErrorEvent(SimpleConversationMemorySnapshot snapshot) {
        ConversationState state = snapshot != null ? snapshot.getConversationState() : null;
        String code;
        String message;
        if (state == ConversationState.ENDED) {
            code = "conversation_ended";
            message = "Conversation has ended";
        } else if (state == ConversationState.AWAITING_HUMAN) {
            code = "awaiting_approval";
            message = "Conversation is awaiting human approval - your decision was not applied, or only in part "
                    + "(a call that already ran is not run again); decide again";
        } else if (state == ConversationState.IN_PROGRESS) {
            code = "conversation_busy";
            message = "Conversation is processing another turn - your decision was not fully applied; retry shortly";
        } else {
            code = "resume_dropped";
            message = "The conversation changed while your decision was queued - it was not fully applied; reload the conversation";
        }
        return typedError(message, code);
    }

    /** Typed payload for the {@code cascade_step_start} SSE event. */
    private record CascadeStepStartEvent(int stepIndex, String modelType, String modelName, int totalSteps) {
    }

    /** Typed payload for the {@code llm_retry} SSE event. */
    private record LlmRetryEvent(String reason, int attempt) {
    }

    /** Typed payload for the {@code stream_retracted} SSE event. */
    private record StreamRetractedEvent(String reason, String taskId, int chars) {
    }

    /** Typed payload for the {@code guardrail_triggered} SSE event. */
    private record GuardrailTriggeredEvent(String type, String phase, String action, String taskId) {
    }

    /** Typed payload for the {@code attachment_progress} SSE event. */
    private record AttachmentProgressEvent(String fileName, String state, int pagesDone, int pagesTotal) {
    }

    /** Typed payload for the {@code cascade_escalation} SSE event. */
    private record CascadeEscalationEvent(int fromStep, int toStep, double confidence, double threshold, String reason, long durationMs) {
    }

    /**
     * Coerce a non-finite double (NaN/Infinity) to 0.0 so it serializes as valid
     * JSON.
     */
    private static double finite(double v) {
        return Double.isFinite(v) ? v : 0.0;
    }

    /**
     * Escapes a string for embedding in the hand-built JSON of an SSE event.
     *
     * <p>
     * The replace-chain this grew from covered {@code \ " \n \r \t} and left every
     * other control character raw, which is invalid inside a JSON string (RFC 8259
     * §7) and makes the event unparseable for a strict client. The values reaching
     * here are not all ours: a tool name comes from an LLM, an error summary from
     * an exception message, and a conversation id straight off the request path.
     * U+2028 and U+2029 are legal JSON but terminate a line in JavaScript, so they
     * are escaped too rather than shipped to a browser.
     * </p>
     */
    private String escapeJson(String text) {
        if (text == null) {
            return "";
        }
        var sb = new StringBuilder(text.length() + 16);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '"' -> sb.append("\\\"");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default -> {
                    if (c < 0x20 || c == '\u2028' || c == '\u2029') {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }

    private String toJsonArray(Object obj) {
        if (obj instanceof List<?> list) {
            var sb = new StringBuilder("[");
            for (int i = 0; i < list.size(); i++) {
                if (i > 0)
                    sb.append(",");
                sb.append("\"").append(escapeJson(String.valueOf(list.get(i)))).append("\"");
            }
            sb.append("]");
            return sb.toString();
        }
        return "[]";
    }

    /**
     * {@code cancel} → {@code true}, {@code finish} → {@code false}, anything else
     * (unset included) → {@code deploymentDefault}.
     */
    static boolean resolveCancelOnDisconnect(String setting, boolean deploymentDefault) {
        if (setting == null || setting.isBlank()) {
            return deploymentDefault;
        }
        String value = setting.trim();
        if (AgentConfiguration.STREAMING_DISCONNECT_CANCEL.equalsIgnoreCase(value)) {
            return true;
        }
        if (AgentConfiguration.STREAMING_DISCONNECT_FINISH.equalsIgnoreCase(value)) {
            return false;
        }
        LOGGER.warnf("Unknown streamingClientDisconnect '%s' (expected cancel or finish); using the deployment default", sanitize(value));
        return deploymentDefault;
    }

    /** The {@code code} of the opaque internal-error event. */
    static final String INTERNAL_ERROR_CODE = "internal_error";

    /**
     * A turn refused before it ran because the node is draining for shutdown or its
     * turn capacity is spent — the REST twin's {@code 503 capacity_exceeded}.
     * Retryable: nothing ran, and another node (or this one a moment later) can
     * take it.
     */
    static final String CAPACITY_EXCEEDED_CODE = "capacity_exceeded";

    /**
     * Error codes a client may simply retry after a moment: the condition is
     * temporary (a deployment finishing, a store failing over, a busy
     * conversation). Every other code needs a change first — a decision, a new
     * conversation, less input — or is final. {@code turn_timeout} is not listed:
     * whether it may be retried depends on what the server knows about the turn, so
     * each sender states it ({@link #typedError(String, String, boolean)}).
     */
    static final Set<String> RETRYABLE_ERROR_CODES = Set.of("agent_not_ready", "quota_accounting_unavailable", "restriction_status_unavailable",
            "conversation_busy", CAPACITY_EXCEEDED_CODE);

    /**
     * An {@code error} event body: {@code message}, a stable {@code code} and
     * whether retrying the same request is sensible ({@code retryable}).
     */
    String typedError(String message, String code) {
        return typedError(message, code, RETRYABLE_ERROR_CODES.contains(code));
    }

    /**
     * {@link #typedError(String, String)} with {@code retryable} decided by the
     * sender.
     */
    String typedError(String message, String code, boolean retryable) {
        return String.format("{\"message\":\"%s\",\"code\":\"%s\",\"retryable\":%s}", escapeJson(message), code, retryable);
    }

    /** How a turn stream ended, for {@code eddi.streaming.closed{reason}}. */
    static SseChannel.CloseReason closeReasonOf(ConversationState state) {
        if (state == ConversationState.ERROR) {
            return SseChannel.CloseReason.FAILED;
        }
        if (state == ConversationState.EXECUTION_INTERRUPTED) {
            return SseChannel.CloseReason.CANCELLED;
        }
        return SseChannel.CloseReason.COMPLETED;
    }

    /**
     * The turn's {@code finishReason} ({@code length}, {@code content_filter},
     * {@code empty}) from its output, or {@code null} for a plain complete answer
     * ({@code empty} only when the whole turn shows nothing — see
     * {@link TurnFinishReason}).
     */
    static String finishReasonOf(List<ConversationOutput> outputs) {
        if (outputs == null || outputs.isEmpty()) {
            return null;
        }
        return TurnFinishReason.of(outputs.get(outputs.size() - 1));
    }

    private String toJson(SimpleConversationMemorySnapshot snapshot) {
        // Simplified JSON for the done event — the full snapshot is available
        // via the standard GET endpoint. We include the essential fields.
        try {
            var sb = new StringBuilder("{");
            sb.append("\"conversationState\":\"").append(snapshot.getConversationState()).append("\"");
            // The pause's IDENTITY, not just its existence. A turn may pause up
            // to maxPausesPerTurn times, and hitlPausedAt is the only field
            // that distinguishes one pause from the next — clients compare it
            // to decide whether a decision has been acted on and to key their
            // approval-detail caches. Omitting it here (while the REST snapshot
            // carried it) left streamed pauses identityless: the Manager's
            // settle-poll then read every re-pause as the pause it had already
            // decided and spun to its timeout with the Approve button dead.
            // Instant.toString() is ISO_INSTANT — the same formatter Jackson's
            // JavaTimeModule uses for the REST snapshot, so the two channels
            // stay byte-identical and string comparison across them is sound.
            if (snapshot.getHitlPausedAt() != null) {
                sb.append(",\"hitlPausedAt\":\"").append(snapshot.getHitlPausedAt()).append("\"");
            }
            // A cancelled turn's outputs were never stored: sending them presented a
            // discarded answer as the turn's result.
            boolean discarded = snapshot.getConversationState() == ConversationState.EXECUTION_INTERRUPTED;
            if (snapshot.getConversationOutputs() != null && !discarded) {
                sb.append(",\"conversationOutputs\":")
                        .append(MAPPER.writeValueAsString(snapshot.getConversationOutputs()));
                String finishReason = finishReasonOf(snapshot.getConversationOutputs());
                if (finishReason != null) {
                    sb.append(",\"finishReason\":").append(MAPPER.writeValueAsString(finishReason));
                }
            }
            if (snapshot.getError() != null) {
                sb.append(",\"error\":").append(MAPPER.writeValueAsString(snapshot.getError()));
            }
            sb.append("}");
            return sb.toString();
        } catch (Exception e) {
            LOGGER.warnf("Failed to serialize snapshot: %s", e.getMessage());
            return "{\"conversationState\":\"" + snapshot.getConversationState() + "\"}";
        }
    }
}
