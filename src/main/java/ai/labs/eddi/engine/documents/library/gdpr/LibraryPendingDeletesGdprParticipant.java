/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library.gdpr;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.documents.library.LibraryIdentity;
import ai.labs.eddi.engine.gdpr.IGdprParticipant;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import java.util.List;

/**
 * Reports, in an erasure, the bytes of the user's personal library that a blob
 * backend has <b>not yet</b> deleted (WP-5a.4).
 * <p>
 * {@link LibraryDocumentsGdprParticipant} deletes the documents' records at
 * once, but a backend that fails to delete an object leaves a tombstone, which
 * the store's sweep retries. This participant runs after it ({@link #order()})
 * and checks {@link IAttachmentStore#pendingTombstones} for the library's owner
 * key. Bytes still pending mean the person's data is not yet gone, so the step
 * <b>fails</b>, as the conversation cascade's {@code attachments} step does
 * when a conversation's blobs are pending: {@value #NAME} is named in
 * {@code failedSteps}, the erasure is not {@code complete}, and it carries a
 * notice saying the store's sweeper retries the deletion. A retry of the
 * erasure succeeds once the sweeper has removed them. It deletes nothing itself
 * and exports nothing.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class LibraryPendingDeletesGdprParticipant implements IGdprParticipant {

    /** The participant's name in erasure results. */
    public static final String NAME = "libraryPendingBlobDeletes";

    private final Instance<IAttachmentStore> storeInstance;
    private final IAttachmentStore directStore;

    @Inject
    public LibraryPendingDeletesGdprParticipant(Instance<IAttachmentStore> attachmentStore) {
        this.storeInstance = attachmentStore;
        this.directStore = null;
    }

    /** Direct construction, for tests; {@code null}: no attachment store. */
    public LibraryPendingDeletesGdprParticipant(IAttachmentStore attachmentStore) {
        this.storeInstance = null;
        this.directStore = attachmentStore;
    }

    private IAttachmentStore store() {
        if (storeInstance != null) {
            return storeInstance.isResolvable() ? storeInstance.get() : null;
        }
        return directStore;
    }

    @Override
    public String name() {
        return NAME;
    }

    /**
     * After {@link LibraryDocumentsGdprParticipant}, whose deletes it reports on.
     */
    @Override
    public int order() {
        return 10;
    }

    /**
     * @return {@code 0}: nothing of the user's library awaits deletion
     * @throws IllegalStateException
     *             when backend objects of the library still await deletion, so the
     *             erasure names this step in {@code failedSteps} and is not
     *             complete — as the conversation cascade fails its step for pending
     *             blobs
     */
    @Override
    public long erase(String userId) {
        long pending = pending(userId);
        if (pending > 0) {
            // No identifier in the text: it reaches the erasure result.
            throw new IllegalStateException(("Erasure of the personal document library is incomplete: %d blob(s) could not yet be "
                    + "deleted from their blob backend; the store's sweeper retries them, retry the erasure").formatted(pending));
        }
        return 0L;
    }

    @Override
    public Object export(String userId) {
        return null;
    }

    @Override
    public List<String> notices(String userId, Operation operation) {
        if (operation != Operation.ERASURE) {
            return List.of();
        }
        long pending = pending(userId);
        if (pending == 0) {
            return List.of();
        }
        return List.of(pending + " stored object(s) of the personal document library could not yet be deleted from their blob "
                + "backend; their records are gone and the store's sweeper retries the deletion");
    }

    private long pending(String userId) {
        String ownerKey = LibraryIdentity.ownerKeyOf(userId);
        IAttachmentStore store = store();
        if (ownerKey == null || store == null) {
            return 0L;
        }
        return store.pendingTombstones(ownerKey);
    }
}
