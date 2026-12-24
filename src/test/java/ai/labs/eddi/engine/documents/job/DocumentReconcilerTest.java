/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.engine.attachments.AttachmentOwnerChanged;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.attachments.LibraryEntry;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.index.DocumentIndexDirectory;
import ai.labs.eddi.engine.documents.index.DocumentIndexDirectory.Index;
import ai.labs.eddi.engine.documents.index.DocumentIndexEligibility.Reference;
import ai.labs.eddi.engine.documents.index.DocumentIndexJobs;
import ai.labs.eddi.engine.documents.index.DocumentIndexLifecycleListener;
import ai.labs.eddi.engine.documents.index.DocumentIndexing;
import ai.labs.eddi.engine.documents.job.DocumentJob.ActingAs;
import ai.labs.eddi.engine.documents.job.DocumentJob.Progress;
import ai.labs.eddi.engine.documents.job.DocumentJob.Stage;
import ai.labs.eddi.engine.documents.job.DocumentJob.State;
import ai.labs.eddi.engine.documents.job.DocumentReconciler.Outcome;
import ai.labs.eddi.engine.documents.job.IDocumentJobStore.JobPage;
import ai.labs.eddi.engine.documents.library.DocumentCardWriter;
import ai.labs.eddi.engine.documents.library.LibraryIdentity;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.modules.rag.RagIngestionService;
import ai.labs.eddi.modules.rag.RagIngestionService.DeleteOutcome;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("DocumentReconciler")
class DocumentReconcilerTest {

    private static final String USER = "user-6aba70011a25f8be";
    private static final String LIBRARY = LibraryIdentity.ownerKeyOf(USER);
    private static final Instant WRITTEN = Instant.parse("2026-12-20T10:00:00Z");

    private final Map<String, OwnerRef> owners = new HashMap<>();
    private final List<String> deleted = new ArrayList<>();
    private boolean indexBusy;
    private final List<AttachmentOwnerChanged> chunksRemoved = new ArrayList<>();
    private final AtomicLong clock = new AtomicLong();
    private long chunkDeleteTime;
    private long cleanupTime;
    private String failingRoot;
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
        reconciler = new DocumentReconciler(jobs, instance(attachments), instance(memories), () -> root -> {
            deleted.add(root);
            clock.addAndGet(cleanupTime);
            if (indexBusy) {
                return false;
            }
            jobs.deleteReadableByRoot(root);
            return true;
        }, () -> event -> {
            if (event.rootRef().equals(failingRoot)) {
                throw new IllegalStateException("index unreachable");
            }
            chunksRemoved.add(event);
            clock.addAndGet(chunkDeleteTime);
            return true;
        }, clock::get);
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

        assertEquals(2, reconciler.reconcile().repaired());

        for (DocumentJob moved : List.of(stale, second)) {
            assertEquals(LIBRARY, jobs.read(moved.id()).orElseThrow().ownerKey());
            assertEquals(OwnerScope.USER, jobs.read(moved.id()).orElseThrow().ownerScope());
        }
        assertEquals(right, jobs.read(right.id()).orElseThrow());
        assertEquals(List.of(new AttachmentOwnerChanged("root-1", "conv-1", LIBRARY, OwnerScope.USER)), chunksRemoved, "once per root");
        assertTrue(deleted.isEmpty());
        assertEquals(0, reconciler.reconcile().repaired(), "nothing is left to do");
    }

    @Test
    @DisplayName("a root that moved on while the pass ran keeps the later owner on its job")
    void concurrentMove() {
        DocumentJob job = job("conv-1", "root-1", "a");
        when(attachments.currentOwners(any())).thenAnswer(call -> {
            jobs.rekeyOwner("root-1", "team-1", OwnerScope.TEAM);
            return Map.of("root-1", new OwnerRef(OwnerScope.USER, LIBRARY, USER));
        });

        assertEquals(0, reconciler.reconcile().repaired());

        assertEquals("team-1", jobs.read(job.id()).orElseThrow().ownerKey());
    }

    @Test
    @DisplayName("a root that is gone is cleaned up, once per pass")
    void lostDeletion() {
        job("conv-1", "root-1", "a");
        job("conv-1", "root-1", "b");

        assertEquals(1, reconciler.reconcile().repaired());

        assertEquals(List.of("root-1"), deleted);
        assertTrue(jobs.findByRoot("root-1", 10).isEmpty());
    }

    @Test
    @DisplayName("a gone root whose chunks could not be removed keeps its jobs, cancelled, and the next pass finds it again")
    void unfinishedDeletionIsFoundAgain() {
        DocumentJob running = job("conv-1", "root-1", "a");
        DocumentJob claimed = jobs.claim(running.id(), "node", WRITTEN).orElseThrow();
        indexBusy = true;

        assertEquals(0, reconciler.reconcile().repaired(), "nothing is put right yet");

        assertEquals(State.CANCELLED, jobs.read(running.id()).orElseThrow().state());
        assertFalse(jobs.heartbeat(running.id(), "node", claimed.claims(), Progress.NONE, WRITTEN), "its runner stops");

        indexBusy = false;
        assertEquals(1, reconciler.reconcile().repaired());
        assertEquals(List.of("root-1", "root-1"), deleted);
        assertTrue(jobs.findByRoot("root-1", 10).isEmpty());
    }

    @Test
    @DisplayName("a failed owner read, or an owner scope this release does not know, changes nothing")
    void failedRead() {
        DocumentJob job = job("conv-1", "root-1", "a");
        when(attachments.currentOwners(any())).thenThrow(new IllegalStateException("database unreachable"));
        assertEquals(0, reconciler.reconcile().repaired());

        doReturn(Map.of("root-1", new OwnerRef(null, "somewhere", USER))).when(attachments).currentOwners(any());
        assertEquals(0, reconciler.reconcile().repaired());

        assertEquals(job, jobs.read(job.id()).orElseThrow());
        assertTrue(deleted.isEmpty());
        assertTrue(chunksRemoved.isEmpty());
    }

    @Test
    @DisplayName("a lost move whose chunks could not be removed is not settled: the job keeps the former owner and the next pass tries again")
    void unfinishedMoveIsFoundAgain() {
        var directory = mock(DocumentIndexDirectory.class);
        when(directory.cached()).thenReturn(List.of(new Index("index-1", new RagConfiguration())));
        var ingestion = mock(RagIngestionService.class);
        when(ingestion.deleteByDocumentId(eq("index-1"), any(), eq("root-1"))).thenReturn(DeleteOutcome.BUSY);
        var indexing = mock(DocumentIndexing.class);
        // The retries never run: the node stops before they could.
        var index = new DocumentIndexLifecycleListener(directory, ingestion, jobs, indexing, task -> {
        }, Duration.ZERO);
        var over = new DocumentReconciler(jobs, instance(attachments), instance(memories), index);
        DocumentJob job = jobs.create(DocumentJob.queued(OwnerScope.CONVERSATION, "conv-1", "root-1", DocumentIndexJobs.STAGES,
                DocumentIndexJobs.configHash("s", new Reference("index-1", null), "conv-1"), new ActingAs(USER, List.of(), null), USER, WRITTEN));
        owners.put("root-1", new OwnerRef(OwnerScope.USER, LIBRARY, USER));

        assertEquals(new Outcome(0, 1), over.reconcile());
        assertEquals("conv-1", jobs.read(job.id()).orElseThrow().ownerKey(), "the mismatch is still to be seen");
        verifyNoInteractions(indexing);

        when(ingestion.deleteByDocumentId(eq("index-1"), any(), eq("root-1"))).thenReturn(DeleteOutcome.DELETED);
        assertEquals(new Outcome(1, 0), over.reconcile());
        assertEquals(LIBRARY, jobs.read(job.id()).orElseThrow().ownerKey());
        verify(indexing).requestFor(eq(OwnerScope.USER), eq(LIBRARY), eq("root-1"), eq(new Reference("index-1", null)), any(), any());
    }

    @Test
    @DisplayName("a library that cannot be read does not keep another user's cards from being compared")
    void oneUnreadableLibraryDoesNotHoldUpTheOthers() throws Exception {
        String other = "user-other-0a1b2c3d";
        UserMemoryEntry stale = DocumentCardWriter.card(other, entry("gone", null));
        UserMemoryEntry othersCard = new UserMemoryEntry("m3", other, DocumentCardWriter.cardKey(LibraryIdentity.ownerKeyOf(other), "gone"),
                stale.value(), stale.category(), stale.visibility(), null, List.of(), null, false, 0, WRITTEN, WRITTEN);
        when(memories.pageOfDocumentCards(isNull(), anyInt()))
                .thenReturn(List.of(card("m1", "gone"), card("m2", "also-gone"), othersCard));
        when(attachments.pageOfLibrary(eq(LIBRARY), isNull(), anyInt())).thenThrow(new IllegalStateException("unreadable"));
        when(attachments.pageOfLibrary(eq(LibraryIdentity.ownerKeyOf(other)), isNull(), anyInt())).thenReturn(List.of());

        assertEquals(1, reconciler.reconcile().repaired());

        verify(memories).deleteEntryIfUnchanged(eq("m3"), any());
        verify(memories, never()).deleteEntryIfUnchanged(eq("m1"), any());
        verify(memories, never()).deleteEntryIfUnchanged(eq("m2"), any());
        verify(attachments).pageOfLibrary(eq(LIBRARY), isNull(), anyInt()); // read once, not per card
    }

    @Test
    @DisplayName("a pass is bounded; the next one goes on behind it, also after a failure")
    void boundedPasses() {
        for (int i = 0; i < DocumentReconciler.JOBS_PER_PASS + 5; i++) {
            job("conv-1", "root-" + i, "a");
            owners.put("root-" + i, new OwnerRef(OwnerScope.USER, LIBRARY, USER));
        }
        when(attachments.currentOwners(any())).thenThrow(new IllegalStateException("down")).thenAnswer(call -> new HashMap<>(owners));

        assertEquals(0, reconciler.reconcile().repaired());
        assertEquals(5, reconciler.reconcile().repaired());
        assertEquals(DocumentReconciler.JOBS_PER_PASS, reconciler.reconcile().repaired(), "and starts over");
    }

    @Test
    @DisplayName("the card of a document that is gone or removed is deleted, as it was read; a live one's stays")
    void cards() throws Exception {
        when(memories.pageOfDocumentCards(isNull(), anyInt())).thenReturn(List.of(card("m1", "gone"), card("m2", "live"), card("m3", "removed")));
        when(attachments.pageOfLibrary(eq(LIBRARY), isNull(), anyInt())).thenReturn(List.of(entry("live", null), entry("removed", WRITTEN)));

        assertEquals(2, reconciler.reconcile().repaired());

        verify(memories).deleteEntryIfUnchanged("m1", WRITTEN);
        verify(memories).deleteEntryIfUnchanged("m3", WRITTEN);
        verify(memories, never()).deleteEntryIfUnchanged(eq("m2"), any());
    }

    @Test
    @DisplayName("a card with a mail's taint outlives a removal, which can be undone, but not its document")
    void taintedCardOfARemovedDocument() throws Exception {
        when(memories.pageOfDocumentCards(isNull(), anyInt()))
                .thenReturn(List.of(card("m1", "gone").withOrigin(TurnOrigin.EMAIL), card("m2", "removed").withOrigin(TurnOrigin.EMAIL)));
        when(attachments.pageOfLibrary(eq(LIBRARY), isNull(), anyInt())).thenReturn(List.of(entry("removed", WRITTEN)));

        assertEquals(1, reconciler.reconcile().repaired());

        verify(memories).deleteEntryIfUnchanged("m1", WRITTEN);
        verify(memories, never()).deleteEntryIfUnchanged(eq("m2"), any());
    }

    @Test
    @DisplayName("a library that cannot be read costs no card")
    void cardsOfAnUnreadableLibrary() throws Exception {
        when(memories.pageOfDocumentCards(isNull(), anyInt())).thenReturn(List.of(card("m1", "live")));
        when(attachments.pageOfLibrary(any(), any(), anyInt())).thenThrow(new IllegalStateException("database unreachable"));

        assertEquals(0, reconciler.reconcile().repaired());

        verify(memories, never()).deleteEntryIfUnchanged(anyString(), any());
    }

    @Test
    @DisplayName("no job is started once the time is up, and the next pass goes on behind the last one handled")
    void timeBudget() {
        chunkDeleteTime = DocumentReconciler.JOBS_BUDGET.dividedBy(2).plusSeconds(1).toNanos();
        List<DocumentJob> all = new ArrayList<>();
        // More than one page: the pass that stops must not go on behind its page.
        for (int i = 0; i < DocumentReconciler.JOBS_PER_PASS + 1; i++) {
            all.add(job("conv-1", "root-" + i, "a"));
            owners.put("root-" + i, new OwnerRef(OwnerScope.USER, LIBRARY, USER));
        }
        List<String> roots = all.stream().sorted(Comparator.comparing(DocumentJob::id)).map(DocumentJob::rootRef).toList();

        assertEquals(2, reconciler.reconcile().repaired());
        assertEquals(roots.subList(0, 2), chunksRemoved.stream().map(AttachmentOwnerChanged::rootRef).toList());

        assertEquals(2, reconciler.reconcile().repaired());
        assertEquals(roots.subList(0, 4), chunksRemoved.stream().map(AttachmentOwnerChanged::rootRef).toList());

        chunkDeleteTime = 0;
        reconciler.reconcile();
        reconciler.reconcile();
        assertEquals(roots, chunksRemoved.stream().map(AttachmentOwnerChanged::rootRef).toList());
    }

    @Test
    @DisplayName("one job that takes all the time is still handled, so every pass gets further")
    void timeBudgetHandlesAtLeastOne() {
        chunkDeleteTime = DocumentReconciler.JOBS_BUDGET.multipliedBy(2).toNanos();
        for (int i = 0; i < 2; i++) {
            job("conv-1", "root-" + i, "a");
            owners.put("root-" + i, new OwnerRef(OwnerScope.USER, LIBRARY, USER));
        }

        assertEquals(1, reconciler.reconcile().repaired());
        assertEquals(1, reconciler.reconcile().repaired());
    }

    @Test
    @DisplayName("a repair that fails does not keep the other jobs from theirs")
    void failedRepair() {
        failingRoot = "root-0";
        for (int i = 0; i < 3; i++) {
            job("conv-1", "root-" + i, "a");
            owners.put("root-" + i, new OwnerRef(OwnerScope.USER, LIBRARY, USER));
        }

        assertEquals(2, reconciler.reconcile().repaired());

        failingRoot = null;
        assertEquals(1, reconciler.reconcile().repaired());
    }

    @Test
    @DisplayName("deleted roots whose index is down are counted, and hold up neither the other repairs nor the next pages")
    void lastingIndexFailure() throws Exception {
        indexBusy = true;
        cleanupTime = DocumentReconciler.JOBS_BUDGET.toNanos();
        for (int i = 0; i < DocumentReconciler.JOBS_PER_PASS + 1; i++) {
            job("conv-1", "root-" + i, "a");
        }
        List<DocumentJob> all = jobs.page(null, 1000).jobs();
        // The last job of the first page and the one behind it only have to move.
        for (DocumentJob job : all.subList(DocumentReconciler.JOBS_PER_PASS - 1, all.size())) {
            owners.put(job.rootRef(), new OwnerRef(OwnerScope.USER, LIBRARY, USER));
        }
        when(memories.pageOfDocumentCards(isNull(), anyInt())).thenReturn(List.of(card("m1", "gone")));
        when(attachments.pageOfLibrary(eq(LIBRARY), isNull(), anyInt())).thenReturn(List.of());

        assertEquals(new Outcome(2, DocumentReconciler.JOBS_PER_PASS - 1), reconciler.reconcile(), "one job moved and one card removed");
        assertEquals(1, deleted.size(), "the time is up after one");
        assertEquals(new Outcome(2, 0), reconciler.reconcile(), "the next page");
    }

    @Test
    @DisplayName("deleted roots a pass had no time for are the first of the next one")
    void deletedRootsInSeveralPasses() {
        cleanupTime = DocumentReconciler.JOBS_BUDGET.toNanos();
        for (int i = 0; i < DocumentReconciler.JOBS_PER_PASS + 1; i++) {
            job("conv-1", "root-" + i, "a");
        }
        List<String> roots = jobs.page(null, 1000).jobs().stream().map(DocumentJob::rootRef).toList();

        assertEquals(new Outcome(1, DocumentReconciler.JOBS_PER_PASS - 1), reconciler.reconcile());
        assertEquals(new Outcome(1, DocumentReconciler.JOBS_PER_PASS - 1), reconciler.reconcile());

        assertEquals(roots.subList(0, 2), deleted);
    }

    @Test
    @DisplayName("a page of jobs this release cannot read is not the end")
    void unreadablePage() {
        IDocumentJobStore store = mock(IDocumentJobStore.class);
        when(store.page(any(), anyInt())).thenReturn(new JobPage(List.of(), "job-100"));
        var over = new DocumentReconciler(store, instance(attachments), instance(memories), () -> root -> false, () -> chunksRemoved::add,
                clock::get);

        over.reconcile();
        over.reconcile();

        verify(store).page(isNull(), anyInt());
        verify(store).page(eq("job-100"), anyInt());
    }
}
