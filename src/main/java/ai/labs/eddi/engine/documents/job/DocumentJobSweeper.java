/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.attachments.TeamLibraryPolicy;
import ai.labs.eddi.engine.cluster.NodeIdentity;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.job.DocumentJob.Stage;
import ai.labs.eddi.engine.documents.job.DocumentReconciler.Outcome;
import ai.labs.eddi.engine.documents.job.DocumentJob.State;
import ai.labs.eddi.engine.documents.job.DocumentJobService.Allowance;
import ai.labs.eddi.engine.org.OrgJobs;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * One pass over the document job queue, run by the
 * {@value DocumentJobSchedules#SCHEDULE_NAME} system schedule through
 * {@code ScheduleFireExecutor}. The schedule's claim and lease make one node
 * sweep at a time; every change to a job is a compare-and-set on its record, so
 * an overlapping sweep (a lease that expired mid-pass) does no harm.
 * <p>
 * A pass:
 * <ol>
 * <li>fails every running job whose heartbeat is older than
 * {@code eddi.documents.processing.heartbeat-stale-seconds} and that has used
 * up {@code .max-attempts} claims, and puts the others back in the queue — the
 * recovery of a crashed node, which needs no lease on the run itself;</li>
 * <li>claims queued jobs, round-robin across owners, while this instance runs
 * fewer than {@code .max-concurrent}, skipping a job whose user already runs
 * {@code .max-concurrent-per-user} or whose team library already runs
 * {@code .max-concurrent-per-team}, whose user has read
 * {@code .max-pages-per-user-per-day} pages today, and a job one of whose
 * stages no {@link DocumentJobStage} bean implements; a job whose root is gone
 * or whose user is restricted is cancelled instead;</li>
 * <li>hands each claimed job to the {@link DocumentJobRunner} — one virtual
 * thread per job, under the runner's own per-node permits, taken before the
 * claim — and records the queue's size in the gauges;</li>
 * <li>lets the {@link DocumentReconciler} compare the next records with their
 * documents. It never fails the pass.</li>
 * </ol>
 * <p>
 * A job just requested may also be started at once on the requesting node
 * ({@link DocumentJobRequested}): through {@link #nudge}, which applies the
 * same checks and the same claim to that one job. Correctness rests on the
 * sweep; the nudge only saves the wait for the next one. So does a run that
 * ends: the node then looks for the next waiting job at once
 * ({@link #startWaiting}), so a full queue drains as fast as its jobs run. And
 * every node takes the same look once a minute ({@link #lookAtQueue}): the
 * sweep may fall to the same node each time, and that one may be busy, or
 * drained and without the right to run what waits.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class DocumentJobSweeper {

    private static final Logger LOGGER = Logger.getLogger(DocumentJobSweeper.class);

    private final IDocumentJobStore store;
    private final DocumentJobService service;
    private final Supplier<DocumentJobLimits> limits;
    private final DocumentJobMetrics metrics;
    private final Supplier<String> instanceId;
    private final Supplier<List<DocumentJobStage>> stages;
    private final DocumentJobRunner runner;
    private final Clock clock;
    private final ReentrantLock roomLock = new ReentrantLock();
    private volatile boolean stopping;

    /**
     * How long after the start (or last sign of life) of an attempt the next one of
     * the same job may start. Shorter than a sweep's interval, so that a job
     * postponed after one sweep is due at the next; long enough that three attempts
     * never pass within seconds of an outage.
     */
    static final Duration RETRY_AFTER = Duration.ofSeconds(45);

    /**
     * Whether the last job this node started had an attempt behind it: then a fresh
     * one goes first, else one of those that are due. So neither holds up the
     * other, however many of either there are.
     */
    private volatile boolean lastWasRetry;

    /** Daily page counts older than this many days are pruned by a sweep. */
    static final int PAGE_COUNT_RETENTION_DAYS = 7;

    /**
     * What one pass did.
     *
     * @param failed
     *            stale jobs that had used up their attempts
     * @param requeued
     *            stale jobs put back in the queue
     * @param claimed
     *            jobs claimed by this instance
     * @param finished
     *            claimed jobs that ended in this pass — only when the runner runs
     *            them on the sweeping thread; a background run ends after the pass
     * @param cancelled
     *            queued jobs cancelled because their root was gone or their user
     *            restricted
     * @param reconciled
     *            jobs moved to their root's owner, roots found gone whose jobs were
     *            removed, and memory cards removed ({@link DocumentReconciler})
     * @param owed
     *            deleted or moved roots whose index chunks could not all be removed
     *            yet ({@link DocumentReconciler.Outcome#owed})
     */
    public record Result(int failed, int requeued, int claimed, int finished, int cancelled, int reconciled, int owed) {

        /**
         * Whether the pass changed nothing. {@link #owed} alone does not count: a
         * lasting index failure would add a fire log every minute, and the gauge and a
         * warning report it already.
         */
        public boolean isEmpty() {
            return failed == 0 && requeued == 0 && claimed == 0 && finished == 0 && cancelled == 0 && reconciled == 0;
        }
    }

    /**
     * A team's own settings, which may lower its concurrency; {@code null} outside
     * CDI (tests).
     */
    @Inject
    Instance<TeamLibraryPolicy> teamLibraryPolicy;

    /** {@code null} outside CDI (tests): nothing is reconciled. */
    @Inject
    Instance<DocumentReconciler> reconciler;

    @Inject
    public DocumentJobSweeper(IDocumentJobStore store, DocumentJobService service, DocumentSettings settings, DocumentJobMetrics metrics,
            NodeIdentity node, Instance<DocumentJobStage> stageBeans, DocumentJobRunner runner) {
        this(store, service, settings::jobLimits, metrics, () -> node.nodeId() + "/" + node.bootId(), () -> stageBeans.stream().toList(),
                runner, Clock.systemUTC());
        runner.whenRoom(this::startWaiting);
    }

    /**
     * Explicit collaborators, with a runner that runs each job on the sweeping
     * thread (tests).
     */
    public DocumentJobSweeper(IDocumentJobStore store, DocumentJobService service, Supplier<DocumentJobLimits> limits,
            DocumentJobMetrics metrics, Supplier<String> instanceId, Supplier<List<DocumentJobStage>> stages, Clock clock) {
        this(store, service, limits, metrics, instanceId, stages, DocumentJobRunner.inline(service, store, metrics, clock), clock);
    }

    /** Explicit collaborators (tests). */
    public DocumentJobSweeper(IDocumentJobStore store, DocumentJobService service, Supplier<DocumentJobLimits> limits,
            DocumentJobMetrics metrics, Supplier<String> instanceId, Supplier<List<DocumentJobStage>> stages, DocumentJobRunner runner,
            Clock clock) {
        this.store = store;
        this.service = service;
        this.limits = limits;
        this.metrics = metrics;
        this.instanceId = instanceId;
        this.stages = stages;
        this.runner = runner;
        this.clock = clock;
    }

    /** What one pass, or one nudge, has used of the limits so far. */
    private final class Pass {
        final DocumentJobLimits limits;
        final DocumentJobRunLimits runLimits;
        final LocalDate today;
        final Instant now;
        final String me;
        final Map<Stage, DocumentJobStage> handlers;
        final Map<String, Long> runningPerUser = new HashMap<>();
        final Map<String, Long> runningPerTeam = new HashMap<>();
        final Map<String, Long> pagesToday = new HashMap<>();
        long free;
        int claimed;
        int finished;
        int cancelled;

        Pass(DocumentJobLimits limits, Instant now, String me, Map<Stage, DocumentJobStage> handlers) {
            this.limits = limits;
            this.runLimits = runner.runLimits();
            this.now = now;
            this.today = LocalDate.ofInstant(now, ZoneOffset.UTC);
            this.me = me;
            this.handlers = handlers;
            this.free = limits.maxConcurrent() - store.countRunningOn(me);
        }
    }

    /**
     * One pass. Throws {@link DocumentJobStoreException} when the store cannot
     * answer.
     */
    public Result sweep() {
        DocumentJobLimits current = limits.get();
        Instant now = clock.instant();
        Instant staleBefore = now.minus(current.heartbeatStale());
        int failed = store.failStale(staleBefore, current.maxAttempts());
        int requeued = store.requeueStale(staleBefore, current.maxAttempts());
        if (metrics != null) {
            metrics.requeued(requeued);
        }

        runner.forgetHeldBack();
        Pass pass;
        // As startWaiting: one look at a time.
        roomLock.lock();
        try {
            pass = new Pass(current, now, instanceId.get(), handlers());
            considerQueue(pass, job -> true);
        } finally {
            roomLock.unlock();
        }
        store.prunePageCounts(pass.today.minusDays(PAGE_COUNT_RETENTION_DAYS));
        if (metrics != null) {
            metrics.observed(store.count(State.QUEUED), store.count(State.RUNNING));
        }
        Outcome reconciled = reconciler != null && reconciler.isResolvable() ? reconciler.get().reconcile() : new Outcome(0, 0);
        if (metrics != null) {
            metrics.cleanupOwed(reconciled.owed());
        }
        return new Result(failed, requeued, pass.claimed, pass.finished, pass.cancelled, reconciled.repaired(), reconciled.owed());
    }

    /**
     * {@link #consider} for the queued jobs that qualify, while there is room:
     * fresh jobs and those due for another attempt in turn, the fresh ones
     * round-robin across owners, the others the longest untried first.
     */
    private void considerQueue(Pass pass, Predicate<DocumentJob> qualifies) {
        if (pass.handlers.isEmpty() || pass.free <= 0 || runner.available() <= 0) {
            return;
        }
        Deque<DocumentJob> fresh = new ArrayDeque<>();
        List<DocumentJob> tried = new ArrayList<>();
        for (DocumentJob job : store.queuedRoundRobin(IDocumentJobStore.QUEUE_SCAN)) {
            if (job.attempts() == 0) {
                fresh.add(job);
            } else if (isDue(job, pass.now)) {
                tried.add(job);
            }
        }
        tried.sort(Comparator.comparing(DocumentJob::heartbeatAt, Comparator.nullsFirst(Comparator.naturalOrder())));
        Deque<DocumentJob> again = new ArrayDeque<>(tried);
        while (pass.free > 0 && runner.available() > 0 && !(fresh.isEmpty() && again.isEmpty())) {
            boolean retry = fresh.isEmpty() || !lastWasRetry && !again.isEmpty();
            DocumentJob job = (retry ? again : fresh).poll();
            if (qualifies.test(job)) {
                consider(job, pass);
            }
        }
    }

    /** Whether a queued job may be tried now: see {@link #RETRY_AFTER}. */
    private static boolean isDue(DocumentJob job, Instant now) {
        return job.attempts() == 0 || job.heartbeatAt() == null || !job.heartbeatAt().plus(RETRY_AFTER).isAfter(now);
    }

    /**
     * A run ended, or a minute is over: starts the next waiting jobs on this node
     * now, by the sweep's own order, limits and claim, instead of leaving the room
     * unused until the next sweep. It cannot spin: it runs once per ended run and
     * once a minute, and passes over the jobs this node put back in the queue since
     * its last sweep, and over those that need what a run since then could not
     * reach, so that neither holds up the others.
     * <p>
     * A job with an attempt behind it takes part once it is due
     * ({@link #RETRY_AFTER}). Were it left to the sweep, a steady stream of fresh
     * jobs could keep every place taken whenever a sweep looks. Never throws.
     *
     * @return how many jobs it claimed
     */
    int startWaiting() {
        if (stopping) {
            return 0;
        }
        // One look at a time: two runs that end together would both read the whole
        // queue and try the same jobs. The claim keeps the limits, except while MongoDB
        // has no place indexes: then the looks of one node at least do not both count
        // the same free place.
        roomLock.lock();
        try {
            Pass pass = new Pass(limits.get(), clock.instant(), instanceId.get(), handlers());
            considerQueue(pass, job -> !stopping && !runner.isParked(job.id()) && !runner.isHeldBack(job));
            return pass.claimed;
        } catch (RuntimeException e) {
            LOGGER.debugf("The next document job was not started at once; the next sweep starts it: %s", sanitize(e.getMessage()));
            return 0;
        } finally {
            roomLock.unlock();
        }
    }

    /**
     * Every node's own look at the queue, whoever holds the sweep. The job's claim
     * and the limits decide, as in {@link #startWaiting}, so nodes that look
     * together start each job once.
     */
    @Scheduled(every = "60s", delayed = "60s", identity = "document-job-queue-look", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void lookAtQueue() {
        OrgJobs.run("job:DocumentJobSweeper.lookAtQueue", () -> {
            startWaiting();
        });
    }

    /** The node goes down: what waits is for the other nodes. */
    void onShutdown(@Observes ShutdownEvent event) {
        stopping = true;
    }

    /**
     * Claims one queued job and hands it to the runner, if every limit allows it
     * now; cancels it when its root is gone or its user restricted; else leaves it
     * queued.
     */
    private void consider(DocumentJob job, Pass pass) {
        if (job.stages().isEmpty() || !pass.handlers.keySet().containsAll(job.stages())) {
            return;
        }
        String user = job.actingAs().userId();
        if (user != null && pass.runningPerUser.computeIfAbsent(user, u -> store.countForUser(u, State.RUNNING)) >= pass.limits
                .maxConcurrentPerUser()) {
            return;
        }
        String team = job.ownerScope() == OwnerScope.TEAM ? job.ownerKey() : null;
        int teamMax = team == null ? pass.limits.maxConcurrentPerTeam() : maxConcurrentForTeam(team, pass.limits.maxConcurrentPerTeam());
        if (team != null && pass.runningPerTeam.computeIfAbsent(team, t -> store.countForTeam(t, State.RUNNING)) >= teamMax) {
            return;
        }
        if (user != null && pass.pagesToday.computeIfAbsent(user, u -> store.pagesCharged(u, pass.today)) >= pass.runLimits
                .maxPagesPerUserPerDay()) {
            // Stays queued until tomorrow (UTC); it continues after its stored windows.
            return;
        }
        Allowance allowance = service.allowance(job);
        if (allowance == Allowance.ROOT_GONE || allowance == Allowance.RESTRICTED) {
            if (service.cancelFor(job, allowance)) {
                pass.cancelled++;
            }
            return;
        }
        if (allowance != Allowance.ALLOWED || !runner.tryAcquire()) {
            return;
        }
        Optional<DocumentJob> mine;
        try {
            // The counts above only save a claim that would fail. Another look, here or on
            // another node, may have claimed since: the store decides.
            mine = store.claim(job.id(), pass.me, clock.instant(), pass.limits.maxConcurrentPerUser(), teamMax);
        } catch (RuntimeException e) {
            runner.release();
            throw e;
        }
        if (mine.isEmpty()) {
            runner.release();
            // Another look was faster, so what was counted before is out of date.
            if (user != null) {
                pass.runningPerUser.remove(user);
            }
            if (team != null) {
                pass.runningPerTeam.remove(team);
            }
            return;
        }
        lastWasRetry = job.attempts() > 0;
        pass.claimed++;
        pass.free--;
        if (user != null) {
            pass.runningPerUser.merge(user, 1L, Long::sum);
        }
        if (team != null) {
            pass.runningPerTeam.merge(team, 1L, Long::sum);
        }
        if (runner.start(mine.get(), pass.me, pass.handlers)) {
            pass.finished++;
        }
    }

    /**
     * Starts one just-requested job on this node, on the runner's thread, if the
     * limits allow it now; otherwise the next sweep finds it. Never throws.
     */
    void onRequested(@Observes DocumentJobRequested requested) {
        if (requested == null || requested.jobId() == null) {
            return;
        }
        try {
            runner.launch(() -> nudge(requested.jobId()));
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not nudge document job %s; the next sweep starts it: %s", sanitize(requested.jobId()),
                    sanitize(e.getMessage()));
        }
    }

    /**
     * {@link #consider} for one queued job.
     *
     * @return whether this call claimed it
     */
    boolean nudge(String jobId) {
        try {
            Optional<DocumentJob> job = store.read(jobId);
            if (job.isEmpty() || job.get().state() != State.QUEUED) {
                return false;
            }
            roomLock.lock();
            try {
                Pass pass = new Pass(limits.get(), clock.instant(), instanceId.get(), handlers());
                if (pass.free <= 0 || pass.handlers.isEmpty() || !isDue(job.get(), pass.now)) {
                    return false;
                }
                consider(job.get(), pass);
                return pass.claimed > 0;
            } finally {
                roomLock.unlock();
            }
        } catch (RuntimeException e) {
            LOGGER.debugf("Document job %s was not started at once; the next sweep starts it: %s", sanitize(jobId), sanitize(e.getMessage()));
            return false;
        }
    }

    /** The stages this node can run now; none once it goes down. */
    private Map<Stage, DocumentJobStage> handlers() {
        Map<Stage, DocumentJobStage> byStage = new EnumMap<>(Stage.class);
        if (stopping) {
            return byStage;
        }
        for (DocumentJobStage stage : stages.get()) {
            if (stage.stage() != null && !stage.paused()) {
                byStage.putIfAbsent(stage.stage(), stage);
            }
        }
        return byStage;
    }

    /** The operator's per-team concurrency, lowered by the team's settings. */
    private int maxConcurrentForTeam(String teamOwnerKey, int operatorMax) {
        if (teamLibraryPolicy == null || !teamLibraryPolicy.isResolvable()) {
            return operatorMax;
        }
        try {
            return Math.min(operatorMax, teamLibraryPolicy.get().maxConcurrentJobs(teamOwnerKey, operatorMax));
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not read a team's job limit; the operator's applies: %s", e.getClass().getSimpleName());
            return operatorMax;
        }
    }
}
