/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentStoreException;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.index.DocumentIndexJobs;
import ai.labs.eddi.engine.documents.job.DocumentJob.ActingAs;
import ai.labs.eddi.engine.documents.job.DocumentJob.Stage;
import ai.labs.eddi.engine.documents.job.DocumentJob.State;
import ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Data;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Where the background reading of a large document stands, and the one way a
 * conversation asks for it: the stages {@code OUTLINE} and {@code STRUCTURE},
 * under {@link #configHash()}. Used by the card the forwarder sends, by the
 * document tools and by the structure endpoint, so all three describe the same
 * job in the same words.
 * <p>
 * <b>Callers check access first.</b> {@link #status} reads the jobs of a root
 * without asking whether the caller may read it; every caller has resolved the
 * root through the attachment store with the requesting conversation before.
 * <p>
 * <b>An index job reads the document too</b>, and stores the same text. So
 * while one is queued or running no reading job is asked for beside it, and its
 * pages count as read; once it has read every page, the document is ready,
 * whatever becomes of the index. Only an index job that ended before that
 * leaves the reading to a job of its own.
 * <p>
 * <b>A request re-runs a job that ended only when an outage ended it, or its
 * time limit after it had read a further part</b>
 * ({@link DocumentJobService#mayRunAgain}). {@link DocumentJobService#request}
 * puts a FAILED or CANCELLED job back in the queue; asked from a tool on every
 * call, that would run a failing document forever. So {@link #request}
 * otherwise returns a job that exists, in whatever state. What it looks at is
 * the job it would put back, the one for the current window size.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class DocumentProcessing {

    private static final Logger LOGGER = Logger.getLogger(DocumentProcessing.class);

    /** The stages a conversation asks for: enough to read and describe the file. */
    public static final List<Stage> STAGES = List.of(Stage.OUTLINE, Stage.STRUCTURE);

    /**
     * Why a job waits, and until when, once its user's pages for the day are used.
     */
    public static final String WAITS_FOR_DAILY_PAGES = "the pages one user may have processed per day are used up "
            + "(" + DocumentJobRunLimits.MAX_PAGES_PER_USER_PER_DAY + "), so it continues after midnight UTC";

    /** Why a {@linkplain DocumentJob#delayed() delayed} job waits, as a clause. */
    public static String delay(DocumentJob job) {
        return job.waitsFor() + "; it is tried again automatically";
    }

    /** Jobs with one of these stages are not the document's reading job. */
    public static final Set<Stage> NOT_READING = Set.copyOf(EnumSet.of(Stage.INDEX, Stage.SUMMARY));

    /**
     * Where a document's processing stands, in the words a model and a user read.
     */
    public enum Phase {
        /** No job exists. */
        NOT_STARTED, QUEUED, RUNNING, READY, PARTIAL, FAILED, CANCELLED,
        /**
         * No job could be looked up or requested; {@link Status#sentence()} says why.
         */
        UNAVAILABLE;

        /** Whether the job will not change any more without a new request. */
        public boolean terminal() {
            return this == READY || this == PARTIAL || this == FAILED || this == CANCELLED;
        }

        /** Whether the job ended without a result that can be read. */
        public boolean failed() {
            return this == FAILED || this == CANCELLED;
        }

        /** Whether the document's structure and text are there to read. */
        public boolean readable() {
            return this == READY || this == PARTIAL;
        }

        /** The lower-case name used in step data, events and REST. */
        public String label() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /**
     * Where one document's processing stands.
     *
     * @param phase
     *            the phase
     * @param pagesDone
     *            pages read so far
     * @param pagesTotal
     *            the document's pages; {@code null} while unknown
     * @param failedWindows
     *            the windows that could not be read ({@code w<first>-<last>})
     * @param sentence
     *            one sentence for a model or a user
     */
    public record Status(Phase phase, int pagesDone, Integer pagesTotal, List<String> failedWindows, String sentence) {

        public Status {
            failedWindows = failedWindows == null ? List.of() : List.copyOf(failedWindows);
        }

        static Status of(Phase phase, String sentence) {
            return new Status(phase, 0, null, List.of(), sentence);
        }
    }

    /**
     * What stands before {@link #ended} where it is the reason for something else.
     */
    public static final String ENDED = "reading it in the background ";

    private final Supplier<DocumentJobService> jobs;
    private final Supplier<IAttachmentStore> store;
    private final Supplier<Integer> windowPages;

    @Inject
    public DocumentProcessing(Instance<DocumentJobService> jobs, Instance<IAttachmentStore> store, DocumentSettings settings) {
        this(() -> jobs.isResolvable() ? jobs.get() : null, () -> store.isResolvable() ? store.get() : null, settings::windowPages);
    }

    /** Explicit collaborators (tests); a supplier may return {@code null}. */
    public DocumentProcessing(Supplier<DocumentJobService> jobs, Supplier<IAttachmentStore> store, Supplier<Integer> windowPages) {
        this.jobs = jobs;
        this.store = store;
        this.windowPages = windowPages;
    }

    /** Whether this server reads documents in the background at all. */
    public boolean available() {
        return jobs.get() != null && store.get() != null;
    }

    /**
     * Whether no reading starts for this user while their data may not be processed
     * (GDPR Art. 18). Unlike the other causes of {@link Phase#UNAVAILABLE}, asking
     * again does not help.
     */
    public boolean restricted(String userId) {
        DocumentJobService service = jobs.get();
        return service != null && service.processingRestricted(userId);
    }

    /**
     * The configuration the stages' outputs depend on: the window size, which
     * decides how the file is cut into parts. Never an agent's split — every agent
     * cuts the same parts into its own units.
     */
    public String configHash() {
        Integer pages = windowPages.get();
        return "structure-v1:window-pages=" + (pages != null && pages > 0 ? pages : 50);
    }

    /**
     * Where processing of {@code rootRef} stands: its newest reading job, or
     * {@link Phase#NOT_STARTED}. Never throws.
     */
    public Status status(String rootRef) {
        DocumentJobService service = jobs.get();
        if (service == null) {
            return Status.of(Phase.UNAVAILABLE, "background processing is not available on this server.");
        }
        try {
            return known(service, rootRef).orElseGet(() -> Status.of(Phase.NOT_STARTED, "not started yet."));
        } catch (RuntimeException e) {
            LOGGER.debugf("The processing status of a document could not be read: %s", sanitize(e.getMessage()));
            return Status.of(Phase.UNAVAILABLE, "the processing status could not be read.");
        }
    }

    /**
     * Asks for the document to be read in the background, as the user of
     * {@code conversationId}, unless a job for it exists — then that job's status
     * is the answer, unless {@link DocumentJobService#mayRunAgain} lets it run
     * again. Never throws.
     *
     * @param rootRef
     *            the root, already resolved through the store with
     *            {@code conversationId}
     * @param userId
     *            the conversation's user, whom the job counts against
     */
    public Status request(String rootRef, String conversationId, String userId) {
        DocumentJobService service = jobs.get();
        IAttachmentStore attachments = store.get();
        if (service == null || attachments == null) {
            return Status.of(Phase.UNAVAILABLE, "background processing is not available on this server.");
        }
        try {
            Optional<Status> existing = known(service, rootRef);
            DocumentJob judged = null;
            if (existing.isPresent()) {
                if (existing.get().phase().terminal() && !existing.get().phase().readable()) {
                    judged = job(service, rootRef).filter(service::mayRunAgain).orElse(null);
                }
                if (judged == null) {
                    return existing.get();
                }
            }
            OwnerRef owner = attachments.ownerOf(rootRef, conversationId);
            if (owner == null || owner.ownerKey() == null) {
                return Status.of(Phase.UNAVAILABLE, "the document could not be found.");
            }
            if (owner.scope() != null && owner.scope() != OwnerScope.CONVERSATION) {
                return Status.of(Phase.UNAVAILABLE, "background processing of a library document is not available in this version.");
            }
            var result = service.request(new DocumentJobService.Request(owner.scope(), owner.ownerKey(), rootRef, STAGES, configHash(),
                    new ActingAs(userId, List.of(), null), userId, judged));
            if (!result.accepted()) {
                return Status.of(Phase.UNAVAILABLE, result.message() != null ? result.message() : "processing could not be started.");
            }
            return statusOf(result.job(), result.job().progress(), service);
        } catch (AttachmentStoreException | RuntimeException e) {
            LOGGER.debugf("Processing of a document could not be requested: %s", sanitize(e.getMessage()));
            return Status.of(Phase.UNAVAILABLE, "processing could not be started.");
        }
    }

    /**
     * How the reading job of {@code rootRef} ended when it brought no result
     * ({@code failed: <reason>}), else {@code null}. Unlike
     * {@link Status#sentence()}, it says nothing about another try: for a caller
     * that reports the job and does not ask for one. Never throws.
     */
    public String ended(String rootRef) {
        DocumentJobService service = jobs.get();
        if (service == null) {
            return null;
        }
        try {
            // One read of the job: a second one can find it reopened and ended otherwise.
            DocumentJob job = job(service, rootRef).orElse(null);
            Phase phase = job != null ? statusOf(job).phase() : null;
            if (phase == null || !phase.failed()) {
                return null;
            }
            String how = phase == Phase.FAILED ? "failed" : "stopped";
            return job.reason() != null ? how + ": " + job.reason() : how + ".";
        } catch (RuntimeException e) {
            LOGGER.debugf("How the processing of a document ended could not be read: %s", sanitize(e.getMessage()));
            return null;
        }
    }

    /**
     * One row of {@link MemoryKeys#ATTACHMENTS_PROCESSING}: the document, its file
     * name, and where its processing stands.
     */
    public static Map<String, Object> row(String rootRef, String fileName, Status status) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("storageRef", rootRef);
        row.put("fileName", fileName);
        row.put("state", status.phase().label());
        row.put("pagesDone", status.pagesDone());
        if (status.pagesTotal() != null) {
            row.put("pagesTotal", status.pagesTotal());
        }
        return row;
    }

    /**
     * Adds rows to the step's {@link MemoryKeys#ATTACHMENTS_PROCESSING}, keyed by
     * document: a row replaces an earlier row of the same step for the same
     * document. Non-public.
     */
    public static void recordRows(IWritableConversationStep step, Map<String, Map<String, Object>> rows) {
        if (step == null || rows == null || rows.isEmpty()) {
            return;
        }
        Map<String, Object> merged = new LinkedHashMap<>();
        IData<List<?>> existing = step.getData(MemoryKeys.ATTACHMENTS_PROCESSING.key());
        if (existing != null && existing.getResult() != null) {
            for (Object row : existing.getResult()) {
                if (row instanceof Map<?, ?> map && map.get("storageRef") instanceof String ref) {
                    merged.put(ref, row);
                }
            }
        }
        merged.putAll(rows);
        Data<List<Object>> data = new Data<>(MemoryKeys.ATTACHMENTS_PROCESSING.key(), new ArrayList<>(merged.values()));
        data.setPublic(false);
        step.storeData(data);
    }

    /**
     * Where the document stands by the jobs that exist, or empty when none of them
     * reads it or has read it.
     */
    private Optional<Status> known(DocumentJobService service, String rootRef) {
        Optional<DocumentJob> reading = job(service, rootRef);
        if (reading.isPresent() && (reading.get().state() == State.READY || reading.get().state() == State.PARTIAL)) {
            return reading.map(DocumentProcessing::statusOf);
        }
        Optional<DocumentJob> indexing = indexing(service, rootRef);
        if (indexing.isPresent() && readEveryPage(indexing.get().progress())) {
            var progress = indexing.get().progress();
            return Optional.of(new Status(progress.failedWindows().isEmpty() ? Phase.READY : Phase.PARTIAL, progress.pagesDone(),
                    progress.pagesTotal(), progress.failedWindows(), readSentence(progress.failedWindows().size())));
        }
        if (reading.isEmpty()) {
            return indexing.filter(job -> !job.state().terminal()).map(job -> statusOf(job, job.progress(), service));
        }
        boolean readingEnded = reading.get().state().terminal();
        if (indexing.isEmpty() || readingEnded && indexing.get().state().terminal()) {
            return reading.map(job -> statusOf(job, job.progress(), service));
        }
        // Both read the same windows: the document stands where the further one is,
        // and an index job at work answers for a reading job that ended.
        DocumentJob active = readingEnded || reading.get().state() == State.QUEUED && indexing.get().state() == State.RUNNING
                ? indexing.get()
                : reading.get();
        DocumentJob further = indexing.get().progress().pagesDone() > reading.get().progress().pagesDone() ? indexing.get() : reading.get();
        return Optional.of(statusOf(active, further.progress(), service));
    }

    private static boolean readEveryPage(DocumentJob.Progress progress) {
        return progress.pagesTotal() != null && progress.pagesTotal() > 0 && progress.pagesDone() >= progress.pagesTotal();
    }

    /**
     * Of the root's index jobs that cut the document into the windows a reading job
     * would: one that read every page, else one at work, else the one that read
     * most.
     */
    private Optional<DocumentJob> indexing(DocumentJobService service, String rootRef) {
        if (rootRef == null || rootRef.isBlank()) {
            return Optional.empty();
        }
        String windows = configHash();
        return service.statusOfRootWithout(rootRef, Set.of(Stage.SUMMARY)).stream()
                .filter(job -> DocumentIndexJobs.isIndexJob(job) && DocumentIndexJobs.readsWindowsOf(job.configHash(), windows))
                .max(Comparator.comparing((DocumentJob job) -> readEveryPage(job.progress()))
                        .thenComparing(job -> !job.state().terminal())
                        .thenComparingInt(job -> job.progress().pagesDone()));
    }

    /**
     * The job of the root that reads its structure: the newest when it has read the
     * document, else the one a request would put back in the queue (the current
     * {@link #configHash}), else the newest. An older window size's job must not
     * answer for the current one's, or a job that failed for good would be started
     * again because another one met an outage.
     */
    private Optional<DocumentJob> job(DocumentJobService service, String rootRef) {
        if (rootRef == null || rootRef.isBlank()) {
            return Optional.empty();
        }
        // An index or summary job reads the structure too, but its failure is its own,
        // never the document's: it never stands for the reading job.
        List<DocumentJob> reading = service.statusOfRootWithout(rootRef, NOT_READING).stream()
                .filter(job -> job.stages().contains(Stage.STRUCTURE)).toList();
        if (reading.isEmpty() || reading.getFirst().state() == State.READY || reading.getFirst().state() == State.PARTIAL) {
            return reading.stream().findFirst();
        }
        String current = configHash();
        return reading.stream().filter(job -> current.equals(job.configHash())).findFirst().or(() -> Optional.of(reading.getFirst()));
    }

    /** A job's status, naming a daily limit it waits for. */
    private static Status statusOf(DocumentJob job, DocumentJob.Progress progress, DocumentJobService service) {
        Status status = statusOf(job, progress);
        if (!service.waitsForDailyPages(job)) {
            return status;
        }
        String pages = status.pagesDone() > 0 ? pages(status.pagesDone(), status.pagesTotal()) + "; " : "";
        return new Status(status.phase(), status.pagesDone(), status.pagesTotal(), status.failedWindows(),
                "queued: " + pages + WAITS_FOR_DAILY_PAGES + ".");
    }

    private static String pages(int done, Integer total) {
        return total != null ? done + " of " + total + " pages read" : done + " pages read";
    }

    private static String readSentence(int failedWindows) {
        return failedWindows == 0
                ? "ready: every page has been read."
                : "ready, with gaps: " + failedWindows + " window(s) of pages could not be read; the rest can be read.";
    }

    /** A job's status in one sentence. */
    static Status statusOf(DocumentJob job) {
        return statusOf(job, job.progress());
    }

    private static Status statusOf(DocumentJob job, DocumentJob.Progress progress) {
        Integer total = progress.pagesTotal();
        int done = Math.max(0, progress.pagesDone());
        Phase phase = switch (job.state()) {
            case QUEUED -> Phase.QUEUED;
            case RUNNING -> Phase.RUNNING;
            case READY -> Phase.READY;
            case PARTIAL -> Phase.PARTIAL;
            case FAILED -> Phase.FAILED;
            case CANCELLED -> Phase.CANCELLED;
        };
        String sentence = switch (phase) {
            case QUEUED -> job.delayed()
                    ? "queued, delayed: " + delay(job) + "."
                    : "queued: it is read in the background and will be ready in a while.";
            case RUNNING -> "being read in the background: " + pages(done, total) + ".";
            case READY -> readSentence(0);
            case PARTIAL -> readSentence(progress.failedWindows().size());
            case FAILED -> "failed" + (job.reason() != null ? ": " + job.reason() : ".") + DocumentJobService.whenRunAgain(job);
            case CANCELLED -> "stopped" + (job.reason() != null ? ": " + job.reason() : ".");
            default -> phase.label() + ".";
        };
        return new Status(phase, done, total, progress.failedWindows(), sentence);
    }
}
