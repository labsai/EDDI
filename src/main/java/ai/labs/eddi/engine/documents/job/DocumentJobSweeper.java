/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.attachments.TeamLibraryPolicy;
import ai.labs.eddi.engine.cluster.NodeIdentity;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.job.DocumentJob.Progress;
import ai.labs.eddi.engine.documents.job.DocumentJob.Stage;
import ai.labs.eddi.engine.documents.job.DocumentJob.State;
import ai.labs.eddi.engine.documents.job.DocumentJobService.Allowance;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Instant;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
 * {@code .max-concurrent-per-team}, and a job one of whose stages no
 * {@link DocumentJobStage} bean implements; a job whose root is gone or whose
 * user is restricted is cancelled instead;</li>
 * <li>hands each claimed job to the runner, and records the queue's size in the
 * gauges.</li>
 * </ol>
 * <p>
 * <b>The runner of this release runs the stages inline</b>, on the sweeping
 * thread: no stage does real work yet. The background runner — one virtual
 * thread per job under a per-node semaphore — replaces {@link #runClaimed}.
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
    private final Clock clock;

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
     *            claimed jobs that ended in this pass
     * @param cancelled
     *            queued jobs cancelled because their root was gone or their user
     *            restricted
     */
    public record Result(int failed, int requeued, int claimed, int finished, int cancelled) {

        public boolean isEmpty() {
            return failed == 0 && requeued == 0 && claimed == 0 && finished == 0 && cancelled == 0;
        }
    }

    /**
     * A team's own settings, which may lower its concurrency; {@code null} outside
     * CDI (tests).
     */
    @Inject
    Instance<TeamLibraryPolicy> teamLibraryPolicy;

    @Inject
    public DocumentJobSweeper(IDocumentJobStore store, DocumentJobService service, DocumentSettings settings, DocumentJobMetrics metrics,
            NodeIdentity node, Instance<DocumentJobStage> stageBeans) {
        this(store, service, settings::jobLimits, metrics, () -> node.nodeId() + "/" + node.bootId(), () -> stageBeans.stream().toList(),
                Clock.systemUTC());
    }

    /** Explicit collaborators (tests). */
    public DocumentJobSweeper(IDocumentJobStore store, DocumentJobService service, Supplier<DocumentJobLimits> limits,
            DocumentJobMetrics metrics, Supplier<String> instanceId, Supplier<List<DocumentJobStage>> stages, Clock clock) {
        this.store = store;
        this.service = service;
        this.limits = limits;
        this.metrics = metrics;
        this.instanceId = instanceId;
        this.stages = stages;
        this.clock = clock;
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

        Map<Stage, DocumentJobStage> handlers = handlers();
        String me = instanceId.get();
        int claimed = 0;
        int finished = 0;
        int cancelled = 0;
        long free = current.maxConcurrent() - store.countRunningOn(me);
        if (free > 0 && !handlers.isEmpty()) {
            Map<String, Long> runningPerUser = new HashMap<>();
            Map<String, Long> runningPerTeam = new HashMap<>();
            for (DocumentJob job : store.queuedRoundRobin(IDocumentJobStore.QUEUE_SCAN)) {
                if (free <= 0) {
                    break;
                }
                if (job.stages().isEmpty() || !handlers.keySet().containsAll(job.stages())) {
                    continue;
                }
                String user = job.actingAs().userId();
                if (user != null && runningPerUser.computeIfAbsent(user, u -> store.countForUser(u, State.RUNNING)) >= current
                        .maxConcurrentPerUser()) {
                    continue;
                }
                String team = job.ownerScope() == OwnerScope.TEAM ? job.ownerKey() : null;
                if (team != null && runningPerTeam.computeIfAbsent(team, t -> store.countForTeam(t, State.RUNNING)) >= maxConcurrentForTeam(team,
                        current.maxConcurrentPerTeam())) {
                    continue;
                }
                Allowance allowance = service.allowance(job);
                if (allowance == Allowance.ROOT_GONE || allowance == Allowance.RESTRICTED) {
                    if (service.cancelFor(job, allowance)) {
                        cancelled++;
                    }
                    continue;
                }
                if (allowance != Allowance.ALLOWED) {
                    continue;
                }
                var mine = store.claim(job.id(), me, clock.instant());
                if (mine.isEmpty()) {
                    continue;
                }
                claimed++;
                free--;
                if (user != null) {
                    runningPerUser.merge(user, 1L, Long::sum);
                }
                if (team != null) {
                    runningPerTeam.merge(team, 1L, Long::sum);
                }
                if (runClaimed(mine.get(), me, handlers)) {
                    finished++;
                }
            }
        }
        if (metrics != null) {
            metrics.observed(store.count(State.QUEUED), store.count(State.RUNNING));
        }
        return new Result(failed, requeued, claimed, finished, cancelled);
    }

    private Map<Stage, DocumentJobStage> handlers() {
        Map<Stage, DocumentJobStage> byStage = new EnumMap<>(Stage.class);
        for (DocumentJobStage stage : stages.get()) {
            if (stage.stage() != null) {
                byStage.putIfAbsent(stage.stage(), stage);
            }
        }
        return byStage;
    }

    /**
     * Runs a claimed job's stages in order and ends it: READY, PARTIAL when windows
     * failed, FAILED when a stage threw. Stops without a write as soon as a
     * heartbeat says so.
     *
     * @return whether the job ended in this call
     */
    boolean runClaimed(DocumentJob claimed, String me, Map<Stage, DocumentJobStage> handlers) {
        StageContext context = new StageContext(claimed, me);
        for (Stage stage : claimed.stages()) {
            if (context.stopped()) {
                return false;
            }
            try {
                Progress after = handlers.get(stage).run(context);
                if (after != null) {
                    context.progress = after;
                }
            } catch (Exception e) {
                LOGGER.warnf("The %s stage of document job %s failed: %s", stage, sanitize(claimed.id()), sanitize(e.getMessage()));
                return !context.stopped()
                        && service.finish(claimed, me, State.FAILED, context.progress,
                                "The " + stage.name().toLowerCase(Locale.ROOT) + " stage failed.");
            }
        }
        if (context.stopped()) {
            return false;
        }
        State terminal = context.progress.failedWindows().isEmpty() ? State.READY : State.PARTIAL;
        return service.finish(claimed, me, terminal, context.progress, null);
    }

    private final class StageContext implements DocumentJobStage.Context {

        private final DocumentJob job;
        private final String me;
        private Progress progress;
        private boolean stopped;

        StageContext(DocumentJob job, String me) {
            this.job = job;
            this.me = me;
            this.progress = job.progress();
        }

        @Override
        public DocumentJob job() {
            return job;
        }

        @Override
        public Progress progress() {
            return progress;
        }

        @Override
        public boolean heartbeat(Progress update) {
            if (stopped) {
                return false;
            }
            Progress next = update == null ? progress : update;
            if (!service.heartbeat(job, me, next)) {
                stopped = true;
                return false;
            }
            progress = next;
            return true;
        }

        @Override
        public boolean stopped() {
            return stopped;
        }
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
