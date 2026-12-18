/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health;

import ai.labs.eddi.engine.health.model.HealthDirtyDay;
import ai.labs.eddi.engine.health.model.HealthTurnAggregate;
import jakarta.annotation.PreDestroy;
import io.quarkus.runtime.Startup;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * One pass of the {@value HealthSchedules#SCHEDULE_NAME} system job.
 * <ol>
 * <li><b>Outcomes</b> (H3): the session outcome evaluation
 * ({@link HealthOutcomeEvaluator}) runs first, within {@link #OUTCOME_BUDGET}
 * of the pass — under the same schedule claim, so one node judges sessions at a
 * time without a job of its own. Outcomes are read from their own rows by the
 * views, so they mark no day dirty. It runs on a thread of its own that the
 * pass waits for only until its deadline (plus {@link #OUTCOME_WAIT_SLACK}):
 * the evaluator checks its deadline between store calls only, so a call that
 * blocks would otherwise hold the pass, and the drain behind it, until the
 * scheduler interrupts the fire. A pass that stops waiting goes on with a WARN
 * and counts no sessions; while that evaluation is still running no other one
 * starts on this node — the next passes skip the step and only drain. Such an
 * evaluation outlives the schedule claim, so until its blocked call returns
 * (and it stops at its deadline) another node's pass may evaluate at the same
 * time; that is harmless, as the evaluation is idempotent and resumes from its
 * stored cursor.</li>
 * <li><b>Self-heal</b> — run <em>after</em> the drain below, and only while the
 * pass's bound has not passed, so it never takes from the drain's reserve; the
 * days it marks are drained right after it while the drain's deadline leaves
 * time, and by the next pass otherwise: re-marks dirty the (agent, day) pairs
 * of turn rows written, or discarded by an undo, since the last pass (a durable
 * watermark in the dirty store, minus a {@link #SELF_HEAL_GRACE} so a row whose
 * own mark is still on its way is covered next time). A mark lost on a node —
 * killed before its debounced flush — therefore never leaves a day stale; the
 * re-mark of a day already dirty only gives its entry a new token. At most
 * {@link #SELF_HEAL_MAX} pairs per pass: a window holding more is halved until
 * one fits, and the watermark moves only to the end of what was marked; a
 * window already {@link #SELF_HEAL_MIN_WINDOW} wide that still holds more is
 * streamed whole, in chunks, rather than cut — so the watermark never passes a
 * pair it did not mark. A row that reaches the store after the grace has passed
 * its capture time is written with the time of its write as well
 * ({@link IHealthTurnStore}'s {@code lateWrittenAt}), and this scan matches
 * that too: the watermark may already be past the row's capture time, never
 * past its write.</li>
 * <li><b>Drain</b>: reads the oldest dirty entries (with their tokens); for
 * each {@link IHealthDailyStore#claimDay claims} the agent-day, streams its
 * turn rows through a {@link HealthTurnAggregator},
 * {@link IHealthDailyStore#replaceDay replaces} the day's daily rows with the
 * result, then clears the entry <em>only if its token is unchanged</em> — a
 * write that marked it meanwhile keeps it dirty.</li>
 * <li><b>Fenced</b>: the replace applies only while this rollup's claim is the
 * day's latest. A rollup that stalls past the schedule's lease (the poller's
 * fire timeout, a wedged store call) while another pass claims and recomputes
 * the same day therefore stores nothing when it finishes — it claimed the day
 * before the newer rollup did — and leaves the dirty entry alone: the newer
 * rollup clears it, or, if that one fails, the entry stays queued for the next
 * pass.</li>
 * <li>A day older than the turn-row retention is cleared without recomputing:
 * its turns are gone, and recomputing would wipe a daily row nothing can
 * rebuild. The age is checked again after the read, for a day that expired
 * while it was read ({@link #rollUp}).</li>
 * <li>A day whose rollup fails is moved to the back of the queue
 * ({@link IHealthDirtyDayStore#defer}) so it cannot block the entries behind
 * it. It is never dropped — the day may have no later write to mark it again —
 * and past {@link #MAX_ATTEMPTS} failed attempts its WARN says it keeps
 * failing.</li>
 * </ol>
 * <b>Idempotent</b>: a day recomputed twice from the same rows produces the
 * same rows, so a retried pass or a duplicated schedule does no harm, and the
 * fence keeps two overlapping rollups of a day from storing the older result. A
 * pass aims to stop {@link #TIME_BUDGET} after it started and leaves the rest
 * for the next — but the drain gets {@link #DRAIN_MIN_BUDGET} from its own
 * start, so an outcome evaluation that used its wait slack (bounded by the wait
 * above) moves the pass's end later (up to 95 seconds with the defaults)
 * instead of starving the drain. The self-heal runs after the drain and takes
 * nothing from its reserve. The drain's deadline never passes
 * {@code eddi.schedule.fire-timeout} (the poller interrupts a fire after it
 * plus a grace) less {@link #FIRE_TIMEOUT_MARGIN}. The wait for the outcome
 * evaluation always ends {@link #DRAIN_MIN_BUDGET} before that bound — or half
 * of the pass before it, when the pass is shorter than twice that
 * ({@link #outcomeWaitUntil}) — so the drain keeps that much however the
 * evaluation blocks; with a fire timeout too short for both budgets the outcome
 * evaluation gets half of the pass and the wait loses its slack. The bound is a
 * deadline the drain checks between store calls, not a guaranteed end: a
 * daily-row store call, or the self-heal after the drain, is synchronous and
 * not interrupted by this class, so a single blocked call can run past it. Nor
 * is the poller's fire timeout an end bound: its interrupt is a best-effort
 * cancellation, and a store call that ignores interruption keeps running past
 * the timeout and the schedule's lease. The evaluation's own thread bounds only
 * the wait for the outcome evaluation.
 */
// @Startup: the constructor registers the cluster-wide backlog gauges. Without
// it the bean (injected only into ScheduleFireExecutor) was created on a node's
// first rollup pass, so nodes that never won the schedule's claim had no such
// series.
@Startup
@ApplicationScoped
public class HealthRollupService {

    private static final Logger LOGGER = Logger.getLogger(HealthRollupService.class);

    /** Dirty entries read per batch. */
    static final int BATCH = 200;
    /** How long one pass may run before it leaves the rest for the next. */
    static final Duration TIME_BUDGET = Duration.ofSeconds(90);
    /** Failed rollups of one entry in a row before it is dropped. */
    static final int MAX_ATTEMPTS = 5;
    /**
     * Rows younger than this are left to their own marks (still being flushed). A
     * row is found by this pass only if it commits within this long of its capture
     * time — or, for a late row, of its write — less the clock skew between nodes.
     */
    static final Duration SELF_HEAL_GRACE = Duration.ofMinutes(1);
    /**
     * How long before the pass's bound the first drain stops, at most, so the
     * self-heal gets its turn even while the dirty-day queue stays busy
     * ({@link #selfHealSlice}).
     */
    static final Duration SELF_HEAL_SLICE = Duration.ofSeconds(10);
    /** How far back the first self-heal pass looks. */
    static final Duration SELF_HEAL_FIRST_WINDOW = Duration.ofDays(1);
    /** The most (agent, day) pairs one self-heal pass re-marks. */
    static final int SELF_HEAL_MAX = 10_000;
    /**
     * The narrowest window the self-heal halves an overfull one down to; past it,
     * it streams every pair of that window instead of halving further.
     */
    static final Duration SELF_HEAL_MIN_WINDOW = Duration.ofSeconds(1);

    /** How much of a pass the outcome evaluation may take. */
    static final Duration OUTCOME_BUDGET = Duration.ofSeconds(45);

    /**
     * How much of a pass the business-event matcher may take (before the outcome
     * evaluation).
     */
    static final Duration EVENT_BUDGET = Duration.ofSeconds(15);

    /**
     * How long the drain may run from its own start, however long the outcome
     * evaluation took before it — unless the fire timeout's bound
     * ({@link #FIRE_TIMEOUT_MARGIN}) comes first: the part of {@link #TIME_BUDGET}
     * the outcome evaluation does not get. The pass stops waiting for an evaluation
     * past its deadline, so a blocked outcome store call cannot use up the drain's
     * time.
     */
    static final Duration DRAIN_MIN_BUDGET = TIME_BUDGET.minus(OUTCOME_BUDGET);

    /**
     * How long past its deadline the pass still waits for the outcome evaluation:
     * the evaluator stops at its deadline only once the store call it is in
     * returns. Shortened, down to none, where it would cut into the drain's reserve
     * ({@link #outcomeWaitUntil}).
     */
    static final Duration OUTCOME_WAIT_SLACK = Duration.ofSeconds(5);

    /**
     * How far below {@code eddi.schedule.fire-timeout} a pass ends, at most a
     * quarter of the timeout: room for the fire's dispatch before the pass started,
     * the drain's last store call and the fire's own bookkeeping.
     */
    static final Duration FIRE_TIMEOUT_MARGIN = Duration.ofSeconds(30);

    /** {@code eddi.schedule.fire-timeout}'s default. */
    static final Duration DEFAULT_FIRE_TIMEOUT = Duration.ofMinutes(5);

    /**
     * What one pass did; {@link #isEmpty()} when nothing at all.
     *
     * @param superseded
     *            days whose result was not stored because a newer rollup of the
     *            same day claimed it meanwhile
     * @param sessions
     *            session outcome rows the outcome evaluation wrote
     */
    public record Result(int days, int rows, int skipped, int failed, int superseded, long pending, int sessions) {

        public Result(int days, int rows, int skipped, int failed, int superseded, long pending) {
            this(days, rows, skipped, failed, superseded, pending, 0);
        }

        public boolean isEmpty() {
            return days == 0 && skipped == 0 && failed == 0 && superseded == 0 && sessions == 0;
        }
    }

    /**
     * The outcome evaluation, run at the start of every pass. Field-injected and
     * null-checked: tests build this class by hand.
     */
    @Inject
    Instance<HealthOutcomeEvaluator> outcomeEvaluator;

    /**
     * The business-event matcher (H5), run right before the outcome evaluation so a
     * matched session is judged in the same pass. Field-injected and null-checked
     * like the evaluator.
     */
    @Inject
    Instance<HealthEventMatcher> eventMatcher;
    /** The budgets; package-private so a test can shorten them. */
    Duration outcomeBudget = OUTCOME_BUDGET;
    Duration drainMinBudget = DRAIN_MIN_BUDGET;
    Duration outcomeWaitSlack = OUTCOME_WAIT_SLACK;

    private volatile Duration fireTimeout = DEFAULT_FIRE_TIMEOUT;

    private final Object evaluationLock = new Object();
    /** Runs the outcome evaluation; created on first use. */
    private ExecutorService evaluationExecutor;
    /** The latest outcome evaluation, possibly still running. */
    private Future<HealthOutcomeEvaluator.Result> evaluation;
    private boolean stopped;
    /**
     * The health profiles — an agent's Apdex threshold T (H4). Field-injected and
     * null-checked like the evaluator.
     */
    @Inject
    Instance<HealthProfiles> profiles;

    /**
     * The {@code HEALTH} alert evaluation, run at the end of every pass (H4).
     * Field-injected and null-checked like the evaluator.
     */
    @Inject
    Instance<HealthAlertEvaluator> alertEvaluator;

    /** The owner report links (H4b), whose expired rows each pass deletes. */
    @Inject
    Instance<HealthReportLinks> reportLinks;

    /**
     * The agent's Apdex T: its profile's, else {@code eddi.health.apdex-t} - read
     * from the store, not the profile cache: a recount runs on whichever node
     * claims the day, and a cached profile there may predate the change that marked
     * the days, which would recount them under the old T and mark them clean. A
     * store that cannot answer fails the day (it is retried).
     */
    long apdexTMs(String agentId) {
        if (profiles != null && profiles.isResolvable()) {
            return profiles.get().apdexTMsUncached(agentId);
        }
        return settings.apdexTMs();
    }

    private final IHealthTurnStore turnStore;
    private final IHealthDailyStore dailyStore;
    private final IHealthDirtyDayStore dirtyStore;
    private final HealthSettings settings;
    private final HealthMetrics metrics;
    private final Clock clock;

    @Inject
    public HealthRollupService(IHealthTurnStore turnStore, IHealthDailyStore dailyStore, IHealthDirtyDayStore dirtyStore, HealthSettings settings,
            HealthMetrics metrics) {
        this(turnStore, dailyStore, dirtyStore, settings, metrics, Clock.systemUTC());
    }

    HealthRollupService(IHealthTurnStore turnStore, IHealthDailyStore dailyStore, IHealthDirtyDayStore dirtyStore, HealthSettings settings,
            HealthMetrics metrics, Clock clock) {
        this.turnStore = turnStore;
        this.dailyStore = dailyStore;
        this.dirtyStore = dirtyStore;
        this.settings = settings;
        this.metrics = metrics;
        this.clock = clock;
        metrics.registerBacklog(dirtyStore, clock);
    }

    /**
     * The poller's {@code eddi.schedule.fire-timeout}, which bounds the pass; set
     * by CDI after construction so the test constructor stays as it is.
     */
    @Inject
    void fireTimeout(@ConfigProperty(name = "eddi.schedule.fire-timeout", defaultValue = "5m") Duration fireTimeout) {
        this.fireTimeout = fireTimeout == null || fireTimeout.isNegative() || fireTimeout.isZero() ? DEFAULT_FIRE_TIMEOUT : fireTimeout;
    }

    @PreDestroy
    void stop() {
        ExecutorService executor;
        synchronized (evaluationLock) {
            stopped = true;
            executor = evaluationExecutor;
        }
        if (executor == null) {
            return;
        }
        executor.shutdown();
        try {
            if (!executor.awaitTermination(OUTCOME_WAIT_SLACK.toMillis(), TimeUnit.MILLISECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    public Result run() {
        Instant started = clock.instant();
        Instant bound = passBound(started, fireTimeout);
        int sessions = 0;
        if (eventMatcher != null && eventMatcher.isResolvable()) {
            eventMatcher.get().run(started.plus(EVENT_BUDGET));
        }
        if (outcomeEvaluator != null && outcomeEvaluator.isResolvable()) {
            Instant outcomeDeadline = outcomeDeadline(started, bound, outcomeBudget);
            Instant waitUntil = outcomeWaitUntil(started, outcomeDeadline, bound, outcomeWaitSlack, drainMinBudget);
            try {
                sessions = evaluateOutcomes(outcomeEvaluator.get(), outcomeDeadline, waitUntil);
            } catch (InterruptedException e) {
                // The fire is being cut off (the poller's watchdog, or shutdown): end the
                // pass; the dirty days wait for the next one.
                // Not an empty pass: the fire is recorded FAILED, and the thread keeps its
                // interrupt flag for whoever cut it off.
                Thread.currentThread().interrupt();
                throw new IllegalStateException("The Agent Health rollup pass was interrupted while waiting for the outcome evaluation; the "
                        + "next pass drains", e);
            }
        }
        // The drain gets drainMinBudget of its own: an outcome evaluation that ran long
        // must not leave the dirty days unrolled pass after pass. The fire timeout's
        // bound still ends the pass; the wait above stopped early enough to leave the
        // drain its reserve before it. The self-heal runs after that drain, so however
        // long it takes it cannot eat into the reserve; what it marks is drained right
        // after it while the same deadline leaves time, and by the next pass otherwise.
        Instant deadline = drainDeadline(started, clock.instant(), outcomeBudget, drainMinBudget, bound);
        // Days whose rollup failed in this pass wait for the next, in either drain.
        Set<String> deferred = new HashSet<>();
        // The first drain stops a self-heal slice before the bound, so a queue that
        // stays busy cannot keep the self-heal — the only thing that finds a write
        // whose
        // mark never reached the store — from running pass after pass.
        Instant firstDeadline = earlier(deadline, bound.minus(selfHealSlice(started, bound)));
        Result drained = drain(started, firstDeadline, deferred);
        if (!clock.instant().isBefore(bound)) {
            LOGGER.debugf("The Agent Health rollup pass reached its bound %s in the drain; the self-heal runs in the next pass", bound);
            return recorded(started, withSessions(drained, sessions));
        }
        selfHeal(clock.instant());
        if (!clock.instant().isBefore(deadline)) {
            return recorded(started, withSessions(drained, sessions));
        }
        Result healed = drain(started, deadline, deferred);
        return recorded(started, new Result(drained.days() + healed.days(), drained.rows() + healed.rows(),
                drained.skipped() + healed.skipped(), drained.failed() + healed.failed(), drained.superseded() + healed.superseded(),
                healed.pending(), sessions));
    }

    /** One duration sample per pass, covering both drains and the self-heal. */
    private Result recorded(Instant started, Result result) {
        metrics.rolledUp(result.days(), result.rows(), result.failed(), Duration.between(started, clock.instant()));
        if (alertEvaluator != null && alertEvaluator.isResolvable()) {
            // After the daily rows are fresh: HEALTH alerts read them. Never throws.
            alertEvaluator.get().evaluate(started);
        }
        if (reportLinks != null && reportLinks.isResolvable()) {
            // Expired owner report links already answer 404; this drops their rows.
            reportLinks.get().purgeExpired();
        }
        return result;
    }

    /**
     * The time kept for the self-heal at the end of the pass:
     * {@link #SELF_HEAL_SLICE}, or an eighth of the pass when that is shorter.
     */
    static Duration selfHealSlice(Instant started, Instant bound) {
        Duration eighth = Duration.between(started, bound).dividedBy(8);
        return SELF_HEAL_SLICE.compareTo(eighth) < 0 ? SELF_HEAL_SLICE : eighth;
    }

    private static Instant earlier(Instant a, Instant b) {
        return a.isBefore(b) ? a : b;
    }

    private static Result withSessions(Result drained, int sessions) {
        return new Result(drained.days(), drained.rows(), drained.skipped(), drained.failed(), drained.superseded(), drained.pending(), sessions);
    }

    /**
     * The drain of the dirty-day queue, until {@code deadline}, leaving out the
     * days in {@code deferred} — those whose rollup failed earlier in this pass —
     * and adding the ones that fail now.
     */
    private Result drain(Instant started, Instant deadline, Set<String> deferred) {
        Set<String> seen = new HashSet<>();
        LocalDate oldestRollable = LocalDate.ofInstant(started, ZoneOffset.UTC).minusDays(settings.factsRetentionDays());
        int days = 0;
        int rows = 0;
        int skipped = 0;
        int failed = 0;
        int superseded = 0;
        boolean more = true;
        while (more && clock.instant().isBefore(deadline)) {
            List<HealthDirtyDay> batch = dirtyStore.oldest(BATCH);
            more = batch.size() == BATCH;
            int progress = 0;
            for (HealthDirtyDay entry : batch) {
                if (!clock.instant().isBefore(deadline)) {
                    more = false;
                    break;
                }
                String key = entry.agentId() + "|" + entry.day();
                if (deferred.contains(key) || !seen.add(key)) {
                    // Deferred earlier in this pass and back at the head: next pass.
                    continue;
                }
                try {
                    if (entry.day().isBefore(oldestRollable)) {
                        // Its turn rows are gone; keep the daily rows as they are.
                        dirtyStore.clear(entry);
                        skipped++;
                    } else {
                        Instant rolledFrom = clock.instant();
                        OptionalInt stored = rollUp(entry.agentId(), entry.day());
                        if (stored.isPresent()) {
                            rows += stored.getAsInt();
                            if (!dirtyStore.clear(entry)) {
                                // Marked again during the rollup: still dirty, but only since it began.
                                restartDirtySince(entry, rolledFrom);
                            }
                            days++;
                        } else if (expired(entry.day())) {
                            // Its turn rows expired while it was read: nothing was stored.
                            dirtyStore.clear(entry);
                            skipped++;
                        } else {
                            // A newer rollup of the day claimed it meanwhile: its result stands, and
                            // the entry is its to clear — or, if it fails, the next pass's.
                            LOGGER.debugf("Agent Health rollup of agent %s, day %s was superseded by a newer one", sanitize(entry.agentId()),
                                    entry.day());
                            superseded++;
                        }
                    }
                    progress++;
                } catch (RuntimeException e) {
                    failed++;
                    progress++;
                    deferred.add(key);
                    defer(entry, e);
                }
            }
            if (progress == 0) {
                more = false;
            }
        }
        long pending = 0;
        try {
            pending = dirtyStore.count();
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not count dirty Agent Health days: %s", e.getMessage());
        }
        return new Result(days, rows, skipped, failed, superseded, pending);
    }

    /**
     * Runs the outcome evaluation on its own thread and waits for it until
     * {@code waitUntil}.
     *
     * @return the sessions it wrote; 0 when it was skipped (one still running),
     *         failed, or did not return in time
     */
    private int evaluateOutcomes(HealthOutcomeEvaluator evaluator, Instant deadline, Instant waitUntil) throws InterruptedException {
        Future<HealthOutcomeEvaluator.Result> running;
        synchronized (evaluationLock) {
            if (stopped) {
                return 0;
            }
            if (evaluation != null && !evaluation.isDone()) {
                LOGGER.info("The previous Agent Health outcome evaluation has not returned yet (a store call that blocked); this pass skips "
                        + "the evaluation and only rolls up the dirty days");
                return 0;
            }
            if (evaluationExecutor == null) {
                evaluationExecutor = Executors.newSingleThreadExecutor(runnable -> {
                    Thread thread = new Thread(runnable, "health-outcome-evaluation");
                    thread.setDaemon(true);
                    return thread;
                });
            }
            try {
                running = evaluationExecutor.submit(() -> evaluator.run(deadline));
            } catch (RejectedExecutionException e) {
                return 0;
            }
            evaluation = running;
        }
        long waitNanos = Math.max(0L, Duration.between(clock.instant(), waitUntil).toNanos());
        try {
            HealthOutcomeEvaluator.Result result = running.get(waitNanos, TimeUnit.NANOSECONDS);
            return result == null ? 0 : result.sessions();
        } catch (TimeoutException e) {
            LOGGER.warnf("The Agent Health outcome evaluation has not returned by its deadline %s (a store call that blocked); this pass rolls "
                    + "up the dirty days without it, and no evaluation starts on this node until it has returned", deadline);
            return 0;
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            LOGGER.warnf("The Agent Health outcome evaluation failed; the next pass retries: %s", sanitize(cause.getMessage()));
            return 0;
        }
    }

    /**
     * The latest a pass started at {@code started} may run: the fire timeout less
     * {@link #FIRE_TIMEOUT_MARGIN} (at most a quarter of it).
     */
    static Instant passBound(Instant started, Duration fireTimeout) {
        Duration quarter = fireTimeout.dividedBy(4);
        Duration margin = FIRE_TIMEOUT_MARGIN.compareTo(quarter) < 0 ? FIRE_TIMEOUT_MARGIN : quarter;
        return started.plus(fireTimeout.minus(margin));
    }

    /**
     * The outcome evaluation's deadline: {@code budget} after the pass started, but
     * never more than half of what the pass may run, so the drain keeps the other
     * half even under a short fire timeout.
     */
    static Instant outcomeDeadline(Instant started, Instant bound, Duration budget) {
        Instant half = started.plus(Duration.between(started, bound).dividedBy(2));
        Instant budgeted = started.plus(budget);
        return budgeted.isBefore(half) ? budgeted : half;
    }

    /**
     * How long a pass waits for the outcome evaluation: {@code slack} past its
     * deadline, but never into the drain's reserve before {@code bound} —
     * {@code drainMinBudget}, or half of the pass when the pass is shorter than
     * twice that (a fire timeout under two minutes with the defaults). Then the
     * slack shrinks, down to none: the pass waits no longer than the evaluation's
     * deadline (at most half of the pass, {@link #outcomeDeadline}), so a blocked
     * evaluation can never use up the time the drain keeps.
     */
    static Instant outcomeWaitUntil(Instant started, Instant outcomeDeadline, Instant bound, Duration slack, Duration drainMinBudget) {
        Duration half = Duration.between(started, bound).dividedBy(2);
        Duration reserve = drainMinBudget.compareTo(half) < 0 ? drainMinBudget : half;
        Instant latest = bound.minus(reserve);
        Instant wanted = outcomeDeadline.plus(slack);
        return wanted.isBefore(latest) ? wanted : latest;
    }

    /**
     * When the drain stops: {@link #TIME_BUDGET} after the pass started, but never
     * sooner than {@link #DRAIN_MIN_BUDGET} after the drain itself starts.
     */
    static Instant drainDeadline(Instant passStarted, Instant drainStarted) {
        return drainDeadline(passStarted, drainStarted, OUTCOME_BUDGET, DRAIN_MIN_BUDGET, Instant.MAX);
    }

    /**
     * When the drain stops: the two budgets after the pass started, but never
     * sooner than {@code drainMinBudget} after the drain itself starts — and never
     * later than {@code bound}, the fire timeout's, which wins over the drain's
     * reserved time.
     */
    static Instant drainDeadline(Instant passStarted, Instant drainStarted, Duration outcomeBudget, Duration drainMinBudget, Instant bound) {
        Instant budgeted = passStarted.plus(outcomeBudget).plus(drainMinBudget);
        Instant reserved = drainStarted.plus(drainMinBudget);
        Instant deadline = reserved.isAfter(budgeted) ? reserved : budgeted;
        return deadline.isAfter(bound) ? bound : deadline;
    }

    /**
     * The day was rolled up but marked again meanwhile, so its entry stays. Its
     * {@code dirtySince} moves up to this rollup's start; a failure here only
     * leaves the day looking behind for longer and is not a failed rollup.
     */
    private void restartDirtySince(HealthDirtyDay entry, Instant rolledFrom) {
        try {
            dirtyStore.rolledUpFrom(entry, rolledFrom);
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not move dirtySince of agent %s, day %s: %s", sanitize(entry.agentId()), entry.day(), sanitize(e.getMessage()));
        }
    }

    /**
     * Moves a failed entry to the back of the queue. It is never dropped: its day
     * may have no later write to mark it again, and the self-heal is already past
     * its rows, so a dropped day would keep stale counts until its retention. A
     * failing day costs one attempt per pass; past {@link #MAX_ATTEMPTS} its WARN
     * says so.
     */
    private void defer(HealthDirtyDay entry, RuntimeException cause) {
        try {
            int attempts = dirtyStore.defer(entry, clock.instant());
            if (attempts >= MAX_ATTEMPTS) {
                LOGGER.warnf("Agent Health rollup of agent %s, day %s has failed %d times; it stays queued and is retried every pass: %s",
                        sanitize(entry.agentId()), entry.day(), attempts, sanitize(cause.getMessage()));
            } else {
                LOGGER.warnf("Agent Health rollup of agent %s, day %s failed (attempt %d, retried later): %s", sanitize(entry.agentId()),
                        entry.day(), attempts, sanitize(cause.getMessage()));
            }
        } catch (RuntimeException e) {
            LOGGER.warnf("Agent Health rollup of agent %s, day %s failed and could not be deferred: %s", sanitize(entry.agentId()),
                    entry.day(), sanitize(e.getMessage()));
        }
    }

    /**
     * Re-marks the days of the rows written since the last pass; see the class
     * comment. Never throws: a failure leaves the watermark where it was. A window
     * with more than {@link #SELF_HEAL_MAX} pairs is halved until one fits, and the
     * watermark only moves to the end of the part fully marked; the rest is the
     * next pass's. A {@link #SELF_HEAL_MIN_WINDOW} window that still overflows is
     * marked whole ({@link #markAll}).
     */
    void selfHeal(Instant now) {
        try {
            Instant end = now.minus(SELF_HEAL_GRACE);
            Instant since = dirtyStore.selfHealWatermark().orElse(end.minus(SELF_HEAL_FIRST_WINDOW));
            if (!since.isBefore(end)) {
                return;
            }
            Instant until = end;
            boolean[] overflow = {false};
            Map<String, Set<LocalDate>> pairs = scan(since, until, overflow);
            while (overflow[0] && Duration.between(since, until).compareTo(SELF_HEAL_MIN_WINDOW) > 0) {
                until = since.plus(Duration.between(since, until).dividedBy(2));
                pairs = scan(since, until, overflow);
            }
            if (overflow[0]) {
                // Even the narrowest window holds more pairs than one scan returns. Its
                // pairs carry no order to resume from, so moving the watermark past a
                // truncated scan would skip the rest for good: stream all of them,
                // marked in chunks, so the watermark only passes what was marked.
                int marked = markAll(since, until);
                LOGGER.warnf("The Agent Health self-heal pass re-marked %d agent days written in %s .. %s, more than one scan holds (%d)", marked,
                        since, until, SELF_HEAL_MAX);
            } else {
                if (until.isBefore(end)) {
                    LOGGER.infof("The Agent Health self-heal pass re-marked rows written up to %s; the rest, up to %s, is the next pass's", until,
                            end);
                }
                pairs.forEach(dirtyStore::mark);
            }
            dirtyStore.setSelfHealWatermark(until);
        } catch (RuntimeException e) {
            LOGGER.warnf("The Agent Health self-heal pass failed; the next pass retries from the same watermark: %s", sanitize(e.getMessage()));
        }
    }

    /**
     * The (agent, day) pairs of rows written in [{@code since}, {@code until}), at
     * most {@link #SELF_HEAL_MAX}; {@code overflow[0]} says whether there were
     * more.
     */
    private Map<String, Set<LocalDate>> scan(Instant since, Instant until, boolean[] overflow) {
        Map<String, Set<LocalDate>> pairs = new LinkedHashMap<>();
        int[] count = {0};
        turnStore.forEachAgentDayUpdatedSince(since, until, SELF_HEAL_MAX + 1, (agentId, day) -> {
            if (count[0]++ < SELF_HEAL_MAX) {
                pairs.computeIfAbsent(agentId, k -> new TreeSet<>()).add(day);
            }
        });
        overflow[0] = count[0] > SELF_HEAL_MAX;
        return pairs;
    }

    /**
     * Marks every (agent, day) pair of rows written in [{@code since},
     * {@code until}) — uncapped, for a window already as narrow as
     * {@link #SELF_HEAL_MIN_WINDOW} — flushing every {@link #SELF_HEAL_MAX} pairs
     * so memory stays bounded. A pair met twice is marked twice, which only gives
     * its dirty entry a new token.
     *
     * @return how many pairs were marked
     */
    private int markAll(Instant since, Instant until) {
        Map<String, Set<LocalDate>> chunk = new LinkedHashMap<>();
        int[] count = {0};
        turnStore.forEachAgentDayUpdatedSince(since, until, Integer.MAX_VALUE, (agentId, day) -> {
            chunk.computeIfAbsent(agentId, k -> new TreeSet<>()).add(day);
            if (++count[0] % SELF_HEAL_MAX == 0) {
                chunk.forEach(dirtyStore::mark);
                chunk.clear();
            }
        });
        chunk.forEach(dirtyStore::mark);
        return count[0];
    }

    /**
     * Recomputes one agent-day from its turn rows and replaces its daily rows. The
     * day is claimed before its turn rows are read, and the rows are stored only if
     * no rollup of the same day claimed it later. A turn the later rollup did not
     * see was written after its dirty entry was read, so that turn's mark — or the
     * self-heal, if the mark is lost — makes the day dirty again.
     *
     * <p>
     * The turn-row retention runs on its own schedule, so the oldest retained day
     * can expire while it is read: the read then sees part of its rows or none, and
     * replacing the daily rows with that would wipe counts nothing can rebuild. So
     * the day's age is checked again <em>after</em> the read, and an expired day is
     * not stored. A retention sweep that deleted any of the rows read computed its
     * cutoff before the delete, so before this check; the check therefore sees the
     * day expired too (up to the clock skew between nodes). If the check finds the
     * day still retained, the read finished before any sweep could delete it.
     *
     * @return how many daily rows the day has now, or empty when nothing was
     *         stored: a newer rollup of the day superseded this one, or the day's
     *         turn rows expired while they were read
     */
    public OptionalInt rollUp(String agentId, LocalDate day) {
        long generation = dailyStore.claimDay(agentId, day);
        HealthTurnAggregator aggregator = new HealthTurnAggregator(apdexTMs(agentId));
        turnStore.forEachByAgentAndDay(agentId, day, aggregator);
        if (expired(day)) {
            LOGGER.debugf("Agent Health rollup of agent %s, day %s: its turn rows expired while they were read; the daily rows stay",
                    sanitize(agentId), day);
            return OptionalInt.empty();
        }
        List<HealthTurnAggregate> result = aggregator.result();
        return dailyStore.replaceDay(agentId, day, generation, result) ? OptionalInt.of(result.size()) : OptionalInt.empty();
    }

    /**
     * Whether the day's turn rows are past {@code eddi.health.facts-retention} now.
     */
    private boolean expired(LocalDate day) {
        return day.isBefore(LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC).minusDays(settings.factsRetentionDays()));
    }
}
