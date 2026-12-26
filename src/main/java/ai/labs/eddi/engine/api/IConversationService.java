/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.api;

import ai.labs.eddi.datastore.IResourceStore.ResourceNotFoundException;
import ai.labs.eddi.datastore.IResourceStore.ResourceStoreException;
import ai.labs.eddi.engine.memory.ConversationMemoryTail;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.lifecycle.TaskId;
import ai.labs.eddi.engine.lifecycle.ToolDisplay;
import ai.labs.eddi.engine.lifecycle.model.ControlSignal;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.memory.RestrictedTaskErrors;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.model.PendingApprovalSummary;

import java.util.concurrent.CompletableFuture;
import java.util.Set;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Core conversation lifecycle service — extracted from RestAgentEngine. All
 * conversation operations are available here without JAX-RS dependencies.
 *
 * @author ginccc
 */
public interface IConversationService {

    record ConversationResult(String conversationId, URI conversationUri) {
    }

    /**
     * Start a new conversation with the latest ready Agent version.
     * <p>
     * {@code userId} is taken as given, but how much it is worth is decided here
     * and recorded with the conversation for the rest of its life: it counts as
     * verified only when an authenticated caller's own principal name is what was
     * passed. A caller that names some other user — the {@code /v1} adapter
     * believing {@code X-OpenWebUI-User-Id}, a webhook relaying a third-party id —
     * has asserted that user, not proved them, and the conversation is marked
     * accordingly. Per-user SaaS credentials are released against that mark, so a
     * caller cannot mint a conversation as somebody else and spend their tokens. A
     * conversation started from inside a running pipeline turn inherits the parent
     * conversation's mark instead, since a pipeline thread has no caller to judge
     * by.
     *
     * @throws AgentNotReadyException
     *             if no version of the Agent is deployed
     * @throws ResourceStoreException
     *             on persistence failures
     * @throws ResourceNotFoundException
     *             if referenced resources are not found
     */
    ConversationResult startConversation(Environment environment, String agentId, String userId, Map<String, Context> context)
            throws AgentNotReadyException, ResourceStoreException, ResourceNotFoundException;

    /**
     * {@link #startConversation(Environment, String, String, Map)} for the start of
     * a schedule fire, with whether the schedule is an administrator's booking
     * ({@code startedByAdminSchedule}): a continuation the
     * {@code CONVERSATION_START} turn arms is then booked as the administrator's,
     * as the scheduled message's own continuation is. A parameter, not a context
     * entry: the context comes from callers and must not be able to claim it.
     */
    default ConversationResult startConversation(Environment environment, String agentId, String userId, Map<String, Context> context,
                                                 boolean startedByAdminSchedule)
            throws AgentNotReadyException, ResourceStoreException, ResourceNotFoundException {
        return startConversation(environment, agentId, userId, context);
    }

    /**
     * End a conversation by setting its state to ENDED. Delegates to
     * {@link #endConversation(String, String)} with a {@code system:end} actor —
     * use the two-arg overload from an authenticated context so a pause-terminating
     * end is attributable in the audit trail.
     */
    void endConversation(String conversationId);

    /**
     * Marks the conversation as one an A2A peer reached, ahead of the peer's turn:
     * A2A stores a message's files before it runs, and a marked conversation's
     * files never reach a document library. Never cleared.
     */
    void markA2aPeer(String conversationId);

    /**
     * Whether the stored conversation carries that mark — for a running turn, whose
     * memory may have been loaded before it was set.
     */
    boolean isA2aPeer(String conversationId);

    /**
     * Reset the state of a stuck conversation (ERROR, EXECUTION_INTERRUPTED or
     * AWAITING_HUMAN) to READY — only while it is still in {@code expectedState},
     * as one compare-and-set, and the cache follows the store. Admin-only
     * operation.
     * <p>
     * The caller reads the state to decide whether a reset is allowed; without the
     * compare-and-set a turn that started, or an end that landed, between that read
     * and the write was overwritten with READY.
     *
     * @return {@code false} when the conversation had left {@code expectedState} —
     *         nothing was changed
     */
    /**
     * Ends the conversation if it is in one of {@code endableStates} — decided and
     * written as a task of the conversation's own turn queue, so it runs between
     * turns. On one node that is after every turn already queued and before any
     * turn queued later, which then finds it {@code ENDED}. In cluster mode it runs
     * under the conversation's lease with its write fenced like a turn's; the order
     * against turns queued on other nodes is the order in which the nodes obtain
     * the lease, but no turn runs while the end holds it. A turn can therefore
     * neither run under the end nor be cut off by it, and there is no provisional
     * end to take back (taking one back could revert an explicit end that landed in
     * between).
     *
     * @return completes with whether this call ended the conversation;
     *         {@code false} when it was not in an endable state when its turn came,
     *         could not be queued, or the write failed. Never completes
     *         exceptionally.
     */
    default CompletableFuture<Boolean> endInTurnOrder(String conversationId, Set<ConversationState> endableStates) {
        return CompletableFuture.completedFuture(false);
    }

    boolean resetConversationState(String conversationId, ConversationState expectedState, ConversationState targetState)
            throws ResourceStoreException;

    /**
     * End a conversation with actor attribution. When the conversation was
     * {@code AWAITING_HUMAN}, ending it terminally resolves the pending approval:
     * the timeout schedule is disarmed, the bookmark cleared, an
     * {@code hitl.approval} cancellation is audited with {@code endedBy}, and a
     * {@link ai.labs.eddi.engine.events.HitlResumeCompletedEvent} (null verdict,
     * terminal snapshot) is fired for channel observers — so every
     * pause-terminating path is attributed and rendered. {@code endedBy} is a
     * principal name or a {@code system:*} identifier for automated ends.
     */
    void endConversation(String conversationId, String endedBy);

    /**
     * {@link #endConversation(String, String)}, and also record why the
     * conversation ended so clients can tell the user — see
     * {@link ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot#getEndReason()}.
     * A {@code null} reason records nothing. The reason is written after the state,
     * best-effort: failing to record it never un-ends the conversation.
     */
    void endConversation(String conversationId, String endedBy, String endReason);

    /**
     * {@link #endConversation(String, String, String)}, unless the conversation is
     * {@code AWAITING_HUMAN} at the moment its state is written: the write is a
     * compare-and-set from the state just read, so a conversation that pauses for a
     * human between that read and the write is left paused, its approval intact. It
     * also refuses while the conversation still carries its pause bookmark (a
     * resume of the approval running, or one that crashed), for the same reason.
     * For callers that must not end a pending approval as a side effect (deleting
     * an agent). A turn running when the end wins finds its pause commit refused,
     * as for any end.
     *
     * @return {@code true} when this call ended the conversation; {@code false}
     *         when it was left alone: awaiting a human (or a resume of that),
     *         already ended, or unknown
     * @throws IllegalStateException
     *             when the state kept changing under the compare-and-set
     */
    boolean endConversationUnlessAwaitingHuman(String conversationId, String endedBy, String endReason);

    /**
     * End reason for a conversation ended because the agent version it ran on was
     * taken out of service by an undeploy, with no compatible version to continue
     * on. Clients that start a fresh conversation for the user on an ended one can
     * say "this assistant was updated" rather than nothing.
     */
    String END_REASON_AGENT_VERSION_RETIRED = "agent-version-retired";

    /**
     * End reason for a conversation ended because nobody interacted with it for
     * longer than the configured idle limit — by the scheduled idle sweep or by the
     * admin bulk end of inactive conversations.
     */
    String END_REASON_IDLE = "idle";

    /**
     * End reason for a conversation ended because its agent was deleted with
     * {@code endAllActiveConversations=true}. Unlike a retired version, there is no
     * newer version of the assistant to start over with.
     */
    String END_REASON_AGENT_DELETED = "agent-deleted";

    /**
     * Read conversation log in text or structured format.
     *
     * @throws ResourceStoreException
     *             on persistence failures
     * @throws ResourceNotFoundException
     *             if the conversation is not found
     */
    ConversationLogResult readConversationLog(String conversationId, String outputType, Integer logSize)
            throws ResourceStoreException, ResourceNotFoundException;

    record ConversationLogResult(Object content, String mediaType) {
    }

    /**
     * Process a user input (say) or rerun the last step. Results are delivered via
     * the responseHandler callback.
     * <p>
     * <b>Handler contract:</b> exactly one handler method is invoked on every
     * accepted call — {@code onComplete} when the turn executed (the snapshot may
     * carry state {@code AWAITING_HUMAN} if THIS turn paused the conversation), or
     * {@code onSkipped} when the turn was dropped without consuming the input
     * (conversation paused or busy at execution time) or {@code onCallerGone} when
     * the caller's own deadline had passed while the turn was still queued. Calls
     * rejected up-front throw instead and never invoke the handler.
     *
     * @throws AgentMismatchException
     *             if agentId doesn't match the conversation's agent
     * @throws ConversationEndedException
     *             if the conversation has already ended
     * @throws ConversationAwaitingApprovalException
     *             if the conversation is awaiting a human decision — the input is
     *             NOT consumed; a reviewer must resolve the pause via
     *             {@link #resumeConversation} (or cancel) first
     * @throws ResourceNotFoundException
     *             if the conversation is not found
     */
    void say(Environment environment, String agentId, String conversationId, Boolean returnDetailed, Boolean returnCurrentStepOnly,
             List<String> returningFields, InputData inputData, boolean rerunOnly, ConversationResponseHandler responseHandler)
            throws Exception;

    @FunctionalInterface
    interface ConversationResponseHandler {
        void onComplete(SimpleConversationMemorySnapshot snapshot);

        /**
         * The turn was dropped WITHOUT consuming the input — the conversation was
         * paused ({@code AWAITING_HUMAN}) or busy ({@code IN_PROGRESS}) by the time the
         * queued turn executed. The snapshot reflects the persisted state; the user's
         * message was not processed. Defaults to {@link #onComplete} so callback
         * consumers that only inspect the snapshot state keep working.
         */
        default void onSkipped(SimpleConversationMemorySnapshot snapshot) {
            onComplete(snapshot);
        }

        /**
         * The turn was dropped WITHOUT consuming the input because its caller had
         * already stopped waiting for it: it was still queued when the time stamped as
         * {@code InputData.callerGivesUpAtEpochMs} passed. The caller has normally been
         * answered by its own timeout by then. Defaults to {@link #onSkipped}.
         */
        default void onCallerGone(SimpleConversationMemorySnapshot snapshot) {
            onSkipped(snapshot);
        }

        /**
         * The finished turn had been asked to stop ({@code /cancel}, an end, a GDPR
         * stop); called before {@link #onComplete}. Default no-op.
         *
         * @since 6.7.0
         */
        default void onCancelRequested() {
        }
    }

    /**
     * Optional capability of a {@link ConversationResponseHandler}: observe the
     * tool names this (non-streaming) turn's tool loop is about to run - name only,
     * never arguments. It does NOT make the turn streamed: no event sink is
     * installed, so tokens and the LLM execution path are unchanged. May be called
     * from the coordinator thread, possibly after the caller has stopped waiting.
     * <p>
     * A separate interface, not a method on the handler, so the engine's only
     * contact with a plain handler stays its completion callbacks.
     */
    interface ToolCallObserving {
        Consumer<String> toolCallObserver();
    }

    /**
     * Optional capability of a {@link ConversationResponseHandler}: this turn is
     * one a running group discussion takes for a member. Only the group engine
     * hands in such a handler, so the turn's memory
     * ({@code IConversationMemory#getDiscussionTurnOf()}) can tell it from a turn
     * somebody else starts in the same conversation: a message, a rerun, a resume.
     *
     * @since 6.8.0
     */
    interface DiscussionTurn {
        /** The discussion's id. */
        String discussionTurnOf();

        /**
         * Whether the discussion was a standing team's scheduled run when the engine
         * started the turn. A turn can outlive its run, so this is not asked again.
         */
        boolean cadenceTurn();
    }

    /**
     * Whether {@code handler}'s turn is taken for a standing team's scheduled run.
     */
    static boolean isCadenceTurn(ConversationResponseHandler handler) {
        return handler instanceof DiscussionTurn turn && turn.cadenceTurn();
    }

    /**
     * The discussion {@code handler}'s turn is taken for, or {@code null}.
     */
    static String discussionTurnOf(ConversationResponseHandler handler) {
        return handler instanceof DiscussionTurn turn ? turn.discussionTurnOf() : null;
    }

    /** A handler of a member's turn in the discussion {@code discussionId}. */
    abstract class DiscussionTurnHandler implements ConversationResponseHandler, DiscussionTurn {
        private final String discussionId;
        private final boolean cadenceTurn;

        protected DiscussionTurnHandler(String discussionId, boolean cadenceTurn) {
            this.discussionId = discussionId;
            this.cadenceTurn = cadenceTurn;
        }

        @Override
        public final boolean cadenceTurn() {
            return cadenceTurn;
        }

        @Override
        public final String discussionTurnOf() {
            return discussionId;
        }
    }

    /** The handler {@code delegate} with a tool-call observer attached. */
    static ConversationResponseHandler observing(Consumer<String> observer, ConversationResponseHandler delegate) {
        return new ObservingHandler(observer, delegate);
    }

    /** See {@link #observing}. */
    final class ObservingHandler implements ConversationResponseHandler, ToolCallObserving, DiscussionTurn {
        private final Consumer<String> observer;
        private final ConversationResponseHandler delegate;

        private ObservingHandler(Consumer<String> observer, ConversationResponseHandler delegate) {
            this.observer = observer;
            this.delegate = delegate;
        }

        @Override
        public void onComplete(SimpleConversationMemorySnapshot snapshot) {
            delegate.onComplete(snapshot);
        }

        @Override
        public void onSkipped(SimpleConversationMemorySnapshot snapshot) {
            delegate.onSkipped(snapshot);
        }

        @Override
        public Consumer<String> toolCallObserver() {
            return observer;
        }

        @Override
        public String discussionTurnOf() {
            return IConversationService.discussionTurnOf(delegate);
        }

        @Override
        public boolean cadenceTurn() {
            return IConversationService.isCadenceTurn(delegate);
        }
    }

    /**
     * Callback for streaming conversation responses via SSE.
     */
    interface StreamingResponseHandler {
        void onTaskStart(TaskId taskId, String taskType, int index);

        void onTaskComplete(TaskId taskId, String taskType, long durationMs, Map<String, Object> summary);

        void onToken(String token);

        /**
         * Called when a multi-model cascade step starts. Default no-op so handlers that
         * do not care about cascade events are unaffected.
         */
        default void onCascadeStepStart(int stepIndex, String modelType, String modelName, int totalSteps) {
        }

        /**
         * Called when a cascade step is evaluated and escalation is triggered. Default
         * no-op.
         */
        default void onCascadeEscalation(int fromStep, int toStep, double confidence, double threshold, String reason, long durationMs) {
        }

        /**
         * Called when the LLM task re-asks the same model after an unusable reply.
         * Default no-op.
         */
        default void onLlmRetry(String reason, int attempt) {
        }

        /**
         * Whether this handler's client can take back streamed text — see
         * ConversationEventSink#canRetractStreamedText. Default {@code false}.
         */
        default boolean canRetractStreamedText() {
            return false;
        }

        /**
         * The streamed text of an LLM task's answer is withdrawn — see
         * ConversationEventSink#onStreamRetracted. Default no-op.
         */
        default void onStreamRetracted(String reason, String taskId, int chars) {
        }

        /**
         * Called when an LLM task's input or output guardrail fired. Default no-op.
         */
        default void onGuardrailTriggered(String type, String phase, String action, String taskId) {
        }

        /**
         * Where the reading of a large document stands; see
         * {@code ConversationEventSink#onAttachmentProgress}. Default no-op.
         */
        default void onAttachmentProgress(String fileName, String state, int pagesDone, int pagesTotal) {
        }

        /**
         * The turn's agent is resolved; see
         * {@code ConversationEventSink#onTurnStarted}. Default no-op.
         */
        default void onTurnStarted(String streamingClientDisconnect) {
        }

        /**
         * The turn this stream follows is about to run: {@code turn} is an opaque
         * handle of it, for {@link IConversationService#signalLocalTurn} and
         * {@link IConversationService#cancelLocalTurn}. Reported again, with a new
         * handle, when a queued turn is rebuilt over a newer document; the latest one
         * counts. Default no-op.
         */
        default void onTurnBound(Object turn) {
        }

        /** The turn was asked to cancel. Default no-op. */
        default void onCancelRequested() {
        }

        /** Every workflow of the turn has run; its write follows. Default no-op. */
        default void onGenerationFinished() {
        }

        void onComplete(SimpleConversationMemorySnapshot snapshot);

        void onError(Throwable error);

        default void onTaskFailed(TaskId taskId, String taskType, long durationMs,
                                  String errorType, String errorSummary) {
        }

        /** See ConversationEventSink#onTaskFailed with a restricted summary. */
        default void onTaskFailed(TaskId taskId, String taskType, long durationMs,
                                  String errorType, String errorSummary, RestrictedTaskErrors.Failure restricted) {
            onTaskFailed(taskId, taskType, durationMs, errorType, errorSummary);
        }

        /** One tool call is about to execute — see ConversationEventSink#onToolCall. */
        default void onToolCall(String toolName) {
        }

        /**
         * As {@link #onToolCall(String)}, with the call id and the designer's optional
         * display. Defaults to the name-only form.
         */
        default void onToolCall(String toolName, String callId, ToolDisplay display) {
            onToolCall(toolName);
        }

        /** One tool call finished — see ConversationEventSink#onToolResult. */
        default void onToolResult(String toolName, String callId, String status, long durationMs) {
        }

        /**
         * As the status-only form, with the redacted summary — see
         * ConversationEventSink#onToolResult(String, String, String, long, String).
         */
        default void onToolResult(String toolName, String callId, String status, long durationMs, String summary) {
            onToolResult(toolName, callId, status, durationMs);
        }

        /**
         * A resume stream only: the human decision was committed (the conversation left
         * AWAITING_HUMAN) and the continued turn is about to run. Sent once, before any
         * other event of the resumed turn.
         *
         * @param pauseId
         *            the id of the pause the decision settled
         * @param verdict
         *            the decision's top-level verdict
         */
        default void onResumeAccepted(String pauseId, HitlDecision.HitlVerdict verdict) {
        }

        /**
         * The turn was dropped without consuming the input (see
         * {@link ConversationResponseHandler#onSkipped}). Defaults to
         * {@link #onComplete} so the stream always terminates.
         */
        default void onSkipped(SimpleConversationMemorySnapshot snapshot) {
            onComplete(snapshot);
        }
    }

    // --- Conversation-only overloads (resolve agentId + env from stored
    // conversation) ---
    //
    // The environment-qualified twins of these (readConversation,
    // getConversationState, undo/redo and their availability checks) had no caller
    // outside ConversationService and are no longer part of the contract. say() and
    // sayStreaming() keep their qualified forms: schedules and A2A address an
    // agent,
    // not a stored record.

    /**
     * Read a conversation memory snapshot — resolves agentId + environment from the
     * stored record.
     */
    SimpleConversationMemorySnapshot readConversation(String conversationId, Boolean returnDetailed, Boolean returnCurrentStepOnly,
                                                      List<String> returningFields)
            throws ResourceStoreException, ResourceNotFoundException;

    /**
     * Get the conversation state — no environment needed.
     */
    ConversationState getConversationState(String conversationId);

    /**
     * The conversation state as the store holds it now, bypassing this node's state
     * cache — which can be stale in a cluster (another node ended or deleted the
     * conversation). For the answers that must agree with the store: the
     * {@code 404} of an end on a deleted conversation, the {@code 410} of an
     * undo/redo refused because it is ended. Throws
     * {@link ConversationNotFoundException} when there is no such conversation.
     */
    default ConversationState getStoredConversationState(String conversationId) {
        return getConversationState(conversationId);
    }

    /**
     * Refuses a turn up front when this node is already at its effective turn
     * limit, before anything is read for it. Throws a
     * {@code RejectedExecutionException} (answered 503 {@code capacity_exceeded}
     * with {@code Retry-After}). Not atomic: the turn is still admitted against the
     * limit when it starts — this only spares a turn that is going to be refused
     * the database reads of loading its conversation. A no-op by default.
     */
    default void refuseIfAtCapacity(String conversationId) {
    }

    /**
     * Process user input — resolves agentId + environment from the stored record.
     */
    void say(String conversationId, Boolean returnDetailed, Boolean returnCurrentStepOnly, List<String> returningFields, InputData inputData,
             boolean rerunOnly, ConversationResponseHandler responseHandler)
            throws Exception;

    /**
     * Process user input with SSE streaming — resolves agentId + environment from
     * the stored record.
     */
    void sayStreaming(String conversationId, Boolean returnDetailed, Boolean returnCurrentStepOnly, List<String> returningFields, InputData inputData,
                      StreamingResponseHandler streamingHandler)
            throws Exception;

    /**
     * Process user input with SSE streaming for a known agent — the streaming twin
     * of the qualified {@code say}. For callers that address an agent rather than a
     * stored conversation record (A2A {@code message/stream}); the conversation-id
     * overload above applies the caller-facing checks instead.
     */
    void sayStreaming(Environment environment, String agentId, String conversationId, Boolean returnDetailed, Boolean returnCurrentStepOnly,
                      List<String> returningFields, InputData inputData, StreamingResponseHandler streamingHandler)
            throws Exception;

    Boolean isUndoAvailable(String conversationId) throws ResourceStoreException, ResourceNotFoundException;

    boolean undo(String conversationId) throws ResourceStoreException, ResourceNotFoundException;

    Boolean isRedoAvailable(String conversationId) throws ResourceStoreException, ResourceNotFoundException;

    boolean redo(String conversationId) throws ResourceStoreException, ResourceNotFoundException;

    // --- HITL lifecycle ---

    /**
     * Outcome of a cancel request — lets the REST layer report honestly instead of
     * returning 200 unconditionally.
     */
    enum CancelOutcome {
        /** A paused/running conversation was cancelled (or signalled to stop). */
        CANCELLED,
        /**
         * Conversation exists but is neither paused nor executing (READY/ENDED/...).
         */
        NOTHING_TO_CANCEL,
        /** No conversation with that id exists. */
        NOT_FOUND
    }

    /**
     * Cancel a conversation with the given control signal. Cancels a paused
     * (AWAITING_HUMAN) conversation, or signals a turn executing on this pod to
     * stop at the next task boundary.
     *
     * @param conversationId
     *            the conversation to cancel
     * @param mode
     *            the cancellation mode (CANCEL_GRACEFUL or CANCEL_IMMEDIATE —
     *            IMMEDIATE currently degrades to graceful on this surface)
     * @return what actually happened — see {@link CancelOutcome}
     * @throws ResourceStoreException
     *             on persistence failures
     */
    default CancelOutcome cancelConversation(String conversationId,
                                             ControlSignal mode)
            throws ResourceStoreException {
        return cancelConversation(conversationId, mode, null);
    }

    /**
     * Cancel with actor attribution: {@code cancelledBy} identifies who terminated
     * the pending approval (a principal name, or a {@code system:*} identifier for
     * automated cancellations) and is recorded in the audit trail. {@code null} is
     * recorded as {@code unknown}.
     */
    CancelOutcome cancelConversation(String conversationId,
                                     ControlSignal mode,
                                     String cancelledBy)
            throws ResourceStoreException;

    /**
     * Raises the cancel flag of the turn of {@code conversationId} running on THIS
     * node, if any — a map lookup and a flag, no store access. For a caller that
     * must stop the turn's spending at once and does the store work of
     * {@link #cancelConversation} afterwards.
     *
     * @return true when a running turn was signalled
     * @since 6.7.0
     */
    default boolean signalLocalInFlight(String conversationId) {
        return false;
    }

    /**
     * {@link #signalLocalInFlight(String)} bound to one turn: raises the cancel
     * flag only while {@code turn} (the handle a streamed turn reports through
     * {@link StreamingResponseHandler#onTurnBound}) is the turn of
     * {@code conversationId} running on this node. A later turn of the same
     * conversation is never touched.
     *
     * @return true when that turn was signalled
     * @since 6.7.0
     */
    default boolean signalLocalTurn(String conversationId, Object turn) {
        return false;
    }

    /**
     * The store part of a cancel decided for one turn ({@code turn}, as for
     * {@link #signalLocalTurn}) and applied later: a no-op
     * ({@link CancelOutcome#NOTHING_TO_CANCEL}) unless that turn still runs on this
     * node. It never cancels a pending approval and never asks another node, so a
     * cancel that waited in a queue cannot reach a turn or a pause that started
     * after the one it was decided for.
     *
     * @since 6.7.0
     */
    default CancelOutcome cancelLocalTurn(String conversationId, Object turn, String cancelledBy) throws ResourceStoreException {
        return CancelOutcome.NOTHING_TO_CANCEL;
    }

    /**
     * Signals the turn running on this node in {@code conversationId} to stop at
     * its next task boundary, but only if that turn carries the input context
     * {@code contextKey = contextValue}. Nothing else is touched: no state change,
     * no pause is cancelled, no continuation is disarmed, no approval audit entry
     * is written, and a turn that does not carry the context (another caller's,
     * queued or running) is left alone. For a caller that must stop only the turn
     * it dispatched. Neither is a turn whose pipeline already ended in a pause
     * ({@code AWAITING_HUMAN}): it has no work left to stop, and the signal would
     * only withdraw the approval it is committing.
     *
     * @return whether a matching turn was signalled
     */
    default boolean cancelInFlightTurn(String conversationId, String contextKey, String contextValue) {
        return false;
    }

    /**
     * Whether a turn of {@code conversationId} may be running right now: one was
     * admitted on this node and has not finished (queued, starting or running), or
     * — in cluster mode — some node holds the conversation's lease. A plain
     * {@code say} never persists {@code IN_PROGRESS}, so the stored state cannot
     * answer this. A lease store that cannot be read counts as a live turn: the
     * caller is deciding whether it is safe to act, and must not read an outage as
     * "nothing is running".
     */
    boolean mayHaveLiveTurn(String conversationId);

    /**
     * Cancels the conversation only if it is awaiting a human decision — one
     * compare-and-set from {@code AWAITING_HUMAN}; an executing turn is neither
     * signalled nor interrupted. This is the cancel an {@code eddi-approver} who is
     * neither the owner nor an admin is entitled to, and the state check and the
     * cancel are the same atomic operation, so a resume that lands in between
     * cannot turn the approver's decision into a stop of another user's running
     * turn.
     *
     * @return {@link CancelOutcome#CANCELLED} when the pause was cancelled,
     *         {@link CancelOutcome#NOTHING_TO_CANCEL} when the conversation is in
     *         any other state, {@link CancelOutcome#NOT_FOUND} when it does not
     *         exist
     */
    CancelOutcome cancelPausedConversation(String conversationId, String cancelledBy) throws ResourceStoreException;

    /**
     * {@link #cancelPausedConversation(String, String)} bound to one pause: applies
     * only while the conversation is still paused on the pause identified by
     * {@code pauseId} (as {@code HitlDecision#pauseIdOf} renders it). For cancels
     * decided for a specific pause and applied later — an ABORT timeout, the
     * pending-approval retention sweep — so a late one can neither stop a resumed
     * turn nor abort a newer pause. {@code null} binds to no pause.
     *
     * @return {@link CancelOutcome#NOTHING_TO_CANCEL} also when the conversation is
     *         paused on a different pause
     */
    CancelOutcome cancelPausedConversation(String conversationId, String cancelledBy, String pauseId) throws ResourceStoreException;

    /**
     * Resume a paused (HITL) conversation with the given human decision.
     *
     * @param conversationId
     *            the conversation to resume
     * @param decision
     *            the human approval/rejection decision
     * @param responseHandler
     *            optional callback — may be null for fire-and-forget
     * @throws IllegalArgumentException
     *             {@code decision} is null, carries no top-level {@code verdict},
     *             or its {@code toolDecisions} fail validation — maps to HTTP 400;
     *             checked before the AWAITING_HUMAN-&gt;IN_PROGRESS CAS, so the
     *             pause is never consumed by a malformed request. Every current
     *             caller (REST, Slack, MCP, timeout auto-resolution) already
     *             guarantees a non-null verdict before calling this method; this is
     *             the one place that guarantee is enforced rather than assumed, so
     *             a future caller that forgets fails loudly here instead of
     *             silently reaching the tool-execution gate with nothing to check.
     * @throws IllegalStateException
     *             wrong-state conflict (not AWAITING_HUMAN, or agent not deployed)
     *             — maps to HTTP 409; the pause is preserved/restored. A
     *             {@link PauseMismatchException} when {@code decision.pauseId}
     *             names a pause other than the current one
     * @throws ResourceStoreException
     *             on infrastructure failures (store errors, coordinator saturation)
     *             — maps to HTTP 500; the pause is restored
     * @throws ResourceNotFoundException
     *             if the conversation is not found
     */
    void resumeConversation(String conversationId,
                            HitlDecision decision,
                            ConversationResponseHandler responseHandler)
            throws ResourceStoreException, ResourceNotFoundException;

    /**
     * Whether a paused turn of a member's conversation must not be resumed for the
     * discussion it belongs to: other people take part in it by now, and the
     * conversation holds a turn, the paused one included, that ran for the starter
     * alone. The question {@code say} answers for a new turn
     * ({@code InputData#getHistoryAudience}), asked by the group before it resumes
     * one. {@code true} when it cannot be told.
     */
    boolean memberHistoryIsNotFor(String conversationId, String groupConversationId);

    /**
     * Writes the long-term memories a conversation still owes its user, for one
     * that runs no further turn: a turn that paused or whose write failed leaves
     * them to the next one. Under the rules of that make-up write; a conversation
     * that owes nothing, or whose turn is running, is left alone. Never throws:
     * what could not be written is logged and stays owed.
     */
    void storeOwedMemories(String conversationId);

    /**
     * As
     * {@link #resumeConversation(String, HitlDecision, ConversationResponseHandler)},
     * with the snapshot flags {@code say} takes, applied to the snapshot handed to
     * {@code responseHandler}. The three-argument form is this with
     * {@code (false, true, [])}.
     */
    void resumeConversation(String conversationId,
                            HitlDecision decision,
                            ConversationResponseHandler responseHandler,
                            Boolean returnDetailed,
                            Boolean returnCurrentStepOnly,
                            List<String> returningFields)
            throws ResourceStoreException, ResourceNotFoundException;

    /**
     * As
     * {@link #resumeConversation(String, HitlDecision, ConversationResponseHandler, Boolean, Boolean, List)}
     * for a client that watches the resumed turn live: the turn's task, tool and
     * token events go to {@code handler}, followed by exactly one terminal call.
     * <p>
     * Every refusal the plain resume reports (the {@code @throws} list of that
     * method) is thrown HERE, before {@code handler} has been called, so a REST
     * layer can still answer with a plain HTTP error. Once this method returns
     * normally the decision is committed and the handler is the only channel:
     * {@link StreamingResponseHandler#onResumeAccepted} first, then the turn's
     * events, then {@code onComplete} (settled, or paused again - only after the
     * new pause is persisted), {@code onSkipped} (the resume was dropped after it
     * was accepted) or {@code onError} (it failed, or the cluster lease was lost).
     */
    void resumeConversationStreaming(String conversationId,
                                     HitlDecision decision,
                                     StreamingResponseHandler handler,
                                     Boolean returnDetailed,
                                     Boolean returnCurrentStepOnly,
                                     List<String> returningFields)
            throws ResourceStoreException, ResourceNotFoundException;

    /**
     * Dry run of a HITL decision: the checks {@code resumeConversation} runs before
     * it consumes the pause (pause id, tool decisions, edited answer, reason
     * codes), without consuming anything. For surfaces that must answer
     * synchronously (Slack's {@code view_submission}).
     *
     * @throws IllegalArgumentException
     *             on an invalid decision
     * @throws PauseMismatchException
     *             when the decision names a pause that is no longer current
     * @throws IllegalStateException
     *             when the conversation is not awaiting a decision
     * @since 6.7.0
     */
    default void validateHitlDecision(String conversationId, HitlDecision decision) throws ResourceStoreException, ResourceNotFoundException {
        throw new UnsupportedOperationException("validateHitlDecision");
    }

    /**
     * Load the full conversation memory snapshot for a given conversationId.
     *
     * @throws ResourceStoreException
     *             on persistence failures
     * @throws ResourceNotFoundException
     *             if the conversation is not found
     */
    ConversationMemorySnapshot getConversationMemorySnapshot(String conversationId)
            throws ResourceStoreException, ResourceNotFoundException;

    /**
     * The conversation's current state without its history, for reads that show
     * only where the conversation is now (the approval-status summary). Loads the
     * last step and output and the server-computed totals instead of the whole
     * stored document — see {@link ConversationMemoryTail}. Never persist or resume
     * from it.
     *
     * @throws ResourceStoreException
     *             on persistence failures
     * @throws ResourceNotFoundException
     *             if the conversation is not found
     */
    ConversationMemoryTail getConversationMemoryTail(String conversationId)
            throws ResourceStoreException, ResourceNotFoundException;

    /**
     * The full snapshot for the approver view
     * ({@code approval-status?detail=full}), possibly without the pending batch's
     * resume-only fields, which that view strips anyway — see
     * {@code IConversationMemoryStore#loadConversationMemorySnapshotForApprover}.
     * It holds the raw tool arguments: serve it only through
     * {@code ConversationMemoryUtilities#sanitizePendingToolCallsForApprover}.
     * Never persist or resume from it.
     *
     * @throws ResourceStoreException
     *             on persistence failures
     * @throws ResourceNotFoundException
     *             if the conversation is not found
     */
    ConversationMemorySnapshot getConversationMemorySnapshotForApprover(String conversationId)
            throws ResourceStoreException, ResourceNotFoundException;

    /**
     * List conversations currently in AWAITING_HUMAN state (bounded).
     *
     * @param limit
     *            maximum number of summaries to return (clamped to [1, 1000])
     * @return list of pending approval summaries (never null)
     * @throws ResourceStoreException
     *             on persistence failures
     */
    List<PendingApprovalSummary> listPendingApprovals(int limit)
            throws ResourceStoreException;

    /**
     * Owner-scoped variant of {@link #listPendingApprovals(int)}: only summaries
     * owned by {@code ownerUserId} are returned, and the limit applies AFTER that
     * restriction — a non-admin caller's approval inbox cannot be starved by other
     * users' backlog.
     */
    List<PendingApprovalSummary> listPendingApprovals(String ownerUserId, int limit)
            throws ResourceStoreException;

    // --- Domain exceptions (no JAX-RS dependency) ---

    class AgentNotReadyException extends Exception {
        public AgentNotReadyException(String message) {
            super(message);
        }
    }

    /**
     * The agent's deployment failed on the server (its load threw — a store error,
     * a deleted agent or configuration): a server-side fault, answered {@code 503}
     * on REST rather than the {@code 404} of a missing deployment. A subclass, so
     * every surface that handles a not-ready agent still handles it. A deployment
     * refused for a missing vault grant is not one: that is a configuration denial
     * and stays an {@link AgentNotReadyException}.
     */
    class AgentDeploymentFailedException extends AgentNotReadyException {
        public AgentDeploymentFailedException(String message) {
            super(message);
        }
    }

    class ConversationNotFoundException extends RuntimeException {
        public ConversationNotFoundException(String message) {
            super(message);
        }
    }

    class AgentMismatchException extends Exception {
        public AgentMismatchException(String message) {
            super(message);
        }
    }

    /**
     * Throws {@link InputTooLargeException} when {@code inputData}'s text exceeds
     * {@code eddi.conversations.max-input-chars}. The conversationId entry points
     * apply it themselves; callers that drive the agent-id overloads on behalf of
     * an external party (A2A) call it before they do.
     */
    void requireInputWithinLimit(InputData inputData);

    /**
     * A turn's input is longer than {@code eddi.conversations.max-input-chars}.
     * <p>
     * Unchecked, like {@link ConversationNotFoundException}, so it travels through
     * every caller of {@code say} without widening their signatures; the REST
     * surfaces answer it with 413. Without a limit a multi-megabyte message was
     * accepted and forwarded to the model — which refused it, after the request had
     * been paid for in time and, on providers that bill rejected prompts, in money.
     */
    class InputTooLargeException extends RuntimeException {
        private final int length;
        private final int limit;

        public InputTooLargeException(int length, int limit) {
            this("Input is " + length + " characters long; this deployment accepts at most " + limit
                    + " per turn (eddi.conversations.max-input-chars).", length, limit);
        }

        /**
         * A bound other than the text length — a {@code context} entry of type
         * {@code expressions} that is longer or nests deeper than
         * {@code eddi.expressions.max-length} / {@code eddi.expressions.max-depth}
         * allows. Same refusal, same status, with the message naming the bound.
         */
        public InputTooLargeException(String message, int length, int limit) {
            super(message);
            this.length = length;
            this.limit = limit;
        }

        public int getLength() {
            return length;
        }

        public int getLimit() {
            return limit;
        }
    }

    /**
     * A turn that may run only on a history written for a certain audience
     * ({@code InputData#getHistoryAudience}) found a turn of another kind stored in
     * the conversation. Nothing ran and the input was not consumed.
     */
    class ConversationHistoryAudienceException extends IllegalStateException {
        public ConversationHistoryAudienceException(String conversationId) {
            super("conversation " + conversationId + " holds a turn that the people in the discussion this turn answers into may not read");
        }
    }

    class ConversationEndedException extends Exception {
        public ConversationEndedException(String message) {
            super(message);
        }
    }

    /**
     * The conversation is paused awaiting a human decision (HITL) — user input is
     * rejected without being consumed until a reviewer resolves the pause via
     * {@code resumeConversation} or a cancel. Maps to HTTP 409 at the REST layer
     * (mirrors {@link ConversationEndedException} → 410).
     */
    class ConversationAwaitingApprovalException extends Exception {
        public ConversationAwaitingApprovalException(String message) {
            super(message);
        }
    }

    /**
     * A rerun of a conversation that is {@code EXECUTION_INTERRUPTED}. A turn that
     * was cancelled, disconnected or timed out stores no step (nor does a cancelled
     * approval run its held-back step), so the last stored step is usually the turn
     * before the interrupted one, and re-running it would repeat an answer nobody
     * asked to retry. The state alone cannot tell that apart from the rarer
     * interrupt that did store its step, so a rerun is refused in this state. Maps
     * to HTTP 409; the message has to be sent again.
     */
    class NothingToRerunException extends IllegalStateException {
        public NothingToRerunException(String message) {
            super(message);
        }
    }

    /**
     * A decision named a pause ({@code HitlDecision.pauseId}) that is no longer the
     * conversation's current one — it was resumed and has paused again on a
     * different request. The decision is refused rather than applied to a request
     * the reviewer never saw; the current pause is left untouched. Being an
     * {@link IllegalStateException} it maps to HTTP 409 wherever wrong-state
     * conflicts already do, while letting a surface say specifically what changed.
     */
    class PauseMismatchException extends IllegalStateException {
        public PauseMismatchException(String message) {
            super(message);
        }
    }

    /**
     * A decision named a plan ({@code HitlDecision.planHash}) that is not the
     * current pause's, or the stored plan no longer hashes to the value it was
     * committed with. Nothing ran; the pause is left untouched. A
     * {@link PauseMismatchException}, so every surface that maps a changed pause to
     * a conflict maps this one too; a surface that can say more catches it first.
     *
     * @since 6.8.0
     */
    class PlanMismatchException extends PauseMismatchException {
        public PlanMismatchException(String message) {
            super(message);
        }
    }
}
