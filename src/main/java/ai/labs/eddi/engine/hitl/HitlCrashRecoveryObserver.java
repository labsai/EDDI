/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.hitl;

import ai.labs.eddi.engine.cluster.ClusterConfig;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.configs.groups.IGroupConversationStore;
import ai.labs.eddi.configs.hitl.HitlTimeoutPolicy;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.GroupConversation.GroupConversationState;
import ai.labs.eddi.datastore.IResourceStore.ResourceNotFoundException;
import ai.labs.eddi.datastore.IResourceStore.ResourceStoreException;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IGroupConversationService;
import ai.labs.eddi.engine.lifecycle.model.ControlSignal;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.org.OrgJobs;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Startup observer that REPAIRS HITL state after a crash or restart — it never
 * destroys a legitimately paused conversation.
 *
 * <p>
 * Recovery actions:
 * <ul>
 * <li><b>Paused conversations with a finite timeout policy</b>
 * (AUTO_APPROVE/AUTO_REJECT/ABORT): the one-shot timeout schedule may have been
 * lost in a crash window. A missing schedule is re-created at the original due
 * time ({@code pausedAt + approvalTimeout}), or shortly after startup if that
 * time has already passed — the configured policy then applies through the
 * normal {@code HitlTimeoutHandler} machinery. A schedule that is still armed
 * is left untouched.</li>
 * <li><b>Paused conversations with WAIT_INDEFINITELY (or no) policy</b>: left
 * untouched. Waiting is exactly what the designer asked for.</li>
 * <li><b>Regular conversations stuck IN_PROGRESS with an intact HITL
 * bookmark</b>: a pod died between the resume CAS and the resume execution. The
 * pause is restored (IN_PROGRESS → AWAITING_HUMAN via CAS) so the approval can
 * be re-issued, and the timeout schedule is re-armed.</li>
 * <li><b>Regular conversations stuck IN_PROGRESS without a bookmark</b>:
 * transitioned to EXECUTION_INTERRUPTED via CAS (unlocks say()).</li>
 * <li><b>Group discussions left IN_PROGRESS or SYNTHESIZING by a crash</b>:
 * cancelled. A group discussion persists a running state for its whole
 * (potentially long) run, so the state alone does not tell a dead leg from a
 * live one; the age does. On a single node every leg this process runs was
 * started or resumed after the JVM started, and each of those transitions
 * stamps {@code lastModified}, so a running discussion last written before the
 * process started belongs to a leg that died with the previous process. Nothing
 * resumes it, and continue/follow-up need COMPLETED, so it used to stay stuck
 * until someone cancelled it by hand.</li>
 * </ul>
 *
 * <p>
 * <b>Cluster mode:</b> with {@code eddi.messaging.type=nats} this observer runs
 * no startup pass; {@code ClusterHitlRecovery} sweeps periodically under leader
 * election instead, and does not sweep running group discussions (a group holds
 * no conversation lease that could prove its leg dead). The caveat below
 * applies to a startup pass only.
 *
 * <p>
 * <b>Rolling-restart caveat:</b> during a rolling restart, another pod may be
 * actively resuming a conversation this observer sees as stuck IN_PROGRESS. The
 * restore is CAS-guarded and the active resume's final store wins, but a brief
 * window exists in which a second resume could be accepted. Worse for groups: a
 * discussion another pod has been running since before this pod started looks
 * interrupted, and is cancelled. Set
 * {@code eddi.hitl.crash-recovery.recover-in-progress=false} in multi-pod
 * deployments without NATS; it turns off both IN_PROGRESS recoveries.
 *
 * <p>
 * Config: {@code eddi.hitl.crash-recovery.enabled} (default {@code true}),
 * {@code eddi.hitl.crash-recovery.recover-in-progress} (default {@code true}).
 *
 * @since 6.0.2
 */
@ApplicationScoped
public class HitlCrashRecoveryObserver {

    private static final Logger LOGGER = Logger.getLogger("ai.labs.eddi.HITL_RECOVERY");

    /**
     * Startup pass: minimum delay before a re-armed, already-overdue timeout fires,
     * so a node coming up does not decide pauses before it is ready.
     */
    private static final Duration REARM_GRACE = Duration.ofMinutes(2);

    /**
     * Cluster sweep: an overdue pause whose schedule is missing fires on the next
     * poll. The sweep runs on a live leader, so there is nothing to wait for — and
     * a grace applied on every sweep is what kept pushing deadlines out (C1).
     */
    private static final Duration CLUSTER_REARM_GRACE = Duration.ZERO;

    private final IConversationMemoryStore conversationMemoryStore;
    private final IGroupConversationStore groupConversationStore;
    private final IScheduleStore scheduleStore;
    private final IConversationService conversationService;
    private final IGroupConversationService groupConversationService;
    private final boolean enabled;
    private final boolean recoverInProgress;
    private final Optional<Duration> pendingMaxAge;

    @Inject
    public HitlCrashRecoveryObserver(
            IConversationMemoryStore conversationMemoryStore,
            IGroupConversationStore groupConversationStore,
            IScheduleStore scheduleStore,
            IConversationService conversationService,
            IGroupConversationService groupConversationService,
            @ConfigProperty(name = "eddi.hitl.crash-recovery.enabled",
                            defaultValue = "true") boolean enabled,
            @ConfigProperty(name = "eddi.hitl.crash-recovery.recover-in-progress",
                            defaultValue = "true") boolean recoverInProgress,
            @ConfigProperty(name = "eddi.hitl.pending.max-age") Optional<Duration> pendingMaxAge) {
        this.conversationMemoryStore = conversationMemoryStore;
        this.groupConversationStore = groupConversationStore;
        this.scheduleStore = scheduleStore;
        this.conversationService = conversationService;
        this.groupConversationService = groupConversationService;
        this.enabled = enabled;
        this.recoverInProgress = recoverInProgress;
        this.pendingMaxAge = pendingMaxAge;
    }

    /** Upper bound of paused conversations scanned per recovery pass. */
    private static final int RECOVERY_SCAN_LIMIT = 10_000;

    /**
     * The states a group leg persists while it runs — what a crash leaves behind.
     */
    private static final List<GroupConversationState> RUNNING_GROUP_STATES = List.of(
            GroupConversationState.IN_PROGRESS, GroupConversationState.SYNTHESIZING);

    /** Upper bound of paused conversations scanned per retention sweep. */
    private static final int RETENTION_SCAN_LIMIT = 10_000;

    /**
     * Cluster mode switch: when NATS is the messaging type no recovery runs at
     * startup. Every rolling update starts a node, and recovering on boot parked
     * the LIVE turns other nodes were running (their conversations are IN_PROGRESS
     * too). The leader-elected periodic sweep in {@code ClusterHitlRecovery}
     * recovers instead, and only conversations that hold no lease and stayed
     * unchanged for {@code eddi.cluster.hitl-recovery.min-age}. Field-injected;
     * null in tests built with {@code new}.
     */
    @Inject
    ClusterConfig clusterConfig;

    // 'event' is the required CDI observer trigger — the method fires on
    // StartupEvent regardless of whether the payload is read.
    @SuppressWarnings("unused")
    void onStartup(@Observes StartupEvent event) {
        OrgJobs.run("startup:HitlCrashRecoveryObserver.onStartup", () -> onStartupBound(event));
    }

    private void onStartupBound(StartupEvent event) {
        if (!enabled) {
            LOGGER.info("HITL crash recovery disabled via config.");
            return;
        }
        if (clusterConfig != null && clusterConfig.isNats()) {
            LOGGER.info("HITL crash recovery: cluster mode — no startup pass; the elected leader sweeps periodically.");
            return;
        }
        // Run OFF the boot path: a deployment with many paused conversations must
        // not block application readiness on the repair sweep.
        Thread.ofVirtual().name("hitl-crash-recovery").start(this::runRecovery);
    }

    /** Runs one full recovery pass synchronously, against this JVM's start. */
    void runRecovery() {
        runRecovery(Instant.ofEpochMilli(ManagementFactory.getRuntimeMXBean().getStartTime()));
    }

    /**
     * Package-private for tests — one full recovery pass, synchronously.
     *
     * @param processStart
     *            when this process started: a running group discussion last written
     *            before it belongs to a leg that died with an earlier process
     */
    void runRecovery(Instant processStart) {
        LOGGER.info("HITL crash recovery running...");
        int rearmedRegular;
        int recoveredInProgress;
        int rearmedGroup;
        int cancelledGroups;
        passRetryBudgetMillis.set(new long[]{retryBudgetPerPass.toMillis()});
        try {
            rearmedRegular = repairRegularPaused(REARM_GRACE);
            recoveredInProgress = recoverRegularInProgress();
            // Two independent sweeps: a failing AWAITING_APPROVAL query must not
            // silently skip the AWAITING_HUMAN_INPUT re-arm (I6), or vice versa.
            rearmedGroup = repairGroupPaused(REARM_GRACE) + repairGroupHumanPaused(REARM_GRACE);
        } finally {
            passRetryBudgetMillis.remove();
        }
        cancelledGroups = cancelInterruptedGroups(processStart);

        if (rearmedRegular > 0 || recoveredInProgress > 0 || rearmedGroup > 0 || cancelledGroups > 0) {
            LOGGER.warnf("HITL crash recovery: re-armed %d regular + %d group timeout schedule(s), "
                    + "recovered %d stuck IN_PROGRESS conversation(s), "
                    + "cancelled %d group discussion(s) interrupted by the restart.",
                    rearmedRegular, rearmedGroup, recoveredInProgress, cancelledGroups);
        } else {
            LOGGER.info("HITL crash recovery: nothing to repair.");
        }
    }

    /**
     * Optional retention sweep for abandoned pending approvals. Under the default
     * WAIT_INDEFINITELY policy a pause never expires, so forgotten approvals
     * accumulate without bound. Set {@code eddi.hitl.pending.max-age} (an ISO-8601
     * duration, e.g. {@code P30D}) to auto-cancel pauses older than the threshold.
     * OFF by default (property empty): no pause is ever cancelled by this sweep,
     * preserving the WAIT_INDEFINITELY contract for deployments that want it.
     * <p>
     * Cancellation goes through {@link IConversationService#cancelConversation}
     * (regular surface) and {@link IGroupConversationService#cancelDiscussion}
     * (group surface), so each reaped pause is audited (EU AI Act) and its timeout
     * schedule disarmed — never a raw state write. Both surfaces are swept against
     * the same cutoff; group discussions paused under WAIT_INDEFINITELY would
     * otherwise accumulate forever just like regular pauses.
     * <p>
     * The property is read once at startup. See {@code docs/hitl.md} for the
     * operator-facing description.
     */
    @Scheduled(every = "${eddi.hitl.pending.sweep-interval:6h}", delayed = "5m", identity = "hitl-pending-retention")
    void sweepExpiredPendingApprovals() {
        OrgJobs.run("job:HitlCrashRecoveryObserver.sweepExpiredPendingApprovals", () -> sweepExpiredPendingApprovalsBound());
    }

    private void sweepExpiredPendingApprovalsBound() {
        if (!enabled || pendingMaxAge.isEmpty()) {
            return; // retention disabled — the default
        }
        Duration maxAge = pendingMaxAge.get();
        if (maxAge.isZero() || maxAge.isNegative()) {
            return; // non-positive age is treated as OFF
        }
        Instant cutoff = Instant.now().minus(maxAge);
        int cancelled = 0;
        try {
            var summaries = conversationMemoryStore.findPendingApprovalSummaries(RETENTION_SCAN_LIMIT);
            for (var summary : summaries) {
                Instant pausedAt = summary.getPausedAt();
                if (pausedAt == null || pausedAt.isAfter(cutoff)) {
                    continue; // unknown age or still within retention
                }
                String conversationId = summary.getConversationId();
                try {
                    // The paused-only cancel, bound to the pause the scan saw: if it was
                    // resumed between the scan and here, the resumed turn must not be
                    // signalled to stop (the full cancel would), and a newer pause is not
                    // the expired one. G6: attribute the retention-driven cancellation
                    // with a system actor so the audit records decidedBy=system:retention
                    // (automated), not "unknown".
                    var outcome = conversationService.cancelPausedConversation(conversationId, "system:retention",
                            HitlDecision.pauseIdOf(pausedAt));
                    if (outcome == IConversationService.CancelOutcome.CANCELLED) {
                        cancelled++;
                    }
                } catch (Exception e) {
                    LOGGER.warnf("Failed to auto-cancel expired pending approval %s: %s", conversationId, e.getMessage());
                }
            }
        } catch (Exception e) {
            LOGGER.warnf("Error during HITL pending-approval retention sweep: %s", e.getMessage());
        }

        // Group pass: WAIT_INDEFINITELY group discussions paused AWAITING_APPROVAL
        // are never swept by the regular loop above and would accumulate forever.
        // Same cutoff, gated by the same max-age-configured condition (reached only
        // when retention is enabled and positive).
        int cancelledGroups = 0;
        try {
            var pausedGcs = groupConversationStore.findByState(
                    GroupConversationState.AWAITING_APPROVAL, null, RETENTION_SCAN_LIMIT);
            for (GroupConversation gc : pausedGcs) {
                Instant pausedAt = gc.getPausedAt();
                if (pausedAt == null || !pausedAt.isBefore(cutoff)) {
                    continue; // unknown age or still within retention
                }
                String groupConversationId = gc.getId();
                try {
                    // Paused-only and bound to the pause this scan found expired: an
                    // approval landing in between resumes the discussion, and a plain
                    // cancelDiscussion would then stop the running work (or end a
                    // later, fresh pause) instead of no-opping.
                    if (groupConversationService.cancelPausedDiscussion(groupConversationId, ControlSignal.CANCEL_GRACEFUL,
                            HitlDecision.pauseIdOf(pausedAt))) {
                        cancelledGroups++;
                    }
                } catch (Exception e) {
                    LOGGER.warnf("Failed to auto-cancel expired group pending approval %s: %s",
                            groupConversationId, e.getMessage());
                }
            }
        } catch (Exception e) {
            LOGGER.warnf("Error during HITL group pending-approval retention sweep: %s", e.getMessage());
        }

        if (cancelled > 0 || cancelledGroups > 0) {
            LOGGER.warnf("HITL pending-approval retention: auto-cancelled %d regular pause(s) + "
                    + "%d group discussion(s) older than %s", cancelled, cancelledGroups, maxAge);
        }
    }

    private int repairRegularPaused(Duration overdueGrace) {
        try {
            // Projected summaries — policy, timeout, pausedAt, and agentId come
            // from the bounded projection query; the (potentially multi-MB) full
            // documents are never loaded, and WAIT_INDEFINITELY pauses are skipped
            // without any further read.
            var summaries = conversationMemoryStore.findPendingApprovalSummaries(RECOVERY_SCAN_LIMIT);
            if (summaries.size() >= RECOVERY_SCAN_LIMIT) {
                LOGGER.warnf("HITL crash recovery: paused-conversation scan hit the %d bound — "
                        + "some pauses may not have been checked this pass", RECOVERY_SCAN_LIMIT);
            }
            int count = 0;
            for (var summary : summaries) {
                String conversationId = summary.getConversationId();
                try {
                    HitlTimeoutPolicy policy = parsePolicy(summary.getTimeoutPolicy());
                    if (policy == HitlTimeoutPolicy.WAIT_INDEFINITELY) {
                        continue; // legitimate indefinite pause — never touch
                    }
                    // Capture the SCANNED pause timestamp: the post-create re-check
                    // must keep the schedule only for THIS pause, not a different one
                    // created after an intervening resume+re-pause.
                    Instant scannedPausedAt = summary.getPausedAt();
                    if (rearmSchedule(HitlSchedules.regularTimeoutScheduleName(conversationId),
                            HitlSchedules.SURFACE_REGULAR, conversationId,
                            summary.getAgentId(), policy.name(), summary.getApprovalTimeout(),
                            scannedPausedAt, overdueGrace, false,
                            () -> regularStillPaused(conversationId, scannedPausedAt))) {
                        count++;
                    }
                } catch (Exception e) {
                    LOGGER.warnf("Failed to repair paused conversation %s: %s", conversationId, e.getMessage());
                }
            }
            return count;
        } catch (Exception e) {
            LOGGER.warnf("Error during regular pause repair: %s", e.getMessage());
            return 0;
        }
    }

    private int recoverRegularInProgress() {
        return recoverRegularInProgress(id -> true);
    }

    /**
     * Cluster mode: one pass of the leader's sweep — re-arm lost timeout schedules
     * and recover the stuck IN_PROGRESS conversations {@code eligible} accepts.
     * <p>
     * Runs every {@code eddi.cluster.hitl-recovery.interval}, so the re-arm must be
     * a no-op for a pause whose timeout is still armed: it only creates a schedule
     * that is missing (see {@link #rearmSchedule}). Replacing it on every pass
     * pushed any deadline within the grace window out again each time, and no
     * finite timeout ever fired in a cluster (C1).
     *
     * @return the number of conversations repaired or recovered
     */
    public int runClusterRecovery(Predicate<String> eligible) {
        if (!enabled) {
            return 0;
        }
        int repaired;
        int recovered;
        passRetryBudgetMillis.set(new long[]{retryBudgetPerPass.toMillis()});
        try {
            repaired = repairRegularPaused(CLUSTER_REARM_GRACE) + repairGroupPaused(CLUSTER_REARM_GRACE)
                    + repairGroupHumanPaused(CLUSTER_REARM_GRACE);
            recovered = recoverRegularInProgress(eligible);
        } finally {
            passRetryBudgetMillis.remove();
        }
        if (repaired > 0 || recovered > 0) {
            LOGGER.warnf("HITL cluster recovery: re-armed %d schedule(s), recovered %d stuck IN_PROGRESS conversation(s).", repaired,
                    recovered);
        }
        return repaired + recovered;
    }

    private int recoverRegularInProgress(Predicate<String> eligible) {
        if (!recoverInProgress) {
            return 0;
        }
        try {
            List<String> inProgressIds = conversationMemoryStore
                    .findConversationIdsByState(ConversationState.IN_PROGRESS);
            int count = 0;
            for (String conversationId : inProgressIds) {
                if (!eligible.test(conversationId)) {
                    continue;
                }
                // IN_PROGRESS is not proof of a crash: a turn of this process may hold it.
                // At startup the schedule poller fires overdue timeouts concurrently with
                // this pass, and a timeout's resume claims the pause and then waits for its
                // agent to deploy — restoring its pause here made its outcome lose the
                // compare-and-store, and the pause lost its timeout row with it.
                if (conversationService.mayHaveLiveTurn(conversationId)) {
                    LOGGER.infof("IN_PROGRESS conversation %s left alone: a turn of it is running", conversationId);
                    continue;
                }
                try {
                    var snapshot = conversationMemoryStore.loadConversationMemorySnapshot(conversationId);
                    if (snapshot == null)
                        continue;

                    if (snapshot.getHitlPausedAt() != null) {
                        // Intact bookmark: a resume was accepted (CAS flipped the
                        // state) but never completed — restore the pause.
                        if (conversationMemoryStore.compareAndSetState(conversationId,
                                ConversationState.IN_PROGRESS, ConversationState.AWAITING_HUMAN)) {
                            LOGGER.warnf("Restored crashed resume to AWAITING_HUMAN: %s (paused at %s)",
                                    conversationId, snapshot.getHitlPausedAt());
                            count++;
                            HitlTimeoutPolicy policy = snapshot.getHitlTimeoutPolicy() != null
                                    ? snapshot.getHitlTimeoutPolicy()
                                    : HitlTimeoutPolicy.WAIT_INDEFINITELY;
                            if (policy != HitlTimeoutPolicy.WAIT_INDEFINITELY) {
                                Instant scannedPausedAt = snapshot.getHitlPausedAt();
                                // This pause was just restored, so a row its earlier timeout
                                // fire left behind (the fire that started the lost resume) is
                                // not a timeout still to come: replaced without the backoff.
                                // A row that can still fire, or one a person disabled, stays.
                                rearmSchedule(HitlSchedules.regularTimeoutScheduleName(conversationId),
                                        HitlSchedules.SURFACE_REGULAR, conversationId,
                                        snapshot.getAgentId(), policy.name(), snapshot.getHitlApprovalTimeout(),
                                        scannedPausedAt, REARM_GRACE, true,
                                        () -> regularStillPaused(conversationId, scannedPausedAt));
                            }
                        }
                    } else {
                        // No bookmark: unknown interrupted execution — unlock say().
                        if (conversationMemoryStore.compareAndSetState(conversationId,
                                ConversationState.IN_PROGRESS, ConversationState.EXECUTION_INTERRUPTED)) {
                            LOGGER.warnf("Recovered stuck IN_PROGRESS conversation to EXECUTION_INTERRUPTED: %s",
                                    conversationId);
                            count++;
                            // Defensive: hitlPendingToolCalls and hitlPausedAt normally commit in the
                            // SAME document write (pauseConversation sets both), so a batch surviving
                            // without a bookmark should be impossible. But a crash landing exactly
                            // between the gate trip and the pause commit could theoretically leave an
                            // orphaned batch on a conversation that is now neither AWAITING_HUMAN nor
                            // IN_PROGRESS (it just moved to EXECUTION_INTERRUPTED above) — clear it so
                            // it can never poison a future resume's mode detection.
                            if (snapshot.getHitlPendingToolCalls() != null) {
                                LOGGER.warnf("Orphaned hitlPendingToolCalls batch found on non-paused "
                                        + "conversation %s (state now EXECUTION_INTERRUPTED, no hitlPausedAt "
                                        + "bookmark) — clearing stale tool-pause state", conversationId);
                                try {
                                    conversationMemoryStore.clearHitlBookmark(conversationId);
                                } catch (Exception e) {
                                    LOGGER.warnf("Failed to clear orphaned tool-pause state for %s: %s",
                                            conversationId, e.getMessage());
                                }
                            }
                        }
                    }
                } catch (Exception e) {
                    LOGGER.warnf("Failed to recover IN_PROGRESS conversation %s: %s", conversationId, e.getMessage());
                }
            }
            return count;
        } catch (Exception e) {
            LOGGER.warnf("Error during IN_PROGRESS recovery: %s", e.getMessage());
            return 0;
        }
    }

    /**
     * Cancels the group discussions a crash left running (see the class Javadoc for
     * why a write older than the process start marks a dead leg). Gated like the
     * regular IN_PROGRESS recovery, and the startup pass only:
     * {@link #runClusterRecovery} never calls it.
     * <p>
     * Through {@link IGroupConversationService#cancelDiscussion}, the path a manual
     * cancel of a stored discussion takes: a state CAS (a writer that moved the
     * discussion on since the scan wins), and the HITL timeout schedule removed. A
     * standing team's next cadence fire then sees CANCELLED and returns the pulled
     * backlog tasks to PENDING. Cancelled, not restored: unlike a regular turn, a
     * resumed group leg keeps no bookmark to restore — the approve CAS clears it.
     * Each state is scanned on its own, so a failing query skips only that state.
     */
    private int cancelInterruptedGroups(Instant processStart) {
        if (!recoverInProgress) {
            return 0;
        }
        int count = 0;
        for (GroupConversationState state : RUNNING_GROUP_STATES) {
            try {
                var running = groupConversationStore.findByState(state, null, RECOVERY_SCAN_LIMIT);
                for (GroupConversation gc : running) {
                    Instant lastModified = gc.getLastModified();
                    if (lastModified == null || !lastModified.isBefore(processStart)) {
                        continue; // unknown age, or a leg this process started
                    }
                    String groupConversationId = gc.getId();
                    try {
                        if (groupConversationService.cancelDiscussion(groupConversationId, ControlSignal.CANCEL_GRACEFUL)) {
                            LOGGER.warnf("Cancelled group discussion %s interrupted by a restart (%s, last written %s)",
                                    groupConversationId, state, lastModified);
                            count++;
                        }
                    } catch (Exception e) {
                        LOGGER.warnf("Failed to cancel interrupted group discussion %s: %s",
                                groupConversationId, e.getMessage());
                    }
                }
            } catch (Exception e) {
                LOGGER.warnf("Error during interrupted group discussion recovery (%s): %s", state, e.getMessage());
            }
        }
        return count;
    }

    private int repairGroupPaused(Duration overdueGrace) {
        try {
            List<GroupConversation> pausedGcs = groupConversationStore.findByState(GroupConversationState.AWAITING_APPROVAL);
            int count = 0;
            for (GroupConversation gc : pausedGcs) {
                try {
                    // Both HITL bookmarks now store the policy as a typed enum (nulled
                    // only while resumed), so mirror parsePolicy's null → WAIT_INDEFINITELY
                    // default inline. parsePolicy(String) survives only for the
                    // PendingApprovalSummary projection scan above, whose timeoutPolicy is
                    // still a String.
                    HitlTimeoutPolicy policy = gc.getHitlTimeoutPolicy() != null
                            ? gc.getHitlTimeoutPolicy()
                            : HitlTimeoutPolicy.WAIT_INDEFINITELY;
                    if (policy == HitlTimeoutPolicy.WAIT_INDEFINITELY) {
                        continue;
                    }
                    String groupConversationId = gc.getId();
                    Instant scannedPausedAt = gc.getPausedAt();
                    if (rearmSchedule(HitlSchedules.groupTimeoutScheduleName(groupConversationId),
                            HitlSchedules.SURFACE_GROUP, groupConversationId,
                            null, policy.name(), gc.getHitlApprovalTimeout(), scannedPausedAt, overdueGrace, false,
                            () -> groupStillPaused(groupConversationId, scannedPausedAt))) {
                        count++;
                    }
                } catch (Exception e) {
                    LOGGER.warnf("Failed to repair paused group conversation %s: %s", gc.getId(), e.getMessage());
                }
            }
            return count;
        } catch (Exception e) {
            LOGGER.warnf("Error during group pause repair: %s", e.getMessage());
            return 0;
        }
    }

    /**
     * I6: re-arms the turn timeout of discussions waiting on a HUMAN member. The
     * SKIP_TURN/ABORT policy is bookmarked on the pending record (it is not a
     * {@code HitlTimeoutPolicy}), the duration on the shared bookmark field, and
     * the schedule's surface routes the fire to the human-turn handler.
     */
    private int repairGroupHumanPaused(Duration overdueGrace) {
        try {
            List<GroupConversation> pausedGcs = groupConversationStore.findByState(GroupConversationState.AWAITING_HUMAN_INPUT);
            int count = 0;
            for (GroupConversation gc : pausedGcs) {
                try {
                    var pending = gc.getPendingHumanInput();
                    if (pending == null || gc.getHitlApprovalTimeout() == null || gc.getHitlApprovalTimeout().isBlank()) {
                        continue; // wait-indefinitely turn, or a half-written pause — nothing to arm
                    }
                    String groupConversationId = gc.getId();
                    Instant scannedPausedAt = gc.getPausedAt();
                    if (rearmSchedule(HitlSchedules.groupTimeoutScheduleName(groupConversationId),
                            HitlSchedules.SURFACE_GROUP_HUMAN, groupConversationId,
                            null, pending.onTimeout() != null ? pending.onTimeout() : "SKIP_TURN",
                            gc.getHitlApprovalTimeout(), scannedPausedAt, overdueGrace, false,
                            () -> groupStillHumanPaused(groupConversationId, scannedPausedAt))) {
                        count++;
                    }
                } catch (Exception e) {
                    LOGGER.warnf("Failed to repair human-paused group conversation %s: %s", gc.getId(), e.getMessage());
                }
            }
            return count;
        } catch (Exception e) {
            LOGGER.warnf("Error during group human-pause repair: %s", e.getMessage());
            return 0;
        }
    }

    /** {@code groupStillPaused}'s I6 twin — same pause-identity re-check. */
    private Boolean groupStillHumanPaused(String groupConversationId, Instant scannedPausedAt) {
        try {
            var current = groupConversationStore.read(groupConversationId);
            if (current == null || current.getState() != GroupConversationState.AWAITING_HUMAN_INPUT) {
                return false;
            }
            if (scannedPausedAt == null) {
                return true;
            }
            return scannedPausedAt.equals(current.getPausedAt());
        } catch (Exception e) {
            LOGGER.debugf("Human-pause re-check failed for %s: %s", groupConversationId, e.getMessage());
            return null; // cannot verify — the row is kept, nothing is deleted on this answer
        }
    }

    /** What the schedule store holds for the timeout of one pause. */
    enum TimeoutArming {
        /**
         * A row of this pause that can still fire exists — leave it exactly as it is.
         */
        ARMED,
        /** A row of this pause was switched off by a person — respect that. */
        DISABLED,
        /**
         * Nothing of this pause can fire, but its timeout already fired and completed
         * while the pause still waits — re-armed after {@link #SPENT_REARM_BACKOFF}.
         */
        SPENT,
        /**
         * Nothing of this pause can fire: no row, rows of earlier pauses only, rows
         * that can never fire again (dead-lettered, out of retries, disabled by an
         * undeploy), rows that are not HITL timeouts, or rows the store could not
         * decode — the schedule is (re-)created.
         */
        MISSING
    }

    /**
     * How long after a completed fire a pause that is still waiting gets its
     * timeout again. The fire handler completes only when the decision was applied
     * or has nothing left to apply to, and ends the pause itself when a decision
     * can never apply; this is the safety net for anything else (a row whose
     * metadata names no usable policy, say) — slow enough that a decision which
     * keeps failing is not retried in a loop.
     */
    static final Duration SPENT_REARM_BACKOFF = Duration.ofHours(1);

    /** Counter: a spent timeout re-armed for a pause that still waits. */
    static final String METRIC_REARMED_SPENT = "eddi_hitl_timeout_rearmed_spent";

    /** Field-injected; null in tests built with {@code new} (nothing counted). */
    @Inject
    MeterRegistry meterRegistry;

    /** Upper bound of rows read per schedule name — normally one or two. */
    private static final int ROWS_PER_NAME = 100;

    /**
     * The scheduler's {@code eddi.schedule.max-retries}: a FAILED row that has used
     * them is never due again. Field-injected; the default in tests built with
     * {@code new}.
     */
    @Inject
    @ConfigProperty(name = "eddi.schedule.max-retries", defaultValue = "5")
    int scheduleMaxRetries = 5;

    /**
     * The arming of the pause {@code pauseId} (paused at {@code pausedAt}), judged
     * over every row stored under the schedule name, so the answer does not depend
     * on which of several rows a store returns first.
     */
    TimeoutArming timeoutArming(List<ScheduleConfiguration> rows, String surface, String pauseId, Instant pausedAt) {
        boolean disabled = false;
        boolean spent = false;
        for (ScheduleConfiguration row : rows) {
            if (!HitlSchedules.isHitlTimeout(row.getMetadata())) {
                continue; // not a timeout row at all: it must not pass for this pause's timeout
            }
            if (!ofThisPause(row, surface, pauseId, pausedAt)) {
                continue; // a row of an earlier pause: never armed for this one
            }
            if (canFire(row)) {
                return TimeoutArming.ARMED;
            }
            if (completed(row)) {
                spent = true;
            } else if (!row.isEnabled() && row.getDisabledReason() == null) {
                disabled = true;
            }
        }
        if (disabled) {
            return TimeoutArming.DISABLED;
        }
        return spent ? TimeoutArming.SPENT : TimeoutArming.MISSING;
    }

    /**
     * Whether the poller can still fire the row: enabled — pending, claimed by a
     * fire in progress (on any node; a dead claimer's lease expires and the row is
     * claimed again) or FAILED with retries left — and not dead-lettered. A row an
     * undeploy switched off cannot fire (an older build disabled HITL timeouts with
     * their agent; current builds leave them armed, as the timeout of a pause must
     * apply whatever the deployment does), so it is replaced by an enabled one.
     */
    boolean canFire(ScheduleConfiguration row) {
        if (!row.isEnabled()) {
            return false;
        }
        var status = row.getFireStatus();
        if (status == ScheduleConfiguration.FireStatus.DEAD_LETTERED) {
            return false;
        }
        return status != ScheduleConfiguration.FireStatus.FAILED || row.getFailCount() < scheduleMaxRetries;
    }

    /** What {@code markCompleted} leaves behind for a one-shot that fired. */
    private static boolean completed(ScheduleConfiguration row) {
        return !row.isEnabled() && row.getNextFire() == null && row.getLastFired() != null && row.getDisabledReason() == null;
    }

    /**
     * A row is this pause's when it carries its pause id. A row from an older build
     * carries none: it counts as this pause's while it can fire (it decides
     * whatever pause is current), when it was created after this pause began (the
     * row of an earlier pause was created before that pause ended — so a row a
     * person disabled during this pause stays disabled), and once it fired, if it
     * fired after this pause began. A row of another surface is never this pause's:
     * a group approval and a HUMAN member turn share one schedule name, and the
     * fire handler routes by surface, so an approval row cannot apply a turn
     * timeout (nor the reverse) — a row with no surface routes as a regular one.
     */
    private boolean ofThisPause(ScheduleConfiguration row, String surface, String pauseId, Instant pausedAt) {
        Object rowSurface = row.getMetadata() != null ? row.getMetadata().get(HitlSchedules.METADATA_SURFACE_KEY) : null;
        if (!surface.equals(rowSurface != null ? rowSurface.toString() : HitlSchedules.SURFACE_REGULAR)) {
            return false;
        }
        Object value = row.getMetadata() != null ? row.getMetadata().get(HitlSchedules.METADATA_PAUSE_ID_KEY) : null;
        if (value != null) {
            return value.toString().equals(pauseId);
        }
        if (canFire(row)) {
            return true;
        }
        if (row.getCreatedAt() != null && !row.getCreatedAt().isBefore(pausedAt)) {
            return true;
        }
        return row.getLastFired() != null && !row.getLastFired().isBefore(pausedAt);
    }

    /** The latest fire among the completed timeout rows of THIS pause. */
    private Instant lastFire(List<ScheduleConfiguration> rows, String surface, String pauseId, Instant pausedAt) {
        return rows.stream()
                .filter(r -> HitlSchedules.isHitlTimeout(r.getMetadata()) && ofThisPause(r, surface, pauseId, pausedAt) && completed(r))
                .map(ScheduleConfiguration::getLastFired).filter(Objects::nonNull).max(Instant::compareTo).orElse(null);
    }

    /**
     * Makes sure the pause has a one-shot HITL timeout schedule, creating it only
     * when none that can fire exists (C1). An armed schedule — pending, being
     * fired, or waiting for a retry after a failed fire — is never deleted, moved
     * or re-created, so repeated sweeps cannot push a deadline out. A missing
     * schedule is created at the original due time (pausedAt + timeout), or
     * {@code overdueGrace} from now if that is later; the next sweep then finds it
     * armed. A row of this pause a person disabled is left alone; a spent one (its
     * timeout fired and completed while the pause still waits) is re-armed
     * {@link #SPENT_REARM_BACKOFF} after that fire. Only the timeout rows that were
     * read and judged are deleted, one by one by id — never every row under the
     * name, which could take a newer pause's timeout or a row that is not a timeout
     * at all.
     *
     * @param policyName
     *            a {@code HitlTimeoutPolicy} name, or for human-turn schedules (I6)
     *            an {@code OnHumanTimeout} name (SKIP_TURN/ABORT) — the fire
     *            handler branches on the surface before parsing
     * @param overdueGrace
     *            minimum delay before a re-created, already-overdue timeout fires
     * @param replace
     *            for a pause that was just restored after a lost resume: a spent
     *            row is replaced at once (no backoff — the fire that started the
     *            lost resume is not a timeout still to come); an armed or
     *            hand-disabled row of the pause is kept, and a read that keeps
     *            failing writes nothing, as on every other path
     * @param stillPaused
     *            whether the scanned pause is still the current one — checked
     *            before anything is deleted or created, and again after the create
     *            (a resume/cancel may land in between; the freshly created schedule
     *            is then withdrawn)
     * @return true if a schedule was created and kept
     */
    /**
     * Re-arms the timeout of a regular pause that another writer restored while a
     * resume of it ran — the resume had deleted the pause's timeout row and its
     * outcome was then discarded. Goes through {@link #rearmSchedule} with
     * {@code replace=true}, exactly like the restore of a crashed resume: an armed
     * or hand-disabled row of the pause is kept, a spent one is replaced, rows are
     * read again and the pause re-checked before and after the create.
     *
     * @return true if a schedule was created and kept
     */
    public boolean rearmRestoredRegularPause(String conversationId, String agentId, String policyName, String approvalTimeout,
                                             Instant pausedAt) {
        return rearmSchedule(HitlSchedules.regularTimeoutScheduleName(conversationId), HitlSchedules.SURFACE_REGULAR, conversationId,
                agentId, policyName, approvalTimeout, pausedAt, REARM_GRACE, true, () -> regularStillPaused(conversationId, pausedAt));
    }

    private boolean rearmSchedule(String scheduleName, String surface, String conversationId,
                                  String agentId, String policyName, String approvalTimeout,
                                  Instant pausedAt, Duration overdueGrace, boolean replace,
                                  Supplier<Boolean> stillPaused) {
        if (approvalTimeout == null || approvalTimeout.isBlank() || pausedAt == null) {
            LOGGER.warnf("Cannot re-arm HITL timeout for %s: missing approvalTimeout/pausedAt in bookmark",
                    conversationId);
            return false;
        }
        Duration timeout;
        try {
            timeout = Duration.parse(approvalTimeout);
        } catch (Exception e) {
            LOGGER.warnf("Cannot re-arm HITL timeout for %s: unparseable approvalTimeout '%s'",
                    conversationId, approvalTimeout);
            return false;
        }

        String pauseId = HitlDecision.pauseIdOf(pausedAt);
        Instant earliest = Instant.now().plus(overdueGrace);
        Instant fireAt = pausedAt.plus(timeout);
        if (fireAt.isBefore(earliest)) {
            fireAt = earliest;
        }

        boolean spentRearm = false;
        try {
            List<ScheduleConfiguration> rows;
            TimeoutArming arming;
            for (int cleanupRounds = 0;; cleanupRounds++) {
                try {
                    // The store skips a row it cannot decode (and logs it): such a row cannot
                    // be fired by the poller either, so it is no timeout of this pause.
                    rows = readTimeoutRows(scheduleName);
                    arming = timeoutArming(rows, surface, pauseId, pausedAt);
                } catch (Exception e) {
                    // A failed read says nothing about the rows — on the restore path too: an
                    // armed one must not be joined or replaced on a transient error, and one a
                    // person disabled (no automatic decision on this pause) must not get an
                    // enabled twin. For an approval gate the safe failure is the pause waiting
                    // for a human, so nothing is written.
                    readFailed(scheduleName, surface, conversationId, e);
                    return false;
                }
                if (arming == TimeoutArming.ARMED || arming == TimeoutArming.DISABLED) {
                    LOGGER.debugf("HITL timeout for %s (%s) left as it is: %s", conversationId, surface, arming);
                    return false;
                }

                // Re-check BEFORE writing anything: if the scanned pause ended since the scan,
                // a row read above may already be the timeout of a newer pause (a pause is
                // committed before its timeout row is created, so a newer pause's row can only
                // be among the rows read when that pause was already current at this check).
                Boolean paused = pauseCheck(stillPaused);
                if (Boolean.FALSE.equals(paused)) {
                    LOGGER.debugf("HITL timeout for %s (%s) not re-armed — no longer paused on the scanned pause", conversationId,
                            surface);
                    return false;
                }
                if (rows.size() < ROWS_PER_NAME) {
                    break;
                }

                // The read stopped at its bound: an armed or hand-disabled row of this pause
                // may be among the rows not seen, so nothing is created yet. Stale rows are
                // removed — only on a confirmed pause identity: an unreadable one may mean
                // the rows read belong to a newer pause — and the rest is read again, a
                // bounded number of times. A spent row of this pause stays: it is the only
                // record of when its timeout fired, and with it the re-arm backoff.
                if (cleanupRounds >= MAX_CLEANUP_ROUNDS || !Boolean.TRUE.equals(paused)) {
                    LOGGER.warnf("HITL timeout schedule(s) %s: %d or more rows, none armed for the pause in the part read — "
                            + "nothing armed for %s (%s); a cluster sweep reads again, a standalone node on its next start",
                            scheduleName, rows.size(), conversationId, surface);
                    return false;
                }
                int removed = deleteReadTimeoutRows(rows, row -> ofThisPause(row, surface, pauseId, pausedAt) && completed(row));
                if (removed == 0) {
                    LOGGER.warnf("HITL timeout schedule(s) %s: %d or more rows and none could be removed — nothing armed for %s",
                            scheduleName, rows.size(), conversationId);
                    return false;
                }
            }
            if (!replace && arming == TimeoutArming.SPENT) {
                Instant lastFired = lastFire(rows, surface, pauseId, pausedAt);
                Instant retryAt = (lastFired != null ? lastFired : Instant.now()).plus(SPENT_REARM_BACKOFF);
                if (retryAt.isAfter(fireAt)) {
                    fireAt = retryAt;
                }
                LOGGER.warnf("HITL timeout for %s (%s) fired at %s but the pause is still waiting — re-arming it for %s",
                        conversationId, surface, lastFired, fireAt);
                spentRearm = true;
            }

            var schedule = new ScheduleConfiguration();
            schedule.setName(scheduleName);
            schedule.setAgentId(agentId);
            schedule.setOneTimeAt(fireAt.toString());
            schedule.setEnabled(true);
            schedule.setNextFire(fireAt);
            schedule.setCreatedAt(Instant.now());
            schedule.setMetadata(HitlSchedules.timeoutMetadata(policyName, surface, conversationId, pauseId));
            String createdId = scheduleStore.createSchedule(schedule);

            // Re-check AFTER creating: a resume/cancel landing between the check above
            // and the create would otherwise leave an armed timeout on a conversation that
            // is no longer paused on this pause. An unreadable state keeps the row.
            Boolean pausedAfter = pauseCheck(stillPaused);
            if (Boolean.FALSE.equals(pausedAfter)) {
                withdraw(createdId, scheduleName, conversationId);
                return false;
            }

            // The replacement is durable: only now are the rows read and judged removed —
            // before that, a spent row (and the backoff it carries) must survive a create
            // that fails. Only on a confirmed pause identity: were the rows read a newer
            // pause's, deleting them could not be undone (the stale ones left behind are
            // bound to a pause that ended, so their fire is refused). A failure here is not
            // a failure to arm.
            if (Boolean.TRUE.equals(pausedAfter)) {
                try {
                    deleteReadTimeoutRows(rows, row -> false);
                } catch (Exception e) {
                    LOGGER.warnf("Could not remove the stale HITL timeout row(s) %s for %s: %s", scheduleName, conversationId,
                            e.getMessage());
                }
            }

            LOGGER.infof("Re-armed HITL timeout for %s (%s) at %s (policy: %s)",
                    conversationId, surface, fireAt, policyName);
            if (spentRearm && meterRegistry != null) {
                // A pause re-armed this way every hour, forever, shows up here.
                meterRegistry.counter(METRIC_REARMED_SPENT, "surface", surface).increment();
            }
            return true;
        } catch (Exception e) {
            LOGGER.warnf("Failed to re-arm HITL timeout for %s: %s", conversationId, e.getMessage());
            return false;
        }
    }

    /**
     * Pauses between the attempts to read a pause's timeout rows: a failed read
     * writes nothing, and a single node has no later sweep to try again (its
     * recovery runs only at startup), so a short blip is ridden out here. Bounded —
     * the pass runs on a background thread, but one pause must not hold it for
     * long. Package-private so tests can run without waiting.
     */
    List<Duration> readRetryDelays = List.of(Duration.ofSeconds(1), Duration.ofSeconds(4));

    /**
     * The most time one recovery pass spends waiting between read attempts, all
     * pauses together: with the store down, every pause would otherwise wait its
     * own {@link #readRetryDelays} and a thousand pauses would hold the group and
     * stuck-conversation recovery behind them for over an hour. Once it is spent, a
     * failed read is not retried — the pause stays unarmed this pass, as after any
     * failed read. Package-private so tests can set it.
     */
    Duration retryBudgetPerPass = Duration.ofSeconds(30);

    /**
     * What is left of {@link #retryBudgetPerPass} on the thread running a pass
     * (millis, one cell); absent outside a pass, where each read keeps its own
     * delays.
     */
    private final ThreadLocal<long[]> passRetryBudgetMillis = new ThreadLocal<>();

    /**
     * Reads the rows under {@code scheduleName}, retried per
     * {@link #readRetryDelays}.
     */
    private List<ScheduleConfiguration> readTimeoutRows(String scheduleName) throws ResourceStoreException {
        ResourceStoreException last = null;
        for (int attempt = 0; attempt <= readRetryDelays.size(); attempt++) {
            if (attempt > 0) {
                long wait = readRetryDelays.get(attempt - 1).toMillis();
                long[] budget = passRetryBudgetMillis.get();
                if (budget != null) {
                    if (budget[0] < wait) {
                        break; // the pass has waited enough: no more retries this pass
                    }
                    budget[0] -= wait;
                }
                try {
                    Thread.sleep(wait);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            try {
                return scheduleStore.readSchedulesByName(scheduleName, ROWS_PER_NAME);
            } catch (ResourceStoreException e) {
                last = e;
            } catch (RuntimeException e) {
                last = new ResourceStoreException("Failed to read schedules by name", e);
            }
        }
        throw last != null ? last : new ResourceStoreException("Interrupted while reading schedules by name");
    }

    /**
     * Every read of a pause's timeout rows failed: nothing more was written, and
     * the rows already stored stay as they are — an armed timeout of the pause
     * still fires; without one the pause waits for a human. In a cluster the next
     * sweep reads again (WARN); without one — a single node, whose recovery runs
     * only at startup — the pause keeps waiting until the next start or a person's
     * decision (ERROR). Counted as an arm failure either way.
     */
    private void readFailed(String scheduleName, String surface, String conversationId, Exception e) {
        boolean sweepFollows = clusterConfig != null && clusterConfig.isNats();
        if (sweepFollows) {
            LOGGER.warnf("HITL timeout schedule(s) %s could not be read (%s) — nothing written; the next recovery sweep "
                    + "reads again", scheduleName, e.getMessage());
        } else {
            LOGGER.errorf("HITL timeout schedule(s) %s could not be read after %d attempt(s) (%s) — nothing written: an armed timeout "
                    + "of %s still fires; without one the pause waits for a person's decision until the next start", scheduleName,
                    readRetryDelays.size() + 1, e.getMessage(), conversationId);
        }
        if (meterRegistry != null) {
            meterRegistry.counter(METRIC_ARM_FAILURES, "surface", surface).increment();
        }
    }

    /**
     * The arm-failure counter {@code ConversationHitlService} and
     * {@code GroupHitlCoordinator} count at pause time — here: recovery could not
     * read a pause's timeout rows, so it could not re-arm it.
     */
    static final String METRIC_ARM_FAILURES = "eddi_hitl_timeout_arm_failures";

    /**
     * Deletes, by id, the HITL timeout rows among {@code rows} — the rows a sweep
     * read and judged unable to fire for its pause — except those {@code keep}
     * selects. Each row is read again first, and left alone if its lifecycle moved
     * since it was judged (an operator requeued a dead-lettered timeout, say): that
     * row may fire for the pause now, and its fire history is not ours to remove.
     * The window between that read and the delete cannot be closed without a
     * compare-and-delete in the store; a row requeued inside it is still bound to
     * its own pause, so its fire is refused if that pause is gone.
     *
     * @return how many were deleted
     */
    private int deleteReadTimeoutRows(List<ScheduleConfiguration> rows, Predicate<ScheduleConfiguration> keep)
            throws ResourceStoreException {
        int deleted = 0;
        for (ScheduleConfiguration row : rows) {
            if (row.getId() == null || !HitlSchedules.isHitlTimeout(row.getMetadata()) || keep.test(row)) {
                continue;
            }
            ScheduleConfiguration current;
            try {
                current = scheduleStore.readSchedule(row.getId());
            } catch (ResourceNotFoundException gone) {
                continue; // already removed
            }
            if (!sameLifecycle(row, current)) {
                LOGGER.infof("HITL timeout row %s changed since it was judged — left in place", row.getId());
                continue;
            }
            scheduleStore.deleteSchedule(row.getId());
            deleted++;
        }
        return deleted;
    }

    /** Whether the stored row still has the lifecycle state it was judged in. */
    private static boolean sameLifecycle(ScheduleConfiguration judged, ScheduleConfiguration current) {
        return current != null && judged.isEnabled() == current.isEnabled() && judged.getFireStatus() == current.getFireStatus()
                && judged.getFailCount() == current.getFailCount() && Objects.equals(judged.getNextFire(), current.getNextFire())
                && Objects.equals(judged.getLastFired(), current.getLastFired())
                && Objects.equals(judged.getDisabledReason(), current.getDisabledReason());
    }

    /**
     * The answer of a pause-identity check: {@code TRUE} when the scanned pause is
     * still the current one, {@code FALSE} when it is not, {@code null} when it
     * could not be read. A missing check counts as {@code TRUE}.
     */
    private static Boolean pauseCheck(Supplier<Boolean> stillPaused) {
        return stillPaused == null ? Boolean.TRUE : stillPaused.get();
    }

    /** How often a full page of stale rows is removed and the rest read again. */
    private static final int MAX_CLEANUP_ROUNDS = 5;

    /**
     * Withdraws the row a sweep created for a pause that ended meanwhile — only
     * that row: a newer pause may already have its own timeout under the same name.
     * A row that cannot be withdrawn stays armed but is harmless: it is bound to
     * the ended pause, so its fire is refused (pause mismatch, or nothing paused to
     * decide) and completes.
     */
    private void withdraw(String createdId, String scheduleName, String conversationId) {
        if (createdId == null) {
            LOGGER.warnf("Could not withdraw the re-armed HITL timeout %s for %s (the store returned no id) — "
                    + "its fire will be refused, it names a pause that is no longer current", scheduleName, conversationId);
            return;
        }
        try {
            scheduleStore.deleteSchedule(createdId);
            LOGGER.infof("Withdrew re-armed HITL timeout for %s — no longer paused", conversationId);
        } catch (Exception e) {
            LOGGER.warnf("Could not withdraw the re-armed HITL timeout %s (%s) for %s: %s — "
                    + "its fire will be refused, it names a pause that is no longer current", scheduleName, createdId, conversationId,
                    e.getMessage());
        }
    }

    /**
     * Post-create bookmark re-check for a regular pause. The re-armed schedule is
     * kept only if the conversation is STILL AWAITING_HUMAN <em>and</em> its
     * current pause is the very one the sweep scanned — a resume+re-pause between
     * the scan and now produces a NEW pausedAt, and the schedule computed from the
     * OLD pausedAt/policy must NOT survive onto that new approval. A transient read
     * error keeps the schedule (the timeout handler is CAS-guarded anyway).
     */
    private Boolean regularStillPaused(String conversationId, Instant scannedPausedAt) {
        try {
            var current = conversationMemoryStore.loadConversationMemorySnapshot(conversationId);
            if (current == null || current.getConversationState() != ConversationState.AWAITING_HUMAN) {
                return false;
            }
            if (scannedPausedAt == null) {
                return true; // scan had no bookmark timestamp — fall back to state-only
            }
            return scannedPausedAt.equals(current.getHitlPausedAt());
        } catch (Exception e) {
            return null; // cannot verify — nothing irreversible on this answer
        }
    }

    /**
     * Post-create bookmark re-check for a group pause — see
     * {@link #regularStillPaused}. Kept only if the discussion is STILL
     * AWAITING_APPROVAL and its current pausedAt equals the scanned one.
     */
    private Boolean groupStillPaused(String groupConversationId, Instant scannedPausedAt) {
        try {
            GroupConversation current = groupConversationStore.read(groupConversationId);
            if (current == null || current.getState() != GroupConversationState.AWAITING_APPROVAL) {
                return false;
            }
            if (scannedPausedAt == null) {
                return true; // scan had no pausedAt — fall back to state-only
            }
            return scannedPausedAt.equals(current.getPausedAt());
        } catch (Exception e) {
            return null; // cannot verify — nothing irreversible on this answer
        }
    }

    /**
     * Unknown/absent policy strings are treated as WAIT_INDEFINITELY (never
     * destructive).
     */
    private static HitlTimeoutPolicy parsePolicy(String policy) {
        if (policy == null || policy.isBlank()) {
            return HitlTimeoutPolicy.WAIT_INDEFINITELY;
        }
        try {
            return HitlTimeoutPolicy.valueOf(policy);
        } catch (IllegalArgumentException e) {
            return HitlTimeoutPolicy.WAIT_INDEFINITELY;
        }
    }
}
