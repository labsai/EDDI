/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

import ai.labs.eddi.engine.attachments.AttachmentOwnerChanged;
import ai.labs.eddi.engine.attachments.AttachmentRootDeleted;
import ai.labs.eddi.engine.documents.index.DocumentIndexLifecycleListener;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.interceptor.Interceptor;
import org.jboss.logging.Logger;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Keeps document jobs in step with their roots, by the attachment store's
 * events.
 * <ul>
 * <li>{@link AttachmentRootDeleted} (a file deleted, a conversation or a
 * library erased): the root's jobs are cancelled — a running one stops at its
 * next heartbeat — before {@link DocumentIndexLifecycleListener} removes the
 * root's index chunks and then the job records ({@link Priority}). Their
 * outputs are derived blobs of the root and went with it.</li>
 * <li>{@link AttachmentOwnerChanged} (a file promoted or moved): the root's
 * jobs move to the new owner key, and with it their idempotency key. A running
 * job continues: what it writes is a derived blob, whose owner the store
 * resolves from the root at write time.</li>
 * </ul>
 * Observers must not throw: a failure is logged and does not undo the
 * attachment change. The events are not durable either: what a failure, a node
 * stopping or an event arriving after a later one leaves wrong,
 * {@link DocumentReconciler} puts right.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class DocumentJobLifecycleListener {

    private static final Logger LOGGER = Logger.getLogger(DocumentJobLifecycleListener.class);

    private final IDocumentJobStore store;

    @Inject
    public DocumentJobLifecycleListener(IDocumentJobStore store) {
        this.store = store;
    }

    void onRootDeleted(@Observes
    @Priority(Interceptor.Priority.APPLICATION - 100) AttachmentRootDeleted event) {
        if (event == null || event.rootRef() == null) {
            return;
        }
        try {
            store.cancelByRoot(event.rootRef());
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not cancel the document jobs of a deleted root %s; the sweeper tries again: %s", sanitize(event.rootRef()),
                    sanitize(e.getMessage()));
        }
    }

    void onOwnerChanged(@Observes AttachmentOwnerChanged event) {
        if (event == null || event.rootRef() == null || event.newOwnerKey() == null) {
            return;
        }
        try {
            store.rekeyOwner(event.rootRef(), event.newOwnerKey(), event.newScope());
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not move the document jobs of root %s to its new owner; the sweeper tries again: %s", sanitize(event.rootRef()),
                    sanitize(e.getMessage()));
        }
    }
}
