/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import ai.labs.eddi.engine.attachments.AttachmentOwnerChanged;
import ai.labs.eddi.engine.attachments.AttachmentRootDeleted;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.attachments.LibraryEntry;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.job.DocumentJob.ActingAs;
import ai.labs.eddi.engine.documents.job.DocumentJob.Stage;
import ai.labs.eddi.engine.documents.library.DocumentCardWriter;
import ai.labs.eddi.engine.documents.library.LibraryIdentity;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("DocumentReconciler")
class DocumentReconcilerTest {

    private static final String USER = "user-6aba70011a25f8be";
    private static final String LIBRARY = LibraryIdentity.ownerKeyOf(USER);
    private static final Instant WRITTEN = Instant.parse("2026-12-20T10:00:00Z");

    private final Map<String, OwnerRef> owners = new HashMap<>();
    private final List<AttachmentRootDeleted> deleted = new ArrayList<>();
    private final List<AttachmentOwnerChanged> chunksRemoved = new ArrayList<>();
    private InMemoryDocumentJobStore jobs;
    private IAttachmentStore attachments;
    private IUserMemoryStore memories;
    private DocumentReconciler reconciler;

    @BeforeEach
    void setUp() throws Exception {
        jobs = new InMemoryDocumentJobStore();
        attachments = mock(IAttachmentStore.class);
        when(attachments.currentOwners(any())).thenAnswer(call -> new HashMap<>(owners));
        memories = mock(IUserMemoryStore.class);
        when(memories.deleteEntryIfUnchanged(anyString(), any())).thenReturn(true);
        reconciler = new DocumentReconciler(jobs, instance(attachments), instance(memories), event -> {
            deleted.add(event);
            jobs.deleteByRoot(event.rootRef());
        }, chunksRemoved::add);
    }

    @SuppressWarnings("unchecked")
    private static <T> Instance<T> instance(T bean) {
        Instance<T> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(true);
        when(instance.get()).thenReturn(bean);
        return instance;
    }

    private DocumentJob job(String ownerKey, String root, String config) {
        return jobs.create(DocumentJob.queued(OwnerScope.CONVERSATION, ownerKey, root, List.of(Stage.OUTLINE), config,
                new ActingAs(USER, List.of(), null), USER, WRITTEN));
    }

    private static UserMemoryEntry card(String id, String storageRef) {
        LibraryEntry entry = entry(storageRef, null);
        UserMemoryEntry card = DocumentCardWriter.card(USER, entry);
        return new UserMemoryEntry(id, USER, card.key(), card.value(), card.category(), card.visibility(), null, List.of(), null, false, 0, WRITTEN,
                WRITTEN);
    }

    private static LibraryEntry entry(String storageRef, Instant removedAt) {
        return new LibraryEntry(storageRef, "Report", "report", OwnerScope.USER, LIBRARY, null, USER, "r.pdf", "application/pdf", 10, 1, WRITTEN,
                WRITTEN, removedAt, null);
    }

    @Test
    @DisplayName("a job whose owner change was lost moves to its root's owner; one that is right is left alone")
    void lostOwnerChange() {
        DocumentJob stale = job("conv-1", "root-1", "a");
        DocumentJob second = job("conv-1", "root-1", "b");
        DocumentJob right = job("conv-2", "root-2", "a");
        owners.put("root-1", new OwnerRef(OwnerScope.USER, LIBRARY, USER));
        owners.put("root-2", new OwnerRef(OwnerScope.CONVERSATION, "conv-2", USER));

        assertEquals(2, reconciler.reconcile());

        for (DocumentJob moved : List.of(stale, second)) {
            assertEquals(LIBRARY, jobs.read(moved.id()).orElseThrow().ownerKey());
            assertEquals(OwnerScope.USER, jobs.read(moved.id()).orElseThrow().ownerScope());
        }
        assertEquals(right, jobs.read(right.id()).orElseThrow());
        assertEquals(List.of(new AttachmentOwnerChanged("root-1", "conv-1", LIBRARY, OwnerScope.USER)), chunksRemoved, "once per root");
        assertTrue(deleted.isEmpty());
        assertEquals(0, reconciler.reconcile(), "nothing is left to do");
    }

    @Test
    @DisplayName("a root that moved on while the pass ran keeps the later owner on its job")
    void concurrentMove() {
        DocumentJob job = job("conv-1", "root-1", "a");
        when(attachments.currentOwners(any())).thenAnswer(call -> {
            jobs.rekeyOwner("root-1", "team-1", OwnerScope.TEAM);
            return Map.of("root-1", new OwnerRef(OwnerScope.USER, LIBRARY, USER));
        });

        assertEquals(0, reconciler.reconcile());

        assertEquals("team-1", jobs.read(job.id()).orElseThrow().ownerKey());
    }

    @Test
    @DisplayName("a root that is gone is announced as deleted again, once")
    void lostDeletion() {
        job("conv-1", "root-1", "a");
        job("conv-1", "root-1", "b");

        assertEquals(1, reconciler.reconcile());

        assertEquals(List.of(new AttachmentRootDeleted("root-1", OwnerScope.CONVERSATION, "conv-1", null)), deleted);
        assertTrue(jobs.findByRoot("root-1", 10).isEmpty());
    }

    @Test
    @DisplayName("a failed owner read, or an owner scope this release does not know, changes nothing")
    void failedRead() {
        DocumentJob job = job("conv-1", "root-1", "a");
        when(attachments.currentOwners(any())).thenThrow(new IllegalStateException("database unreachable"));
        assertEquals(0, reconciler.reconcile());

        doReturn(Map.of("root-1", new OwnerRef(null, "somewhere", USER))).when(attachments).currentOwners(any());
        assertEquals(0, reconciler.reconcile());

        assertEquals(job, jobs.read(job.id()).orElseThrow());
        assertTrue(deleted.isEmpty());
        assertTrue(chunksRemoved.isEmpty());
    }

    @Test
    @DisplayName("a pass is bounded; the next one goes on behind it, also after a failure")
    void boundedPasses() {
        for (int i = 0; i < DocumentReconciler.JOBS_PER_PASS + 5; i++) {
            job("conv-1", "root-" + i, "a");
            owners.put("root-" + i, new OwnerRef(OwnerScope.USER, LIBRARY, USER));
        }
        when(attachments.currentOwners(any())).thenThrow(new IllegalStateException("down")).thenAnswer(call -> new HashMap<>(owners));

        assertEquals(0, reconciler.reconcile());
        assertEquals(5, reconciler.reconcile());
        assertEquals(DocumentReconciler.JOBS_PER_PASS, reconciler.reconcile(), "and starts over");
    }

    @Test
    @DisplayName("the card of a document that is gone or removed is deleted, as it was read; a live one's stays")
    void cards() throws Exception {
        when(memories.pageOfDocumentCards(isNull(), anyInt())).thenReturn(List.of(card("m1", "gone"), card("m2", "live"), card("m3", "removed")));
        when(attachments.pageOfLibrary(eq(LIBRARY), isNull(), anyInt())).thenReturn(List.of(entry("live", null), entry("removed", WRITTEN)));

        assertEquals(2, reconciler.reconcile());

        verify(memories).deleteEntryIfUnchanged("m1", WRITTEN);
        verify(memories).deleteEntryIfUnchanged("m3", WRITTEN);
        verify(memories, never()).deleteEntryIfUnchanged(eq("m2"), any());
    }

    @Test
    @DisplayName("a library that cannot be read costs no card")
    void cardsOfAnUnreadableLibrary() throws Exception {
        when(memories.pageOfDocumentCards(isNull(), anyInt())).thenReturn(List.of(card("m1", "live")));
        when(attachments.pageOfLibrary(any(), any(), anyInt())).thenThrow(new IllegalStateException("database unreachable"));

        assertEquals(0, reconciler.reconcile());

        verify(memories, never()).deleteEntryIfUnchanged(anyString(), any());
    }
}
