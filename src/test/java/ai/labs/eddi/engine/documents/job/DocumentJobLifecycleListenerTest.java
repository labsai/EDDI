/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

import ai.labs.eddi.engine.attachments.AttachmentOwnerChanged;
import ai.labs.eddi.engine.attachments.AttachmentRootDeleted;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.job.DocumentJob.ActingAs;
import ai.labs.eddi.engine.documents.job.DocumentJob.Progress;
import ai.labs.eddi.engine.documents.job.DocumentJob.Stage;
import ai.labs.eddi.engine.documents.job.DocumentJob.State;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

@DisplayName("DocumentJobLifecycleListener")
class DocumentJobLifecycleListenerTest {

    InMemoryDocumentJobStore store;
    DocumentJobLifecycleListener listener;

    @BeforeEach
    void setUp() {
        store = new InMemoryDocumentJobStore();
        listener = new DocumentJobLifecycleListener(store);
    }

    DocumentJob job(String owner, String root) {
        return store.create(DocumentJob.queued(OwnerScope.CONVERSATION, owner, root, List.of(Stage.OUTLINE), "cfg", ActingAs.NOBODY, null,
                Instant.now()));
    }

    @Test
    @DisplayName("a deleted root's jobs are cancelled, a running one at its next heartbeat; their records stay for the index cleanup")
    void rootDeleted() {
        DocumentJob running = job("conv-1", "root-1");
        DocumentJob claimed = store.claim(running.id(), "node", Instant.now()).orElseThrow();
        job("conv-2", "root-1");
        DocumentJob other = job("conv-1", "root-2");

        listener.onRootDeleted(new AttachmentRootDeleted("root-1", OwnerScope.CONVERSATION, "conv-1", "u"));
        assertEquals(List.of(State.CANCELLED, State.CANCELLED), store.findByRoot("root-1", 10).stream().map(DocumentJob::state).toList());
        assertFalse(store.heartbeat(running.id(), "node", claimed.claims(), Progress.NONE, Instant.now()));
        assertEquals(State.QUEUED, store.read(other.id()).orElseThrow().state());
    }

    @Test
    @DisplayName("an owner change moves the root's jobs to the new owner key")
    void ownerChanged() {
        DocumentJob job = job("conv-1", "root-1");
        listener.onOwnerChanged(new AttachmentOwnerChanged("root-1", "conv-1", "space-tenant", OwnerScope.USER));
        DocumentJob read = store.read(job.id()).orElseThrow();
        assertEquals("space-tenant", read.ownerKey());
        assertEquals(OwnerScope.USER, read.ownerScope());
    }

    @Test
    @DisplayName("observers never throw")
    void neverThrows() {
        IDocumentJobStore broken = mock(IDocumentJobStore.class);
        doThrow(new DocumentJobStoreException("down")).when(broken).cancelByRoot(any());
        doThrow(new DocumentJobStoreException("down")).when(broken).rekeyOwner(any(), any(), any());
        DocumentJobLifecycleListener failing = new DocumentJobLifecycleListener(broken);
        assertDoesNotThrow(() -> failing.onRootDeleted(new AttachmentRootDeleted("r", OwnerScope.CONVERSATION, "c", null)));
        assertDoesNotThrow(() -> failing.onOwnerChanged(new AttachmentOwnerChanged("r", "c", "n", OwnerScope.USER)));
        assertDoesNotThrow(() -> failing.onRootDeleted(null));
    }
}
