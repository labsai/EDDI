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
import ai.labs.eddi.engine.documents.job.DocumentJob.Progress;
import ai.labs.eddi.engine.documents.job.DocumentJob.Stage;
import ai.labs.eddi.engine.documents.job.DocumentJob.State;
import ai.labs.eddi.engine.documents.job.DocumentJobStage.Postponed;
import ai.labs.eddi.engine.documents.job.DocumentJobStage.Refused;
import ai.labs.eddi.engine.org.OrgPropagation;
import ai.labs.eddi.modules.ingestion.extract.ExtractionLimits;
import ai.labs.eddi.modules.ingestion.extract.PdfWindowReader;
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
import java.util.concurrent.Executor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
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
 * user's pages for the day, the work directory's space);</li>
 * <li>it throws {@link Refused} — the job ends FAILED with the refusal's
 * message, which names the limit;</li>
 * <li>it throws anything else — the job ends FAILED, "The … stage failed."</li>
 * </ul>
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

    private static final Logger LOGGER = Logger.getLogger(DocumentJobRunner.class);

    /** How long a run waits for room in the work directory before it postpones. */
    static final Duration WORK_DIR_WAIT = Duration.ofSeconds(5);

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
    private final Semaphore permits;
    private final Clock clock;
    /** How long a run waits for room in the work directory; tests shorten it. */
    Duration workDirWait = WORK_DIR_WAIT;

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
                try {
                    ended.set(run(claimed, instanceId, handlers));
                } catch (Throwable t) {
                    // An Error (out of memory) included: the job is left to the staleness rule.
                    LOGGER.errorf("Document job %s stopped unexpectedly; it is retried after its heartbeat goes stale: %s",
                            sanitize(claimed.id()), sanitize(String.valueOf(t)));
                } finally {
                    permits.release();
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
        try (RunContext context = new RunContext(claimed, instanceId)) {
            for (Stage stage : claimed.stages()) {
                if (context.stopped()) {
                    return false;
                }
                Timer.Sample sample = metrics != null ? metrics.startTimer() : null;
                try {
                    Progress after = handlers.get(stage).run(context);
                    if (after != null) {
                        context.progress = after;
                    }
                } catch (Postponed postponed) {
                    LOGGER.infof("Document job %s waits in the queue: %s", sanitize(claimed.id()), postponed.getMessage());
                    if (postponed.countsAsAttempt() && claimed.attempts() >= service.limits().maxAttempts()) {
                        // Nothing else fails a queued job: a cause that never goes away ends here.
                        return !context.stopped() && service.finish(claimed, instanceId, State.FAILED, context.progress,
                                "It could not continue after "
                                        + claimed.attempts()
                                        + " attempts (eddi.documents.processing.max-attempts): the attachment store could not be written.");
                    }
                    if (!context.stopped()) {
                        service.postpone(claimed, instanceId, context.progress, postponed.countsAsAttempt());
                    }
                    return false;
                } catch (Refused refused) {
                    LOGGER.infof("Document job %s was refused: %s", sanitize(claimed.id()), refused.getMessage());
                    return !context.stopped() && service.finish(claimed, instanceId, State.FAILED, context.progress, refused.getMessage());
                } catch (Exception e) {
                    LOGGER.warnf("The %s stage of document job %s failed: %s", stage, sanitize(claimed.id()), sanitize(e.getMessage()));
                    return !context.stopped() && service.finish(claimed, instanceId, State.FAILED, context.progress,
                            "The " + stage.name().toLowerCase(Locale.ROOT) + " stage failed.");
                } finally {
                    if (sample != null) {
                        metrics.stageDone(sample, stage);
                    }
                }
            }
            if (context.stopped()) {
                return false;
            }
            State terminal = context.progress.failedWindows().isEmpty() ? State.READY : State.PARTIAL;
            return service.finish(claimed, instanceId, terminal, context.progress, null);
        }
    }

    /** What a running stage sees; holds the run's copy of the file. */
    private final class RunContext implements DocumentJobStage.Context, AutoCloseable {

        private final DocumentJob job;
        private final String instanceId;
        private final Instant startedAt;
        private final DocumentJobRunLimits limits;
        private Progress progress;
        private boolean stopped;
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
                return false;
            }
            Progress next = update == null ? progress : update;
            if (!service.heartbeat(job, instanceId, next)) {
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
                throw new Refused("It ran longer than " + limits.maxJobDuration().toMinutes()
                        + " minutes (eddi.documents.processing.max-job-minutes); a new request continues where it stopped.");
            }
        }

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
            if (!service.holdsClaim(job, instanceId)) {
                store.refundPages(user, day, pages);
                stopped = true;
                return false;
            }
            return true;
        }

        @Override
        public boolean mayPublish() {
            if (stopped) {
                return false;
            }
            if (!service.mayPublish(job, instanceId)) {
                stopped = true;
                return false;
            }
            return true;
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
