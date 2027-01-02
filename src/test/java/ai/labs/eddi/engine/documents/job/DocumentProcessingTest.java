/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.index.DocumentIndexEligibility.Reference;
import ai.labs.eddi.engine.documents.index.DocumentIndexJobs;
import ai.labs.eddi.engine.documents.job.DocumentJob.ActingAs;
import ai.labs.eddi.engine.documents.job.DocumentJob.Progress;
import ai.labs.eddi.engine.documents.job.DocumentJob.Stage;
import ai.labs.eddi.engine.documents.job.DocumentJob.State;
import ai.labs.eddi.engine.documents.job.DocumentProcessing.Phase;
import ai.labs.eddi.engine.documents.job.DocumentProcessing.Status;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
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
                new ActingAs("owner", List.of(), null), "owner", null, null, 0, 0, 0, new Progress(2, List.of(), 100, 400, 0.0), reason, NOW, NOW);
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
    void aJobThatFailedForGoodIsReportedAndNotReopened() {
        when(jobs.statusOfRootWithout(eq(ROOT), any()))
                .thenReturn(List.of(job(State.FAILED, DocumentProcessing.STAGES, DocumentJob.REASON_ATTEMPTS_EXHAUSTED)));

        Status status = processing.request(ROOT, CONV, "user-1");

        verify(jobs, never()).request(any());
        assertEquals(Phase.FAILED, status.phase());
        assertTrue(status.sentence().contains("max-attempts"), status.sentence());
    }

    @Test
    void aJobThatMayRunAgainIsAskedForAgain() {
        DocumentJob failed = job(State.FAILED, DocumentProcessing.STAGES, DocumentJob.outageReason(3, "the attachment store could not be read"));
        when(jobs.statusOfRootWithout(eq(ROOT), any())).thenReturn(List.of(failed));
        when(jobs.mayRunAgain(failed)).thenReturn(true);
        when(jobs.request(any())).thenReturn(new DocumentJobService.RequestResult(job(State.QUEUED, DocumentProcessing.STAGES, null), null, null));

        assertEquals(Phase.FAILED, processing.status(ROOT).phase(), "looking asks for nothing");
        verify(jobs, never()).request(any());
        assertEquals(Phase.QUEUED, processing.request(ROOT, CONV, "user-1").phase());
        ArgumentCaptor<DocumentJobService.Request> request = ArgumentCaptor.forClass(DocumentJobService.Request.class);
        verify(jobs).request(request.capture());
        assertEquals(failed, request.getValue().judged(), "bound to the end it judged");
    }

    @Test
    @DisplayName("whether a job may run again is asked of the job a request would put back: the one for the current window size")
    void anotherWindowSizesJobDoesNotAnswer() {
        String outage = DocumentJob.outageReason(3, "the document store could not be reached");
        DocumentJob oldOne = hashed("structure-v1:window-pages=25", State.FAILED, outage);
        DocumentJob current = hashed("structure-v1:window-pages=40", State.FAILED, DocumentJob.REASON_ATTEMPTS_EXHAUSTED);
        when(jobs.statusOfRootWithout(eq(ROOT), any())).thenReturn(List.of(oldOne, current)); // newest first
        when(jobs.mayRunAgain(oldOne)).thenReturn(true);

        Status status = processing.request(ROOT, CONV, "user-1");
        verify(jobs, never()).request(any());
        assertTrue(status.sentence().contains("max-attempts"), status.sentence());

        // The other way round: the old one failed for good, the current one may run
        // again.
        oldOne = hashed("structure-v1:window-pages=25", State.FAILED, DocumentJob.REASON_ATTEMPTS_EXHAUSTED);
        DocumentJob again = hashed("structure-v1:window-pages=40", State.FAILED, outage);
        when(jobs.statusOfRootWithout(eq(ROOT), any())).thenReturn(List.of(oldOne, again));
        when(jobs.mayRunAgain(again)).thenReturn(true);
        when(jobs.request(any())).thenReturn(new DocumentJobService.RequestResult(hashed("x", State.QUEUED, null), null, null));
        assertEquals(Phase.QUEUED, processing.request(ROOT, CONV, "user-1").phase());
    }

    @Test
    @DisplayName("a document read with another window size is read, whatever became of the current size's job")
    void readUnderAnotherWindowSize() {
        when(jobs.statusOfRootWithout(eq(ROOT), any())).thenReturn(List.of(hashed("structure-v1:window-pages=25", State.READY, null),
                hashed("structure-v1:window-pages=40", State.FAILED, "x")));
        assertEquals(Phase.READY, processing.status(ROOT).phase());
    }

    @Test
    @DisplayName("a job that waits says what for, not that it was interrupted")
    void waitingJobSaysWhy() {
        when(jobs.statusOfRootWithout(eq(ROOT), any()))
                .thenReturn(List.of(hashed("h", State.QUEUED, "the working disk space for large documents is in use")));
        assertTrue(processing.status(ROOT).sentence().contains("delayed: the working disk space for large documents is in use; it is tried again"),
                processing.status(ROOT).sentence());
    }

    private static DocumentJob hashed(String hash, State state, String reason) {
        return new DocumentJob("65a1b2c3d4e5f60718293a99", OwnerScope.CONVERSATION, OWNER_CONV, ROOT, DocumentProcessing.STAGES, hash, state,
                new ActingAs("owner", List.of(), null), "owner", null, null, 0, 0, 0, new Progress(2, List.of(), 100, 400, 0.0), reason, NOW, NOW);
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

    private static final Reference INDEX = new Reference("65f0aa11bb22cc33dd44ee77", null);

    private static DocumentJob reading(State state, int pagesDone) {
        return with(state, DocumentProcessing.STAGES, "structure-v1:window-pages=40", pagesDone, List.of());
    }

    private static DocumentJob indexing(State state, int pagesDone, String... failedWindows) {
        return with(state, DocumentIndexJobs.STAGES, DocumentIndexJobs.configHash("structure-v1:window-pages=40", INDEX, OWNER_CONV), pagesDone,
                List.of(failedWindows));
    }

    private static DocumentJob with(State state, List<Stage> stages, String hash, int pagesDone, List<String> failedWindows) {
        return new DocumentJob("65a1b2c3d4e5f60718293a99", OwnerScope.CONVERSATION, OWNER_CONV, ROOT, stages, hash, state,
                new ActingAs("owner", List.of(), null), "owner", null, null, 0, 0, 0, new Progress(1, failedWindows, pagesDone, 130, 0.0), null, NOW,
                NOW);
    }

    private void jobs(DocumentJob reading, DocumentJob... others) {
        when(jobs.statusOfRootWithout(ROOT, Set.of(Stage.INDEX, Stage.SUMMARY))).thenReturn(reading == null ? List.of() : List.of(reading));
        List<DocumentJob> all = new ArrayList<>(List.of(others));
        if (reading != null) {
            all.add(reading);
        }
        when(jobs.statusOfRootWithout(ROOT, Set.of(Stage.SUMMARY))).thenReturn(all);
    }

    @Test
    @DisplayName("an index job at work answers before a reading job that ended, and none is asked for beside it")
    void activeIndexBeforeAFailedReading() {
        DocumentJob failed = reading(State.FAILED, 20);
        jobs(failed, indexing(State.RUNNING, 60));
        when(jobs.mayRunAgain(failed)).thenReturn(true);

        Status status = processing.request(ROOT, CONV, "user-1");

        assertEquals(Phase.RUNNING, status.phase());
        assertEquals(60, status.pagesDone());
        verify(jobs, never()).request(any());
    }

    @Test
    @DisplayName("an ended index job that read further does not hide one at work")
    void endedIndexDoesNotHideAnActiveOne() {
        jobs(null, indexing(State.FAILED, 100), indexing(State.RUNNING, 10));

        Status status = processing.request(ROOT, CONV, "user-1");

        assertEquals(Phase.RUNNING, status.phase());
        verify(jobs, never()).request(any());
    }

    @Test
    @DisplayName("while an index job reads the document, no reading job is asked for beside it, and its pages count")
    void anIndexJobReadsTheDocument() {
        for (State active : List.of(State.QUEUED, State.RUNNING)) {
            jobs(null, indexing(active, 100));

            Status status = processing.request(ROOT, CONV, "user-1");

            assertEquals(active.name(), status.phase().name());
            assertEquals(100, status.pagesDone());
            assertEquals(130, status.pagesTotal());
        }
        verify(jobs, never()).request(any());
    }

    @Test
    @DisplayName("beside a reading job that still waits, the pages the index job read are reported")
    void progressIsWhatIsRead() {
        jobs(reading(State.QUEUED, 0), indexing(State.RUNNING, 100));
        assertEquals(Phase.RUNNING, processing.status(ROOT).phase());
        assertEquals(100, processing.status(ROOT).pagesDone());

        jobs(reading(State.QUEUED, 0), indexing(State.FAILED, 100));
        assertEquals(Phase.QUEUED, processing.status(ROOT).phase());
        assertEquals(100, processing.status(ROOT).pagesDone());

        jobs(reading(State.RUNNING, 120), indexing(State.QUEUED, 100));
        assertEquals(120, processing.status(ROOT).pagesDone());
    }

    @Test
    @DisplayName("once the index job has read every page the document is ready, whatever became of the index")
    void readByTheIndexJob() {
        for (State state : List.of(State.RUNNING, State.QUEUED, State.READY, State.FAILED)) {
            jobs(reading(State.QUEUED, 0), indexing(state, 130));
            assertEquals(Phase.READY, processing.status(ROOT).phase(), state.name());
            jobs(null, indexing(state, 130, "w1-40"));
            assertEquals(Phase.PARTIAL, processing.request(ROOT, CONV, "user-1").phase(), state.name());
        }
        verify(jobs, never()).request(any());
    }

    @Test
    @DisplayName("an index job that ended before it had read the document leaves the reading to a job of its own")
    void anEndedIndexJobReadsNoMore() {
        when(jobs.request(any())).thenReturn(new DocumentJobService.RequestResult(reading(State.QUEUED, 0), null, null));
        jobs(null, indexing(State.FAILED, 100));

        assertEquals(Phase.NOT_STARTED, processing.status(ROOT).phase());
        assertEquals(Phase.QUEUED, processing.request(ROOT, CONV, "user-1").phase());
        verify(jobs).request(any());
    }

    @Test
    @DisplayName("an index job that cut the document into other windows does not count")
    void otherWindowsDoNotCount() {
        jobs(null, with(State.RUNNING, DocumentIndexJobs.STAGES, DocumentIndexJobs.configHash("structure-v1:window-pages=4", INDEX, OWNER_CONV),
                100, List.of()));

        assertEquals(Phase.NOT_STARTED, processing.status(ROOT).phase());
    }

    @Test
    @DisplayName("a job parked by the daily page limit says so, and when it continues")
    void waitsForTomorrow() {
        DocumentJob parked = reading(State.QUEUED, 100);
        jobs(parked);
        when(jobs.waitsForDailyPages(parked)).thenReturn(true);

        Status status = processing.status(ROOT);

        assertEquals(Phase.QUEUED, status.phase());
        assertTrue(status.sentence().startsWith("queued: 100 of 130 pages read; "), status.sentence());
        assertTrue(status.sentence().contains("eddi.documents.processing.max-pages-per-user-per-day"), status.sentence());
        assertTrue(status.sentence().endsWith("continues after midnight UTC."), status.sentence());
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

    @Test
    @DisplayName("whether a user's data may not be processed is the job service's answer")
    void restricted() {
        when(jobs.processingRestricted("u")).thenReturn(true);
        assertTrue(processing.restricted("u"));
        assertFalse(processing.restricted("v"));
        assertFalse(new DocumentProcessing(() -> null, () -> store, () -> 50).restricted("u"));
    }
}
