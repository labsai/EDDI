/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime.internal;

import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.documents.library.DocumentLibrarySchedules;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointSchedules;
import ai.labs.eddi.engine.continuation.ConversationContinuations;
import ai.labs.eddi.engine.health.HealthSchedules;
import ai.labs.eddi.engine.hitl.HitlSchedules;
import ai.labs.eddi.engine.org.OrgJobs;
import ai.labs.eddi.engine.org.OrgPropagation;
import ai.labs.eddi.engine.runtime.internal.readiness.IAgentsReadiness;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration.FireStatus;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration.TriggerType;
import ai.labs.eddi.engine.schedule.model.ScheduleFireLog;
import ai.labs.eddi.engine.schedule.model.ScheduleTiming;
import ai.labs.eddi.engine.security.EmailApprovalGate;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.integrations.watch.WatchPollSchedules;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.quarkus.scheduler.Scheduled;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.net.InetAddress;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Map;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Polls the schedule store for due schedules and fires them.
 * <p>
 * Uses atomic CAS claiming so exactly one instance owns a schedule per fire.
 * Delivery is <strong>at-least-once</strong>, not exactly-once: a claim's lease
 * can expire and be stolen by another instance (see
 * {@link IScheduleStore#tryClaim}) while the original, possibly-wedged fire may
 * still commit, so a fire can run more than once. Fire targets are therefore
 * expected to be idempotent — HITL timeout fires carry the id of the pause they
 * were armed for and resolve via a state CAS (resume/cancel), so a duplicate
 * finds nothing left to decide. Implements exponential backoff on failure with
 * dead-lettering after max retries — except for HITL approval timeouts, which
 * are re-armed at {@code eddi.schedule.hitl-timeout-retry-interval} and never
 * dead-lettered (see {@link #onFireFailed}).
 * <p>
 * <b>Lease versus fire timeout.</b> A running fire is bounded by
 * {@code eddi.schedule.fire-timeout} (plus a short grace for its bookkeeping);
 * the claim's lease must outlast that, or another poll — this instance's next
 * one included — reclaims a schedule whose fire is still running and starts a
 * second copy. {@link #init} enforces {@code lease-timeout > fire-timeout +
 * grace} and raises the effective lease, with a warning, when the configuration
 * says otherwise. The store measures a lease's age on the database's clock (see
 * {@link IScheduleStore#tryClaim}), so that bound holds however far the
 * instances' own clocks disagree.
 * <p>
 * Supports two trigger types:
 * <ul>
 * <li>{@code CRON} — wall-clock aligned via cron expression</li>
 * <li>{@code HEARTBEAT} — interval-based and drift-proof: nextFire is the fire
 * time that was DUE plus the interval, not the moment the fire finished, so the
 * duration of a turn does not push the cadence out</li>
 * </ul>
 *
 * @author ginccc
 * @since 6.0.0
 */
@ApplicationScoped
public class SchedulePollerService {

    private static final Logger LOGGER = Logger.getLogger(SchedulePollerService.class);

    // Fix #10: Constructor injection for testability
    private final IScheduleStore scheduleStore;
    private final ScheduleFireExecutor fireExecutor;
    private final MeterRegistry meterRegistry;

    private final boolean schedulingEnabled;
    private final Duration leaseTimeout;
    private final int maxRetries;
    private final int backoffBaseSeconds;
    private final int backoffMultiplier;
    private final Optional<String> configuredInstanceId;
    private final String defaultTimeZone;
    private final Duration fireLogRetention;

    /**
     * How long one fire may run before the batch stops waiting for it and cancels
     * it. The same property {@link ScheduleFireExecutor} bounds a conversation turn
     * with, so the two cannot disagree.
     */
    @ConfigProperty(name = "eddi.schedule.fire-timeout", defaultValue = "5m")
    Duration fireTimeout = Duration.ofMinutes(5);

    /**
     * Time a fire is given past {@link #fireTimeout} to record its own outcome
     * (fire log, state write) before the batch cancels it.
     */
    Duration batchGrace = Duration.ofSeconds(30);

    /**
     * When a HITL approval timeout's decision could not be applied yet (store blip,
     * node draining, a decision in flight), how long until it is tried again.
     */
    @ConfigProperty(name = "eddi.schedule.hitl-timeout-retry-interval", defaultValue = "2m")
    Duration hitlTimeoutRetryInterval = Duration.ofMinutes(2);

    /**
     * Most fires this instance runs at once. The poll claims only as many due
     * schedules as there are free slots, so a burst never starts more work than
     * this, and the rest stay due for the next cycle (or another instance).
     */
    @ConfigProperty(name = "eddi.schedule.max-concurrent-fires", defaultValue = "100")
    int maxConcurrentFires = 100;

    /**
     * On shutdown: how long in-flight fires are given to finish before they are
     * interrupted, and then how long the interrupted ones are given to record their
     * outcome.
     */
    Duration shutdownDrain = Duration.ofSeconds(5);

    /** Margin the effective lease keeps above {@code fireTimeout + batchGrace}. */
    static final Duration LEASE_MARGIN = Duration.ofMinutes(1);

    /**
     * The lease actually used: the configured one, raised in {@link #init} when it
     * would expire while a fire can still legitimately be running.
     */
    private Duration effectiveLeaseTimeout;

    /**
     * Field-injected, so plain unit tests build the poller without it (never
     * shutting down).
     */
    @Inject
    GracefulShutdownService gracefulShutdownService;

    /** Field-injected like the above; absent means nothing to wait for. */
    @Inject
    IAgentsReadiness agentsReadiness;

    /**
     * The longest the poller waits for the startup deployment before it fires
     * anyway, so that a deployment that never finishes (a hanging agent, a
     * migration that failed) cannot stop every schedule.
     */
    Duration startupDeploymentWait = Duration.ofMinutes(10);
    private Instant startupDeploymentDeadline = Instant.MIN;
    private volatile boolean startupDeploymentSettled;

    private String instanceId;
    private Counter pollCounter;
    private Counter fireCounter;
    private Counter fireFailedCounter;
    private Counter fireSkippedCounter;
    private Counter claimConflictCounter;
    private Counter deadLetterCounter;
    private Counter fireLogsPrunedCounter;
    private Timer fireDurationTimer;
    private Counter fireTimedOutCounter;

    // Fire execution, decoupled from the claim cycle. Created in init().
    private Semaphore fireSlots;
    private ExecutorService fireWorkers;
    private ScheduledExecutorService fireWatchdog;
    private final Set<InFlightFire> inFlight = ConcurrentHashMap.newKeySet();
    private volatile boolean stopping;

    @Inject
    public SchedulePollerService(IScheduleStore scheduleStore, ScheduleFireExecutor fireExecutor, MeterRegistry meterRegistry,
            @ConfigProperty(name = "eddi.schedule.enabled", defaultValue = "true") boolean schedulingEnabled,
            @ConfigProperty(name = "eddi.schedule.lease-timeout", defaultValue = "10m") Duration leaseTimeout,
            @ConfigProperty(name = "eddi.schedule.max-retries", defaultValue = "5") int maxRetries,
            @ConfigProperty(name = "eddi.schedule.backoff-base-seconds", defaultValue = "15") int backoffBaseSeconds,
            @ConfigProperty(name = "eddi.schedule.backoff-multiplier", defaultValue = "4") int backoffMultiplier,
            @ConfigProperty(name = "eddi.schedule.instance-id") Optional<String> configuredInstanceId,
            @ConfigProperty(name = "eddi.schedule.default-timezone", defaultValue = "UTC") String defaultTimeZone,
            @ConfigProperty(name = "eddi.schedule.fire-log-retention", defaultValue = "90d") Duration fireLogRetention) {
        this.scheduleStore = scheduleStore;
        this.fireExecutor = fireExecutor;
        this.meterRegistry = meterRegistry;
        this.schedulingEnabled = schedulingEnabled;
        this.leaseTimeout = leaseTimeout;
        this.maxRetries = maxRetries;
        this.backoffBaseSeconds = backoffBaseSeconds;
        this.backoffMultiplier = backoffMultiplier;
        this.configuredInstanceId = configuredInstanceId;
        this.defaultTimeZone = defaultTimeZone;
        this.fireLogRetention = fireLogRetention;
        this.effectiveLeaseTimeout = leaseTimeout;
    }

    @PostConstruct
    void init() {
        // Resolve instance ID
        if (configuredInstanceId.isPresent() && !configuredInstanceId.get().isBlank()) {
            instanceId = configuredInstanceId.get();
        } else {
            try {
                instanceId = InetAddress.getLocalHost().getHostName();
            } catch (Exception e) {
                instanceId = "instance-" + ProcessHandle.current().pid();
            }
        }

        // Metrics
        pollCounter = meterRegistry.counter("eddi.schedule.poll.count");
        fireCounter = meterRegistry.counter("eddi.schedule.fire.count");
        fireFailedCounter = meterRegistry.counter("eddi.schedule.fire.failed");
        fireSkippedCounter = meterRegistry.counter("eddi.schedule.fire.skipped");
        claimConflictCounter = meterRegistry.counter("eddi.schedule.claim.conflict");
        deadLetterCounter = meterRegistry.counter("eddi.schedule.fire.deadlettered");
        fireLogsPrunedCounter = meterRegistry.counter("eddi.schedule.firelog.pruned");
        fireDurationTimer = meterRegistry.timer("eddi.schedule.fire.duration");
        fireTimedOutCounter = meterRegistry.counter("eddi.schedule.fire.timedout");

        effectiveLeaseTimeout = effectiveLease(leaseTimeout, batchDeadline());
        if (!effectiveLeaseTimeout.equals(leaseTimeout)) {
            LOGGER.warnf("eddi.schedule.lease-timeout (%s) does not outlast eddi.schedule.fire-timeout (%s) plus %s of grace — "
                    + "a schedule would be reclaimable while its fire is still running, and fire twice. "
                    + "Using a lease of %s instead; set eddi.schedule.lease-timeout above the fire timeout to silence this.",
                    leaseTimeout, fireTimeout, batchGrace, effectiveLeaseTimeout);
        }

        startupDeploymentDeadline = Instant.now().plus(startupDeploymentWait);
        fireSlots = new Semaphore(Math.max(1, maxConcurrentFires));
        fireWorkers = Executors.newVirtualThreadPerTaskExecutor();
        ScheduledThreadPoolExecutor watchdog = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = new Thread(runnable, "schedule-fire-watchdog");
            thread.setDaemon(true);
            return thread;
        });
        watchdog.setRemoveOnCancelPolicy(true);
        fireWatchdog = watchdog;

        if (schedulingEnabled) {
            LOGGER.infof("Schedule poller initialized (instance=%s, leaseTimeout=%s, fireTimeout=%s, maxRetries=%d, maxConcurrentFires=%d)",
                    instanceId, effectiveLeaseTimeout, fireTimeout, maxRetries, Math.max(1, maxConcurrentFires));
        } else {
            LOGGER.info("Schedule poller DISABLED (eddi.schedule.enabled=false)");
        }
    }

    /** How long a batch waits for its fires: the fire timeout plus the grace. */
    Duration batchDeadline() {
        Duration timeout = fireTimeout != null ? fireTimeout : Duration.ofMinutes(5);
        Duration grace = batchGrace != null ? batchGrace : Duration.ZERO;
        return timeout.plus(grace);
    }

    /**
     * The lease to use: the configured one if it outlasts {@code batchDeadline},
     * otherwise {@code batchDeadline + LEASE_MARGIN}.
     */
    static Duration effectiveLease(Duration configuredLease, Duration batchDeadline) {
        if (configuredLease != null && configuredLease.compareTo(batchDeadline) > 0) {
            return configuredLease;
        }
        return batchDeadline.plus(LEASE_MARGIN);
    }

    /** The lease in force — exposed for tests and the status endpoint. */
    public Duration getEffectiveLeaseTimeout() {
        return effectiveLeaseTimeout;
    }

    /**
     * Main poll loop — runs at the configured interval. Finds due schedules, claims
     * them atomically, hands each claimed schedule to the fire executor and
     * returns.
     * <p>
     * This is the short <em>claim cycle</em> and nothing else: it never waits for a
     * fire, so {@code SKIP} only skips a claim cycle that overlaps another claim
     * cycle. It used to wait up to the fire timeout for its batch, so one fire that
     * ran for minutes suppressed every poll on the instance, and a schedule that
     * fell due meanwhile (a HITL approval deadline included) waited for the long
     * fire instead of being claimed near its due time. Fires now run on their own
     * executor (see {@link #dispatch}), at most
     * {@code eddi.schedule.max-concurrent-fires} at once, and a poll claims no more
     * schedules than there are free slots.
     */
    @Scheduled(every = "${eddi.schedule.poll-interval:15s}", identity = "schedule-poller",
               concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void pollDueSchedules() {
        OrgJobs.run("job:SchedulePollerService.pollDueSchedules", () -> pollDueSchedulesBound());
    }

    private void pollDueSchedulesBound() {
        // Readiness DOWN is the shutdown signal. This bean's own stop comes only after
        // the drain, and what the poller claimed in between was refused its turn.
        if (!schedulingEnabled || stopping || shutdownSignalled()) {
            return;
        }

        // Before any claim: a fire for an agent that is not deployed yet fails and
        // uses up a retry. Unclaimed, the schedule stays due for this node or another.
        if (awaitingStartupDeployment()) {
            return;
        }

        pollCounter.increment();

        try {
            Instant now = Instant.now();

            List<ScheduleConfiguration> dueSchedules = scheduleStore.findDueSchedules(now, effectiveLeaseTimeout, maxRetries);

            if (!dueSchedules.isEmpty()) {
                LOGGER.debugf("[SCHEDULE] Found %d due schedules", dueSchedules.size());
            }

            // Claim BEFORE dispatch: the cluster-wide CAS claim must run on the poll
            // thread so exactly one instance owns each schedule. A fire slot is taken
            // first, so nothing is claimed that this instance has no room to run (its
            // lease would tick away unfired); the rest stay due for the next cycle or
            // another instance. Claimed schedules fire concurrently on virtual threads
            // with per-fire error isolation, so a burst of one-shot HITL timeouts does
            // not serialize behind one thread.
            for (ScheduleConfiguration schedule : dueSchedules) {
                // Shutdown can begin while this loop runs: a claim made after it is rejected at
                // dispatch and then sits CLAIMED until its lease expires, so no replica can run
                // it.
                if (stopping || shutdownSignalled()) {
                    break;
                }
                if (!fireSlots.tryAcquire()) {
                    LOGGER.debugf("[SCHEDULE] All %d fire slots busy — leaving the remaining due schedules for the next cycle",
                            Math.max(1, maxConcurrentFires));
                    break;
                }
                boolean handedOver = false;
                try {
                    if (claimSchedule(schedule, now)) {
                        // The status the row had before this claim overwrote it (the claim
                        // returns it, see tryClaimFor): a due row still CLAIMED is one whose
                        // lease expired with no outcome recorded.
                        boolean staleClaim = schedule.getFireStatus() == FireStatus.CLAIMED;
                        if (staleClaim) {
                            onUnreportedFire(schedule);
                        } else {
                            handedOver = dispatch(schedule);
                        }
                    }
                } finally {
                    if (!handedOver) {
                        fireSlots.release();
                    }
                }
            }
        } catch (Exception e) {
            LOGGER.errorf(e, "[SCHEDULE] Poll cycle failed");
        }
    }

    private boolean awaitingStartupDeployment() {
        if (startupDeploymentSettled || agentsReadiness == null) {
            return false;
        }
        if (!agentsReadiness.isAgentsReady()) {
            if (Instant.now().isBefore(startupDeploymentDeadline)) {
                return true;
            }
            LOGGER.warnf("[SCHEDULE] The startup agent deployment has not finished after %s — firing due schedules anyway",
                    startupDeploymentWait);
        }
        startupDeploymentSettled = true;
        return false;
    }

    private boolean shutdownSignalled() {
        return gracefulShutdownService != null && gracefulShutdownService.isReadinessDown();
    }

    /** Whether this node is now refusing turns or interrupting its fires. */
    private boolean refusingFires() {
        return stopping || gracefulShutdownService != null && gracefulShutdownService.isShuttingDown();
    }

    /**
     * A claim whose lease ran out without an outcome: the fire that held it never
     * reported — its node died (an out-of-memory kill, say) or it wedged in a call
     * that ignored the interrupt. Re-claiming used to re-fire it at once with
     * {@code failCount} untouched, so a fire that kills its node killed the next
     * one too, forever, and never dead-lettered. It counts as the failed attempt it
     * was instead: retried with backoff, dead-lettered after {@code max-retries}.
     */
    private void onUnreportedFire(ScheduleConfiguration schedule) {
        // No fireFailedCounter.increment() here: onFireFailed counts the attempt (or
        // the dead letter), exactly as for a fire that reported its failure.
        LOGGER.warnf("[SCHEDULE] Schedule '%s' (id=%s) was still claimed when its lease expired: the previous fire never reported "
                + "an outcome (its node stopped, or the fire wedged). Counting it as a failed attempt.", schedule.getName(),
                schedule.getId());
        onFireFailed(schedule);
    }

    /**
     * Retention sweep for the fire log.
     * <p>
     * Nothing pruned {@code eddi_schedule_fire_logs}: a 60-second heartbeat writes
     * ~525,600 rows a year on its own, every HITL pause adds a one-shot schedule
     * whose log outlives it, and {@code readFailedFireLogs} scans the lot. This is
     * the configurable cap AGENTS.md §4.7 asks for — set
     * {@code eddi.schedule.fire-log-retention} to {@code 0} (or a negative
     * duration) to keep everything.
     * <p>
     * Deliberately a second method on the existing poller rather than a new
     * scheduler, and deliberately NOT guarded by a cluster claim: a DELETE by
     * timestamp is idempotent, so several instances running it concurrently is
     * merely redundant, never wrong.
     */
    @Scheduled(every = "${eddi.schedule.fire-log-prune-interval:1h}", identity = "schedule-fire-log-prune",
               concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void pruneFireLogs() {
        OrgJobs.run("job:SchedulePollerService.pruneFireLogs", () -> pruneFireLogsBound());
    }

    private void pruneFireLogsBound() {
        if (!schedulingEnabled || fireLogRetention == null || fireLogRetention.isZero() || fireLogRetention.isNegative()) {
            return;
        }
        try {
            int deleted = scheduleStore.deleteFireLogsOlderThan(Instant.now().minus(fireLogRetention));
            if (deleted > 0) {
                fireLogsPrunedCounter.increment(deleted);
                LOGGER.infof("[SCHEDULE] Pruned %d fire log(s) older than %s", deleted, fireLogRetention);
            }
        } catch (Exception e) {
            LOGGER.errorf(e, "[SCHEDULE] Fire log retention sweep failed");
        }
    }

    /**
     * The poller's claim: returns true only if the CAS claim succeeded, and never
     * throws — one unclaimable schedule must not abort the rest of the batch.
     * <p>
     * The conflict metric and the "another instance got it" reading belong HERE and
     * not in {@link #tryClaimFor}, because they are only true of the poll path. A
     * manual fire is refused for states the poller never even fetches
     * (dead-lettered, or FAILED still inside its backoff), and counting those as
     * cluster contention made {@code eddi.schedule.claim.conflict} — documented as
     * "instances racing for the same schedule" — react to an operator pressing a
     * button.
     */
    private boolean claimSchedule(ScheduleConfiguration schedule, Instant now) {
        try {
            boolean claimed = tryClaimFor(schedule, now, true);
            if (!claimed) {
                claimConflictCounter.increment();
                LOGGER.debugf("[SCHEDULE] Claim conflict for schedule %s — another instance got it", schedule.getId());
            }
            return claimed;
        } catch (Exception e) {
            LOGGER.errorf(e, "[SCHEDULE] Error claiming schedule %s", schedule.getId());
            return false;
        }
    }

    /**
     * The CAS claim itself, with the store's failure left to the caller to
     * interpret. A store error is NOT a claim conflict: reporting it as one told a
     * manual caller "already being fired" during a database blip, which is a
     * statement about the cluster that nobody had checked.
     *
     * @param dueOnly
     *            {@code true} for the poller, whose claim must also find the row
     *            still due ({@link IScheduleStore#tryClaim}); {@code false} for a
     *            manual fire, which may fire early
     *            ({@link IScheduleStore#tryClaimAnyTime})
     */
    private boolean tryClaimFor(ScheduleConfiguration schedule, Instant now, boolean dueOnly)
            throws IResourceStore.ResourceStoreException {
        Optional<ScheduleConfiguration> claimed = dueOnly
                // Conditional on the due time read with the row: the fire's run id derives
                // from it (ScheduleFireExecutor.runIdOf).
                ? scheduleStore.tryClaim(schedule.getId(), instanceId, now, effectiveLeaseTimeout, schedule.getNextFire())
                : scheduleStore.tryClaimAnyTime(schedule.getId(), instanceId, now, effectiveLeaseTimeout);
        if (claimed.isEmpty()) {
            return false;
        }
        adoptClaimedState(schedule, claimed.get());
        // The claim hands back the row as it stood BEFORE it, not the fireId it just
        // persisted. Without this, the in-memory ScheduleConfiguration keeps its stale
        // pre-claim fireId (often null), which ScheduleFireExecutor uses for fire-log
        // correlation and injects into the agent context — the fired turn couldn't be
        // correlated to the claimed DB row. Both MongoScheduleStore and
        // PostgresScheduleStore derive the persisted fireId identically as
        // `scheduleId + "_" + now` — mirror that here to keep the in-memory copy in
        // sync with what was actually written.
        schedule.setFireId(IScheduleStore.fireIdOf(schedule.getId(), now));
        return true;
    }

    /**
     * Replaces the fire state of the copy the caller read with that of the row the
     * claim matched (see {@link IScheduleStore#tryClaim}).
     * <p>
     * The poll reads where it is cheapest, so its copy can lag the primary; a
     * manual fire's copy is a plain read as well. What the fire derives its run id
     * and its conversation from — the pre-claim status, the occurrence record, the
     * persistent conversation — and the attempt number must come from the row that
     * was claimed: from a lagging copy a retry of a manual fire missed that fire's
     * run id, and a persistent schedule started a second conversation over the one
     * an earlier attempt had recorded, so the occurrence's key could not find the
     * turn that attempt committed and the input ran twice. The configuration the
     * caller already judged (owner, agent, message) stays as it read it.
     * <p>
     * The origin taint (email plan v3 §5.3) is taken from the claimed row as well,
     * added to whatever the caller's copy carries: a schedule that gained
     * {@code metadata.turnOrigin} after that copy was read — a tainted retry,
     * enable or manual fire stamped it — fires tainted. It is only ever added,
     * never removed.
     * <p>
     * The email approval gate stored next to the taint follows the same rule: an
     * edit that gated the schedule after that copy was read must hold for this fire
     * already, or it would run without the approvals the edit asked for.
     */
    static void adoptClaimedState(ScheduleConfiguration schedule, ScheduleConfiguration claimed) {
        if (claimed == schedule) {
            return;
        }
        schedule.setEnabled(claimed.isEnabled());
        schedule.setNextFire(claimed.getNextFire());
        schedule.setLastFired(claimed.getLastFired());
        schedule.setFireStatus(claimed.getFireStatus());
        schedule.setClaimedBy(claimed.getClaimedBy());
        schedule.setClaimedAt(claimed.getClaimedAt());
        schedule.setFailCount(claimed.getFailCount());
        schedule.setNextRetryAt(claimed.getNextRetryAt());
        schedule.setPersistentConversationId(claimed.getPersistentConversationId());
        schedule.setOccurrenceRunId(claimed.getOccurrenceRunId());
        schedule.setOccurrenceConversationId(claimed.getOccurrenceConversationId());
        schedule.setMetadata(EmailApprovalGate.withGateOf(claimed.getMetadata(),
                TurnOrigin.stampMetadata(schedule.getMetadata(), TurnOrigin.fromMetadata(claimed.getMetadata()))));
    }

    /**
     * One fire handed to the executor: it releases its slot and its bookkeeping
     * exactly once, whether it ended normally or was cut off by the watchdog.
     * <p>
     * Whoever wins {@link #finished} owns the outcome. The worker wins it by ending
     * ({@link #finish}); the watchdog wins it by timing the fire out
     * ({@link #claimTimeout}), and then counts the timeout <em>before</em> it
     * interrupts the worker and frees the slot. (It used to interrupt first and
     * count afterwards, so the interrupted worker's own {@code finish()} could free
     * the slot before the timeout was counted; and a fire that ended between an
     * {@code isDone()} check and the cancel was counted as timed out.)
     */
    private final class InFlightFire {
        private final AtomicBoolean finished = new AtomicBoolean();
        private volatile ScheduledFuture<?> deadline;

        /** The fire ended on its own; a no-op once the watchdog has claimed it. */
        void finish() {
            if (finished.compareAndSet(false, true)) {
                release();
            }
        }

        /**
         * The watchdog's claim on the outcome: {@code true} only if the fire had not
         * ended yet, in which case the caller must {@link #release} it.
         */
        boolean claimTimeout() {
            return finished.compareAndSet(false, true);
        }

        void release() {
            ScheduledFuture<?> watch = deadline;
            if (watch != null) {
                watch.cancel(false);
            }
            inFlight.remove(this);
            fireSlots.release();
        }
    }

    /**
     * Run one claimed schedule on the fire executor and return at once. The caller
     * holds a fire slot; on success this method owns it and releases it when the
     * fire ends.
     * <p>
     * Each fire is bounded on its own by the fire timeout plus the grace: a
     * watchdog cancels it at the deadline, which interrupts it best-effort. A fire
     * that ignores the interrupt keeps its (cheap) virtual thread but gives its
     * slot back, and its claim expires with the lease. Deliberately never awaited —
     * waiting on a non-interruptible call is the hang the timeout exists to
     * prevent.
     *
     * @return {@code false} when the executor refused it (shutting down); the
     *         caller keeps the slot and the claim simply expires with its lease
     */
    private boolean dispatch(ScheduleConfiguration schedule) {
        InFlightFire fire = new InFlightFire();
        FutureTask<Void> task = new FutureTask<>(() -> {
            try {
                // a background fire: per item once the schedule carries its org (plan §7.4)
                OrgJobs.run("job:SchedulePollerService.fire", () -> fireClaimedSchedule(schedule));
            } finally {
                fire.finish();
            }
        }, null);
        inFlight.add(fire);
        try {
            Duration deadline = batchDeadline();
            // Before the watchdog is armed, so the fire's turn gives up (origin + fire
            // timeout) no later than the watchdog interrupts it (origin + fire timeout +
            // grace): ScheduleFireExecutor counts its give-up time from here.
            schedule.setDispatchedAt(Instant.now());
            fire.deadline = fireWatchdog.schedule(() -> {
                if (fire.claimTimeout()) {
                    // Counted before the slot is freed: whatever sees the slot back
                    // sees the timeout too.
                    fireTimedOutCounter.increment();
                    task.cancel(true);
                    LOGGER.errorf("[SCHEDULE] A fire exceeded eddi.schedule.fire-timeout (%s, plus %s grace) and was interrupted. "
                            + "If it honours the interrupt it is recorded FAILED and retried with backoff; if it ignores it, nothing "
                            + "is recorded until its %s lease expires, and the re-claim then counts it as a failed attempt. Raise "
                            + "eddi.schedule.fire-timeout for jobs that legitimately run longer (the lease follows it).", fireTimeout,
                            batchGrace, effectiveLeaseTimeout);
                    fire.release();
                }
            }, Math.max(deadline.toNanos(), 1_000_000L), TimeUnit.NANOSECONDS);
            fireWorkers.execute(task);
            return true;
        } catch (RejectedExecutionException e) {
            inFlight.remove(fire);
            if (fire.deadline != null) {
                fire.deadline.cancel(false);
            }
            LOGGER.warnf("[SCHEDULE] Fire of schedule %s not started: the executor is shutting down; its claim expires with the lease",
                    schedule.getId());
            return false;
        }
    }

    /** Number of fires currently in flight — for tests and diagnostics. */
    int inFlightFires() {
        return inFlight.size();
    }

    /** Waits until no fire is in flight. Test seam: production never waits. */
    boolean awaitIdle(Duration timeout) throws InterruptedException {
        long end = System.nanoTime() + timeout.toNanos();
        while (!inFlight.isEmpty()) {
            if (System.nanoTime() > end) {
                return false;
            }
            Thread.sleep(2);
        }
        return true;
    }

    /** One claim cycle, then wait for the fires it started. Test seam. */
    void pollAndAwait() {
        pollDueSchedules();
        try {
            awaitIdle(batchDeadline().plusSeconds(5));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Graceful shutdown: stop claiming, give in-flight fires {@link #shutdownDrain}
     * to finish, then interrupt the rest and give them the same to record their
     * outcome. A fire that still has not reported is left to its claim's lease,
     * which counts it as a failed attempt.
     */
    @PreDestroy
    void shutdownFires() {
        stopping = true;
        if (fireExecutor != null) {
            // A drain interrupt is not a timeout: the turns it cuts short must not be
            // cancelled.
            fireExecutor.beginShutdown();
        }
        if (fireWorkers == null) {
            return;
        }
        fireWorkers.shutdown();
        try {
            if (!fireWorkers.awaitTermination(shutdownDrain.toMillis(), TimeUnit.MILLISECONDS)) {
                LOGGER.warnf("[SCHEDULE] %d fire(s) still running after %s — interrupting", inFlight.size(), shutdownDrain);
                fireWorkers.shutdownNow();
                fireWorkers.awaitTermination(shutdownDrain.toMillis(), TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException e) {
            fireWorkers.shutdownNow();
            Thread.currentThread().interrupt();
        } finally {
            fireWatchdog.shutdownNow();
        }
    }

    /**
     * Fire an already-claimed schedule and record its outcome. Must not throw —
     * error isolation for the concurrent dispatch depends on this.
     */
    private void fireClaimedSchedule(ScheduleConfiguration schedule) {
        boolean wasInterrupted = false;
        try {
            // Fix #4: compute correct attempt number from schedule state
            int attemptNumber = schedule.getFailCount() + 1;

            // Fire the schedule
            fireCounter.increment();
            ScheduleFireLog fireLog = fireDurationTimer.record(() -> fireExecutor.fire(schedule, instanceId, attemptNumber));

            // fire() deliberately re-asserts the interrupt flag before returning, so the
            // signal is not lost. Park it for the duration of the bookkeeping below and
            // restore it in the finally: markFailed()/markCompleted() are Mongo writes, and
            // the sync driver throws MongoInterruptedException on connection checkout while
            // the flag is set. onFireFailed() swallows that, so failCount would never
            // increment — leaving the schedule CLAIMED with nextFire in the past,
            // re-claimed
            // on every lease expiry, and unable to ever reach maxRetries or dead-letter.
            // An interrupt must not turn a failing schedule into an unbounded re-fire loop.
            wasInterrupted = Thread.interrupted();

            // Handle result
            recordFireOutcome(schedule, fireLog);
        } catch (Exception e) {
            LOGGER.errorf(e, "[SCHEDULE] Error processing schedule %s", schedule.getId());
            // Same reasoning as above: the bookkeeping write must not run under a set flag.
            wasInterrupted |= Thread.interrupted();
            try {
                onFireFailed(schedule);
            } catch (Exception nested) {
                LOGGER.errorf(nested, "[SCHEDULE] Could not mark schedule %s as failed", schedule.getId());
            }
        } finally {
            if (wasInterrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Route one fire log into the schedule's state machine. Shared by the poller
     * and by {@link #recordManualFireOutcome} so a manual fire cannot drift from a
     * polled one.
     * <p>
     * Three outcomes, not two. SKIPPED is the one that is neither: the coordinator
     * dropped the turn without consuming the input (busy or human-paused
     * conversation), so nothing ran — but nothing broke either, and feeding it to
     * {@link #onFireFailed} dead-lettered a healthy heartbeat after
     * {@code max-retries} consecutive skips.
     */
    private void recordFireOutcome(ScheduleConfiguration schedule, ScheduleFireLog fireLog) {
        String status = fireLog != null ? fireLog.status() : null;
        if (FireStatus.COMPLETED.name().equals(status)) {
            onFireCompleted(schedule);
        } else if (FireStatus.SKIPPED.name().equals(status)) {
            onFireSkipped(schedule);
        } else {
            onFireFailed(schedule);
        }
    }

    /**
     * Release the claim of a skipped fire and re-arm the schedule at its next
     * cadence, WITHOUT touching failCount.
     * <p>
     * A due time that has NOT yet arrived is kept as it is rather than rolled
     * forward. Only a polled fire is guaranteed to be overdue; a manual "fire now"
     * claims at any time — through {@code tryClaimAnyTime}, which deliberately has
     * no {@code nextFire <= now} guard — so an operator firing a daily heartbeat in
     * the morning, into a conversation a human happens to be chatting in, would
     * otherwise push tonight's delivery out by a whole interval. Nothing ran, so
     * nothing was consumed: the still-pending fire IS the next cadence, and
     * advancing past it cancels a scheduled delivery silently. This is where a skip
     * parts company with a success, which does consume the pending fire (see
     * {@link #recordManualFireOutcome}).
     * <p>
     * A schedule with no next cadence — a one-shot whose moment has passed — has
     * nothing to re-arm to, and leaving it PENDING with nextFire in the past is a
     * tight re-fire loop. Those fall through to {@link #onFireFailed}, which
     * retries them with backoff and eventually dead-letters: for a one-shot that is
     * the honest outcome, because the single delivery it existed for really never
     * happened. The exception is a self-continuation: its fire is skipped only when
     * it was deferred behind a newer decision that is not armed yet
     * ({@code ContinuationFireHandler}), and it is re-armed
     * {@link ConversationContinuations#DEFER_INTERVAL} later, like a HITL timeout,
     * without counting a failure. The handler bounds how long that goes on.
     * <p>
     * A next cadence is computed from the timing stored when the write lands, as on
     * completion ({@link #onFireCompleted}). Whether the skip is early (the due
     * time has not arrived) is decided once, before the first attempt: a retry that
     * waited past the due time must not read it as a consumed delivery.
     */
    private void onFireSkipped(ScheduleConfiguration schedule) {
        Instant due = schedule.getNextFire();
        boolean early = due != null && due.isAfter(Instant.now());
        // A store read or write that fails is retried, as on completion: left to its
        // lease, the claim's takeover would count a failed attempt for a fire that
        // was only skipped.
        for (int attempt = 1; attempt <= COMPLETE_ATTEMPTS; attempt++) {
            try {
                skip(schedule, due, early);
                return;
            } catch (Exception e) {
                LOGGER.errorf(e, "[SCHEDULE] Failed to re-arm skipped schedule (attempt %d/%d): %s", attempt, COMPLETE_ATTEMPTS,
                        schedule.getId());
                if (attempt < COMPLETE_ATTEMPTS) {
                    try {
                        Thread.sleep(COMPLETE_RETRY_PAUSE_MILLIS * attempt);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
        }
    }

    private void skip(ScheduleConfiguration schedule, Instant due, boolean early) throws IResourceStore.ResourceStoreException {
        if (early) {
            scheduleStore.markSkipped(schedule.getId(), schedule.getFireId(), due);
            recordSkip(schedule, due);
            return;
        }
        for (int attempt = 1; attempt < TIMING_ATTEMPTS; attempt++) {
            if (skipFromStoredTiming(schedule, due, true)) {
                return;
            }
            LOGGER.debugf("[SCHEDULE] The timing of schedule %s changed while its skip was resolved — re-reading it", schedule.getId());
        }
        skipFromStoredTiming(schedule, due, false);
    }

    /**
     * One skip resolution from the stored row.
     *
     * @param conditional
     *            whether the write is conditional on the timing it was computed
     *            from; the last attempt is not, so a skipped fire is never left
     *            claimed by a run of edits
     * @return whether the fire is resolved: re-armed, handed to
     *         {@link #onFireFailed}, or no longer this fire's to resolve
     */
    private boolean skipFromStoredTiming(ScheduleConfiguration schedule, Instant due, boolean conditional)
            throws IResourceStore.ResourceStoreException {
        ScheduleConfiguration stored = storedTimingOf(schedule);
        if (stored == null) {
            return true;
        }
        Instant nextFire = computeNextFire(stored, due);
        if (nextFire == null
                && (ConversationContinuations.isContinuationSchedule(schedule.getMetadata()) || isCheckBackAwaitingStartApproval(schedule))) {
            nextFire = Instant.now().plus(ConversationContinuations.DEFER_INTERVAL);
        }
        if (nextFire == null) {
            // Propagates a store failure to the caller's retry loop: swallowing it
            // here ended the loop with the row still CLAIMED. A retry reads the claim
            // again first (storedTimingOf), so a write that committed despite an error
            // is not applied twice.
            failFire(schedule);
            return true;
        }
        if (conditional) {
            if (!scheduleStore.skipIfTimingUnchanged(schedule.getId(), schedule.getFireId(), nextFire, ScheduleTiming.of(stored))) {
                return false;
            }
        } else {
            scheduleStore.markSkipped(schedule.getId(), schedule.getFireId(), nextFire);
        }
        recordSkip(schedule, nextFire);
        return true;
    }

    /**
     * Whether a one-shot skip is a check-back's own conversation waiting for the
     * approval of a tool call of its startup (email plan v3 §5.3): a check-back
     * that carries the booking mail turn's gate starts a fresh conversation, whose
     * CONVERSATION_START can pause on a call the gate holds, and the scheduled
     * message then cannot be submitted until that is decided. The skip is not a
     * failed delivery: it is deferred like a continuation, without counting a
     * failure, and the retry reuses the occurrence's conversation, so the message
     * is sent once the start settles. A pause nobody answers ends through the
     * approval's own timeout, which settles the conversation.
     */
    static boolean isCheckBackAwaitingStartApproval(ScheduleConfiguration schedule) {
        Map<String, Object> metadata = schedule.getMetadata();
        return !"persistent".equals(schedule.getConversationStrategy()) && metadata != null
                && metadata.get(EmailApprovalGate.SCHEDULE_METADATA_KEY) instanceof Map<?, ?>;
    }

    private void recordSkip(ScheduleConfiguration schedule, Instant nextFire) {
        fireSkippedCounter.increment();
        LOGGER.infof("[SCHEDULE] Fire of schedule '%s' (id=%s) was skipped (conversation busy or awaiting a human); "
                + "re-armed for %s without counting a failure", schedule.getName(), schedule.getId(), nextFire);
    }

    /**
     * Release the claim of a fire that completed and arm its next one.
     * <p>
     * The fire has already happened, so nothing in here may make it happen again. A
     * next fire that cannot be computed (a cron with no match any more, or a stored
     * expression that no longer parses) used to throw before the claim was
     * released: the row stayed CLAIMED, its lease ran out, and the schedule was
     * fired again — a real LLM turn each time — until it dead-lettered. Now the
     * fire is recorded as completed and the schedule ends DISABLED with
     * {@link ScheduleConfiguration#DISABLED_NO_NEXT_FIRE}. A store read or write
     * that fails is retried a few times for the same reason; only a store that
     * stays down leaves the claim to its lease.
     * <p>
     * The next fire is computed from the timing <em>stored</em> when the write
     * lands, not from the configuration this fire was dispatched with. A
     * {@code PUT} during the run keeps the run's due time and stores the edited
     * timing, which applies from here: a one-shot edited into a recurring schedule
     * is re-armed at its first occurrence instead of being disabled as a used-up
     * one-shot, and an edited cadence is the one the next fire follows. The write
     * is conditional on the timing it was computed from
     * ({@link IScheduleStore#completeIfTimingUnchanged}); an edit landing between
     * the read and the write makes it match nothing, and the row is read again.
     */
    private void onFireCompleted(ScheduleConfiguration schedule) {
        for (int attempt = 1; attempt <= COMPLETE_ATTEMPTS; attempt++) {
            try {
                completeFromStoredTiming(schedule);
                return;
            } catch (Exception e) {
                LOGGER.errorf(e, "[SCHEDULE] Failed to mark completed (attempt %d/%d): %s", attempt, COMPLETE_ATTEMPTS, schedule.getId());
                if (attempt < COMPLETE_ATTEMPTS) {
                    try {
                        Thread.sleep(COMPLETE_RETRY_PAUSE_MILLIS * attempt);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
        }
    }

    private static final int COMPLETE_ATTEMPTS = 3;
    private static final long COMPLETE_RETRY_PAUSE_MILLIS = 200;
    /**
     * How often a resolution reads the row: every attempt but the last writes
     * conditionally on the timing it read, and reads again when an edit changed it
     * in between; the last attempt writes unconditionally (still fenced on the
     * claim), so a resolved fire is never left claimed by a run of edits.
     */
    private static final int TIMING_ATTEMPTS = 3;

    /**
     * Completion from the stored row, read again while edits keep changing its
     * timing. markCompleted with a null nextFire disables the schedule (fix #5 in
     * the stores). An exhausted cron records its reason in that same write, fenced
     * on this fire's claim: a separate disable by id afterwards overwrote an
     * operator who re-enabled the schedule or changed its cron in between. Every
     * attempt is fenced the same way.
     */
    private void completeFromStoredTiming(ScheduleConfiguration schedule) throws IResourceStore.ResourceStoreException {
        for (int attempt = 1; attempt < TIMING_ATTEMPTS; attempt++) {
            if (completeOnce(schedule, true)) {
                return;
            }
            LOGGER.debugf("[SCHEDULE] The timing of schedule %s changed while its fire was resolved — re-reading it", schedule.getId());
        }
        completeOnce(schedule, false);
    }

    /**
     * One completion write.
     *
     * @param conditional
     *            whether the write is conditional on the timing it was computed
     *            from
     * @return whether the fire is resolved: written, or no longer this fire's to
     *         resolve
     */
    private boolean completeOnce(ScheduleConfiguration schedule, boolean conditional) throws IResourceStore.ResourceStoreException {
        ScheduleConfiguration stored = storedTimingOf(schedule);
        if (stored == null) {
            return true;
        }
        Instant nextFire = null;
        RuntimeException exhausted = null;
        try {
            nextFire = computeNextFire(stored, schedule.getNextFire());
        } catch (RuntimeException e) {
            exhausted = e;
        }
        String disabledReason = exhausted != null ? ScheduleConfiguration.DISABLED_NO_NEXT_FIRE : null;
        if (conditional) {
            if (!scheduleStore.completeIfTimingUnchanged(schedule.getId(), schedule.getFireId(), nextFire, disabledReason,
                    ScheduleTiming.of(stored))) {
                return false;
            }
        } else if (disabledReason != null) {
            scheduleStore.markCompleted(schedule.getId(), schedule.getFireId(), nextFire, disabledReason);
        } else {
            scheduleStore.markCompleted(schedule.getId(), schedule.getFireId(), nextFire);
        }
        if (exhausted != null) {
            meterRegistry.counter("eddi.schedule.nextfire.exhausted").increment();
            LOGGER.warnf("[SCHEDULE] Schedule '%s' (id=%s) fired, but no next fire time exists (%s) — it is disabled with reason '%s'",
                    schedule.getName(), schedule.getId(), exhausted.getMessage(), ScheduleConfiguration.DISABLED_NO_NEXT_FIRE);
        }
        return true;
    }

    /**
     * The stored row of a fire's schedule, read from the primary
     * ({@link IScheduleStore#readSchedule}), to compute its next due time from; or
     * {@code null} when the fire no longer holds its claim — the row is gone, shows
     * another fire's claim, or is not CLAIMED any more (an {@code /enable},
     * {@code /retry} or lease takeover released it). Then there is nothing for this
     * fire to resolve and nothing is written: the outcome writes are fenced on a
     * held claim as well ({@link IScheduleStore#markCompleted}).
     * <p>
     * A read that fails throws. Resolving from the copy the fire was dispatched
     * with instead wrote that copy's timing over an edit made during the run (a
     * one-shot disabled a schedule edited into a cron); the caller retries, and a
     * store that stays down leaves the claim to its lease.
     */
    private ScheduleConfiguration storedTimingOf(ScheduleConfiguration fired) throws IResourceStore.ResourceStoreException {
        ScheduleConfiguration stored;
        try {
            stored = scheduleStore.readSchedule(fired.getId());
        } catch (IResourceStore.ResourceNotFoundException e) {
            stored = null;
        }
        boolean held = stored != null && stored.getFireStatus() == FireStatus.CLAIMED
                && (fired.getFireId() == null || fired.getFireId().equals(stored.getFireId()));
        if (!held) {
            LOGGER.infof("[SCHEDULE] Fire %s of schedule %s no longer holds its claim — its outcome is not written", fired.getFireId(),
                    fired.getId());
            return null;
        }
        return stored;
    }

    /**
     * The outcome of a fire that failed while this node was shutting down: the
     * claim is released for another node (or this one after its restart) and no
     * retry is used up, because the failure is the stop's and not the schedule's.
     * The row is left as a failed attempt is (same run, same idempotency key), with
     * the backoff base as its delay, which gives a turn still running here time to
     * end before the run is taken again.
     */
    private void releaseWithoutCounting(ScheduleConfiguration schedule) {
        Instant retryAt = Instant.now().plusSeconds(backoffBaseSeconds);
        try {
            scheduleStore.releaseClaim(schedule.getId(), schedule.getFireId(), retryAt);
            LOGGER.infof("[SCHEDULE] Fire of schedule '%s' (id=%s) did not finish because this node is shutting down — released "
                    + "without counting a failure, retry at %s", schedule.getName(), schedule.getId(), retryAt);
        } catch (Exception e) {
            LOGGER.warnf("[SCHEDULE] Could not release schedule %s while shutting down; its claim expires with the lease: %s",
                    schedule.getId(), e.getMessage());
        }
    }

    /**
     * Compute next fire time based on trigger type. Fix #13: handle heartbeat and
     * one-shot correctly.
     *
     * @param schedule
     *            the timing to compute from: the stored row when it could be read
     * @param due
     *            the due time of the run being resolved, which a heartbeat's next
     *            fire is anchored on
     */
    private Instant computeNextFire(ScheduleConfiguration schedule, Instant due) {
        TriggerType type = schedule.getTriggerType();
        if (type == null) {
            type = TriggerType.CRON; // backward compat
        }

        return switch (type) {
            case CRON -> {
                if (schedule.getCronExpression() != null && !schedule.getCronExpression().isBlank()) {
                    ZoneId zoneId = resolveTimeZone(schedule.getTimeZone());
                    yield CronParser.computeNextFire(schedule.getCronExpression(), Instant.now(), zoneId);
                }
                // Deliberately NO oneTimeAt branch: null is the signal markCompleted uses
                // to disable a finished one-shot. Re-arming it here would fire it again
                // immediately, forever.
                // One-shot CRON with no expression → done
                yield null;
            }
            case HEARTBEAT -> {
                // Drift-proof: anchor the next fire on the time this fire was DUE, not on
                // the moment the turn happened to finish. Adding the interval to
                // Instant.now() after the fact made every heartbeat drift by the duration
                // of each fire — a 40s turn on a 60s heartbeat actually fired every ~100s
                // — contradicting the documented contract on both this class and
                // TriggerType.HEARTBEAT.
                Long intervalSec = schedule.getHeartbeatIntervalSeconds();
                if (intervalSec != null && intervalSec > 0) {
                    Instant now = Instant.now();
                    Instant anchored = due != null ? due.plusSeconds(intervalSec) : now.plusSeconds(intervalSec);
                    // "Poll now" on a source watch: feeds are read again one interval later.
                    // Anchored on the due time, every click would push the next poll out by
                    // another interval.
                    if (WatchPollSchedules.isWatchPollSchedule(schedule.getMetadata()) && anchored.isAfter(now.plusSeconds(intervalSec))) {
                        yield now.plusSeconds(intervalSec);
                    }
                    // Clamp: a fire that overran a WHOLE interval would otherwise be
                    // scheduled into the past, which is a tight re-fire loop rather than
                    // catching up. Only then does the clamp engage — a fire that ran late
                    // but inside the interval keeps its cadence.
                    yield anchored.isBefore(now) ? now.plusSeconds(intervalSec) : anchored;
                }
                // Fallback: try cron expression if set
                if (schedule.getCronExpression() != null && !schedule.getCronExpression().isBlank()) {
                    ZoneId zoneId = resolveTimeZone(schedule.getTimeZone());
                    yield CronParser.computeNextFire(schedule.getCronExpression(), Instant.now(), zoneId);
                }
                yield null;
            }
        };
    }

    private void onFireFailed(ScheduleConfiguration schedule) {
        if (refusingFires() && !isRearmedWithoutCounting(schedule)) {
            releaseWithoutCounting(schedule);
            return;
        }
        try {
            failFire(schedule);
        } catch (Exception e) {
            LOGGER.errorf(e, "[SCHEDULE] Error handling failure for schedule %s", schedule.getId());
        }
    }

    /**
     * The server's own schedules that {@link #failFire} re-arms instead of
     * counting. A shutdown keeps that: released as a failed row instead, one whose
     * fail count already reached {@code max-retries} could never be claimed again.
     */
    private static boolean isRearmedWithoutCounting(ScheduleConfiguration schedule) {
        return HitlSchedules.isHitlTimeout(schedule.getMetadata()) || AuditCheckpointSchedules.isServerOwned(schedule)
                || HealthSchedules.isRollup(schedule.getMetadata()) || DocumentLibrarySchedules.isReaper(schedule.getMetadata());
    }

    /**
     * The failure handling of {@link #onFireFailed}, with a store failure thrown
     * instead of logged, for a caller that retries it.
     */
    private void failFire(ScheduleConfiguration schedule) throws IResourceStore.ResourceStoreException {
        if (HitlSchedules.isHitlTimeout(schedule.getMetadata())) {
            rearmHitlTimeout(schedule);
            return;
        }
        if (AuditCheckpointSchedules.isServerOwned(schedule)) {
            rearmAuditCheckpoint(schedule);
            return;
        }
        if (HealthSchedules.isRollup(schedule.getMetadata()) || DocumentLibrarySchedules.isReaper(schedule.getMetadata())) {
            rearmHeartbeat(schedule);
            return;
        }
        int newFailCount = schedule.getFailCount() + 1;
        if (newFailCount >= maxRetries) {
            // Dead-letter
            scheduleStore.markDeadLettered(schedule.getId(), schedule.getFireId());
            deadLetterCounter.increment();
            LOGGER.warnf("[SCHEDULE] Schedule '%s' (id=%s) dead-lettered after %d retries", schedule.getName(), schedule.getId(), newFailCount);
        } else {
            // Exponential backoff
            long delaySec = (long) (backoffBaseSeconds * Math.pow(backoffMultiplier, newFailCount - 1));
            Instant nextRetry = Instant.now().plusSeconds(delaySec);
            scheduleStore.markFailed(schedule.getId(), schedule.getFireId(), nextRetry);
            fireFailedCounter.increment();
            LOGGER.warnf("[SCHEDULE] Schedule '%s' (id=%s) failed (attempt %d/%d), retry at %s", schedule.getName(), schedule.getId(),
                    newFailCount, maxRetries, nextRetry);
        }
    }

    /**
     * A HITL approval timeout whose decision could not be applied yet is re-armed,
     * not retried toward a dead letter.
     * <p>
     * The ordinary retry ladder (15 s, 1 min, 4 min, 16 min, dead letter) assumes
     * the failure is the schedule's own. Here it almost never is: the cause is
     * transient and outside the schedule (a store blip, a node draining for
     * shutdown, a concurrent decision), and the timeout must still apply once it
     * passes. Dead-lettering it — or, as before, logging the fire COMPLETED and
     * disabling the one-shot — turned a finite AUTO_REJECT/AUTO_APPROVE/ABORT
     * policy into wait-forever until the next restart. So the row goes back to
     * PENDING at a fixed interval, with {@code failCount} untouched; every attempt
     * stays visible as a FAILED fire log with its reason. A timeout whose
     * conversation is gone or already decided completes normally instead (see
     * {@code HitlTimeoutHandler}).
     */
    private void rearmHitlTimeout(ScheduleConfiguration schedule) throws IResourceStore.ResourceStoreException {
        Instant retryAt = Instant.now().plus(hitlTimeoutRetryInterval);
        scheduleStore.markSkipped(schedule.getId(), schedule.getFireId(), retryAt);
        fireFailedCounter.increment();
        LOGGER.warnf("[SCHEDULE] HITL approval timeout '%s' (id=%s) could not be applied yet — re-armed for %s",
                schedule.getName(), schedule.getId(), retryAt);
    }

    /**
     * A lapsed claim or failed fire of the audit checkpoint heartbeat goes back to
     * PENDING at a fixed interval and is never dead-lettered, whatever the
     * {@code max-retries} count says. A run that ignored the watchdog interrupt
     * reports nothing, and each lapse would otherwise count toward the dead letter:
     * the heartbeat would stop for good, with nobody told, and entries would go
     * uncovered until someone re-enabled it ({@link AuditCheckpointSchedules}).
     */
    private void rearmAuditCheckpoint(ScheduleConfiguration schedule) throws IResourceStore.ResourceStoreException {
        Instant retryAt = Instant.now().plusSeconds(Math.max(1L, (long) backoffBaseSeconds));
        scheduleStore.markSkipped(schedule.getId(), schedule.getFireId(), retryAt);
        fireFailedCounter.increment();
        LOGGER.warnf("[SCHEDULE] Audit checkpoint heartbeat (id=%s) did not report an outcome — re-armed for %s, never dead-lettered",
                schedule.getId(), retryAt);
    }

    /**
     * A failed Agent Health rollup pass is re-armed at its next heartbeat, not
     * retried toward a dead letter. Its failures are the queue's, not the
     * schedule's (a health store briefly unavailable, a pass past the fire
     * timeout), and every pass starts again from the queue; dead-lettering it after
     * five in a row stopped all daily rows until an administrator retried the
     * system schedule by hand, restarts included. Every attempt stays visible as a
     * FAILED fire log.
     * <p>
     * The document library reaper is re-armed the same way: one document that
     * cannot be deleted would otherwise dead-letter it, and retention would stop
     * for every other document.
     */
    private void rearmHeartbeat(ScheduleConfiguration schedule) throws IResourceStore.ResourceStoreException {
        long seconds = schedule.getHeartbeatIntervalSeconds() != null && schedule.getHeartbeatIntervalSeconds() > 0
                ? schedule.getHeartbeatIntervalSeconds()
                : 300L;
        Instant retryAt = Instant.now().plusSeconds(seconds);
        scheduleStore.markSkipped(schedule.getId(), schedule.getFireId(), retryAt);
        fireFailedCounter.increment();
        LOGGER.warnf("[SCHEDULE] '%s' pass failed (schedule %s) — re-armed for %s", schedule.getName(), schedule.getId(), retryAt);
    }

    private ZoneId resolveTimeZone(String timeZone) {
        if (timeZone != null && !timeZone.isBlank()) {
            try {
                return ZoneId.of(timeZone);
            } catch (Exception e) {
                LOGGER.warnf("Invalid time zone '%s', falling back to %s", timeZone, defaultTimeZone);
            }
        }
        return ZoneId.of(defaultTimeZone);
    }

    // --- Manual (REST-initiated) fires ---

    /**
     * The bound a manual fire runs under — the same one a polled batch has
     * ({@link #batchDeadline}). A manual fire used to run unbounded on the request
     * thread: a Dream or ingestion run that outlasted the claim's lease had its
     * schedule re-claimed by the poller and started a second time alongside it. The
     * lease is kept strictly longer than this bound (see {@link #init}).
     */
    public Duration manualFireDeadline() {
        return batchDeadline();
    }

    /**
     * Runs {@code fire} on a virtual thread and waits at most {@code deadline} for
     * it (the default fire timeout plus grace when {@code null}); a fire still
     * running then is interrupted and abandoned, exactly as in {@link #dispatch}.
     * Otherwise the fire behaves as if it had run on the caller's thread: what it
     * throws is rethrown, and an interrupt it re-asserted on the way out is
     * re-asserted on the caller.
     * <p>
     * Only an interrupt the fire itself ended with is carried over. The interrupt
     * that {@code cancel(true)} delivers to a fire cut off at the deadline belongs
     * to the abandoned worker; carrying it over (it can land after the timeout,
     * whenever the worker unwinds) interrupted the caller — the request thread —
     * for nothing. A caller interrupted while waiting cancels the fire and keeps
     * its own interrupt.
     *
     * @param deadline
     *            the bound; {@code null} or not positive means the default
     * @return the fire log
     * @throws FireAbandonedException
     *             when the fire was cut off at the deadline or the caller was
     *             interrupted. The worker was only asked to stop: one that ignores
     *             the interrupt is still acting, so the caller must NOT release the
     *             schedule's claim — it stays {@code CLAIMED} until the lease
     *             expires, and the poller then counts it as the failed attempt it
     *             was (see {@link #onUnreportedFire}) instead of starting another
     *             alongside it.
     */
    public static ScheduleFireLog runWithinDeadline(Callable<ScheduleFireLog> fire, Duration deadline) throws Exception {
        Duration bound = deadline != null && deadline.isPositive() ? deadline : Duration.ofMinutes(5).plusSeconds(30);
        AtomicBoolean endedInterrupted = new AtomicBoolean();
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            // a manual fire: the requester's org carries on to the fire thread (plan §6.3)
            Future<ScheduleFireLog> future = executor.submit(OrgPropagation.wrap(() -> {
                try {
                    return fire.call();
                } finally {
                    endedInterrupted.set(Thread.interrupted());
                }
            }));
            try {
                ScheduleFireLog log = future.get(Math.max(bound.toMillis(), 1L), TimeUnit.MILLISECONDS);
                restoreInterrupt(endedInterrupted.get());
                return log;
            } catch (TimeoutException e) {
                future.cancel(true);
                LOGGER.errorf("[SCHEDULE] A manual fire exceeded its %s bound (eddi.schedule.fire-timeout plus grace) and was interrupted",
                        bound);
                throw new FireAbandonedException("The fire exceeded its " + bound + " bound and was interrupted", true);
            } catch (InterruptedException e) {
                future.cancel(true);
                Thread.currentThread().interrupt();
                throw new FireAbandonedException("The caller stopped waiting for the fire", false);
            } catch (ExecutionException e) {
                // The worker's finally ran before the future completed exceptionally.
                restoreInterrupt(endedInterrupted.get());
                if (e.getCause() instanceof Exception cause) {
                    throw cause;
                }
                throw e;
            }
        } finally {
            // As in dispatch: never await a fire wedged in a non-interruptible call.
            executor.shutdownNow();
        }
    }

    /**
     * A manual fire that was cut off (deadline) or whose caller stopped waiting.
     * The fire may still be running, so its claim is left to expire rather than
     * released.
     */
    public static class FireAbandonedException extends Exception {
        private final boolean timedOut;

        FireAbandonedException(String message, boolean timedOut) {
            super(message);
            this.timedOut = timedOut;
        }

        /**
         * True when the deadline passed; false when the waiting caller was interrupted.
         */
        public boolean timedOut() {
            return timedOut;
        }
    }

    private static void restoreInterrupt(boolean interrupted) {
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Claim a schedule on behalf of a manual {@code POST /schedules/{id}/fire}, on
     * the terms the poller itself claims on — except that the schedule need not be
     * due yet ({@link IScheduleStore#tryClaimAnyTime}).
     * <p>
     * The lease is the whole point of routing this through here. A zero lease would
     * match the CAS clause that steals a <em>crashed</em> instance's claim and so
     * would seize the claim of a fire that is still running — the opposite of what
     * claiming is for. The effective lease steals only a genuinely stale claim.
     * <p>
     * A store failure PROPAGATES rather than becoming {@code false}. The caller
     * turns {@code false} into "409 — already being fired", which during a database
     * blip is a claim about the cluster that nothing verified; the exception maps
     * to a 500, which is what actually happened.
     *
     * @return {@code true} when this call now owns the schedule; {@code false} when
     *         the schedule is not in a claimable state — the poller or another
     *         operator is firing it, or it is dead-lettered or still in backoff
     * @throws IResourceStore.ResourceStoreException
     *             if the claim could not be attempted at all
     */
    public boolean claimForManualFire(ScheduleConfiguration schedule) throws IResourceStore.ResourceStoreException {
        boolean claimed = tryClaimFor(schedule, Instant.now(), false);
        if (claimed) {
            // Its turn gets a key of its own: a manual fire is one click, not a retry.
            schedule.setManualFire(true);
            // The origin of its give-up time, taken before runWithinDeadline starts the
            // bound the caller waits on (see dispatch).
            schedule.setDispatchedAt(Instant.now());
        }
        return claimed;
    }

    /**
     * Record the outcome of a manual fire and release its claim, through the very
     * same state machine a polled fire goes through — so retry backoff,
     * dead-lettering and one-shot disabling behave identically no matter who
     * triggered the fire. Never throws: the fire already happened, and the caller's
     * HTTP response must not turn into a 500 because a bookkeeping write failed.
     * <p>
     * Sharing the state machine has four consequences a manual fire inherits whole,
     * and they are deliberate rather than accidental:
     * <ul>
     * <li>A successful fire re-arms the schedule. For HEARTBEAT that means
     * {@link #computeNextFire} anchors on {@code nextFire} (the drift-proof rule),
     * so firing manually while the next fire is still in the future moves it out by
     * one further interval — the cadence is not additionally advanced by the manual
     * turn, but the fire the operator pre-empted is consumed. A source watch's poll
     * is the exception: its next fire is one interval from now.</li>
     * <li>{@code markCompleted} clears {@code failCount} and rewrites
     * {@code lastFired}: a manual fire that succeeds is a genuine successful fire,
     * so a schedule that had been failing stops being in backoff.</li>
     * <li>A failed manual fire increments {@code failCount} and can therefore
     * dead-letter the schedule, exactly as a polled failure would.</li>
     * <li>A successful manual fire CONSUMES a one-shot. {@link #computeNextFire}
     * has no {@code oneTimeAt} branch — by design, since {@code null} is what tells
     * {@code markCompleted} a one-shot is finished — so the schedule is disabled
     * with {@code nextFire} cleared, just as a polled fire of it would. "Fire now"
     * on a pending one-shot is therefore not a rehearsal: it is the run. An
     * operator who wants it back must re-arm it through {@code POST
     * /schedules/{id}/enable}, which does handle {@code oneTimeAt}.</li>
     * <li>A SKIPPED manual fire — the operator pressed "fire now" while the
     * conversation was busy or awaiting a human — releases the claim without
     * counting a failure, exactly as a polled skip does, and is the one outcome
     * that does NOT consume a pending fire: nothing ran, so a due time still in the
     * future is left untouched (see {@link #onFireSkipped}).</li>
     * </ul>
     */
    public void recordManualFireOutcome(ScheduleConfiguration schedule, ScheduleFireLog fireLog) {
        try {
            recordFireOutcome(schedule, fireLog);
        } catch (Exception e) {
            LOGGER.errorf(e, "[SCHEDULE] Could not record the outcome of a manual fire of schedule %s", schedule.getId());
        }
    }

    // --- Accessors for admin/status ---

    public String getInstanceId() {
        return instanceId;
    }

    public boolean isEnabled() {
        return schedulingEnabled;
    }
}
