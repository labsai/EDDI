/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.job.DocumentJob.ActingAs;
import ai.labs.eddi.engine.documents.job.DocumentJob.Progress;
import ai.labs.eddi.engine.documents.job.DocumentJob.Stage;
import ai.labs.eddi.engine.documents.job.DocumentJob.State;
import ai.labs.eddi.engine.documents.job.DocumentProcessing.Phase;
import ai.labs.eddi.engine.documents.job.DocumentProcessing.Status;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.eq;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DocumentProcessingTest {

    private static final String CONV = "64b7f0c2a1d3e4f5a6b7c8d9";
    private static final String OWNER_CONV = "64b7f0c2a1d3e4f5a6b7c8da";
    private static final String ROOT = "65a1b2c3d4e5f60718293a4b";
    private static final Instant NOW = Instant.parse("2026-12-07T10:00:00Z");

    private DocumentJobService jobs;
    private IAttachmentStore store;
    private DocumentProcessing processing;

    @BeforeEach
    void setUp() throws Exception {
        jobs = mock(DocumentJobService.class);
        store = mock(IAttachmentStore.class);
        processing = new DocumentProcessing(() -> jobs, () -> store, () -> 40);
        when(jobs.statusOfRootWithout(eq(ROOT), any())).thenReturn(List.of());
        // A grantee conversation reads a file another conversation owns.
        when(store.ownerOf(ROOT, CONV)).thenReturn(new OwnerRef(OwnerScope.CONVERSATION, OWNER_CONV, "owner"));
    }

    private static DocumentJob job(State state, List<Stage> stages, String reason) {
        return new DocumentJob("65a1b2c3d4e5f60718293a99", OwnerScope.CONVERSATION, OWNER_CONV, ROOT, stages, "h", state,
                new ActingAs("owner", List.of(), null), "owner", null, null, 0, 0, new Progress(2, List.of(), 100, 400, 0.0), reason, NOW, NOW);
    }

    @Test
    void aRequestIsForTheRootsOwnerWithTheReadingStagesAndTheWindowHash() {
        when(jobs.request(any())).thenReturn(new DocumentJobService.RequestResult(job(State.QUEUED, DocumentProcessing.STAGES, null), null, null));

        Status status = processing.request(ROOT, CONV, "user-1");

        ArgumentCaptor<DocumentJobService.Request> request = ArgumentCaptor.forClass(DocumentJobService.Request.class);
        verify(jobs).request(request.capture());
        assertEquals(OWNER_CONV, request.getValue().ownerKey());
        assertEquals(List.of(Stage.OUTLINE, Stage.STRUCTURE), List.copyOf(request.getValue().stages()));
        assertEquals("structure-v1:window-pages=40", request.getValue().configHash());
        assertEquals("user-1", request.getValue().actingAs().userId());
        assertEquals(Phase.QUEUED, status.phase());
    }

    @Test
    void aFailedJobIsReportedAndNeverReopened() {
        when(jobs.statusOfRootWithout(eq(ROOT), any()))
                .thenReturn(List.of(job(State.FAILED, DocumentProcessing.STAGES, DocumentJob.REASON_ATTEMPTS_EXHAUSTED)));

        Status status = processing.request(ROOT, CONV, "user-1");

        verify(jobs, never()).request(any());
        assertEquals(Phase.FAILED, status.phase());
        assertTrue(status.sentence().contains("max-attempts"), status.sentence());
    }

    @Test
    void indexAndSummaryJobsAreNeverAskedForAsTheReadingJob() {
        // Both read the structure too, but their failure is their own: the query
        // leaves them out, however many there are.
        processing.status(ROOT);

        verify(jobs).statusOfRootWithout(ROOT, Set.of(Stage.INDEX, Stage.SUMMARY));
    }

    @Test
    void aJobOfOtherStagesDoesNotCount() {
        when(jobs.statusOfRootWithout(eq(ROOT), any())).thenReturn(List.of(job(State.READY, List.of(Stage.SUMMARY), null)));

        assertEquals(Phase.NOT_STARTED, processing.status(ROOT).phase());
    }

    @Test
    void howAJobEndedIsItsReasonAlone() {
        assertNull(processing.ended(ROOT), "nobody asked for it");
        for (State state : List.of(State.RUNNING, State.READY)) {
            when(jobs.statusOfRootWithout(eq(ROOT), any())).thenReturn(List.of(job(state, DocumentProcessing.STAGES, "an older reason")));
            assertNull(processing.ended(ROOT), state.name());
        }
        when(jobs.statusOfRootWithout(eq(ROOT), any())).thenReturn(List.of(job(State.FAILED, DocumentProcessing.STAGES, "time was up")));
        assertEquals("failed: time was up", processing.ended(ROOT));
        when(jobs.statusOfRootWithout(eq(ROOT), any())).thenReturn(List.of(job(State.CANCELLED, DocumentProcessing.STAGES, "erased")));
        assertEquals("stopped: erased", processing.ended(ROOT));
        when(jobs.statusOfRootWithout(eq(ROOT), any())).thenReturn(List.of(job(State.FAILED, DocumentProcessing.STAGES, null)));
        assertEquals("failed.", processing.ended(ROOT));
        when(jobs.statusOfRootWithout(eq(ROOT), any())).thenThrow(new IllegalStateException("db down"));
        assertNull(processing.ended(ROOT));
    }

    @Test
    void aLibraryDocumentIsNotRequested() throws Exception {
        when(store.ownerOf(ROOT, CONV)).thenReturn(new OwnerRef(OwnerScope.USER, "space-1", "owner"));

        Status status = processing.request(ROOT, CONV, "user-1");

        verify(jobs, never()).request(any());
        assertEquals(Phase.UNAVAILABLE, status.phase());
        assertTrue(status.sentence().contains("library"), status.sentence());
    }

    @Test
    void aRefusalNamesItsLimit() {
        when(jobs.request(any())).thenReturn(new DocumentJobService.RequestResult(null, DocumentJobService.Refusal.QUEUED_PER_USER,
                "Document processing was not started: (eddi.documents.processing.max-queued-per-user)."));

        Status status = processing.request(ROOT, CONV, "user-1");

        assertEquals(Phase.UNAVAILABLE, status.phase());
        assertTrue(status.sentence().contains("max-queued-per-user"), status.sentence());
    }

    @Test
    void progressIsReported() {
        when(jobs.statusOfRootWithout(eq(ROOT), any())).thenReturn(List.of(job(State.RUNNING, DocumentProcessing.STAGES, null)));

        Status status = processing.status(ROOT);

        assertEquals(Phase.RUNNING, status.phase());
        assertEquals(100, status.pagesDone());
        assertEquals(400, status.pagesTotal());
        assertTrue(status.sentence().contains("100 of 400 pages read"), status.sentence());
    }

    @Test
    void withoutAJobServiceNothingIsKnown() {
        var none = new DocumentProcessing(() -> null, () -> store, () -> 50);

        assertEquals(Phase.UNAVAILABLE, none.status(ROOT).phase());
        assertEquals(Phase.UNAVAILABLE, none.request(ROOT, CONV, "u").phase());
    }

    @Test
    void howAJobEndedComesFromOneReadOfTheJob() {
        // Read again, the job has been reopened and cancelled in between
        when(jobs.statusOfRootWithout(eq(ROOT), any()))
                .thenReturn(List.of(job(State.FAILED, DocumentProcessing.STAGES, "time was up")))
                .thenReturn(List.of(job(State.CANCELLED, DocumentProcessing.STAGES, "It was cancelled.")));

        assertEquals("failed: time was up", processing.ended(ROOT));
    }
}
