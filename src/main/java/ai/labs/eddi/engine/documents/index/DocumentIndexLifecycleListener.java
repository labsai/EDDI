/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.index;

import ai.labs.eddi.engine.attachments.AttachmentOwnerChanged;
import ai.labs.eddi.engine.attachments.AttachmentRootDeleted;
import ai.labs.eddi.engine.documents.index.DocumentIndexDirectory.Index;
import ai.labs.eddi.engine.documents.index.DocumentIndexEligibility.Reference;
import ai.labs.eddi.engine.documents.job.DocumentJob;
import ai.labs.eddi.engine.documents.job.DocumentJob.Stage;
import ai.labs.eddi.engine.documents.job.IDocumentJobStore;
import ai.labs.eddi.engine.org.OrgPropagation;
import ai.labs.eddi.modules.rag.RagIngestionService;
import ai.labs.eddi.modules.rag.RagIngestionService.DeleteOutcome;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.interceptor.Interceptor;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Keeps a root's chunks in the document indexes in step with the root, by the
 * attachment store's events. <b>Chunks are always removed by
 * {@code documentId}</b> (the root's storage reference), never by
 * {@code sourceKey}: a filter built from the current owner key would miss
 * chunks written before a promotion.
 * <ul>
 * <li>{@link AttachmentRootDeleted}: the root's chunks are deleted from every
 * document index — every configuration listed as one
 * ({@link DocumentIndexDirectory#cached()}) and every index the root's own jobs
 * name. Only when every one confirmed the delete are the root's job records
 * deleted: until then they say that a cleanup is owed, so that one a stopped
 * node or an unreachable index left undone is found and finished by the
 * document job sweep ({@link #deletedRootCleanup}). An index that cannot delete
 * by metadata counts as confirmed: its chunks stay, which is logged, and no
 * later attempt could remove them.</li>
 * <li>{@link AttachmentOwnerChanged}: the root's chunks are deleted the same
 * way, and every index the root was indexed in is asked for again for the new
 * owner — re-keying by re-indexing, which is correct for every vector store.
 * Until that job is READY, search for the root is lexical and says so. In this
 * version a job cannot read a library document, so a root saved to a personal
 * or team library, or moved between libraries, is not re-indexed and stays
 * lexical.</li>
 * </ul>
 * A soft removal from a library announces nothing and deletes nothing here: the
 * store hides the document from every conversation until it is restored, and
 * the purge that ends its grace period announces the deletion.
 * <p>
 * Observers must not throw. A delete that could not be made — the root's lease
 * held past the wait, typically by an index job that stops at its next
 * heartbeat, or an index that could not be listed, read or reached — is retried
 * in the background, a few times; after that, only a deleted root's is tried
 * again, by the sweep.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class DocumentIndexLifecycleListener {

    private static final Logger LOGGER = Logger.getLogger(DocumentIndexLifecycleListener.class);

    /** How many times a busy delete is tried again. */
    static final int RETRIES = 5;

    /** The wait before each retry. */
    static final Duration RETRY_DELAY = Duration.ofSeconds(30);

    /**
     * The most jobs of a moved root read for the indexes it was indexed in. A
     * deleted root's are read whole, because their records go afterwards.
     */
    static final int MAX_JOBS = 50;

    private final DocumentIndexDirectory directory;
    private final RagIngestionService ingestion;
    private final IDocumentJobStore jobs;
    private final DocumentIndexing indexing;
    private final Executor retries;
    private final Duration retryDelay;

    @Inject
    public DocumentIndexLifecycleListener(DocumentIndexDirectory directory, RagIngestionService ingestion, IDocumentJobStore jobs,
            DocumentIndexing indexing) {
        this(directory, ingestion, jobs, indexing, task -> Thread.ofVirtual().name("document-index-delete").start(task), RETRY_DELAY);
    }

    /** Explicit retry executor and delay (tests). */
    public DocumentIndexLifecycleListener(DocumentIndexDirectory directory, RagIngestionService ingestion, IDocumentJobStore jobs,
            DocumentIndexing indexing, Executor retries, Duration retryDelay) {
        this.directory = directory;
        this.ingestion = ingestion;
        this.jobs = jobs;
        this.indexing = indexing;
        // A retry runs under the org of the event it belongs to.
        this.retries = OrgPropagation.wrap(retries);
        this.retryDelay = retryDelay;
    }

    public void onRootDeleted(@Observes
    @Priority(Interceptor.Priority.APPLICATION) AttachmentRootDeleted event) {
        if (event == null || event.rootRef() == null) {
            return;
        }
        String rootRef = event.rootRef();
        Set<String> named = new LinkedHashSet<>();
        Set<String> done = new HashSet<>();
        BooleanSupplier pass = () -> removeRoot(rootRef, named, done, jobs::deleteByRoot, new Failures());
        if (!pass.getAsBoolean()) {
            retry(rootRef, pass, 1, () -> afterTheRetriesOfADeletion(rootRef));
        }
    }

    /**
     * What becomes of a deleted root's chunks once the retries are used up: only a
     * job record this release can read leads the sweep back to them.
     */
    private String afterTheRetriesOfADeletion(String rootRef) {
        try {
            return jobs.findByRoot(rootRef, 1).isEmpty()
                    ? "no job record of the root is left, so nothing tries again and what is left stays in the index"
                    : "the document job sweep tries again";
        } catch (RuntimeException e) {
            return "the document job sweep tries again if a job record of the root is left";
        }
    }

    /**
     * The cleanup of deleted roots for <b>one</b> pass of the sweep that found them
     * gone. For a root's storage reference it removes the root's chunks from every
     * document index and then its job records, except those this release cannot
     * read, and answers whether all of it is gone; when not, the job records stay,
     * for a later pass. Each root is tried once, and what failed for one root — an
     * index, the listing of the indexes, the job store — is not tried again for the
     * next ones, so a lasting failure costs a pass one wait and one log line. An
     * index that is only busy with one root is tried for the next: the lease is the
     * document's. Never throws.
     */
    public Predicate<String> deletedRootCleanup() {
        Failures failed = new Failures();
        return rootRef -> removeRoot(rootRef, new LinkedHashSet<>(), new HashSet<>(), jobs::deleteReadableByRoot, failed);
    }

    /** What failed so far, and is not tried again with the same instance. */
    private static final class Failures {
        private final Set<String> indexes = new HashSet<>();
        private boolean listing;
        private boolean jobStore;
    }

    /**
     * One attempt at a deleted root's chunks and, once they are gone, its job
     * records.
     *
     * @param named
     *            the indexes its jobs named so far; kept across attempts, because
     *            an erasure of the user may delete the records in between
     */
    private boolean removeRoot(String rootRef, Set<String> named, Set<String> done, ToLongFunction<String> deleteRecords, Failures failed) {
        if (failed.jobStore) {
            return false;
        }
        try {
            try {
                jobs.findByRootWithout(rootRef, Set.of(Stage.SUMMARY), Integer.MAX_VALUE).stream()
                        .flatMap(job -> DocumentIndexJobs.indexOf(job.configHash()).stream()).map(Reference::id).forEach(named::add);
            } catch (RuntimeException e) {
                failed.jobStore = true;
                LOGGER.warnf("The jobs of deleted root %s could not be read: %s", sanitize(rootRef), sanitize(e.getMessage()));
            }
            if (!deletePass(rootRef, named, done, failed) || failed.jobStore) {
                return false;
            }
            deleteRecords.applyAsLong(rootRef);
            return true;
        } catch (RuntimeException e) {
            failed.jobStore = true;
            LOGGER.warnf("Could not remove the index chunks and jobs of deleted root %s: %s", sanitize(rootRef), sanitize(e.getMessage()));
            return false;
        }
    }

    public void onOwnerChanged(@Observes
    @Priority(Interceptor.Priority.APPLICATION) AttachmentOwnerChanged event) {
        if (event == null || event.rootRef() == null || event.newOwnerKey() == null) {
            return;
        }
        List<DocumentJob> indexJobs = indexJobs(event.rootRef());
        try {
            deleteEverywhere(event.rootRef(), indexJobs);
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not remove the index chunks of root %s after its owner changed: %s", sanitize(event.rootRef()),
                    sanitize(e.getMessage()));
        }
        reindex(event, indexJobs);
    }

    /**
     * The cleanup of moved roots for <b>one</b> pass of the sweep that found a job
     * under a former owner. It removes the root's chunks from every document index
     * and, only when every one confirmed that, asks for the root to be indexed for
     * its new owner, and answers whether it did; when not, the job is left where it
     * is, so that a later pass finds it again. What failed for one root is not
     * tried again for the next ones, as in {@link #deletedRootCleanup}. Never
     * throws.
     */
    public Predicate<AttachmentOwnerChanged> movedRootCleanup() {
        Failures failed = new Failures();
        return event -> {
            if (failed.jobStore) {
                return false;
            }
            try {
                List<DocumentJob> indexJobs = readIndexJobs(event.rootRef());
                if (!deletePass(event.rootRef(), indexesOf(indexJobs), new HashSet<>(), failed)) {
                    return false;
                }
                reindex(event, indexJobs);
                return true;
            } catch (RuntimeException e) {
                failed.jobStore = true;
                LOGGER.warnf("Could not remove the index chunks of moved root %s: %s", sanitize(event.rootRef()), sanitize(e.getMessage()));
                return false;
            }
        };
    }

    private void reindex(AttachmentOwnerChanged event, List<DocumentJob> indexJobs) {
        // One new job per index the root was indexed in, acting as whom the newest
        // job of that index acted as.
        Map<Reference, DocumentJob> byIndex = new LinkedHashMap<>();
        for (DocumentJob job : indexJobs) {
            DocumentIndexJobs.indexOf(job.configHash()).ifPresent(index -> byIndex.putIfAbsent(index, job));
        }
        byIndex.forEach((index, job) -> {
            try {
                var result = indexing.requestFor(event.newScope(), event.newOwnerKey(), event.rootRef(), index, job.actingAs(),
                        job.requestedBy());
                if (result == null) {
                    LOGGER.debugf("Root %s is not re-indexed for its new owner: background processing of a library document is not "
                            + "available in this version", sanitize(event.rootRef()));
                } else if (!result.accepted()) {
                    LOGGER.infof("Root %s could not be re-indexed for its new owner: %s", sanitize(event.rootRef()), result.message());
                }
            } catch (RuntimeException e) {
                LOGGER.warnf("Could not re-index root %s for its new owner: %s", sanitize(event.rootRef()), sanitize(e.getMessage()));
            }
        });
    }

    /** The root's index jobs, newest first; empty when they cannot be read. */
    private List<DocumentJob> indexJobs(String rootRef) {
        try {
            return readIndexJobs(rootRef);
        } catch (RuntimeException e) {
            LOGGER.debugf("The index jobs of root %s could not be read: %s", sanitize(rootRef), sanitize(e.getMessage()));
            return List.of();
        }
    }

    private List<DocumentJob> readIndexJobs(String rootRef) {
        return jobs.findByRootWithout(rootRef, Set.of(Stage.SUMMARY), MAX_JOBS).stream().filter(DocumentIndexJobs::isIndexJob).toList();
    }

    private static Set<String> indexesOf(List<DocumentJob> indexJobs) {
        Set<String> named = new LinkedHashSet<>();
        for (DocumentJob job : indexJobs) {
            DocumentIndexJobs.indexOf(job.configHash()).map(Reference::id).ifPresent(named::add);
        }
        return named;
    }

    /**
     * Deletes a moved root's chunks in every document index. What could not be
     * deleted now — a busy index, a failing store, indexes that could not be listed
     * or read — is tried again in the background.
     */
    void deleteEverywhere(String rootRef, List<DocumentJob> indexJobs) {
        Set<String> named = indexesOf(indexJobs);
        Set<String> done = new HashSet<>();
        BooleanSupplier pass = () -> deletePass(rootRef, named, done, new Failures());
        if (!pass.getAsBoolean()) {
            retry(rootRef, pass, 1, () -> "what is left stays in the index, where no search for the root as it is now can return it");
        }
    }

    /**
     * One pass over the indexes not in {@code done}, which it adds to. An index
     * that cannot be listed, read or deleted from never keeps the others from being
     * tried. What {@code failed} holds is passed over, and what fails is added.
     *
     * @return whether nothing is left to do
     */
    private boolean deletePass(String rootRef, Set<String> named, Set<String> done, Failures failed) {
        Map<String, Index> indexes = new LinkedHashMap<>();
        try {
            if (!failed.listing) {
                for (Index index : directory.cached()) {
                    indexes.put(index.id(), index);
                }
            }
        } catch (RuntimeException e) {
            failed.listing = true;
            LOGGER.warnf("The document indexes could not be listed to delete the chunks of root %s: %s", sanitize(rootRef),
                    sanitize(e.getMessage()));
        }
        boolean complete = !failed.listing;
        for (String id : named) {
            if (indexes.containsKey(id) || done.contains(id)) {
                continue;
            }
            if (failed.indexes.contains(id)) {
                complete = false;
                continue;
            }
            try {
                Optional.ofNullable(directory.read(id)).ifPresent(index -> indexes.put(id, index));
            } catch (RuntimeException e) {
                complete = false;
                failed.indexes.add(id);
                LOGGER.warnf("Document index %s could not be read to delete the chunks of root %s: %s", sanitize(id), sanitize(rootRef),
                        sanitize(e.getMessage()));
            }
        }
        for (Index index : indexes.values()) {
            if (done.contains(index.id())) {
                continue;
            }
            if (failed.indexes.contains(index.id()) || delete(index, rootRef, failed) == DeleteOutcome.BUSY) {
                complete = false;
            } else {
                done.add(index.id());
            }
        }
        return complete;
    }

    private DeleteOutcome delete(Index index, String rootRef, Failures failed) {
        try {
            DeleteOutcome outcome = ingestion.deleteByDocumentId(index.id(), index.config(), rootRef);
            if (outcome == DeleteOutcome.UNSUPPORTED) {
                LOGGER.warnf("Document index %s cannot delete by metadata; the chunks of root %s remain", sanitize(index.id()), sanitize(rootRef));
            }
            return outcome;
        } catch (RuntimeException e) {
            failed.indexes.add(index.id());
            LOGGER.warnf("Could not delete the chunks of root %s from document index %s: %s", sanitize(rootRef), sanitize(index.id()),
                    sanitize(e.getMessage()));
            return DeleteOutcome.BUSY;
        }
    }

    private void retry(String rootRef, BooleanSupplier pass, int attempt, Supplier<String> afterTheLast) {
        if (attempt > RETRIES) {
            LOGGER.errorf("The chunks of root %s could not be deleted from every document index after %d retries; %s", sanitize(rootRef), RETRIES,
                    afterTheLast.get());
            return;
        }
        try {
            retries.execute(() -> {
                try {
                    Thread.sleep(retryDelay.toMillis());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (!pass.getAsBoolean()) {
                    retry(rootRef, pass, attempt + 1, afterTheLast);
                }
            });
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not schedule the retry of a chunk delete for root %s: %s", sanitize(rootRef), sanitize(e.getMessage()));
        }
    }
}
