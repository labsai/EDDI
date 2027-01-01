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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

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
 * last one handled. Deleted roots come after the other jobs of the page, so
 * that an index that is down does not keep those from their repair. The
 * position is this node's own, in memory.
 * <ul>
 * <li>A job whose root is gone: the root's index chunks are removed and, only
 * once every index confirmed that, its job records
 * ({@link DocumentIndexLifecycleListener#deletedRootCleanup}). Until then the
 * job is cancelled and its record stays, so that the next pass over it tries
 * again. An index that failed is not tried for the pass's other roots; one that
 * is only busy with this root is.</li>
 * <li>A job under another owner than its root's: the root's index chunks are
 * removed and, only once every index confirmed that, the root is asked to be
 * indexed for its owner and the job is moved, unless its owner changed since it
 * was read ({@link DocumentIndexLifecycleListener#movedRootCleanup}). Until
 * then the job stays where it is, so that the next pass over it tries
 * again.</li>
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

    /**
     * What one pass did.
     *
     * @param repaired
     *            roots, jobs and cards put right
     * @param owed
     *            deleted or moved roots among the jobs it looked at whose index
     *            chunks could not all be removed yet; their job records stay, a
     *            moved root's under the former owner
     */
    public record Outcome(int repaired, int owed) {
    }

    private final IDocumentJobStore jobs;
    private final Instance<IAttachmentStore> attachments;
    private final Instance<IUserMemoryStore> memories;
    private final Supplier<Predicate<String>> deletedRootCleanup;
    private final Supplier<Predicate<AttachmentOwnerChanged>> movedRootCleanup;
    private final LongSupplier nanoTime;

    private String lastJob;
    private String lastCard;

    @Inject
    public DocumentReconciler(IDocumentJobStore jobs, Instance<IAttachmentStore> attachments, Instance<IUserMemoryStore> memories,
            DocumentIndexLifecycleListener index) {
        // Not the events: their job observers act on every job of the root, readable or
        // not, whatever owner it has by then.
        this(jobs, attachments, memories, index::deletedRootCleanup, index::movedRootCleanup, System::nanoTime);
    }

    /** Explicit collaborators (tests). */
    DocumentReconciler(IDocumentJobStore jobs, Instance<IAttachmentStore> attachments, Instance<IUserMemoryStore> memories,
            Supplier<Predicate<String>> deletedRootCleanup, Supplier<Predicate<AttachmentOwnerChanged>> movedRootCleanup,
            LongSupplier nanoTime) {
        this.jobs = jobs;
        this.attachments = attachments;
        this.memories = memories;
        this.deletedRootCleanup = deletedRootCleanup;
        this.movedRootCleanup = movedRootCleanup;
        this.nanoTime = nanoTime;
    }

    /** One pass. Never throws. */
    public synchronized Outcome reconcile() {
        if (!attachments.isResolvable()) {
            return new Outcome(0, 0);
        }
        int repaired = 0;
        int owed = 0;
        try {
            Outcome ofJobs = reconcileJobs(attachments.get());
            repaired = ofJobs.repaired();
            owed = ofJobs.owed();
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
        return new Outcome(repaired, owed);
    }

    private Outcome reconcileJobs(IAttachmentStore store) {
        long start = nanoTime.getAsLong();
        String before = lastJob;
        JobPage page = jobs.page(lastJob, JOBS_PER_PASS);
        // Moved on first, so that a page that fails does not hold up the ones behind
        // it.
        lastJob = page.next();
        if (page.jobs().isEmpty()) {
            return new Outcome(0, 0);
        }
        Map<String, OwnerRef> owners = store.currentOwners(page.jobs().stream().map(DocumentJob::rootRef).distinct().toList());
        int repaired = 0;
        // Each moved root, with whether the chunks of its former owner are gone.
        Map<String, Boolean> moved = new HashMap<>();
        Predicate<AttachmentOwnerChanged> chunksOfMovedRoot = movedRootCleanup.get();
        // Each deleted root, with the position a pass that is to begin at it starts
        // from.
        Map<String, String> gone = new LinkedHashMap<>();
        String handled = null;
        for (DocumentJob job : page.jobs()) {
            if (handled != null && timeIsUp(start)) {
                lastJob = handled;
                LOGGER.debugf("Comparing document jobs with their documents stopped after %d s; the next pass goes on", JOBS_BUDGET.toSeconds());
                break;
            }
            try {
                OwnerRef owner = owners.get(job.rootRef());
                if (owner == null) {
                    gone.putIfAbsent(job.rootRef(), handled != null ? handled : before);
                    // A running one stops at its next heartbeat and lets go of the index.
                    jobs.cancel(job.id(), DocumentJob.REASON_ROOT_DELETED);
                } else if (moveToOwner(job, owner, moved, chunksOfMovedRoot)) {
                    repaired++;
                }
            } catch (RuntimeException e) {
                LOGGER.warnf("Document job %s could not be repaired; a later pass tries again: %s", sanitize(job.id()), sanitize(e.getMessage()));
            }
            handled = job.id();
        }
        int removed = removeDeletedRoots(gone, start);
        int unmoved = (int) moved.values().stream().filter(done -> !done).count();
        if (unmoved > 0) {
            LOGGER.warnf("The index chunks of %d moved documents could not all be removed; their jobs stay under the former owner, and a later "
                    + "pass tries again", unmoved);
        }
        return new Outcome(repaired + removed, gone.size() - removed + unmoved);
    }

    private boolean timeIsUp(long start) {
        return nanoTime.getAsLong() - start >= JOBS_BUDGET.toNanos();
    }

    /**
     * Removes what deleted roots left behind, at least the first one's. When the
     * time is up the next pass begins at the first root not tried — unless an index
     * failed: then none of them could be finished, and the next pass goes on behind
     * this one's jobs.
     *
     * @param gone
     *            the roots, each with the position in front of its first job
     * @return how many were finished
     */
    private int removeDeletedRoots(Map<String, String> gone, long start) {
        if (gone.isEmpty()) {
            return 0;
        }
        Predicate<String> cleanup = deletedRootCleanup.get();
        int removed = 0;
        int failed = 0;
        for (Map.Entry<String, String> root : gone.entrySet()) {
            if (removed + failed > 0 && timeIsUp(start)) {
                if (failed == 0) {
                    lastJob = root.getValue();
                }
                break;
            }
            if (cleanup.test(root.getKey())) {
                removed++;
            } else {
                failed++;
            }
        }
        if (removed > 0) {
            LOGGER.infof("%d deleted documents had left jobs behind; their index chunks and jobs were removed", removed);
        }
        if (failed > 0) {
            LOGGER.warnf("The index chunks of %d deleted documents could not all be removed; their job records stay, and a later pass tries again",
                    gone.size() - removed);
        }
        return removed;
    }

    /**
     * @param moved
     *            the roots this pass already tried, with whether their chunks are
     *            gone
     */
    private boolean moveToOwner(DocumentJob job, OwnerRef owner, Map<String, Boolean> moved, Predicate<AttachmentOwnerChanged> cleanup) {
        String root = job.rootRef();
        if (owner.scope() == null || owner.ownerKey() == null || owner.ownerKey().equals(job.ownerKey())) {
            return false;
        }
        if (!moved.containsKey(root)) {
            // Set first: an attempt that throws has not removed them either.
            moved.put(root, false);
            moved.put(root, cleanup.test(new AttachmentOwnerChanged(root, job.ownerKey(), owner.ownerKey(), owner.scope())));
        }
        return moved.get(root) && jobs.rekeyJob(job.id(), job.ownerKey(), owner.ownerKey(), owner.scope());
    }

    private int reconcileCards(IAttachmentStore store, IUserMemoryStore memory) throws Exception {
        List<UserMemoryEntry> page = memory.pageOfDocumentCards(lastCard, CARDS_PER_PASS);
        lastCard = page.size() < CARDS_PER_PASS ? null : page.getLast().id();
        Map<String, Map<String, Boolean>> documentsOfUser = new HashMap<>();
        Set<String> unreadable = new HashSet<>();
        int removed = 0;
        for (UserMemoryEntry card : page) {
            String ownerKey = LibraryIdentity.ownerKeyOf(card.userId());
            if (ownerKey == null || !UserMemoryWriteRules.isDocumentCardKey(card.key())) {
                continue;
            }
            if (unreadable.contains(card.userId())) {
                continue;
            }
            Map<String, Boolean> documents;
            try {
                documents = documentsOfUser.computeIfAbsent(card.userId(), user -> DocumentCardWriter.removedByCardKey(store, ownerKey));
            } catch (RuntimeException e) {
                // Not an empty library: that would delete every card of the user.
                unreadable.add(card.userId());
                LOGGER.warnf("A user's library could not be read, so their memory cards are not compared now: %s", sanitize(e.getMessage()));
                continue;
            }
            Boolean documentRemoved = documents.get(card.key());
            boolean stale = documentRemoved == null || (documentRemoved && !card.isTainted());
            if (stale && memory.deleteEntryIfUnchanged(card.id(), card.updatedAt())) {
                removed++;
            }
        }
        return removed;
    }
}
