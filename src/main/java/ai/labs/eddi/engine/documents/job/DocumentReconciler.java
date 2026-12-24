/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.properties.UserMemoryWriteRules;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import ai.labs.eddi.engine.attachments.AttachmentOwnerChanged;
import ai.labs.eddi.engine.attachments.AttachmentRootDeleted;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.attachments.LibraryEntry;
import ai.labs.eddi.engine.documents.index.DocumentIndexLifecycleListener;
import ai.labs.eddi.engine.documents.job.IDocumentJobStore.JobPage;
import ai.labs.eddi.engine.documents.library.DocumentCardWriter;
import ai.labs.eddi.engine.documents.library.LibraryIdentity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Finds document jobs and memory cards that no longer match their document, and
 * puts them right. The attachment stores announce a deletion
 * ({@link AttachmentRootDeleted}) and an owner change
 * ({@link AttachmentOwnerChanged}) after they committed, and an announcement
 * can be lost (the node stopped, an observer's write failed) or arrive after a
 * later one.
 * <p>
 * Each {@link DocumentJobSweeper} pass looks at the next
 * {@value #JOBS_PER_PASS} jobs and {@value #CARDS_PER_PASS} cards, starting
 * over after the last. Repairing jobs can wait for index deletes, so no further
 * job is started after {@link #JOBS_BUDGET}; the next pass goes on behind the
 * last one handled. The position is this node's own, in memory.
 * <ul>
 * <li>A job whose root is gone: the root's index chunks are removed and, only
 * once every index confirmed that, its job records
 * ({@link DocumentIndexLifecycleListener#removeDeletedRoot}). Until then the
 * job is cancelled and its record stays, so that the next pass over it tries
 * again.</li>
 * <li>A job under another owner than its root's: its index chunks are removed
 * as after any move, and the job is moved, unless its owner changed since it
 * was read.</li>
 * <li>A card whose document is not in its user's library, or is removed there:
 * the card is deleted, unless it was written since it was read. The card of a
 * removed document that carries a mail's taint stays: nothing else records the
 * taint, and the document can still be restored.</li>
 * </ul>
 * A record is always read <b>before</b> its document, and the document from the
 * primary, so a record written for a new document is never taken for a stale
 * one. A job this release cannot read is passed over. A failed read changes
 * nothing; every write is conditional or safe to repeat, so passes on several
 * nodes may overlap.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class DocumentReconciler {

    private static final Logger LOGGER = Logger.getLogger(DocumentReconciler.class);

    static final int JOBS_PER_PASS = 100;
    static final int CARDS_PER_PASS = 25;
    static final Duration JOBS_BUDGET = Duration.ofSeconds(30);
    private static final int LIBRARY_PAGE = 100;

    private final IDocumentJobStore jobs;
    private final Instance<IAttachmentStore> attachments;
    private final Instance<IUserMemoryStore> memories;
    private final Predicate<String> removeDeletedRoot;
    private final Consumer<AttachmentOwnerChanged> chunksOfMovedRoot;
    private final LongSupplier nanoTime;

    private String lastJob;
    private String lastCard;

    @Inject
    public DocumentReconciler(IDocumentJobStore jobs, Instance<IAttachmentStore> attachments, Instance<IUserMemoryStore> memories,
            DocumentIndexLifecycleListener index) {
        // Not the events: their job observers act on every job of the root, readable or
        // not, whatever owner it has by then.
        this(jobs, attachments, memories, index::removeDeletedRoot, index::onOwnerChanged, System::nanoTime);
    }

    /** Explicit collaborators (tests). */
    DocumentReconciler(IDocumentJobStore jobs, Instance<IAttachmentStore> attachments, Instance<IUserMemoryStore> memories,
            Predicate<String> removeDeletedRoot, Consumer<AttachmentOwnerChanged> chunksOfMovedRoot,
            LongSupplier nanoTime) {
        this.jobs = jobs;
        this.attachments = attachments;
        this.memories = memories;
        this.removeDeletedRoot = removeDeletedRoot;
        this.chunksOfMovedRoot = chunksOfMovedRoot;
        this.nanoTime = nanoTime;
    }

    /**
     * One pass. Never throws.
     *
     * @return how many roots, jobs and cards were put right
     */
    public synchronized int reconcile() {
        if (!attachments.isResolvable()) {
            return 0;
        }
        int repaired = 0;
        try {
            repaired += reconcileJobs(attachments.get());
        } catch (RuntimeException e) {
            LOGGER.warnf("Document jobs could not be compared with their documents; a later pass does it: %s", sanitize(e.getMessage()));
        }
        try {
            if (memories.isResolvable()) {
                repaired += reconcileCards(attachments.get(), memories.get());
            }
        } catch (Exception e) {
            LOGGER.warnf("Memory cards could not be compared with their documents; a later pass does it: %s", sanitize(e.getMessage()));
        }
        return repaired;
    }

    private int reconcileJobs(IAttachmentStore store) {
        long start = nanoTime.getAsLong();
        JobPage page = jobs.page(lastJob, JOBS_PER_PASS);
        // Moved on first, so that a page that fails does not hold up the ones behind
        // it.
        lastJob = page.next();
        if (page.jobs().isEmpty()) {
            return 0;
        }
        Map<String, OwnerRef> owners = store.currentOwners(page.jobs().stream().map(DocumentJob::rootRef).distinct().toList());
        int repaired = 0;
        Set<String> done = new HashSet<>();
        String handled = null;
        for (DocumentJob job : page.jobs()) {
            if (handled != null && nanoTime.getAsLong() - start >= JOBS_BUDGET.toNanos()) {
                lastJob = handled;
                LOGGER.debugf("Comparing document jobs with their documents stopped after %d s; the next pass goes on", JOBS_BUDGET.toSeconds());
                break;
            }
            try {
                if (repair(job, owners.get(job.rootRef()), done)) {
                    repaired++;
                }
            } catch (RuntimeException e) {
                LOGGER.warnf("Document job %s could not be repaired; a later pass tries again: %s", sanitize(job.id()), sanitize(e.getMessage()));
            }
            handled = job.id();
        }
        return repaired;
    }

    /**
     * @param done
     *            the roots this pass already handled
     */
    private boolean repair(DocumentJob job, OwnerRef owner, Set<String> done) {
        String root = job.rootRef();
        if (owner == null) {
            // A running one stops at its next heartbeat and lets go of the index.
            jobs.cancel(job.id(), DocumentJob.REASON_ROOT_DELETED);
            if (!done.add(root) || !removeDeletedRoot.test(root)) {
                return false;
            }
            LOGGER.infof("The document of job %s was gone; its index chunks and jobs were removed", sanitize(job.id()));
            return true;
        }
        if (owner.scope() == null || owner.ownerKey() == null || owner.ownerKey().equals(job.ownerKey())) {
            return false;
        }
        if (done.add(root)) {
            chunksOfMovedRoot.accept(new AttachmentOwnerChanged(root, job.ownerKey(), owner.ownerKey(), owner.scope()));
        }
        return jobs.rekeyJob(job.id(), job.ownerKey(), owner.ownerKey(), owner.scope());
    }

    private int reconcileCards(IAttachmentStore store, IUserMemoryStore memory) throws Exception {
        List<UserMemoryEntry> page = memory.pageOfDocumentCards(lastCard, CARDS_PER_PASS);
        lastCard = page.size() < CARDS_PER_PASS ? null : page.getLast().id();
        Map<String, Map<String, Boolean>> documentsOfUser = new HashMap<>();
        int removed = 0;
        for (UserMemoryEntry card : page) {
            String ownerKey = LibraryIdentity.ownerKeyOf(card.userId());
            if (ownerKey == null || !UserMemoryWriteRules.isDocumentCardKey(card.key())) {
                continue;
            }
            Boolean documentRemoved = documentsOfUser.computeIfAbsent(card.userId(), user -> removedByCardKey(store, ownerKey)).get(card.key());
            boolean stale = documentRemoved == null || (documentRemoved && !card.isTainted());
            if (stale && memory.deleteEntryIfUnchanged(card.id(), card.updatedAt())) {
                removed++;
            }
        }
        return removed;
    }

    /** The card keys of a library's documents, and whether each is removed. */
    private static Map<String, Boolean> removedByCardKey(IAttachmentStore store, String ownerKey) {
        Map<String, Boolean> keys = new HashMap<>();
        String last = null;
        while (true) {
            List<LibraryEntry> page = store.pageOfLibrary(ownerKey, last, LIBRARY_PAGE);
            if (page.isEmpty()) {
                return keys;
            }
            page.forEach(entry -> keys.put(DocumentCardWriter.cardKey(ownerKey, entry.storageRef()), entry.removed()));
            last = page.getLast().storageRef();
        }
    }
}
