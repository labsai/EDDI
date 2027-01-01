/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library;

import ai.labs.eddi.engine.attachments.AttachmentRootDeleted;
import ai.labs.eddi.engine.attachments.OwnerScope;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;

/**
 * Removes a library document's memory card when the document is deleted for
 * good, by the attachment store's {@link AttachmentRootDeleted}: the retention
 * reaper, an administrator, or the erasure of the library (WP-5a.4). Only a
 * personal library's documents ({@link OwnerScope#USER}) have cards.
 * <p>
 * The card is found by its key, which is computed from the event's owner key
 * and reference, in the memories of the user the store names. A card that is
 * already gone — erasure deletes a user's memories before the library's
 * documents — is no error, and a failure is logged by the writer, never thrown:
 * it must not undo the delete.
 * <p>
 * A soft removal is not a delete and fires no event:
 * {@link DocumentLibraryService} removes the card itself when it hides a
 * document, and writes it again when it restores one.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class DocumentCardLifecycleListener {

    private final DocumentCardWriter cards;

    @Inject
    public DocumentCardLifecycleListener(DocumentCardWriter cards) {
        this.cards = cards;
    }

    /**
     * Removes the card of the deleted document. Public so that the store contract
     * (WP-5a.4) can deliver a real store's announcements to it, as CDI does.
     */
    public void onRootDeleted(@Observes AttachmentRootDeleted event) {
        if (event == null || event.scope() != OwnerScope.USER || event.rootRef() == null || event.ownerKey() == null
                || event.ownerUserId() == null) {
            return;
        }
        cards.remove(event.ownerUserId(), event.ownerKey(), event.rootRef());
    }
}
