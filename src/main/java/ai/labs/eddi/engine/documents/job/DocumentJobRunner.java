/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.DocumentWorkDir;
import ai.labs.eddi.engine.documents.DocumentWorkDir.BudgetExceeded;
import ai.labs.eddi.engine.documents.DocumentWorkDir.WorkFile;
import ai.labs.eddi.engine.documents.index.DocumentIndexJobs;
import ai.labs.eddi.engine.documents.job.DocumentJob.Progress;
import ai.labs.eddi.engine.documents.job.DocumentJob.Stage;
import ai.labs.eddi.engine.documents.job.DocumentJob.State;
import ai.labs.eddi.engine.documents.job.DocumentJobService.Check;
import ai.labs.eddi.engine.documents.job.DocumentJobStage.Postponed.Outage;
import ai.labs.eddi.engine.documents.job.DocumentJobStage.Postponed;
import ai.labs.eddi.engine.documents.job.DocumentJobStage.Refused;
import ai.labs.eddi.engine.org.OrgPropagation;
import ai.labs.eddi.modules.ingestion.extract.ExtractionLimits;
import ai.labs.eddi.modules.ingestion.extract.PdfWindowReader;
import ai.labs.eddi.modules.rag.RagFailures;
import io.micrometer.core.instrument.Timer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Runs the document jobs this node claimed: <b>one virtual thread per job</b>,
 * under a per-node {@link Semaphore} of
 * {@code eddi.documents.processing.max-concurrent} permits — its own, not the
 * one RAG crawls run under, so neither starves the other.
 * <p>
 * A run executes the job's stages in order. Each stage works in windows of
 * pages and heartbeats after each one; a heartbeat that fails (the job was
 * cancelled, re-queued and claimed elsewhere, its root deleted, its user
 * restricted) stops the run without another write. A stage ends the run in one
 * of four ways:
 * <ul>
 * <li>it returns — the next stage starts, and after the last one the job is
 * READY, or PARTIAL when windows failed;</li>
 * <li>it throws {@link Postponed} — the job goes back to the queue with its
 * progress, and a later claim continues after the windows already stored (the
 * user's pages for the day, the work directory's space, a store that cannot be
 * reached);</li>
 * <li>it throws {@link Refused} — the job ends FAILED with the refusal's
 * message, which names the limit;</li>
 * <li>it throws anything else — a failure of the document store is judged by
 * {@link StoreFailure}: one that may pass postpones the job like
 * {@link Postponed}, any other ends it FAILED with what happened. Everything
 * else ends it FAILED, "The … stage failed."</li>
 * </ul>
 * <p>
 * <b>A check that could not be made</b> (whether the job may still run, whether
 * the run still holds it) also stops the stage, and nothing more is stored; but
 * the job is then postponed like any other that met an outage. When even that
 * cannot be written, because the job store is what is down, it is owed and
 * tried again every {@link #OWED_WRITE_RETRY}.
 * <p>
 * The root is copied into this node's work directory at most once per run, on
 * the first stage that asks for the file, and deleted when the run ends. PDFBox
 * reads it a window at a time, on the job's own thread, which is where the
 * decode budget is armed. Crash recovery rests on the job record, not on this
 * class: a node that dies stops heartbeating, the sweeper re-queues the job and
 * the next run skips the windows whose outputs exist.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class DocumentJobRunner {

    private static final String NOT_CHECKED = "it could not be checked whether the job may still run";

    private static final Logger LOGGER = Logger.getLogger(DocumentJobRunner.class);

    /** How long a run waits for room in the work directory before it postpones. */
    static final Duration WORK_DIR_WAIT = Duration.ofSeconds(5);

    /** How long after a failed try a job's owed state is written again. */
    static final Duration OWED_WRITE_RETRY = Duration.ofSeconds(15);
    /** How long a job's state is owed before it is left to the staleness rule. */
    static final Duration OWED_WRITE_LIMIT = Duration.ofDays(1);

    private final DocumentJobService service;
    private final IDocumentJobStore store;
    private final Supplier<IAttachmentStore> attachments;
    private final DocumentWorkDir workDir;
    private final Supplier<DocumentJobRunLimits> runLimits;
    private final Supplier<Integer> windowPages;
    private final Supplier<Duration> windowDeadline;
    private final Supplier<Long> maxPartBytes;
    private final DocumentJobMetrics metrics;
    private final Executor launcher;
    /** The launcher without the org binding of the run that ended. */
    private final Executor unboundLauncher;
    private final Semaphore permits;
    private final Clock clock;
    /** How long a run waits for room in the work directory; tests shorten it. */
    Duration workDirWait = WORK_DIR_WAIT;
    /** Runs a task later, on a thread of its own; tests run it themselves. */
    BiConsumer<Duration, Runnable> later = DocumentJobRunner::runLater;

    /** Told when a run made room for another job; null: nobody waits for that. */
    private volatile Runnable onRoom;

    /**
     * Jobs this node put back in the queue, and when: a look for the next job
     * passes over them until the next sweep, or it would claim them again at once,
     * in a loop, and use up their attempts within seconds.
     */
    private final Map<String, Instant> parked = new ConcurrentHashMap<>();

    /**
     * What a run on this node could not reach, and when: a document index by its
     * reference, or {@link #EVERY_JOB}. A look for the next job passes over the
     * jobs that need it until the next sweep; the others go on.
     */
    private final Map<String, Instant> unreachable = new ConcurrentHashMap<>();

    /** {@link #unreachable}: every job needs it. */
    private static final String EVERY_JOB = "*";

    /** How a run left its job. */
    private enum Outcome {
        /** READY, PARTIAL or FAILED, written by this run. */
        ENDED,
        /**
         * FAILED, for a reason no stage foresaw and that no index explains. The next
         * job may meet it too, so this run starts none.
         */
        BROKEN,
        /** Back in the queue by this run, to wait for a limit of its own. */
        PARKED,
        /**
         * Back in the queue by this run, with an attempt used up: something it needs
         * could not be reached.
         */
        POSTPONED,
        /** The claim was lost or the job cancelled: nothing was written. */
        STOPPED
    }

    @Inject
    public DocumentJobRunner(DocumentJobService service, IDocumentJobStore store, Instance<IAttachmentStore> attachments,
            DocumentWorkDir workDir, DocumentSettings settings, DocumentJobMetrics metrics) {
        this(service, store, attachments::get, workDir, settings::jobRunLimits, settings::windowPages, settings::windowDeadline,
                settings::attachmentMaxSizeBytes, metrics,
                task -> Thread.ofVirtual().name("document-job").start(task), settings.jobLimits().maxConcurrent(), Clock.systemUTC());
    }

    /**
     * Explicit collaborators (tests).
     *
     * @param launcher
     *            starts a run; {@code Runnable::run} runs it on the caller's thread
     * @param permits
     *            jobs this node runs at once
     */
    public DocumentJobRunner(DocumentJobService service, IDocumentJobStore store, Supplier<IAttachmentStore> attachments,
            DocumentWorkDir workDir, Supplier<DocumentJobRunLimits> runLimits, Supplier<Integer> windowPages,
            Supplier<Duration> windowDeadline, Supplier<Long> maxPartBytes, DocumentJobMetrics metrics, Executor launcher, int permits,
            Clock clock) {
        this.service = service;
        this.store = store;
        this.attachments = attachments;
        this.workDir = workDir;
        this.runLimits = runLimits;
        this.windowPages = windowPages;
        this.windowDeadline = windowDeadline;
        this.maxPartBytes = maxPartBytes;
        this.metrics = metrics;
        // a run is handed to another thread: carry the org binding of whoever starts it
        this.launcher = OrgPropagation.wrap(launcher);
        this.unboundLauncher = launcher;
        this.permits = new Semaphore(Math.max(1, permits));
        this.clock = clock;
    }

    /**
     * A runner that runs every job on the caller's thread with no limit of its own
     * (the sweeper's limits still apply): for tests of what calls it.
     */
    static DocumentJobRunner inline(DocumentJobService service, IDocumentJobStore store, DocumentJobMetrics metrics, Clock clock) {
        return new DocumentJobRunner(service, store, () -> null, null, DocumentJobRunLimits::defaults,
                () -> PdfWindowReader.DEFAULT_WINDOW_PAGES, () -> PdfWindowReader.DEFAULT_WINDOW_DEADLINE,
                () -> DocumentSettings.DEFAULT_ATTACHMENT_MAX_SIZE_BYTES, metrics, Runnable::run,
                Integer.MAX_VALUE, clock);
    }

    /** Takes a permit for a job about to be claimed; false when all are in use. */
    public boolean tryAcquire() {
        return permits.tryAcquire();
    }

    /** Gives back a permit taken for a claim that failed. */
    public void release() {
        permits.release();
    }

    /**
     * Calls {@code onRoom}, on a thread of its own, after a run that gave its
     * permit back, except one that failed for a reason nobody foresaw. That look
     * passes over the jobs that would only meet what this run met: its own, when it
     * waits for a limit ({@link #isParked}), and those that need what it could not
     * reach ({@link #isHeldBack}); a queue handed through an outage uses up its
     * attempts within seconds. The next sweep tries again.
     */
    void whenRoom(Runnable onRoom) {
        this.onRoom = onRoom;
    }

    private void tellRoom() {
        Runnable look = onRoom;
        if (look == null) {
            return;
        }
        try {
            // Not under the ended job's org: the next job may belong to another one, as
            // the jobs a sweep starts do.
            unboundLauncher.execute(look);
        } catch (RuntimeException e) {
            LOGGER.debugf("The next document job was not looked for; the next sweep starts it: %s", sanitize(e.getMessage()));
        }
    }

    /**
     * Whether this node put {@code jobId} back in the queue, to wait for a limit,
     * since its last sweep — or, on a node that does not sweep, within a sweep's
     * interval.
     */
    boolean isParked(String jobId) {
        return isRecent(parked.get(jobId));
    }

    /**
     * Whether a run on this node could not reach something {@code job} needs too,
     * since its last sweep or, on a node that does not sweep, within a sweep's
     * interval.
     */
    boolean isHeldBack(DocumentJob job) {
        return isRecent(unreachable.get(EVERY_JOB))
                || DocumentIndexJobs.indexOf(job.configHash()).filter(index -> isRecent(unreachable.get(index.toString()))).isPresent();
    }

    private boolean isRecent(Instant at) {
        return at != null && !clock.instant().isAfter(at.plusSeconds(DocumentJobSchedules.SWEEP_INTERVAL_SECONDS));
    }

    /** Under the org binding of the run that asks for it. */
    private static void runLater(Duration delay, Runnable task) {
        OrgPropagation.wrap(run -> Thread.ofVirtual().name("document-job-state").start(run)).execute(() -> {
            try {
                Thread.sleep(delay);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            task.run();
        });
    }

    /** Before the permit is given back, so that the next look sees it. */
    private void holdBack(DocumentJob job, Outage outage) {
        if (outage == Outage.NONE) {
            return;
        }
        String what = outage == Outage.DOCUMENT_INDEX
                ? DocumentIndexJobs.indexOf(job.configHash()).map(Object::toString).orElse(EVERY_JOB)
                : EVERY_JOB;
        unreachable.values().removeIf(at -> !isRecent(at));
        unreachable.put(what, clock.instant());
    }

    /** A sweep looks at every waiting job again. */
    void forgetHeldBack() {
        parked.clear();
        unreachable.clear();
    }

    private void park(String jobId) {
        // A node that never holds the sweep forgets them by their age.
        parked.values().removeIf(at -> !isRecent(at));
        parked.put(jobId, clock.instant());
    }

    /** Permits free now. */
    public int available() {
        return permits.availablePermits();
    }

    /** The limits a run is held to now. */
    DocumentJobRunLimits runLimits() {
        return runLimits.get();
    }

    /** Runs {@code task} the way runs are run: on a virtual thread of its own. */
    void launch(Runnable task) {
        launcher.execute(task);
    }

    /**
     * Starts a job this node claimed, holding a permit taken by
     * {@link #tryAcquire}; the permit is released when the run ends, however it
     * ends.
     *
     * @return whether the job already ended when this returned (only with a
     *         launcher that runs on the caller's thread)
     */
    public boolean start(DocumentJob claimed, String instanceId, Map<Stage, DocumentJobStage> handlers) {
        AtomicBoolean ended = new AtomicBoolean();
        try {
            launcher.execute(() -> {
                boolean room = false;
                try {
                    Outcome outcome = runStages(claimed, instanceId, handlers);
                    ended.set(outcome == Outcome.ENDED || outcome == Outcome.BROKEN);
                    if (outcome == Outcome.PARKED || outcome == Outcome.POSTPONED) {
                        park(claimed.id()); // before the permit is given back
                    }
                    room = outcome != Outcome.BROKEN;
                } catch (Throwable t) {
                    // An Error (out of memory) included: the job is left to the staleness rule.
                    LOGGER.errorf("Document job %s stopped unexpectedly; it is retried after its heartbeat goes stale: %s",
                            sanitize(claimed.id()), sanitize(String.valueOf(t)));
                } finally {
                    permits.release();
                }
                if (room) {
                    tellRoom();
                }
            });
        } catch (RuntimeException e) {
            permits.release();
            LOGGER.warnf("Could not start document job %s; it is retried after its heartbeat goes stale: %s", sanitize(claimed.id()),
                    sanitize(e.getMessage()));
        }
        return ended.get();
    }

    /**
     * Runs a claimed job's stages in order and ends it. Stops without a write as
     * soon as a heartbeat says so.
     *
     * @return whether the job ended (READY, PARTIAL or FAILED) in this call
     */
    boolean run(DocumentJob claimed, String instanceId, Map<Stage, DocumentJobStage> handlers) {
        Outcome outcome = runStages(claimed, instanceId, handlers);
        return outcome == Outcome.ENDED || outcome == Outcome.BROKEN;
    }

    private Outcome runStages(DocumentJob claimed, String instanceId, Map<Stage, DocumentJobStage> handlers) {
        try (RunContext context = new RunContext(claimed, instanceId)) {
            for (Stage stage : claimed.stages()) {
                if (context.stopped()) {
                    return stopped(context);
                }
                context.stage = stage;
                Timer.Sample sample = metrics != null ? metrics.startTimer() : null;
                try {
                    Progress after = handlers.get(stage).run(context);
                    if (after != null) {
                        context.progress = after;
                    }
                } catch (Exception e) {
                    return context.stopped() ? stopped(context) : failed(context, stage, e);
                } finally {
                    if (sample != null) {
                        metrics.stageDone(sample, stage);
                    }
                }
            }
            if (context.stopped()) {
                return stopped(context);
            }
            return finish(context, context.progress.failedWindows().isEmpty() ? State.READY : State.PARTIAL, null);
        }
    }

    /**
     * A run told to stop: its claim is gone and nothing is written, unless only the
     * check could not be made.
     */
    private Outcome stopped(RunContext context) {
        if (context.unchecked == null) {
            return Outcome.STOPPED;
        }
        Postponed postponed = StoreFailure.of(context.unchecked, false).filter(failure -> failure.kind() == StoreFailure.Kind.UNREACHABLE)
                .map(StoreFailure::postponed).orElseGet(() -> new Postponed(NOT_CHECKED, true, NOT_CHECKED, Outage.NONE));
        return postponed(context, postponed);
    }

    /** What a stage's exception makes of the job. */
    private Outcome failed(RunContext context, Stage stage, Exception e) {
        DocumentJob claimed = context.job;
        if (e instanceof Postponed postponed) {
            return postponed(context, postponed);
        }
        if (e instanceof Refused refused) {
            LOGGER.infof("Document job %s was refused: %s", sanitize(claimed.id()), refused.getMessage());
            return finish(context, State.FAILED, refused.getMessage());
        }
        LOGGER.warnf("The %s stage of document job %s failed: %s", stage, sanitize(claimed.id()), sanitize(e.getMessage()));
        String what = "The " + stage.name().toLowerCase(Locale.ROOT) + " stage failed";
        Optional<StoreFailure> ofStore = StoreFailure.of(e, stage == Stage.INDEX);
        if (ofStore.isPresent()) {
            // This document's, not the next one's: the queue goes on.
            return ofStore.get().mayPass()
                    ? postponed(context, ofStore.get().postponed())
                    : finish(context, State.FAILED, what + ": " + ofStore.get().what() + ".");
        }
        String refused = stage == Stage.INDEX
                ? RagFailures.credentialsRefused(e).map(who -> ": " + who + "; an administrator has to correct them").orElse("")
                : "";
        Outcome outcome = finish(context, State.FAILED, what + refused + ".");
        if (stage == Stage.INDEX) {
            // Likely the index (a refused login), which its other jobs would meet too.
            holdBack(claimed, Outage.DOCUMENT_INDEX);
            return outcome;
        }
        return outcome == Outcome.ENDED ? Outcome.BROKEN : outcome;
    }

    private Outcome finish(RunContext context, State terminal, String reason) {
        DocumentJob claimed = context.job;
        Progress progress = context.progress;
        return write(claimed, () -> service.finish(claimed, context.instanceId, terminal, progress, reason)) ? Outcome.ENDED : Outcome.STOPPED;
    }

    /**
     * Writes how a run left its job; what the job store cannot take now is owed.
     *
     * @return whether it was written now
     */
    private boolean write(DocumentJob job, BooleanSupplier state) {
        try {
            return state.getAsBoolean();
        } catch (DocumentJobStoreException e) {
            LOGGER.warnf("The state of document job %s could not be written; it is tried again: %s", sanitize(job.id()), sanitize(e.getMessage()));
            Instant until = clock.instant().plus(OWED_WRITE_LIMIT);
            later.accept(OWED_WRITE_RETRY, () -> owed(job, state, until));
            return false;
        }
    }

    /**
     * An owed state is written only while the claim it was reached under is still
     * the job's last ({@link IDocumentJobStore#finish}), so it never lands on a
     * later run.
     */
    private void owed(DocumentJob job, BooleanSupplier state, Instant until) {
        try {
            LOGGER.infof("The owed state of document job %s was %s", sanitize(job.id()), state.getAsBoolean() ? "written" : "overtaken");
        } catch (DocumentJobStoreException e) {
            if (clock.instant().isBefore(until)) {
                later.accept(OWED_WRITE_RETRY, () -> owed(job, state, until));
            } else {
                LOGGER.warnf("The state of document job %s is given up: %s", sanitize(job.id()), sanitize(e.getMessage()));
            }
        }
    }

    /** Sends the job back to the queue, or fails it when it has no attempt left. */
    private Outcome postponed(RunContext context, Postponed postponed) {
        DocumentJob claimed = context.job;
        holdBack(claimed, postponed.outage());
        if (postponed.countsAsAttempt() && claimed.attempts() >= service.limits().maxAttempts()) {
            // Nothing else fails a queued job: a cause that never goes away ends here.
            LOGGER.warnf("Document job %s fails after its last attempt: %s", sanitize(claimed.id()), postponed.getMessage());
            String reason = postponed.outage() == Outage.NONE
                    ? "It was stopped after " + claimed.attempts() + " attempts (" + DocumentJobLimits.MAX_ATTEMPTS + "): " + postponed.lastReason()
                            + "."
                    : DocumentJob.outageReason(claimed.attempts(), postponed.lastReason());
            return finish(context, State.FAILED, reason);
        }
        LOGGER.infof("Document job %s waits: %s", sanitize(claimed.id()), postponed.getMessage());
        Progress progress = context.progress;
        write(claimed, () -> service.postpone(claimed, context.instanceId, progress, postponed.countsAsAttempt(), postponed.waitsFor()));
        return postponed.countsAsAttempt() ? Outcome.POSTPONED : Outcome.PARKED;
    }

    /** What a running stage sees; holds the run's copy of the file. */
    private final class RunContext implements DocumentJobStage.Context, AutoCloseable {

        private final DocumentJob job;
        private final String instanceId;
        private final Instant startedAt;
        private final DocumentJobRunLimits limits;
        private Progress progress;
        private boolean stopped;
        /** Why the run was stopped by a check that could not be made; else null. */
        private Throwable unchecked;
        private boolean progressed;
        /** The stage that runs now. */
        private Stage stage;
        private WorkFile file;
        private PdfWindowReader.Options reading;

        RunContext(DocumentJob job, String instanceId) {
            this.job = job;
            this.instanceId = instanceId;
            this.startedAt = clock.instant();
            this.limits = runLimits.get();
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
                if (unchecked != null && update != null) {
                    // Written with the postponement: what was spent since is not lost.
                    progress = update;
                }
                return false;
            }
            Progress next = update == null ? progress : update;
            Check check = service.beat(job, instanceId, next);
            if (check.yes() || check.failure() != null) {
                // Also when it could not be recorded: what was done, and spent, is not lost.
                progress = next;
            }
            return goOn(check);
        }

        /** Stops the run unless {@code check} says yes. */
        private boolean goOn(Check check) {
            if (!check.yes()) {
                stopped = true;
                unchecked = check.failure();
            }
            return check.yes();
        }

        @Override
        public boolean stopped() {
            return stopped;
        }

        @Override
        public boolean unchecked() {
            if (unchecked == null) {
                return false;
            }
            return service.claim(job, instanceId).yes();
        }

        @Override
        public DocumentJobRunLimits runLimits() {
            return limits;
        }

        @Override
        public IAttachmentStore attachments() {
            IAttachmentStore store = attachments.get();
            if (store == null) {
                throw new IllegalStateException("No attachment store");
            }
            return store;
        }

        @Override
        public String readingConversation() {
            if (job.ownerScope() != null && job.ownerScope() != OwnerScope.CONVERSATION) {
                throw new Refused("Background processing of a library document is not available in this version.");
            }
            return job.ownerKey();
        }

        @Override
        public Path pdf() throws Exception {
            if (file != null) {
                return file.path();
            }
            if (workDir == null) {
                throw new IllegalStateException("No work directory");
            }
            String conversation = readingConversation();
            IAttachmentStore store = attachments();
            long size = store.getMetadata(job.rootRef(), conversation).sizeBytes();
            long needed = Math.max(1, size) + reading().scratchBytes();
            if (needed > workDir.maxBytes()) {
                throw new Refused("This document needs " + megabytes(needed) + " MB of working disk space, more than the "
                        + megabytes(workDir.maxBytes()) + " MB this server allows (eddi.attachments.large.work-dir-max-bytes).");
            }
            try {
                file = workDir.materialize(store, job.rootRef(), conversation, needed, workDirWait);
            } catch (BudgetExceeded full) {
                throw new Postponed("the working disk space for large documents is in use (eddi.attachments.large.work-dir-max-bytes)");
            }
            return file.path();
        }

        @Override
        public PdfWindowReader.Options reading() {
            if (reading == null) {
                if (workDir == null) {
                    throw new IllegalStateException("No work directory");
                }
                // The whole read may take as long as the job may run
                // (eddi.documents.processing.max-job-minutes), not a turn's 10 minutes.
                reading = PdfWindowReader.Options.of(workDir.directory(), ExtractionLimits.defaults(), windowDeadline.get(),
                        limits.maxJobDuration());
            }
            return reading;
        }

        @Override
        public int windowPages() {
            Integer pages = windowPages.get();
            return pages != null && pages > 0 ? pages : PdfWindowReader.DEFAULT_WINDOW_PAGES;
        }

        @Override
        public void checkTime() {
            if (clock.instant().isAfter(startedAt.plus(limits.maxJobDuration()))) {
                throw new Refused(DocumentJob.timeReason(limits.maxJobDuration().toMinutes(), progressed, stage));
            }
        }

        @Override
        public void windowStored() {
            progressed = true;
        }

        /** The day the last charge was counted on. */
        private LocalDate chargedOn;

        @Override
        public boolean chargePages(int pages) {
            String user = job.actingAs().userId();
            if (user == null || pages <= 0) {
                return true;
            }
            LocalDate day = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC);
            if (!store.chargePages(user, day, pages, limits.maxPagesPerUserPerDay())) {
                return false;
            }
            // An erasure deletes the user's jobs and then the user's counts. A charge that
            // lands after the counts were deleted therefore finds its job gone here, and
            // is taken back (refundPages never creates a row), so an in-flight run cannot
            // bring an erased user's count back. One that lands before is deleted by the
            // erasure. The row may exist for the moment between charge and refund.
            chargedOn = day;
            if (!goOn(service.claim(job, instanceId))) {
                refundPages(pages);
                return false;
            }
            return true;
        }

        @Override
        public void refundPages(int pages) {
            String user = job.actingAs().userId();
            if (user == null || pages <= 0 || chargedOn == null) {
                return;
            }
            try {
                store.refundPages(user, chargedOn, pages);
            } catch (DocumentJobStoreException e) {
                LOGGER.warnf("Pages charged for document job %s could not be given back: %s", sanitize(job.id()), sanitize(e.getMessage()));
            }
        }

        @Override
        public boolean mayPublish() {
            if (stopped) {
                return false;
            }
            return goOn(service.publishable(job, instanceId));
        }

        @Override
        public long maxPartBytes() {
            Long bytes = maxPartBytes.get();
            return bytes != null && bytes > 0 ? bytes : DocumentSettings.DEFAULT_ATTACHMENT_MAX_SIZE_BYTES;
        }

        @Override
        public void close() {
            if (file != null) {
                file.close();
                file = null;
            }
        }
    }

    private static long megabytes(long bytes) {
        return Math.max(1, bytes / (1024 * 1024));
    }
}
