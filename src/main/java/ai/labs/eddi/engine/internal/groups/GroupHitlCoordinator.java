/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal.groups;

import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.IGroupConversationStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DiscussionPhase;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.HumanTurnSkipReasons;
import ai.labs.eddi.configs.groups.model.GroupConversation.GroupConversationState;
import ai.labs.eddi.configs.groups.model.GroupConversation.HitlPauseType;
import ai.labs.eddi.configs.groups.model.GroupConversation.TranscriptEntry;
import ai.labs.eddi.configs.groups.model.GroupConversation.TranscriptEntryType;
import ai.labs.eddi.configs.groups.model.SharedTaskList;
import ai.labs.eddi.configs.hitl.HitlRejectionPolicy;
import ai.labs.eddi.configs.hitl.HitlTimeoutPolicy;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDiscussionEventListener;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDiscussionException;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupPauseMismatchException;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupPlanMismatchException;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.hitl.HitlPauseIdPolicy;
import ai.labs.eddi.engine.hitl.HitlPlanBinding;
import ai.labs.eddi.engine.hitl.HitlPlanHash;
import ai.labs.eddi.engine.hitl.HitlSchedules;
import ai.labs.eddi.engine.hitl.audit.HitlApprovalAudit;
import ai.labs.eddi.engine.hitl.context.GroupApprovalContextRenderer;
import ai.labs.eddi.engine.hitl.context.RenderedApprovalContext;
import ai.labs.eddi.engine.hitl.review.HitlDecisionRecords;
import ai.labs.eddi.engine.internal.GroupApprovalRequest;
import ai.labs.eddi.engine.internal.GroupConversationService;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink;
import ai.labs.eddi.engine.lifecycle.model.ControlSignal;
import ai.labs.eddi.engine.lifecycle.model.DiscussionControlToken;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.engine.security.CallerIdentity;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.utils.LogSanitizer;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.stream.Collectors;

/**
 * HITL (human-in-the-loop) lifecycle for group discussions: pause commit,
 * no-progress detection, cancel-signal races, timeout scheduling, and the
 * cancel/resume public entry points plus their compliance audit trail.
 * <p>
 * Unites two regions of {@code GroupConversationService} that were textually
 * non-adjacent but mutually dependent — the pause/cancel-race helpers
 * ({@code executeDiscussion} calls into) and the {@code cancelDiscussion}/
 * {@code resumeDiscussion} public surface — into one cohesive class. Extracted
 * (Wave R, R1 step 7) as a pure move — no behavior change; every lock ordering,
 * CAS pattern, and race-window comment carries over unchanged.
 * <p>
 * Holds a back-reference to the concrete {@link GroupConversationService} for
 * the calls that stay on the facade: {@code executeDiscussion} (the phase loop
 * {@code resumeDiscussion} re-enters), {@code effectivePhases},
 * {@code resolveParticipants} / {@code rosterWithRecruits},
 * {@code approvalContextRenderer}, {@code planHashStrict},
 * {@code announceUserEvents} and {@code cleanupEphemeralAgents}. Same safety
 * argument as {@link MemberTurnExecutor}'s self-reference — this class's
 * constructor only stores it, never invokes a method on it before the facade's
 * own constructor (and therefore full field initialization) completes.
 * <p>
 * {@code discussionControls} and the virtual-thread {@link ExecutorService} are
 * shared by reference, not owned — {@code GroupConversationService} and its
 * other collaborators (e.g. {@link TaskForceEngine}) read/write the same map,
 * and the facade keeps the {@code @PreDestroy} shutdown hook for the executor.
 */
public class GroupHitlCoordinator {

    private static final Logger LOGGER = Logger.getLogger(GroupHitlCoordinator.class);

    /**
     * Minimum delay before a past-due re-armed group timeout fires (mirrors crash
     * recovery).
     */
    private static final Duration GROUP_HITL_REARM_GRACE = Duration.ofMinutes(2);

    private final IAgentGroupStore groupStore;
    private final IGroupConversationStore conversationStore;
    private final IScheduleStore scheduleStore;
    private final AuditLedgerService auditLedgerService;
    /**
     * The {@code hitl.approval} audit contract (schema 2) — see HitlApprovalAudit.
     */
    private final HitlApprovalAudit approvalAudit;
    private final GroupSigningGuard signingGuard;
    private final ConcurrentHashMap<String, DiscussionControlToken> discussionControls;
    private final ExecutorService executorService;
    private final CallerIdentityContext callerIdentityContext;
    private final GroupConversationService groupConversationService;
    private final Counter counterGroupHitlPause;
    private final Counter counterGroupHitlResume;
    private final Counter counterGroupFailure;
    private GroupTieBreakPauses tieBreakPauses;
    private GroupApprovedResultActions approvedResultActions;

    public GroupHitlCoordinator(IAgentGroupStore groupStore, IGroupConversationStore conversationStore,
            IScheduleStore scheduleStore, AuditLedgerService auditLedgerService, GroupSigningGuard signingGuard,
            ConcurrentHashMap<String, DiscussionControlToken> discussionControls, ExecutorService executorService,
            CallerIdentityContext callerIdentityContext, GroupConversationService groupConversationService,
            Counter counterGroupHitlPause, Counter counterGroupHitlResume, Counter counterGroupFailure) {
        this.groupStore = groupStore;
        this.conversationStore = conversationStore;
        this.scheduleStore = scheduleStore;
        this.auditLedgerService = auditLedgerService;
        this.approvalAudit = new HitlApprovalAudit(auditLedgerService);
        this.signingGuard = signingGuard;
        this.discussionControls = discussionControls;
        this.executorService = executorService;
        this.callerIdentityContext = callerIdentityContext;
        this.groupConversationService = groupConversationService;
        this.counterGroupHitlPause = counterGroupHitlPause;
        this.counterGroupHitlResume = counterGroupHitlResume;
        this.counterGroupFailure = counterGroupFailure;
    }

    /**
     * Wires the {@code tiePolicy: HUMAN_DECIDES} pause handling. A setter so the
     * coordinator's construction sites stay as they are; without it a tie-break
     * pause cannot be committed or resolved.
     */
    public void setTieBreakPauses(GroupTieBreakPauses tieBreakPauses) {
        this.tieBreakPauses = tieBreakPauses;
    }

    /**
     * Set by the facade; null in tests built without one (nothing is counted then).
     */
    private MeterRegistry meterRegistry;

    public void setMeterRegistry(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    /**
     * A pause whose timeout could not be scheduled waits without one until crash
     * recovery re-creates it: logged at ERROR and counted, as on the regular
     * surface.
     */
    private void timeoutArmFailed(String surface, GroupConversation gc, Exception e) {
        LOGGER.errorf("Failed to schedule the %s timeout for %s — the pause waits without it until crash recovery re-arms it: %s",
                surface, LogSanitizer.sanitize(gc.getId()), LogSanitizer.sanitize(e.getMessage()));
        if (meterRegistry != null) {
            meterRegistry.counter("eddi_hitl_timeout_arm_failures", "surface", surface).increment();
        }
    }

    /**
     * Wires approved-result actions ({@code phase.onApproved}). A setter for the
     * same reason as {@link #setTieBreakPauses}; without it an approved task runs
     * nothing.
     */
    public void setApprovedResultActions(GroupApprovedResultActions approvedResultActions) {
        this.approvedResultActions = approvedResultActions;
    }

    /**
     * Settles the approved-result actions the discussion owes (see
     * {@link GroupApprovedResultActions#runOwed}) — called on a resumed leg before
     * the phase loop re-enters, so a dependent task never starts before the action
     * of the task it depends on has run (or failed it).
     */
    private void runOwedApprovedResultActions(GroupConversation gc) {
        if (approvedResultActions == null) {
            return;
        }
        approvedResultActions.runOwed(gc, conversationStore, () -> {
            DiscussionControlToken token = discussionControls.get(gc.getId());
            return token != null && token.isCancelled();
        });
    }

    /**
     * Commits a tied vote's human tie-break pause — see
     * {@link GroupTieBreakPauses#commit}.
     */
    public void commitTieBreakPause(GroupConversation gc, int phaseIdx, int repeatIdx, DiscussionPhase phase,
                                    HumanTieBreakEngine.PendingTieBreak tieBreak, int currentTurnCount,
                                    GroupDiscussionEventListener listener)
            throws IResourceStore.ResourceStoreException {
        tieBreakPauses.commit(gc, phaseIdx, repeatIdx, phase, tieBreak, currentTurnCount, listener);
    }

    // =================================================================
    // Pause commit, no-progress guard, cancel-signal races
    // =================================================================

    /**
     * Fires the cancelled event so SSE subscribers see the terminal state and can
     * close their streams (previously CancelledEvent existed but was never emitted,
     * leaving /discuss/stream clients hanging after a cancel).
     */
    public void notifyCancelled(GroupConversation gc, GroupDiscussionEventListener listener) {
        if (listener != null) {
            listener.onCancelled(new GroupConversationEventSink.CancelledEvent(
                    "Discussion cancelled", gc.getUserId()));
        }
    }

    /**
     * Cross-pod terminal-override check for a phase boundary (#27/#45). Group
     * control is per-pod (discussionControls is process-local), so a cancel/ABORT
     * landing on another pod flips only the persisted state — the running leg never
     * sees it and its next whole-document write would resurrect the running state
     * and clobber concurrent transcript writes. Re-reads the persisted state at the
     * boundary: if another writer moved it to a terminal state, the leg stops and
     * honors it (notifying the listener on a cancel). Best-effort: a store read
     * failure keeps the leg running (the local token path still applies).
     *
     * @return true if the persisted state is terminal and this leg should stop
     */
    public boolean persistedTerminalOverride(GroupConversation gc, GroupDiscussionEventListener listener) {
        try {
            var persistedState = conversationStore.read(gc.getId()).getState();
            if (persistedState == GroupConversationState.CANCELLED
                    || persistedState == GroupConversationState.FAILED
                    || persistedState == GroupConversationState.REJECTED
                    || persistedState == GroupConversationState.COMPLETED
                    // CLOSED is terminal too: without it, a leg that keeps running past a
                    // concurrent close would fall through to the unconditional whole-document
                    // write below and RESURRECT the closed conversation (its member
                    // conversations are already ended and its ephemeral agents deleted).
                    || persistedState == GroupConversationState.CLOSED) {
                // Align the in-memory state with the terminal value another pod/writer
                // committed so executeDiscussion's finally makes the correct ephemeral-
                // agent cleanup decision — this leg's gc is otherwise still a running
                // state (IN_PROGRESS/SYNTHESIZING) and cleanup would be skipped. (CLOSED
                // is deliberately NOT in the finally's cleanup set — close already
                // reclaimed the agents.)
                gc.setState(persistedState);
                LOGGER.infof("Group discussion %s was moved to %s elsewhere — stopping this leg at the phase boundary",
                        LogSanitizer.sanitize(gc.getId()), persistedState);
                if (persistedState == GroupConversationState.CANCELLED) {
                    notifyCancelled(gc, listener);
                }
                return true;
            }
        } catch (Exception e) {
            LOGGER.debugf("Phase-boundary persisted-state re-check failed for %s: %s (continuing)",
                    LogSanitizer.sanitize(gc.getId()), LogSanitizer.sanitize(e.getMessage()));
        }
        return false;
    }

    /**
     * Commits an HITL pause to the group conversation — sets AWAITING_APPROVAL,
     * records pause metadata, persists, and fires the SSE event.
     */
    public void commitPause(GroupConversation gc, int phaseIdx,
                            AgentGroupConfiguration.DiscussionPhase phase,
                            String granularity, int currentTurnCount,
                            GroupDiscussionEventListener listener,
                            AgentGroupConfiguration config)
            throws IResourceStore.ResourceStoreException {
        gc.setState(GroupConversationState.AWAITING_APPROVAL);
        gc.setPausedAt(Instant.now());
        gc.setPausedAtPhaseIndex(phaseIdx);
        gc.setPausedPhaseName(phase.name());
        gc.setPausedTurnCount(currentTurnCount);
        gc.setHitlPauseType(HitlPauseType.valueOf(granularity));
        gc.setHitlPauseReason("Requires human approval (" + granularity + ") — phase: " + phase.name());
        // Phase 6d: Copy timeout config into bookmark for REST visibility (from the
        // already-loaded config — no extra store read)
        if (config != null && config.getHitlConfig() != null) {
            var hitlConfig = config.getHitlConfig();
            gc.setHitlTimeoutPolicy(hitlConfig.getTimeoutPolicy() != null
                    ? hitlConfig.getTimeoutPolicy()
                    : HitlTimeoutPolicy.WAIT_INDEFINITELY);
            gc.setHitlApprovalTimeout(hitlConfig.getApprovalTimeout());
        } else {
            gc.setHitlTimeoutPolicy(HitlTimeoutPolicy.WAIT_INDEFINITELY);
        }
        // Rendered once, here, and persisted with the pause (never fails the commit).
        gc.setHitlApprovalContext(renderApprovalContext(gc, config, phaseIdx, granularity));
        // H14a: only while still running — a cancel committed elsewhere must win.
        RunningDiscussionWrites.updateWhileRunning(conversationStore, gc);

        // MAJOR-2: Schedule group timeout if configured
        scheduleGroupHitlTimeout(gc);
        counterGroupHitlPause.increment();
        // Durable now: tell asynchronous observers (Slack cards for discussions no
        // Slack thread started). Never throws.
        if (groupConversationService != null) {
            groupConversationService.firePauseCommitted(gc.getId(), gc.getPausedAt());
        }

        if (listener != null) {
            // The plan hash travels to listeners (Slack puts it in its buttons) but not
            // into the SSE frame, whose shape is unchanged.
            listener.onHitlPause(new GroupConversationEventSink.HitlPauseEvent(
                    phaseIdx, phase.name(), gc.getHitlPauseReason(), granularity, gc.getPausedAt(), gc.getHitlApprovalContext(),
                    HitlPlanHash.forGroup(gc)));
        }
    }

    /**
     * The pause's {@code approvalContext}, or {@code null} when none is configured,
     * no renderer is available, or rendering failed — the renderer contains its own
     * failures, and this guards the lookup.
     */
    private RenderedApprovalContext renderApprovalContext(GroupConversation gc, AgentGroupConfiguration config, int phaseIdx,
                                                          String granularity) {
        try {
            GroupApprovalContextRenderer renderer = groupConversationService.approvalContextRenderer();
            return renderer == null ? null : renderer.render(gc, config, phaseIdx, granularity);
        } catch (RuntimeException e) {
            LOGGER.warnf("Approval context not rendered for group conversation %s: %s", LogSanitizer.sanitize(gc.getId()),
                    LogSanitizer.sanitize(e.getMessage()));
            return null;
        }
    }

    /**
     * Fingerprint of the task state at a TASK-granularity pause (#4). Captures the
     * phase index plus every non-terminal task's id and status — deliberately NOT
     * the turn count, so a resume that burns turns without advancing any task
     * produces the SAME fingerprint and is detected as no-progress. Two pauses with
     * equal fingerprints mean nothing changed between them.
     */
    public String taskPauseFingerprint(GroupConversation gc, int phaseIdx) {
        var sb = new StringBuilder("phase=").append(phaseIdx).append(';');
        if (gc.getTaskList() != null) {
            gc.getTaskList().all().stream()
                    .filter(t -> t.status() != SharedTaskList.TaskStatus.COMPLETED
                            && t.status() != SharedTaskList.TaskStatus.VERIFIED
                            && t.status() != SharedTaskList.TaskStatus.FAILED)
                    .map(t -> t.id() + ":" + t.status())
                    .sorted()
                    .forEach(s -> sb.append(s).append(','));
        }
        return sb.toString();
    }

    /**
     * Fails a TASK-granularity discussion that cannot make progress (#4): a resume
     * re-paused at the same phase with an identical task-state fingerprint. Records
     * an actionable transcript entry, fires a terminal SSE event, releases
     * paused-state resources, and persists FAILED. Guarantees the
     * pause→approve→pause loop terminates.
     */
    public void failDiscussionNoProgress(GroupConversation gc, int phaseIdx, DiscussionPhase phase,
                                         GroupDiscussionEventListener listener)
            throws IResourceStore.ResourceStoreException {
        String msg = "Discussion failed: EXECUTE phase '" + phase.name() + "' cannot make progress — "
                + "the same task(s) remained executable across an approval cycle without advancing "
                + "(exhausted turn budget or tasks assigned to an agent that can no longer be resolved). "
                + "Increase protocol.maxTurns, fix the task assignments, or cancel the discussion.";
        LOGGER.warnf("No-progress TASK pause detected for GC %s at phase %d — failing to guarantee termination",
                LogSanitizer.sanitize(gc.getId()), phaseIdx);
        gc.getTranscript().add(new TranscriptEntry(
                "system", "System", null, phaseIdx, phase.name(),
                TranscriptEntryType.ERROR, Instant.now(), msg, null));
        // The stalled round fails; the discussion fails only if no earlier round
        // answered (the rule of a round that ends without an answer): an answered one
        // stays COMPLETED, continuable, with its agents kept.
        boolean discussionFails = !gc.hasAnsweredRound();
        gc.setState(discussionFails ? GroupConversationState.FAILED : GroupConversationState.COMPLETED);
        DiscussionOutcomes.noProgress(gc);
        // The stalled round's turn count dies with it, as on a normal completion: a
        // continuation seeds its counter from it and would start with the cap spent.
        gc.setPausedTurnCount(0);
        gc.setPausedAt(null);
        gc.setHitlApprovalContext(null);
        gc.setHitlLastPauseFingerprint(null);
        gc.setLastModified(Instant.now());
        // H14a: only while still running — a cancel committed elsewhere must win.
        RunningDiscussionWrites.updateWhileRunning(conversationStore, gc);
        counterGroupFailure.increment();
        DiscussionOutcomes.countUnanswered(gc);
        deleteGroupHitlTimeoutSchedule(gc.getId());
        if (discussionFails) {
            cleanupAfterTerminalState(gc);
        }
        if (listener != null) {
            listener.onGroupError(new GroupConversationEventSink.GroupErrorEvent(msg));
        }
    }

    /**
     * Converts a just-committed pause into a cancellation when a cancel signal
     * landed while the pause was being written. cancelDiscussion saw the live
     * token, signalled it, and reported success — but the running leg had already
     * passed its pre-gate cancel check, so without this the pause would survive a
     * "successful" cancel and the token signal would be dropped by the finally
     * block.
     */
    public void convertPauseToCancelIfSignalled(GroupConversation gc, GroupDiscussionEventListener listener) {
        convertPauseToCancelIfSignalled(gc, listener, discussionControls.get(gc.getId()));
    }

    /**
     * Removes the control token AND re-checks the removed instance for a cancel
     * signal. A cancel that landed AFTER an in-leg
     * {@code convertPauseToCancelIfSignalled} check but BEFORE this remove would
     * otherwise be dropped with the discarded token, leaving a "cancelled"
     * discussion stuck AWAITING_APPROVAL with an armed timer (cancelDiscussion
     * reported success on the token path and did not touch the DB/schedule).
     * Re-checking the removed instance closes that window; signals arriving after
     * the remove take cancelDiscussion's DB-CAS path instead.
     */
    public void removeTokenAndConvertIfSignalled(GroupConversation gc, GroupDiscussionEventListener listener) {
        var removed = discussionControls.remove(gc.getId());
        if (removed != null && removed.isCancelled()
                && (gc.getState() == GroupConversationState.AWAITING_APPROVAL
                        || gc.getState() == GroupConversationState.AWAITING_HUMAN_INPUT)) {
            convertPauseToCancelIfSignalled(gc, listener, removed);
        }
    }

    public void convertPauseToCancelIfSignalled(GroupConversation gc, GroupDiscussionEventListener listener,
                                                DiscussionControlToken token) {
        if (token == null || !token.isCancelled()) {
            return;
        }
        // I6: the conversion serves BOTH pause kinds — CAS on whichever paused
        // state this leg just committed (approval or human turn).
        final GroupConversationState pausedState = gc.getState() == GroupConversationState.AWAITING_HUMAN_INPUT
                ? GroupConversationState.AWAITING_HUMAN_INPUT
                : GroupConversationState.AWAITING_APPROVAL;
        // Only the persist itself may revert the in-memory state. Past the commit
        // below, CANCELLED is durable, and reverting memory to the paused state
        // would make executeDiscussion's finally block read the wrong state: it
        // skips signingGuard.forgetConversation for paused states (keeping its
        // record of the withheld entries logged) and only runs
        // cleanupEphemeralAgents for FAILED/CANCELLED — so dynamically created
        // agents would stay deployed.
        // The realistic post-commit thrower is the listener: an SSE sink on a closed
        // stream. It used to sit inside this try.
        final GroupConversation.PendingHumanInput savedPending = gc.getPendingHumanInput();
        // The audit entry names the cancelled pause, which setPausedAt(null) clears.
        final Instant cancelledPausedAt = gc.getPausedAt();
        try {
            gc.setState(GroupConversationState.CANCELLED);
            gc.setPausedAt(null);
            gc.setHitlApprovalContext(null);
            gc.setPendingHumanInput(null);
            gc.setLastModified(Instant.now());
            conversationStore.updateIfState(gc, pausedState);
        } catch (IResourceStore.ResourceModifiedException e) {
            // Someone else moved the state concurrently (approve/timeout) — restore
            // the in-memory state so the executeDiscussion finally block does not
            // release paused-state resources for a conversation still paused in DB.
            gc.setState(pausedState);
            gc.setPendingHumanInput(savedPending);
            LOGGER.infof("Pause→cancel conversion for GC %s lost a state race — leaving persisted state", LogSanitizer.sanitize(gc.getId()));
            return;
        } catch (IGroupConversationStore.GroupConversationGoneException e) {
            // deleted concurrently — nothing left to cancel
            LOGGER.infof("Pause→cancel conversion for GC %s skipped — conversation was deleted", LogSanitizer.sanitize(gc.getId()));
            return;
        } catch (Exception e) {
            gc.setState(pausedState);
            gc.setPendingHumanInput(savedPending);
            LOGGER.warnf("Failed to convert just-committed pause of GC %s to CANCELLED: %s",
                    LogSanitizer.sanitize(gc.getId()), LogSanitizer.sanitize(e.getMessage()));
            return;
        }

        // Committed. Everything below is best-effort follow-up work that must not
        // change the state the cleanup paths will read. The first two swallow their
        // own exceptions already; the listener is wrapped here for the same reason.
        deleteGroupHitlTimeoutSchedule(gc.getId());
        auditHitlCancellation(gc, token.getSignal(), cancelledPausedAt, token.getSignalledBy());
        LOGGER.infof("Cancel signal landed while pausing GC %s — converted pause to CANCELLED", LogSanitizer.sanitize(gc.getId()));
        try {
            notifyCancelled(gc, listener);
        } catch (Exception e) {
            LOGGER.warnf("Cancel listener threw for GC %s after CANCELLED was committed — ignoring: %s",
                    LogSanitizer.sanitize(gc.getId()), LogSanitizer.sanitize(e.getMessage()));
        }
    }

    /**
     * Creates a one-shot schedule for group HITL timeout. Reads the pause bookmark
     * fields already set on the conversation (by commitPause/restoreGroupPause) —
     * NOT the group config, so the schedule always matches what approval-status
     * reports even if the config changed since the pause. No-ops if not configured
     * or WAIT_INDEFINITELY.
     * <p>
     * G7: the deadline is anchored to the ORIGINAL pause time ({@code pausedAt +
     * timeout}) so a restore-after-failed-resume re-arms at the same absolute due
     * time approval-status reports, not now + another full timeout. A past-due
     * deadline is clamped to {@code now + grace} (mirrors crash recovery). A fresh
     * pause has pausedAt ≈ now, so this reduces to now + timeout.
     */
    public void scheduleGroupHitlTimeout(GroupConversation gc) {
        try {
            String timeoutStr = gc.getHitlApprovalTimeout();
            HitlTimeoutPolicy policy = gc.getHitlTimeoutPolicy();
            if (timeoutStr == null || timeoutStr.isBlank()
                    || policy == null
                    || policy == HitlTimeoutPolicy.WAIT_INDEFINITELY) {
                return;
            }

            Duration timeout = Duration.parse(timeoutStr);
            Instant pausedAt = gc.getPausedAt();
            Instant now = Instant.now();
            Instant fireAt = pausedAt != null ? pausedAt.plus(timeout) : now.plus(timeout);
            // Clamp ONLY a past-due deadline (crash recovery / restore-after-failed-
            // resume re-arm) up to the grace window. A FRESH pause has pausedAt ≈ now,
            // so honor its configured timeout as-is — clamping it to the grace floor
            // would silently raise any sub-2min approvalTimeout to 2 minutes (parity
            // with the regular surface's scheduleHitlTimeout fix).
            if (fireAt.isBefore(now)) {
                fireAt = now.plus(GROUP_HITL_REARM_GRACE);
            }

            var schedule = new ScheduleConfiguration();
            schedule.setName(HitlSchedules.groupTimeoutScheduleName(gc.getId()));
            schedule.setEnabled(true);
            schedule.setOneTimeAt(fireAt.toString());
            schedule.setNextFire(fireAt);
            schedule.setCreatedAt(Instant.now());
            schedule.setMetadata(HitlSchedules.timeoutMetadata(policy.name(), HitlSchedules.SURFACE_GROUP, gc.getId(),
                    HitlDecision.pauseIdOf(pausedAt)));
            scheduleStore.createSchedule(schedule);
            LOGGER.infof("Scheduled group HITL timeout for %s at %s (policy: %s)",
                    LogSanitizer.sanitize(gc.getId()), fireAt, policy);
        } catch (Exception e) {
            timeoutArmFailed(HitlSchedules.SURFACE_GROUP, gc, e);
        }
    }

    // =================================================================
    // HITL lifecycle — cancel & resume
    // =================================================================

    public boolean cancelDiscussion(String conversationId, ControlSignal mode)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        // #13: decide the cancel path BEFORE deleting the timeout schedule. The old
        // order deleted the schedule unconditionally up front, so a cancel racing a
        // fresh pause (token present, pause just committed) reported success yet
        // left the pause intact — stripped of its finite timeout, silently
        // degrading a bounded policy to WAIT_INDEFINITELY.
        var token = discussionControls.get(conversationId);
        if (token != null) {
            // The running leg audits a cancel that lands mid-pause on its own thread,
            // which carries no identity of this caller: record it on the token.
            CallerIdentity caller = callerIdentityContext != null ? callerIdentityContext.captureOrCurrent() : null;
            String signalledBy = caller != null ? caller.userId() : null;
            if (mode == ControlSignal.CANCEL_IMMEDIATE) {
                token.setSignal(ControlSignal.CANCEL_IMMEDIATE, signalledBy);
                token.cancelActiveFuture();
            } else {
                token.setSignal(ControlSignal.CANCEL_GRACEFUL, signalledBy);
            }
            // Do NOT delete the schedule here: a running leg has no armed schedule,
            // and if the leg is mid-pause-commit it converts the pause to CANCELLED
            // itself (convertPauseToCancelIfSignalled), deleting the schedule only
            // once the cancel actually wins.
            return true; // in-flight leg signalled — it will persist CANCELLED
        }
        // Not actively running — update DB with a state-CAS (#9): a plain
        // read-modify-write would race a concurrent approve/resume and could
        // resurrect a terminal state.
        return cancelStored(conversationId, mode, false, null);
    }

    /**
     * Cancel a discussion only if it is <em>paused</em> — awaiting an approval or a
     * HUMAN member's turn. This is the cancel an {@code eddi-approver} who neither
     * owns the discussion nor is an admin may make (the same rule as the 1:1
     * surface's paused-only cancel): the role exists to decide pauses, and stopping
     * another user's running discussion is the owner's or an admin's call.
     * <p>
     * The entitlement check and the cancel are one compare-and-set on the paused
     * state, so a resume that lands in between cannot turn this into a stop of a
     * running discussion. A local control token means a leg is running (or still
     * committing its pause) — refused rather than signalled.
     *
     * @return {@code true} if the paused discussion was cancelled; {@code false} if
     *         it was not paused (running, terminal, or a concurrent change won)
     */
    public boolean cancelPausedDiscussion(String conversationId, ControlSignal mode)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        return cancelPausedDiscussion(conversationId, mode, null);
    }

    /**
     * {@link #cancelPausedDiscussion(String, ControlSignal)} bound to one pause: a
     * non-null {@code expectedPauseId} must equal the stored pause's id
     * ({@link HitlDecision#pauseIdOf}), or nothing is cancelled. A timeout armed
     * for a pause that has since been resolved must not cancel a later one.
     */
    public boolean cancelPausedDiscussion(String conversationId, ControlSignal mode, String expectedPauseId)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        if (discussionControls.containsKey(conversationId)) {
            return false;
        }
        return cancelStored(conversationId, mode, true, expectedPauseId);
    }

    private boolean cancelStored(String conversationId, ControlSignal mode, boolean pausedOnly, String expectedPauseId)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        var gc = conversationStore.read(conversationId);
        var state = gc.getState();
        // Only cancel from non-terminal states — guard against overwriting COMPLETED,
        // FAILED or CLOSED after a race. CLOSED is irreversible: without it here a
        // cancel
        // would CAS CLOSED → CANCELLED and un-terminalize an already-reclaimed
        // conversation.
        if (state == GroupConversationState.COMPLETED
                || state == GroupConversationState.CANCELLED
                || state == GroupConversationState.FAILED
                || state == GroupConversationState.REJECTED
                || state == GroupConversationState.CLOSED) {
            LOGGER.infof("Cancel skipped: GC %s already in terminal state %s", LogSanitizer.sanitize(conversationId), state);
            return false;
        }
        boolean wasPaused = state == GroupConversationState.AWAITING_APPROVAL
                || state == GroupConversationState.AWAITING_HUMAN_INPUT;
        if (pausedOnly && !wasPaused) {
            LOGGER.infof("Paused-only cancel skipped: GC %s is %s, not awaiting a decision",
                    LogSanitizer.sanitize(conversationId), state);
            return false;
        }
        if (expectedPauseId != null && !expectedPauseId.equals(HitlDecision.pauseIdOf(gc.getPausedAt()))) {
            LOGGER.infof("Paused-only cancel skipped: GC %s has paused again since (pause %s is no longer current)",
                    LogSanitizer.sanitize(conversationId), LogSanitizer.sanitize(expectedPauseId));
            return false;
        }
        // Bind the write to the pause this cancel was decided against (null when the
        // conversation is not paused): captured before setPausedAt(null) clears it.
        final String readPauseId = gc.getPauseId();
        // The audit entry names the cancelled pause, which setPausedAt(null) clears.
        final Instant cancelledPausedAt = gc.getPausedAt();
        gc.setState(GroupConversationState.CANCELLED);
        // outcome is null after a cancel: a record read while a continuation was
        // claiming its round can still carry the previous round's outcome.
        DiscussionOutcomes.clear(gc);
        gc.setPausedAt(null); // keep isPaused() consistent with the terminal state
        gc.setHitlApprovalContext(null);
        gc.setPendingHumanInput(null); // I6: a cancelled turn is no longer owed
        gc.setLastModified(Instant.now());
        try {
            conversationStore.updateIfStateAndPause(gc, state, readPauseId);
        } catch (IResourceStore.ResourceModifiedException e) {
            // CAS lost — leave the schedule alone: whoever won the race (a fresh
            // pause / approve / timeout) owns the schedule now. Report 409.
            LOGGER.infof("Cancel of group conversation %s lost a concurrent state race — not overwriting",
                    LogSanitizer.sanitize(conversationId));
            return false;
        }
        // Cancel won: delete the timeout schedule only now (MAJOR-3).
        deleteGroupHitlTimeoutSchedule(conversationId);
        if (wasPaused) {
            // Cancelling a pending approval is an HITL decision — audit it, and
            // release resources that were kept alive across the pause.
            auditHitlCancellation(gc, mode, cancelledPausedAt);
            cleanupAfterTerminalState(gc);
        }
        // No running leg ends here, so the leg's own end-of-leg announcement never
        // runs: tell the owner and the human members that it ended.
        if (groupConversationService != null) {
            groupConversationService.announceUserEvents(gc);
        }
        return true;
    }

    /**
     * The caller a resumed discussion runs as: the approver when they started the
     * discussion, otherwise nobody (H5). Callers pass
     * {@link CallerIdentityContext#callerForStartedTurn()}: a decision made by a
     * tool call somebody else approved resumes the discussion with no caller.
     */
    static CallerIdentity resumeCallerFor(CallerIdentity approver, GroupConversation gc) {
        return CallerIdentityContext.isSameUser(approver, gc.getUserId()) ? approver : null;
    }

    public GroupConversation resumeDiscussion(String groupConversationId, GroupApprovalRequest request,
                                              GroupDiscussionEventListener listener)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException,
            IResourceStore.ResourceNotFoundException, IResourceStore.ResourceModifiedException {

        // Wave 0, F6: refuse/migrate before anything else reads a bookmark field —
        // the state CAS below hasn't happened yet, so a refusal here is a plain
        // throw with nothing to roll back (unlike the single-conversation surface,
        // where the CAS runs before the document loads). Combined into gc's single
        // assignment (rather than reassigning it) so gc stays effectively final for
        // the lambdas later in this method.
        var gc = GroupConversationSchemaMigrations.prepareForResume(conversationStore.read(groupConversationId));
        if (gc.getState() != GroupConversationState.AWAITING_APPROVAL) {
            throw new GroupDiscussionException("Group conversation is not awaiting approval");
        }
        // A decision made for an earlier pause (HitlDecision.pauseId) must not
        // approve this one — the discussion was resumed and has paused again on
        // something the reviewer never saw.
        // The pause every check below was made against; the CASes at the end bind to
        // it, so a resume + re-pause landing between this read and those writes
        // conflicts instead of acting on the newer pause (ABA).
        final String readPauseId = gc.getPauseId();
        if (request.getDecision() != null && !request.getDecision().appliesToPause(gc.getPausedAt())) {
            throw new GroupPauseMismatchException("The pending approval changed since this decision was made — "
                    + "review the current pause and decide again");
        }
        // eddi.hitl.require-pause-id: a person's decision must name the pause it was
        // made for, or it would approve whatever the discussion is paused on now.
        if (HitlPauseIdPolicy.refuses(request.getDecision(), HitlPauseIdPolicy.requiredDeploymentWide())) {
            throw new IllegalArgumentException(HitlPauseIdPolicy.message());
        }

        // The pause as it was, for the decision's audit entry — captured before the
        // task approvals and the bookmark clear below change it.
        final HitlDecisionRecords.GroupPause pauseFacts = groupPauseFacts(gc, gc.getPausedAt());
        AgentGroupConfiguration.HitlConfig groupHitlConfig = null;
        AgentGroupConfiguration groupConfigAtDecision = null;

        // Apply task-level approvals if present
        // Phase 5a: Load rejection policy from config
        boolean retryOnReject = false;
        boolean groupConfigReadFailed = false;
        try {
            var resId = groupStore.getCurrentResourceId(gc.getGroupId());
            if (resId != null) {
                var config = groupStore.read(gc.getGroupId(), resId.getVersion());
                groupHitlConfig = config.getHitlConfig();
                groupConfigAtDecision = config;
                if (config.getHitlConfig() != null) {
                    retryOnReject = config.getHitlConfig().getOnTaskRejection() == HitlRejectionPolicy.RETRY;
                }
            }
        } catch (Exception e) {
            groupConfigReadFailed = true;
            LOGGER.warnf("Could not load rejection policy for %s, defaulting to FAIL: %s",
                    groupConversationId, e.getMessage());
        }

        // Plan binding (HitlPlanHash#forGroup): a decision for another plan — or, under
        // strict binding, a human decision without one — is refused here, before
        // anything is mutated. A group plan is derived from the stored discussion, so
        // re-deriving it now IS the check that what is approved is what was shown.
        if (request.getDecision() != null) {
            HitlDecision decision = request.getDecision();
            HitlPlanBinding.requireWellFormed(decision);
            String planHash = HitlPlanHash.forGroup(gc);
            final AgentGroupConfiguration.HitlConfig strictConfig = groupHitlConfig;
            final boolean strictReadFailed = groupConfigReadFailed;
            try {
                HitlPlanBinding.Outcome outcome = HitlPlanBinding.check(groupConversationId, decision, planHash,
                        () -> groupConversationService.planHashStrict() || strictReadFailed
                                || (strictConfig != null && Boolean.TRUE.equals(strictConfig.getRequirePlanHash())));
                decision.bindPlan(planHash, outcome.name());
            } catch (HitlPlanBinding.PlanMismatch mismatch) {
                throw new GroupPlanMismatchException(mismatch.getMessage());
            }
        }

        // Review fields (taskDecisions, edits, reason codes) are validated before
        // anything is mutated; taskDecisions become the equivalent taskApprovals so the
        // validation and application below run unchanged.
        final AgentGroupConfiguration phasesConfig = groupConfigAtDecision;
        final GroupReviewEditor reviewEditor = GroupReviewEditor.prepare(gc, request, groupHitlConfig,
                () -> phasesConfig != null ? groupConversationService.effectivePhases(gc, phasesConfig) : List.of());

        // An explicit empty map is treated exactly like an absent map (the
        // approve-all shortcut) — otherwise {} approves nothing and the resumed
        // phase instantly re-pauses.
        boolean hasTaskApprovals = request.getTaskApprovals() != null && !request.getTaskApprovals().isEmpty();
        // The tasks this decision can approve — the ones still COMPLETED after it are
        // the approved ones, whose approved-result actions (phase.onApproved) it owes.
        final Set<String> awaitingBeforeDecision = gc.getTaskList() == null
                ? Set.of()
                : gc.getTaskList().all().stream()
                        .filter(t -> t.status() == SharedTaskList.TaskStatus.AWAITING_APPROVAL)
                        .map(SharedTaskList.TaskItem::id)
                        .collect(Collectors.toSet());
        // #30: a task-level body against a PHASE-paused (or task-list-less)
        // conversation must fail 400 — not be silently ignored and treated as a
        // plain phase approve. Reject before the CAS so the operator sees the error
        // instead of an unexpected full resume.
        if (hasTaskApprovals
                && (gc.getTaskList() == null || gc.getHitlPauseType() == HitlPauseType.PHASE)) {
            throw new IllegalArgumentException(
                    "taskApprovals were provided but this conversation has no task-level approval to apply "
                            + "(it is " + (gc.getHitlPauseType() == HitlPauseType.PHASE
                                    ? "paused at PHASE granularity"
                                    : "paused without a task list")
                            + "); omit taskApprovals to approve the phase");
        }
        // A task approval may owe an approved-result action (phase.onApproved), which
        // only the group configuration names. When it could not be read, applying the
        // approval would complete the task and persist the decision with no action
        // record — the action would silently never run. Refuse before anything is
        // mutated: the pause and its awaiting tasks stay as they are, and the caller
        // (or the timeout schedule, which retries) decides again once the store
        // answers.
        if (groupConfigReadFailed && approvesAwaitingTasks(gc, request, hasTaskApprovals, awaitingBeforeDecision)) {
            throw new IResourceStore.ResourceStoreException("The group configuration of " + LogSanitizer.sanitize(groupConversationId)
                    + " could not be read, so the approved-result actions this approval may owe are unknown — the approval was "
                    + "not applied; retry it");
        }
        // The same holds when the configuration was read but the paused phase is no
        // longer at its bookmark (renamed, moved or removed while paused): the action
        // record would be skipped, while the task completion persists with the resume
        // CAS — and the resumed leg's drift guard restores the pause but not the tasks,
        // so a retry after the config is fixed finds nothing awaiting and the action
        // never runs. Refuse before anything is mutated, like the unreadable config.
        if (phasesConfig != null && approvesAwaitingTasks(gc, request, hasTaskApprovals, awaitingBeforeDecision)) {
            String drift = bookmarkedPhaseDrift(gc, groupConversationService.effectivePhases(gc, phasesConfig));
            if (drift != null) {
                throw new IResourceStore.ResourceStoreException("The group configuration of " + LogSanitizer.sanitize(groupConversationId)
                        + " changed while paused (" + drift + "), so the approved-result actions this approval may owe are unknown — "
                        + "the approval was not applied; fix the config and retry it, or cancel");
            }
        }
        if (hasTaskApprovals && gc.getTaskList() != null) {
            // #13: validate the WHOLE map up front — unknown taskIds, tasks not
            // awaiting approval, and unknown decision VALUES must fail as a
            // 400-class error BEFORE any mutation (partial application) and
            // BEFORE the CAS/schedule deletion.
            for (var entry : request.getTaskApprovals().entrySet()) {
                var task = gc.getTaskList().findById(entry.getKey());
                if (task == null) {
                    throw new IllegalArgumentException(
                            "Unknown taskId in taskApprovals: '" + entry.getKey() + "'");
                }
                if (task.status() != SharedTaskList.TaskStatus.AWAITING_APPROVAL) {
                    throw new IllegalArgumentException(
                            "Task '" + entry.getKey() + "' is not awaiting approval (status: " + task.status() + ")");
                }
                String value = entry.getValue();
                if (value == null
                        || (!"APPROVED".equalsIgnoreCase(value) && !"REJECTED".equalsIgnoreCase(value))) {
                    throw new IllegalArgumentException(
                            "Invalid taskApprovals value for '" + entry.getKey()
                                    + "': expected APPROVED or REJECTED (case-insensitive), got '" + value + "'");
                }
            }

            String reviewerNote = request.getDecision() != null && request.getDecision().getNote() != null
                    ? request.getDecision().getNote()
                    : "Rejected by human reviewer";
            String taskDecidedBy = request.getDecision() != null ? request.getDecision().getDecidedBy() : null;
            for (var entry : request.getTaskApprovals().entrySet()) {
                if ("APPROVED".equalsIgnoreCase(entry.getValue())) {
                    if (!reviewEditor.approveEdited(gc.getTaskList(), entry.getKey(), taskDecidedBy)) {
                        gc.getTaskList().approveTask(entry.getKey(), taskDecidedBy);
                    }
                } else if (retryOnReject) {
                    // RETRY policy: reset to ASSIGNED with the reviewer's feedback so
                    // the re-executing agent knows what to fix (C-D)
                    gc.getTaskList().resetFromAnyToAssigned(entry.getKey(), reviewEditor.noteFor(entry.getKey(), reviewerNote));
                    LOGGER.infof("Task '%s' rejected with RETRY policy — reset to ASSIGNED", LogSanitizer.sanitize(entry.getKey()));
                } else {
                    // FAIL policy (default): permanently reject the task
                    gc.getTaskList().rejectTask(entry.getKey(), reviewEditor.noteFor(entry.getKey(), reviewerNote));
                }
            }
        }

        // AUTO_APPROVE fix: When TASK granularity + APPROVED verdict + no explicit
        // taskApprovals (e.g., from timeout handler), auto-approve all
        // AWAITING_APPROVAL
        // tasks. Without this, resume re-enters the same TASK phase, tasks are still
        // excluded by findExecutableTasks, and it re-pauses → infinite reschedule loop.
        var decision = request.getDecision();
        if (decision != null
                && decision.getVerdict() == HitlDecision.HitlVerdict.APPROVED
                && !hasTaskApprovals
                && gc.getTaskList() != null
                && gc.getHitlPauseType() == HitlPauseType.TASK) {
            gc.getTaskList().all().stream()
                    .filter(t -> t.status() == SharedTaskList.TaskStatus.AWAITING_APPROVAL)
                    // The decider is recorded per task, so a timeout's system:timeout
                    // stays distinguishable from a person's approve-all (cadence writeback
                    // credits only the latter — hitlConfig.approvalCompletesBacklogTask).
                    .forEach(t -> gc.getTaskList().approveTask(t.id(), decision.getDecidedBy()));
        }

        // #4: On an EXPLICIT HUMAN approval of a TASK pause, grant a fresh turn
        // budget so the resume can actually drive the remaining executable tasks —
        // the preserved budget (seeded from pausedTurnCount) may already be
        // exhausted, which would otherwise re-pause immediately. AUTO_APPROVE
        // (decidedBy "system:...") deliberately does NOT get a fresh budget: it
        // must terminate via the no-progress fingerprint guard, never run
        // unattended forever. If the fresh budget still yields no task progress,
        // the fingerprint guard fails the discussion on the next pause.
        boolean humanDecision = decision != null
                && (decision.getDecidedBy() == null || !decision.getDecidedBy().startsWith("system:"));
        if (humanDecision
                && decision.getVerdict() == HitlDecision.HitlVerdict.APPROVED
                && gc.getHitlPauseType() == HitlPauseType.TASK
                && gc.getPausedTurnCount() > 0) {
            LOGGER.infof("Human approval of TASK pause for GC %s — granting a fresh turn budget", groupConversationId);
            gc.setPausedTurnCount(0);
        }

        // Apply phase-level decision
        if (decision != null && decision.getVerdict() == HitlDecision.HitlVerdict.REJECTED) {
            // REJECTED, not FAILED: the run did not break, a human declined its
            // recommendation. Both are terminal and closeable; only the label differs,
            // and rendering a recorded decision as "Failed" is wrong in a product whose
            // point is the human in the loop.
            gc.setState(GroupConversationState.REJECTED);
            // S7: the same outcome vocabulary as every other end — a timeout's
            // AUTO_REJECT is told apart from a person's rejection.
            if (humanDecision) {
                DiscussionOutcomes.rejected(gc);
            } else {
                DiscussionOutcomes.approvalTimedOut(gc);
            }
            gc.setPausedAt(null);
            gc.setHitlApprovalContext(null);
            // MAJOR-4: Use CAS to prevent concurrent approve clobbering reject
            conversationStore.updateIfStateAndPause(gc, GroupConversationState.AWAITING_APPROVAL, readPauseId);
            // Delete timeout schedule only after CAS succeeds (Phase 5e)
            deleteGroupHitlTimeoutSchedule(groupConversationId);
            auditHitlDecision(gc, decision, pauseFacts, groupHitlConfig, reviewEditor);
            // A rejection is terminal: notify the (SSE) listener so streams close
            // instead of hanging, and release paused-state resources.
            if (listener != null) {
                listener.onGroupComplete(GroupConversationEventSink.GroupCompleteEvent.of(gc));
            }
            cleanupAfterTerminalState(gc);
            return gc;
        }

        // Approved-result actions are recorded here, before the resume CAS below, so
        // the records are persisted by the same pause-bound write as the approval —
        // or not at all (a retried or concurrent approval of this pause loses it).
        recordApprovedResultActions(gc, phasesConfig, awaitingBeforeDecision, decision);

        // Save resume point and pause type before clearing
        int resumePhaseIndex = gc.getPausedAtPhaseIndex();
        String pausedPhaseName = gc.getPausedPhaseName(); // saved for config drift guard
        // BLOCKER: read hitlPauseType — TASK pauses mid-phase, so we must re-enter
        // at the SAME phase (findExecutableTasks is idempotent for approved tasks).
        // PHASE pauses after the phase completes, so resume at +1.
        var pauseType = gc.getHitlPauseType();
        // #29: capture the timeout-policy bookmark BEFORE it is nulled below, so a
        // failed resume whose config re-read also fails can restore the ORIGINAL
        // finite policy instead of silently disarming it (persisting null →
        // WAIT_INDEFINITELY). #35: capture the original pausedAt for the same reason
        // — a restore must not shift a re-armed timeout's due time forward.
        final HitlTimeoutPolicy savedTimeoutPolicy = gc.getHitlTimeoutPolicy();
        final String savedApprovalTimeout = gc.getHitlApprovalTimeout();
        final Instant originalPausedAt = gc.getPausedAt();

        // An approved SYNTHESIS edit becomes the phase's latest synthesis — appended
        // (unsigned, reviewer speaker) before the resume persists, never rewritten.
        final TranscriptEntry appendedSynthesisEdit = reviewEditor.appendSynthesisEdit(gc, decision != null ? decision.getDecidedBy() : null);
        // Every rollback below restores the pause; the edit belongs to the attempt that
        // failed, so it is removed first (by identity - a drift error may follow it).
        final Runnable dropSynthesisEdit = () -> reviewEditor.removeSynthesisEdit(gc, appendedSynthesisEdit);

        // Clear pause state but preserve pausedTurnCount — it seeds turnCounter on
        // resume (M3)
        gc.setPausedAt(null);
        gc.setPausedAtPhaseIndex(-1);
        gc.setPausedPhaseName(null);
        gc.setHitlPauseType(null);
        gc.setHitlPauseReason(null);
        gc.setHitlTimeoutPolicy(null);
        gc.setHitlApprovalTimeout(null);
        gc.setHitlApprovalContext(null);
        gc.setState(GroupConversationState.IN_PROGRESS);
        // A new leg starts here: startup crash recovery treats a running discussion
        // last written before the process started as a dead leg.
        gc.setLastModified(Instant.now());

        // Zero-match outcomes are distinguished by the store: a concurrent DELETE
        // surfaces as (unchecked) GroupConversationGoneException → REST 404, a
        // genuine state race as ResourceModifiedException → REST 409.
        conversationStore.updateIfStateAndPause(gc, GroupConversationState.AWAITING_APPROVAL, readPauseId);
        // O2: register the control token IMMEDIATELY after the resume CAS — before
        // deleting the schedule and notifying listeners. Otherwise a concurrent
        // cancelDiscussion landing between the CAS and a later put finds no token,
        // takes the DB branch, sees IN_PROGRESS (non-terminal), CAS's to CANCELLED,
        // and returns success — yet the resume then registers a FRESH non-cancelled
        // token and runs a full phase on a discussion the operator was told was
        // cancelled. With the token present here, that cancel takes the SIGNAL path
        // (setSignal) and executeDiscussion's top-of-phase isCancelled() check stops
        // before any member-agent work runs.
        discussionControls.put(gc.getId(), new DiscussionControlToken());
        // Delete timeout schedule only after CAS succeeds (Phase 5e) — if CAS
        // fails, the schedule is preserved so the timeout can still fire.
        deleteGroupHitlTimeoutSchedule(groupConversationId);
        // #35: the metric + audit entry are deliberately NOT written here — they are
        // deferred until the resume is actually enqueued (below), mirroring the
        // regular surface. A submit failure rolls the pause back, so a rolled-back
        // attempt must not pollute the resume metric or the EU-AI-Act audit trail.

        // The resume is committed — tell SSE subscribers the discussion is live
        // again (the stream stays open for the resumed discussion's events).
        if (listener != null) {
            listener.onHitlResume(new GroupConversationEventSink.HitlResumeEvent(
                    decision != null && decision.getVerdict() != null ? decision.getVerdict().name() : "APPROVED",
                    decision != null ? decision.getNote() : null,
                    decision != null ? decision.getDecidedBy() : null));
        }

        // Resume execution in background thread. Use the current run's resumeQuestion
        // (set by continueDiscussion for a continuation round) so the remaining phases
        // re-run with the follow-up question; fall back to originalQuestion for the
        // initial round and legacy documents that predate the field.
        var groupId = gc.getGroupId();
        var question = gc.getResumeQuestion() != null ? gc.getResumeQuestion() : gc.getOriginalQuestion();
        // BLOCKER fix: TASK pauses mid-phase → re-enter at same phase (idempotent).
        // PHASE pauses after phase completes → resume at +1.
        // F2: a speaker-level pause is ALSO mid-phase, like TASK — overridden below
        // rather than folded into the ternary above, so this does not have to name
        // whatever HitlPauseType a future mid-sequential-phase pause (I6) turns out
        // to use. A resumePoint's mere presence already means "mid-phase, re-enter
        // the exact phase it names," independent of pauseType.
        final int startFromPhase = gc.getResumePoint() != null
                ? gc.getResumePoint().phaseIdx()
                : (pauseType == HitlPauseType.TASK ? resumePhaseIndex : resumePhaseIndex + 1);

        // Saved bookmark fields for pause restoration on transient failures.
        // #35: restore with the ORIGINAL pausedAt so a re-armed timeout keeps its
        // due time (pausedAt + approvalTimeout) instead of shifting forward to the
        // resume-attempt instant.
        final Instant savedPausedAt = originalPausedAt != null ? originalPausedAt : Instant.now();
        final int savedPhaseIndex = resumePhaseIndex;
        final String savedPhaseName = pausedPhaseName;
        // F2: captured here (before the resume work runs) rather than re-read from
        // gc inside the lambda below — executeDiscussion clears it as soon as it is
        // consumed, and by the time a retry of the transient-failure branch below
        // re-reads gc, a first attempt may already have cleared it even though that
        // attempt never actually reached executeDiscussion's phase loop.
        final GroupConversation.ResumePoint savedResumePoint = gc.getResumePoint();
        final var savedPauseType = pauseType;
        // A decision the system made (a timeout policy) that finds the config changed
        // must not be made again: restoring its pause with the timer re-armed decided
        // it once more two minutes later, and again, each time adding a transcript
        // entry and an audit entry and changing the plan hash. Such a restore waits
        // for a human instead (see restoreGroupPauseAfterDrift).
        final boolean systemDecision = decision != null && decision.getDecidedBy() != null
                && decision.getDecidedBy().startsWith(SYSTEM_DECIDER_PREFIX);

        // O2: the control token is registered right after the resume CAS above (not
        // here) so a cancel racing the window between the CAS and the executor thread
        // reaching executeDiscussion finds a signalable token and takes the SIGNAL
        // path, rather than falling through to the DB branch and being overwritten by
        // the resumed leg's unconditional updates.

        Runnable resumeWork = () -> {
            AgentGroupConfiguration groupConfig;
            List<DiscussionPhase> phases;
            try {
                IResourceStore.IResourceId currentGroupId = groupStore.getCurrentResourceId(groupId);
                if (currentGroupId == null) {
                    throw new IResourceStore.ResourceNotFoundException("Group not found.");
                }
                groupConfig = groupStore.read(groupId, currentGroupId.getVersion());
                // I12: a facilitator-diverged runtime phase list wins over the
                // config's — the bookmark below was taken against IT, and the
                // drift guard must compare like with like.
                phases = groupConversationService.effectivePhases(gc, groupConfig);

                // Phase 5f: Config drift guard — verify the phase at the bookmark
                // still matches what was paused. If the config was edited while the
                // discussion was awaiting approval, the phase list may have shifted.
                // Compare against resumePhaseIndex (the bookmarked phase), not
                // startFromPhase (which is +1 for PHASE pauses). The bookmarked
                // phase MUST exist — if the list shrank below it, that is drift too
                // (a silently-skipped guard would complete a discussion whose gated
                // phases never ran).
                if (savedPhaseName != null) {
                    String actualPhase = savedPhaseIndex < phases.size()
                            ? phases.get(savedPhaseIndex).name()
                            : null;
                    if (!savedPhaseName.equals(actualPhase)) {
                        LOGGER.warnf("Config drift detected for GC %s: expected phase '%s' at index %d but found '%s'",
                                groupConversationId, savedPhaseName, savedPhaseIndex, actualPhase);
                        String driftMessage = "Resume aborted: group config changed while paused (expected phase '"
                                + savedPhaseName + "' at index " + savedPhaseIndex
                                + " but found " + (actualPhase != null ? "'" + actualPhase + "'" : "no phase at that index")
                                + ") — the discussion remains awaiting approval; fix the config and retry, or cancel";
                        gc.getTranscript().add(new TranscriptEntry(
                                "system", "System",
                                driftMessage,
                                savedPhaseIndex, actualPhase != null ? actualPhase : "n/a",
                                TranscriptEntryType.ERROR, Instant.now(), driftMessage, null));
                        // Restore the pause instead of destroying the approval: the
                        // operator can fix the config and approve again, or cancel.
                        dropSynthesisEdit.run();
                        restoreGroupPauseAfterDrift(gc, savedPhaseIndex, savedPhaseName, savedPauseType, savedPausedAt, groupConfig,
                                savedTimeoutPolicy, savedApprovalTimeout, systemDecision);
                        // A cancel signalled in this window must win over the restore —
                        // remove-and-recheck so a signal racing the remove is not dropped.
                        removeTokenAndConvertIfSignalled(gc, listener);
                        if (listener != null) {
                            listener.onGroupError(new GroupConversationEventSink.GroupErrorEvent(driftMessage));
                        }
                        return;
                    }
                }

                // F2: speaker-level bookmark drift guard. A resumePoint targets a
                // specific speaker index within a phase's roster at pause time. If
                // the config changed while paused and that roster is now shorter
                // than or equal to the bookmarked index (members removed, or the
                // phase itself no longer exists), resuming would either skip past
                // the end of the sequential loop or address a stale index — restore
                // the pause instead, mirroring the phase-name drift branch above.
                // Independent of savedPhaseName: a resumePoint's own phaseIdx is the
                // authority for which phase's roster to check.
                // I6 scoping: this guard's ">= size means drift" arithmetic is the
                // APPROVAL bookmark's contract (the bookmarked speaker itself
                // re-runs, so its index must exist). Human-turn bookmarks cannot
                // reach this method — their state is AWAITING_HUMAN_INPUT, which
                // the CAS above rejects — and their advanced (speakerIdx+1)
                // semantics would false-positive here at the last-speaker
                // boundary; the executors clamp their indices safely instead.
                if (savedResumePoint != null
                        && !GroupConversation.RESUME_KIND_HUMAN_TURN.equals(savedResumePoint.pauseKind())
                        && !GroupConversation.RESUME_KIND_HUMAN_TURN_PARALLEL.equals(savedResumePoint.pauseKind())) {
                    List<GroupMember> currentSpeakers = savedResumePoint.phaseIdx() < phases.size()
                            // I7: the same roster the phase loop will use, recruits
                            // included — resolving against the config alone would
                            // measure a roster the resumed loop no longer has, and
                            // report config drift for a discussion that merely
                            // recruited someone before it paused.
                            ? groupConversationService.resolveParticipants(
                                    phases.get(savedResumePoint.phaseIdx()),
                                    groupConversationService.rosterWithRecruits(groupConfig, gc),
                                    groupConfig.getModeratorAgentId())
                            : List.of();
                    if (savedResumePoint.speakerIdx() >= currentSpeakers.size()) {
                        LOGGER.warnf("Config drift detected for GC %s: resume speaker index %d out of bounds for phase %d (roster size %d)",
                                groupConversationId, savedResumePoint.speakerIdx(), savedResumePoint.phaseIdx(), currentSpeakers.size());
                        String driftMessage = "Resume aborted: group config changed while paused (bookmarked speaker index "
                                + savedResumePoint.speakerIdx() + " no longer exists in phase " + savedResumePoint.phaseIdx()
                                + "'s roster of " + currentSpeakers.size()
                                + " speakers) — the discussion remains awaiting approval; fix the config and retry, or cancel";
                        gc.getTranscript().add(new TranscriptEntry(
                                "system", "System",
                                driftMessage,
                                savedResumePoint.phaseIdx(), savedPhaseName != null ? savedPhaseName : "n/a",
                                TranscriptEntryType.ERROR, Instant.now(), driftMessage, null));
                        dropSynthesisEdit.run();
                        restoreGroupPauseAfterDrift(gc, savedPhaseIndex, savedPhaseName, savedPauseType, savedPausedAt, groupConfig,
                                savedTimeoutPolicy, savedApprovalTimeout, systemDecision);
                        removeTokenAndConvertIfSignalled(gc, listener);
                        if (listener != null) {
                            listener.onGroupError(new GroupConversationEventSink.GroupErrorEvent(driftMessage));
                        }
                        return;
                    }
                }
            } catch (Exception e) {
                LOGGER.error("Failed to resume group discussion: " + groupConversationId, e);
                // Transient failure BEFORE executeDiscussion (store hiccup, config
                // unreadable): restore the pause instead of failing the discussion
                // terminally — symmetric with the regular surface.
                dropSynthesisEdit.run();
                restoreGroupPause(gc, savedPhaseIndex, savedPhaseName, savedPauseType, savedPausedAt, null,
                        savedTimeoutPolicy, savedApprovalTimeout);
                // A cancel signalled in this window must win over the restore —
                // remove-and-recheck so a signal racing the remove is not dropped.
                removeTokenAndConvertIfSignalled(gc, listener);
                if (listener != null) {
                    // Curated: never push the raw exception text to an SSE client.
                    listener.onGroupError(new GroupConversationEventSink.GroupErrorEvent(
                            "Resume failed — the discussion remains awaiting approval; retry."));
                }
                return;
            }

            runOwedApprovedResultActions(gc);
            try {
                groupConversationService.executeDiscussion(gc, groupConfig, phases, question, listener, startFromPhase);
            } catch (Exception e) {
                // executeDiscussion already persisted the terminal state (FAILED or
                // CANCELLED) and fired the listener — do NOT restore the pause or
                // fire a second error event here.
                LOGGER.errorf(e, "Resumed group discussion %s failed", groupConversationId);
            }
        };
        try {
            // The approver's identity carries the rest of the discussion only when the
            // approver started it. An admin or eddi-approver deciding someone else's
            // discussion saw the pause and nothing after it, so the member turns that
            // follow run with no caller — a ${caller:token} call fails closed rather
            // than going out with the approver's token (same rule as a conversation
            // resume, ConversationHitlService).
            executorService.submit(callerIdentityContext.withIdentity(
                    resumeCallerFor(callerIdentityContext.callerForStartedTurn(), gc), resumeWork));
        } catch (RuntimeException e) {
            // Executor saturated/shut down — no thread will run the resume. The CAS
            // above already consumed the pause; restore it so the approval remains
            // actionable instead of leaving an IN_PROGRESS zombie.
            dropSynthesisEdit.run();
            restoreGroupPause(gc, savedPhaseIndex, savedPhaseName, savedPauseType, savedPausedAt, null,
                    savedTimeoutPolicy, savedApprovalTimeout);
            // Remove-and-recheck like every other rollback path — a plain remove
            // here dropped a cancel signalled between token registration and this
            // rollback, leaving a "cancelled" discussion stuck AWAITING_APPROVAL.
            removeTokenAndConvertIfSignalled(gc, listener);
            throw new IResourceStore.ResourceStoreException(
                    "Failed to submit resumed group discussion: " + e.getMessage(), e);
        }

        // #35: only NOW — after the resume was actually enqueued — count the resume
        // and write the audit entry, so a rolled-back submit does not pollute the
        // metric or the compliance trail (mirrors the regular surface).
        counterGroupHitlResume.increment();
        auditHitlDecision(gc, decision, pauseFacts, groupHitlConfig, reviewEditor);

        // The live gc instance is being mutated by the background thread — hand
        // the HTTP layer a freshly-read copy instead (CME-safe serialization).
        try {
            return conversationStore.read(groupConversationId);
        } catch (Exception e) {
            LOGGER.debugf("Could not re-read group conversation %s for the response: %s",
                    groupConversationId, e.getMessage());
            return gc;
        }
    }

    /**
     * Whether this decision would complete at least one task now awaiting approval
     * on a TASK pause — an explicit {@code APPROVED} entry, or an approve verdict
     * without task approvals (the approve-all shortcut and a timeout's
     * AUTO_APPROVE).
     */
    static boolean approvesAwaitingTasks(GroupConversation gc, GroupApprovalRequest request, boolean hasTaskApprovals,
                                         Set<String> awaiting) {
        if (gc.getTaskList() == null || gc.getHitlPauseType() != HitlPauseType.TASK || awaiting.isEmpty()) {
            return false;
        }
        if (hasTaskApprovals) {
            return request.getTaskApprovals().entrySet().stream()
                    .anyMatch(e -> awaiting.contains(e.getKey()) && "APPROVED".equalsIgnoreCase(e.getValue()));
        }
        return request.getDecision() != null && request.getDecision().getVerdict() == HitlDecision.HitlVerdict.APPROVED;
    }

    /**
     * Why the pause's bookmarked phase is no longer at its bookmark in
     * {@code phases} — no phase at that index, or one with another name than the
     * one paused — or {@code null} when it still is. A pause without a phase name
     * is checked by index only.
     */
    static String bookmarkedPhaseDrift(GroupConversation gc, List<DiscussionPhase> phases) {
        int phaseIdx = gc.getPausedAtPhaseIndex();
        if (phaseIdx < 0 || phaseIdx >= phases.size()) {
            return "no phase at index " + phaseIdx;
        }
        String actual = phases.get(phaseIdx).name();
        String paused = gc.getPausedPhaseName();
        if (paused != null && !paused.equals(actual)) {
            return "expected phase '" + LogSanitizer.sanitize(paused) + "' at index " + phaseIdx + " but found '"
                    + LogSanitizer.sanitize(actual) + "'";
        }
        return null;
    }

    /**
     * Records the approved-result action each task approved by this decision owes,
     * when the paused phase configures one. A TASK pause is mid-phase, so the
     * approved tasks belong to the bookmarked phase; a phase list that no longer
     * has it there (config drift — the resume restores the pause) records nothing.
     */
    private void recordApprovedResultActions(GroupConversation gc, AgentGroupConfiguration config, Set<String> candidates,
                                             HitlDecision decision) {
        if (approvedResultActions == null || config == null || candidates.isEmpty() || gc.getHitlPauseType() != HitlPauseType.TASK) {
            return;
        }
        List<DiscussionPhase> phases = groupConversationService.effectivePhases(gc, config);
        if (bookmarkedPhaseDrift(gc, phases) != null) {
            // Unreachable for an approval — resumeDiscussion refused it before any task
            // was completed; kept so this method never records against the wrong phase.
            return;
        }
        int phaseIdx = gc.getPausedAtPhaseIndex();
        DiscussionPhase phase = phases.get(phaseIdx);
        if (phase.onApproved() == null) {
            return;
        }
        String approvedBy = decision != null ? decision.getDecidedBy() : null;
        if (approvedBy == null) {
            CallerIdentity caller = callerIdentityContext != null ? callerIdentityContext.captureOrCurrent() : null;
            approvedBy = caller != null ? caller.userId() : null;
        }
        int added = approvedResultActions.recordApprovals(gc, phase, phaseIdx, candidates, approvedBy);
        if (added > 0) {
            LOGGER.infof("Group conversation %s: %d approved task(s) owe phase '%s''s onApproved action", LogSanitizer.sanitize(gc.getId()),
                    added, LogSanitizer.sanitize(phase.name()));
        }
    }

    /**
     * Restores a consumed group pause after a failed resume: re-sets the bookmark
     * fields, CAS-flips IN_PROGRESS back to AWAITING_APPROVAL, and re-arms the
     * timeout schedule. The human decision is lost (it was never executed) but the
     * approval remains actionable — a transient failure must not terminally FAIL a
     * multi-agent discussion.
     */
    /**
     * How a decision the system made on a pause is attributed
     * ({@code system:timeout}).
     */
    static final String SYSTEM_DECIDER_PREFIX = "system:";

    /**
     * Restores a pause whose resume found the group configuration changed. A
     * human's approval restores it as {@link #restoreGroupPause} does. A decision
     * the system made restores it to wait for a human, with no timer: the timer
     * would decide again, find the same changed configuration, and repeat that
     * every few minutes, each time adding a transcript entry and an audit entry.
     */
    void restoreGroupPauseAfterDrift(GroupConversation gc, int phaseIndex, String phaseName, HitlPauseType pauseType, Instant pausedAt,
                                     AgentGroupConfiguration configOrNull, HitlTimeoutPolicy fallbackTimeoutPolicy,
                                     String fallbackApprovalTimeout, boolean systemDecision) {
        if (!systemDecision) {
            restoreGroupPause(gc, phaseIndex, phaseName, pauseType, pausedAt, configOrNull, fallbackTimeoutPolicy, fallbackApprovalTimeout);
            return;
        }
        restoreGroupPause(gc, phaseIndex, phaseName, pauseType, pausedAt, configOrNull, fallbackTimeoutPolicy, fallbackApprovalTimeout, false);
    }

    public void restoreGroupPause(GroupConversation gc, int phaseIndex, String phaseName,
                                  HitlPauseType pauseType, Instant pausedAt,
                                  AgentGroupConfiguration configOrNull,
                                  HitlTimeoutPolicy fallbackTimeoutPolicy, String fallbackApprovalTimeout) {
        restoreGroupPause(gc, phaseIndex, phaseName, pauseType, pausedAt, configOrNull, fallbackTimeoutPolicy, fallbackApprovalTimeout, true);
    }

    /**
     * @param rearm
     *            false: the restored pause waits for a human, its timeout policy is
     *            recorded as WAIT_INDEFINITELY and no timeout is armed
     */
    private void restoreGroupPause(GroupConversation gc, int phaseIndex, String phaseName,
                                   HitlPauseType pauseType, Instant pausedAt,
                                   AgentGroupConfiguration configOrNull,
                                   HitlTimeoutPolicy fallbackTimeoutPolicy, String fallbackApprovalTimeout, boolean rearm) {
        try {
            gc.setState(GroupConversationState.AWAITING_APPROVAL);
            gc.setPausedAt(pausedAt);
            gc.setPausedAtPhaseIndex(phaseIndex);
            gc.setPausedPhaseName(phaseName);
            gc.setHitlPauseType(pauseType != null ? pauseType : HitlPauseType.PHASE);
            gc.setHitlPauseReason("Pause restored after failed resume");
            // #29: resumeDiscussion already NULLED the in-memory timeout bookmark
            // before the CAS, so we must re-set it here or the restore persists a
            // disarmed policy. Prefer a fresh config read; if that fails, fall back
            // to the bookmark values captured BEFORE the clear — never leave null,
            // which parsePolicy treats as WAIT_INDEFINITELY (silently disarming a
            // finite AUTO_REJECT/ABORT policy).
            var config = configOrNull;
            if (config == null) {
                try {
                    var resId = groupStore.getCurrentResourceId(gc.getGroupId());
                    config = resId != null ? groupStore.read(gc.getGroupId(), resId.getVersion()) : null;
                } catch (Exception ignored) {
                    // fall through to the captured fallback below
                }
            }
            if (config != null && config.getHitlConfig() != null) {
                gc.setHitlTimeoutPolicy(config.getHitlConfig().getTimeoutPolicy() != null
                        ? config.getHitlConfig().getTimeoutPolicy()
                        : HitlTimeoutPolicy.WAIT_INDEFINITELY);
                gc.setHitlApprovalTimeout(config.getHitlConfig().getApprovalTimeout());
            } else {
                // Config unreadable — preserve the original bookmark so a finite
                // policy is not silently disarmed.
                gc.setHitlTimeoutPolicy(fallbackTimeoutPolicy);
                gc.setHitlApprovalTimeout(fallbackApprovalTimeout);
            }
            if (!rearm) {
                gc.setHitlTimeoutPolicy(HitlTimeoutPolicy.WAIT_INDEFINITELY);
                gc.setHitlApprovalTimeout(null);
            }
            // The resume consumed the context with the bookmark; the pause lives on, so
            // it needs one again (PHASE/TASK pauses only — they are the ones that render).
            if (gc.getHitlPauseType() == HitlPauseType.PHASE || gc.getHitlPauseType() == HitlPauseType.TASK) {
                gc.setHitlApprovalContext(renderApprovalContext(gc, config, phaseIndex, gc.getHitlPauseType().name()));
            }
            conversationStore.updateIfState(gc, GroupConversationState.IN_PROGRESS);
            if (rearm) {
                scheduleGroupHitlTimeout(gc);
            }
            LOGGER.warnf("Group resume of %s failed — pause restored (AWAITING_APPROVAL%s)", gc.getId(),
                    rearm ? "" : ", waiting for a human: the timeout decision found the config changed");
        } catch (Exception e) {
            LOGGER.errorf(e, "Failed to restore group pause after failed resume: %s", gc.getId());
        }
    }

    // =================================================================
    // I6 — human member turns: pause commit, submission, timeout
    // =================================================================

    /**
     * Upper bound on one human submission — transcripts are documents, not blobs.
     */
    static final int MAX_HUMAN_INPUT_LENGTH = 100_000;

    /**
     * Commits an {@code AWAITING_HUMAN_INPUT} pause for a HUMAN member's turn (I6).
     * The commitPause sibling, deliberately NOT folded into it: the states, the
     * pause payloads, the timeout policies and the resolution surfaces all differ —
     * sharing a method body would couple what the design keeps apart.
     *
     * @param turnCountIncludingThisTurn
     *            the leg's turn count PLUS ONE for the human turn being paused on —
     *            the turn is spent when it resolves (submission or SKIP_TURN), and
     *            the resumed leg's counter is seeded from this bookmark, so
     *            counting it here is what keeps a human turn from being free
     * @param entryTypeName
     *            {@link TranscriptEntryType} name the eventual submission is
     *            recorded as — the phase's natural type, captured now so a config
     *            edit while paused cannot re-type the entry
     */
    public void commitHumanTurnPause(GroupConversation gc, int phaseIdx, DiscussionPhase phase, int repeatIdx,
                                     PhaseExecutionEngine.HumanTurnRequired turn, int turnCountIncludingThisTurn,
                                     String entryTypeName, GroupDiscussionEventListener listener,
                                     AgentGroupConfiguration config)
            throws IResourceStore.ResourceStoreException {
        GroupMember member = turn.member();
        var humanConfig = config != null && config.getHumanMemberConfig() != null
                ? config.getHumanMemberConfig()
                : new AgentGroupConfiguration.HumanMemberConfig();

        gc.setResumePoint(new GroupConversation.ResumePoint(phaseIdx, repeatIdx, turn.speakerIdx(),
                turn.parallel()
                        ? GroupConversation.RESUME_KIND_HUMAN_TURN_PARALLEL
                        : GroupConversation.RESUME_KIND_HUMAN_TURN));
        gc.setPendingHumanInput(new GroupConversation.PendingHumanInput(
                member.agentId(), member.displayName(), phaseIdx, repeatIdx, turn.speakerIdx(),
                entryTypeName, turn.renderedPrompt(), humanConfig.onTimeout().name(), Instant.now(), turn.detail()));
        gc.setState(GroupConversationState.AWAITING_HUMAN_INPUT);
        gc.setPausedAt(Instant.now());
        gc.setPausedAtPhaseIndex(phaseIdx);
        gc.setPausedPhaseName(phase.name());
        gc.setPausedTurnCount(turnCountIncludingThisTurn);
        gc.setHitlPauseType(HitlPauseType.HUMAN_TURN);
        gc.setHitlPauseReason("Waiting for input from " + member.displayName() + " — phase: " + phase.name());
        // The ISO-8601 duration rides the shared bookmark field (REST visibility +
        // crash-recovery re-arm); the SKIP_TURN/ABORT policy rides the pending
        // record — it is not a HitlTimeoutPolicy and must not pretend to be one.
        gc.setHitlApprovalTimeout(humanConfig.turnTimeout());
        gc.setHitlTimeoutPolicy(null);
        // H14a: only while still running — a cancel committed elsewhere must win.
        RunningDiscussionWrites.updateWhileRunning(conversationStore, gc);

        scheduleHumanTurnTimeout(gc);
        counterGroupHitlPause.increment();

        if (listener != null) {
            listener.onHumanInputRequested(new GroupConversationEventSink.HumanInputRequestedEvent(
                    member.agentId(), member.displayName(), phaseIdx, phase.name(), turn.detail()));
        }
        LOGGER.infof("Group discussion %s paused for human input from member '%s' at phase %d",
                LogSanitizer.sanitize(gc.getId()), LogSanitizer.sanitize(member.agentId()), phaseIdx);
    }

    /**
     * Commits an {@code AWAITING_HUMAN_INPUT} pause for a facilitator's
     * ESCALATE_HUMAN move (I12), riding I6's pending-input machinery whole: the
     * same state, the same submission endpoint and access guard (the configured
     * principal or an admin), the same timeout schedule, the same inbox surface.
     * <p>
     * What differs is the bookmark's shape: an escalation is not a speaker's turn,
     * so it points at where the discussion RESUMES — the next repeat (mid-phase
     * checkpoint) or the next phase (boundary checkpoint) — with {@code
     * speakerIdx = -1}, which the shared resolution path's {@code +1} advance turns
     * into "start at speaker 0". The answer records as a peer-visible
     * {@code FOLLOW_UP} entry: injected human guidance is meant to be read, unlike
     * the peer-hidden FACILITATION bookkeeping around it.
     *
     * @param phaseList
     *            the RUNTIME phase list the loop is executing — the resume phase's
     *            name is read from it, never from the config, because the
     *            facilitator may have just diverged the two (a CALL_VOTE then an
     *            immediate escalation is the concrete case)
     */
    public void commitFacilitatorEscalationPause(GroupConversation gc, int resumePhaseIdx, int resumeRepeatIdx,
                                                 List<DiscussionPhase> phaseList,
                                                 FacilitatorEngine.FacilitatorAction.Escalation escalation,
                                                 int turnCountIncludingThisTurn, GroupDiscussionEventListener listener,
                                                 AgentGroupConfiguration config)
            throws IResourceStore.ResourceStoreException {
        var humanConfig = config != null && config.getHumanMemberConfig() != null
                ? config.getHumanMemberConfig()
                : new AgentGroupConfiguration.HumanMemberConfig();
        DiscussionPhase resumePhase = phaseList.get(resumePhaseIdx);

        gc.setResumePoint(new GroupConversation.ResumePoint(resumePhaseIdx, resumeRepeatIdx, -1,
                GroupConversation.RESUME_KIND_HUMAN_TURN));
        gc.setPendingHumanInput(new GroupConversation.PendingHumanInput(
                escalation.principalId(), escalation.principalId(), resumePhaseIdx, resumeRepeatIdx, -1,
                TranscriptEntryType.FOLLOW_UP.name(), escalation.question(), humanConfig.onTimeout().name(),
                Instant.now()));
        gc.setState(GroupConversationState.AWAITING_HUMAN_INPUT);
        gc.setPausedAt(Instant.now());
        gc.setPausedAtPhaseIndex(resumePhaseIdx);
        gc.setPausedPhaseName(resumePhase.name());
        gc.setPausedTurnCount(turnCountIncludingThisTurn);
        gc.setHitlPauseType(HitlPauseType.HUMAN_TURN);
        gc.setHitlPauseReason("Facilitator escalation — waiting for input from " + escalation.principalId());
        gc.setHitlApprovalTimeout(humanConfig.turnTimeout());
        gc.setHitlTimeoutPolicy(null);
        // H14a: only while still running — a cancel committed elsewhere must win.
        RunningDiscussionWrites.updateWhileRunning(conversationStore, gc);

        scheduleHumanTurnTimeout(gc);
        counterGroupHitlPause.increment();

        if (listener != null) {
            listener.onHumanInputRequested(new GroupConversationEventSink.HumanInputRequestedEvent(
                    escalation.principalId(), escalation.principalId(), resumePhaseIdx, resumePhase.name()));
        }
        LOGGER.infof("Group discussion %s paused on a facilitator escalation to '%s' (resumes at phase %d)",
                LogSanitizer.sanitize(gc.getId()), LogSanitizer.sanitize(escalation.principalId()), resumePhaseIdx);
    }

    /**
     * One-shot timeout schedule for a human turn. Same schedule NAME as the
     * approval timeout (one armed timeout per conversation, ever), but surface
     * {@code group-human} and a SKIP_TURN/ABORT policy string — the fire handler
     * branches on the surface before it ever parses a {@code HitlTimeoutPolicy}.
     */
    public void scheduleHumanTurnTimeout(GroupConversation gc) {
        try {
            var pending = gc.getPendingHumanInput();
            String timeoutStr = gc.getHitlApprovalTimeout();
            if (pending == null || timeoutStr == null || timeoutStr.isBlank()) {
                return; // wait indefinitely
            }
            Duration timeout = Duration.parse(timeoutStr);
            Instant pausedAt = gc.getPausedAt();
            Instant now = Instant.now();
            Instant fireAt = pausedAt != null ? pausedAt.plus(timeout) : now.plus(timeout);
            if (fireAt.isBefore(now)) {
                fireAt = now.plus(GROUP_HITL_REARM_GRACE);
            }

            var schedule = new ScheduleConfiguration();
            schedule.setName(HitlSchedules.groupTimeoutScheduleName(gc.getId()));
            schedule.setEnabled(true);
            schedule.setOneTimeAt(fireAt.toString());
            schedule.setNextFire(fireAt);
            schedule.setCreatedAt(Instant.now());
            schedule.setMetadata(HitlSchedules.timeoutMetadata(pending.onTimeout(), HitlSchedules.SURFACE_GROUP_HUMAN, gc.getId(),
                    HitlDecision.pauseIdOf(pausedAt)));
            scheduleStore.createSchedule(schedule);
            LOGGER.infof("Scheduled human-turn timeout for %s at %s (policy: %s)",
                    LogSanitizer.sanitize(gc.getId()), fireAt, LogSanitizer.sanitize(pending.onTimeout()));
        } catch (Exception e) {
            timeoutArmFailed(HitlSchedules.SURFACE_GROUP_HUMAN, gc, e);
        }
    }

    /**
     * Records a HUMAN member's submitted response and resumes the discussion (I6).
     * Validation and the config-drift check run BEFORE any mutation, so a stale
     * bookmark refuses the submission instead of needing a rollback; the one
     * failure after the CAS (executor saturation) rolls the append back and
     * restores the pause.
     */
    public GroupConversation submitHumanInput(String groupConversationId, String memberId, String content,
                                              String submittedBy, GroupDiscussionEventListener listener)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException,
            IResourceStore.ResourceNotFoundException, IResourceStore.ResourceModifiedException {
        return submitHumanInput(groupConversationId, memberId, content, null, submittedBy, listener);
    }

    /**
     * As
     * {@link #submitHumanInput(String, String, String, String, GroupDiscussionEventListener)},
     * with the {@code choice} a tie-break answer carries. For a tie-break,
     * {@code choice} is required and {@code content} is an optional rationale; for
     * every other kind {@code content} is required and {@code choice} is ignored.
     */
    public GroupConversation submitHumanInput(String groupConversationId, String memberId, String content, String choice,
                                              String submittedBy, GroupDiscussionEventListener listener)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException,
            IResourceStore.ResourceNotFoundException, IResourceStore.ResourceModifiedException {
        var gc = GroupConversationSchemaMigrations.prepareForResume(conversationStore.read(groupConversationId));
        if (gc.getState() != GroupConversationState.AWAITING_HUMAN_INPUT) {
            throw new GroupDiscussionException("Group conversation is not awaiting human input");
        }
        var pending = gc.getPendingHumanInput();
        if (pending == null) {
            throw new GroupDiscussionException(
                    "Group conversation is awaiting human input but records no pending turn — cancel the discussion");
        }
        if (memberId == null || !memberId.equals(pending.memberId())) {
            throw new IllegalArgumentException(
                    "This conversation is waiting on member '" + pending.memberId() + "'");
        }
        if (pending.detail() != null && pending.detail().isTieBreak()) {
            return tieBreakPauses.resolve(gc, pending, choice, content, submittedBy, listener, gc.getPauseId());
        }
        if (content == null || content.isBlank()) {
            throw new IllegalArgumentException("Content must not be blank");
        }
        if (content.length() > MAX_HUMAN_INPUT_LENGTH) {
            throw new IllegalArgumentException(
                    "Content exceeds the maximum length of " + MAX_HUMAN_INPUT_LENGTH + " characters");
        }
        // Bound to the pause this submission read: a delayed submit must not land on
        // a newer human turn that happens to be pending in the same state.
        return resolveHumanTurn(gc, pending, content, null, submittedBy, listener, gc.getPauseId());
    }

    /**
     * SKIP_TURN timeout resolution: the turn resolves to a SKIPPED entry ("no
     * response within the configured window") and the discussion moves on — the
     * same resume path a submission takes, with a different entry.
     */
    public void skipHumanTurnOnTimeout(String groupConversationId) {
        skipHumanTurnOnTimeout(groupConversationId, null);
    }

    /**
     * @param expectedPauseId
     *            the pause the timeout was armed for
     *            ({@link HitlDecision#pauseIdOf}), or {@code null} for any. A
     *            timeout whose pause was answered — and whose discussion has since
     *            paused on a NEW human turn — must not skip that later turn.
     */
    public void skipHumanTurnOnTimeout(String groupConversationId, String expectedPauseId) {
        try {
            var gc = GroupConversationSchemaMigrations.prepareForResume(conversationStore.read(groupConversationId));
            if (gc.getState() != GroupConversationState.AWAITING_HUMAN_INPUT || gc.getPendingHumanInput() == null) {
                LOGGER.infof("Human-turn timeout for %s skipped — no longer awaiting human input", groupConversationId);
                return;
            }
            if (expectedPauseId != null && !expectedPauseId.equals(HitlDecision.pauseIdOf(gc.getPausedAt()))) {
                LOGGER.infof("Human-turn timeout for %s skipped — the turn it was armed for was already resolved",
                        LogSanitizer.sanitize(groupConversationId));
                return;
            }
            var pending = gc.getPendingHumanInput();
            if (pending.detail() != null && pending.detail().isTieBreak()) {
                tieBreakPauses.onTimeout(gc, pending, gc.getPauseId());
                return;
            }
            String reason = HumanTurnSkipReasons.timedOut(pending.displayName(), gc.getHitlApprovalTimeout());
            // Bound to the pause the timeout read (and just checked against
            // expectedPauseId): the write conflicts if the turn was answered and the
            // discussion paused on a new one in between.
            resolveHumanTurn(gc, pending, null, reason, "system:timeout", null, gc.getPauseId());
            LOGGER.infof("Human turn for %s timed out (SKIP_TURN) — member '%s' skipped",
                    groupConversationId, pending.memberId());
        } catch (Exception e) {
            LOGGER.errorf(e, "Failed to skip timed-out human turn for %s", groupConversationId);
            // Not swallowed: HitlTimeoutHandler decides whether the pause is still
            // waiting (re-arm the timeout) or was decided meanwhile (done). Returning
            // normally here made the fire COMPLETED and dropped the timeout.
            throw new IllegalStateException("Failed to skip timed-out human turn for " + groupConversationId, e);
        }
    }

    /**
     * The shared resolution path: append the turn's entry (the submission, or a
     * SKIPPED record), advance the bookmark past the answered speaker, CAS out of
     * AWAITING_HUMAN_INPUT, and re-enter the discussion on a background thread.
     */
    private GroupConversation resolveHumanTurn(GroupConversation gc, GroupConversation.PendingHumanInput pending,
                                               String content, String skipReason, String resolvedBy,
                                               GroupDiscussionEventListener listener, String boundPauseId)
            throws GroupDiscussionException, IResourceStore.ResourceStoreException,
            IResourceStore.ResourceNotFoundException, IResourceStore.ResourceModifiedException {
        String groupConversationId = gc.getId();

        // Config + drift check BEFORE any mutation.
        IResourceStore.IResourceId currentGroupId = groupStore.getCurrentResourceId(gc.getGroupId());
        if (currentGroupId == null) {
            throw new IResourceStore.ResourceNotFoundException("Group not found.");
        }
        AgentGroupConfiguration groupConfig = groupStore.read(gc.getGroupId(), currentGroupId.getVersion());
        // I12: prefer the runtime phase list — a facilitator escalation can pause
        // into a phase the config does not contain (a just-inserted vote), and the
        // drift check below would otherwise refuse every submission for it.
        List<DiscussionPhase> phases = groupConversationService.effectivePhases(gc, groupConfig);
        GroupConversation.ResumePoint bookmark = gc.getResumePoint();
        if (bookmark == null || bookmark.phaseIdx() != pending.phaseIdx()) {
            throw new GroupDiscussionException(
                    "The paused turn's bookmark is missing or inconsistent — cancel the discussion");
        }
        if (pending.phaseIdx() >= phases.size()
                || (gc.getPausedPhaseName() != null
                        && !gc.getPausedPhaseName().equals(phases.get(pending.phaseIdx()).name()))) {
            throw new GroupDiscussionException(
                    "Group config changed while paused — the bookmarked phase no longer matches; fix the config or cancel");
        }

        TranscriptEntry entry;
        if (skipReason != null) {
            entry = new TranscriptEntry(pending.memberId(), pending.displayName(), null, pending.phaseIdx(),
                    phases.get(pending.phaseIdx()).name(), TranscriptEntryType.SKIPPED, Instant.now(), skipReason, null);
        } else {
            TranscriptEntryType entryType;
            try {
                entryType = TranscriptEntryType.valueOf(pending.entryType());
            } catch (Exception e) {
                // hand-edited or legacy — a mis-typed entry beats a refused turn
                LOGGER.warnf("Pending human turn for %s carries unknown entry type '%s' — recording as OPINION",
                        groupConversationId, pending.entryType());
                entryType = TranscriptEntryType.OPINION;
            }
            entry = new TranscriptEntry(pending.memberId(), pending.displayName(), content, pending.phaseIdx(),
                    phases.get(pending.phaseIdx()).name(), entryType, Instant.now(), null, null);
        }

        // Saved for the one rollback path below (executor saturation).
        final Instant savedPausedAt = gc.getPausedAt();
        final String savedPausedPhaseName = gc.getPausedPhaseName();
        final int savedPausedPhaseIdx = gc.getPausedAtPhaseIndex();
        final String savedApprovalTimeout = gc.getHitlApprovalTimeout();
        final String savedPauseReason = gc.getHitlPauseReason();

        gc.getTranscript().add(entry);
        // A human task-force task: complete, gate or fail it with this answer.
        final var taskBefore = GroupHumanTasks.applyResult(gc, groupConfig, phases.get(pending.phaseIdx()), pending, content, skipReason);
        // Advance past the answered speaker; RESUME_KIND is preserved so a
        // parallel tail resumes as a parallel tail.
        gc.setResumePoint(new GroupConversation.ResumePoint(pending.phaseIdx(), pending.repeatIdx(),
                pending.speakerIdx() + 1, bookmark.pauseKind()));
        gc.setPendingHumanInput(null);
        gc.setPausedAt(null);
        gc.setPausedAtPhaseIndex(-1);
        gc.setPausedPhaseName(null);
        gc.setHitlPauseType(null);
        gc.setHitlPauseReason(null);
        gc.setHitlTimeoutPolicy(null);
        gc.setHitlApprovalTimeout(null);
        gc.setHitlApprovalContext(null);
        gc.setState(GroupConversationState.IN_PROGRESS);
        gc.setLastModified(Instant.now());
        // Double-submit / concurrent-cancel race → ResourceModifiedException → 409.
        conversationStore.updateIfStateAndPause(gc, GroupConversationState.AWAITING_HUMAN_INPUT, boundPauseId);

        // Same post-CAS order as resumeDiscussion: token first (a racing cancel
        // must find a signalable token), then the schedule. The metric, the audit
        // entry and the resume event are deliberately deferred until the resume is
        // actually ENQUEUED below — a submit failure rolls the pause back, and a
        // rolled-back attempt must not pollute the resume metric or the EU-AI-Act
        // audit trail (the same rule resumeDiscussion follows).
        discussionControls.put(gc.getId(), new DiscussionControlToken());
        deleteGroupHitlTimeoutSchedule(groupConversationId);

        final int startFromPhase = pending.phaseIdx();
        var question = gc.getResumeQuestion() != null ? gc.getResumeQuestion() : gc.getOriginalQuestion();
        Runnable resumeWork = () -> {
            runOwedApprovedResultActions(gc);
            try {
                groupConversationService.executeDiscussion(gc, groupConfig, phases, question, listener, startFromPhase);
            } catch (Exception e) {
                // executeDiscussion persisted the terminal state itself.
                LOGGER.errorf(e, "Resumed group discussion %s failed after human turn resolution", groupConversationId);
            }
        };
        try {
            // The submitter is often not the owner (a HUMAN member answering a turn,
            // or an admin). Their bearer token must not ride along into the rest of
            // the owner's discussion — the same rule as the approval resume.
            executorService.submit(callerIdentityContext.withIdentity(
                    resumeCallerFor(callerIdentityContext.callerForStartedTurn(), gc), resumeWork));
        } catch (RuntimeException e) {
            // No thread will run the resume — roll the append back and restore the
            // pause, so the member's turn is not silently swallowed.
            LOGGER.errorf(e, "Could not schedule resumed discussion %s after human turn — restoring the pause",
                    groupConversationId);
            synchronized (gc.getTranscript()) {
                gc.getTranscript().remove(entry);
            }
            GroupHumanTasks.restore(gc, taskBefore);
            gc.setResumePoint(bookmark);
            gc.setPendingHumanInput(pending);
            gc.setState(GroupConversationState.AWAITING_HUMAN_INPUT);
            gc.setPausedAt(savedPausedAt);
            gc.setPausedAtPhaseIndex(savedPausedPhaseIdx);
            gc.setPausedPhaseName(savedPausedPhaseName);
            gc.setHitlPauseType(HitlPauseType.HUMAN_TURN);
            gc.setHitlPauseReason(savedPauseReason);
            gc.setHitlApprovalTimeout(savedApprovalTimeout);
            gc.setLastModified(Instant.now());
            try {
                conversationStore.updateIfState(gc, GroupConversationState.IN_PROGRESS);
                scheduleHumanTurnTimeout(gc);
            } catch (Exception restoreEx) {
                LOGGER.errorf(restoreEx, "Failed to restore human pause for %s", groupConversationId);
            }
            // Remove-and-recheck, not a plain remove: a cancel signalled between
            // the token registration above and this rollback would otherwise be
            // dropped with the discarded token, leaving a "cancelled" discussion
            // restored to AWAITING_HUMAN_INPUT with an armed timer.
            removeTokenAndConvertIfSignalled(gc, listener);
            throw new GroupDiscussionException("Could not schedule the resumed discussion — try again", e);
        }

        // The resume is committed and enqueued — now count it, audit it, and tell
        // SSE subscribers the discussion is live again.
        counterGroupHitlResume.increment();
        auditHumanTurnResolution(gc, pending, resolvedBy, skipReason != null);
        if (listener != null) {
            listener.onHitlResume(new GroupConversationEventSink.HitlResumeEvent(
                    skipReason != null ? "HUMAN_TURN_SKIPPED" : "HUMAN_INPUT", null, resolvedBy));
        }

        // A freshly-read copy, not the live instance: resumeWork mutates gc on a
        // background thread (transcript appends, cost maps) while the caller
        // serializes the return value — handing back the live object is a
        // serialization-time race.
        try {
            return conversationStore.read(groupConversationId);
        } catch (Exception e) {
            LOGGER.debugf("Post-resume re-read of %s failed (%s) — returning the pre-resume snapshot state",
                    groupConversationId, e.getMessage());
            return gc;
        }
    }

    /** Audit entry for a human turn's resolution (submission or timeout skip). */
    private void auditHumanTurnResolution(GroupConversation gc, GroupConversation.PendingHumanInput pending,
                                          String resolvedBy, boolean skipped) {
        if (auditLedgerService == null || !auditLedgerService.isEnabled()) {
            return;
        }
        try {
            var detail = new LinkedHashMap<String, Object>();
            detail.put("verdict", skipped ? "HUMAN_TURN_SKIPPED" : "HUMAN_INPUT_SUBMITTED");
            detail.put("memberId", pending.memberId());
            detail.put("decidedBy", resolvedBy != null ? resolvedBy : "unknown");
            detail.put("automated", resolvedBy != null && resolvedBy.startsWith("system:"));
            detail.put("surface", "group");
            auditLedgerService.submit(new AuditEntry(
                    UUID.randomUUID().toString(), gc.getId(), gc.getGroupId(), null, gc.getUserId(),
                    null, -1, "hitl.approval", "hitl", -1, 0L,
                    Map.of(), detail, null, null, List.of(), 0.0,
                    Instant.now(), null, null));
        } catch (Exception e) {
            LOGGER.warnf("Failed to submit human-turn audit entry for group conversation %s: %s",
                    gc.getId(), e.getMessage());
        }
    }

    /**
     * The pause of {@code gc} as the audit contract describes it. {@code pausedAt}
     * is passed separately because a cancel clears it first.
     */
    static HitlDecisionRecords.GroupPause groupPauseFacts(GroupConversation gc, Instant pausedAt) {
        List<String> awaiting = gc.getTaskList() == null
                ? List.of()
                : gc.getTaskList().all().stream()
                        .filter(t -> t.status() == SharedTaskList.TaskStatus.AWAITING_APPROVAL)
                        .map(SharedTaskList.TaskItem::id)
                        .toList();
        return new HitlDecisionRecords.GroupPause(gc.getHitlPauseType() != null ? gc.getHitlPauseType().name() : HitlPauseType.PHASE.name(),
                gc.getPausedPhaseName(), pausedAt, gc.getHitlTimeoutPolicy() != null ? gc.getHitlTimeoutPolicy().name() : null, awaiting,
                gc.getHitlPauseReason());
    }

    /**
     * Submits an {@code hitl.approval} audit entry for a group HITL decision (#15,
     * EU AI Act). Covers human and automated timeout decisions. Schema 2: one unit
     * for the phase, or one per decided task — see {@link HitlApprovalAudit}.
     */
    private void auditHitlDecision(GroupConversation gc, HitlDecision decision, HitlDecisionRecords.GroupPause pause,
                                   AgentGroupConfiguration.HitlConfig hitlConfig, GroupReviewEditor reviewEditor) {
        if (auditLedgerService == null || !auditLedgerService.isEnabled() || decision == null) {
            return;
        }
        try {
            approvalAudit.write(HitlDecisionRecords.groupDecision(gc.getId(), gc.getGroupId(), gc.getUserId(), decision, hitlConfig, pause,
                    reviewEditor != null ? reviewEditor.taskOutcomes() : Map.of(), reviewEditor != null ? reviewEditor.synthesisSummary() : null));
        } catch (Exception e) {
            LOGGER.warnf("Failed to submit HITL audit entry for group conversation %s: %s",
                    gc.getId(), e.getMessage());
        }
    }

    /**
     * Submits an {@code hitl.approval} audit entry when a pending approval is
     * cancelled — a human (or timeout policy) decided NOT to let the gated work
     * proceed, which is just as much an HITL decision as approve/reject.
     */
    public void auditHitlCancellation(GroupConversation gc, ControlSignal mode) {
        auditHitlCancellation(gc, mode, gc != null ? gc.getPausedAt() : null);
    }

    /**
     * As above, with the {@code pausedAt} of the cancelled pause (a cancel clears
     * it before it audits). {@code decidedBy} is the caller the cancel runs for, or
     * {@code system:unattributed} for a cancel no request identity carries (a
     * timeout ABORT, crash recovery).
     */
    public void auditHitlCancellation(GroupConversation gc, ControlSignal mode, Instant pausedAt) {
        auditHitlCancellation(gc, mode, pausedAt, null);
    }

    /**
     * As above; {@code signalledBy}, when not null, is the caller that signalled a
     * cancel the running leg now audits on its own thread, and wins over the
     * thread's identity.
     */
    void auditHitlCancellation(GroupConversation gc, ControlSignal mode, Instant pausedAt, String signalledBy) {
        if (auditLedgerService == null || !auditLedgerService.isEnabled()) {
            return;
        }
        try {
            String cancelledBy = signalledBy;
            if (cancelledBy == null) {
                CallerIdentity caller = callerIdentityContext != null ? callerIdentityContext.captureOrCurrent() : null;
                cancelledBy = caller != null && caller.userId() != null ? caller.userId() : "system:unattributed";
            }
            AgentGroupConfiguration.HitlConfig hitlConfig = null;
            try {
                IResourceStore.IResourceId resId = groupStore.getCurrentResourceId(gc.getGroupId());
                hitlConfig = resId != null ? groupStore.read(gc.getGroupId(), resId.getVersion()).getHitlConfig() : null;
            } catch (Exception e) {
                LOGGER.debugf("Group config of %s not readable for the cancel audit: %s", LogSanitizer.sanitize(gc.getGroupId()),
                        e.getMessage());
            }
            approvalAudit.write(HitlDecisionRecords.groupCancellation(gc.getId(), gc.getGroupId(), gc.getUserId(), hitlConfig,
                    groupPauseFacts(gc, pausedAt), mode != null ? mode.name() : ControlSignal.CANCEL_GRACEFUL.name(), cancelledBy));
        } catch (Exception e) {
            LOGGER.warnf("Failed to submit HITL cancellation audit entry for group conversation %s: %s",
                    LogSanitizer.sanitize(gc.getId()), LogSanitizer.sanitize(e.getMessage()));
        }
    }

    /**
     * Releases resources held across an HITL pause once the conversation reaches a
     * terminal state OUTSIDE the executeDiscussion finally block (cancel-of-paused,
     * REJECTED resume). executeDiscussion skips cleanup while AWAITING_APPROVAL —
     * without this, ephemeral dynamic agents stay deployed and the signing guard's
     * record of the withheld entries it logged (see
     * {@link GroupSigningGuard#forgetConversation}) lingers until the guard's
     * bounded cache evicts it.
     */
    public void cleanupAfterTerminalState(GroupConversation gc) {
        signingGuard.forgetConversation(gc.getId());
        try {
            IResourceStore.IResourceId resId = groupStore.getCurrentResourceId(gc.getGroupId());
            if (resId == null) {
                LOGGER.warnf("Terminal cleanup: group config %s not found — ephemeral agents of GC %s not cleaned",
                        LogSanitizer.sanitize(gc.getGroupId()), LogSanitizer.sanitize(gc.getId()));
                return;
            }
            var config = groupStore.read(gc.getGroupId(), resId.getVersion());
            groupConversationService.cleanupEphemeralAgents(gc, config);
        } catch (Exception e) {
            LOGGER.warnf("Terminal cleanup failed for group conversation %s: %s", LogSanitizer.sanitize(gc.getId()),
                    LogSanitizer.sanitize(e.getMessage()));
        }
    }

    /**
     * Deletes any existing HITL timeout schedule for the given group conversation.
     * Called on resume and cancel to prevent stale fires.
     */
    public void deleteGroupHitlTimeoutSchedule(String groupConversationId) {
        try {
            int deleted = scheduleStore.deleteSchedulesByName(
                    HitlSchedules.groupTimeoutScheduleName(groupConversationId));
            if (deleted > 0) {
                LOGGER.infof("Cleaned up %d group HITL timeout schedule(s) for %s", deleted, LogSanitizer.sanitize(groupConversationId));
            }
        } catch (Exception e) {
            LOGGER.warnf("Failed to delete group HITL timeout schedule for %s: %s",
                    LogSanitizer.sanitize(groupConversationId), LogSanitizer.sanitize(e.getMessage()));
        }
    }
}
