/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory;

import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.hitl.HitlTimeoutPolicy;
import ai.labs.eddi.configs.hitl.model.ToolApprovalsConfig;
import ai.labs.eddi.configs.shared.TurnDeadline;
import ai.labs.eddi.engine.audit.IAuditEntryCollector;
import ai.labs.eddi.engine.continuation.ContinuationPolicy;
import ai.labs.eddi.engine.memory.model.ContinuationWithdrawal;
import ai.labs.eddi.engine.memory.model.PendingContinuation;
import ai.labs.eddi.engine.hitl.context.RenderedApprovalContext;
import ai.labs.eddi.engine.lifecycle.ConversationEventSink;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.configs.properties.model.Property;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.lifecycle.model.HitlRevisionCandidate;
import ai.labs.eddi.engine.lifecycle.model.HitlRevisionPolicy;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.engine.security.ResolutionPrincipal;

import java.io.Serializable;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.Set;
import java.util.Stack;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * @author ginccc
 */
public interface IConversationMemory extends Serializable {
    String getConversationId();

    String getAgentId();

    Integer getAgentVersion();

    String getUserId();

    List<ConversationOutput> getConversationOutputs();

    IConversationProperties getConversationProperties();

    IWritableConversationStep getCurrentStep();

    IConversationStepStack getPreviousSteps();

    IConversationStepStack getAllSteps();

    int size();

    void undoLastStep();

    boolean isUndoAvailable();

    boolean isRedoAvailable();

    void redoLastStep();

    ConversationState getConversationState();

    void setConversationState(ConversationState conversationState);

    Stack<IConversationStep> getRedoCache();

    /**
     * Get the event sink for streaming SSE events. Returns {@code null} when no
     * streaming is requested (standard say endpoint).
     */
    default ConversationEventSink getEventSink() {
        return null;
    }

    /**
     * Set the event sink for this conversation turn. Called from
     * {@code ConversationService.sayStreaming()} before lifecycle execution.
     */
    default void setEventSink(ConversationEventSink eventSink) {
        // no-op by default
    }

    /**
     * Observer told the NAME of each tool the turn's tool loop is about to run, or
     * {@code null} (the default) when nobody listens. Deliberately separate from
     * {@link #getEventSink()}: a non-null sink is the signal that the turn is
     * <em>streamed</em> and switches the LLM task into its streaming path, which a
     * plain turn that merely wants tool-call visibility (a group member's) must not
     * trigger. Transient, set per turn, never persisted.
     */
    default Consumer<String> getToolCallObserver() {
        return null;
    }

    /**
     * Sets (or, with {@code null}, clears) the observer of
     * {@link #getToolCallObserver()}.
     */
    default void setToolCallObserver(Consumer<String> toolCallObserver) {
        // no-op by default
    }

    /**
     * The group discussion whose engine started the turn now running, or
     * {@code null} for any other turn, a rerun or a message somebody sends into a
     * member's conversation included. Unlike the {@code groupConversationId}
     * context value it does not come from the turn's data. Transient, set per turn,
     * never persisted.
     *
     * @since 6.8.0
     */
    default String getDiscussionTurnOf() {
        return null;
    }

    /**
     * Whether the engine started this turn for a standing team's scheduled run.
     * Kept from the start of the turn, so it still holds for a turn that outlives
     * its run. Transient like {@link #getDiscussionTurnOf()}.
     *
     * @since 6.8.0
     */
    default boolean isCadenceTurn() {
        return false;
    }

    /**
     * Sets (or, with {@code null} and {@code false}, clears)
     * {@link #getDiscussionTurnOf()} and {@link #isCadenceTurn()}.
     */
    default void setDiscussionTurn(String groupConversationId, boolean cadenceTurn) {
        // no-op by default
    }

    /**
     * The wall-clock deadline of the turn now running, or {@code null} when none
     * applies (the default — today's behaviour). Transient: it describes this
     * request, is set by the engine before each turn and is never persisted.
     *
     * @see TurnDeadline
     */
    default TurnDeadline getTurnDeadline() {
        return null;
    }

    /**
     * Set (or clear, with {@code null}) the deadline of the turn about to run.
     */
    default void setTurnDeadline(TurnDeadline turnDeadline) {
        // no-op by default
    }

    /**
     * When the engine gives up on the turn now running, in epoch milliseconds: the
     * watchdog of {@code systemRuntime.agentTimeoutInSeconds}, or the moment its
     * caller stops waiting if that is earlier. Empty when it is not known.
     * Transient, set before each turn. Unlike {@link #getTurnDeadline()} it is not
     * asked for by the agent or the caller: it always applies, and a turn that
     * passes it is lost, so optional work must end well before it.
     */
    default OptionalLong getTurnAbandonedAtEpochMs() {
        return OptionalLong.empty();
    }

    /** Sets {@link #getTurnAbandonedAtEpochMs()}; 0 or less clears it. */
    default void setTurnAbandonedAtEpochMs(long epochMs) {
        // no-op by default
    }

    /**
     * The agent's per-conversation LLM cost ceiling in USD
     * ({@code maxCostPerConversationUsd}), or empty when unlimited. Transient:
     * carried from the agent onto memory for every turn, never persisted.
     * <p>
     * An {@link OptionalDouble}, not a nullable {@code Double}, so that "no
     * ceiling" cannot be mistaken for {@code 0} ("no spend at all") — which is what
     * a mocked memory hands back for a {@code Double}.
     */
    default OptionalDouble getConversationCostCeilingUsd() {
        return OptionalDouble.empty();
    }

    /** Set (or clear, with {@code null}) the per-conversation cost ceiling. */
    default void setConversationCostCeilingUsd(Double maxCostPerConversationUsd) {
        // no-op by default
    }

    /**
     * The paid calls of this conversation that are in flight, held against
     * {@link #getConversationCostCeilingUsd()} so concurrent calls cannot all pass
     * the same check. Transient and per loaded memory; {@code null} (the default)
     * when this memory keeps none, in which case the ceiling is checked without
     * reservations.
     */
    default SpendReservations getSpendReservations() {
        return null;
    }

    /**
     * What this turn holds against the tenant's monthly cost budget while the
     * opt-in cost reservation is on; {@code null} (the default) when this memory
     * keeps none.
     */
    default TenantCostHolds getTenantCostHolds() {
        return null;
    }

    /**
     * The agent's self-continuation settings ({@code maxContinuations},
     * {@code continuationInput}); {@link ContinuationPolicy#OFF} when the agent
     * sets none. Transient like the cost ceiling: carried from the agent onto
     * memory for every turn, never persisted.
     */
    default ContinuationPolicy getContinuationPolicy() {
        return ContinuationPolicy.OFF;
    }

    /** Set (or clear, with {@code null}) the self-continuation settings. */
    default void setContinuationPolicy(ContinuationPolicy continuationPolicy) {
        // no-op by default

    }

    /**
     * The continuation the current step decided on, as the outbox record stored
     * with the turn (see {@link PendingContinuation}). Set by
     * {@code ConversationContinuations.decide} and loaded from the stored
     * conversation; the snapshot conversion keeps it only while the current step
     * still carries the matching {@code continuation:next}, so it never outlives
     * the step that decided.
     */
    default PendingContinuation getPendingContinuation() {
        return null;
    }

    /**
     * The continuations withdrawn from this conversation as the turn loaded them
     * (see {@link ContinuationWithdrawal}); {@code null} when none ever was. A
     * decision of this turn carries its epoch, so a cancel the turn cannot see
     * (from another node) still outdates it.
     */
    default ContinuationWithdrawal getContinuationWithdrawal() {
        return null;
    }

    /**
     * Set by the load of the stored conversation, and once more when a queued turn
     * starts ({@link ConversationMemoryUtilities#refreshContinuationWithdrawal}) —
     * never while a turn runs: a cancel landing then has to outdate its decision.
     */
    default void setContinuationWithdrawal(ContinuationWithdrawal continuationWithdrawal) {
        // no-op by default
    }

    /**
     * For a continuation turn: whether its continuation was withdrawn, asked of the
     * store when the turn is about to start. {@code false} for every other turn.
     */
    default boolean isContinuationWithdrawn() {
        return false;
    }

    /** Set (or clear) the {@link #isContinuationWithdrawn} check of this turn. */
    default void setContinuationWithdrawnCheck(BooleanSupplier continuationWithdrawnCheck) {
        // no-op by default
    }

    /** Set (or clear, with {@code null}) the pending continuation. */
    default void setPendingContinuation(PendingContinuation pendingContinuation) {
        // no-op by default
    }

    /**
     * Get the audit entry collector for this conversation turn. Returns
     * {@code null} when auditing is disabled.
     */
    default IAuditEntryCollector getAuditCollector() {
        return null;
    }

    /**
     * Set the audit entry collector for this conversation turn. Called from
     * {@code ConversationService} before lifecycle execution.
     */
    default void setAuditCollector(IAuditEntryCollector auditCollector) {
        // no-op by default
    }

    /**
     * Get the user memory configuration for this conversation — recall order and
     * size, default visibility, guardrails. Present whenever the agent declares a
     * {@code userMemoryConfig} block (or enables the memory tools), whether or not
     * the LLM memory tools are on: those settings govern the {@code longTerm}
     * property path every agent uses. Returns {@code null} when the agent declares
     * neither.
     */
    default AgentConfiguration.UserMemoryConfig getUserMemoryConfig() {
        return null;
    }

    /**
     * Whether the agent enabled the LLM memory tools ({@code enableMemoryTools}).
     * This — not the presence of a config — is what attaches
     * {@code UserMemoryTool}. Defaults to "a config is present", the meaning the
     * config alone used to carry.
     */
    default boolean isMemoryToolsEnabled() {
        return getUserMemoryConfig() != null;
    }

    /** Set whether the LLM memory tools are enabled for this conversation. */
    default void setMemoryToolsEnabled(boolean memoryToolsEnabled) {
        // no-op by default
    }

    /**
     * Whether the agent requires peer verification
     * ({@code security.requirePeerVerification}): it is then shown no memory
     * another agent wrote, which no signature covers. Transient, carried from the
     * agent for every turn.
     */
    default boolean isPeerVerificationRequired() {
        return false;
    }

    /** Set whether the agent of this turn requires peer verification. */
    default void setPeerVerificationRequired(boolean peerVerificationRequired) {
        // no-op by default
    }

    /**
     * Set the user memory configuration. Called from {@code Conversation.init()}
     * when the agent has user memory enabled.
     */
    default void setUserMemoryConfig(AgentConfiguration.UserMemoryConfig config) {
        // no-op by default
    }

    /**
     * Get the memory policy configuration for this conversation. Returns
     * {@code null} when no memory policy is configured on the agent.
     *
     * @since 6.0.0
     */
    default AgentConfiguration.MemoryPolicy getMemoryPolicy() {
        return null;
    }

    /**
     * Set the memory policy configuration. Called from {@code Conversation.init()}
     * when the agent has a memory policy configured.
     *
     * @since 6.0.0
     */
    default void setMemoryPolicy(AgentConfiguration.MemoryPolicy memoryPolicy) {
        // no-op by default
    }

    /**
     * Mark this conversation as cancelled. Cooperative cancellation flag for HITL
     * framework — tasks should check {@link #isCancelled()} and abort gracefully.
     *
     * @since 6.0.0
     */
    default void setCancelled(boolean cancelled) {
    }

    /**
     * Stops this turn the way {@link #setCancelled setCancelled(true)} does, for a
     * turn nobody asked to cancel — the agent-timeout watchdog, a lost lease. The
     * pipeline sees the same flag; a streamed turn's client is told the turn timed
     * out rather than that it was cancelled.
     *
     * @since 6.7.0
     */
    default void abandon() {
        setCancelled(true);
    }

    /**
     * Whether somebody asked for this turn to stop ({@link #setCancelled
     * setCancelled(true)}), as opposed to an {@link #abandon()} by the watchdog or
     * a lost lease. Recorded before the cancel flag goes up, so a completion that
     * sees the turn stopped always knows which it was.
     *
     * @since 6.7.0
     */
    default boolean isCancelRequested() {
        return false;
    }

    /**
     * Check whether this conversation has been cancelled.
     *
     * @since 6.0.0
     */
    default boolean isCancelled() {
        return false;
    }

    /**
     * Held by a turn from its continuation decision until its write has landed (or
     * failed). A cancel that raises the flag on a turn in flight takes and releases
     * it before it withdraws the stored decision: the turn either decides after the
     * flag went up and stores no decision, or its decision is stored by the time
     * the cancel looks for it. {@code null} for a memory nobody cancels.
     */
    default ReentrantLock continuationCommitLock() {
        return null;
    }

    /**
     * Runs {@code listener} once when this turn is cancelled (at once when it
     * already is) — so a waiting streamed model call stops immediately instead of
     * at its next poll. Close the returned handle when the wait is over. A lost
     * lease is not signalled here; it is read through {@link #isCancelled()}.
     *
     * @since 6.7.0
     */
    default AutoCloseable onCancel(Runnable listener) {
        return () -> {
        };
    }

    /**
     * A stop that may only take effect while the turn has not started to commit a
     * pause — a timed-out scheduled fire's ({@code cancelInFlightTurn}). Ordered
     * against {@link #closeToScheduledStop()} by one compare-and-set on this turn:
     * whichever comes first wins. Won here, the turn is cancelled exactly like
     * {@link #setCancelled}; lost, nothing is signalled and the pause the turn is
     * committing stays for its approver. An explicit cancel ({@link #setCancelled})
     * is not gated: withdrawing a pause is what it is for.
     *
     * @return whether the stop was signalled
     */
    default boolean requestScheduledStop() {
        setCancelled(true);
        return true;
    }

    /**
     * Called by the runner before it commits a pause: from now on
     * {@link #requestScheduledStop()} is refused.
     *
     * @return {@code false} when a scheduled stop came first — the runner then
     *         treats the turn as cancelled and commits no pause
     */
    default boolean closeToScheduledStop() {
        return true;
    }

    /**
     * Cluster mode: binds the check that tells whether the lease this turn runs
     * under can still be trusted (see {@code LeaseHandle#isLost}). Once it answers
     * {@code true} the memory reads as cancelled, so every cooperative-cancel check
     * of the pipeline — task boundaries, the LLM tool loop, the guard before the
     * user-memory write — stops the turn without waiting for the lease manager's
     * lost-callback to arrive. Transient, never persisted; {@code null} unbinds.
     */
    default void setLeaseLostCheck(BooleanSupplier leaseLost) {
    }

    /**
     * Whether the lease bound with {@link #setLeaseLostCheck} is lost.
     * {@code false} without a lease (single node, degraded mode).
     */
    default boolean isLeaseLost() {
        return false;
    }

    /**
     * A side effect of a turn that must happen only once the turn's conversation
     * write has succeeded — the turn's long-term property writes to the user memory
     * store (A5). Run by whoever stores the turn, right after the store; a turn
     * that is not stored never runs it.
     */
    @FunctionalInterface
    interface AfterCommit {
        void run() throws Exception;
    }

    /**
     * Hands {@code action} to the turn's committer, to run once the turn is stored.
     * Transient, never persisted; at most one per turn, a later call replaces it.
     *
     * @return {@code false} when this memory cannot defer it (the caller then runs
     *         the action at once, as before the deferral existed)
     */
    default boolean deferUntilCommitted(AfterCommit action) {
        return false;
    }

    /**
     * Takes the action {@link #deferUntilCommitted} left, or {@code null}. The
     * committer calls it once, right after the turn's store succeeded.
     */
    default AfterCommit takeAfterCommit() {
        return null;
    }

    // === HITL pause bookmark ===

    /** Workflow ID where the pipeline paused. */
    default String getHitlPausedWorkflowId() {
        return null;
    }
    default void setHitlPausedWorkflowId(String workflowId) {
    }

    /**
     * Absolute task index within the paused workflow (the task that triggered
     * PAUSE).
     */
    default int getHitlPausedAbsoluteTaskIndex() {
        return -1;
    }
    default void setHitlPausedAbsoluteTaskIndex(int index) {
    }

    /** Timestamp when the conversation was paused. */
    default Instant getHitlPausedAt() {
        return null;
    }
    default void setHitlPausedAt(Instant pausedAt) {
    }

    /** Human-readable reason for the pause. */
    default String getHitlPauseReason() {
        return null;
    }
    default void setHitlPauseReason(String reason) {
    }

    /**
     * Timeout policy — WAIT_INDEFINITELY, AUTO_APPROVE, AUTO_REJECT, or ABORT.
     */
    default HitlTimeoutPolicy getHitlTimeoutPolicy() {
        return null;
    }
    default void setHitlTimeoutPolicy(HitlTimeoutPolicy policy) {
    }

    /** Approval timeout duration (ISO-8601, e.g. "PT30M"). */
    default String getHitlApprovalTimeout() {
        return null;
    }
    default void setHitlApprovalTimeout(String timeout) {
    }

    // === Tool-level HITL (tool-call pause) ===

    /**
     * Pause-type discriminator: null/"RULE" = behavior-rule pause, "TOOL_CALL" =
     * gated tool pause.
     */
    default String getHitlPauseType() {
        return null;
    }
    default void setHitlPauseType(String pauseType) {
    }

    /**
     * The interrupted tool-call batch (durable); null unless a tool pause is
     * active.
     */
    default PendingToolCallBatch getHitlPendingToolCalls() {
        return null;
    }
    default void setHitlPendingToolCalls(PendingToolCallBatch batch) {
    }

    /**
     * The approval-card context rendered when the current pause was committed; null
     * unless the agent configures {@code hitlConfig.approvalContext}.
     */
    default RenderedApprovalContext getHitlApprovalContext() {
        return null;
    }
    default void setHitlApprovalContext(RenderedApprovalContext context) {
    }

    /**
     * The plan hash of the current pause (see {@code HitlPlanHash}) — what an
     * approval carries to bind to exactly this plan; null for a pause committed
     * before plan hashing existed.
     *
     * @since 6.8.0
     */
    default String getHitlPlanHash() {
        return null;
    }

    default void setHitlPlanHash(String planHash) {
    }

    /**
     * How this conversation's {@link #getUserId()} came to be, fixed when the
     * conversation was created and persisted with it.
     * <p>
     * Persisted because the decision it feeds happens much later than the moment it
     * can be established: a HITL resume days after creation runs on a request that
     * belongs to the approver, so there is nothing left on that thread to judge the
     * conversation's owner by. {@code null} — a conversation created before this
     * was recorded — deliberately reads as NOT verified: pre-upgrade conversations
     * opened from the self-asserting surfaces are precisely the population that
     * must not be grandfathered into per-user credentials.
     */
    default ResolutionPrincipal.Provenance getResolutionProvenance() {
        return null;
    }
    default void setResolutionProvenance(ResolutionPrincipal.Provenance provenance) {
    }

    /**
     * The origin taint of this conversation ({@code TurnOrigin}: {@code email} or
     * {@code feed}), or {@code null}: set when a mail, or a conversation a mail
     * started, started or continued it, and never cleared. Persisted, like
     * {@link #getResolutionProvenance()}, because the turns it restricts — a HITL
     * resume, a self-continuation, a scheduled check-back — run long after the
     * mail, on threads that know nothing about it.
     */
    default String getOrigin() {
        return null;
    }

    /**
     * Taints this conversation. Sticky: {@code null} never clears an origin already
     * set.
     */
    default void setOrigin(String origin) {
    }

    /**
     * The email approval gate (email plan v3 §8.1) the conversation's latest mail
     * turn carried — the target's policy, {@code readOnlyTools},
     * {@code rejectedReply} and pause reason, never the per-turn {@code preRun}
     * flag — or {@code null} when no mail turn recorded one. Persisted next to
     * {@link #getOrigin()} and sticky like it ({@code null} never clears it), so a
     * later tainted turn that carries no gate of its own — a self-continuation, a
     * scheduled check-back — is gated as the mail's turn was.
     * {@code policy: "none"} is recorded too: it tells "no gate" apart from "gate
     * unknown", which fails closed.
     */
    default Map<String, Object> getEmailApprovalGate() {
        return null;
    }

    /** Records the gate a mail turn carried. Sticky: {@code null} is ignored. */
    default void setEmailApprovalGate(Map<String, Object> gate) {
    }

    /**
     * The tool ceiling of this conversation ({@code TurnToolCeiling}): the only
     * tool names its turns may call, set by an email sender role, or {@code null}
     * for none. Persisted for the same reason as {@link #getOrigin()}.
     */
    default Set<String> getToolCeiling() {
        return null;
    }

    /**
     * Narrows the tool ceiling: the stored one is intersected with
     * {@code toolCeiling}; {@code null} changes nothing.
     */
    default void setToolCeiling(Set<String> toolCeiling) {
    }

    /**
     * Whether an A2A peer started or continued this conversation
     * ({@code A2AConversations}): set by the first A2A turn and never cleared, so a
     * later turn on another surface — the same principal continuing it over REST —
     * still knows. A peer conversation gets no document library: its files never
     * reach one, and the library's tools and cards are not offered in it.
     * Persisted, like {@link #getOrigin()}.
     */
    default boolean isA2aPeer() {
        return false;
    }

    /**
     * Marks the conversation as a peer conversation. Sticky: {@code false} never
     * clears it.
     */
    default void setA2aPeer(boolean a2aPeer) {
    }

    /**
     * Agent-level tool-approval config carried onto memory at conversation start
     * (NOT persisted).
     */
    default ToolApprovalsConfig getAgentToolApprovalsConfig() {
        return null;
    }
    default void setAgentToolApprovalsConfig(ToolApprovalsConfig config) {
    }

    /**
     * The human decision being applied during an in-JVM tool-pause resume (NOT
     * persisted).
     */
    default HitlDecision getHitlResumeDecision() {
        return null;
    }
    default void setHitlResumeDecision(HitlDecision decision) {
    }

    /**
     * The agent's {@code hitlConfig.onRejection} policy for this turn (NOT
     * persisted); {@code null} = the default SKIP, and nothing is captured.
     */
    default HitlRevisionPolicy getHitlRevisionPolicy() {
        return null;
    }
    default void setHitlRevisionPolicy(HitlRevisionPolicy policy) {
    }

    /**
     * The latest model answer of this turn that a later RULE pause could have a
     * human revise (NOT persisted here: the conversation copies it into the paused
     * step, see {@link HitlRevisionCandidate#STEP_KEY}).
     */
    default HitlRevisionCandidate getHitlRevisionCandidate() {
        return null;
    }
    default void setHitlRevisionCandidate(HitlRevisionCandidate candidate) {
    }

    // === Deferred user-memory writes ===

    /**
     * Keys of {@code longTerm} properties that were written during a turn which
     * never reached its post-conversation tasks (HITL pause, error, cancel), so the
     * value was never handed to
     * {@link ai.labs.eddi.configs.properties.IUserMemoryStore}.
     * <p>
     * <strong>Why this is persisted:</strong> a new {@code Conversation} is built
     * per turn and takes its "already persisted" baseline from the conversation
     * properties it loads. Those properties come from the conversation document,
     * which ALREADY contains the un-persisted value — so without an explicit marker
     * the write looks unchanged forever and is dropped permanently. This set is the
     * marker: {@code storePropertiesPermanently} writes a key that is listed here
     * even when it equals the baseline, and removes it once the store accepted it.
     *
     * @since 6.2.0
     */
    default Set<String> getPendingLongTermWrites() {
        return Set.of();
    }

    /**
     * Replaces the deferred user-memory write set. See
     * {@link #getPendingLongTermWrites()}.
     *
     * @since 6.2.0
     */
    default void setPendingLongTermWrites(Set<String> keys) {
        // no-op by default
    }

    /**
     * When this conversation last changed each owed key (epoch milliseconds), for
     * the keys of {@link #getPendingLongTermWrites()}. A write that makes up for an
     * earlier turn checks it against the user memory store and leaves a value
     * another conversation wrote later alone (F4). A key with no time (a marker
     * stored before the times existed) is treated as old.
     */
    default Map<String, Long> getPendingLongTermWritesSince() {
        return Map.of();
    }

    /** See {@link #getPendingLongTermWritesSince()}. */
    default void setPendingLongTermWritesSince(Map<String, Long> since) {
        // no-op by default
    }

    /**
     * The id the store gave a conversation on its first write, for a memory that
     * was created without one (the conversation's start turn). Ignored once the
     * memory has an id.
     */
    default void assignConversationId(String conversationId) {
        // no-op by default
    }

    // === Agent version following ===

    /**
     * The compatibility generation of the agent version this conversation runs on —
     * see {@code AgentConfiguration#getCompatibilityGeneration()}. A turn may run
     * on any deployed version of the agent with the same generation.
     * <p>
     * {@code null} for a conversation that started before generations existed, or
     * on a version without one: such a conversation stays on
     * {@link #getAgentVersion()}, as every conversation used to.
     *
     * @since 6.5.0
     */
    default Integer getCompatibilityGeneration() {
        return null;
    }

    /**
     * Records the compatibility generation of the version the conversation starts
     * on. See {@link #getCompatibilityGeneration()}.
     *
     * @since 6.5.0
     */
    default void setCompatibilityGeneration(Integer compatibilityGeneration) {
        // no-op by default
    }

    /**
     * The agent version the conversation's descriptor still names after updating it
     * to a version the conversation moved to failed; {@code null} when the
     * descriptor names {@link #getAgentVersion()}. Persisted, so a later turn — on
     * any node — retries the update.
     *
     * @since 6.5.0
     */
    default Integer getStaleDescriptorAgentVersion() {
        return null;
    }

    /**
     * See {@link #getStaleDescriptorAgentVersion()}.
     *
     * @since 6.5.0
     */
    default void setStaleDescriptorAgentVersion(Integer staleDescriptorAgentVersion) {
        // no-op by default
    }

    /**
     * Moves the conversation to {@code agentVersion}, another deployed version of
     * its agent with the same compatibility generation, before a turn runs. The
     * version it left is remembered until the turn records the change — see
     * {@link #takePreviousAgentVersion()}.
     *
     * @since 6.5.0
     */
    default void switchAgentVersion(Integer agentVersion) {
        throw new UnsupportedOperationException("This conversation memory cannot change its agent version");
    }

    /**
     * The version this conversation was moved away from by
     * {@link #switchAgentVersion(Integer)} since the last call, or {@code null};
     * the call clears it, so the change is recorded on exactly one step. Not
     * persisted — a turn that never runs records nothing, and the next one resolves
     * the version afresh.
     *
     * @since 6.5.0
     */
    default Integer takePreviousAgentVersion() {
        return null;
    }

    // === Optimistic concurrency ===

    /**
     * The revision of the conversation document this memory was loaded from, or
     * {@code ConversationMemorySnapshot.UNVERSIONED_REVISION} for a memory that was
     * never loaded (a brand-new conversation) or one loaded from a document written
     * before the field existed.
     * <p>
     * Carried on memory because the load establishes it and the store needs it: the
     * write filters on this value and increments it, so a turn that started from a
     * superseded snapshot is refused rather than silently applied over the newer
     * one.
     *
     * @since 6.4.1
     */
    default long getRevision() {
        return 0L;
    }

    /**
     * Records the document revision this memory represents. Set by
     * {@code ConversationMemoryUtilities.convertConversationMemorySnapshot} on
     * load, and again by the store path after a successful write so a second write
     * from the same live memory carries the revision it just created.
     *
     * @since 6.4.1
     */
    default void setRevision(long revision) {
        // no-op by default
    }

    /**
     * How many steps the stored conversation document held when this memory was
     * loaded, or {@code ConversationMemorySnapshot.UNKNOWN_PERSISTED_STEP_COUNT}
     * when that is not known.
     * <p>
     * This is what lets a write APPEND the new steps instead of rewriting the whole
     * document: when the count is known and the memory now holds more steps than
     * it, the difference is exactly what this turn added, and the persisted prefix
     * is still the prefix of this memory.
     * <p>
     * It reports "unknown" for every case where that does not hold — a memory that
     * was never loaded, a document whose step and output counts had drifted, and a
     * history that was <em>rewritten</em> rather than extended:
     * {@link #undoLastStep()} and {@link #redoLastStep()} both reset it. A rerun
     * needs no reset because it re-executes the current step without starting a new
     * one, so the count does not grow and the append condition fails on its own.
     *
     * @since 6.4.1
     */
    default int getPersistedStepCount() {
        return -1;
    }

    /**
     * Records the persisted step count. Set by
     * {@code ConversationMemoryUtilities.convertConversationMemorySnapshot} on
     * load, and again by the store path after a successful write.
     *
     * @since 6.4.1
     */
    default void setPersistedStepCount(int persistedStepCount) {
        // no-op by default
    }

    /**
     * The cluster fencing token the current turn's writes carry — the revision of
     * the conversation lease the turn holds — or {@code null} for an unfenced turn
     * (single-node mode, or a degraded-mode turn without NATS). Transient: set by
     * the conversation step runner when the turn starts, never persisted.
     *
     * @since 6.6.0
     */
    default Long getFenceToken() {
        return null;
    }

    default void setFenceToken(Long fenceToken) {
        // no-op by default
    }

    /**
     * The {@code _fence} value the document carried when this memory was loaded
     * ({@code null} for a document never written under a cluster lease). Carried so
     * a full-document write keeps it.
     *
     * @since 6.6.0
     */
    default Long getStoredFence() {
        return null;
    }

    default void setStoredFence(Long storedFence) {
        // no-op by default
    }

    interface IConversationStepStack {
        <T> IData<T> getLatestData(String key);

        /** Type-safe variant of {@link #getLatestData(String)}. */
        <T> IData<T> getLatestData(MemoryKey<T> key);

        <T> List<List<IData<T>>> getAllData(String prefix);

        int size();

        /**
         * The step at {@code index}, counted from the newest: {@code get(0)} is the
         * newest step in the stack.
         */
        IConversationStep get(int index);

        /** The step last added to the stack, i.e. the newest one. */
        IConversationStep peek();

        /**
         * One entry per step, oldest first: that step's latest data whose key
         * <em>starts with</em> {@code prefix}, or {@code null}. Prefix semantics —
         * {@code "context:groupId"} also matches {@code context:groupIdSuffix}. For a
         * key whose writer matters (an engine-reserved context key, see
         * {@code ClientContextGuard}) use {@link #getExactDataPerStep(String)}.
         */
        <T> List<IData<T>> getAllLatestData(String prefix);

        /**
         * One entry per step, oldest first: that step's data stored under exactly
         * {@code key}, or {@code null} when the step has none. The exact-key
         * counterpart of {@link #getAllLatestData(String)}, with the same shape, so two
         * such lists can be paired by index.
         */
        <T> List<IData<T>> getExactDataPerStep(String key);
    }

    interface IConversationStep extends Serializable {
        /**
         * The data stored under exactly {@code key}, or {@code null}. Unlike
         * {@link #getLatestData(String)} this is not a prefix match.
         */
        <T> IData<T> getData(String key);

        /** Type-safe variant of {@link #getData(String)}. */
        <T> IData<T> getData(MemoryKey<T> key);

        /**
         * Convenience method: returns the value directly, or {@code null} if not
         * present. Equivalent to
         * {@code getData(key) != null ? getData(key).getResult() : null}.
         */
        <T> T get(MemoryKey<T> key);

        <T> List<IData<T>> getAllData(String prefix);

        Set<String> getAllKeys();

        List<IData<?>> getAllElements();

        int size();

        boolean isEmpty();

        /**
         * The most recently stored data whose key <em>starts with</em> {@code prefix}.
         * Prefix semantics: {@code getLatestData("context:groupId")} also returns a
         * {@code context:groupIdSuffix} entry, and returns it first if it was stored
         * later. Never use it to read a key whose writer matters — an engine-reserved
         * context key ({@code ClientContextGuard}) in particular, since the client
         * chooses its own context key names. Use {@link #getData(String)}, which is
         * exact, for those.
         */
        <T> IData<T> getLatestData(String prefix);

        /** Type-safe variant of {@link #getLatestData(String)}. */
        <T> IData<T> getLatestData(MemoryKey<T> key);

        ConversationOutput getConversationOutput();
    }

    interface IWritableConversationStep extends IConversationStep {
        void storeData(IData<?> element);

        /**
         * Type-safe store: creates a {@link IData} wrapper, sets the public flag from
         * the key, and stores it in this step.
         */
        <T> void set(MemoryKey<T> key, T value);

        void removeData(String key);

        void setCurrentWorkflowId(String workflowId);

        void resetConversationOutput(String rootKey);

        /**
         * Removes the first occurrence of {@code value} from the list stored under
         * {@code key} in the conversation output, leaving every other entry intact.
         * No-op when the key is absent, holds a non-list, or the value is not present.
         * Used to drop a single transient entry (e.g. the HITL pending-approval
         * placeholder on resume) without clearing legitimate earlier output.
         */
        void removeConversationOutputListItem(String key, Object value);

        /**
         * Removes an entire conversation-output entry by key (e.g. the transient
         * {@code hitl:status} pause marker on resume).
         */
        void removeConversationOutput(String key);

        void addConversationOutputObject(String key, Object value);

        void replaceConversationOutputObject(String key, Object value, Object replace);

        void addConversationOutputString(String key, String value);

        void addConversationOutputList(String key, List<?> list);

        void addConversationOutputMap(String key, Map<String, Object> map);
    }

    interface IConversationProperties extends Map<String, Property> {
        Map<String, Object> toMap();
    }
}
