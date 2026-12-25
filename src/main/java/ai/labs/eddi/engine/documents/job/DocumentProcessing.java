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
import ai.labs.eddi.engine.documents.job.DocumentJob.ActingAs;
import ai.labs.eddi.engine.documents.job.DocumentJob.Stage;
import ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Data;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.ArrayList;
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
 * <b>A request never re-runs a job that ended.</b>
 * {@link DocumentJobService#request} puts a FAILED or CANCELLED job back in the
 * queue; asked from a tool on every call, that would run a failing document
 * forever. So {@link #request} returns a job that exists, in whatever state,
 * and only a root with no job is requested.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class DocumentProcessing {

    private static final Logger LOGGER = Logger.getLogger(DocumentProcessing.class);

    /** The stages a conversation asks for: enough to read and describe the file. */
    public static final List<Stage> STAGES = List.of(Stage.OUTLINE, Stage.STRUCTURE);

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
            return job(service, rootRef).map(DocumentProcessing::statusOf)
                    .orElseGet(() -> Status.of(Phase.NOT_STARTED, "not started yet."));
        } catch (RuntimeException e) {
            LOGGER.debugf("The processing status of a document could not be read: %s", sanitize(e.getMessage()));
            return Status.of(Phase.UNAVAILABLE, "the processing status could not be read.");
        }
    }

    /**
     * Asks for the document to be read in the background, as the user of
     * {@code conversationId}, unless a job for it exists — then that job's status
     * is the answer, whatever its state. Never throws.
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
            Optional<DocumentJob> existing = job(service, rootRef);
            if (existing.isPresent()) {
                return statusOf(existing.get());
            }
            OwnerRef owner = attachments.ownerOf(rootRef, conversationId);
            if (owner == null || owner.ownerKey() == null) {
                return Status.of(Phase.UNAVAILABLE, "the document could not be found.");
            }
            if (owner.scope() != null && owner.scope() != OwnerScope.CONVERSATION) {
                return Status.of(Phase.UNAVAILABLE, "background processing of a library document is not available in this version.");
            }
            var result = service.request(new DocumentJobService.Request(owner.scope(), owner.ownerKey(), rootRef, STAGES, configHash(),
                    new ActingAs(userId, List.of(), null), userId));
            if (!result.accepted()) {
                return Status.of(Phase.UNAVAILABLE, result.message() != null ? result.message() : "processing could not be started.");
            }
            return statusOf(result.job());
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

    /** The newest job of the root that reads its structure. */
    private Optional<DocumentJob> job(DocumentJobService service, String rootRef) {
        if (rootRef == null || rootRef.isBlank()) {
            return Optional.empty();
        }
        // An index or summary job reads the structure too, but its failure is its own,
        // never the document's: it never stands for the reading job.
        return service.statusOfRootWithout(rootRef, NOT_READING).stream().filter(job -> job.stages().contains(Stage.STRUCTURE)).findFirst();
    }

    /** A job's status in one sentence. */
    static Status statusOf(DocumentJob job) {
        var progress = job.progress();
        Integer total = progress.pagesTotal();
        int done = Math.max(0, progress.pagesDone());
        String pages = total != null ? done + " of " + total + " pages read" : done + " pages read";
        Phase phase = switch (job.state()) {
            case QUEUED -> Phase.QUEUED;
            case RUNNING -> Phase.RUNNING;
            case READY -> Phase.READY;
            case PARTIAL -> Phase.PARTIAL;
            case FAILED -> Phase.FAILED;
            case CANCELLED -> Phase.CANCELLED;
        };
        String sentence = switch (phase) {
            case QUEUED -> "queued: it is read in the background and will be ready in a while.";
            case RUNNING -> "being read in the background: " + pages + ".";
            case READY -> "ready: every page has been read.";
            case PARTIAL -> "ready, with gaps: " + progress.failedWindows().size()
                    + " window(s) of pages could not be read; the rest can be read.";
            case FAILED -> "failed" + (job.reason() != null ? ": " + job.reason() : ".");
            case CANCELLED -> "stopped" + (job.reason() != null ? ": " + job.reason() : ".");
            default -> phase.label() + ".";
        };
        return new Status(phase, done, total, progress.failedWindows(), sentence);
    }
}
