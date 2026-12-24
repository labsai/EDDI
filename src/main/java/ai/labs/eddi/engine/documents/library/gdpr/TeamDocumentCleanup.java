/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.gdpr;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.LibraryEntry;
import ai.labs.eddi.engine.cluster.KvKeys;
import ai.labs.eddi.engine.documents.job.IDocumentJobStore;
import ai.labs.eddi.engine.gdpr.erasure.AsyncErasureWriter;
import ai.labs.eddi.engine.gdpr.erasure.ErasureGuard;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import java.time.Duration;
import java.util.function.Supplier;

/**
 * What an erasure under {@code delete} still owes after a team document's
 * record is gone: the bytes waiting in a blob backend, and the document's jobs.
 * Neither can be found again from the contributor once the record is deleted,
 * so each is recorded as a pending removal of the {@link ErasureGuard} before
 * the delete. The guard retries it, and fails every erasure of that person
 * until it is done.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class TeamDocumentCleanup implements AsyncErasureWriter {

    static final String NAME = "teamDocumentCleanup";

    private static final String BYTES = "bytes";
    private static final String JOBS = "jobs";
    private static final int SWEEP = 100;

    private final Supplier<IAttachmentStore> store;
    private final Supplier<IDocumentJobStore> jobs;
    private final Supplier<ErasureGuard> guard;

    @Inject
    public TeamDocumentCleanup(Instance<IAttachmentStore> store, Instance<IDocumentJobStore> jobs, Instance<ErasureGuard> guard) {
        this(() -> store.isResolvable() ? store.get() : null, () -> jobs.isResolvable() ? jobs.get() : null, guard::get);
    }

    /** For tests: explicit parts. */
    public TeamDocumentCleanup(Supplier<IAttachmentStore> store, Supplier<IDocumentJobStore> jobs, Supplier<ErasureGuard> guard) {
        this.store = store;
        this.jobs = jobs;
        this.guard = guard;
    }

    /**
     * Records what deleting {@code entry} will owe. Before the delete, and again
     * after it: the guard's own maintenance may have found nothing to do in
     * between.
     */
    void owe(String userId, LibraryEntry entry) {
        ErasureGuard erasure = guard.get();
        // Per person, so that two erasures in one library each keep their own record.
        String person = erasure.userKey(KvKeys.sha256(userId)).substring(0, 32);
        erasure.recordPendingRemoval(NAME, BYTES + "|" + person + "|" + entry.ownerKey(), userId);
        erasure.recordPendingRemoval(NAME, JOBS + "|" + person + "|" + entry.storageRef(), userId);
    }

    /**
     * Retries what is owed for the person and fails when some of it still is.
     *
     * @throws IllegalStateException
     *             when a removal is still pending
     */
    void settle(String userId) {
        ErasureGuard erasure = guard.get();
        String userKey = erasure.userKey(KvKeys.sha256(userId));
        // More than one batch can be owed; a removal that fails stays and ends it.
        while (erasure.retryPending(NAME, userKey, null) > 0) {
            // next batch
        }
        erasure.verifyUserErased(NAME, userId, () -> 0);
    }

    @Override
    public String name() {
        return NAME;
    }

    /** Nothing is queued: the erasure writes its records itself. */
    @Override
    public boolean awaitDrained(Duration timeout) {
        return true;
    }

    @Override
    public void removeRow(String rowId) {
        String[] parts = rowId.split("\\|", 3);
        if (parts.length != 3) {
            throw new IllegalStateException("Unknown pending removal of a team document");
        }
        if (BYTES.equals(parts[0])) {
            IAttachmentStore attachments = require(store.get());
            attachments.sweepTombstones(SWEEP);
            long pending = attachments.pendingTombstones(parts[2]);
            if (pending > 0) {
                throw new IllegalStateException(pending + " stored object(s) still await deletion from their blob backend");
            }
        } else {
            IDocumentJobStore documentJobs = require(jobs.get());
            documentJobs.cancelByRoot(parts[2]);
            documentJobs.deleteByRoot(parts[2]);
        }
    }

    /** No record of a conversation: the library's documents are not one's. */
    @Override
    public long eraseConversation(String conversationId) {
        return 0;
    }

    @Override
    public long countForConversation(String conversationId) {
        return 0;
    }

    private static <T> T require(T part) {
        if (part == null) {
            throw new IllegalStateException("The store this removal needs is not available");
        }
        return part;
    }
}
