/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.hitl.HitlTimeoutPolicy;
import ai.labs.eddi.configs.hitl.model.ToolApprovalsConfig;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.IResourceStore.ResourceNotFoundException;
import ai.labs.eddi.datastore.IResourceStore.ResourceStoreException;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.audit.IAuditEntryCollector;
import ai.labs.eddi.engine.continuation.ConversationContinuations;
import ai.labs.eddi.engine.hitl.HitlPauseIdPolicy;
import ai.labs.eddi.engine.hitl.HitlPlanBinding;
import ai.labs.eddi.engine.hitl.HitlPlanHash;
import ai.labs.eddi.engine.hitl.HitlToolCallPreview;
import ai.labs.eddi.engine.hitl.HitlCrashRecoveryObserver;
import ai.labs.eddi.engine.hitl.HitlSchedules;
import ai.labs.eddi.engine.hitl.audit.HitlApprovalAudit;
import ai.labs.eddi.engine.hitl.context.ApprovalContextRenderer;
import ai.labs.eddi.engine.hitl.oversight.autonomy.SuspendedGate;
import ai.labs.eddi.engine.hitl.review.HitlDecisionRecords;
import ai.labs.eddi.engine.hitl.review.HitlDecisionValidator;
import ai.labs.eddi.engine.events.HitlResumeCompletedEvent;
import ai.labs.eddi.engine.gdpr.ProcessingRestrictedException;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.lifecycle.model.HitlRevisionCandidate;
import ai.labs.eddi.engine.lifecycle.model.HitlRevisionPolicy;
import ai.labs.eddi.engine.api.IConversationService.ConversationResponseHandler;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.lifecycle.IConversation;
import ai.labs.eddi.engine.lifecycle.exceptions.ConversationPauseException;
import ai.labs.eddi.engine.lifecycle.exceptions.LifecycleException;
import ai.labs.eddi.engine.lifecycle.model.ControlSignal;
import ai.labs.eddi.engine.lifecycle.model.ToolCallDecision;
import ai.labs.eddi.engine.runtime.ExecutionAbandonedException;
import ai.labs.eddi.engine.cluster.lease.LeaseHandle;
import ai.labs.eddi.engine.runtime.IDiscardableTask;
import ai.labs.eddi.engine.runtime.ILeaseAwareTask;
import ai.labs.eddi.engine.runtime.service.ServiceException;
import ai.labs.eddi.engine.memory.DiscussionAudience;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.model.TurnError;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.engine.runtime.IAgent;
import ai.labs.eddi.engine.hitl.tools.ApprovedCallScope;
import ai.labs.eddi.engine.hitl.tools.IHitlToolJournalStore.JournalFailedException;
import ai.labs.eddi.engine.hitl.tools.MandatoryApprovalAttribution;
import ai.labs.eddi.engine.hitl.tools.MandatoryApprovalRefusedException;
import ai.labs.eddi.engine.hitl.tools.MandatoryApproverCheck;
import ai.labs.eddi.engine.security.CallerIdentity;
import ai.labs.eddi.engine.memory.ConversationFencedException;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.engine.runtime.IConversationCoordinator;
import ai.labs.eddi.engine.runtime.IRuntime;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.CallerTokenChainPolicy;
import ai.labs.eddi.engine.security.EmailApprovalGate;
import ai.labs.eddi.engine.security.EmailReplyReview;
import ai.labs.eddi.engine.hitl.context.RenderedApprovalContext;
import ai.labs.eddi.secrets.sanitize.SecretRedactionFilter;
import ai.labs.eddi.engine.security.ResolutionPrincipal;
import ai.labs.eddi.engine.security.ResolutionPrincipalContext;
import ai.labs.eddi.engine.security.SendOutGrant;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.model.PendingApprovalSummary;
import ai.labs.eddi.engine.org.OrgPropagation;
import ai.labs.eddi.engine.org.OrgSecurityException;
import io.micrometer.core.instrument.Counter;
import io.quarkus.security.ForbiddenException;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.event.Event;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

import java.security.NoSuchAlgorithmException;
import java.security.MessageDigest;
import static ai.labs.eddi.engine.memory.ConversationMemoryUtilities.convertConversationMemorySnapshot;
import static ai.labs.eddi.engine.memory.ConversationMemoryUtilities.convertSimpleConversationMemorySnapshot;
import static ai.labs.eddi.utils.LogSanitizer.sanitize;
import static ai.labs.eddi.utils.RuntimeUtilities.isNullOrEmpty;

/**
 * The human-in-the-loop half of {@code ConversationService} (R3 step 1): cancel
 * and resume a paused turn, validate the human's per-tool decisions, guard
 * against a resume that makes no progress, schedule and clear approval
 * timeouts, resolve the effective approval policy, and write the compliance
 * audit trail for all of it. Extracted as a pure move — no behavior change.
 * <p>
 * It was the back ~43% of the class and had almost nothing to do with the
 * front: {@code ConversationService} is fundamentally "run a turn", and this is
 * "a turn stopped, and a person is deciding what happens next". The two share
 * conversation memory and the coordinator, and little else.
 * <p>
 * <b>Resume re-enters the facade on purpose.</b> Applying a verdict eventually
 * means running the rest of the turn, and that has to be the same
 * {@code say}/step machinery a normal turn uses — a second, resume-shaped copy
 * of turn execution is how post-approval behaviour drifts from ordinary
 * behaviour without anyone noticing. Hence the back-reference to
 * {@link ConversationService} for the facade members this cluster calls (among
 * them {@code getAgent}, {@code createPropertiesHandler},
 * {@code storeConversationMemoryIfState}, {@code cacheConversationState},
 * {@code waitForExecutionFinishOrTimeout}, {@code logConversationError} and
 * {@code rejectIfShuttingDown}). Same pattern and the same safety argument as
 * {@code GroupHitlCoordinator} in R1: the constructor only stores it, never
 * calls through it before the facade's own construction completes.
 * <p>
 * {@code inFlightConversations} and the metric counters are shared by
 * reference, not owned — the facade registers the gauges and both halves write
 * the same map.
 */
class ConversationHitlService {

    private static final Logger LOGGER = Logger.getLogger(ConversationHitlService.class);

    private final ConversationService conversationService;
    private final IConversationMemoryStore conversationMemoryStore;
    private final IConversationCoordinator conversationCoordinator;
    private final IRuntime runtime;
    private final IContextLogger contextLogger;
    private final CallerIdentityContext callerIdentityContext;
    private final AuditLedgerService auditLedgerService;
    private final IScheduleStore scheduleStore;
    private final IAgentStore agentStore;
    private final IJsonSerialization jsonSerialization;
    private final Event<HitlResumeCompletedEvent> hitlResumeCompletedEvent;
    private final Counter counterHitlPause;
    private final Counter counterHitlResume;
    private final MeterRegistry meterRegistry;
    private final ConcurrentHashMap<String, IConversationMemory> inFlightConversations;
    /**
     * The {@code hitl.approval} audit contract (schema 2) — see HitlApprovalAudit.
     */
    private final HitlApprovalAudit approvalAudit;
    /**
     * The failed resume each conversation still owes a pause restore, on this node:
     * one token per failed resume, registered before its first restore attempt and
     * dropped once the restore is done or given up. A resume that claims the pause
     * removes it in the same critical section as its claim, so a deferred retry
     * restores only the resume it was scheduled for — never one that claimed the
     * pause after a restore committed (see {@link #deferPauseRestore}). A cancel
     * finds the resume here as well once it is no longer in flight.
     */
    private final ConcurrentHashMap<String, OwedPause> owedPauseRestores = new ConcurrentHashMap<>();
    /**
     * Striped locks that make a resume's claim and a pause restore mutually
     * exclusive per conversation (by hash of its id).
     */
    private final Object[] pauseStateLocks = new Object[PAUSE_STATE_LOCK_STRIPES];
    private static final int PAUSE_STATE_LOCK_STRIPES = 64;
    /**
     * Resumes on this node that have claimed a pause and are not yet registered in
     * {@code inFlightConversations}: counted per conversation, raised in the
     * critical section of a successful AWAITING_HUMAN -> IN_PROGRESS
     * compare-and-set and lowered once the resume is registered in flight (or gave
     * up). Together with the in-flight map it covers the time the stored
     * IN_PROGRESS belongs to a live resume of this node, so the startup recovery
     * does not mistake one for a crashed resume and restore its pause from under it
     * ({@link #hasResumeClaimInProgress}).
     */
    private final ConcurrentHashMap<String, Integer> resumeClaimsInProgress = new ConcurrentHashMap<>();

    ConversationHitlService(ConversationService conversationService,
            IConversationMemoryStore conversationMemoryStore, IConversationCoordinator conversationCoordinator,
            IRuntime runtime, IContextLogger contextLogger, CallerIdentityContext callerIdentityContext,
            AuditLedgerService auditLedgerService, IScheduleStore scheduleStore, IAgentStore agentStore,
            IJsonSerialization jsonSerialization, Event<HitlResumeCompletedEvent> hitlResumeCompletedEvent,
            Counter counterHitlPause, Counter counterHitlResume, MeterRegistry meterRegistry,
            ConcurrentHashMap<String, IConversationMemory> inFlightConversations) {
        this.conversationService = conversationService;
        this.conversationMemoryStore = conversationMemoryStore;
        this.conversationCoordinator = conversationCoordinator;
        this.runtime = runtime;
        this.contextLogger = contextLogger;
        this.callerIdentityContext = callerIdentityContext;
        this.auditLedgerService = auditLedgerService;
        this.scheduleStore = scheduleStore;
        this.agentStore = agentStore;
        this.jsonSerialization = jsonSerialization;
        this.hitlResumeCompletedEvent = hitlResumeCompletedEvent;
        this.counterHitlPause = counterHitlPause;
        this.counterHitlResume = counterHitlResume;
        this.meterRegistry = meterRegistry;
        this.inFlightConversations = inFlightConversations;
        this.approvalAudit = new HitlApprovalAudit(auditLedgerService);
        for (int i = 0; i < pauseStateLocks.length; i++) {
            pauseStateLocks[i] = new Object();
        }
    }

    private Object pauseStateLock(String conversationId) {
        return pauseStateLocks[Math.floorMod(conversationId.hashCode(), pauseStateLocks.length)];
    }

    /**
     * Whether a resume of this conversation is claiming its pause on this node and
     * is not yet registered in flight — see {@link #resumeClaimsInProgress}. Also
     * while this node still has to record that a resume was cancelled: the stored
     * IN_PROGRESS then belongs to that cancel, and a recovery pass that took it for
     * a crashed resume would reopen the pause the caller cancelled.
     */
    boolean hasResumeClaimInProgress(String conversationId) {
        if (conversationId == null) {
            return false;
        }
        OwedPause owed = owedPauseRestores.get(conversationId);
        return resumeClaimsInProgress.containsKey(conversationId) || (owed != null && owed.cancelRequested());
    }

    private void markResumeClaim(String conversationId) {
        resumeClaimsInProgress.merge(conversationId, 1, Integer::sum);
    }

    private void unmarkResumeClaim(String conversationId) {
        resumeClaimsInProgress.computeIfPresent(conversationId, (id, count) -> count > 1 ? count - 1 : null);
    }

    // --- HITL lifecycle ---
    public IConversationService.CancelOutcome cancelConversation(String conversationId,
                                                                 ControlSignal mode,
                                                                 String cancelledBy)
            throws ResourceStoreException {
        return cancel(conversationId, mode, cancelledBy, false, null);
    }

    /**
     * The store part of a cancel decided for one turn and applied later (a stream's
     * disconnect cancel, which waits in a bounded queue). It acts only while
     * {@code turn} is still the turn of the conversation on this node, and then
     * touches nothing in the store's conversation state: no pending approval, no
     * other node, no state compare-and-set a later turn could own. The flagged turn
     * settles its own state as it unwinds (a say turn through
     * {@code ConversationStepRunner.settleCancelledTurn}, a resume through its
     * cancelled-resume settle); what is left here is raising the flag (idempotent)
     * and withdrawing queued self-continuations.
     * <p>
     * The withdrawal waits (bounded) for a continuation the turn decided before the
     * flag to be stored, and then depends on whether this node still holds the
     * conversation's lease. While it does, no other node can — a holder that cannot
     * renew counts its lease lost before the lease store would let another node
     * take it over (KvLeaseManager) — so every continuation of the conversation is
     * withdrawn, by conversation, in the shared schedule store. Once the lease is
     * lost, another node may already run a later turn and have stored and armed
     * that turn's continuation, which a withdrawal by conversation would delete:
     * then only the decision this turn holds is withdrawn, by its id
     * ({@code ConversationContinuations#disarmDecision}) — the one it stored, or
     * the one it was loaded with — and a newer one stays. The lease is read after
     * the wait, under the same per-conversation lock as the withdrawal.
     *
     * @return {@link IConversationService.CancelOutcome#NOTHING_TO_CANCEL} once the
     *         turn no longer runs here
     * @throws ResourceStoreException
     *             when the withdrawal failed: the flag is raised, but a decision
     *             the turn already stored may still be armed by the recovery sweep,
     *             so the cancel is not confirmed — as on the other cancel paths
     */
    public IConversationService.CancelOutcome cancelLocalTurn(String conversationId, Object turn, String cancelledBy)
            throws ResourceStoreException {
        if (turn == null || conversationId == null) {
            return IConversationService.CancelOutcome.NOTHING_TO_CANCEL;
        }
        var acted = new AtomicBoolean();
        var withdrawalFailed = new AtomicBoolean();
        // The identity check, the flag and the withdrawal run under the map's lock for
        // this conversation: while they do, the turn cannot be unregistered and no
        // later
        // turn can register (registration comes before a turn's body, and so before it
        // arms a continuation). The withdrawal therefore cannot delete a continuation a
        // later turn armed after the check. A cancelled turn never arms one itself
        // (ConversationContinuations.armIfDecided), so what it withdraws is older.
        inFlightConversations.computeIfPresent(conversationId, (id, inFlightMemory) -> {
            if (inFlightMemory == turn) {
                inFlightMemory.setCancelled(true);
                // The turn may be storing a continuation it decided before the flag went
                // up: wait for that write (bounded), so the withdrawal finds it. A turn
                // that decides after the flag stores none. The turn takes no lock of
                // this map while it writes, and the wait is bounded either way.
                boolean settled = ConversationService.awaitContinuationCommit(inFlightMemory);
                // Read after the wait: a lease lost during it may already have a successor
                // that stored its own decision. Then only this turn's decision goes.
                int withdrawn = inFlightMemory.isLeaseLost()
                        ? conversationService.disarmOwnDecision(id, inFlightMemory)
                        : conversationService.disarmContinuations(id);
                if (withdrawn == ConversationContinuations.WITHDRAWAL_FAILED || !settled) {
                    // Thrown once the map's lock is released: a checked exception cannot
                    // leave the lambda. A turn still writing may store a decision this
                    // withdrawal could not see: not a confirmed cancel either.
                    withdrawalFailed.set(true);
                }
                acted.set(true);
            }
            return inFlightMemory;
        });
        if (!acted.get()) {
            // The resume may have ended without being stored, with its pause still to be
            // settled on this node: the cancel then decides how. It stored nothing, so it
            // holds no continuation to withdraw.
            return cancelOwedPause(conversationId, turn)
                    ? IConversationService.CancelOutcome.CANCELLED
                    : IConversationService.CancelOutcome.NOTHING_TO_CANCEL;
        }
        if (withdrawalFailed.get()) {
            throw new ResourceStoreException("The pending continuation of the conversation could not be withdrawn");
        }
        LOGGER.infof("Signalled in-flight cancellation of conversation %s (%s)", sanitize(conversationId), cancelledBy);
        return IConversationService.CancelOutcome.CANCELLED;
    }

    /**
     * The approver's cancel: the {@code AWAITING_HUMAN} compare-and-set alone. No
     * in-flight signal, no {@code IN_PROGRESS} transition — so a resume that lands
     * between the caller's authorization and this call leaves nothing for the
     * approver to stop, and the CAS simply fails (L9 of the 2026-10-15 security
     * review, review thread on the read-then-cancel race).
     */
    public IConversationService.CancelOutcome cancelPausedConversation(String conversationId, String cancelledBy)
            throws ResourceStoreException {
        return cancel(conversationId, ControlSignal.CANCEL_GRACEFUL, cancelledBy, true, null);
    }

    /**
     * {@link #cancelPausedConversation(String, String)} bound to one pause: the
     * cancel applies only while the conversation is still paused on the pause that
     * started at {@code pauseId} ({@link HitlDecision#pauseIdOf}). For the system's
     * own cancels — an ABORT timeout, the pending-approval retention sweep — that
     * were decided for a specific pause and may be applied late: a timeout claimed
     * before an approver resumed must neither stop the resumed turn nor abort the
     * next pause. A {@code null} pauseId binds to nothing (the unbound cancel).
     *
     * @return {@link IConversationService.CancelOutcome#NOTHING_TO_CANCEL} as well
     *         when the conversation is paused on a different pause
     * @throws ResourceStoreException
     *             also when the pause could not be read — nothing is cancelled
     *             then, so a timeout can retry
     */
    public IConversationService.CancelOutcome cancelPausedConversation(String conversationId, String cancelledBy, String pauseId)
            throws ResourceStoreException {
        return cancel(conversationId, ControlSignal.CANCEL_GRACEFUL, cancelledBy, true, isNullOrEmpty(pauseId) ? null : pauseId.trim());
    }

    private IConversationService.CancelOutcome cancel(String conversationId, ControlSignal mode, String cancelledBy, boolean pausedOnly,
                                                      String expectedPauseId)
            throws ResourceStoreException {
        ConversationState currentState;
        try {
            currentState = conversationMemoryStore.getConversationState(conversationId);
        } catch (OrgSecurityException e) {
            // A refused caller cancels nothing.
            throw e;
        } catch (RuntimeException e) {
            // Not confirmed, but a turn of this node must not go on, or get its pause
            // back, because the store could not be asked.
            var running = pausedOnly ? null : inFlightConversations.get(conversationId);
            if (running != null) {
                running.setCancelled(true);
            } else if (!pausedOnly) {
                cancelOwedPause(conversationId, null);
            }
            throw e;
        }
        if (currentState == null) {
            return IConversationService.CancelOutcome.NOT_FOUND;
        }

        // #2: signal an in-flight execution on this pod. The pipeline checks the
        // flag at task boundaries and stops before the next lifecycle task.
        // CANCEL_IMMEDIATE currently degrades to graceful semantics on the
        // regular surface (no per-conversation future handle to interrupt).
        // A paused-only cancel never signals: an executing turn is not its to stop.
        var inFlightMemory = pausedOnly ? null : inFlightConversations.get(conversationId);
        // Whether a signalled turn is past the write of a continuation it decided
        // before the flag went up (ConversationService#awaitContinuationCommit): only
        // then does the withdrawal below see every decision the turn stores.
        boolean commitSettled = true;
        if (inFlightMemory != null) {
            inFlightMemory.setCancelled(true);
            commitSettled = ConversationService.awaitContinuationCommit(inFlightMemory);
            LOGGER.infof("Signalled in-flight cancellation (%s) for conversation %s", mode, sanitize(conversationId));
        } else if (!pausedOnly) {
            // Should the compare-and-sets below fail, the settlement this node still owes
            // records the cancel instead of reopening the pause.
            cancelOwedPause(conversationId, null);
        }
        // Cluster mode: the turn may be running on another node (the lease holder) —
        // ask that node to signal it. Always false on a single node.
        var remote = !pausedOnly && inFlightMemory == null ? conversationService.signalRemoteInFlightForCancel(conversationId) : null;
        boolean remoteSignalled = remote != null && remote.signalled();
        if (remote != null) {
            // Signalled: whether that turn is past its write. Not signalled: settled,
            // unless the node holding the conversation did not answer at all — then a
            // turn may be running there, about to store a decision, and nothing here
            // is confirmed (InFlightSignal.UNANSWERED).
            commitSettled = remote.settled();
        }

        if (expectedPauseId != null && currentState == ConversationState.AWAITING_HUMAN && !isCurrentPause(conversationId, expectedPauseId)) {
            // Paused, but on another pause than the one this cancel was decided for.
            return IConversationService.CancelOutcome.NOTHING_TO_CANCEL;
        }
        boolean pauseCancelled = conversationMemoryStore.compareAndSetState(conversationId,
                ConversationState.AWAITING_HUMAN, ConversationState.EXECUTION_INTERRUPTED);
        if (pauseCancelled && expectedPauseId != null) {
            boolean samePause;
            try {
                samePause = isCurrentPause(conversationId, expectedPauseId);
            } catch (ResourceStoreException e) {
                putPauseBack(conversationId);
                throw e;
            }
            if (!samePause) {
                // The pause changed between the check and the compare-and-set (resumed
                // and paused again): the CAS consumed a pause this cancel was not decided
                // for. Put it back before anything else — schedule, audit, bookmark — is
                // touched.
                putPauseBack(conversationId);
                LOGGER.infof("Pause-bound cancel of conversation %s skipped: it names a pause that is no longer current",
                        sanitize(conversationId));
                return IConversationService.CancelOutcome.NOTHING_TO_CANCEL;
            }
        }
        boolean changed = pauseCancelled;
        if (!changed && !pausedOnly) {
            changed = conversationMemoryStore.compareAndSetState(conversationId,
                    ConversationState.IN_PROGRESS, ConversationState.EXECUTION_INTERRUPTED);
        }
        if (changed) {
            // MAJOR-3: drop the stale HITL timeout schedule — but only once a state
            // transition went through. Deleting it first meant a cancel whose CAS
            // failed (a store error) left the pause in place with no timeout at all:
            // a timeout ABORT that could not be applied was re-armed onto a row that
            // no longer existed. And when neither CAS matched there is nothing of
            // ours to clean up — deleting by name then could take the schedule of a
            // pause that started a moment later. A row left behind for an already
            // finished pause is harmless: its fire finds nothing awaiting a decision
            // and completes.
            deleteHitlTimeoutSchedule(conversationId);
            // A withdrawal that failed leaves a decision the recovery sweep could arm once
            // the conversation is READY again (an admin reset): the cancel is not
            // confirmed, as in the branches below — but only after the audit, the
            // notification and the bookmark, which this state change already owes.
            boolean withdrawalFailed = !pausedOnly
                    && withdrawContinuations(conversationId, inFlightMemory) == ConversationContinuations.WITHDRAWAL_FAILED;
            conversationService.cacheConversationState(conversationId, ConversationState.EXECUTION_INTERRUPTED);
            if (pauseCancelled) {
                // A pending human approval was terminally resolved outside resume:
                // audit the cancellation (EU AI Act — cancels are decisions too), G5
                // notify channel observers with a null verdict + terminal snapshot so
                // the originating surface (Slack, …) renders the outcome, then remove
                // the stale bookmark (it would otherwise round-trip forever and
                // confuse approval-status + crash recovery). The event is fired BEFORE
                // the bookmark clear so any observer that inspects the reason still
                // sees it, and the snapshot already carries the terminal state.
                auditHitlCancellation(conversationId, mode, cancelledBy);
                fireHitlResumeCompletedTerminal(conversationId, cancelledBy);
                try {
                    conversationMemoryStore.clearHitlBookmark(conversationId);
                } catch (Exception e) {
                    LOGGER.warnf("Failed to clear HITL bookmark on cancel of %s: %s", conversationId, e.getMessage());
                }
            }
            if (withdrawalFailed) {
                throw new ResourceStoreException("The pending continuation of the conversation could not be withdrawn");
            }
            if (!commitSettled) {
                // As below: the signalled turn was still writing a continuation it decided
                // before the signal, past the wait, so the withdrawal may have run before
                // that decision was stored. The state change stands; the cancel is not
                // confirmed, and a repeat finds the decision stored and withdraws it. Or
                // the node holding the conversation did not answer the signal at all.
                throw new ResourceStoreException(inFlightMemory == null && !remoteSignalled
                        ? "The node holding the conversation did not answer the cancel; the cancel could not be confirmed"
                        : "The running turn was still storing its continuation; the cancel could not be confirmed");
            }
            return IConversationService.CancelOutcome.CANCELLED;
        }
        if (inFlightMemory != null || remoteSignalled) {
            // Nothing persisted to flip, but a running pipeline was signalled —
            // it will stop at the next task boundary and persist its own state.
            // A cancelled job must not start its next turn either. The turn may have
            // settled READY already and still be registered — committed, its arm
            // attempted — so the signal no longer reaches its decision: a withdrawal
            // that failed leaves a decision the recovery sweep could arm, and the
            // cancel is not confirmed, exactly as between two turns.
            if (!pausedOnly && withdrawContinuations(conversationId, inFlightMemory) == ConversationContinuations.WITHDRAWAL_FAILED) {
                throw new ResourceStoreException("The pending continuation of the conversation could not be withdrawn");
            }
            if (!commitSettled) {
                // The turn was still writing a continuation it decided before the signal,
                // past the wait: the withdrawal may have run before that decision was
                // stored, and the recovery sweep could arm it. Not confirmed; a repeat
                // finds the decision stored and withdraws it.
                throw new ResourceStoreException("The running turn was still storing its continuation; the cancel could not be confirmed");
            }
            return IConversationService.CancelOutcome.CANCELLED;
        }
        // Between two turns of a self-continuing job nothing runs and nothing is
        // paused, but the job is still live: its next turn is queued. Withdrawing it
        // is what cancelling that job means. Never on the approver's paused-only
        // cancel, which may stop a pending approval and nothing else.
        if (!pausedOnly) {
            int withdrawn = withdrawContinuations(conversationId, inFlightMemory);
            if (withdrawn == ConversationContinuations.WITHDRAWAL_FAILED) {
                // The stored decision is still there (the conversation stays READY, so
                // the recovery sweep could arm the job again), or a schedule that can
                // still fire could not be deleted. Not a cancel to confirm — the caller
                // retries.
                throw new ResourceStoreException("The pending continuation of the conversation could not be withdrawn");
            }
            if (!commitSettled) {
                // The node holding the conversation did not answer the signal: a turn may
                // be running there and store a decision after this withdrawal. Neither
                // CANCELLED nor "nothing to cancel" can be confirmed; a repeat reaches
                // that node or finds it gone, and withdraws what it stored.
                throw new ResourceStoreException(
                        "The node holding the conversation did not answer the cancel; the cancel could not be confirmed");
            }
            if (withdrawn > 0) {
                return IConversationService.CancelOutcome.CANCELLED;
            }
        }
        // READY / ENDED / ERROR / EXECUTION_INTERRUPTED: nothing paused, nothing
        // running. Use endConversation to close a READY conversation.
        return IConversationService.CancelOutcome.NOTHING_TO_CANCEL;
    }

    /**
     * Withdraws the conversation's continuations for a cancel, then stops a
     * continuation turn that registered on this node after the cancel had looked
     * for a running turn, and so was never signalled. Only a turn whose own
     * continuation the withdrawal covers is stopped
     * ({@link IConversationMemory#isContinuationWithdrawn}): a user's turn, or a
     * job started after this cancel, runs on.
     *
     * @param signalled
     *            the turn the cancel already signalled, or {@code null}
     * @return as {@link ConversationService#disarmContinuations}; at least 1 when a
     *         turn was stopped here
     */
    private int withdrawContinuations(String conversationId, IConversationMemory signalled) {
        int withdrawn = conversationService.disarmContinuations(conversationId);
        if (withdrawn == ConversationContinuations.WITHDRAWAL_FAILED) {
            return withdrawn;
        }
        IConversationMemory running = inFlightConversations.get(conversationId);
        if (running == null || running == signalled || !running.isContinuationWithdrawn()) {
            return withdrawn;
        }
        running.setCancelled(true);
        LOGGER.infof("Signalled a continuation turn of conversation %s that started while it was being cancelled",
                sanitize(conversationId));
        return Math.max(1, withdrawn);
    }

    /**
     * Releases a turn's continuation commit lock if this thread still holds it —
     * once, whichever of the write's callback and the turn's {@code finally} comes
     * first.
     */
    private static void releaseCommitLock(ReentrantLock commitLock) {
        if (commitLock.isHeldByCurrentThread()) {
            commitLock.unlock();
        }
    }

    /**
     * Whether the conversation's stored pause is the one that started at
     * {@code pauseId}. A conversation that is gone counts as a different pause; a
     * snapshot that cannot be read throws, so a bound cancel does nothing rather
     * than risk the wrong pause, and a timeout retries.
     */
    private boolean isCurrentPause(String conversationId, String pauseId) throws ResourceStoreException {
        try {
            var snapshot = conversationMemoryStore.loadConversationMemorySnapshot(conversationId);
            return snapshot != null && pauseId.equals(HitlDecision.pauseIdOf(snapshot.getHitlPausedAt()));
        } catch (ResourceNotFoundException e) {
            return false;
        } catch (ResourceStoreException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new ResourceStoreException("Could not read the pause of conversation " + conversationId, e);
        }
    }

    /** Undoes a pause-bound cancel's compare-and-set that took the wrong pause. */
    private void putPauseBack(String conversationId) throws ResourceStoreException {
        if (conversationMemoryStore.compareAndSetState(conversationId, ConversationState.EXECUTION_INTERRUPTED, ConversationState.AWAITING_HUMAN)) {
            conversationService.cacheConversationState(conversationId, ConversationState.AWAITING_HUMAN);
        }
    }

    /**
     * Sentinel for the DELIBERATE agent-not-deployed resume rejection, which has
     * already restored the pause + dropped the in-flight entry before throwing.
     * Being an {@link IllegalStateException} it still maps to REST 409, but its
     * distinct type lets the resume catch re-throw it WITHOUT a second (double)
     * restore, while any OTHER IllegalStateException (e.g. one bubbling out of
     * continueConversation) falls through to the restore-and-wrap path (review
     * carve-out narrowing).
     */
    static final class AgentNotDeployedForResumeException extends IllegalStateException {
        AgentNotDeployedForResumeException(String message) {
            super(message);
        }
    }

    /**
     * A person's decision on a tool-call pause that requires a {@code pauseId}
     * named none — see {@link HitlPauseIdPolicy}. An
     * {@link IllegalArgumentException}, so REST and MCP answer 400 /
     * {@code BAD_REQUEST}; the pause is restored before it is thrown.
     */
    static final class PauseIdRequiredException extends IllegalArgumentException {
        PauseIdRequiredException(String message) {
            super(message);
        }
    }

    /**
     * A decision's {@code toolDecisions} refused on the snapshot the resume runs
     * (after the CAS) — see {@link #validateToolDecisions}. Carries the refusal's
     * message unchanged; an {@link IllegalArgumentException}, so REST and MCP
     * answer 400 / {@code BAD_REQUEST}; the pause is restored before it is thrown.
     */
    static final class ToolDecisionRefusedException extends IllegalArgumentException {
        ToolDecisionRefusedException(IllegalArgumentException refusal) {
            super(refusal.getMessage(), refusal);
        }
    }

    /**
     * Whether the current pause requires its decisions to name it: a tool-call
     * pause, with {@code requirePauseId} on its effective tool-approval config or
     * deployment-wide.
     */
    static boolean pauseIdRequired(ConversationMemorySnapshot snapshot) {
        if (!ConversationPauseException.PauseOrigin.TOOL_CALL.name().equals(snapshot.getHitlPauseType())) {
            return false;
        }
        PendingToolCallBatch batch = snapshot.getHitlPendingToolCalls();
        return HitlPauseIdPolicy.requiredDeploymentWide()
                || (batch != null && ToolApprovalsConfig.pauseIdRequired(batch.getEffectiveToolApprovals()));
    }

    /**
     * Refuse a decision that names a pause other than the one that started at
     * {@code currentPausedAt} — see {@code HitlDecision#pauseId}.
     */
    private static void requireDecisionMatchesPause(String conversationId, HitlDecision decision, Instant currentPausedAt) {
        if (!decision.appliesToPause(currentPausedAt)) {
            throw pauseMismatch(conversationId);
        }
    }

    /**
     * Refuse a decision that names a plan other than the pause's — the pre-CAS half
     * of {@link HitlPlanBinding#check}. A decision without a hash is not judged
     * here: strict binding needs the agent configuration, read once the resume is
     * committed to the snapshot.
     */
    private static void requireDecisionMatchesPlan(String conversationId, HitlDecision decision, String committedPlanHash) {
        try {
            HitlPlanBinding.check(conversationId, decision, committedPlanHash, () -> false);
        } catch (HitlPlanBinding.PlanMismatch mismatch) {
            throw new IConversationService.PlanMismatchException(mismatch.getMessage());
        }
    }

    /**
     * Whether a human decision on this agent's pauses must carry the plan hash: the
     * deployment says so ({@code eddi.hitl.plan-hash.strict}), or the paused agent
     * version's {@code hitlConfig.requirePlanHash} does. A failed config read
     * counts as strict — an unknown policy must not relax a binding the agent may
     * require.
     */
    boolean planBindingStrict(String agentId, Integer agentVersion) {
        if (conversationService.planHashStrict) {
            return true;
        }
        AgentConfigLookup lookup = lookupAgentConfigPinned(agentId, agentVersion);
        if (lookup.readFailed()) {
            return true;
        }
        AgentConfiguration config = lookup.config();
        return config != null && config.getHitlConfig() != null && Boolean.TRUE.equals(config.getHitlConfig().getRequirePlanHash());
    }

    /**
     * Whether {@code snapshot} is a tool-call pause whose batch's effective
     * {@code toolApprovals.deciders} is {@code ROLE_ONLY} — one the conversation's
     * owner may not decide (the rule {@code HitlAccessGuard} applies before the
     * resume).
     */
    private static boolean ownerMayNotDecide(ConversationMemorySnapshot snapshot) {
        if (!ConversationPauseException.PauseOrigin.TOOL_CALL.name().equals(snapshot.getHitlPauseType())) {
            return false;
        }
        PendingToolCallBatch batch = snapshot.getHitlPendingToolCalls();
        return batch != null && ToolApprovalsConfig.roleOnly(batch.getEffectiveToolApprovals());
    }

    private static IConversationService.PauseMismatchException pauseMismatch(String conversationId) {
        LOGGER.infof("Refusing a HITL decision for conversation %s: it names a pause that is no longer current",
                sanitize(conversationId));
        return new IConversationService.PauseMismatchException(
                "The pending approval changed since this decision was made — the conversation was resumed and has "
                        + "paused again on a different request. Review the current request and decide again.");
    }

    /**
     * Resumes a conversation paused {@code AWAITING_HUMAN} with the human's (or the
     * timeout policy's) decision. {@code handler} may be {@code null} for an
     * internally driven resume that has no client to answer.
     */
    public void resumeConversation(String conversationId,
                                   HitlDecision decision,
                                   ConversationResponseHandler handler)
            throws ResourceStoreException, ResourceNotFoundException {
        resumeConversation(conversationId, decision, handler, false, true, List.of());
    }

    /**
     * As above, with the snapshot flags {@code say} takes: the handler receives the
     * resumed turn rendered through the same
     * {@code convertSimpleConversationMemorySnapshot} call a say turn uses.
     */
    public void resumeConversation(String conversationId,
                                   HitlDecision decision,
                                   ConversationResponseHandler handler,
                                   Boolean returnDetailed,
                                   Boolean returnCurrentStepOnly,
                                   List<String> returningFields)
            throws ResourceStoreException, ResourceNotFoundException {
        doResume(conversationId, decision, handler, returnDetailed, returnCurrentStepOnly, returningFields, null);
    }

    /**
     * The streamed resume: the same validation, commit and turn as
     * {@link #resumeConversation(String, HitlDecision, ConversationResponseHandler, Boolean, Boolean, List)},
     * with the resumed turn's events routed to {@code streaming}. Refusals throw
     * before {@code streaming} has been touched.
     */
    public void resumeConversationStreaming(String conversationId,
                                            HitlDecision decision,
                                            IConversationService.StreamingResponseHandler streaming,
                                            Boolean returnDetailed,
                                            Boolean returnCurrentStepOnly,
                                            List<String> returningFields)
            throws ResourceStoreException, ResourceNotFoundException {
        if (streaming == null) {
            throw new IllegalArgumentException("a streaming resume needs a handler");
        }
        // The turn's completion reaches the stream through the same delivery points a
        // plain reply handler uses (settled, re-paused after persist, skipped); only
        // the failure paths differ and are routed to onError below.
        ConversationResponseHandler adapter = new ConversationResponseHandler() {
            @Override
            public void onComplete(SimpleConversationMemorySnapshot snapshot) {
                streaming.onComplete(snapshot);
            }

            @Override
            public void onSkipped(SimpleConversationMemorySnapshot snapshot) {
                streaming.onSkipped(snapshot);
            }
        };
        doResume(conversationId, decision, adapter, returnDetailed, returnCurrentStepOnly, returningFields, streaming);
    }

    private void doResume(String conversationId,
                          HitlDecision decision,
                          ConversationResponseHandler handler,
                          Boolean returnDetailed,
                          Boolean returnCurrentStepOnly,
                          List<String> returningFields,
                          IConversationService.StreamingResponseHandler streaming)
            throws ResourceStoreException, ResourceNotFoundException {
        // See resumeConversation's @throws IllegalArgumentException javadoc
        // (IConversationService) for why this is checked here rather than trusted
        // from each caller.
        if (decision == null || decision.getVerdict() == null) {
            throw new IllegalArgumentException("decision.verdict is required (APPROVED or REJECTED)");
        }
        // B3: a resume enqueues a FULL turn through the same coordinator the shutdown
        // drain is waiting on, so admitting one during the drain both extends the
        // drain and risks the turn being SIGKILLed halfway. Rejected here, BEFORE the
        // AWAITING_HUMAN->IN_PROGRESS CAS, so there is no state to roll back: the
        // conversation stays paused and the approval can be resumed on another node
        // (or after the restart) with nothing lost.
        conversationService.rejectIfShuttingDown();
        // #7: distinguish "unknown conversation" (404) from "wrong state" (409)
        // — compareAndSetState returns false for both.
        if (conversationMemoryStore.getConversationState(conversationId) == null) {
            throw new ResourceNotFoundException("Conversation not found: " + conversationId);
        }
        // Task 7: per-tool-call verdicts (toolDecisions) MUST be validated BEFORE the
        // AWAITING_HUMAN->IN_PROGRESS CAS below — a malformed body must never consume
        // the pause (mirrors GroupConversationService#resumeDiscussion's
        // validate-before-mutate precedent for taskApprovals: IllegalArgumentException
        // maps to REST 400 at the adapter). This is the ONLY pre-CAS snapshot read on
        // this path (the 404 check above uses the cheaper getConversationState), and
        // it is skipped entirely when toolDecisions is absent so the overwhelmingly
        // common plain-verdict resume incurs no extra load.
        boolean hasToolDecisions = decision.getToolDecisions() != null && !decision.getToolDecisions().isEmpty();
        boolean namesPause = decision.getPauseId() != null && !decision.getPauseId().isBlank();
        boolean hasResumeContext = decision.getContext() != null && !decision.getContext().isEmpty();
        boolean hasReviewFields = HitlDecisionValidator.hasReviewFields(decision);
        HitlPlanBinding.requireWellFormed(decision);
        boolean namesPlan = decision.namesPlan();
        if (hasToolDecisions || namesPause || namesPlan || hasResumeContext || hasReviewFields) {
            var preCasSnapshot = conversationMemoryStore.loadConversationMemorySnapshot(conversationId);
            if (preCasSnapshot != null) {
                // A decision made for an earlier pause must not consume this one.
                // Checked before the CAS so the common stale-card case never even
                // flickers the state; re-checked after it against the snapshot the
                // resume actually runs on, which closes the window in between.
                // Only while paused: a conversation that is no longer AWAITING_HUMAN
                // has no current pause to compare with (its bookmark is stale or
                // cleared), and the CAS below reports that state conflict (409 naming
                // the state) — "pause changed" would misdescribe it.
                if (preCasSnapshot.getConversationState() == ConversationState.AWAITING_HUMAN) {
                    requireDecisionMatchesPause(conversationId, decision, preCasSnapshot.getHitlPausedAt());
                    // A decision for another plan is refused before the CAS too; the
                    // authoritative check (and the strict missing-hash refusal) runs
                    // again on the snapshot the resume actually executes.
                    if (namesPlan) {
                        requireDecisionMatchesPlan(conversationId, decision, preCasSnapshot.getHitlPlanHash());
                    }
                }
                if (hasToolDecisions) {
                    validateToolDecisions(decision, preCasSnapshot);
                }
                if (hasResumeContext && preCasSnapshot.getConversationState() == ConversationState.AWAITING_HUMAN) {
                    validateResumeContext(decision, preCasSnapshot);
                }
                if (hasReviewFields && preCasSnapshot.getConversationState() == ConversationState.AWAITING_HUMAN) {
                    validateReviewFields(decision, preCasSnapshot);
                }
            }
        }
        boolean claimed;
        synchronized (pauseStateLock(conversationId)) {
            // Read under the lock a cancel raises its flag under (cancelOwedPause), so no
            // cancel lands between this check and the claim that drops the owed entry.
            OwedPause unsettled = owedPauseRestores.get(conversationId);
            if (unsettled != null && unsettled.cancelRequested()) {
                // Cancelled, and only the write that says so is outstanding: a decision (an
                // expired AUTO_APPROVE timeout above all) must not run what was cancelled.
                throw new IllegalStateException("The conversation was cancelled and the cancel is still being recorded; "
                        + "the decision was not applied");
            }
            claimed = conversationMemoryStore.compareAndSetState(conversationId,
                    ConversationState.AWAITING_HUMAN, ConversationState.IN_PROGRESS);
            if (claimed) {
                // This resume owns the pause now: a restore still owed to an earlier,
                // failed resume must not pull the state from under it. Dropped in the
                // same critical section as the claim, so no retry runs in between.
                owedPauseRestores.remove(conversationId);
                // The stored IN_PROGRESS is this live resume's: the startup recovery reads
                // the mark (ConversationService#mayHaveLiveTurn) and leaves the pause alone
                // instead of "restoring a crashed resume" from under it. Raised only once
                // the claim succeeded — a refused claim must never hide a conversation that
                // really is stuck. Lowered once the resume is registered in flight, which
                // says the same from there on, or on every exit before that. (A recovery
                // pass that reads between the compare-and-set and this line is covered by
                // the re-arm of a discarded resume, rearmTimeoutOfRestoredPause.)
                markResumeClaim(conversationId);
            }
        }
        if (!claimed) {
            ConversationState current = conversationMemoryStore.getConversationState(conversationId);
            // IllegalStateException = wrong-state conflict (REST: 409);
            // ResourceStoreException = infrastructure failure (REST: 500)
            throw new IllegalStateException(
                    "Conversation is not in AWAITING_HUMAN state (current: " + current
                            + ") — it may have been resumed, cancelled, or timed out already");
        }
        try {
            conversationService.cacheConversationState(conversationId, ConversationState.IN_PROGRESS);
        } catch (RuntimeException | Error e) {
            unmarkResumeClaim(conversationId);
            throw e;
        }

        // From here on the pause's STATE has been consumed
        // (AWAITING_HUMAN->IN_PROGRESS): EVERY failure path must restore it, or the
        // approval is wedged IN_PROGRESS.
        // The timeout schedule is deliberately NOT deleted yet (see below): a failure
        // before that point — a transient snapshot-load hiccup or an undeployed agent —
        // then leaves the original finite-policy timeout armed, so it still fires on
        // time instead of silently degrading to wait-forever until the next restart.
        final IConversationMemory memory;
        final String agentId;
        final Integer agentVersion;
        final Environment environment;
        // Task 10 — capture the PRE-resume tool-pause identity BEFORE the async resume
        // mutates the live memory. Used for (a) the argsDigest audit detail (the batch
        // the human/timeout decision applies to) and (b) the no-progress guard's
        // same-turn same-fingerprint comparison in onComplete.
        final boolean prePauseWasToolCall;
        final String prePauseFingerprint;
        final int prePauseAutoApproveCount;
        // The pending batch the DECISION applies to — captured here so the audit reads
        // it deterministically even though the async resume may mutate the live memory.
        final PendingToolCallBatch prePauseBatch;
        // The id of the pause this decision settles - what a resume stream announces.
        final String settledPauseId;
        // The pause as it was, for the decision's audit entry: when it began, its
        // timeout policy and, for a RULE pause, the draft an edit replaces.
        final HitlDecisionRecords.RegularPause prePauseFacts;
        try {
            var snapshot = conversationMemoryStore.loadConversationMemorySnapshot(conversationId);
            if (snapshot == null) {
                throw new ResourceNotFoundException("Conversation not found: " + conversationId);
            }
            // Wave 0, F6: refuse/migrate before anything else reads a bookmark
            // field. A refusal here (IllegalStateException) falls into the catch
            // (Exception e) below, which restores the pause exactly like any other
            // pre-conversion failure on this path.
            snapshot = ConversationSchemaMigrations.prepareForResume(snapshot);
            if (!decision.appliesToPause(snapshot.getHitlPausedAt())) {
                // Lost the race the pre-CAS check narrows: the pause changed between
                // that read and the CAS. The CAS consumed THIS (different) pause, so
                // put it back untouched — its timeout schedule is still armed, since
                // the delete happens only once the resume is committed below.
                restorePauseAfterFailedResume(conversationId, null, false);
                throw pauseMismatch(conversationId);
            }
            // An owner (neither admin nor approver) was admitted by HitlAccessGuard after
            // it checked one pause; a decision without a pauseId could still commit a
            // newer one here, which that check never saw. Refuse it and put the pause
            // back: the owner's retry passes the guard again, against this pause.
            if (!decision.ownerCheckAppliesTo(snapshot.getHitlPausedAt())) {
                restorePauseAfterFailedResume(conversationId, null, false);
                throw pauseMismatch(conversationId);
            }
            // Defence in depth for the same rule: an owner never decides a tool-call
            // pause whose effective toolApprovals.deciders is ROLE_ONLY, judged on the
            // pause this resume commits.
            if (decision.isOwnerBound() && ownerMayNotDecide(snapshot)) {
                LOGGER.infof("Owner decision on tool-call pause of conversation %s refused at commit: deciders=ROLE_ONLY",
                        sanitize(conversationId));
                restorePauseAfterFailedResume(conversationId, null, false);
                throw new ForbiddenException("Access denied: this agent's tool calls are approved by an approver or an "
                        + "administrator, not by the conversation's owner");
            }
            // requirePauseId (agent toolApprovals or eddi.hitl.require-pause-id): a
            // person's decision on a tool-call pause must name it, or it would land on
            // whatever request is pending now. Checked on the snapshot the resume runs
            // on; the pause is put back untouched, as for a mismatch.
            if (HitlPauseIdPolicy.refuses(decision, pauseIdRequired(snapshot))) {
                restorePauseAfterFailedResume(conversationId, null, false);
                throw new PauseIdRequiredException(HitlPauseIdPolicy.message());
            }
            // The per-call decisions were validated before the CAS, against the batch read
            // then. A decision without a pauseId can still land on a newer pause whose
            // batch reuses a call id (the ids are the provider's), so validate them again
            // against the batch this resume executes: its allowArgumentAmendments, its
            // truncated and mandatory calls. The pause is put back untouched, as above.
            if (hasToolDecisions) {
                try {
                    validateToolDecisions(decision, snapshot);
                } catch (IllegalArgumentException invalid) {
                    restorePauseAfterFailedResume(conversationId, null, false);
                    throw new ToolDecisionRefusedException(invalid);
                }
            }
            // Plan binding (HitlPlanHash): a decision for another plan, or a human
            // decision without one under strict binding, is refused here, on the
            // snapshot this resume runs. The pause is put back untouched (its timeout
            // schedule is still armed), exactly as for a changed pause.
            final String committedPlanHash = snapshot.getHitlPlanHash();
            final HitlPlanBinding.Outcome planOutcome;
            final String agentIdForStrict = snapshot.getAgentId();
            final Integer agentVersionForStrict = snapshot.getAgentVersion();
            try {
                planOutcome = HitlPlanBinding.check(conversationId, decision, committedPlanHash,
                        () -> planBindingStrict(agentIdForStrict, agentVersionForStrict));
            } catch (HitlPlanBinding.PlanMismatch mismatch) {
                restorePauseAfterFailedResume(conversationId, null, false);
                throw new IConversationService.PlanMismatchException(mismatch.getMessage());
            } catch (HitlPlanBinding.PlanHashRequired planHashRequired) {
                restorePauseAfterFailedResume(conversationId, null, false);
                throw planHashRequired;
            }
            // GDPR Art. 18 — the same admission rule as start and say. A resume runs the
            // rest of the turn (tools, a model call, a rejection-note revision) for the
            // conversation's OWNER, so an owner whose processing an administrator has
            // restricted must not get it through the approval door. Checked against the
            // persisted owner, before anything runs; the pause is put back untouched (its
            // timeout is still armed) so the approval can be decided once the restriction
            // is lifted. A restriction that cannot be read fails closed through the
            // catch below, which restores the pause as well.
            if (snapshot.getUserId() != null && conversationService.isProcessingRestricted(snapshot.getUserId())) {
                restorePauseAfterFailedResume(conversationId, null, false);
                throw new ProcessingRestrictedException("Processing is restricted for this user (GDPR Art. 18)");
            }
            // Mandatory approvals (MandatoryApprovalRule): a decision that approves a call
            // a rule gated must come from an approver that call's ApproverRule accepts —
            // for consent, the conversation's verified user or an administrator with a
            // reason. Checked on the snapshot this resume runs, before anything runs; a
            // refusal puts the pause back untouched, so the call stays pending for
            // someone who may decide it. Rejections are never refused.
            try {
                var byCall = MandatoryApproverCheck.enforceByCall(snapshot.getHitlPendingToolCalls(), decision,
                        callerIdentityContext.captureOrCurrent(), snapshot.getUserId(), snapshot.getResolutionProvenance());
                decision.setMandatoryApprovalsByCallId(byCall);
                decision.setMandatoryApproval(MandatoryApproverCheck.strictest(snapshot.getHitlPendingToolCalls(), byCall));
            } catch (MandatoryApprovalRefusedException refused) {
                LOGGER.infof("Refused a decision on conversation %s: it approves a call that needs a mandatory approval its "
                        + "approver cannot give (%s); the pause is untouched", sanitize(conversationId), refused.getMessage());
                restorePauseAfterFailedResume(conversationId, null, false);
                throw refused;
            }
            logAdminOnBehalf(conversationId, decision);
            memory = convertConversationMemorySnapshot(snapshot);
            memory.setConversationState(ConversationState.AWAITING_HUMAN);
            // Execution side of the binding: re-derive the hash from the plan this
            // resume is about to run and refuse when it is not the committed one —
            // whatever changed the stored plan after the pause, the approval was not
            // given for it.
            if (!HitlPlanBinding.verifies(committedPlanHash, HitlPlanHash.forPause(memory))) {
                LOGGER.warnf("hitl.plan.changed: the stored plan of the pause of conversation %s no longer matches the hash it was "
                        + "committed with — refusing the decision; nothing was run", sanitize(conversationId));
                restorePauseAfterFailedResume(conversationId, null, false);
                throw new IConversationService.PlanMismatchException("The pending approval's plan no longer matches the plan it was "
                        + "committed with — nothing was run. Cancel the conversation or contact an administrator.");
            }
            decision.bindPlan(committedPlanHash, planOutcome.name());
            agentId = snapshot.getAgentId();
            agentVersion = snapshot.getAgentVersion();
            environment = snapshot.getEnvironment();
            settledPauseId = HitlDecision.pauseIdOf(snapshot.getHitlPausedAt());
            prePauseWasToolCall = ConversationPauseException.PauseOrigin.TOOL_CALL.name().equals(memory.getHitlPauseType());
            prePauseBatch = memory.getHitlPendingToolCalls();
            prePauseFingerprint = prePauseBatch != null ? prePauseBatch.getFingerprint() : null;
            prePauseAutoApproveCount = prePauseBatch != null ? prePauseBatch.getAutoApproveCount() : 0;
            prePauseFacts = new HitlDecisionRecords.RegularPause(snapshot.getHitlPausedAt(),
                    snapshot.getHitlTimeoutPolicy() != null ? snapshot.getHitlTimeoutPolicy().name() : null, ruleDraftOf(memory));
        } catch (ResourceNotFoundException | IConversationService.PauseMismatchException | ProcessingRestrictedException
                | PauseIdRequiredException | ToolDecisionRefusedException | HitlPlanBinding.PlanHashRequired
                | MandatoryApprovalRefusedException | ForbiddenException e) {
            unmarkResumeClaim(conversationId);
            throw e; // genuinely deleted, or already restored above
        } catch (Exception e) {
            // transient store failure loading the snapshot — restore the pause. No
            // re-arm needed: the timeout schedule is deleted only after this load
            // succeeds, so it is still armed here and the finite policy still fires.
            try {
                restorePauseAfterFailedResume(conversationId, null, false);
            } finally {
                unmarkResumeClaim(conversationId);
            }
            throw new ResourceStoreException("Failed to load conversation for resume: " + e.getLocalizedMessage(), e);
        } catch (Error e) {
            // Not an Exception, so none of the paths above: the claim mark must not
            // outlive this resume, or mayHaveLiveTurn reports it busy until a restart.
            unmarkResumeClaim(conversationId);
            throw e;
        }

        // #3: register the live memory IMMEDIATELY after the CAS so a concurrent
        // cancel can signal this resume before its callable starts. Removed in
        // guardedResume's finally, or in the failure paths below. From here on the
        // in-flight entry tells the startup recovery that this resume is alive.
        inFlightConversations.put(conversationId, memory);
        unmarkResumeClaim(conversationId);

        try {
            IAgent agent = conversationService.getAgent(environment, agentId, agentVersion);
            if (agent == null) {
                // #7: a transient deployment issue must not destroy the pending
                // approval — restore the pause instead of flipping to ERROR. No
                // re-arm needed: the delete happens only below (after this check), so
                // the original timeout schedule is still armed and the finite policy
                // continues to fire on time; redeploy + retry works either way.
                inFlightConversations.remove(conversationId, memory);
                restorePauseAfterFailedResume(conversationId, memory, false);
                throw new AgentNotDeployedForResumeException("Agent not deployed for resume (agentId=" + agentId + ", version=" + agentVersion
                        + ") — the conversation remains AWAITING_HUMAN; redeploy the agent and retry");
            }

            // MAJOR-3: now that the snapshot has loaded and the agent is confirmed
            // deployed — i.e. we are committed to executing the resume — disarm the
            // stale timeout schedule. Deferring the delete to here (rather than right
            // after the CAS) means a pre-execution failure above leaves the original
            // finite-policy timeout armed, so an AUTO_REJECT/AUTO_APPROVE/ABORT policy
            // is never silently dropped by a transient load hiccup. The AWAITING_HUMAN
            // ->IN_PROGRESS CAS already prevents the timeout from firing concurrently
            // (its own CAS would fail), so nothing races on this window.
            // The rows carry how many automatic decisions on this pause already came to
            // nothing, so the count is read before they go.
            final OwedPause owedPause = new OwedPause(conversationId, memory, settledPauseId, new PauseTimeout(agentId,
                    memory.getHitlTimeoutPolicy(), memory.getHitlApprovalTimeout(), memory.getHitlPausedAt(),
                    unappliedTimeoutDecisions(conversationId, memory.getHitlTimeoutPolicy(), settledPauseId)));
            deleteHitlTimeoutSchedule(conversationId);

            // #15/4c: Set the audit collector (same as say path) so resume
            // operations are recorded in the audit ledger.
            if (auditLedgerService.isEnabled()) {
                String envName = environment.toString();
                memory.setAuditCollector((IAuditEntryCollector.Acknowledging) entry -> auditLedgerService.submit(entry.withEnvironment(envName)));
            }

            // Carry the agent-level tool-approval config onto memory BEFORE the resumed
            // pipeline runs — parity with the say path. The resumed tool loop resolves
            // its effective gate from it, and Task 10's no-progress guard reads
            // onNoProgress / maxAutoApprovalsPerTurn from it in onComplete.
            populateToolApprovalsConfig(memory);

            // The group engine's own rejection of a member's gated call continues the
            // member's turn; anybody else's decision does not.
            memory.setDiscussionTurn(IConversationService.discussionTurnOf(handler), IConversationService.isCadenceTurn(handler));

            // A streamed resume reports the continued turn through the same sink a
            // streamed say installs, so task, tool and token events reach the client.
            if (streaming != null) {
                memory.setEventSink(ConversationService.eventSinkFor(streaming));
            }

            // Ordering contract (same as the say path, see ConversationService
            // .completeTurn): a resume that RE-PAUSES tells its client only after the
            // re-pause is persisted by resumeFinished below, with the state the store
            // holds — never "paused" while the store still reads IN_PROGRESS. Any other
            // outcome is delivered immediately, as before.
            final DeferredDelivery resumeDelivery = new DeferredDelivery();
            // The state resumeFinished committed, once it has; read by its delivery step.
            final AtomicReference<ConversationState> committedResumeState = new AtomicReference<>();
            // The one answer the waiting client gets, whichever path gives it.
            final ResumeReply reply = new ResumeReply(handler, memory, environment, returnDetailed, returnCurrentStepOnly, returningFields);
            // Cluster mode: set when the lease this resume runs under is lost (A5).
            final AtomicBoolean resumeLeaseLost = new AtomicBoolean(false);
            // Cluster mode: the resume's commit was refused by the fence (A5/A6).
            final AtomicReference<ConversationFencedException> resumeFenced = new AtomicReference<>();
            // Set when the store or the execution journal failed under this resume before
            // it could be carried out: nothing of it is stored and the pause is restored,
            // so the decision can be given again.
            final AtomicBoolean resumeNotApplied = new AtomicBoolean(false);
            // Set when the paused turn is no longer for everybody who reads its
            // discussion: it does not go on, and its pause ends.
            final AtomicBoolean notForReaders = new AtomicBoolean(false);
            // While the resumed pipeline runs, its answer waits until the pipeline has
            // returned: a state rendered before that may be one the resume never stores.
            final AtomicBoolean pipelineRunning = new AtomicBoolean(false);
            IConversation conversation = agent.continueConversation(memory,
                    conversationService.createPropertiesHandler(memory.getUserId(), agent.getUserMemoryConfig(), agent.isMemoryToolsEnabled()),
                    returnMemory -> {
                        // A streamed turn that lost the cluster lease stored nothing: the
                        // stream ends with an error, not with a done event for a turn that
                        // is not stored (as a streamed say does). Checked BEFORE meterTurnCost,
                        // as the say path does: a turn stopped by lease loss stores nothing, and
                        // the node that took the conversation over runs (and meters) it again.
                        if (streaming != null && conversationService.stoppedByLeaseLoss(conversationId, returnMemory,
                                new SimpleConversationMemorySnapshot())) {
                            reply.claim();
                            streaming.onError(new ConversationStepRunner.TurnLeaseLostException(conversationId, returnMemory.getFenceToken()));
                            return;
                        }
                        // Settle point of a resumed turn: charge what the resume added
                        // to the step's priced spend (the pre-pause part was charged
                        // when the pause settled — audit:metered_cost says how much).
                        // Runs with or without a client handler: an internally driven
                        // resume (timeout policy) spends just the same.
                        conversationService.meterTurnCost(returnMemory);
                        if (handler == null) {
                            return;
                        }
                        if (resumeLeaseLost.get() || returnMemory.isLeaseLost()) {
                            // Cluster mode (A1/A5): this node lost the lease while the resume
                            // ran. It is not stored and is dead-lettered, so its caller is told
                            // it was not applied (409) instead of getting the reply of a resume
                            // that will not exist.
                            reply.skipped(null);
                            return;
                        }
                        var memorySnapshot = convertSimpleConversationMemorySnapshot(returnMemory, returnDetailed, returnCurrentStepOnly,
                                returningFields);
                        memorySnapshot.setEnvironment(environment);
                        // Same as a say turn: a resume cancelled between its tasks ends through
                        // the stop path, so its memory says ENDED while the store will record
                        // EXECUTION_INTERRUPTED (settleCancelledResume). The caller, and the
                        // state cached below, are told what the store will hold; a conversation
                        // that really was ended keeps ENDED.
                        conversationService.reportCancelledTurnAsInterrupted(conversationId, returnMemory, memorySnapshot);
                        // Same as a say turn: a failed turn carries its reason (and with it
                        // Retry-After). No input data, so no idempotency key is recorded.
                        conversationService.recordTurnOutcome(returnMemory, memorySnapshot, null);
                        if (memorySnapshot.getConversationState() == ConversationState.AWAITING_HUMAN) {
                            reply.claim();
                            resumeDelivery.defer(committedState -> {
                                if (committedState != null) {
                                    memorySnapshot.setConversationState(committedState);
                                    conversationService.cacheConversationState(conversationId, committedState);
                                }
                                handler.onComplete(memorySnapshot);
                            });
                            return;
                        }
                        ConversationState renderedState = memorySnapshot.getConversationState();
                        Runnable answer = () -> {
                            if (reply.claim()) {
                                conversationService.cacheConversationState(conversationId, renderedState);
                                handler.onComplete(memorySnapshot);
                            }
                        };
                        if (pipelineRunning.get()) {
                            // Rendering is the last thing Conversation.resume does, so holding the
                            // answer until it has returned costs the client nothing.
                            reply.hold(renderedState, answer);
                            return;
                        }
                        answer.run();
                    });

            Map<String, String> loggingContext = contextLogger.createLoggingContext(environment, agentId, conversationId, memory.getUserId());

            // Whose credentials does the resumed turn carry? Captured here, on the
            // request thread, for the same reason as in the say path; falls back to
            // the thread binding for an internally driven resume, which has no
            // request to capture from.
            //
            // The approver's identity covers exactly what the approver saw. When the
            // approver IS the conversation's owner nothing changes hands, so the
            // whole turn runs as them, as a say would. When it is somebody else — an
            // admin or an eddi-approver deciding a user's pause — binding them for
            // the whole turn handed every later ${caller:token} call the approver's
            // token, including calls made after a RULE pause that nobody previewed.
            // So the turn runs with no caller (caller-bound calls fail closed, as on
            // a scheduled turn), and the approver is bound only around the tool calls
            // they explicitly approved — see ToolLoopResumer.
            //
            // And no credentials at all where a turn of this conversation would have
            // none: a resume started from inside a chain no author assembled, a paused
            // turn that ran withheld itself, and a member's conversation of a group
            // whose member turns run withheld (CallerTokenChainPolicy). The decision
            // then still counts and the user id is kept, but neither binding carries a
            // token, and the resumed turn runs withheld like the member turn it
            // continues. Decided here, so the audit and the ownership check below see
            // what the turn will carry, and decided again where the identities are bound
            // (bindResumeIdentities): the resume waits in the conversation's queue first,
            // and what was saved meanwhile counts. The second decision can only add
            // withholding.
            final CallerIdentity capturedIdentity = callerIdentityContext.captureOrCurrent();
            final boolean resumeWithheld = conversationService.turnRunsWithheld() || conversationService.resumeRunsWithheld(memory);
            final CallerIdentity approverIdentity = resumeWithheld && capturedIdentity != null
                    ? capturedIdentity.withoutCredentials()
                    : capturedIdentity;
            // The audit entry is written after the enqueue, while the resumed turn may
            // already run: its id is fixed now, so the turn can refer to it.
            decision.setDecisionId(HitlApprovalAudit.newDecisionId());
            final boolean approverOwnsConversation = CallerIdentityContext.isSameUser(approverIdentity, memory.getUserId());
            // A decision made by a tool call that somebody else approved - in process, or
            // through a request back into EDDI that says so - is a valid decision, but
            // that person saw the one call, not this pause: the turn it resumes carries
            // nobody's credentials, neither as its caller nor around the calls it
            // approves.
            final boolean decidedFromAnApprovedCall = callerIdentityContext.startsTurnsCallerless();
            final CallerIdentity resumeCallerIdentity = approverOwnsConversation && !decidedFromAnApprovedCall ? approverIdentity : null;
            final CallerIdentity approvedCallsIdentity = approverOwnsConversation || decidedFromAnApprovedCall ? null : approverIdentity;

            // The decision is committed and the resumed turn is about to run: a streamed
            // client hears so exactly once, before any event of the continued turn. Called
            // from the resume callable, after its cancelled/ended check, rather than at
            // submit - so a resume the coordinator drops, or one cancelled before it ran,
            // never announces itself (those end in onSkipped, the pause restored).
            final Runnable announceResumeAccepted = () -> {
                if (streaming == null) {
                    return;
                }
                try {
                    streaming.onResumeAccepted(settledPauseId, decision.getVerdict());
                } catch (RuntimeException e) {
                    LOGGER.warnf(e, "Could not announce the accepted resume of %s", sanitize(conversationId));
                }
            };

            Callable<Void> resumedTurn = () -> {
                // #3: a cancel or a terminal end may have landed between the CAS
                // and this execution (flag on the registered memory, or DB-only in
                // the tiny pre-registration window). Abort without persisting —
                // an accepted resume must never resurrect a cancelled or ENDED
                // conversation.
                ConversationState persistedNow = null;
                try {
                    persistedNow = conversationMemoryStore.getConversationState(conversationId);
                } catch (RuntimeException e) {
                    if (!memory.isCancelled()) {
                        // Whether it may run is unknown, and nothing of it has: put the pause back
                        // instead of ending the approval in ERROR.
                        LOGGER.errorf(e, "Resume of conversation %s not started: its stored state could not be read",
                                sanitize(conversationId));
                        resumeNotApplied.set(true);
                        reply.skippedUnlessAnsweredSoon();
                        return null;
                    }
                }
                if (memory.isCancelled()
                        || persistedNow == ConversationState.EXECUTION_INTERRUPTED
                        || persistedNow == ConversationState.ENDED) {
                    if (!memory.isCancelled()) {
                        // Only here: a lost lease has raised the flag without anybody asking for a
                        // cancel, and it must not be turned into one.
                        memory.setCancelled(true);
                    }
                    LOGGER.infof("Resume of conversation %s aborted: cancelled/ended before execution (state=%s)",
                            conversationId, persistedNow);
                    // Nothing will render this resume, so a waiting client is told it was
                    // dropped (ENDED -> 410, otherwise 409), as a dropped say turn is.
                    reply.skipped(persistedNow == ConversationState.ENDED ? ConversationState.ENDED : null);
                    return null;
                }
                // A member's turn that waited goes on with what it gave the model before. When
                // somebody joined its discussion since, that was for the starter alone. Asked
                // here, right before the turn goes on, so it holds for every decision (a
                // person's, a timeout's, the group's own) on whichever node carries it out.
                String discussionId = DiscussionAudience.memberTurnOf(memory);
                if (discussionId != null && conversationService.memberHistoryIsNotFor(conversationId, discussionId)) {
                    LOGGER.infof("Resume of conversation %s not started: its paused turn ran before other people took part in discussion %s",
                            sanitize(conversationId), sanitize(discussionId));
                    notForReaders.set(true);
                    // Settled as a cancelled resume: the turn ends without running.
                    memory.setCancelled(true);
                    return null;
                }
                // The handle a disconnect cancel of this resume is bound to (the memory,
                // registered in flight above), reported as the resume starts running and
                // before its first event, so a cancel decided for it never reaches a
                // later turn.
                if (streaming != null) {
                    streaming.onTurnBound(memory);
                }
                announceResumeAccepted.run();
                double auditCostBefore = stepAuditCost(memory);
                try {
                    pipelineRunning.set(true);
                    try {
                        conversation.resume(decision);
                    } finally {
                        pipelineRunning.set(false);
                    }
                    reply.deliverHeld();
                } catch (Exception e) {
                    LOGGER.error("Error during conversation resume: " + conversationId, e);
                    memory.setConversationState(ConversationState.ERROR);
                    if (JournalFailedException.in(e).filter(JournalFailedException::retryable).isPresent()) {
                        // Not the end of the turn: guardedResume restores the pause and tells
                        // the client that its decision was not applied.
                        reply.dropHeld();
                        // The step that carries what the approved calls cost is not stored.
                        owedPause.unstoredCostUsd = stepAuditCost(memory) - auditCostBefore;
                        resumeNotApplied.set(true);
                        reply.skippedUnlessAnsweredSoon();
                        return null;
                    }
                    reply.deliverHeldFailure();
                    // The resume threw: when its output was never rendered, or was rendered as
                    // anything but a failure, the client is still waiting, so answer with the
                    // ERROR snapshot and its reason.
                    if (handler != null && reply.claim()) {
                        if (streaming != null) {
                            streaming.onError(e);
                        } else {
                            deliverFailed(handler, memory, environment, returnDetailed, returnCurrentStepOnly, returningFields);
                        }
                    }
                }
                return null;
            };

            // Everything the resumed turn logs carries the conversation's ids, as a say
            // turn's lines do; a user's own secret resolved in it is scrubbed by them.
            Callable<Void> resumeCallable = () -> {
                contextLogger.setLoggingContext(loggingContext);
                try {
                    return resumedTurn.call();
                } finally {
                    contextLogger.clearLoggingContext();
                }
            };

            // #2: persistence lives in onComplete — BaseRuntime routes callables
            // that complete after a watchdog cancellation to onFailure, so a
            // zombie resume can never overwrite state written after its timeout.
            IRuntime.IFinishedExecution<Void> resumeFinished = new IRuntime.IFinishedExecution<>() {
                public void onComplete(Void result) {
                    try {
                        persistResumeOutcome();
                    } finally {
                        // A re-pause is announced to the client only now, after the
                        // persist above succeeded or was discarded (see resumeDelivery).
                        // Runs on every exit; a no-op when nothing was deferred.
                        ConversationState committed = committedResumeState.get();
                        if (resumeDelivery.isPending()) {
                            resumeDelivery.deliver(committed != null ? committed : conversationService.committedStateOrError(conversationId));
                        }
                        // The resumed turn ended the conversation (STOP_CONVERSATION) and that
                        // end is stored: its standalone sub-agents go with it, as after a say
                        // turn that ends it. Set only when the write landed, so a failed
                        // write, a cancelled resume or a re-pause tears nothing down.
                        if (committed == ConversationState.ENDED) {
                            conversationService.tearDownSubAgentsOfCommittedEnd(conversationId, memory);
                        }
                    }
                }

                private void settleAbandonedResume() {
                    // Cluster mode: fenced, so the settlement stands only while no node that
                    // took the conversation over has started on it — an IN_PROGRESS of a
                    // successor is never this resume's to end.
                    try {
                        if (owedPause.compareAndSet(ConversationState.EXECUTION_INTERRUPTED)) {
                            conversationService.cacheConversationState(conversationId, ConversationState.EXECUTION_INTERRUPTED);
                        }
                    } catch (Exception e) {
                        LOGGER.warnf("Could not record EXECUTION_INTERRUPTED for abandoned resume of conversation %s: %s",
                                sanitize(conversationId), e.getMessage());
                    }
                }

                private void persistResumeOutcome() {
                    if (resumeNotApplied.get()) {
                        return; // nothing is stored; guardedResume settles the pause
                    }
                    if (memory.isCancelled()) {
                        // Cancelled (before or during execution): nothing of it is persisted.
                        // A lost lease raises the same flag, but it is no caller's cancel:
                        // the resume's own task restores the pause under its fence once this
                        // returns (settleLostResume), which a state moved on here would
                        // defeat. So nothing is written for it here.
                        if (resumeLeaseLost.get() || memory.isLeaseLost()) {
                            return;
                        }
                        // A canceller that went through the store has already moved the state
                        // on; one that only raised the flag (a stream's disconnect cancel,
                        // whose store part may be late, dropped or find this resume gone)
                        // has not, so the resume settles its own IN_PROGRESS here, by CAS:
                        // a terminal state another writer committed stands. A caller's cancel
                        // is retried until it is recorded; giving up on a resume is not one,
                        // and leaves a failed write to the watchdog and the recovery.
                        if (memory.isCancelRequested()) {
                            settleOwedPause(owedPause);
                        } else {
                            settleAbandonedResume();
                        }
                        return;
                    }
                    try {
                        // #6: keep the timeout-policy bookmark populated on re-pause
                        boolean rePaused = memory.getConversationState() == ConversationState.AWAITING_HUMAN;
                        if (rePaused) {
                            populateHitlTimeoutBookmark(memory);
                        }
                        // Task 10 — no-progress guard: a TOOL_CALL pause that RE-PAUSES in
                        // the same turn with an IDENTICAL fingerprint after a system
                        // decision is a wedged auto-approval loop. Resolve the carried
                        // autoApproveCount and, once the budget is spent, apply onNoProgress
                        // (WAIT_FOR_HUMAN demotes / AUTO_REJECT resumes reject-all / ABORT
                        // cancels). Runs BEFORE the persist so a demotion is reflected in the
                        // stored bookmark and the schedule below.
                        NoProgressOutcome noProgress = NoProgressOutcome.NONE;
                        if (rePaused && prePauseWasToolCall) {
                            noProgress = evaluateAndApplyNoProgressGuard(conversationId, agentId, agentVersion,
                                    memory, environment, decision, prePauseFingerprint, prePauseAutoApproveCount);
                            if (noProgress == NoProgressOutcome.ABORT) {
                                // Cancel owns the terminal state — do NOT persist a re-pause.
                                cancelConversation(conversationId,
                                        ControlSignal.CANCEL_GRACEFUL,
                                        "system:no-progress");
                                return;
                            }
                            if (noProgress == NoProgressOutcome.DEMOTED_WAIT) {
                                // The guard demoted the pause to WAIT_INDEFINITELY, which would
                                // drop the email gate's expiry: a mail's pause must still end by
                                // itself. A pause the email gate did not cause is left demoted.
                                applyEmailGateTimeout(memory, emailGateExpiry(conversationService.emailGateExpiry));
                            }
                        }
                        // Persist ONLY while we still own IN_PROGRESS — the state the
                        // AWAITING_HUMAN->IN_PROGRESS CAS set at resume start. The
                        // up-front isCancelled() check above narrows but does not close
                        // the race with a concurrent end/cancel: a terminal write can
                        // land between that check and this store, and an unconditional
                        // full-document replace would then overwrite ENDED/
                        // EXECUTION_INTERRUPTED with READY — resurrecting a terminated
                        // conversation that then accepts new say() input. The atomic
                        // compare-and-store lets the terminal writer win; when it does,
                        // discard the resumed outcome (no persist, no schedule/notify).
                        // A resumed turn that settled may ask to continue, like any turn:
                        // decided before the store, armed below once it is committed. From
                        // the decision until the write lands it holds the continuation commit
                        // lock, as a say turn does: a turn-bound cancel (which does not move
                        // the stored state) waits for it before it withdraws.
                        // Never null here (a memory without one gets a lock of its own), so it
                        // is taken unconditionally, right before the try that releases it.
                        ReentrantLock commitLock = Objects.requireNonNullElseGet(memory.continuationCommitLock(), ReentrantLock::new);
                        boolean persisted;
                        commitLock.lock();
                        try {
                            if (!rePaused) {
                                conversationService.decideContinuation(memory, environment);
                            }
                            // Committed is recorded as soon as the write lands, before the
                            // long-term writes it deferred: a watchdog that expires during
                            // them must not mark the stored resume interrupted. The commit
                            // lock is released there too, not after those writes.
                            persisted = conversationService.storeConversationMemoryIfState(memory, environment, ConversationState.IN_PROGRESS,
                                    () -> {
                                        committedResumeState.set(memory.getConversationState());
                                        releaseCommitLock(commitLock);
                                    });
                        } catch (ConversationFencedException e) {
                            // A6: another node holds the conversation now and has started on
                            // it. Not an ERROR (the document is the newer holder's): the resume
                            // is dead-lettered by its task (see call()).
                            conversationService.counterFenceRejected();
                            resumeFenced.set(e);
                            LOGGER.errorf("Resume of conversation %s was NOT persisted: %s", sanitize(conversationId), e.getMessage());
                            return;
                        } finally {
                            releaseCommitLock(commitLock);
                        }
                        if (!persisted) {
                            LOGGER.infof("Resume of conversation %s not persisted: a concurrent writer moved it off "
                                    + "IN_PROGRESS or rewrote the document — discarding the resumed outcome so the "
                                    + "committed write wins", conversationId);
                            // The resume deleted the pause's timeout row when it committed to
                            // running (above). If the writer that won put the same pause back
                            // (a restore), that pause would otherwise wait with no timeout.
                            rearmTimeoutOfRestoredPause(conversationId, settledPauseId);
                            return;
                        }
                        conversationService.cacheConversationState(conversationId, memory.getConversationState());
                        committedResumeState.set(memory.getConversationState());
                        // The pause this resume decided is consumed for good: its journal
                        // entries may expire from here on.
                        startJournalRetention(conversationId, prePauseBatch);
                        // Task 10 — AUTO_REJECT no-progress: the re-pause is now durably
                        // persisted (AWAITING_HUMAN); break the loop with a reject-all resume
                        // through the SAME resume path (journal-bearing, no shortcut). The
                        // coordinator serializes this follow-up after the current callable.
                        if (noProgress == NoProgressOutcome.RESUME_REJECT_ALL) {
                            counterHitlPause.increment();
                            counterToolPause(prePauseWasToolCall);
                            issueNoProgressRejectAllResume(conversationId);
                            return;
                        }
                        // #3 (schedule) + metric: a re-pause is a pause
                        if (memory.getConversationState() == ConversationState.AWAITING_HUMAN) {
                            counterHitlPause.increment();
                            counterToolPause(prePauseWasToolCall);
                            scheduleHitlTimeout(conversationId, memory);
                            conversationService.firePauseCommitted(conversationId, memory);
                        } else {
                            // Resume settled to a non-paused outcome — notify channel
                            // observers (Slack, …) so the originating surface can push
                            // the continuation without polling. Fired async and
                            // best-effort: a failing observer must never affect the
                            // persisted resume above.
                            // The pause this resume settled, not the caller's pauseId: a
                            // REST or MCP decision may omit it, and the event would then
                            // name no pause, so the Slack card of the pause it decided
                            // would show the neutral text instead of the outcome.
                            fireHitlResumeCompleted(conversationId, environment, memory, decision, settledPauseId);
                            conversationService.armContinuation(conversationId, memory, environment);
                        }
                    } catch (ResourceStoreException e) {
                        conversationService.logConversationError(loggingContext, conversationId, e);
                    }
                }
                public void onFailure(Throwable t) {
                    try {
                        handleResumeFailure(t);
                    } finally {
                        // The resumed pipeline already deferred a re-pause announcement;
                        // this path commits nothing, so the caller hears the stored state.
                        if (resumeDelivery.isPending()) {
                            resumeDelivery.deliver(conversationService.committedStateOrError(conversationId));
                        }
                        // What the pipeline rendered before it broke off is not the outcome.
                        reply.dropHeld();
                        // A client waiting for the reply is answered with what the store
                        // holds (EXECUTION_INTERRUPTED after the watchdog, ERROR after a
                        // failure that escaped the body) instead of waiting out its own
                        // timeout. Once only: if the REST timeout answered first, this
                        // second answer is simply ignored.
                        if (streaming != null) {
                            if (reply.claim()) {
                                streaming.onError(t);
                            }
                        } else {
                            reply.stored(abandoned(t) ? ConversationState.EXECUTION_INTERRUPTED : ConversationState.ERROR);
                        }
                    }
                }

                private void handleResumeFailure(Throwable t) {
                    // See the say path's onFailure: only the DEDICATED abandonment type
                    // means "the watchdog already recorded the outcome". A genuine
                    // InterruptedException from the body is a real failure and falls
                    // through to logConversationError.
                    if (abandoned(t)) {
                        // watchdog timeout / stale completion — EXECUTION_INTERRUPTED
                        // was already persisted by the watchdog; discard this result
                        contextLogger.setLoggingContext(loggingContext);
                        LOGGER.warnf("Resume execution of conversation %s interrupted/discarded: %s",
                                conversationId, t.getMessage());
                    } else {
                        conversationService.logConversationError(loggingContext, conversationId, t);
                    }
                }

                private boolean abandoned(Throwable t) {
                    return t instanceof ExecutionAbandonedException || t instanceof LifecycleException.LifecycleInterruptedException;
                }
            };

            // #4: guard the resume with the same watchdog the say path uses — a
            // hung LLM call or crashed executor must not leave the conversation
            // stuck IN_PROGRESS forever.
            IDiscardableTask guardedResume = new ILeaseAwareTask() {
                /** The cluster lease (cluster mode); null on a single node. */
                private volatile LeaseHandle lease;

                @Override
                public void bindLease(LeaseHandle lease) {
                    this.lease = lease;
                }

                public Void call() {
                    LeaseHandle held = lease;
                    boolean fenced = held != null && held.fence() != null;
                    if (fenced) {
                        // Same fencing as a say turn: the fence goes up before the resume runs
                        // (A3), the resumed turn's write is refused if another node took the
                        // conversation over, and losing the lease cancels it at the next task
                        // boundary. A resume that cannot raise the fence does not run: the pause
                        // is restored, so the approval can be given again.
                        if (!conversationService.fenceRaised(conversationId, held)) {
                            notRun();
                            return null;
                        }
                        memory.setFenceToken(held.fence());
                        owedPause.fence = held.fence();
                        memory.setLeaseLostCheck(held::isLost);
                        // As on the say path: the lease-lost mark goes first, and the turn is
                        // abandoned rather than cancelled — no caller asked it to stop, so its
                        // completion must never settle it as a cancel.
                        held.onLost(() -> {
                            resumeLeaseLost.set(true);
                            memory.abandon();
                        });
                    }
                    try {
                        // The identities were captured on the REST request thread
                        // above, because this body already runs on a pool thread with
                        // no request context. Three bindings: the turn's caller (the
                        // approver only when they own the conversation), the approver
                        // for the calls they approved, and the conversation owner's
                        // resolution principal — a PER_USER credential the resumed turn
                        // spends belongs to the user who asked, never to the
                        // administrator who approved on their behalf.
                        conversationService.tellTurnItsEnd(memory);
                        conversationService.waitForExecutionFinishOrTimeout(loggingContext, conversationId, memory,
                                runtime.submitCallable(withConversationPrincipal(memory,
                                        bindResumeIdentities(memory, resumeWithheld, resumeCallerIdentity, approvedCallsIdentity,
                                                resumeCallable)),
                                        resumeFinished, null),
                                () -> committedResumeState.get() != null);
                        if (resumeNotApplied.get() || lostUnderItsLease() || cancelNotYetRecorded()) {
                            // While the resume is still registered in flight: a cancel that arrives
                            // now reaches its memory, and is read again around the write.
                            if (resumeNotApplied.get() && isAutomaticTimeout(decision)) {
                                owedPause.timeout = owedPause.timeout.withUnapplied(owedPause.timeout.unapplied() + 1);
                            }
                            settleOwedPause(owedPause);
                        }
                    } finally {
                        // Backstop: the runtime callbacks flush a deferred re-pause, but a
                        // resume that reached neither (cancelled before it ran) must still
                        // terminate its caller's handler. One-shot, so never a double event.
                        if (resumeDelivery.isPending()) {
                            resumeDelivery.deliver(conversationService.committedStateOrError(conversationId));
                        }
                        // value-conditional: never evict a newer execution's registration
                        inFlightConversations.remove(conversationId, memory);
                    }
                    if (cancelNotYetRecorded()) {
                        // Raised between the settlement's last look and the line above. From here
                        // on no cancel can reach this resume any more.
                        settleOwedPause(owedPause);
                    }
                    if (resumeNotApplied.get()) {
                        recordDecisionNotApplied(owedPause, agentVersion, environment, decision, NOT_APPLIED_STORE);
                        reply.skipped(null);
                    }
                    if (notForReaders.get()) {
                        // What the starter told the member before that is still theirs to keep.
                        owedPause.memoriesToStore.set(true);
                        storeMemoriesOnceCancelled(owedPause);
                        recordDecisionNotApplied(owedPause, agentVersion, environment, decision, NOT_APPLIED_AUDIENCE);
                        reply.notForReaders();
                    }
                    if (held != null && lostUnderItsLease()) {
                        rethrowLostResume(held.fence());
                    }
                    return null;
                }

                /**
                 * A caller's cancel of a resume that stored nothing is still to be recorded.
                 */
                private boolean cancelNotYetRecorded() {
                    return committedResumeState.get() == null && owedPause.cancelRequested() && !owedPause.cancelSettled
                            && owedPauseRestores.get(conversationId) != owedPause;
                }

                /**
                 * Cluster mode (A5): the resume lost its lease, or the fence refused its
                 * commit, and it stored nothing. The conversation would stay IN_PROGRESS (the
                 * resume's own CAS) with nothing to move it.
                 */
                private boolean lostUnderItsLease() {
                    return resumeFenced.get() != null
                            || (owedPause.fence != null && (resumeLeaseLost.get() || memory.isLeaseLost()) && committedResumeState.get() == null);
                }

                /**
                 * The pause of a lost resume was put back by {@link #settleOwedPause} under its
                 * fence, so only while no node that took the conversation over has started on
                 * it. The resume itself is thrown to the coordinator, which dead-letters it
                 * with its fencing token.
                 */
                private void rethrowLostResume(long fence) {
                    if (!resumeNotApplied.get()) {
                        recordDecisionNotApplied(owedPause, agentVersion, environment, decision, NOT_APPLIED_LEASE_LOST);
                    }
                    ConversationFencedException refused = resumeFenced.get();
                    if (refused != null) {
                        throw new IllegalStateException(refused.getMessage(), refused);
                    }
                    throw new ConversationStepRunner.TurnLeaseLostException(conversationId, fence);
                }

                /**
                 * The resume will not run: puts the pause back and tells the waiting client.
                 */
                private void notRun() {
                    reply.skippedUnlessAnsweredSoon();
                    // A resume refused because another node holds the conversation now must
                    // not write over that node's turn: from its first attempt on, the
                    // settlement runs under the refused lease's fence, as for a lost lease.
                    LeaseHandle refused = lease;
                    if (refused != null && refused.fence() != null) {
                        owedPause.fence = refused.fence();
                    }
                    settleOwedPause(owedPause);
                    inFlightConversations.remove(conversationId, memory);
                    if (cancelNotYetRecorded()) {
                        settleOwedPause(owedPause);
                    }
                    recordDecisionNotApplied(owedPause, agentVersion, environment, decision, NOT_APPLIED_DROPPED);
                    reply.skipped(null);
                }

                /**
                 * The coordinator dropped the resume without running it. The pause's STATE was
                 * already consumed by the AWAITING_HUMAN->IN_PROGRESS CAS above, so without
                 * this the conversation is wedged IN_PROGRESS forever with nothing left to move
                 * it. Same rollback the synchronous submit-rejection path performs.
                 */
                public void onDiscarded(Throwable cause) {
                    contextLogger.setLoggingContext(loggingContext);
                    LOGGER.errorf(cause, "Queued resume of conversation %s was dropped before it ran — "
                            + "restoring the pause so the approval is not wedged IN_PROGRESS", conversationId);
                    notRun();
                }
            };

            try {
                conversationCoordinator.submitInOrder(conversationId, guardedResume);
            } catch (RuntimeException e) {
                // #5: coordinator saturation (RejectedExecutionException) or any
                // submit failure — the callable will never run; restore the pause.
                settleOwedPause(owedPause);
                inFlightConversations.remove(conversationId, memory);
                if (owedPause.cancelRequested() && !owedPause.cancelSettled && owedPauseRestores.get(conversationId) != owedPause) {
                    settleOwedPause(owedPause);
                }
                throw new ResourceStoreException("Failed to enqueue resume for conversation " + conversationId
                        + ": " + e.getLocalizedMessage() + " — the conversation remains AWAITING_HUMAN; retry later", e);
            }

            // Only count and audit resumes that were actually accepted (#15,
            // metric drift): rolled-back attempts must not pollute the audit
            // trail or the counter.
            counterHitlResume.increment();
            auditHitlDecision(conversationId, agentId, agentVersion, memory.getUserId(), environment, decision,
                    prePauseWasToolCall, prePauseBatch, memory.getHitlRevisionPolicy(), prePauseFacts);
            // Task 10 — tool-resume metric, tagged by aggregate verdict.
            if (prePauseWasToolCall) {
                recordToolResumeMetric(decision, prePauseBatch);
            }
        } catch (AgentNotDeployedForResumeException e) {
            // The ONLY IllegalStateException that already removed the in-flight entry
            // and restored the pause above — re-throw as-is (REST 409) WITHOUT a
            // double restore. Any OTHER ISE (e.g. one bubbling out of
            // continueConversation) is NOT this type and falls through to the
            // restore-and-wrap path below, so an unexpected ISE never strands the
            // pause IN_PROGRESS (review carve-out narrowing).
            throw e;
        } catch (ServiceException | InstantiationException | IllegalAccessException | RuntimeException e) {
            // #7 + review: transient OR unexpected failures anywhere between the CAS
            // and submitInOrder (e.g. an unchecked exception — including an unexpected
            // IllegalStateException — from continueConversation) must restore the pause
            // and drop the in-flight registration — otherwise the conversation is left
            // stuck IN_PROGRESS with a leaked registry entry.
            inFlightConversations.remove(conversationId, memory);
            restorePauseAfterFailedResume(conversationId, memory, true);
            throw new ResourceStoreException("Failed to resume conversation: " + e.getLocalizedMessage(), e);
        }
    }

    /**
     * How long a client whose decision was not applied waits for the answer that
     * describes the stored conversation. The write that puts the pause back and the
     * read of the conversation go to the store, and a store that is down can take
     * its driver's full timeout for each of them, together longer than the client
     * waits: after this time the client is answered from memory instead.
     */
    static Duration unstoredReplyDelay = Duration.ofSeconds(5);

    /**
     * The answer of one resume to its waiting client: given exactly once, whichever
     * of the resume's paths gets there first, and given even when the store that
     * holds the conversation cannot be read. Without a handler every method is a
     * no-op.
     */
    private final class ResumeReply {

        private final ConversationResponseHandler handler;
        private final IConversationMemory memory;
        private final Environment environment;
        private final Boolean returnDetailed;
        private final Boolean returnCurrentStepOnly;
        private final List<String> returningFields;
        private final AtomicBoolean given = new AtomicBoolean();
        private final AtomicReference<HeldReply> held = new AtomicReference<>();

        private record HeldReply(ConversationState state, Runnable answer) {
        }

        ResumeReply(ConversationResponseHandler handler, IConversationMemory memory, Environment environment, Boolean returnDetailed,
                Boolean returnCurrentStepOnly, List<String> returningFields) {
            this.handler = handler;
            this.memory = memory;
            this.environment = environment;
            this.returnDetailed = returnDetailed;
            this.returnCurrentStepOnly = returnCurrentStepOnly;
            this.returningFields = returningFields;
        }

        /** Whether the caller of this method is the one that answers. */
        boolean claim() {
            return given.compareAndSet(false, true);
        }

        /** Keeps the rendered turn until the pipeline has returned. */
        void hold(ConversationState state, Runnable answer) {
            held.set(new HeldReply(state, answer));
        }

        void dropHeld() {
            held.set(null);
        }

        void deliverHeld() {
            HeldReply reply = held.getAndSet(null);
            if (reply != null) {
                reply.answer().run();
            }
        }

        /**
         * After the resume threw: a turn rendered as failed or stopped carries the
         * reason. One rendered as anything else (an ENDED step whose task then failed)
         * describes an outcome that is not stored, and is dropped.
         */
        void deliverHeldFailure() {
            HeldReply reply = held.getAndSet(null);
            if (reply != null && (reply.state() == ConversationState.ERROR || reply.state() == ConversationState.EXECUTION_INTERRUPTED)) {
                reply.answer().run();
            }
        }

        /**
         * Tells the client that its resume was dropped without being applied, with the
         * conversation as it is stored now (the REST handler maps ENDED to 410 and
         * anything else to 409), or, when that cannot be read, with {@code known}.
         *
         * @param known
         *            the state the conversation is in as far as this node knows, or
         *            {@code null} for what follows from the resume itself: interrupted
         *            when it was cancelled, waiting for a decision otherwise
         */
        void skipped(ConversationState known) {
            if (handler == null || given.get()) {
                return;
            }
            Runnable fromMemory = () -> give(true, withoutTurn(known != null ? known : stateOfSkippedResume()));
            later(fromMemory);
            var snapshot = storedConversation(null);
            if (snapshot == null) {
                fromMemory.run();
            } else {
                give(true, snapshot);
            }
        }

        /**
         * Tells the client that the paused turn has ended without going on. Without the
         * conversation: what it holds is what the readers may not see.
         */
        void notForReaders() {
            if (handler == null) {
                return;
            }
            var snapshot = withoutTurn(ConversationState.EXECUTION_INTERRUPTED);
            snapshot.setError(new TurnError(TurnError.HISTORY_NOT_FOR_AUDIENCE, false, null,
                    "The decision was not applied: other people take part in the discussion by now, and the waiting turn was made for "
                            + "the person who started it. The turn has ended; the agent's next turn starts afresh."));
            give(true, snapshot);
        }

        /**
         * {@link #skipped} from memory if nothing has answered after
         * {@link #unstoredReplyDelay}. Called before the pause is put back.
         */
        void skippedUnlessAnsweredSoon() {
            if (handler != null && !given.get()) {
                later(() -> give(true, withoutTurn(stateOfSkippedResume())));
            }
        }

        /**
         * Answers with the conversation as the store holds it after a resume the
         * runtime routed to its failure callback (the watchdog abandoned it, or a
         * failure escaped the resume body), or with {@code outcome} when the store
         * cannot be read or was not told. Carries the same {@code error} a say turn's
         * failure carries when the state is ERROR.
         */
        void stored(ConversationState outcome) {
            if (handler == null || given.get()) {
                return;
            }
            var snapshot = storedConversation(outcome);
            if (snapshot == null) {
                snapshot = withoutTurn(outcome);
                if (outcome == ConversationState.ERROR) {
                    conversationService.recordTurnOutcome(memory, snapshot, null);
                }
            }
            give(false, snapshot);
        }

        private ConversationState stateOfSkippedResume() {
            return memory.isCancelRequested() ? ConversationState.EXECUTION_INTERRUPTED : ConversationState.AWAITING_HUMAN;
        }

        /**
         * On a thread of its own: neither the runtime's one scheduler thread, which a
         * deferred restore can block for as long as the store does not answer, nor the
         * thread that is waiting for the store right now.
         */
        private void later(Runnable answer) {
            CompletableFuture.runAsync(OrgPropagation.wrap(answer),
                    CompletableFuture.delayedExecutor(unstoredReplyDelay.toMillis(), TimeUnit.MILLISECONDS,
                            work -> Thread.ofVirtual().name("eddi-resume-reply").start(work)));
        }

        /** Never throws: this runs on failure paths that must not fail again. */
        private void give(boolean skipped, SimpleConversationMemorySnapshot snapshot) {
            if (!claim()) {
                return;
            }
            try {
                if (skipped) {
                    handler.onSkipped(snapshot);
                } else {
                    handler.onComplete(snapshot);
                }
            } catch (Exception e) {
                LOGGER.warnf(e, "Could not tell the client how the resume of %s ended", sanitize(memory.getConversationId()));
            }
        }

        /**
         * @param outcome
         *            how the resume ended, for a conversation the store still shows as
         *            running it and for the error of a failed one; {@code null} for a
         *            resume that was not applied
         * @return {@code null} when the conversation could not be read
         */
        private SimpleConversationMemorySnapshot storedConversation(ConversationState outcome) {
            String conversationId = memory.getConversationId();
            try {
                var stored = conversationMemoryStore.loadConversationMemorySnapshot(conversationId);
                if (stored == null) {
                    return null;
                }
                var snapshot = convertSimpleConversationMemorySnapshot(stored, returnDetailed, returnCurrentStepOnly, returningFields);
                snapshot.setEnvironment(environment);
                if (outcome != null) {
                    if (snapshot.getConversationState() == ConversationState.IN_PROGRESS) {
                        snapshot.setConversationState(outcome);
                    }
                    conversationService.recordTurnOutcome(convertConversationMemorySnapshot(stored), snapshot, null);
                }
                return snapshot;
            } catch (Exception e) {
                LOGGER.warnf(e, "Could not read conversation %s to answer the client of its resume", sanitize(conversationId));
                return null;
            }
        }

        /**
         * The conversation without any turn: the live memory may hold output of the
         * discarded resume, which is not part of the conversation.
         */
        private SimpleConversationMemorySnapshot withoutTurn(ConversationState state) {
            var snapshot = new SimpleConversationMemorySnapshot();
            snapshot.setConversationId(memory.getConversationId());
            snapshot.setAgentId(memory.getAgentId());
            snapshot.setAgentVersion(memory.getAgentVersion());
            snapshot.setUserId(memory.getUserId());
            snapshot.setEnvironment(environment);
            snapshot.setConversationState(state);
            return snapshot;
        }
    }

    /**
     * Answers a waiting client with the ERROR outcome of a resume that threw, with
     * the same {@code error} a say turn's failure carries. Never throws.
     */
    private void deliverFailed(ConversationResponseHandler handler, IConversationMemory memory, Environment environment, Boolean returnDetailed,
                               Boolean returnCurrentStepOnly, List<String> returningFields) {
        try {
            var snapshot = convertSimpleConversationMemorySnapshot(memory, returnDetailed, returnCurrentStepOnly, returningFields);
            snapshot.setEnvironment(environment);
            conversationService.recordTurnOutcome(memory, snapshot, null);
            handler.onComplete(snapshot);
        } catch (Exception e) {
            LOGGER.warnf(e, "Could not deliver the failed resume of %s", sanitize(memory.getConversationId()));
        }
    }

    /**
     * The resumed turn with its identities bound: the turn's caller, the approver
     * of the approved calls, and the withholding of both.
     * <p>
     * Whether the credentials are withheld is decided when this callable
     * <em>runs</em> — on the thread that executes the turn, immediately before the
     * identities are bound — and not only when the resume was queued: a member's
     * resume in a group is judged like the member turn it continues, which decides
     * at the start of the turn. {@code withheldWhenQueued} stays in force whatever
     * the second decision says, so a change in between can only take credentials
     * away.
     */
    private Callable<Void> bindResumeIdentities(IConversationMemory memory, boolean withheldWhenQueued, CallerIdentity turnCaller,
                                                CallerIdentity approvedCallsCaller, Callable<Void> resumedTurn) {
        return () -> {
            boolean withheld = withheldWhenQueued || conversationService.resumeRunsWithheld(memory);
            if (withheld) {
                // The resumed turn can pause again or ask to continue itself.
                CallerTokenChainPolicy.recordWithheld(memory, true);
            }
            CallerIdentity caller = withheld && turnCaller != null ? turnCaller.withoutCredentials() : turnCaller;
            CallerIdentity approver = withheld && approvedCallsCaller != null ? approvedCallsCaller.withoutCredentials() : approvedCallsCaller;
            return callerIdentityContext.withIdentity(caller,
                    callerIdentityContext.withApprover(approver,
                            () -> CallerIdentityContext.withCredentialsWithheldIf(withheld, resumedTurn::call)))
                    .call();
        };
    }

    /**
     * Binds the resumed turn's {@link ResolutionPrincipal} — the conversation's own
     * owner and the provenance persisted with it — around the work that continues
     * the pipeline.
     * <p>
     * Both halves come from the STORED memory, never from the resume request: a
     * resume proves who approved, and says nothing about who owns the conversation
     * being approved. Deriving here from the request identity would resolve a
     * PER_USER credential against the approver, and refusing to bind at all would
     * fail every PER_USER resolution on the resume path — the two ways this turn
     * can be wrong.
     * <p>
     * {@code ResolutionPrincipalContext} restores the previous binding in a
     * {@code finally}, the same way {@code CallerIdentityContext} does around the
     * identity it wraps here — pool threads are reused across conversations.
     * <p>
     * Read off the facade rather than held as a field because the context is
     * CDI-field-injected and this collaborator is constructed inside the facade's
     * constructor, before injection has run. A {@code null} context means the
     * facade was built outside CDI (as the direct-construction unit tests do);
     * nothing is bound and every PER_USER resolution fails closed, which is the
     * safe direction.
     * <p>
     * The resumed turn is also bound as this conversation's work
     * ({@link ApprovedCallScope#asTurnOf}), as {@code ConversationService} binds a
     * turn it runs.
     */
    private Callable<Void> withConversationPrincipal(IConversationMemory memory, Callable<Void> turn) {
        Callable<Void> work = ApprovedCallScope.asTurnOf(memory.getConversationId(), turn);
        ResolutionPrincipalContext principalContext = conversationService.resolutionPrincipalContext;
        if (principalContext == null) {
            return work;
        }
        return principalContext.withPrincipal(
                new ResolutionPrincipal(memory.getUserId(), memory.getResolutionProvenance(), memory.getOrigin(),
                        memory.getToolCeiling()),
                work);
    }

    /**
     * Validates {@link HitlDecision#getContext()} BEFORE the resume CAS (a
     * violation is a 400 that leaves the pause untouched). An approval must not
     * inject new data into the turn it approves, so an entry is accepted only if it
     * is marked {@code secret: true} AND the paused turn stored that key as a
     * secret — its stored value is {@link MemoryKeys#SECRET_CONTEXT_PLACEHOLDER}.
     * Messages name the key, never a value.
     */
    void validateResumeContext(HitlDecision decision, ConversationMemorySnapshot snapshot) {
        for (var entry : decision.getContext().entrySet()) {
            String key = entry.getKey();
            Context supplied = entry.getValue();
            if (supplied == null || !Boolean.TRUE.equals(supplied.getSecret())) {
                throw new IllegalArgumentException("context['" + sanitize(key) + "'] must be marked secret: true — "
                        + "a resume accepts only secret context values");
            }
            if (!wasSecretContextWhenPaused(snapshot, key)) {
                throw new IllegalArgumentException("context['" + sanitize(key) + "'] was not a secret context value in the paused turn — "
                        + "a resume can only re-supply a secret the paused turn carried");
            }
        }
    }

    /**
     * Validates {@code editedAnswer} / {@code reasonCode} against the paused
     * snapshot and the agent's PINNED review config, before the CAS (see
     * {@link HitlDecisionValidator}). A config that cannot be read fails closed: an
     * edit is refused rather than applied under an unknown policy.
     */
    void validateReviewFields(HitlDecision decision, ConversationMemorySnapshot snapshot) throws ResourceStoreException {
        var lookup = lookupAgentConfigPinned(snapshot.getAgentId(), snapshot.getAgentVersion());
        if (lookup.readFailed()) {
            throw new ResourceStoreException("Could not read the review policy of agent " + snapshot.getAgentId()
                    + " — the pause is untouched; retry", null);
        }
        HitlDecisionValidator.validate(decision, snapshot, lookup.config() != null ? lookup.config().getHitlConfig() : null);
    }

    /**
     * Side-effect-free dry run of a decision for a paused conversation: the same
     * pause, tool-decision and review checks the resume runs before the CAS,
     * without consuming anything. For surfaces that must answer synchronously
     * (Slack's {@code view_submission}).
     *
     * @throws IllegalArgumentException
     *             on an invalid decision (with the message the resume would give)
     * @throws IConversationService.PauseMismatchException
     *             when the decision names a pause that is no longer current
     * @throws IllegalStateException
     *             when the conversation is not awaiting a decision
     */
    public void validateDecision(String conversationId, HitlDecision decision) throws ResourceStoreException, ResourceNotFoundException {
        if (decision == null || decision.getVerdict() == null) {
            throw new IllegalArgumentException("decision.verdict is required (APPROVED or REJECTED)");
        }
        var snapshot = conversationMemoryStore.loadConversationMemorySnapshot(conversationId);
        if (snapshot == null) {
            throw new ResourceNotFoundException("Conversation not found: " + conversationId);
        }
        if (snapshot.getConversationState() != ConversationState.AWAITING_HUMAN) {
            throw new IllegalStateException("Conversation is not awaiting a decision (current: " + snapshot.getConversationState() + ")");
        }
        requireDecisionMatchesPause(conversationId, decision, snapshot.getHitlPausedAt());
        if (decision.getToolDecisions() != null && !decision.getToolDecisions().isEmpty()) {
            validateToolDecisions(decision, snapshot);
        }
        if (HitlDecisionValidator.hasReviewFields(decision)) {
            validateReviewFields(decision, snapshot);
        }
    }

    private static boolean wasSecretContextWhenPaused(ConversationMemorySnapshot snapshot, String key) {
        var steps = snapshot.getConversationSteps();
        if (steps == null || steps.isEmpty()) {
            return false;
        }
        String dataKey = "context:" + key;
        Object stored = null;
        boolean found = false;
        for (var run : steps.get(steps.size() - 1).getWorkflows()) {
            for (var result : run.getLifecycleTasks()) {
                if (dataKey.equals(result.getKey())) {
                    stored = result.getResult();
                    found = true;
                }
            }
        }
        if (!found) {
            return false;
        }
        // Both the flag and the placeholder: the scrub always writes the placeholder
        // with secret=true, while a non-secret entry that happens to carry the
        // placeholder text was never a secret and must not be re-supplied.
        if (stored instanceof Context context) {
            return Boolean.TRUE.equals(context.getSecret()) && MemoryKeys.SECRET_CONTEXT_PLACEHOLDER.equals(context.getValue());
        }
        if (stored instanceof Map<?, ?> map) {
            return Boolean.TRUE.equals(map.get("secret")) && MemoryKeys.SECRET_CONTEXT_PLACEHOLDER.equals(map.get("value"));
        }
        return false;
    }

    /**
     * Task 7: validates {@link HitlDecision#getToolDecisions()} against the pending
     * TOOL_CALL batch BEFORE the resume CAS runs. Throws
     * {@link IllegalArgumentException} (the same type
     * {@code GroupConversationService#resumeDiscussion} uses for its taskApprovals
     * validate-before-mutate precedent — {@code RestAgentEngine} maps it to REST
     * 400) on the first violation found; callers must not have mutated any state
     * yet when this is invoked.
     * <p>
     * Semantics: calls not listed in {@code toolDecisions} inherit the top-level
     * {@link HitlDecision#getVerdict()} — they are not required to appear here.
     */
    void validateToolDecisions(HitlDecision decision, ConversationMemorySnapshot snapshot) {
        Map<String, ToolCallDecision> toolDecisions = decision.getToolDecisions();

        if (!"TOOL_CALL".equals(snapshot.getHitlPauseType())) {
            throw new IllegalArgumentException("toolDecisions is only valid for tool-call pauses");
        }

        PendingToolCallBatch batch = snapshot.getHitlPendingToolCalls();
        // A mandatory call is approved or rejected as its rule saw it, never amended.
        MandatoryApproverCheck.refuseAmendments(batch, decision);
        List<PendingToolCallBatch.PendingToolCall> pendingCalls = batch != null && batch.getCalls() != null
                ? batch.getCalls()
                : List.of();
        Map<String, PendingToolCallBatch.PendingToolCall> pendingById = new LinkedHashMap<>();
        for (var call : pendingCalls) {
            pendingById.put(call.getCallId(), call);
        }

        // Top-level REJECTED + any per-call APPROVED is contradictory (mirrors the
        // group taskApprovals semantics) — checked up front so it fails regardless
        // of per-call iteration order.
        if (decision.getVerdict() == HitlDecision.HitlVerdict.REJECTED) {
            boolean anyPerCallApproved = toolDecisions.values().stream()
                    .anyMatch(d -> d.getVerdict() == HitlDecision.HitlVerdict.APPROVED);
            if (anyPerCallApproved) {
                throw new IllegalArgumentException(
                        "top-level verdict is REJECTED but toolDecisions contains an APPROVED call; "
                                + "set the top-level verdict to APPROVED to mix per-call outcomes");
            }
        }

        for (var entry : toolDecisions.entrySet()) {
            String callId = entry.getKey();
            ToolCallDecision toolDecision = entry.getValue();

            var pendingCall = pendingById.get(callId);
            if (pendingCall == null) {
                throw new IllegalArgumentException(
                        "no pending tool call '" + callId + "'; pending: " + pendingById.keySet());
            }

            if (toolDecision.getVerdict() == null) {
                throw new IllegalArgumentException(
                        "toolDecisions['" + callId + "'].verdict is required (APPROVED or REJECTED)");
            }

            if (toolDecision.getNote() != null && toolDecision.getNote().length() > ToolCallDecision.MAX_NOTE_LENGTH) {
                throw new IllegalArgumentException(
                        "toolDecisions['" + callId + "'].note exceeds the maximum length of "
                                + ToolCallDecision.MAX_NOTE_LENGTH + " characters");
            }

            String amendedArguments = toolDecision.getAmendedArguments();
            if (amendedArguments != null) {
                if (toolDecision.getVerdict() == HitlDecision.HitlVerdict.REJECTED) {
                    throw new IllegalArgumentException(
                            "toolDecisions['" + callId + "'].amendedArguments is only valid for an APPROVED call");
                }
                if (HitlToolCallPreview.argsTruncated(pendingCall)) {
                    throw new IllegalArgumentException(
                            "call '" + callId + "' was truncated at pause time and cannot be amended; "
                                    + "approve or reject it as-is");
                }
                // toolApprovals.allowArgumentAmendments=false: the decider may approve what
                // was shown or reject it, never substitute arguments of their own.
                if (!ToolApprovalsConfig.amendmentsAllowed(batch != null ? batch.getEffectiveToolApprovals() : null)) {
                    throw new IllegalArgumentException(
                            "toolDecisions['" + callId + "'].amendedArguments is not allowed for this agent "
                                    + "(toolApprovals.allowArgumentAmendments is false); approve or reject the call as shown");
                }
                if (amendedArguments.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > PendingToolCallBatch.AMENDED_ARGS_MAX_BYTES) {
                    throw new IllegalArgumentException(
                            "toolDecisions['" + callId + "'].amendedArguments exceeds the maximum size of "
                                    + PendingToolCallBatch.AMENDED_ARGS_MAX_BYTES + " bytes");
                }
                Object parsed;
                try {
                    parsed = jsonSerialization.deserialize(amendedArguments);
                } catch (Exception e) {
                    throw new IllegalArgumentException(
                            "toolDecisions['" + callId + "'].amendedArguments is not valid JSON: " + e.getMessage());
                }
                if (!(parsed instanceof Map)) {
                    throw new IllegalArgumentException(
                            "toolDecisions['" + callId + "'].amendedArguments must be a JSON object");
                }
            }
        }
    }

    /**
     * Default max consecutive system auto-approvals per turn (mirrors
     * ToolApprovalsConfig doc).
     */
    static final int DEFAULT_MAX_AUTO_APPROVALS_PER_TURN = ToolApprovalsConfig.DEFAULT_MAX_AUTO_APPROVALS_PER_TURN;

    /**
     * Outcome of the no-progress guard, driving the onComplete persistence branch.
     */
    enum NoProgressOutcome {
        /** No wedged loop detected — proceed with the normal re-pause. */
        NONE,
        /**
         * WAIT_FOR_HUMAN: the re-pause was demoted to WAIT_INDEFINITELY (no schedule).
         */
        DEMOTED_WAIT,
        /**
         * AUTO_REJECT: persist the re-pause, then resume reject-all
         * (system:no-progress).
         */
        RESUME_REJECT_ALL,
        /** ABORT: cancel the conversation via the existing cancel path. */
        ABORT
    }

    /**
     * Task 10 — no-progress guard. Runs in the resume onComplete AFTER a TOOL_CALL
     * pause has RE-PAUSED in the same turn. Carries the {@code autoApproveCount}
     * across the re-pause and, once the auto-approval budget is spent, applies the
     * configured {@code onNoProgress} policy. A HUMAN decision (decidedBy not
     * {@code system:*}) resets the counter to 0 (group fresh-budget convention).
     * <p>
     * For DEMOTED_WAIT it mutates the live memory bookmark IN PLACE (policy →
     * WAIT_INDEFINITELY) so the subsequent persist + schedule see the demotion; for
     * RESUME_REJECT_ALL / ABORT it records the guard (metric + audit) and returns
     * the outcome for the caller to enact. The new batch's autoApproveCount is
     * always updated so it is persisted with the re-pause.
     */
    NoProgressOutcome evaluateAndApplyNoProgressGuard(String conversationId, String agentId,
                                                      Integer agentVersion, IConversationMemory memory, Environment environment,
                                                      HitlDecision decision,
                                                      String prePauseFingerprint, int prePauseAutoApproveCount) {
        PendingToolCallBatch newBatch = memory.getHitlPendingToolCalls();
        if (newBatch == null) {
            return NoProgressOutcome.NONE;
        }
        boolean systemDecision = decision.getDecidedBy() != null && decision.getDecidedBy().startsWith("system:");
        boolean sameFingerprint = prePauseFingerprint != null
                && prePauseFingerprint.equals(newBatch.getFingerprint());

        if (!systemDecision) {
            // A human broke into the loop — reset the fresh budget.
            newBatch.setAutoApproveCount(0);
            return NoProgressOutcome.NONE;
        }
        if (!sameFingerprint) {
            // Progress was made (a different batch) — the loop counter does not carry.
            newBatch.setAutoApproveCount(0);
            return NoProgressOutcome.NONE;
        }

        // System decision + identical fingerprint → a wedged loop. Carry + increment.
        int carried = prePauseAutoApproveCount + 1;
        newBatch.setAutoApproveCount(carried);

        // Fix #1: resolve max-auto-approvals + onNoProgress from the config that gated
        // the RE-PAUSE batch (task-scoped override when present), falling back to the
        // agent-level default for a legacy/null-field batch.
        ToolApprovalsConfig noProgressCfg = newBatch.getEffectiveToolApprovals() != null
                ? newBatch.getEffectiveToolApprovals()
                : memory.getAgentToolApprovalsConfig();
        int maxAutoApprovals = resolveMaxAutoApprovals(noProgressCfg);
        boolean hardThreshold = carried >= 2;
        boolean capReached = carried >= maxAutoApprovals;
        boolean budgetSpent = hardThreshold || capReached;
        if (!budgetSpent) {
            // Still within budget — allow the re-pause to proceed with the carried count.
            return NoProgressOutcome.NONE;
        }

        // The auto-approval CAP being reached is its own guard signal (distinct from
        // the fixed >=2 no-progress threshold) — record it so operators can tell a
        // config-limited stop from the built-in loop breaker.
        if (capReached) {
            recordGuard("auto_approve_cap");
            auditGuard(conversationId, agentId, agentVersion, memory.getUserId(), environment,
                    "auto_approve_cap", newBatch.getFingerprint(), "system:no-progress");
        }

        String onNoProgress = resolveOnNoProgress(noProgressCfg);
        switch (onNoProgress) {
            case "AUTO_REJECT" -> {
                recordGuard("no_progress");
                auditGuard(conversationId, agentId, agentVersion, memory.getUserId(), environment,
                        "no_progress", newBatch.getFingerprint(), "system:no-progress");
                return NoProgressOutcome.RESUME_REJECT_ALL;
            }
            case "ABORT" -> {
                recordGuard("no_progress");
                auditGuard(conversationId, agentId, agentVersion, memory.getUserId(), environment,
                        "no_progress", newBatch.getFingerprint(), "system:no-progress");
                return NoProgressOutcome.ABORT;
            }
            default -> {
                // WAIT_FOR_HUMAN (default): demote the new pause so no finite timeout can
                // auto-decide it again — a human MUST break the loop.
                memory.setHitlTimeoutPolicy(HitlTimeoutPolicy.WAIT_INDEFINITELY);
                memory.setHitlApprovalTimeout(null);
                recordGuard("no_progress");
                auditGuard(conversationId, agentId, agentVersion, memory.getUserId(), environment,
                        "no_progress", newBatch.getFingerprint(), "system:no-progress");
                return NoProgressOutcome.DEMOTED_WAIT;
            }
        }
    }

    /**
     * Effective max consecutive system auto-approvals per turn (default 2, clamped
     * 0..10).
     */
    static int resolveMaxAutoApprovals(ToolApprovalsConfig cfg) {
        if (cfg == null || cfg.getMaxAutoApprovalsPerTurn() == null) {
            return DEFAULT_MAX_AUTO_APPROVALS_PER_TURN;
        }
        return Math.max(0, Math.min(10, cfg.getMaxAutoApprovalsPerTurn()));
    }

    /** Effective onNoProgress policy (WAIT_FOR_HUMAN default). */
    static String resolveOnNoProgress(ToolApprovalsConfig cfg) {
        if (cfg == null || isNullOrEmpty(cfg.getOnNoProgress())) {
            return "WAIT_FOR_HUMAN";
        }
        return cfg.getOnNoProgress();
    }

    /**
     * Issues the reject-all follow-up resume that breaks a no-progress loop. Routed
     * through the standard {@link #resumeConversation} path (journal-bearing — no
     * shortcut) with {@code decidedBy=system:no-progress}; the coordinator
     * serializes it after the current callable. Best-effort: a failure is logged,
     * leaving the (now WAIT_INDEFINITELY, since we could not break it) pause for a
     * human.
     */
    void issueNoProgressRejectAllResume(String conversationId) {
        var reject = new HitlDecision();
        reject.setVerdict(HitlDecision.HitlVerdict.REJECTED);
        reject.setDecidedBy("system:no-progress");
        reject.setNote("Automatic reject-all: repeated identical tool-call pause made no progress");
        try {
            resumeConversation(conversationId, reject, null);
        } catch (Exception e) {
            LOGGER.warnf("No-progress reject-all resume failed for %s: %s — the pause remains for a human",
                    conversationId, e.getMessage());
        }
    }

    /**
     * Increments the tool-pause metric alongside the generic pause counter (Task
     * 10).
     */
    void counterToolPause(boolean toolCallPause) {
        if (toolCallPause) {
            meterRegistry.counter("eddi_hitl_tool_pause_count").increment();
        }
    }

    /** Task 10 — increments the per-guard metric tagged by guard name. */
    void recordGuard(String guard) {
        meterRegistry.counter("eddi_hitl_tool_guard_count", "guard", guard).increment();
    }

    /**
     * Task 10 — writes a per-guard audit-ledger entry ({@code hitl.tool.<guard>})
     * recording the guard name, the fingerprint (for no_progress), and
     * {@code decidedBy}. Mirrors {@link #auditHitlDecision}'s HMAC/context; the raw
     * arguments are NEVER included (only the fingerprint).
     */
    void auditGuard(String conversationId, String agentId, Integer agentVersion, String userId,
                    Environment environment, String guard, String fingerprint, String decidedBy) {
        if (!auditLedgerService.isEnabled()) {
            return;
        }
        try {
            var detail = new LinkedHashMap<String, Object>();
            detail.put("guard", guard);
            detail.put("decidedBy", decidedBy != null ? decidedBy : "unknown");
            detail.put("automated", decidedBy != null && decidedBy.startsWith("system:"));
            if (fingerprint != null) {
                detail.put("fingerprint", fingerprint);
            }
            auditLedgerService.submit(new AuditEntry(
                    UUID.randomUUID().toString(), conversationId, agentId, agentVersion, userId,
                    environment != null ? environment.toString() : null, -1,
                    "hitl.tool." + guard, "hitl", -1, 0L,
                    Map.of(), detail, null, null, List.of(), 0.0,
                    Instant.now(), null, null));
        } catch (Exception e) {
            LOGGER.warnf("Failed to submit HITL tool-guard audit entry for %s: %s", conversationId, e.getMessage());
        }
    }

    /**
     * Submits an {@code hitl.approval} audit entry for a HITL decision. Covers both
     * human decisions and automated timeout decisions
     * ({@code decidedBy=system:timeout}).
     */
    void auditHitlDecision(String conversationId, String agentId, Integer agentVersion,
                           String userId, Environment environment,
                           HitlDecision decision,
                           boolean toolCallPause, PendingToolCallBatch pendingBatch) {
        auditHitlDecision(conversationId, agentId, agentVersion, userId, environment, decision, toolCallPause, pendingBatch, null);
    }

    /**
     * As above; {@code revisionPolicy} is the agent's {@code onRejection} policy. A
     * rejected RULE pause under {@code REVISE} records it as
     * {@code onRejection: REVISE}, so the ledger shows the note was a revision
     * request — what the revision then did is the {@code hitl:revision:outcome} of
     * the step and the LLM task's own entry.
     */
    void auditHitlDecision(String conversationId, String agentId, Integer agentVersion,
                           String userId, Environment environment,
                           HitlDecision decision,
                           boolean toolCallPause, PendingToolCallBatch pendingBatch,
                           HitlRevisionPolicy revisionPolicy) {
        auditHitlDecision(conversationId, agentId, agentVersion, userId, environment, decision, toolCallPause, pendingBatch, revisionPolicy,
                HitlDecisionRecords.RegularPause.UNKNOWN);
    }

    /**
     * As above, with what the pause looked like before the decision consumed it —
     * the schema-2 fields (pause id, latency, timeout policy, edit metrics). The
     * entry keeps every pre-6.7 field; see {@link HitlApprovalAudit}.
     */
    void auditHitlDecision(String conversationId, String agentId, Integer agentVersion,
                           String userId, Environment environment,
                           HitlDecision decision,
                           boolean toolCallPause, PendingToolCallBatch pendingBatch,
                           HitlRevisionPolicy revisionPolicy, HitlDecisionRecords.RegularPause pause) {
        if (!auditLedgerService.isEnabled()) {
            return;
        }
        try {
            String onRejection = !toolCallPause && decision.getVerdict() == HitlDecision.HitlVerdict.REJECTED && revisionPolicy != null
                    && revisionPolicy.revise() ? revisionPolicy.onRejection().name() : null;
            AgentConfiguration agentConfig = toolCallPause ? null : readAgentConfigPinned(agentId, agentVersion);
            var record = HitlDecisionRecords.regularDecision(conversationId, agentId, agentVersion, userId,
                    environment != null ? environment.toString() : null, decision, toolCallPause, pendingBatch,
                    agentConfig != null ? agentConfig.getHitlConfig() : null, pause,
                    toolCallPause ? buildToolDecisionSummary(decision, pendingBatch) : null, onRejection);
            approvalAudit.write(record, decision.getDecisionId());
        } catch (Exception e) {
            LOGGER.warnf("Failed to submit HITL audit entry for %s: %s", conversationId, e.getMessage());
        }
    }

    /**
     * The answer a RULE pause kept for review (its revision candidate's draft), or
     * null — read before the resume takes the candidate off the step.
     */
    static String ruleDraftOf(IConversationMemory memory) {
        // A reply review's draft is the whole reply, which an edit replaces.
        String reply = EmailReplyReview.draftOfMemory(memory);
        if (reply != null) {
            return reply;
        }
        try {
            var step = memory.getCurrentStep();
            var stored = step != null ? step.getLatestData(HitlRevisionCandidate.STEP_KEY) : null;
            HitlRevisionCandidate candidate = stored != null ? HitlRevisionCandidate.fromMap(stored.getResult()) : null;
            return candidate != null ? candidate.getDraft() : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Task 10 — builds the {@code toolDecisions} audit summary for a TOOL_CALL
     * resume: one entry per gated call with {@code callId}, resolved
     * {@code verdict}, {@code amended} flag, {@code toolName}, and a per-call
     * SHA-256 {@code argsDigest}. The digest is over the raw arguments the decision
     * applies to (the amended arguments when a per-call amendment was supplied,
     * otherwise the persisted raw args) so the ledger can bind a decision to
     * exactly the arguments approved — the raw arguments themselves are NEVER
     * written.
     */
    List<Map<String, Object>> buildToolDecisionSummary(
                                                       HitlDecision decision,
                                                       PendingToolCallBatch pendingBatch) {
        List<Map<String, Object>> summary = new ArrayList<>();
        if (pendingBatch == null || pendingBatch.getCalls() == null) {
            return summary;
        }
        Map<String, ToolCallDecision> perCall = decision.getToolDecisions() != null
                ? decision.getToolDecisions()
                : Map.of();
        for (PendingToolCallBatch.PendingToolCall call : pendingBatch.getCalls()) {
            ToolCallDecision cd = perCall.get(call.getCallId());
            var verdict = cd != null && cd.getVerdict() != null ? cd.getVerdict() : decision.getVerdict();
            String amended = cd != null ? cd.getAmendedArguments() : null;
            String argsForDigest = amended != null ? amended : call.getArgumentsRaw();
            var entry = new LinkedHashMap<String, Object>();
            entry.put("callId", call.getCallId());
            entry.put("verdict", verdict != null ? verdict.name() : "UNKNOWN");
            entry.put("amended", amended != null);
            entry.put("toolName", call.getToolName());
            entry.put("argsDigest", sha256Hex(argsForDigest != null ? argsForDigest : ""));
            summary.add(entry);
        }
        return summary;
    }

    /** SHA-256 hex of the given string (lower-case, 64 chars). */
    static String sha256Hex(String s) {
        try {
            var md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 is guaranteed present on every JVM; unreachable.
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /**
     * Aggregate verdict for the tool-resume metric: approved | rejected | mixed.
     */
    void recordToolResumeMetric(HitlDecision decision,
                                PendingToolCallBatch pendingBatch) {
        String verdict = aggregateVerdict(decision, pendingBatch);
        meterRegistry.counter("eddi_hitl_tool_resume_count", "verdict", verdict).increment();
    }

    /**
     * Resolves the aggregate verdict across all gated calls: {@code approved} when
     * every call resolves APPROVED, {@code rejected} when every call resolves
     * REJECTED, {@code mixed} otherwise (per-call verdicts diverge).
     */
    static String aggregateVerdict(HitlDecision decision,
                                   PendingToolCallBatch pendingBatch) {
        var top = decision.getVerdict();
        Map<String, ToolCallDecision> perCall = decision.getToolDecisions() != null
                ? decision.getToolDecisions()
                : Map.of();
        if ((pendingBatch == null || pendingBatch.getCalls() == null || pendingBatch.getCalls().isEmpty())
                || perCall.isEmpty()) {
            return top == HitlDecision.HitlVerdict.REJECTED ? "rejected" : "approved";
        }
        boolean anyApproved = false;
        boolean anyRejected = false;
        for (PendingToolCallBatch.PendingToolCall call : pendingBatch.getCalls()) {
            ToolCallDecision cd = perCall.get(call.getCallId());
            var v = cd != null && cd.getVerdict() != null ? cd.getVerdict() : top;
            if (v == HitlDecision.HitlVerdict.REJECTED) {
                anyRejected = true;
            } else {
                anyApproved = true;
            }
        }
        if (anyApproved && anyRejected) {
            return "mixed";
        }
        return anyRejected ? "rejected" : "approved";
    }

    /**
     * Fires {@link HitlResumeCompletedEvent} asynchronously after a resume has been
     * persisted to a non-paused state. Building the snapshot and firing the event
     * are wrapped so any failure here (serialization, no observers, …) is logged
     * and swallowed — the resume itself has already succeeded and must not be
     * affected by delivery-side concerns.
     *
     * @param settledPauseId
     *            the id of the pause the decision settled, as the resume read it
     *            from the stored bookmark; the decision's own pauseId is used only
     *            when this is null
     */
    void fireHitlResumeCompleted(String conversationId, Environment environment,
                                 IConversationMemory memory,
                                 HitlDecision decision,
                                 String settledPauseId) {
        try {
            var snapshot = convertSimpleConversationMemorySnapshot(memory, false, true, List.of());
            snapshot.setEnvironment(environment);
            hitlResumeCompletedEvent.fireAsync(new HitlResumeCompletedEvent(
                    conversationId,
                    decision != null ? decision.getVerdict() : null,
                    decision != null ? decision.getDecidedBy() : null,
                    snapshot,
                    settledPauseId != null ? settledPauseId : decision != null ? decision.getPauseId() : null));
        } catch (Exception e) {
            LOGGER.warnf("Failed to fire HITL resume-completed event for %s: %s", conversationId, e.getMessage());
        }
    }

    /**
     * G5: fires {@link HitlResumeCompletedEvent} with a {@code null} verdict and
     * the TERMINAL conversation snapshot after a pending approval is resolved
     * WITHOUT a human decision — cancel/ABORT/end/timeout-abort. Channel observers
     * (Slack, …) render these outcomes on the originating surface just like a
     * resume; the null verdict distinguishes a cancellation/end from an
     * APPROVE/REJECT. Best-effort and fully isolated: any failure loading the
     * snapshot, converting it, or firing is logged and swallowed — the terminal
     * state has already been persisted and must not be affected by delivery-side
     * concerns.
     */
    void fireHitlResumeCompletedTerminal(String conversationId, String decidedBy) {
        try {
            var stored = conversationMemoryStore.loadConversationMemorySnapshot(conversationId);
            if (stored == null) {
                return; // deleted concurrently — nothing to render
            }
            var memory = convertConversationMemorySnapshot(stored);
            // The column is the source of truth for the state; reflect the terminal
            // state the caller just persisted so observers never see a stale pause.
            var terminalState = conversationMemoryStore.getConversationState(conversationId);
            if (terminalState != null) {
                memory.setConversationState(terminalState);
            }
            var snapshot = convertSimpleConversationMemorySnapshot(memory, false, true, List.of());
            snapshot.setEnvironment(stored.getEnvironment());
            hitlResumeCompletedEvent.fireAsync(new HitlResumeCompletedEvent(
                    conversationId, null, decidedBy, snapshot));
        } catch (Exception e) {
            LOGGER.warnf("Failed to fire terminal HITL resume-completed event for %s: %s", conversationId, e.getMessage());
        }
    }

    /**
     * Audits the termination of a pending human approval by cancel/ABORT — cancels
     * are HITL decisions too and must be attributable in the oversight trail.
     */
    void auditHitlCancellation(String conversationId, ControlSignal mode,
                               String cancelledBy) {
        if (!auditLedgerService.isEnabled()) {
            return;
        }
        try {
            // The bookmark is still in place (it is cleared after this call): the entry
            // names the agent, the owner and the pause that was cancelled.
            ConversationMemorySnapshot snapshot = null;
            try {
                snapshot = conversationMemoryStore.loadConversationMemorySnapshot(conversationId);
            } catch (Exception e) {
                LOGGER.debugf("Cancelled pause of %s not readable for the audit entry: %s", sanitize(conversationId), e.getMessage());
            }
            String agentId = snapshot != null ? snapshot.getAgentId() : null;
            Integer agentVersion = snapshot != null ? snapshot.getAgentVersion() : null;
            AgentConfiguration agentConfig = agentId != null ? readAgentConfigPinned(agentId, agentVersion) : null;
            var record = HitlDecisionRecords.regularCancellation(conversationId, agentId, agentVersion,
                    snapshot != null ? snapshot.getUserId() : null,
                    snapshot != null && snapshot.getEnvironment() != null ? snapshot.getEnvironment().toString() : null,
                    snapshot != null ? snapshot.getHitlPauseType() : null, snapshot != null ? snapshot.getHitlPendingToolCalls() : null,
                    agentConfig != null ? agentConfig.getHitlConfig() : null, snapshot != null ? snapshot.getHitlPausedAt() : null,
                    snapshot != null && snapshot.getHitlTimeoutPolicy() != null ? snapshot.getHitlTimeoutPolicy().name() : null,
                    mode != null ? mode.name() : ControlSignal.CANCEL_GRACEFUL.name(), cancelledBy);
            approvalAudit.write(record);
        } catch (Exception e) {
            LOGGER.warnf("Failed to submit HITL cancel audit entry for %s: %s", conversationId, e.getMessage());
        }
    }

    /**
     * Rolls a failed resume back to AWAITING_HUMAN so the pending approval survives
     * transient failures (undeployed agent, service errors, coordinator
     * saturation). Optionally re-arms the timeout schedule the resume attempt
     * deleted — callers pass {@code rearmSchedule=false} when re-arming would loop
     * (undeployed agent) or the bookmark is unavailable (crash recovery re-arms at
     * the next restart instead).
     */
    void restorePauseAfterFailedResume(String conversationId, IConversationMemory memory, boolean rearmSchedule) {
        settleOwedPause(new OwedPause(conversationId, memory, memory != null ? HitlDecision.pauseIdOf(memory.getHitlPausedAt()) : null,
                rearmSchedule && memory != null
                        ? new PauseTimeout(memory.getAgentId(), memory.getHitlTimeoutPolicy(), memory.getHitlApprovalTimeout(),
                                memory.getHitlPausedAt(), 0)
                        : null));
    }

    /**
     * The timeout of a pause, as it was when the resume claimed it: the resumed
     * pipeline clears the live memory's bookmark.
     *
     * @param unapplied
     *            how many automatic decisions on this pause in a row could not be
     *            applied
     */
    private record PauseTimeout(String agentId, HitlTimeoutPolicy policy, String approvalTimeout, Instant pausedAt, int unapplied) {

        PauseTimeout withUnapplied(int count) {
            return new PauseTimeout(agentId, policy, approvalTimeout, pausedAt, count);
        }
    }

    /**
     * The pause of one resume that stored nothing. It is owed a settlement: either
     * the pause is put back so that the decision can be given again, or, when a
     * caller cancelled the resume, the conversation is recorded as
     * EXECUTION_INTERRUPTED. Compared by identity — it is the token in
     * {@link #owedPauseRestores}.
     */
    private final class OwedPause {

        private final String conversationId;
        /** The resume's live memory; null when the resume failed before it had one. */
        private final IConversationMemory memory;
        private final String pauseId;
        /** Null when the pause's own timeout row was not touched. */
        private volatile PauseTimeout timeout;
        /** The fence the resume ran under; null on a single node. */
        private volatile Long fence;
        private volatile boolean cancelledAfterwards;
        /** What the discarded resume spent, for the audit entry of the decision. */
        private volatile double unstoredCostUsd;
        /** This settlement put the pause back. */
        private volatile boolean restored;
        /** The cancel is recorded, or there is nothing left to record it on. */
        private volatile boolean cancelSettled;
        /** The conversation's owed memories are to be stored once it has ended. */
        private final AtomicBoolean memoriesToStore = new AtomicBoolean();

        OwedPause(String conversationId, IConversationMemory memory, String pauseId, PauseTimeout timeout) {
            this.conversationId = conversationId;
            this.memory = memory;
            this.pauseId = pauseId;
            this.timeout = timeout;
        }

        /**
         * Whether a caller cancelled the resume. A resume that was only given up on, by
         * the watchdog or with a lost lease ({@link IConversationMemory#abandon}), was
         * not cancelled: its pause is put back.
         */
        boolean cancelRequested() {
            return cancelledAfterwards || (memory != null && memory.isCancelRequested());
        }

        boolean compareAndSet(ConversationState target) throws ResourceStoreException {
            return fence != null
                    ? conversationMemoryStore.compareAndSetStateFenced(conversationId, ConversationState.IN_PROGRESS, target, fence)
                    : conversationMemoryStore.compareAndSetState(conversationId, ConversationState.IN_PROGRESS, target);
        }
    }

    /**
     * Raises the cancel on a resume whose pause this node still has to settle.
     *
     * @param turn
     *            only for this resume (its live memory); {@code null} for whichever
     *            it is
     * @return whether there was one
     */
    private boolean cancelOwedPause(String conversationId, Object turn) {
        var raised = new AtomicBoolean();
        // Under the pause lock, so the flag cannot go up between a resume's check of it
        // and its claim. That waits for a settlement attempt in progress; the flag of a
        // settlement still owed afterwards is raised then. The map's own lock, taken
        // inside, is the one the settlement removes its entry under before it reads the
        // flag once more, so it is seen.
        synchronized (pauseStateLock(conversationId)) {
            owedPauseRestores.computeIfPresent(conversationId, (id, owed) -> {
                if (turn == null || owed.memory == turn) {
                    owed.cancelledAfterwards = true;
                    raised.set(true);
                }
                return owed;
            });
        }
        return raised.get();
    }

    /**
     * Settles the pause of a resume that stored nothing, now or, when the store
     * does not let it, later.
     */
    private void settleOwedPause(OwedPause owed) {
        // Registered before the first attempt: a restore that commits and then throws
        // has already reopened the pause, and a resume that claims it from there must
        // find this token to cancel the retries.
        synchronized (pauseStateLock(owed.conversationId)) {
            try {
                attemptSettlement(owed, 0);
                return;
            } catch (Exception e) {
                String conversationId = owed.conversationId;
                if (owed.cancelRequested()) {
                    LOGGER.errorf(e, "Failed to record the cancel after failed resume: %s", sanitize(conversationId));
                } else {
                    LOGGER.errorf(e, "Failed to restore pause after failed resume: %s", sanitize(conversationId));
                }
            }
        }
        deferPauseRestore(owed, 0);
    }

    /**
     * One attempt, under the conversation's pause lock. The cancel flag is read
     * before the write and again after the settlement has left the map, where a
     * cancel could still reach it: a cancel raised while the pause was being put
     * back takes it back again.
     *
     * @throws Exception
     *             when the store refused; the settlement is still owed then
     */
    private void attemptSettlement(OwedPause owed, int attempt) throws Exception {
        do {
            owedPauseRestores.put(owed.conversationId, owed);
            if (owed.cancelRequested()) {
                recordCancelledResume(owed, attempt);
            } else {
                restorePause(owed);
            }
            owedPauseRestores.remove(owed.conversationId, owed);
        } while (owed.cancelRequested() && !owed.cancelSettled);
    }

    /**
     * How long after a failed restore each further attempt waits. The compensating
     * write failed, so the conversation sits IN_PROGRESS with no runner, refusing
     * every decision until something moves it; on a single node crash recovery did
     * that only at the next restart. Bounded: after the last one the pause is left
     * to crash recovery, as before.
     */
    static final long[] PAUSE_RESTORE_RETRY_DELAYS_MILLIS = {1_000L, 5_000L, 30_000L, 120_000L, 600_000L};

    /**
     * A cancel that could not be recorded is tried again at most this far apart,
     * and for a day: nothing else knows about it, and crash recovery would put the
     * cancelled pause back. In a cluster the recovery sweep does so once the
     * conversation has stood unchanged for its minimum age (3 minutes), which this
     * stays below.
     */
    static final long CANCEL_RETRY_DELAY_MILLIS = 60_000L;
    static final int CANCEL_RETRY_ATTEMPTS = 24 * 60;

    /**
     * Who a cancel is attributed to that was recorded after its resume was over.
     */
    static final String CANCELLED_RESUME = "system:cancelled-resume";

    private void restorePause(OwedPause owed) throws ResourceStoreException {
        String conversationId = owed.conversationId;
        if (owed.compareAndSet(ConversationState.AWAITING_HUMAN)) {
            owed.restored = true;
            conversationService.cacheConversationState(conversationId, ConversationState.AWAITING_HUMAN);
            PauseTimeout timeout = owed.timeout;
            if (timeout != null) {
                scheduleHitlTimeout(conversationId, timeout);
            } else {
                LOGGER.warnf("Pause restored for %s without re-arming the timeout schedule — "
                        + "a finite policy resumes after the next restart (crash recovery) or a manual decision",
                        sanitize(conversationId));
            }
            LOGGER.warnf("Resume of conversation %s failed — pause restored (AWAITING_HUMAN)", sanitize(conversationId));
        } else if (owed.fence != null) {
            conversationService.refreshCachedState(conversationId);
        }
    }

    /**
     * Records that the caller cancelled a resume: its own IN_PROGRESS becomes
     * EXECUTION_INTERRUPTED. When the pause is open again — put back by this
     * settlement before the cancel arrived, or by a recovery pass meanwhile — it is
     * that pause, and no other, that is cancelled.
     */
    private void recordCancelledResume(OwedPause owed, int attempt) throws Exception {
        String conversationId = owed.conversationId;
        boolean recorded = false;
        if (!owed.restored) {
            if (attempt > 0 && owed.fence == null && isClustered()) {
                // No fence tells this resume's IN_PROGRESS from one another node set since.
                if (conversationService.leaseManager.peek(conversationId).isPresent()) {
                    throw new ResourceStoreException("Another node holds conversation " + conversationId + "; the cancel is recorded later");
                }
                if (owed.pauseId == null || !isCurrentPause(conversationId, owed.pauseId)) {
                    owed.cancelSettled = true;
                    return;
                }
            }
            recorded = owed.compareAndSet(ConversationState.EXECUTION_INTERRUPTED);
        }
        if (recorded) {
            conversationService.cacheConversationState(conversationId, ConversationState.EXECUTION_INTERRUPTED);
        } else if (owed.pauseId != null && (owed.restored || attempt > 0 || owed.fence != null)) {
            cancelPausedConversation(conversationId, CANCELLED_RESUME, owed.pauseId);
        }
        owed.cancelSettled = true;
    }

    private boolean isClustered() {
        return conversationService.leaseManager != null && conversationService.leaseManager.isClustered();
    }

    /**
     * Tries the failed settlement again later: a restore on a single node only, a
     * cancel everywhere.
     * <p>
     * Fenced three times: the compare-and-set still expects IN_PROGRESS; an attempt
     * runs only while {@code owed} is still the restore owed for the conversation;
     * and it is dropped while a turn of this conversation is in flight on this
     * node. The token is what covers a new resume between its claim and its
     * in-flight registration: a restore that committed and then threw has reopened
     * the pause although the retries go on, and a later decision may claim it —
     * that claim removes the token under the same lock as its compare-and-set, and
     * each retry checks the token and restores under that lock too, so it can never
     * reopen a pause a newer resume holds. In a cluster another node could own it
     * without this one knowing, so no restore is deferred: the leader's recovery
     * sweep ({@code ClusterHitlRecovery}) restores a pause no lease holds once it
     * has stood unchanged for {@code eddi.cluster.hitl-recovery.min-age}. The sweep
     * cannot know of a cancel, so that is retried here
     * ({@link #recordCancelledResume}).
     */
    private void deferPauseRestore(OwedPause owed, int attempt) {
        String conversationId = owed.conversationId;
        if (!owed.cancelRequested() && isClustered()) {
            if (giveUp(owed)) {
                LOGGER.warnf("Pause of conversation %s left IN_PROGRESS — the cluster's HITL recovery sweep restores it",
                        sanitize(conversationId));
                return;
            }
        }
        if (!owed.cancelRequested() && attempt >= PAUSE_RESTORE_RETRY_DELAYS_MILLIS.length) {
            if (giveUp(owed)) {
                LOGGER.errorf("Gave up restoring the pause of conversation %s — crash recovery restores it at the next restart",
                        sanitize(conversationId));
                return;
            }
        }
        ScheduledExecutorService scheduler = runtime != null ? runtime.getScheduledExecutorService() : null;
        if (scheduler == null || attempt >= CANCEL_RETRY_ATTEMPTS) {
            owedPauseRestores.remove(conversationId, owed);
            LOGGER.errorf(owed.cancelRequested()
                    ? "Gave up recording the cancel of conversation %s — crash recovery may put its pause back; cancel it again"
                    : "Cannot retry restoring the pause of conversation %s — crash recovery restores it at the next restart",
                    sanitize(conversationId));
            return;
        }
        long delay = PAUSE_RESTORE_RETRY_DELAYS_MILLIS[Math.min(attempt, PAUSE_RESTORE_RETRY_DELAYS_MILLIS.length - 1)];
        if (owed.cancelRequested()) {
            delay = Math.min(delay, CANCEL_RETRY_DELAY_MILLIS);
        }
        try {
            // The scheduler's thread carries no org of its own.
            scheduler.schedule(OrgPropagation.wrap(() -> retryPauseRestore(owed, attempt)), delay, TimeUnit.MILLISECONDS);
        } catch (RuntimeException e) {
            owedPauseRestores.remove(conversationId, owed);
            LOGGER.errorf(e, "Cannot retry restoring the pause of conversation %s — crash recovery restores it at the next restart",
                    sanitize(conversationId));
        }
    }

    /**
     * Leaves the pause to the recovery, unless a cancel arrived at the last moment.
     *
     * @return false when it is still owed, as a cancel
     */
    private boolean giveUp(OwedPause owed) {
        owedPauseRestores.remove(owed.conversationId, owed);
        if (owed.cancelRequested()) {
            owedPauseRestores.put(owed.conversationId, owed);
            return false;
        }
        return true;
    }

    /**
     * Stores what the conversation owes its user, once the cancel is recorded:
     * while the conversation still stands IN_PROGRESS nothing is written for it.
     * Asked by the resume and by a later settlement; whichever comes second does
     * it.
     */
    private void storeMemoriesOnceCancelled(OwedPause owed) {
        if (owed.cancelSettled && owed.memoriesToStore.compareAndSet(true, false)) {
            conversationService.storeOwedMemories(owed.conversationId);
        }
    }

    private void retryPauseRestore(OwedPause owed, int attempt) {
        if (settledByRetry(owed, attempt)) {
            storeMemoriesOnceCancelled(owed);
        } else {
            deferPauseRestore(owed, attempt + 1);
        }
    }

    /** @return false when the settlement is still owed */
    private boolean settledByRetry(OwedPause owed, int attempt) {
        String conversationId = owed.conversationId;
        synchronized (pauseStateLock(conversationId)) {
            if (owedPauseRestores.get(conversationId) != owed) {
                LOGGER.infof("Not restoring the pause of conversation %s: a later resume claimed it", sanitize(conversationId));
                return true;
            }
            if (inFlightConversations.containsKey(conversationId)) {
                owedPauseRestores.remove(conversationId, owed);
                LOGGER.infof("Not restoring the pause of conversation %s: a turn of it is running on this node", sanitize(conversationId));
                return true;
            }
            try {
                attemptSettlement(owed, attempt + 1);
                return true;
            } catch (Exception e) {
                LOGGER.warnf("Retry %d of %s conversation %s failed: %s", attempt + 1,
                        owed.cancelRequested() ? "recording the cancel of" : "restoring the pause of", sanitize(conversationId), e.getMessage());
                return false;
            }
        }
    }

    private static double stepAuditCost(IConversationMemory memory) {
        var step = memory.getCurrentStep();
        var cost = step != null ? step.getData(MemoryKeys.AUDIT_COST) : null;
        return cost != null && cost.getResult() instanceof Number number ? number.doubleValue() : 0.0;
    }

    /**
     * Never throws: entries whose retention did not start are kept until their
     * conversation is deleted.
     */
    private void startJournalRetention(String conversationId, PendingToolCallBatch batch) {
        var journal = conversationService.hitlToolJournalStore;
        if (batch == null || journal == null || !journal.isResolvable()) {
            return;
        }
        try {
            journal.get().startRetention(conversationId, batch.getPauseEpoch());
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not start the retention of the tool journal entries of conversation %s: %s", sanitize(conversationId),
                    e.getMessage());
        }
    }

    /** The store or the execution journal failed under the resume. */
    static final String NOT_APPLIED_STORE = "store_failed";
    /** Cluster mode: the resume lost its lease, or the fence refused its commit. */
    static final String NOT_APPLIED_LEASE_LOST = "lease_lost";
    /** The resume was dropped before it ran. */
    static final String NOT_APPLIED_DROPPED = "dropped";
    /**
     * Somebody joined the discussion while a member's turn waited; the turn ended.
     */
    static final String NOT_APPLIED_AUDIENCE = "audience_changed";

    /**
     * {@code taskId} of the audit entry of a decision that was accepted and then
     * not carried out.
     */
    static final String NOT_APPLIED_TASK_ID = "hitl.decision.not_applied";

    /** Counter: an accepted decision that was not carried out. */
    static final String METRIC_DECISION_NOT_APPLIED = "eddi_hitl_decision_not_applied";

    /**
     * An accepted decision was not, or not completely, carried out and its pause is
     * open again (or, for {@link #NOT_APPLIED_AUDIENCE}, has ended): counts it and
     * adds an entry to the audit trail, which already holds the
     * {@code hitl.approval} entry of the decision itself. Not for a cancelled
     * resume — there the cancel is the outcome. Never throws.
     */
    private void recordDecisionNotApplied(OwedPause owed, Integer agentVersion, Environment environment, HitlDecision decision, String reason) {
        if (owed.cancelRequested() && !NOT_APPLIED_AUDIENCE.equals(reason)) {
            return;
        }
        String conversationId = owed.conversationId;
        try {
            boolean automatic = isAutomaticTimeout(decision);
            meterRegistry.counter(METRIC_DECISION_NOT_APPLIED, "surface", HitlSchedules.SURFACE_REGULAR, "reason", reason,
                    "decider", automatic ? "timeout" : "other").increment();
            if (!auditLedgerService.isEnabled()) {
                return;
            }
            var out = new LinkedHashMap<String, Object>();
            out.put("decisionId", decision.getDecisionId());
            out.put("pauseId", owed.pauseId);
            out.put("verdict", decision.getVerdict() != null ? decision.getVerdict().name() : null);
            out.put("decidedBy", decision.getDecidedBy());
            out.put("reason", reason);
            if (automatic && owed.timeout != null) {
                out.put("automaticDecisionsNotApplied", owed.timeout.unapplied());
                out.put("automaticDecisionsStopped", owed.timeout.unapplied() >= MAX_UNAPPLIED_TIMEOUT_DECISIONS);
            }
            auditLedgerService.submit(new AuditEntry(HitlApprovalAudit.newDecisionId(), conversationId, owed.memory.getAgentId(), agentVersion,
                    owed.memory.getUserId(), environment != null ? environment.toString() : null, -1, NOT_APPLIED_TASK_ID,
                    HitlApprovalAudit.TASK_TYPE, -1, 0L, Map.of(), out, null, null, List.of(), Math.max(0.0, owed.unstoredCostUsd),
                    Instant.now(), null, null));
        } catch (Exception e) {
            LOGGER.warnf("Could not record that a decision on conversation %s was not applied: %s", sanitize(conversationId), e.getMessage());
        }
    }

    /** Who the timeout handler decides as. */
    private static final String TIMEOUT_DECIDER = "system:timeout";

    private static boolean isAutomaticTimeout(HitlDecision decision) {
        return TIMEOUT_DECIDER.equals(decision.getDecidedBy());
    }

    /**
     * Timeout-row metadata: how many automatic decisions on the row's pause in a
     * row could not be applied.
     */
    static final String METADATA_UNAPPLIED_KEY = "unappliedDecisions";

    /**
     * After this many automatic decisions that could not be applied, the pause's
     * timeout is stored switched off and the pause waits for a person. The journal
     * may be refusing for good (a role without rights on its table), and nothing
     * tells that from an outage.
     */
    static final int MAX_UNAPPLIED_TIMEOUT_DECISIONS = 8;
    private static final Duration MAX_UNAPPLIED_BACKOFF = Duration.ofHours(1);

    /** 2, 4, 8, 16, 32 minutes, then an hour. */
    static Duration unappliedBackoff(int unapplied) {
        Duration backoff = HITL_REARM_GRACE.multipliedBy(1L << Math.min(Math.max(unapplied, 1) - 1, 10));
        return backoff.compareTo(MAX_UNAPPLIED_BACKOFF) > 0 ? MAX_UNAPPLIED_BACKOFF : backoff;
    }

    /**
     * The count the pause's timeout rows carry, 0 when there is none or it cannot
     * be read.
     */
    private int unappliedTimeoutDecisions(String conversationId, HitlTimeoutPolicy policy, String pauseId) {
        if (policy == null || policy == HitlTimeoutPolicy.WAIT_INDEFINITELY || pauseId == null) {
            return 0;
        }
        try {
            int count = 0;
            var rows = scheduleStore.readSchedulesByName(HitlSchedules.regularTimeoutScheduleName(conversationId), TIMEOUT_ROWS_READ);
            for (ScheduleConfiguration row : rows != null ? rows : List.<ScheduleConfiguration>of()) {
                Map<String, Object> metadata = row.getMetadata();
                if (metadata != null && pauseId.equals(metadata.get(HitlSchedules.METADATA_PAUSE_ID_KEY))
                        && metadata.get(METADATA_UNAPPLIED_KEY) instanceof Number stored) {
                    count = Math.max(count, stored.intValue());
                }
            }
            return count;
        } catch (Exception e) {
            LOGGER.warnf("Could not read the timeout of the pause of conversation %s: %s", sanitize(conversationId), e.getMessage());
            return 0;
        }
    }

    private static final int TIMEOUT_ROWS_READ = 20;

    /**
     * Copies the agent's HITL timeout config into the memory bookmark so
     * approval-status / pending-approvals report the effective policy and crash
     * recovery can distinguish WAIT_INDEFINITELY pauses from ones whose timeout
     * schedule may have been lost. Reads the config at the conversation's PINNED
     * agentVersion (falling back to the current version only if the pinned one no
     * longer exists) — editing a draft config must not change the runtime behavior
     * of conversations pinned to older versions. Absent config is normalized to
     * WAIT_INDEFINITELY (the default).
     */
    void populateHitlTimeoutBookmark(IConversationMemory memory) {
        populateTimeoutBookmark(memory);
        applyEmailGateTimeout(memory, emailGateExpiry(conversationService.emailGateExpiry));
        renderApprovalContext(memory);
        addHeldMailContext(memory);
        // Last: after the turn's secret scrub (done before this is called) and before
        // the store, so the hash covers exactly what is persisted.
        HitlPlanHash.commit(memory);
    }

    /**
     * Renders the agent's {@code approvalContext} blocks (and the matched tool
     * rules' {@code context}) once, for this pause, onto the memory — persisted
     * with the pause by the caller. Overwrites the previous pause's context; a
     * failure leaves none and never fails the pause.
     */
    private void renderApprovalContext(IConversationMemory memory) {
        try {
            memory.setHitlApprovalContext(null);
            ApprovalContextRenderer renderer = conversationService.approvalContextRenderer();
            if (renderer == null) {
                return;
            }
            AgentConfiguration agentConfig = readAgentConfigPinned(memory.getAgentId(), memory.getAgentVersion());
            AgentConfiguration.HitlConfig hitlConfig = agentConfig != null ? agentConfig.getHitlConfig() : null;
            // An agent without hitlConfig can still pause on a task-level toolApprovals
            // rule: the renderer then takes the blocks of the effective configuration
            // stored on the pending batch.
            memory.setHitlApprovalContext(renderer.renderForConversation(memory, hitlConfig != null ? hitlConfig.getApprovalContext() : null,
                    hitlConfig != null ? hitlConfig.getToolApprovals() : null));
        } catch (Exception e) {
            LOGGER.warnf("Could not render the approval context for %s: %s", sanitize(memory.getConversationId()), sanitize(e.getMessage()));
        }
    }

    /**
     * A mail the email approval gate holds before the agent runs (email plan v3
     * §8.1) is shown to its approver as the first item of the pause's approval
     * context — sender, subject, attachment names and the start of the text, with
     * credential shapes redacted. The approval context is what every approval
     * surface shows (the Manager, Slack, REST, MCP); the pause reason, which
     * reaches the write-once audit ledger and the sender's own pause notice, stays
     * without them.
     */
    static void addHeldMailContext(IConversationMemory memory) {
        addReplyReviewContext(memory);
        try {
            var step = memory.getCurrentStep();
            if (step == null || step.getData(EmailApprovalGate.PRE_RUN_MARKER) == null) {
                return;
            }
            EmailApprovalGate.Policy gate = EmailApprovalGate.of(memory);
            String text = gate == null ? null : EmailApprovalGate.heldMailText(gate.mail());
            if (text == null) {
                return;
            }
            String redacted = SecretRedactionFilter.redact(text);
            boolean truncated = redacted.length() > MAX_HELD_MAIL_CONTEXT_CHARS;
            if (truncated) {
                int end = Character.isHighSurrogate(redacted.charAt(MAX_HELD_MAIL_CONTEXT_CHARS - 1))
                        ? MAX_HELD_MAIL_CONTEXT_CHARS - 1
                        : MAX_HELD_MAIL_CONTEXT_CHARS;
                redacted = redacted.substring(0, end);
            }
            List<RenderedApprovalContext.Item> items = new ArrayList<>();
            items.add(new RenderedApprovalContext.Item(EmailApprovalGate.HELD_MAIL_LABEL, redacted, truncated, EmailApprovalGate.HELD_MAIL_SOURCE,
                    null, null));
            RenderedApprovalContext rendered = memory.getHitlApprovalContext();
            if (rendered != null && rendered.getItems() != null) {
                items.addAll(rendered.getItems());
            }
            memory.setHitlApprovalContext(RenderedApprovalContext.of(items, rendered != null && rendered.isTruncated()));
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not add the held mail to the approval context of %s: %s", sanitize(memory.getConversationId()),
                    sanitize(e.getMessage()));
        }
    }

    /**
     * A reply waiting for review (email plan v3 §8.2) is shown to its approver as
     * the first item of the pause's approval context, credential shapes redacted —
     * for every surface, also one that cannot show {@code editableAnswer}. The
     * pause reason stays without it.
     */
    static void addReplyReviewContext(IConversationMemory memory) {
        try {
            String draft = EmailReplyReview.draftOfMemory(memory);
            if (draft == null) {
                return;
            }
            String redacted = SecretRedactionFilter.redact(draft);
            boolean truncated = redacted.length() > MAX_HELD_MAIL_CONTEXT_CHARS;
            if (truncated) {
                int end = Character.isHighSurrogate(redacted.charAt(MAX_HELD_MAIL_CONTEXT_CHARS - 1))
                        ? MAX_HELD_MAIL_CONTEXT_CHARS - 1
                        : MAX_HELD_MAIL_CONTEXT_CHARS;
                redacted = redacted.substring(0, end);
            }
            List<RenderedApprovalContext.Item> items = new ArrayList<>();
            items.add(new RenderedApprovalContext.Item(EmailReplyReview.REPLY_LABEL, redacted, truncated, EmailReplyReview.REPLY_SOURCE, null,
                    null));
            RenderedApprovalContext rendered = memory.getHitlApprovalContext();
            if (rendered != null && rendered.getItems() != null) {
                items.addAll(rendered.getItems());
            }
            memory.setHitlApprovalContext(RenderedApprovalContext.of(items, rendered != null && rendered.isTruncated()));
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not add the reply under review to the approval context of %s: %s", sanitize(memory.getConversationId()),
                    sanitize(e.getMessage()));
        }
    }

    /** The most of a held mail the approval context shows. */
    static final int MAX_HELD_MAIL_CONTEXT_CHARS = 3000;

    /**
     * How long a pause the email approval gate caused waits before it is rejected.
     */
    static final String EMAIL_GATE_EXPIRY_PROPERTY = "eddi.email.approval-gate.expiry";
    static final String DEFAULT_EMAIL_GATE_EXPIRY = "PT72H";

    /**
     * {@code configured} ({@link ConversationService#emailGateExpiry}) when it is a
     * positive ISO-8601 duration, else {@link #DEFAULT_EMAIL_GATE_EXPIRY}.
     */
    static String emailGateExpiry(String configured) {
        try {
            if (configured != null && !configured.isBlank()) {
                Duration parsed = Duration.parse(configured.trim());
                if (!parsed.isNegative() && !parsed.isZero()) {
                    return configured.trim();
                }
            }
        } catch (RuntimeException e) {
            LOGGER.warnf("%s is not a positive ISO-8601 duration; using %s", EMAIL_GATE_EXPIRY_PROPERTY, DEFAULT_EMAIL_GATE_EXPIRY);
        }
        return DEFAULT_EMAIL_GATE_EXPIRY;
    }

    /**
     * The email approval gate's timeout (email plan v3 §8.1), applied after the
     * agent's: a pause of a mail turn that the email gate caused — the mail waiting
     * before the agent ran, or a tool call it gated — is {@code AUTO_REJECT} after
     * {@code expiry}, whatever the agent's {@code toolApprovals} or rules say. Any
     * other pause of a mail turn keeps the agent's policy, except that it never
     * auto-approves: an {@code AUTO_APPROVE} becomes {@code AUTO_REJECT}. A turn
     * without an email gate is left as it is — except a paused send-out
     * ({@code sendMail}, email plan v3 §10.3), which is {@code AUTO_REJECT} after
     * {@code expiry} even on a target whose policy is {@code none}.
     */
    static void applyEmailGateTimeout(IConversationMemory memory, String expiry) {
        // Reply review (email plan v3 §8.2) whatever the target's approvalPolicy, so
        // also under "none": an expired review sends nothing, never the draft.
        if (EmailReplyReview.pending(memory)) {
            memory.setHitlTimeoutPolicy(HitlTimeoutPolicy.AUTO_REJECT);
            memory.setHitlApprovalTimeout(expiry);
            memory.setHitlPauseReason(EmailReplyReview.reasonOf(memory));
            return;
        }
        PendingToolCallBatch batch = memory.getHitlPendingToolCalls();
        boolean toolPause = ConversationPauseException.PauseOrigin.TOOL_CALL.name().equals(memory.getHitlPauseType());
        boolean sendOut = toolPause && batch != null && batch.getCalls() != null
                && batch.getCalls().stream().anyMatch(SendOutGrant::isSendOutCall);
        EmailApprovalGate.Policy gate = EmailApprovalGate.of(memory);
        if (gate == null && !sendOut) {
            return;
        }
        var step = memory.getCurrentStep();
        boolean preRun = gate != null && step != null && step.getData(EmailApprovalGate.PRE_RUN_MARKER) != null;
        boolean gatedByEmail = gate != null && toolPause && batch != null && batch.getCalls() != null
                && batch.getCalls().stream().anyMatch(call -> EmailApprovalGate.GATE_REASON.equals(call.getGateReason()));
        if (preRun || gatedByEmail || sendOut) {
            memory.setHitlTimeoutPolicy(HitlTimeoutPolicy.AUTO_REJECT);
            memory.setHitlApprovalTimeout(expiry);
            if (preRun) {
                boolean inherited = EmailApprovalGate.PRE_RUN_INHERITED
                        .equals(String.valueOf(step.getData(EmailApprovalGate.PRE_RUN_MARKER).getResult()));
                memory.setHitlPauseReason(inherited
                        ? EmailApprovalGate.INHERITED_PRE_RUN_REASON
                        : gate.pauseReason() != null && !gate.pauseReason().isBlank()
                                ? gate.pauseReason()
                                : EmailApprovalGate.DEFAULT_PRE_RUN_REASON);
            }
        } else if (memory.getHitlTimeoutPolicy() == HitlTimeoutPolicy.AUTO_APPROVE) {
            memory.setHitlTimeoutPolicy(HitlTimeoutPolicy.AUTO_REJECT);
        }
    }

    private void populateTimeoutBookmark(IConversationMemory memory) {
        try {
            memory.setHitlTimeoutPolicy(HitlTimeoutPolicy.WAIT_INDEFINITELY);
            AgentConfiguration agentConfig = readAgentConfigPinned(memory.getAgentId(), memory.getAgentVersion());
            if (agentConfig == null)
                return;
            AgentConfiguration.HitlConfig hitlConfig = agentConfig.getHitlConfig();
            if (hitlConfig == null)
                return;
            // Designer-supplied pause reason answers "what am I approving?" in the
            // approval inbox; the generic reason set at pause time stays otherwise.
            // Scope: apply the agent-level override ONLY for a rule pause (null/RULE
            // pause type). A TOOL_CALL pause keeps its tool-specific reason (built at
            // gate time, including the gated tool names) — the agent-level generic
            // reason would erase that context.
            String pauseType = memory.getHitlPauseType();
            boolean isToolCallPause = ConversationPauseException.PauseOrigin.TOOL_CALL.name().equals(pauseType);
            if (!isToolCallPause && !isNullOrEmpty(hitlConfig.getPauseReason())) {
                memory.setHitlPauseReason(hitlConfig.getPauseReason());
            }
            if (isToolCallPause) {
                // Tool-pause timeout policy has its OWN scoping (Task 10): a TOOL_CALL
                // pause resolves from toolApprovals when it carries an explicit override,
                // otherwise it inherits the outer hitlConfig — EXCEPT an inherited
                // AUTO_APPROVE is demoted to WAIT_INDEFINITELY. Auto-approving a gated
                // tool call on a silent timeout is exactly the un-reviewed side effect
                // the gate exists to prevent, so an inherited AUTO_APPROVE (which the
                // designer set for RULE pauses, warned about at save time in Task 3) must
                // NOT auto-execute the tool. An EXPLICIT toolApprovals.timeoutPolicy=
                // AUTO_APPROVE is honored — the designer opted in at the tool level.
                applyEffectiveToolTimeoutPolicy(memory, hitlConfig);
                return;
            }
            if (hitlConfig.getTimeoutPolicy() == null)
                return;
            memory.setHitlTimeoutPolicy(hitlConfig.getTimeoutPolicy());
            memory.setHitlApprovalTimeout(hitlConfig.getApprovalTimeout());
        } catch (Exception e) {
            LOGGER.warnf("Could not populate HITL timeout bookmark for %s: %s",
                    sanitize(memory.getConversationId()), sanitize(e.getMessage()));
        }
    }

    /**
     * Task 10 — resolves the EFFECTIVE tool-pause timeout policy and writes it into
     * the memory bookmark. Precedence:
     * <ol>
     * <li>the governing {@code toolApprovals.rules} entry's {@code timeoutPolicy} —
     * the most specific statement there is, resolved at gate time and carried on
     * the batch (iteration 1);</li>
     * <li>an explicit {@code toolApprovals.timeoutPolicy} (with its own
     * {@code approvalTimeout}) wins verbatim — an explicit AUTO_APPROVE is
     * honored;</li>
     * <li>otherwise inherit the outer {@code hitlConfig.timeoutPolicy}/
     * {@code approvalTimeout}, but demote an inherited {@code AUTO_APPROVE} to
     * {@code WAIT_INDEFINITELY} so a silent timeout never auto-executes a gated
     * tool call.</li>
     * </ol>
     * The timeout resolves down the same chain independently, so a rule that states
     * only a policy still inherits a duration.
     * <p>
     * Absent config on every level leaves the default WAIT_INDEFINITELY already set
     * by the caller.
     */
    void applyEffectiveToolTimeoutPolicy(IConversationMemory memory, AgentConfiguration.HitlConfig hitlConfig) {
        // Fix #1: the TOOL-LEVEL source is the config that ACTUALLY gated the paused
        // batch — the task-level override rides on the batch (persisted by
        // ToolApprovalGateSupport.buildPendingBatch). Prefer it; fall back to the
        // agent-level hitlConfig.toolApprovals for a legacy batch (null field) or a
        // null batch. The inherit-from-outer fallback and the AUTO_APPROVE-demotion
        // below still read the OUTER hitlConfig — Task 10 semantics unchanged.
        ToolApprovalsConfig toolApprovals = effectiveToolApprovals(memory, hitlConfig);
        PendingToolCallBatch pendingBatch = memory.getHitlPendingToolCalls();
        ToolApprovalsConfig.ApprovalRule rule = pendingBatch != null ? pendingBatch.getEffectiveRule() : null;
        // The duration resolves down its own chain, independently of which branch
        // decides the policy: rule → toolApprovals → outer hitlConfig. Computed once
        // rather than repeated per branch — three identical copies would drift, and a
        // rule stating only "AUTO_REJECT" must still inherit a duration or the policy
        // never fires.
        //
        // Blank-aware on purpose: HitlConfigValidation treats a whitespace-only
        // approvalTimeout as ABSENT (isBlank) when deciding whether a finite rule may
        // inherit the enclosing duration, so it saves cleanly. If resolution here
        // treated it as PRESENT (isEmpty), it would win the chain, Duration.parse
        // would throw inside scheduleHitlTimeout, no schedule would be armed, and the
        // finite policy would silently degrade to wait-forever while the bookmark
        // still reported the finite policy name.
        String effectiveTimeout = firstNonBlank(
                rule != null ? rule.getApprovalTimeout() : null,
                toolApprovals != null ? toolApprovals.getApprovalTimeout() : null,
                hitlConfig.getApprovalTimeout());

        // What a gated call that no rule speaks for gets: an explicit tool-level
        // override verbatim (AUTO_APPROVE included), else the outer policy with an
        // inherited AUTO_APPROVE demoted to WAIT_INDEFINITELY; nothing at all waits.
        HitlTimeoutPolicy inheritedPolicy;
        if (toolApprovals != null && toolApprovals.getTimeoutPolicy() != null) {
            inheritedPolicy = toolApprovals.getTimeoutPolicy();
        } else {
            inheritedPolicy = hitlConfig.getTimeoutPolicy();
            if (inheritedPolicy == HitlTimeoutPolicy.AUTO_APPROVE) {
                inheritedPolicy = HitlTimeoutPolicy.WAIT_INDEFINITELY;
            }
        }
        if (inheritedPolicy == null) {
            inheritedPolicy = HitlTimeoutPolicy.WAIT_INDEFINITELY;
        }

        HitlTimeoutPolicy effectivePolicy;
        if (rule != null && rule.getTimeoutPolicy() != null) {
            // Most specific statement in the config — honored verbatim, AUTO_APPROVE
            // included: naming one endpoint and giving it a policy is as explicit as a
            // designer can be.
            effectivePolicy = rule.getTimeoutPolicy();
            // But the governing rule is reduced from the MATCHED calls only. A batch
            // that also carries a gated call no rule (or no policy-stating rule) covers
            // pauses together with it, and that call's own policy is the inherited one:
            // an AUTO_APPROVE rule for one endpoint must not auto-execute an unrelated
            // call bundled into the same model message. Strictest wins, as between
            // rules (ToolApprovalRules).
            if (anyCallInheritsPolicy(pendingBatch, rule, toolApprovals) && strictness(inheritedPolicy) > strictness(effectivePolicy)) {
                effectivePolicy = inheritedPolicy;
            }
        } else {
            effectivePolicy = inheritedPolicy;
        }
        // A batch carrying a mandatory call (MandatoryApprovalRule) is never
        // auto-approved on a silent timeout, whatever any level of the config says —
        // the approval it needs cannot come from a timer.
        if (effectivePolicy == HitlTimeoutPolicy.AUTO_APPROVE && hasMandatoryCall(pendingBatch)) {
            effectivePolicy = HitlTimeoutPolicy.WAIT_INDEFINITELY;
        }
        // The same for a call the gate held because its category is suspended (its
        // gate reason says so): it waits for a person. Decided here, on the call,
        // because a call takes its policy from the most specific rule that matches
        // it, which need not be the suspension's own WAIT_INDEFINITELY rule.
        if (effectivePolicy == HitlTimeoutPolicy.AUTO_APPROVE && hasSuspendedCall(pendingBatch)) {
            effectivePolicy = HitlTimeoutPolicy.WAIT_INDEFINITELY;
        }
        memory.setHitlTimeoutPolicy(effectivePolicy);
        // No duration under WAIT_INDEFINITELY: nothing decides the pause on a timer,
        // and
        // approval-status / list_pending_approvals would show pausedAt +
        // approvalTimeout
        // as a deadline that never fires (an inherited AUTO_APPROVE demoted here).
        memory.setHitlApprovalTimeout(effectivePolicy == HitlTimeoutPolicy.WAIT_INDEFINITELY ? null : effectiveTimeout);
    }

    /** Whether the batch holds a call a mandatory-approval rule gated. */
    static boolean hasMandatoryCall(PendingToolCallBatch batch) {
        if (batch == null || batch.getCalls() == null) {
            return false;
        }
        for (PendingToolCallBatch.PendingToolCall call : batch.getCalls()) {
            if (call != null && call.isMandatory()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether the batch holds a call that was gated because its category is
     * suspended ({@code SuspendedGate}), as its gate reason records.
     */
    static boolean hasSuspendedCall(PendingToolCallBatch batch) {
        if (batch == null || batch.getCalls() == null) {
            return false;
        }
        for (PendingToolCallBatch.PendingToolCall call : batch.getCalls()) {
            if (call != null && call.getGateReason() != null && call.getGateReason().startsWith(SuspendedGate.REASON_PREFIX)) {
                return true;
            }
        }
        return false;
    }

    /**
     * An administrator approving a mandatory call for the conversation's user is
     * never silent: besides the decision's audit entry ({@code actingAs},
     * {@code approvedBy}, {@code onBehalfOf}), one INFO line carries the same
     * fields — the trail that survives when the audit ledger is disabled.
     */
    static void logAdminOnBehalf(String conversationId, HitlDecision decision) {
        MandatoryApprovalAttribution mandatory = decision.getMandatoryApproval();
        if (mandatory == null || mandatory.actingAs() != MandatoryApprovalAttribution.ActingAs.ADMIN_ON_BEHALF) {
            return;
        }
        LOGGER.infof("hitl.mandatory.admin_on_behalf conversation=%s approvedBy=%s onBehalfOf=%s actingAs=%s", sanitize(conversationId),
                sanitize(mandatory.approvedBy()), sanitize(mandatory.onBehalfOf()), mandatory.actingAs().name());
    }

    /**
     * Whether some gated call of the batch is governed by no rule that states a
     * timeout policy — so it inherits the scalar policy. A call whose recorded rule
     * can no longer be found in the config counts as inheriting.
     */
    private static boolean anyCallInheritsPolicy(PendingToolCallBatch batch, ToolApprovalsConfig.ApprovalRule governing,
                                                 ToolApprovalsConfig toolApprovals) {
        if (batch == null || batch.getCalls() == null) {
            return false;
        }
        for (var call : batch.getCalls()) {
            if (call == null) {
                continue;
            }
            String matched = call.getMatchedRule();
            if (matched == null) {
                return true;
            }
            // The rule a call selected is the FIRST one with its match string: rules of
            // equal match sort stably (ToolApprovalRules), and the strict merge puts a
            // task's rules before the agent's. A later rule with the same match is
            // shadowed, so its policy says nothing about this call.
            boolean statesPolicy = matched.equals(governing.getMatch())
                    || toolApprovals != null && toolApprovals.getRules() != null && toolApprovals.getRules().stream()
                            .filter(r -> r != null && matched.equals(r.getMatch())).findFirst()
                            .map(r -> r.getTimeoutPolicy() != null).orElse(false);
            if (!statesPolicy) {
                return true;
            }
        }
        return false;
    }

    /**
     * How much of the human's decision a timeout policy takes, ascending — the
     * order {@code ToolApprovalRules} reduces a batch's rules by. Only AUTO_APPROVE
     * produces an unreviewed side effect, so it is the least strict.
     */
    private static int strictness(HitlTimeoutPolicy policy) {
        return switch (policy) {
            case AUTO_APPROVE -> 1;
            case AUTO_REJECT -> 2;
            case ABORT -> 3;
            case WAIT_INDEFINITELY -> 4;
        };
    }

    /**
     * First value that is neither null nor blank, or null. Blank-aware because
     * {@code RuntimeUtilities.isNullOrEmpty} is not: a whitespace-only duration
     * saves as "absent" and must resolve as absent too.
     */
    static String firstNonBlank(String... candidates) {
        for (String candidate : candidates) {
            if (candidate != null && !candidate.isBlank()) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * Fix #1: resolves the TASK-SCOPED effective tool-approval config for a paused
     * batch. Returns the config the batch carries (persisted at gate time — the
     * task-level override when the paused task set one, else the agent-level
     * default). Falls back to the agent-level {@code hitlConfig.toolApprovals} when
     * the batch is null (never populated) or carries a null effective config (a
     * legacy pre-fix batch) — so those paths resolve EXACTLY as before the fix.
     */
    static ToolApprovalsConfig effectiveToolApprovals(
                                                      IConversationMemory memory,
                                                      AgentConfiguration.HitlConfig hitlConfig) {
        PendingToolCallBatch batch = memory.getHitlPendingToolCalls();
        if (batch != null && batch.getEffectiveToolApprovals() != null) {
            return batch.getEffectiveToolApprovals();
        }
        return hitlConfig != null ? hitlConfig.getToolApprovals() : null;
    }

    /**
     * Carries the agent-level {@code hitlConfig.toolApprovals} config onto the live
     * memory as a transient carrier (never persisted) so the tool-approval gate in
     * {@code LlmTask}/{@code AgentOrchestrator} can resolve its effective config
     * before the pipeline runs. Reads the PINNED agent version (parity with
     * {@link #populateHitlTimeoutBookmark}). Absent config leaves the carrier null
     * (gate inert — byte-identical to the pre-HITL path).
     */
    void populateToolApprovalsConfig(IConversationMemory memory) {
        try {
            var lookup = lookupAgentConfigPinned(memory.getAgentId(), memory.getAgentVersion());
            // A FAILED read is not "no policy". Collapsing the two left the carrier
            // null, which makes the gate wholly inert — so a store blip while
            // resuming became a window in which every write executed unapproved.
            // Fail closed on not-knowing; see ToolApprovalsConfig#UNDETERMINED.
            if (lookup.readFailed()) {
                LOGGER.warnf("Could not read the tool-approval policy for %s — gating every tool call until it can be read",
                        sanitize(memory.getConversationId()));
                memory.setAgentToolApprovalsConfig(ToolApprovalsConfig.UNDETERMINED);
                return;
            }
            AgentConfiguration agentConfig = lookup.config();
            if (agentConfig == null || agentConfig.getHitlConfig() == null) {
                memory.setAgentToolApprovalsConfig(null);
                memory.setHitlRevisionPolicy(null);
                return;
            }
            memory.setAgentToolApprovalsConfig(agentConfig.getHitlConfig().getToolApprovals());
            // onRejection rides on the same pinned read; null (the default SKIP)
            // captures nothing, so an agent that did not opt in is unchanged.
            memory.setHitlRevisionPolicy(HitlRevisionPolicy.of(agentConfig.getHitlConfig()));
        } catch (Exception e) {
            // Same reasoning: this catch used to leave the carrier untouched (null on
            // a fresh memory), which is the fail-open again by a different route.
            LOGGER.warnf("Could not populate tool-approval config for %s: %s — gating every tool call",
                    sanitize(memory.getConversationId()), sanitize(e.getMessage()));
            memory.setAgentToolApprovalsConfig(ToolApprovalsConfig.UNDETERMINED);
        }
    }

    /** Reads the agent config at the pinned version, falling back to the latest. */
    AgentConfiguration readAgentConfigPinned(String agentId, Integer agentVersion) {
        return lookupAgentConfigPinned(agentId, agentVersion).config();
    }

    /**
     * An agent-config read, together with whether it actually FAILED.
     * <p>
     * {@link #readAgentConfigPinned} collapses both outcomes to {@code null}, which
     * is fine for callers that only want a best-effort config. It is not fine for
     * the approval gate: there, "no config" means run ungated, and "could not read"
     * has to mean the opposite. See {@link #populateToolApprovalsConfig}.
     *
     * @param readFailed
     *            true when the store ERRORED, at either step. An agent (or a pinned
     *            version) that genuinely does not exist yields
     *            {@code (config, false)} — absence is an answer, not a failure to
     *            obtain one.
     */
    record AgentConfigLookup(AgentConfiguration config, boolean readFailed) {
    }

    AgentConfigLookup lookupAgentConfigPinned(String agentId, Integer agentVersion) {
        try {
            if (agentVersion != null && agentVersion > 0) {
                // A stored version never changes, so it is read once and then served from
                // memory (see AgentConfigurationCache) — this runs on every turn.
                var cache = conversationService.agentConfigurationCache;
                return new AgentConfigLookup(cache != null ? cache.read(agentId, agentVersion) : agentStore.read(agentId, agentVersion), false);
            }
        } catch (IResourceStore.ResourceNotFoundException pinnedGone) {
            // The pinned VERSION is genuinely absent (deleted, or never existed).
            // That is an answer, so falling back to the latest is legitimate.
            LOGGER.debugf("Pinned agent config %s v%s does not exist, falling back to latest", agentId, agentVersion);
        } catch (Exception pinnedError) {
            // Anything else means the store could not answer for the PINNED version.
            // Falling through to the latest would then silently swap in a DIFFERENT
            // version's policy — and a later version may have relaxed the gate the
            // conversation is pinned to. Report the failure instead; the caller that
            // cares (populateToolApprovalsConfig) fails closed on it.
            LOGGER.warnf("Could not read the pinned agent config %s v%s: %s",
                    sanitize(agentId), agentVersion, sanitize(pinnedError.getMessage()));
            return new AgentConfigLookup(null, true);
        }
        try {
            IResourceStore.IResourceId currentId = agentStore.getCurrentResourceId(agentId);
            return new AgentConfigLookup(currentId != null ? agentStore.read(agentId, currentId.getVersion()) : null, false);
        } catch (IResourceStore.ResourceNotFoundException absent) {
            // The agent itself is gone — again an answer, not a store failure.
            LOGGER.debugf("Agent config %s does not exist", agentId);
            return new AgentConfigLookup(null, false);
        } catch (Exception e) {
            LOGGER.warnf("Could not read agent config %s: %s", sanitize(agentId), sanitize(e.getMessage()));
            return new AgentConfigLookup(null, true);
        }
    }
    public ConversationMemorySnapshot getConversationMemorySnapshot(String conversationId)
            throws ResourceStoreException, ResourceNotFoundException {
        var snapshot = conversationMemoryStore.loadConversationMemorySnapshot(conversationId);
        if (snapshot == null) {
            throw new ResourceNotFoundException("Conversation not found: " + conversationId);
        }
        return snapshot;
    }
    public List<PendingApprovalSummary> listPendingApprovals(int limit)
            throws ResourceStoreException {
        // #17: bounded, projection-based listing — never deserializes full
        // conversation documents on the Mongo backend.
        return conversationMemoryStore.findPendingApprovalSummaries(Math.max(1, Math.min(limit, 1000)));
    }
    public List<PendingApprovalSummary> listPendingApprovals(String ownerUserId, int limit)
            throws ResourceStoreException {
        // Owner filter is pushed into the query so the limit applies AFTER the
        // restriction — a non-admin inbox can't be starved by others' backlog.
        return conversationMemoryStore.findPendingApprovalSummaries(ownerUserId, Math.max(1, Math.min(limit, 1000)));
    }

    /**
     * Minimum delay before a past-due re-armed timeout fires (mirrors crash
     * recovery).
     */
    static final Duration HITL_REARM_GRACE = Duration.ofMinutes(2);

    /**
     * Creates a one-shot schedule that fires the {@link HitlTimeoutHandler} when
     * the configured approval timeout expires. Reads the policy from the memory's
     * HITL BOOKMARK (populated by {@link #populateHitlTimeoutBookmark} just before
     * — single config resolution per pause, and bookmark and schedule can never
     * diverge). No-ops without a finite policy + timeout.
     * <p>
     * G7: the deadline is anchored to the ORIGINAL pause time ({@code pausedAt +
     * timeout}) when the bookmark carries a pausedAt — so a
     * restore-after-failed-resume re-arms at the same absolute due time
     * approval-status reports, instead of silently extending it by another full
     * timeout. A past-due deadline is clamped to {@code now + grace} (mirrors crash
     * recovery's rearmSchedule). A fresh pause has pausedAt ≈ now, so this reduces
     * to now + timeout.
     */
    void scheduleHitlTimeout(String conversationId, IConversationMemory memory) {
        scheduleHitlTimeout(conversationId, new PauseTimeout(memory.getAgentId(), memory.getHitlTimeoutPolicy(),
                memory.getHitlApprovalTimeout(), memory.getHitlPausedAt(), 0));
    }

    /**
     * A resume whose outcome was discarded because another writer moved the
     * conversation off IN_PROGRESS deleted the pause's timeout row before it ran.
     * When the store now holds that same pause again (another writer restored it —
     * the startup recovery, or a failed resume's restore), it gets a timeout again,
     * built from the STORED bookmark, unless a row that can still fire exists. A
     * conversation that ended, was interrupted or paused on another request is left
     * alone: the first has no pause, the last armed its own timeout.
     */
    void rearmTimeoutOfRestoredPause(String conversationId, String settledPauseId) {
        try {
            var stored = conversationMemoryStore.loadConversationMemorySnapshot(conversationId);
            if (stored == null || stored.getConversationState() != ConversationState.AWAITING_HUMAN || settledPauseId == null
                    || !settledPauseId.equals(HitlDecision.pauseIdOf(stored.getHitlPausedAt()))) {
                return;
            }
            HitlTimeoutPolicy policy = stored.getHitlTimeoutPolicy();
            if (policy == null || policy == HitlTimeoutPolicy.WAIT_INDEFINITELY) {
                return;
            }
            // The recovery's own re-arm, not a create of our own: it keeps an armed row or
            // one a
            // person disabled, replaces a spent one, and re-checks the pause around the
            // create,
            // so it cannot race the startup pass or a person's decision into a second row.
            HitlCrashRecoveryObserver recovery = conversationService.hitlCrashRecovery();
            if (recovery == null) {
                LOGGER.errorf("The discarded resume of conversation %s disarmed the timeout of the pause that was restored "
                        + "meanwhile, and no recovery is available to re-arm it — it waits until crash recovery runs",
                        sanitize(conversationId));
                meterRegistry.counter(METRIC_TIMEOUT_ARM_FAILURES, "surface", HitlSchedules.SURFACE_REGULAR).increment();
                return;
            }
            if (recovery.rearmRestoredRegularPause(conversationId, stored.getAgentId(), policy.name(), stored.getHitlApprovalTimeout(),
                    stored.getHitlPausedAt())) {
                LOGGER.warnf("The discarded resume of conversation %s had disarmed the timeout of the pause that was restored "
                        + "meanwhile — re-armed it (policy: %s)", sanitize(conversationId), policy.name());
            }
        } catch (Exception e) {
            LOGGER.errorf("Could not re-arm the timeout of the restored pause of conversation %s — the pause waits without its "
                    + "timeout until crash recovery re-arms it: %s", sanitize(conversationId), sanitize(e.getMessage()));
            meterRegistry.counter(METRIC_TIMEOUT_ARM_FAILURES, "surface", HitlSchedules.SURFACE_REGULAR).increment();
        }
    }

    private void scheduleHitlTimeout(String conversationId, PauseTimeout pauseTimeout) {
        String agentId = pauseTimeout.agentId();
        HitlTimeoutPolicy policy = pauseTimeout.policy();
        String timeoutStr = pauseTimeout.approvalTimeout();
        Instant pausedAt = pauseTimeout.pausedAt();
        int unapplied = pauseTimeout.unapplied();
        try {
            if (timeoutStr == null || timeoutStr.isBlank() || policy == null
                    || policy == HitlTimeoutPolicy.WAIT_INDEFINITELY) {
                return;
            }

            Duration timeout = Duration.parse(timeoutStr);
            Instant now = Instant.now();
            Instant fireAt = pausedAt != null ? pausedAt.plus(timeout) : now.plus(timeout);
            // Clamp ONLY a past-due deadline (a restore-after-failed-resume or crash
            // recovery re-arm whose original pausedAt+timeout already elapsed) up to a
            // small grace window. A FRESH pause has pausedAt ≈ now, so fireAt is in the
            // future and must be honored as configured — clamping it to the grace floor
            // would silently raise any approvalTimeout shorter than the grace (e.g.
            // PT30S, which HitlConfigValidation explicitly permits) to 2 minutes.
            if (fireAt.isBefore(now)) {
                fireAt = now.plus(HITL_REARM_GRACE);
            }
            // The automatic decisions on this pause so far came to nothing: wait longer
            // each time, and in the end stop. The row is kept, switched off, because crash
            // recovery re-creates a missing one but leaves a disabled one alone.
            boolean stopped = unapplied >= MAX_UNAPPLIED_TIMEOUT_DECISIONS;
            if (unapplied > 0) {
                Instant earliest = now.plus(unappliedBackoff(unapplied));
                fireAt = fireAt.isBefore(earliest) ? earliest : fireAt;
            }

            var schedule = new ScheduleConfiguration();
            schedule.setName(HitlSchedules.regularTimeoutScheduleName(conversationId));
            schedule.setAgentId(agentId);
            schedule.setOneTimeAt(fireAt.toString());
            schedule.setEnabled(!stopped);
            schedule.setNextFire(fireAt);
            schedule.setCreatedAt(Instant.now());
            Map<String, Object> metadata = HitlSchedules.timeoutMetadata(policy.name(), HitlSchedules.SURFACE_REGULAR, conversationId,
                    HitlDecision.pauseIdOf(pausedAt));
            if (unapplied > 0) {
                metadata.put(METADATA_UNAPPLIED_KEY, unapplied);
            }
            schedule.setMetadata(metadata);
            scheduleStore.createSchedule(schedule);
            if (stopped) {
                LOGGER.errorf("%d automatic decisions (%s) on the pause of conversation %s could not be applied — its timeout is switched "
                        + "off and the pause waits for a person. Check that EDDI can read and write its execution journal, then decide "
                        + "the approval or cancel the conversation", unapplied, policy.name(), sanitize(conversationId));
                return;
            }
            LOGGER.infof("Scheduled HITL timeout for conversation %s at %s (policy: %s)",
                    sanitize(conversationId), fireAt, policy.name());
        } catch (Exception e) {
            // The pause stands without its timeout until crash recovery re-creates the
            // missing schedule (the cluster sweep within one interval, a single node at
            // its next start) — so make the gap visible instead of a routine WARN.
            LOGGER.errorf("Failed to schedule HITL timeout for conversation %s — the pause waits without its timeout "
                    + "until crash recovery re-arms it: %s", sanitize(conversationId), sanitize(e.getMessage()));
            meterRegistry.counter(METRIC_TIMEOUT_ARM_FAILURES, "surface", HitlSchedules.SURFACE_REGULAR).increment();
        }
    }

    /** Counter: an approval timeout that could not be scheduled at pause time. */
    static final String METRIC_TIMEOUT_ARM_FAILURES = "eddi_hitl_timeout_arm_failures";

    /**
     * Deletes any existing HITL timeout schedule for the given conversation. Called
     * on resume and cancel to prevent stale fires and duplicate schedules.
     */
    void deleteHitlTimeoutSchedule(String conversationId) {
        try {
            int deleted = scheduleStore.deleteSchedulesByName(HitlSchedules.regularTimeoutScheduleName(conversationId));
            if (deleted > 0) {
                LOGGER.infof("Cleaned up %d HITL timeout schedule(s) for conversation %s", deleted, sanitize(conversationId));
            }
        } catch (Exception e) {
            LOGGER.warnf("Failed to delete HITL timeout schedule for conversation %s: %s",
                    sanitize(conversationId), e.getMessage());
        }
    }
}
