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
 * ({@link DocumentIndexDirectory#cached()}) and every index the root's own
 * index jobs name. The observer runs before
 * {@code DocumentJobLifecycleListener} deletes those jobs
 * ({@link Priority}).</li>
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
 * in the background, a few times.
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

    /** The most jobs of a root read for the indexes it was indexed in. */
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
        try {
            deleteEverywhere(event.rootRef(), indexJobs(event.rootRef()));
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not remove the index chunks of a deleted root %s: %s", sanitize(event.rootRef()), sanitize(e.getMessage()));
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
            return jobs.findByRootWithout(rootRef, Set.of(Stage.SUMMARY), MAX_JOBS).stream().filter(DocumentIndexJobs::isIndexJob).toList();
        } catch (RuntimeException e) {
            LOGGER.debugf("The index jobs of root %s could not be read: %s", sanitize(rootRef), sanitize(e.getMessage()));
            return List.of();
        }
    }

    /**
     * Deletes the root's chunks in every document index. What could not be deleted
     * now — a busy index, a failing store, indexes that could not be listed or read
     * — is tried again in the background.
     */
    void deleteEverywhere(String rootRef, List<DocumentJob> indexJobs) {
        Set<String> named = new LinkedHashSet<>();
        for (DocumentJob job : indexJobs) {
            DocumentIndexJobs.indexOf(job.configHash()).map(Reference::id).ifPresent(named::add);
        }
        Set<String> done = new HashSet<>();
        if (!deletePass(rootRef, named, done)) {
            retry(rootRef, named, done, 1);
        }
    }

    /**
     * One pass over the indexes not in {@code done}, which it adds to. An index
     * that cannot be listed, read or deleted from never keeps the others from being
     * tried.
     *
     * @return whether nothing is left to do
     */
    private boolean deletePass(String rootRef, Set<String> named, Set<String> done) {
        boolean complete = true;
        Map<String, Index> indexes = new LinkedHashMap<>();
        try {
            for (Index index : directory.cached()) {
                indexes.put(index.id(), index);
            }
        } catch (RuntimeException e) {
            complete = false;
            LOGGER.warnf("The document indexes could not be listed to delete the chunks of root %s: %s", sanitize(rootRef),
                    sanitize(e.getMessage()));
        }
        for (String id : named) {
            if (indexes.containsKey(id) || done.contains(id)) {
                continue;
            }
            try {
                Optional.ofNullable(directory.read(id)).ifPresent(index -> indexes.put(id, index));
            } catch (RuntimeException e) {
                complete = false;
                LOGGER.warnf("Document index %s could not be read to delete the chunks of root %s: %s", sanitize(id), sanitize(rootRef),
                        sanitize(e.getMessage()));
            }
        }
        for (Index index : indexes.values()) {
            if (done.contains(index.id())) {
                continue;
            }
            if (delete(index, rootRef) == DeleteOutcome.BUSY) {
                complete = false;
            } else {
                done.add(index.id());
            }
        }
        return complete;
    }

    private DeleteOutcome delete(Index index, String rootRef) {
        try {
            DeleteOutcome outcome = ingestion.deleteByDocumentId(index.id(), index.config(), rootRef);
            if (outcome == DeleteOutcome.UNSUPPORTED) {
                LOGGER.warnf("Document index %s cannot delete by metadata; the chunks of root %s remain", sanitize(index.id()), sanitize(rootRef));
            }
            return outcome;
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not delete the chunks of root %s from document index %s: %s", sanitize(rootRef), sanitize(index.id()),
                    sanitize(e.getMessage()));
            return DeleteOutcome.BUSY;
        }
    }

    private void retry(String rootRef, Set<String> named, Set<String> done, int attempt) {
        if (attempt > RETRIES) {
            LOGGER.errorf("The chunks of root %s could not be deleted from every document index after %d retries; what is left stays in the "
                    + "index, where no search for the root as it is now can return it", sanitize(rootRef), RETRIES);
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
                if (!deletePass(rootRef, named, done)) {
                    retry(rootRef, named, done, attempt + 1);
                }
            });
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not schedule the retry of a chunk delete for root %s: %s", sanitize(rootRef), sanitize(e.getMessage()));
        }
    }
}
