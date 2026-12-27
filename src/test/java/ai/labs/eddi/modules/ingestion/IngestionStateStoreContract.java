/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.modules.ingestion.IIngestionStateStore.DocumentState;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.IngestionRun;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.OwedRemoval;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.PendingCleanup;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.StateGeneration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The behaviour every {@link IIngestionStateStore} backend must share.
 *
 * <p>
 * Run against both MongoDB and PostgreSQL. A shared contract rather than two
 * parallel suites because the implementations this replaces had quietly drifted
 * apart — one overwrote the first-ingested timestamp on every call while the
 * other preserved it — and nothing failed, because each was only ever tested
 * against itself. A knowledge base that behaves differently depending on which
 * database an operator chose is a support nightmare with no error message.
 */
public interface IngestionStateStoreContract {

    /** A store with no state for the ids this test uses. */
    IIngestionStateStore store();

    /**
     * Sets a document's fencing owner directly, bypassing the store.
     *
     * <p>
     * Needed for exactly one property, and there is no way to reach it through the
     * interface: the partial unique index means a stale {@code RUNNING} run and the
     * run that replaced it can never both exist, so the state the reaper's two
     * writes can be interleaved with cannot be produced by calling {@code startRun}
     * twice. This puts a document in it.
     * </p>
     */
    void forceDocumentOwner(String sourceId, String documentId, String runId);

    String SOURCE = "src-1";
    String OTHER_SOURCE = "src-2";
    String DOC = "https://example.com/docs/intro";

    private String openRun(String sourceId) {
        return store().startRun(sourceId).orElseThrow(() -> new AssertionError("expected to claim a run"));
    }

    private void closeRun(String runId, String sourceId, IngestionRun.Status status) {
        store().finishRun(new IngestionRun(runId, sourceId, status, null, Instant.now(),
                0, 0, 0, 0, 0, 0, 0.0, null));
    }

    @Test
    @DisplayName("reaping a stale run leaves the ownership a replacement run has taken alone")
    default void reapingDoesNotReleaseAnotherRunsOwnership() {
        // The reaper fails the run and releases its documents in two writes, not
        // one. In between, the partial unique index is free: a replacement run can
        // claim the source and stamp every document with its own id. Releasing
        // ownership for the whole source then wipes the live run's fence, and its
        // recordSeen / recordIngested / recordUnreachable / tombstoneMissing all
        // silently match nothing while it carries on crawling and embedding — a run
        // that finishes looking healthy having recorded not one document.
        String stale = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-1", null, null, stale);

        String replacement = "run-that-claimed-the-source-in-between";
        forceDocumentOwner(SOURCE, DOC, replacement);

        assertEquals(1, store().reapStaleRuns(SOURCE, Instant.now().plusSeconds(60)));

        // The assertion that matters: the replacement's own write still lands.
        store().recordIngested(SOURCE, DOC, "hash-2", null, null, replacement);
        assertEquals("hash-2", store().lookup(SOURCE, DOC).orElseThrow().contentHash(),
                "the reaper released a fence it had not taken, so the live run is writing into nothing");
    }

    @Test
    @DisplayName("a superseded run reports nothing as gone, so it deletes nobody's vectors")
    default void supersededRunReportsNothingMissing() {
        // Fencing the miss counter alone is not enough. The counter is shared: a
        // document another run has already bumped to the threshold still satisfies
        // an unfenced search, so a superseded run would hand its caller a list of
        // documents to delete -- and the caller deletes the vectors before anyone
        // checks who owned them. The search has to be fenced as well as the bump.
        String runOne = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash", null, null, runOne);
        closeRun(runOne, SOURCE, IngestionRun.Status.COMPLETED);

        // A run that does not see the document, raising its miss count to one.
        String runTwo = openRun(SOURCE);
        assertTrue(store().bumpAndFindMissing(SOURCE, runTwo, 2).isEmpty(),
                "one miss is below the threshold of two");
        closeRun(runTwo, SOURCE, IngestionRun.Status.COMPLETED);

        // A third run starts, and is then superseded: the document is claimed by
        // someone else while this run is still going.
        String runThree = openRun(SOURCE);
        forceDocumentOwner(SOURCE, DOC, "the-run-that-took-over");

        assertTrue(store().bumpAndFindMissing(SOURCE, runThree, 1).isEmpty(),
                "a run that no longer owns the document must not report it as gone");
        assertFalse(store().lookup(SOURCE, DOC).orElseThrow().tombstoned(),
                "and it must certainly not have tombstoned it");
    }

    // === document state ===

    @Test
    @DisplayName("a document reported as tombstoned says it is tombstoned")
    default void tombstonedDocumentsComeBackTombstoned() {
        String runOne = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash", null, null, runOne);
        closeRun(runOne, SOURCE, IngestionRun.Status.COMPLETED);

        String runTwo = openRun(SOURCE);
        List<DocumentState> gone = store().tombstoneMissing(SOURCE, runTwo, 1);
        closeRun(runTwo, SOURCE, IngestionRun.Status.COMPLETED);

        assertEquals(1, gone.size());
        // The state handed back describes the document after the transition, not
        // before it. One backend read its candidates and marked them in a second
        // call, so every state it returned still said false — and a caller that
        // believed it would have re-reported the same documents next time.
        assertTrue(gone.getFirst().tombstoned(),
                "the returned state must reflect the transition that just happened");
        assertTrue(store().lookup(SOURCE, DOC).orElseThrow().tombstoned());
    }

    @Test
    @DisplayName("a document is reported as newly tombstoned exactly once")
    default void aDocumentIsTombstonedOnlyOnce() {
        String runOne = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash", null, null, runOne);
        closeRun(runOne, SOURCE, IngestionRun.Status.COMPLETED);

        String runTwo = openRun(SOURCE);
        assertEquals(1, store().tombstoneMissing(SOURCE, runTwo, 1).size());
        // Whatever the caller does with the second answer, it must not be told to
        // delete the same document's vectors again — and on a store that reads
        // before it writes, two callers racing here both get the document.
        assertTrue(store().tombstoneMissing(SOURCE, runTwo, 1).isEmpty(),
                "an already-tombstoned document must not be reported again");
        closeRun(runTwo, SOURCE, IngestionRun.Status.COMPLETED);
    }

    @Test
    @DisplayName("an unknown document has no state")
    default void unknownDocumentIsAbsent() {
        assertTrue(store().lookup(SOURCE, DOC).isEmpty());
    }

    @Test
    @DisplayName("null ids are tolerated rather than thrown")
    default void nullIdsAreSafe() {
        assertTrue(store().lookup(null, DOC).isEmpty());
        assertTrue(store().lookup(SOURCE, null).isEmpty());
    }

    @Test
    @DisplayName("recording an ingested document stores its hash and conditional-fetch headers")
    default void recordIngestedStoresState() {
        String runId = openRun(SOURCE);

        store().recordIngested(SOURCE, DOC, "hash-1", "\"etag-1\"", "Wed, 21 Oct 2026 07:28:00 GMT", runId);

        DocumentState state = store().lookup(SOURCE, DOC).orElseThrow();
        assertEquals("hash-1", state.contentHash());
        assertEquals("\"etag-1\"", state.etag());
        assertEquals("Wed, 21 Oct 2026 07:28:00 GMT", state.lastModified());
        assertEquals(runId, state.lastRunId());
        assertEquals(0, state.missedRuns());
        assertFalse(state.tombstoned());
        assertNotNull(state.firstIngestedAt());
        assertNotNull(state.lastIngestedAt());
    }

    @Test
    @DisplayName("a document's citation fingerprint is stored with it, and survives being seen")
    default void citationIsStoredAndKept() {
        String runId = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-1", "\"etag-1\"", null, runId, "cite-1");
        assertEquals("cite-1", store().lookup(SOURCE, DOC).orElseThrow().citationHash());

        store().recordSeen(SOURCE, DOC, runId);
        store().recordSeen(SOURCE, DOC, runId, "\"etag-2\"", null);
        store().recordUnreachable(SOURCE, DOC, runId);
        assertEquals("cite-1", store().lookup(SOURCE, DOC).orElseThrow().citationHash());

        store().recordCitation(SOURCE, DOC, runId, "cite-2");
        DocumentState state = store().lookup(SOURCE, DOC).orElseThrow();
        assertEquals("cite-2", state.citationHash());
        assertEquals("hash-1", state.contentHash(), "only the citation changes");
        assertEquals("\"etag-2\"", state.etag());
        assertFalse(state.tombstoned());
    }

    @Test
    @DisplayName("a document recorded without a citation reads back with none")
    default void citationIsNullWhenNotRecorded() {
        String runId = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-1", null, null, runId);
        assertNull(store().lookup(SOURCE, DOC).orElseThrow().citationHash());

        // Re-ingesting replaces it, like every other column of the row.
        store().recordIngested(SOURCE, DOC, "hash-2", null, null, runId, "cite-1");
        store().recordIngested(SOURCE, DOC, "hash-3", null, null, runId);
        assertNull(store().lookup(SOURCE, DOC).orElseThrow().citationHash());
    }

    @Test
    @DisplayName("recording a citation is fenced, ignores unknown documents, and is purged with the source")
    default void citationIsFencedAndPurged() {
        String oldRun = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-1", null, null, oldRun, "cite-1");
        closeRun(oldRun, SOURCE, IngestionRun.Status.COMPLETED);
        String newRun = openRun(SOURCE);

        store().recordCitation(SOURCE, DOC, oldRun, "stale");
        assertEquals("cite-1", store().lookup(SOURCE, DOC).orElseThrow().citationHash(),
                "a superseded run's write lands nowhere");

        store().recordCitation(SOURCE, "https://example.com/never-ingested", newRun, "cite-x");
        assertTrue(store().lookup(SOURCE, "https://example.com/never-ingested").isEmpty());

        store().purgeSource(SOURCE);
        assertTrue(store().lookup(SOURCE, DOC).isEmpty());
    }

    @Test
    @DisplayName("hasChanged compares against the stored hash")
    default void hasChangedComparesHash() {
        String runId = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-1", null, null, runId);

        DocumentState state = store().lookup(SOURCE, DOC).orElseThrow();
        assertFalse(state.hasChanged("hash-1"));
        assertTrue(state.hasChanged("hash-2"));
    }

    @Test
    @DisplayName("re-ingesting keeps the date the document first entered the knowledge base")
    default void firstIngestedAtIsPreserved() throws Exception {
        String firstRun = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-1", null, null, firstRun);
        Instant originalFirstIngest = store().lookup(SOURCE, DOC).orElseThrow().firstIngestedAt();
        closeRun(firstRun, SOURCE, IngestionRun.Status.COMPLETED);

        Thread.sleep(10);
        String secondRun = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-2", null, null, secondRun);

        DocumentState state = store().lookup(SOURCE, DOC).orElseThrow();
        assertEquals(originalFirstIngest.truncatedTo(ChronoUnit.MILLIS),
                state.firstIngestedAt().truncatedTo(ChronoUnit.MILLIS),
                "firstIngestedAt must survive a re-ingest — it is the document's history, not the last touch");
        assertEquals("hash-2", state.contentHash());
    }

    @Test
    @DisplayName("state is scoped per source, so two sources can hold the same URL")
    default void stateIsScopedPerSource() {
        String runA = openRun(SOURCE);
        String runB = openRun(OTHER_SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-a", null, null, runA);
        store().recordIngested(OTHER_SOURCE, DOC, "hash-b", null, null, runB);

        assertEquals("hash-a", store().lookup(SOURCE, DOC).orElseThrow().contentHash());
        assertEquals("hash-b", store().lookup(OTHER_SOURCE, DOC).orElseThrow().contentHash());
    }

    // === tombstoning ===

    @Test
    @DisplayName("a document missed once is not tombstoned — a blip is not a deletion")
    default void singleMissDoesNotTombstone() {
        String firstRun = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-1", null, null, firstRun);
        closeRun(firstRun, SOURCE, IngestionRun.Status.COMPLETED);

        String secondRun = openRun(SOURCE);
        List<DocumentState> tombstoned = store().tombstoneMissing(SOURCE, secondRun, 2);

        assertTrue(tombstoned.isEmpty(), "one miss must not tombstone when the threshold is 2");
        DocumentState state = store().lookup(SOURCE, DOC).orElseThrow();
        assertEquals(1, state.missedRuns());
        assertFalse(state.tombstoned());
    }

    @Test
    @DisplayName("a document missed as often as the threshold is tombstoned and reported once")
    default void repeatedMissesTombstone() {
        String firstRun = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-1", null, null, firstRun);
        closeRun(firstRun, SOURCE, IngestionRun.Status.COMPLETED);

        String secondRun = openRun(SOURCE);
        store().tombstoneMissing(SOURCE, secondRun, 2);
        closeRun(secondRun, SOURCE, IngestionRun.Status.COMPLETED);

        String thirdRun = openRun(SOURCE);
        List<DocumentState> tombstoned = store().tombstoneMissing(SOURCE, thirdRun, 2);

        assertEquals(1, tombstoned.size(), "the document should be reported as newly tombstoned exactly once");
        assertEquals(DOC, tombstoned.get(0).documentId());
        assertTrue(store().lookup(SOURCE, DOC).orElseThrow().tombstoned());
    }

    @Test
    @DisplayName("an already tombstoned document is never reported again")
    default void tombstoneIsReportedOnlyOnce() {
        String firstRun = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-1", null, null, firstRun);
        closeRun(firstRun, SOURCE, IngestionRun.Status.COMPLETED);

        String secondRun = openRun(SOURCE);
        store().tombstoneMissing(SOURCE, secondRun, 1);
        closeRun(secondRun, SOURCE, IngestionRun.Status.COMPLETED);

        String thirdRun = openRun(SOURCE);
        // Vector deletion is driven by this list; reporting twice would mean
        // deleting vectors that were already gone on every subsequent run.
        assertTrue(store().tombstoneMissing(SOURCE, thirdRun, 1).isEmpty());
    }

    @Test
    @DisplayName("a document seen again resets its miss counter")
    default void seeingADocumentResetsMisses() {
        String firstRun = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-1", null, null, firstRun);
        closeRun(firstRun, SOURCE, IngestionRun.Status.COMPLETED);

        String secondRun = openRun(SOURCE);
        store().tombstoneMissing(SOURCE, secondRun, 3);
        closeRun(secondRun, SOURCE, IngestionRun.Status.COMPLETED);
        assertEquals(1, store().lookup(SOURCE, DOC).orElseThrow().missedRuns());

        String thirdRun = openRun(SOURCE);
        store().recordSeen(SOURCE, DOC, thirdRun);

        assertEquals(0, store().lookup(SOURCE, DOC).orElseThrow().missedRuns());
    }

    @Test
    @DisplayName("a tombstoned document needs re-embedding even when its content is identical")
    default void tombstonedDocumentAlwaysNeedsReIngest() {
        // Tombstoning deleted the document's vectors, so the stored hash no longer
        // describes what the vector store holds. Comparing hashes alone means a page
        // that 404s for two runs and then comes back byte-identical is reported
        // "unchanged" forever and is never retrievable again.
        String firstRun = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-1", null, null, firstRun);
        closeRun(firstRun, SOURCE, IngestionRun.Status.COMPLETED);

        String secondRun = openRun(SOURCE);
        store().tombstoneMissing(SOURCE, secondRun, 1);

        DocumentState tombstoned = store().lookup(SOURCE, DOC).orElseThrow();
        assertTrue(tombstoned.tombstoned());
        assertTrue(tombstoned.hasChanged("hash-1"),
                "identical content still has to be re-embedded once its vectors are gone");
    }

    @Test
    @DisplayName("a tombstoned document that reappears is revived")
    default void reappearingDocumentIsRevived() {
        String firstRun = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-1", null, null, firstRun);
        closeRun(firstRun, SOURCE, IngestionRun.Status.COMPLETED);

        String secondRun = openRun(SOURCE);
        store().tombstoneMissing(SOURCE, secondRun, 1);
        closeRun(secondRun, SOURCE, IngestionRun.Status.COMPLETED);
        assertTrue(store().lookup(SOURCE, DOC).orElseThrow().tombstoned());

        String thirdRun = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-2", null, null, thirdRun);

        DocumentState state = store().lookup(SOURCE, DOC).orElseThrow();
        assertFalse(state.tombstoned(), "a page that came back must be retrievable again");
        assertEquals(0, state.missedRuns());
    }

    @Test
    @DisplayName("tombstoning one source leaves another alone")
    default void tombstoningIsScopedPerSource() {
        String runA = openRun(SOURCE);
        String runB = openRun(OTHER_SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-a", null, null, runA);
        store().recordIngested(OTHER_SOURCE, DOC, "hash-b", null, null, runB);
        closeRun(runA, SOURCE, IngestionRun.Status.COMPLETED);

        String nextRunA = openRun(SOURCE);
        store().tombstoneMissing(SOURCE, nextRunA, 1);

        assertFalse(store().lookup(OTHER_SOURCE, DOC).orElseThrow().tombstoned());
    }

    @Test
    @DisplayName("a threshold below one is clamped rather than tombstoning everything instantly")
    default void thresholdIsClamped() {
        String firstRun = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-1", null, null, firstRun);

        // Same run: the document was seen, so even a zero threshold must not
        // tombstone it.
        assertTrue(store().tombstoneMissing(SOURCE, firstRun, 0).isEmpty());
        assertFalse(store().lookup(SOURCE, DOC).orElseThrow().tombstoned());
    }

    // === runs ===

    @Test
    @DisplayName("only one run may be in flight per source")
    default void onlyOneRunInFlight() {
        String runId = openRun(SOURCE);

        Optional<String> second = store().startRun(SOURCE);

        assertTrue(second.isEmpty(),
                "a second concurrent run would crawl the same source twice into one knowledge base");
        assertEquals(runId, store().activeRun(SOURCE).orElseThrow().runId());
    }

    @Test
    @DisplayName("a different source can run at the same time")
    default void differentSourcesRunConcurrently() {
        openRun(SOURCE);

        assertTrue(store().startRun(OTHER_SOURCE).isPresent());
    }

    @Test
    @DisplayName("finishing a run frees the source for the next one")
    default void finishingRunReleasesTheSource() {
        String runId = openRun(SOURCE);
        closeRun(runId, SOURCE, IngestionRun.Status.COMPLETED);

        assertTrue(store().activeRun(SOURCE).isEmpty());
        assertTrue(store().startRun(SOURCE).isPresent());
    }

    @Test
    @DisplayName("a finished run keeps its counters for the history view")
    default void finishedRunKeepsCounters() {
        String runId = openRun(SOURCE);

        store().finishRun(new IngestionRun(runId, SOURCE, IngestionRun.Status.COMPLETED, null, Instant.now(),
                10, 3, 6, 1, 2, 42, 0.125, null));

        IngestionRun run = store().listRuns(SOURCE, 10).get(0);
        assertEquals(IngestionRun.Status.COMPLETED, run.status());
        assertEquals(10, run.documentsSeen());
        assertEquals(3, run.documentsIngested());
        assertEquals(6, run.documentsUnchanged());
        assertEquals(1, run.documentsFailed());
        assertEquals(2, run.documentsTombstoned());
        assertEquals(42, run.segmentsStored());
        assertEquals(0.125, run.costUsd(), 0.0001);
        assertNotNull(run.finishedAt());
    }

    @Test
    @DisplayName("a running run shows its progress before it finishes")
    default void runningRunShowsProgress() {
        String runId = openRun(SOURCE);

        store().reportProgress(new IngestionRun(runId, SOURCE, IngestionRun.Status.RUNNING, null, null,
                7, 4, 2, 1, 0, 19, 0.05, null, 3, null, IngestionRun.Trigger.SCHEDULED));

        IngestionRun run = store().activeRun(SOURCE).orElseThrow();
        assertEquals(IngestionRun.Status.RUNNING, run.status());
        assertEquals(7, run.documentsSeen());
        assertEquals(4, run.documentsIngested());
        assertEquals(2, run.documentsUnchanged());
        assertEquals(1, run.documentsFailed());
        assertEquals(3, run.documentsSkipped());
        assertEquals(19, run.segmentsStored());
        assertEquals(IngestionRun.Trigger.SCHEDULED, run.trigger());
        assertNull(run.finishedAt());
    }

    @Test
    @DisplayName("a late progress write never reopens or overwrites a finished run")
    default void progressAfterFinishIsIgnored() {
        String runId = openRun(SOURCE);
        store().finishRun(new IngestionRun(runId, SOURCE, IngestionRun.Status.COMPLETED, null, Instant.now(),
                10, 3, 6, 1, 0, 42, 0.0, null, 2, "COMPLETED", IngestionRun.Trigger.MANUAL));

        store().reportProgress(new IngestionRun(runId, SOURCE, IngestionRun.Status.RUNNING, null, null,
                1, 1, 0, 0, 0, 1, 0.0, null, 0, null, IngestionRun.Trigger.SCHEDULED));

        IngestionRun run = store().listRuns(SOURCE, 10).get(0);
        assertEquals(IngestionRun.Status.COMPLETED, run.status());
        assertEquals(10, run.documentsSeen());
        assertEquals(2, run.documentsSkipped());
        assertEquals("COMPLETED", run.stopReason());
        assertEquals(IngestionRun.Trigger.MANUAL, run.trigger());
        assertTrue(store().activeRun(SOURCE).isEmpty());
    }

    @Test
    @DisplayName("a throttled run keeps how many documents it left and when the provider takes calls again")
    default void throttledRunKeepsItsDeferral() {
        String runId = openRun(SOURCE);
        store().reportProgress(new IngestionRun(runId, SOURCE, IngestionRun.Status.RUNNING, null, null,
                5, 2, 0, 0, 0, 8, 0.0, null, 0, null, IngestionRun.Trigger.SCHEDULED, 3, null));
        assertEquals(3, store().activeRun(SOURCE).orElseThrow().documentsThrottled());

        Instant resumeAfter = Instant.parse("2026-11-21T14:32:00Z");
        store().finishRun(new IngestionRun(runId, SOURCE, IngestionRun.Status.COMPLETED, null, Instant.now(),
                5, 2, 0, 0, 0, 8, 0.0, null, 0, "THROTTLED", null, 3, resumeAfter));

        IngestionRun run = store().listRuns(SOURCE, 10).get(0);
        assertEquals("THROTTLED", run.stopReason());
        assertEquals(3, run.documentsThrottled());
        assertEquals(resumeAfter, run.resumeAfter());
        assertEquals(0, run.documentsFailed());
    }

    @Test
    @DisplayName("a run recorded without throttling reads zero throttled and no resume time")
    default void unthrottledRunReadsNoDeferral() {
        String runId = openRun(SOURCE);
        closeRun(runId, SOURCE, IngestionRun.Status.COMPLETED);

        IngestionRun run = store().listRuns(SOURCE, 10).get(0);
        assertEquals(0, run.documentsThrottled());
        assertNull(run.resumeAfter());
    }

    @Test
    @DisplayName("finishing without a trigger keeps the one progress recorded")
    default void finishKeepsTheRecordedTrigger() {
        String runId = openRun(SOURCE);
        store().reportProgress(new IngestionRun(runId, SOURCE, IngestionRun.Status.RUNNING, null, null,
                0, 0, 0, 0, 0, 0, 0.0, null, 0, null, IngestionRun.Trigger.SCHEDULED));

        closeRun(runId, SOURCE, IngestionRun.Status.CANCELLED);

        assertEquals(IngestionRun.Trigger.SCHEDULED, store().listRuns(SOURCE, 10).get(0).trigger());
    }

    @Test
    @DisplayName("a failed run records why, so the Manager can show it")
    default void failedRunKeepsItsError() {
        String runId = openRun(SOURCE);

        store().finishRun(new IngestionRun(runId, SOURCE, IngestionRun.Status.FAILED, null, Instant.now(),
                2, 0, 0, 2, 0, 0, 0.0, "embedding provider returned 429"));

        IngestionRun run = store().listRuns(SOURCE, 10).get(0);
        assertEquals(IngestionRun.Status.FAILED, run.status());
        assertEquals("embedding provider returned 429", run.error());
        assertFalse(run.completedCleanly());
    }

    @Test
    @DisplayName("run history is newest first")
    default void runHistoryIsNewestFirst() throws Exception {
        String first = openRun(SOURCE);
        closeRun(first, SOURCE, IngestionRun.Status.COMPLETED);
        Thread.sleep(10);
        String second = openRun(SOURCE);
        closeRun(second, SOURCE, IngestionRun.Status.COMPLETED);

        List<IngestionRun> runs = store().listRuns(SOURCE, 10);
        assertEquals(2, runs.size());
        assertEquals(second, runs.get(0).runId());
        assertNotEquals(second, runs.get(1).runId());
    }

    @Test
    @DisplayName("a run abandoned by a dead instance is reaped so the source is not blocked forever")
    default void staleRunsAreReaped() {
        String runId = openRun(SOURCE);

        int reaped = store().reapStaleRuns(SOURCE, Instant.now().plusSeconds(60));

        assertEquals(1, reaped);
        assertTrue(store().activeRun(SOURCE).isEmpty(), "a reaped run must release the source");
        IngestionRun run = store().listRuns(SOURCE, 10).get(0);
        assertEquals(IngestionRun.Status.FAILED, run.status());
        assertNotNull(run.error());
        assertEquals(runId, run.runId());
    }

    @Test
    @DisplayName("a run is judged by the deadline recorded at its claim, not by a later cut-off")
    default void recordedDeadlineGoverns() {
        // The cut-off a budget lowered mid-run produces: everything started before a
        // minute from now. Judged by it, the live run below would be reaped and its
        // worker fenced while still working.
        store().startRun(SOURCE, Instant.now().plusSeconds(3600)).orElseThrow();

        assertEquals(0, store().reapStaleRuns(SOURCE, Instant.now().plusSeconds(60)));
        assertTrue(store().activeRun(SOURCE).isPresent());
    }

    @Test
    @DisplayName("a run whose recorded deadline has passed is reaped, whatever the cut-off")
    default void passedDeadlineIsReaped() {
        store().startRun(SOURCE, Instant.now().minusSeconds(1)).orElseThrow();

        assertEquals(1, store().reapStaleRuns(SOURCE, Instant.now().minusSeconds(3600)));
        assertTrue(store().activeRun(SOURCE).isEmpty());
    }

    @Test
    @DisplayName("a claim past its deadline is taken over, and its holder's late release leaves the new claim held")
    default void expiredClaimIsTakenOverAndItsLateReleaseIsFenced() {
        // What a knowledge base's re-embed claim relies on (VectorSpaceGuard
        // claimReembed / releaseReembed): exclusive while its lease runs, taken over
        // once it has passed, and a holder that wakes up after the takeover cannot
        // release the claim of the re-embed that took over.
        String key = "vector-space:reembed:kb-1";
        String stalled = store().startRun(key, Instant.now().minusSeconds(1)).orElseThrow();
        assertTrue(store().startRun(key, Instant.now().plusSeconds(1800)).isEmpty(), "exclusive until reaped");

        assertEquals(1, store().reapStaleRuns(key, Instant.now().minusSeconds(1800)));
        String takenOver = store().startRun(key, Instant.now().plusSeconds(1800)).orElseThrow();
        closeRun(stalled, key, IngestionRun.Status.MAINTENANCE);

        assertEquals(takenOver, store().activeRun(key).orElseThrow().runId());
        assertTrue(store().startRun(key, Instant.now().plusSeconds(1800)).isEmpty());
        assertTrue(store().activeRun(SOURCE).isEmpty(), "a source's slot is not the knowledge base's");
    }

    @Test
    @DisplayName("a renewed claim outlives the deadline it was claimed with: the reaper no longer matches it (#1179)")
    default void renewedClaimIsNotReaped() {
        String claim = store().startRun(SOURCE, Instant.now().minusSeconds(1)).orElseThrow();

        assertTrue(store().renewRun(SOURCE, claim, Instant.now().plusSeconds(1800)));

        assertEquals(0, store().reapStaleRuns(SOURCE, Instant.now().plusSeconds(60)));
        assertEquals(claim, store().activeRun(SOURCE).orElseThrow().runId());
        assertTrue(store().startRun(SOURCE, Instant.now().plusSeconds(1800)).isEmpty(), "still exclusive");
    }

    @Test
    @DisplayName("a renewal that arrives late with an earlier deadline does not shorten the stored one (#1179)")
    default void lateRenewalDoesNotShortenTheLease() {
        String claim = store().startRun(SOURCE, Instant.now().plusSeconds(60)).orElseThrow();
        assertTrue(store().renewRun(SOURCE, claim, Instant.now().plusSeconds(3600)));

        // A heartbeat that computed its deadline before the one above and stalled
        // before writing it: already in the past by the time it lands.
        assertTrue(store().renewRun(SOURCE, claim, Instant.now().minusSeconds(5)), "the claim is still held, so the renewal matches");

        assertEquals(0, store().reapStaleRuns(SOURCE, Instant.now().plusSeconds(60)), "the later deadline still holds");
        assertEquals(claim, store().activeRun(SOURCE).orElseThrow().runId());
    }

    @Test
    @DisplayName("a claim reaped before its renewal is not revived by it (#1179)")
    default void reapedClaimIsNotRenewed() {
        String claim = store().startRun(SOURCE, Instant.now().minusSeconds(1)).orElseThrow();
        assertEquals(1, store().reapStaleRuns(SOURCE, Instant.now().minusSeconds(3600)));
        String next = store().startRun(SOURCE, Instant.now().plusSeconds(1800)).orElseThrow();

        assertFalse(store().renewRun(SOURCE, claim, Instant.now().plusSeconds(3600)));

        assertEquals(next, store().activeRun(SOURCE).orElseThrow().runId());
    }

    @Test
    @DisplayName("a closed claim, or one of another source, is not renewed (#1179)")
    default void onlyARunningClaimOfItsSourceIsRenewed() {
        String claim = store().startRun(SOURCE, Instant.now().plusSeconds(60)).orElseThrow();

        assertFalse(store().renewRun(OTHER_SOURCE, claim, Instant.now().plusSeconds(3600)), "another source's key");
        closeRun(claim, SOURCE, IngestionRun.Status.MAINTENANCE);
        assertFalse(store().renewRun(SOURCE, claim, Instant.now().plusSeconds(3600)), "closed");
        assertTrue(store().activeRun(SOURCE).isEmpty());
    }

    @Test
    @DisplayName("a healthy run is not reaped")
    default void healthyRunSurvivesReaping() {
        openRun(SOURCE);

        assertEquals(0, store().reapStaleRuns(SOURCE, Instant.now().minusSeconds(3600)));
        assertTrue(store().activeRun(SOURCE).isPresent());
    }

    @Test
    @DisplayName("reaping one source never touches another source's run")
    default void reapingIsScopedToOneSource() {
        // The staleness threshold comes from the source's own time budget, so a
        // store-wide sweep let a source with the default 10-minute budget reap the
        // live run of a source configured for hours — and the reaped source then
        // accepts a second, concurrent crawl.
        String other = openRun(OTHER_SOURCE);

        int reaped = store().reapStaleRuns(SOURCE, Instant.now().plusSeconds(60));

        assertEquals(0, reaped, "no run of this source was in flight");
        assertTrue(store().activeRun(OTHER_SOURCE).isPresent(),
                "another source's run must survive: reaping it would let a second crawl start alongside it");
        assertEquals(other, store().activeRun(OTHER_SOURCE).orElseThrow().runId());
    }

    @Test
    @DisplayName("a reaped run's own result is discarded rather than resurrecting it")
    default void finishingAReapedRunDoesNotResurrectIt() {
        // The reaper has already declared the run dead and the source has been
        // released, so a second run may be in flight by now. Letting the first
        // worker's finishRun overwrite the record would report COMPLETED for a run
        // nobody was waiting on, and hide the reaping entirely.
        String runId = openRun(SOURCE);
        store().reapStaleRuns(SOURCE, Instant.now().plusSeconds(60));

        closeRun(runId, SOURCE, IngestionRun.Status.COMPLETED);

        IngestionRun run = store().listRuns(SOURCE, 10).get(0);
        assertEquals(IngestionRun.Status.FAILED, run.status(), "the reaped status must stand");
        assertNotNull(run.error());
    }

    // === fencing a superseded run ===

    /**
     * Puts a worker in the position the reaper leaves it in: its run has been
     * failed, a replacement has claimed the source, and it is about to wake up and
     * write with the run id it still holds.
     *
     * @return the id of the run that has just been superseded
     */
    private String supersede(String staleRunId) {
        int reaped = store().reapStaleRuns(SOURCE, Instant.now().plusSeconds(60));
        assertEquals(1, reaped, "the stalled run should have been reaped");
        return staleRunId;
    }

    @Test
    @DisplayName("a reaped run cannot overwrite a document the run that replaced it owns")
    default void staleRunCannotRecordAnIngestedDocument() {
        String stale = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-1", "\"etag-1\"", null, stale);
        supersede(stale);
        String replacement = openRun(SOURCE);

        // The stalled worker wakes up and finishes the document it was embedding
        // when it lost the source.
        store().recordIngested(SOURCE, DOC, "hash-stale", "\"etag-stale\"", null, stale);

        DocumentState state = store().lookup(SOURCE, DOC).orElseThrow();
        assertEquals("hash-1", state.contentHash(), "a superseded run must not rewrite the stored hash");
        assertEquals("\"etag-1\"", state.etag());

        // ...and the run that replaced it writes the same document normally.
        store().recordIngested(SOURCE, DOC, "hash-2", null, null, replacement);
        assertEquals("hash-2", store().lookup(SOURCE, DOC).orElseThrow().contentHash());
    }

    @Test
    @DisplayName("a reaped run cannot revive a tombstoned document whose vectors are gone")
    default void staleRunCannotReviveATombstonedDocument() {
        // The worst case of the lot, and the reason the fence exists. Tombstoning
        // deleted this document's vectors. A stale recordIngested clears the
        // tombstone and restores the hash the vectors used to match, so every later
        // run compares hashes, reports the page "unchanged" and never embeds it
        // again. The page is unreachable for good, and nothing is logged.
        String first = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-1", null, null, first);
        closeRun(first, SOURCE, IngestionRun.Status.COMPLETED);

        String stale = openRun(SOURCE);
        assertEquals(1, store().tombstoneMissing(SOURCE, stale, 1).size());
        supersede(stale);
        openRun(SOURCE);

        store().recordIngested(SOURCE, DOC, "hash-1", null, null, stale);

        DocumentState state = store().lookup(SOURCE, DOC).orElseThrow();
        assertTrue(state.tombstoned(), "a superseded run must not lift a tombstone");
        assertTrue(state.hasChanged("hash-1"),
                "the document must still be re-embedded — its vectors were deleted");
    }

    @Test
    @DisplayName("a reaped run cannot clear the miss counter the run that replaced it is keeping")
    default void staleRunCannotRecordADocumentAsSeen() {
        String first = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-1", null, null, first);
        closeRun(first, SOURCE, IngestionRun.Status.COMPLETED);

        String stale = openRun(SOURCE);
        store().tombstoneMissing(SOURCE, stale, 3);
        assertEquals(1, store().lookup(SOURCE, DOC).orElseThrow().missedRuns());
        supersede(stale);
        openRun(SOURCE);

        store().recordSeen(SOURCE, DOC, stale);

        assertEquals(1, store().lookup(SOURCE, DOC).orElseThrow().missedRuns(),
                "a superseded run's sighting must not forgive a miss the live run is counting");
    }

    @Test
    @DisplayName("a reaped run cannot make the live run lose a document it just saw")
    default void staleRunCannotStampTheRunMarkerOfADocumentTheLiveRunSaw() {
        // recordUnreachable writes only the run marker, which looks harmless until
        // you follow it: escaping the miss count is exactly what that marker does.
        // A stale worker overwriting it hands a page the live run has already seen
        // back to tombstoneMissing — and tombstoning is what deletes vectors.
        String first = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-1", null, null, first);
        supersede(first);
        String live = openRun(SOURCE);
        store().recordSeen(SOURCE, DOC, live);

        store().recordUnreachable(SOURCE, DOC, first);

        assertTrue(store().tombstoneMissing(SOURCE, live, 1).isEmpty(),
                "a document the live run saw must not be deleted because a zombie called it unreachable");
        assertFalse(store().lookup(SOURCE, DOC).orElseThrow().tombstoned());
    }

    @Test
    @DisplayName("a reaped run tombstones nothing, so it deletes no vectors")
    default void staleRunCannotTombstone() {
        String first = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-1", null, null, first);
        closeRun(first, SOURCE, IngestionRun.Status.COMPLETED);

        String stale = openRun(SOURCE);
        supersede(stale);
        openRun(SOURCE);

        assertTrue(store().tombstoneMissing(SOURCE, stale, 1).isEmpty(),
                "a superseded run's reconciliation saw an arbitrary subset of the source");
        DocumentState state = store().lookup(SOURCE, DOC).orElseThrow();
        assertFalse(state.tombstoned());
        assertEquals(0, state.missedRuns(), "a superseded run must not raise anyone's miss counter either");
    }

    @Test
    @DisplayName("the run that replaced a reaped one can still write every document")
    default void theReplacementRunOwnsEverySortOfDocument() {
        // The fence is worthless if it also blocks the live run. This covers the
        // three paths a write can take: a row inherited from an earlier run, a row
        // the live run created itself, and a document nobody has ever seen.
        String first = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-1", null, null, first);
        supersede(first);

        String live = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-2", null, null, live);
        store().recordIngested(SOURCE, DOC + "/new", "hash-new", null, null, live);
        store().recordSeen(SOURCE, DOC + "/new", live);
        store().recordUnreachable(SOURCE, DOC, live);

        assertEquals("hash-2", store().lookup(SOURCE, DOC).orElseThrow().contentHash());
        assertEquals("hash-new", store().lookup(SOURCE, DOC + "/new").orElseThrow().contentHash());
        assertEquals(live, store().lookup(SOURCE, DOC).orElseThrow().lastRunId());

        // A row the live run inserted belongs to it as much as one it inherited —
        // otherwise a document first seen mid-run would be the one hole in the
        // fence, and it is the hole a stalled worker is most likely to find.
        store().recordIngested(SOURCE, DOC + "/new", "hash-stale", null, null, first);
        assertEquals("hash-new", store().lookup(SOURCE, DOC + "/new").orElseThrow().contentHash(),
                "a document the live run created must be fenced against the run it replaced");
    }

    @Test
    @DisplayName("fencing one source does not fence another")
    default void fencingIsScopedPerSource() {
        String other = openRun(OTHER_SOURCE);
        store().recordIngested(OTHER_SOURCE, DOC, "hash-b", null, null, other);

        String stale = openRun(SOURCE);
        supersede(stale);
        openRun(SOURCE);

        // Reaping SOURCE released SOURCE's rows. It must not have touched the run
        // that is still crawling OTHER_SOURCE.
        store().recordIngested(OTHER_SOURCE, DOC, "hash-b2", null, null, other);
        assertEquals("hash-b2", store().lookup(OTHER_SOURCE, DOC).orElseThrow().contentHash());
    }

    // === unreachable documents ===

    @Test
    @DisplayName("a document the run could not reach is neither a sighting nor a miss")
    default void unreachableDocumentIsNotTombstoned() {
        // A 503, a 429 or a WAF 403 says nothing about whether the page still
        // exists. Counting it as a miss deletes the tail of a rate-limited site
        // after two runs, while every run reports success.
        String first = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-1", null, null, first);
        closeRun(first, SOURCE, IngestionRun.Status.COMPLETED);

        for (int i = 0; i < 3; i++) {
            String runId = openRun(SOURCE);
            store().recordUnreachable(SOURCE, DOC, runId);
            assertTrue(store().tombstoneMissing(SOURCE, runId, 1).isEmpty(),
                    "an unreachable document must never be tombstoned, however often it is unreachable");
            closeRun(runId, SOURCE, IngestionRun.Status.COMPLETED);
        }

        DocumentState state = store().lookup(SOURCE, DOC).orElseThrow();
        assertFalse(state.tombstoned());
        assertEquals("hash-1", state.contentHash(), "its content is unchanged, so its hash must be kept");
    }

    @Test
    @DisplayName("being unreachable does not absolve a document that was already missing")
    default void unreachableDoesNotResetTheMissCounter() {
        // recordSeen forgives past misses; this must not, or a page that is missing
        // and then unreachable never reaches the threshold.
        String first = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-1", null, null, first);
        closeRun(first, SOURCE, IngestionRun.Status.COMPLETED);

        String second = openRun(SOURCE);
        store().tombstoneMissing(SOURCE, second, 2);
        closeRun(second, SOURCE, IngestionRun.Status.COMPLETED);
        assertEquals(1, store().lookup(SOURCE, DOC).orElseThrow().missedRuns());

        String third = openRun(SOURCE);
        store().recordUnreachable(SOURCE, DOC, third);
        store().tombstoneMissing(SOURCE, third, 2);

        assertEquals(1, store().lookup(SOURCE, DOC).orElseThrow().missedRuns(),
                "the miss counter is neither raised nor cleared by a run that could not look");
    }

    @Test
    @DisplayName("an ETag longer than a column can hold does not break the store")
    default void longValidatorsAreStored() {
        // Recorded after the vectors are written, so a failure here re-embeds and
        // re-bills the page on every run. RFC 7232 puts no length limit on an ETag,
        // and a source id carries an operator-chosen name.
        String longSource = "kb-" + "x".repeat(400);
        String longEtag = "\"" + "e".repeat(600) + "\"";
        String runId = store().startRun(longSource).orElseThrow();

        store().recordIngested(longSource, DOC, "hash-1", longEtag, "Wed, 21 Oct 2026 07:28:00 GMT", runId);

        assertEquals(longEtag, store().lookup(longSource, DOC).orElseThrow().etag());
    }

    @Test
    @DisplayName("a re-downloaded, unchanged document takes the validators of the response that proved it")
    default void revalidatedDocumentRefreshesItsValidators() {
        // The first ingest's ETag used to be kept for ever. A server that rotated it
        // without changing the text then answered every later conditional request
        // with a full 200, because the validator sent back was one it no longer knew.
        String first = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-1", "\"v1\"", "Wed, 21 Oct 2026 07:28:00 GMT", first);
        closeRun(first, SOURCE, IngestionRun.Status.COMPLETED);

        String second = openRun(SOURCE);
        store().recordSeen(SOURCE, DOC, second, "\"v2\"", null);

        DocumentState state = store().lookup(SOURCE, DOC).orElseThrow();
        assertEquals("\"v2\"", state.etag());
        assertEquals(null, state.lastModified(), "a validator the server stopped sending is not sent back");
        assertEquals("hash-1", state.contentHash(), "seeing a document never changes what was embedded");
        assertEquals(second, state.lastRunId());
    }

    @Test
    @DisplayName("validators are not put back once the content was invalidated, but the sighting still counts")
    default void validatorsStayClearedAfterContentWasInvalidated() {
        // A run that read the row before another run's cleanup cleared it must not
        // restore validators: the next conditional request would then come back 304
        // for a document whose chunks are gone.
        String runId = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-1", "\"v1\"", "Wed, 21 Oct 2026 07:28:00 GMT", runId);
        store().invalidateContent(SOURCE);

        store().recordSeen(SOURCE, DOC, runId, "\"v2\"", "Thu, 22 Oct 2026 07:28:00 GMT");

        DocumentState state = store().lookup(SOURCE, DOC).orElseThrow();
        assertNull(state.etag());
        assertNull(state.lastModified());
        assertNull(state.contentHash());
        assertEquals(runId, state.lastRunId(), "the run still saw the document");
        assertEquals(0, state.missedRuns());
    }

    @Test
    @DisplayName("refreshing validators is fenced like every other document write")
    default void staleRunCannotRefreshValidators() {
        String stale = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-1", "\"v1\"", null, stale);
        forceDocumentOwner(SOURCE, DOC, "the-run-that-replaced-it");

        store().recordSeen(SOURCE, DOC, stale, "\"stale\"", null);

        assertEquals("\"v1\"", store().lookup(SOURCE, DOC).orElseThrow().etag());
    }

    @Test
    @DisplayName("a released maintenance claim frees the source but never shows up as a run")
    default void maintenanceClaimsAreNotRuns() {
        // Deleting a file takes the run slot and used to release it as a COMPLETED
        // run with zeroes everywhere, so the source's "last run" became an empty
        // success and hid the real one.
        String run = openRun(SOURCE);
        closeRun(run, SOURCE, IngestionRun.Status.FAILED);
        String claim = openRun(SOURCE);
        closeRun(claim, SOURCE, IngestionRun.Status.MAINTENANCE);

        List<IngestionRun> history = store().listRuns(SOURCE, 10);

        assertEquals(1, history.size());
        assertEquals(run, history.get(0).runId());
        assertTrue(store().activeRun(SOURCE).isEmpty(), "the claim must be released");
        assertTrue(store().startRun(SOURCE).isPresent());
    }

    @Test
    @DisplayName("a run after a maintenance claim still owns the documents the claim stamped")
    default void runAfterAMaintenanceClaimOwnsItsDocuments() {
        // The claim's row is kept, not deleted, because it carries the generation the
        // next run has to count past. Deleting it let the next run compute the same
        // generation, find every document already stamped with it, and be fenced out
        // of every write it made.
        String first = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-1", null, null, first);
        closeRun(first, SOURCE, IngestionRun.Status.COMPLETED);
        String claim = openRun(SOURCE);
        closeRun(claim, SOURCE, IngestionRun.Status.MAINTENANCE);

        String next = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-2", null, null, next);

        assertEquals("hash-2", store().lookup(SOURCE, DOC).orElseThrow().contentHash());
    }

    // === invalidating content ===

    @Test
    @DisplayName("invalidating a source's content makes every document re-embed, whichever run owns it")
    default void invalidatedContentIsReEmbedded() {
        // How a run that wrote into a renamed knowledge base's old store is settled
        // when another run already holds the source and the purge is refused. It
        // must land on rows that run owns — hence unfenced — and must survive that
        // run noting the page as seen, or its verdict "unchanged" comes back.
        String owner = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-1", "\"v1\"", "Mon, 01 Jan 2024 00:00:00 GMT", owner);
        String otherRun = openRun(OTHER_SOURCE);
        store().recordIngested(OTHER_SOURCE, DOC, "hash-2", "\"v2\"", null, otherRun);

        store().invalidateContent(SOURCE);

        DocumentState state = store().lookup(SOURCE, DOC).orElseThrow();
        assertTrue(state.hasChanged("hash-1"), "the next run must embed the document again");
        assertNull(state.etag(), "a conditional request would earn a 304 and skip it");
        assertNull(state.lastModified());
        assertFalse(state.tombstoned(), "its vectors may still be there; a tombstone would hide them from the reaper");
        assertEquals("hash-2", store().lookup(OTHER_SOURCE, DOC).orElseThrow().contentHash(),
                "another source is untouched");

        store().recordSeen(SOURCE, DOC, owner);
        assertTrue(store().lookup(SOURCE, DOC).orElseThrow().hasChanged("hash-1"));

        store().recordIngested(SOURCE, DOC, "hash-1", null, null, owner);
        assertFalse(store().lookup(SOURCE, DOC).orElseThrow().hasChanged("hash-1"),
                "embedding it again settles it");
    }

    @Test
    @DisplayName("a document's content version is replaced alone, fenced on the run, and can be put back")
    default void contentVersionIsReplacedAndFenced() {
        String run = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-1", "\"v1\"", "Mon, 01 Jan 2024 00:00:00 GMT", run);
        store().recordCitation(SOURCE, DOC, run, "cite-1");
        DocumentState before = store().lookup(SOURCE, DOC).orElseThrow();

        store().recordContentVersion(SOURCE, DOC, run, null, null, null);

        DocumentState cleared = store().lookup(SOURCE, DOC).orElseThrow();
        assertTrue(cleared.hasChanged("hash-1"), "the next run must embed the document again");
        assertNull(cleared.etag(), "a conditional request would earn a 304 and skip it");
        assertNull(cleared.lastModified());
        assertFalse(cleared.tombstoned());
        assertEquals(before.missedRuns(), cleared.missedRuns());
        assertEquals(before.lastRunId(), cleared.lastRunId());
        assertEquals("cite-1", cleared.citationHash(), "the citation describes the chunks, not the content version");

        store().recordContentVersion(SOURCE, DOC, run, "hash-1", "\"v1\"", "Mon, 01 Jan 2024 00:00:00 GMT");
        DocumentState restored = store().lookup(SOURCE, DOC).orElseThrow();
        assertFalse(restored.hasChanged("hash-1"));
        assertEquals("\"v1\"", restored.etag());
        assertEquals("cite-1", restored.citationHash());

        store().recordContentVersion(SOURCE, DOC, "a-run-that-does-not-own-it", null, null, null);
        assertEquals("hash-1", store().lookup(SOURCE, DOC).orElseThrow().contentHash(), "fenced: a stale run writes nothing");

        store().recordContentVersion(SOURCE, "https://example.com/never-seen", run, null, null, null);
        assertTrue(store().lookup(SOURCE, "https://example.com/never-seen").isEmpty(), "no row is created");
    }

    // === store fingerprint ===

    @Test
    @DisplayName("a source without a recorded store fingerprint reads as unknown")
    default void storeFingerprintIsAbsentUntilRecorded() {
        // Every source whose state predates the fingerprint is in this state, and the
        // pipeline treats it as "unknown → re-embed" for an in-memory store.
        String run = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-1", null, null, run);

        assertTrue(store().storeFingerprint(SOURCE).isEmpty());
    }

    @Test
    @DisplayName("a recorded store fingerprint is read back, replaced by the next, and kept per source")
    default void storeFingerprintIsRecordedPerSource() {
        store().recordStoreFingerprint(SOURCE, "store-epoch=a");
        store().recordStoreFingerprint(OTHER_SOURCE, "store-epoch=x");
        assertEquals(Optional.of("store-epoch=a"), store().storeFingerprint(SOURCE));

        store().recordStoreFingerprint(SOURCE, "store-epoch=b");

        assertEquals(Optional.of("store-epoch=b"), store().storeFingerprint(SOURCE));
        assertEquals(Optional.of("store-epoch=x"), store().storeFingerprint(OTHER_SOURCE));
    }

    @Test
    @DisplayName("a store fingerprint recorded if absent is written once, and never replaces one that exists")
    default void storeFingerprintIfAbsentWritesOnce() {
        assertTrue(store().recordStoreFingerprintIfAbsent(SOURCE, "first"));
        assertFalse(store().recordStoreFingerprintIfAbsent(SOURCE, "second"));
        assertEquals(Optional.of("first"), store().storeFingerprint(SOURCE));

        store().recordStoreFingerprint(OTHER_SOURCE, "kept");
        assertFalse(store().recordStoreFingerprintIfAbsent(OTHER_SOURCE, "other"));
        assertEquals(Optional.of("kept"), store().storeFingerprint(OTHER_SOURCE));

        // The empty string is what a restored "no record" leaves: still absent.
        store().recordStoreFingerprint("empty-source", "");
        assertTrue(store().recordStoreFingerprintIfAbsent("empty-source", "now"));
        assertEquals(Optional.of("now"), store().storeFingerprint("empty-source"));
    }

    @Test
    @DisplayName("purging a source forgets its store fingerprint")
    default void purgeForgetsTheStoreFingerprint() {
        store().recordStoreFingerprint(SOURCE, "store-epoch=a");
        store().recordStoreFingerprint(OTHER_SOURCE, "store-epoch=x");

        store().purgeSource(SOURCE);

        assertTrue(store().storeFingerprint(SOURCE).isEmpty());
        assertEquals(Optional.of("store-epoch=x"), store().storeFingerprint(OTHER_SOURCE));
    }

    // === pending cleanups ===

    @Test
    @DisplayName("a pending cleanup is listed per knowledge base, oldest first, and replaced when recorded again")
    default void pendingCleanupsAreListedPerKnowledgeBase() {
        Instant first = Instant.parse("2026-01-01T00:00:00Z");
        store().recordPendingCleanup(new PendingCleanup("kb-1:src-a@loc", "kb-1", "{\"kb\":1}", "{\"src\":\"a\"}", first.plusSeconds(60)));
        store().recordPendingCleanup(new PendingCleanup("kb-1:src-b@loc", "kb-1", "{\"kb\":1}", "{\"src\":\"b\"}", first));
        store().recordPendingCleanup(new PendingCleanup("kb-2:src-a@loc", "kb-2", "{\"kb\":2}", "{\"src\":\"a\"}", first));

        List<PendingCleanup> forKb1 = store().pendingCleanups("kb-1");
        assertEquals(List.of("kb-1:src-b@loc", "kb-1:src-a@loc"), forKb1.stream().map(PendingCleanup::cleanupKey).toList());
        assertEquals("{\"src\":\"b\"}", forKb1.get(0).source());
        assertEquals("{\"kb\":1}", forKb1.get(0).knowledgeBase());
        assertEquals(first, forKb1.get(0).recordedAt().truncatedTo(ChronoUnit.SECONDS));

        store().recordPendingCleanup(new PendingCleanup("kb-1:src-b@loc", "kb-1", "{\"kb\":\"again\"}", "{\"src\":\"b\"}",
                first.plusSeconds(120)));

        forKb1 = store().pendingCleanups("kb-1");
        assertEquals(List.of("kb-1:src-a@loc", "kb-1:src-b@loc"), forKb1.stream().map(PendingCleanup::cleanupKey).toList());
        assertEquals("{\"kb\":\"again\"}", forKb1.get(1).knowledgeBase());
        assertEquals(3, store().listPendingCleanups(10).size());
        assertEquals(1, store().listPendingCleanups(1).size());
        assertTrue(store().listPendingCleanups(0).isEmpty(), "a limit of zero asks for nothing");
        assertTrue(store().listPendingCleanups(-1).isEmpty());
    }

    @Test
    @DisplayName("the sweep lists never-attempted cleanups first, then the least recently attempted")
    default void pendingCleanupSweepAdvancesPastUnsettledRecords() {
        Instant first = Instant.parse("2026-01-01T00:00:00Z");
        store().recordPendingCleanup(new PendingCleanup("kb-1:a@d", "kb-1", "{}", "{}", first));
        store().recordPendingCleanup(new PendingCleanup("kb-1:b@d", "kb-1", "{}", "{}", first.plusSeconds(60)));
        store().recordPendingCleanup(new PendingCleanup("kb-2:c@d", "kb-2", "{}", "{}", first.plusSeconds(120)));

        List<PendingCleanup> page = store().listPendingCleanups(2);
        assertEquals(List.of("kb-1:a@d", "kb-1:b@d"), page.stream().map(PendingCleanup::cleanupKey).toList());

        // Both stay refused. Noted as attempted, they move behind the one never tried:
        // a bounded sweep must reach it instead of selecting the same two for ever.
        Instant attempt = Instant.parse("2026-02-01T00:00:00Z");
        assertTrue(store().notePendingCleanupAttempt(page.get(1), attempt));
        assertTrue(store().notePendingCleanupAttempt(page.get(0), attempt.plusSeconds(60)));

        assertEquals(List.of("kb-2:c@d", "kb-1:b@d"), store().listPendingCleanups(2).stream().map(PendingCleanup::cleanupKey).toList());
        assertEquals(List.of("kb-2:c@d", "kb-1:b@d", "kb-1:a@d"),
                store().listPendingCleanups(10).stream().map(PendingCleanup::cleanupKey).toList());
        // The per-knowledge-base listing keeps the order the removals were owed in.
        assertEquals(List.of("kb-1:a@d", "kb-1:b@d"), store().pendingCleanups("kb-1").stream().map(PendingCleanup::cleanupKey).toList());
    }

    @Test
    @DisplayName("the knowledge bases owed a removal as a whole are named once each; records of sources do not count")
    default void knowledgeBasesOwedAWholeRemoval() {
        Instant at = Instant.parse("2026-01-01T00:00:00Z");
        assertTrue(store().knowledgeBasesOwed(PendingCleanup.WHOLE_KNOWLEDGE_BASE).isEmpty());
        store().recordPendingCleanup(new PendingCleanup("kb-1:src-a@loc", "kb-1", "{}", "{}", at));
        store().recordPendingCleanup(new PendingCleanup(PendingCleanup.WHOLE_KNOWLEDGE_BASE + "kb-2@d1", "kb-2", "{}", null, at));
        store().recordPendingCleanup(new PendingCleanup(PendingCleanup.WHOLE_KNOWLEDGE_BASE + "kb-2@d2", "kb-2", "{}", null, at));
        store().recordPendingCleanup(new PendingCleanup(PendingCleanup.WHOLE_KNOWLEDGE_BASE + "kb-3@d1", "kb-3", "{}", null, at));

        store().recordPendingCleanup(new PendingCleanup(PendingCleanup.BY_HAND + "kb-4@d1", "kb-4", "{}", null, at));

        assertEquals(List.of("kb-2", "kb-3"), store().knowledgeBasesOwed(PendingCleanup.WHOLE_KNOWLEDGE_BASE).stream().sorted().toList());
        assertEquals(List.of("kb-4"), store().knowledgeBasesOwed(PendingCleanup.BY_HAND));
    }

    @Test
    @DisplayName("a knowledge base's owed cleanups are linked to an erasure until they are cleared; retries and a new record keep the link")
    default void owedCleanupsAreLinkedToAnErasure() {
        Instant at = Instant.parse("2026-01-01T00:00:00Z");
        String whole = PendingCleanup.WHOLE_KNOWLEDGE_BASE + "kb-1@d";
        store().recordPendingCleanup(new PendingCleanup("kb-1:src-a@d", "kb-1", "{}", "{}", at));
        store().recordPendingCleanup(new PendingCleanup(whole, "kb-1", "{}", null, at));
        store().recordPendingCleanup(new PendingCleanup("kb-2:src-a@d", "kb-2", "{}", "{}", at));
        assertTrue(store().knowledgeBasesOwedToErasure("token-1").isEmpty(), "a record without a link belongs to no erasure");

        store().linkPendingCleanupsToErasure("kb-1", "token-1");

        assertEquals(List.of("kb-1"), store().knowledgeBasesOwedToErasure("token-1"));
        assertTrue(store().knowledgeBasesOwedToErasure("token-2").isEmpty());
        assertEquals(2, store().pendingCleanups("kb-1").size());

        PendingCleanup owed = store().pendingCleanup(whole).orElseThrow();
        assertTrue(store().notePendingCleanupAttempt(owed, at.plusSeconds(60)));
        store().recordPendingCleanup(owed);
        store().clearPendingCleanup("kb-1:src-a@d", null);
        assertEquals(List.of("kb-1"), store().knowledgeBasesOwedToErasure("token-1"), "still owed");

        store().clearPendingCleanup(whole, null);
        assertTrue(store().knowledgeBasesOwedToErasure("token-1").isEmpty(), "the link goes with the debt");
    }

    @Test
    @DisplayName("a cleanup recorded with its owner's token is found by it, and recording it again without one, or retrying it, keeps the token")
    default void aCleanupCarriesItsOwnersToken() {
        Instant at = Instant.parse("2026-01-01T00:00:00Z");
        var late = new PendingCleanup("kb-1:src-a@d", "kb-1", "{}", "{}", at, "d", 0, null, false, "r1", null, "token-1");
        store().recordPendingCleanup(late);
        assertEquals(List.of("kb-1"), store().knowledgeBasesOwedToErasure("token-1"));

        assertTrue(store().notePendingCleanupAttempt(late, at.plusSeconds(60)));
        assertEquals("token-1", store().pendingCleanups("kb-1").get(0).erasureToken());
        store().recordPendingCleanup(new PendingCleanup("kb-1:src-a@d", "kb-1", "{}", "{}", at));
        assertEquals("token-1", store().pendingCleanup("kb-1:src-a@d").orElseThrow().erasureToken());

        store().clearPendingCleanup("kb-1:src-a@d", null);
        assertTrue(store().knowledgeBasesOwedToErasure("token-1").isEmpty());
    }

    @Test
    @DisplayName("a source's cleanup recorded without its owner's token is listed as such; one with a token, or of a whole knowledge base, is not")
    default void cleanupsWithoutALinkAreListed() {
        Instant at = Instant.parse("2026-01-01T00:00:00Z");
        store().recordPendingCleanup(new PendingCleanup("kb-1:src-a@d", "kb-1", "{}", "{}", at));
        store().recordPendingCleanup(new PendingCleanup("kb-1:src-b@d", "kb-1", "{}", "{}", at));
        store().recordPendingCleanup(new PendingCleanup("kb-2:src-a@d", "kb-2", "{}", "{}", at, "d", 0, null, false, "r1", null, "token-1"));
        store().recordPendingCleanup(new PendingCleanup(PendingCleanup.WHOLE_KNOWLEDGE_BASE + "kb-3@d", "kb-3", "{}", null, at));
        store().recordPendingCleanup(new PendingCleanup(PendingCleanup.BY_HAND + "kb-4@d", "kb-4", "{}", null, at));

        assertEquals(List.of("kb-1"), store().knowledgeBasesOwedWithoutLink());

        store().linkPendingCleanupsToErasure("kb-1", "token-2");
        assertTrue(store().knowledgeBasesOwedWithoutLink().isEmpty());
    }

    @Test
    @DisplayName("what one direct ingestion left is kept without a source, found by the owner's token, and listed when it has none")
    default void whatOneIngestionLeftIsKept() {
        Instant at = Instant.parse("2026-01-01T00:00:00Z");
        String key = PendingCleanup.ONE_INGESTION + "ingestion-1/kb-1@d";
        store().recordPendingCleanup(new PendingCleanup(key, "kb-1", "{}", null, at, "d", 0, null, false, "r1", null, null));
        assertEquals(List.of("kb-1"), store().knowledgeBasesOwedWithoutLink());

        store().linkPendingCleanupsToErasure("kb-1", "token-1");
        assertEquals(List.of("kb-1"), store().knowledgeBasesOwedToErasure("token-1"));
        PendingCleanup kept = store().pendingCleanups("kb-1").get(0);
        assertEquals("ingestion-1", kept.ingestionId());
        assertNull(kept.source());
        assertTrue(store().knowledgeBasesOwed(PendingCleanup.WHOLE_KNOWLEDGE_BASE).isEmpty());
    }

    private static PendingCleanup identified(String key, String recordId, String generation) {
        return new PendingCleanup(key, "kb-1", "{\"kb\":1}", "{\"src\":1}", Instant.parse("2026-01-01T00:00:00Z"), "sha256:abc", 0, null,
                false, recordId, generation);
    }

    @Test
    @DisplayName("an attempt notes the attempt and the minimal form, keeps a pinned destination, and never resurrects a record")
    default void pendingCleanupAttemptNeverResurrects() {
        Instant recorded = Instant.parse("2026-01-01T00:00:00Z");
        var cleanup = identified("kb-1:a@d", "record-1", "gen-1");
        store().recordPendingCleanup(cleanup);

        PendingCleanup read = store().pendingCleanup("kb-1:a@d").orElseThrow();
        assertEquals("sha256:abc", read.destination());
        assertEquals(0, read.attempts());
        assertNull(read.lastAttemptAt());
        assertFalse(read.vectorsRemoved());
        assertEquals("record-1", read.recordId());
        assertEquals("gen-1", read.stateGeneration());
        assertEquals(read, store().pendingCleanups("kb-1").get(0));

        Instant attempt = Instant.parse("2026-01-02T00:00:00Z");
        assertTrue(store().notePendingCleanupAttempt(cleanup.rewritten("{\"kb\":2}", "{\"src\":2}", "sha256:def"), attempt));

        read = store().pendingCleanup("kb-1:a@d").orElseThrow();
        assertEquals("{\"kb\":2}", read.knowledgeBase());
        assertEquals("{\"src\":2}", read.source());
        assertEquals("sha256:abc", read.destination(), "a pinned destination is never rewritten");
        assertEquals(1, read.attempts());
        assertEquals(attempt, read.lastAttemptAt().truncatedTo(ChronoUnit.SECONDS));
        assertEquals(recorded, read.recordedAt().truncatedTo(ChronoUnit.SECONDS), "an attempt is not a new refusal");
        assertEquals("gen-1", read.stateGeneration());

        // Cleared by another retry meanwhile: this one's notes must not bring it back.
        store().clearPendingCleanup("kb-1:a@d", "record-1");
        assertFalse(store().notePendingCleanupAttempt(read, attempt.plusSeconds(60)));
        assertFalse(store().markPendingCleanupVectorsRemoved(read));
        assertTrue(store().pendingCleanup("kb-1:a@d").isEmpty());
        assertTrue(store().listPendingCleanups(10).isEmpty());
    }

    @Test
    @DisplayName("a record with no destination is pinned by its first attempt")
    default void anUnpinnedRecordIsPinnedOnce() {
        store().recordPendingCleanup(new PendingCleanup("kb-1:a@d", "kb-1", "{}", "{}", Instant.now(), null, 0, null, false,
                "record-1", null));
        PendingCleanup read = store().pendingCleanup("kb-1:a@d").orElseThrow();

        assertTrue(store().notePendingCleanupAttempt(read.rewritten("{}", "{}", "sha256:first"), Instant.now()));
        assertTrue(store().notePendingCleanupAttempt(read.rewritten("{}", "{}", "sha256:second"), Instant.now()));

        assertEquals("sha256:first", store().pendingCleanup("kb-1:a@d").orElseThrow().destination());
    }

    @Test
    @DisplayName("an acknowledgment pins an unpinned record in the same write, and is refused for a record pinned elsewhere")
    default void anAcknowledgmentNeverCrossesAPin() {
        // Unpinned: the acknowledgment and the pin commit together.
        store().recordPendingCleanup(new PendingCleanup("kb-1:a@d", "kb-1", "{}", "{}", Instant.now(), null, 0, null, false, "record-1", null));
        PendingCleanup unpinned = store().pendingCleanup("kb-1:a@d").orElseThrow();
        assertTrue(store().markPendingCleanupVectorsRemoved(unpinned.rewritten("{}", "{}", "sha256:A").withVectorsRemoved()));
        PendingCleanup acknowledged = store().pendingCleanup("kb-1:a@d").orElseThrow();
        assertTrue(acknowledged.vectorsRemoved());
        assertEquals("sha256:A", acknowledged.destination());

        // Pinned to B meanwhile: a retry that removed the vectors at A leaves it owed.
        store().recordPendingCleanup(new PendingCleanup("kb-1:b@d", "kb-1", "{}", "{}", Instant.now(), null, 0, null, false, "record-2", null));
        PendingCleanup other = store().pendingCleanup("kb-1:b@d").orElseThrow();
        assertTrue(store().notePendingCleanupAttempt(other.rewritten("{}", "{}", "sha256:B"), Instant.now()));
        assertFalse(store().markPendingCleanupVectorsRemoved(other.rewritten("{}", "{}", "sha256:A").withVectorsRemoved()));
        PendingCleanup stillOwed = store().pendingCleanup("kb-1:b@d").orElseThrow();
        assertFalse(stillOwed.vectorsRemoved(), "vectors removed at A are not B's removal");
        assertEquals("sha256:B", stillOwed.destination());
        assertEquals(1, stillOwed.attempts());
    }

    @Test
    @DisplayName("overlapping retries: an attempt noted from a stale read never takes back a vector removal another retry acknowledged")
    default void aStaleAttemptKeepsTheVectorAcknowledgment() {
        store().recordPendingCleanup(identified("kb-1:a@d", "record-1", "gen-1"));
        // Two retries read the record before either acted.
        PendingCleanup first = store().pendingCleanup("kb-1:a@d").orElseThrow();
        PendingCleanup second = store().pendingCleanup("kb-1:a@d").orElseThrow();

        // The first removes the vectors and says so (and then fails on the files).
        assertTrue(store().markPendingCleanupVectorsRemoved(first.withVectorsRemoved()));
        assertTrue(store().notePendingCleanupAttempt(first.withVectorsRemoved(), Instant.now()));
        // The second, still holding its read, notes a refused attempt.
        assertTrue(store().notePendingCleanupAttempt(second, Instant.now()));

        PendingCleanup read = store().pendingCleanup("kb-1:a@d").orElseThrow();
        assertTrue(read.vectorsRemoved(), "an attempt does not write the removal's progress");
        assertEquals(2, read.attempts(), "both attempts count");
    }

    @Test
    @DisplayName("forgotten content is noted on that record only, survives every other write to it, and a record written again starts without it")
    default void forgottenContentIsNotedOncePerRecord() {
        // As long as the key of what one run left gets.
        String key = "5a8b1c2d3e4f5a6b7c8d9e0f:" + UUID.randomUUID() + "@sha256:" + "a".repeat(64) + ":" + "b".repeat(64) + ":q#run:"
                + UUID.randomUUID();
        store().recordPendingCleanup(identified(key, "record-1", "gen-1"));
        PendingCleanup read = store().pendingCleanup(key).orElseThrow();
        assertFalse(read.contentForgotten());

        assertTrue(store().markPendingCleanupContentForgotten(read));
        // From the read before the note.
        assertTrue(store().notePendingCleanupAttempt(read, Instant.now()));
        assertTrue(store().markPendingCleanupVectorsRemoved(read.withVectorsRemoved()));
        store().linkPendingCleanupsToErasure("kb-1", "token-1");
        PendingCleanup noted = store().pendingCleanup(key).orElseThrow();
        assertTrue(noted.contentForgotten());
        assertTrue(noted.vectorsRemoved());
        assertEquals(1, noted.attempts());

        store().recordPendingCleanup(identified(key, "record-2", "gen-1"));
        assertFalse(store().markPendingCleanupContentForgotten(read), "another record by now");
        assertFalse(store().pendingCleanup(key).orElseThrow().contentForgotten());
        store().clearPendingCleanup(key, "record-2");
        assertFalse(store().markPendingCleanupContentForgotten(noted));
        assertTrue(store().pendingCleanup(key).isEmpty());
    }

    @Test
    @DisplayName("a late retry of a replaced record changes nothing of the record that replaced it")
    default void aLateRetryCannotTouchAReplacement() {
        store().recordPendingCleanup(identified("kb-1:a@d", "record-1", "gen-1"));
        PendingCleanup old = store().pendingCleanup("kb-1:a@d").orElseThrow();
        // The source came back and was removed again: a new removal under the same key.
        store().recordPendingCleanup(identified("kb-1:a@d", "record-2", "gen-2"));

        assertFalse(store().notePendingCleanupAttempt(old, Instant.now()));
        assertFalse(store().markPendingCleanupVectorsRemoved(old.withVectorsRemoved()));
        store().clearPendingCleanup("kb-1:a@d", "record-1");

        PendingCleanup current = store().pendingCleanup("kb-1:a@d").orElseThrow();
        assertEquals("record-2", current.recordId());
        assertEquals("gen-2", current.stateGeneration());
        assertEquals(0, current.attempts());
        assertFalse(current.vectorsRemoved());
    }

    @Test
    @DisplayName("a record written without an id is still that record to every scoped write")
    default void aRecordWithoutAnIdIsAddressable() {
        store().recordPendingCleanup(new PendingCleanup("kb-1:a@d", "kb-1", "{}", "{}", Instant.now()));
        PendingCleanup read = store().pendingCleanup("kb-1:a@d").orElseThrow();
        assertNull(read.recordId());
        assertNull(read.stateGeneration());

        assertTrue(store().notePendingCleanupAttempt(read, Instant.now()));
        assertTrue(store().markPendingCleanupVectorsRemoved(read));
        store().clearPendingCleanup("kb-1:a@d", "some-id");
        assertTrue(store().pendingCleanup("kb-1:a@d").isPresent(), "an id is not a missing id");
        store().clearPendingCleanup("kb-1:a@d", null);
        assertTrue(store().pendingCleanup("kb-1:a@d").isEmpty());
    }

    @Test
    @DisplayName("a pending cleanup survives a purge of its source and goes only when cleared")
    default void pendingCleanupOutlivesAPurge() {
        String key = IngestionPipeline.stateKeyForSourceId("kb-1", SOURCE);
        store().recordPendingCleanup(identified(key + "@loc", "record-1", null));

        // A purge forgets state on paths that remove no vectors: the record must not go
        // with it.
        store().purgeSource(key);
        assertEquals(1, store().pendingCleanups("kb-1").size());

        store().clearPendingCleanup(key + "@loc", "record-1");
        store().clearPendingCleanup("never-recorded", null);
        assertTrue(store().pendingCleanups("kb-1").isEmpty());
        assertTrue(store().listPendingCleanups(10).isEmpty());
    }

    // === state generations ===

    @Test
    @DisplayName("a source's state generation is recorded beside its fingerprint and goes with a purge")
    default void stateGenerationIsKeptPerSource() {
        assertTrue(store().stateGeneration(SOURCE).isEmpty());
        store().recordStoreFingerprint(SOURCE, "store-epoch=1");
        assertTrue(store().stateGeneration(SOURCE).isEmpty(), "a fingerprint is not a generation");

        store().recordStateGeneration(SOURCE, new StateGeneration("gen-1", "sha256:a"));
        store().recordStateGeneration(OTHER_SOURCE, new StateGeneration("gen-x", "sha256:x"));
        assertEquals(Optional.of(new StateGeneration("gen-1", "sha256:a")), store().stateGeneration(SOURCE));
        assertEquals(Optional.of("store-epoch=1"), store().storeFingerprint(SOURCE), "the fingerprint is kept");

        store().recordStateGeneration(SOURCE, new StateGeneration("gen-2", "sha256:b"));
        assertEquals(Optional.of(new StateGeneration("gen-2", "sha256:b")), store().stateGeneration(SOURCE));

        store().purgeSource(SOURCE);
        assertTrue(store().stateGeneration(SOURCE).isEmpty());
        assertEquals("gen-x", store().stateGeneration(OTHER_SOURCE).orElseThrow().generation());
    }

    @Test
    @DisplayName("a record another claim guards is written only while that claim is held")
    default void aGuardedRecordIsWrittenOnlyUnderItsClaim() {
        String claimKey = "kb-1:reembed";
        String record = "kb-1:model";
        String first = store().startRun(claimKey).orElseThrow();
        assertTrue(store().recordStoreFingerprintUnderClaim(record, "marked", claimKey, first));
        assertEquals(Optional.of("marked"), store().storeFingerprint(record));

        assertEquals(1, store().reapStaleRuns(claimKey, Instant.now().plusSeconds(60)));
        String second = store().startRun(claimKey).orElseThrow();
        assertFalse(store().recordStoreFingerprintUnderClaim(record, "stale", claimKey, first), "a reaped claim writes nothing");
        assertEquals(Optional.of("marked"), store().storeFingerprint(record));
        assertFalse(store().recordStoreFingerprintUnderClaim(record, "other", "another-key", second), "the claim must be on its own key");
        assertTrue(store().recordStoreFingerprintUnderClaim(record, "fresh", claimKey, second));
        assertEquals(Optional.of("fresh"), store().storeFingerprint(record));
    }

    @Test
    @DisplayName("a generation is recorded only while the run still holds the claim")
    default void aGenerationWriteIsFencedByTheClaim() {
        String first = openRun(SOURCE);
        assertTrue(store().recordStateGeneration(SOURCE, new StateGeneration("gen-1", "sha256:a"), first));
        assertEquals("gen-1", store().stateGeneration(SOURCE).orElseThrow().generation());

        // Reaped, then replaced by another run that records its own generation.
        assertEquals(1, store().reapStaleRuns(SOURCE, Instant.now().plusSeconds(60)));
        assertFalse(store().recordStateGeneration(SOURCE, new StateGeneration("gen-late", "sha256:z"), first),
                "a reaped claim writes nothing");
        String second = openRun(SOURCE);
        assertTrue(store().recordStateGeneration(SOURCE, new StateGeneration("gen-2", "sha256:b"), second));

        assertFalse(store().recordStateGeneration(SOURCE, new StateGeneration("gen-stale", "sha256:z"), first),
                "the reaped run cannot overwrite the replacement's generation");
        assertEquals(new StateGeneration("gen-2", "sha256:b"), store().stateGeneration(SOURCE).orElseThrow());
        assertFalse(store().recordStateGeneration(SOURCE, new StateGeneration("gen-x", "sha256:x"), "no-such-run"));
    }

    @Test
    @DisplayName("a run reaped on a source that had no row cannot create the row after its replacement claimed")
    default void aReapedRunCannotCreateTheRowAfterAReplacementClaimed() {
        String first = openRun(SOURCE);
        assertEquals(1, store().reapStaleRuns(SOURCE, Instant.now().plusSeconds(60)));
        String second = openRun(SOURCE);
        assertFalse(store().recordStateGeneration(SOURCE, new StateGeneration("gen-late", "sha256:z"), first));
        assertTrue(store().stateGeneration(SOURCE).isEmpty());
        assertTrue(store().recordStateGeneration(SOURCE, new StateGeneration("gen-2", "sha256:b"), second));
    }

    @Test
    @DisplayName("purging a generation under the claim forgets that state and keeps the claim")
    default void purgingTheCurrentGenerationForgetsIt() {
        String run = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-1", null, null, run);
        closeRun(run, SOURCE, IngestionRun.Status.COMPLETED);
        store().recordStoreFingerprint(SOURCE, "store-epoch=1");
        store().recordStateGeneration(SOURCE, new StateGeneration("gen-1", "sha256:a"));
        String other = openRun(OTHER_SOURCE);
        store().recordIngested(OTHER_SOURCE, DOC, "hash-o", null, null, other);
        String claim = openRun(SOURCE);

        assertEquals(IIngestionStateStore.PurgeOutcome.PURGED, store().purgeSourceGeneration(SOURCE, "gen-1", claim));

        assertTrue(store().lookup(SOURCE, DOC).isEmpty());
        assertEquals(List.of(claim), store().listRuns(SOURCE, 10).stream().map(IngestionRun::runId).toList(),
                "the runs before the claim go; the claim stays");
        assertTrue(store().storeFingerprint(SOURCE).isEmpty());
        assertTrue(store().stateGeneration(SOURCE).isEmpty());
        assertEquals(claim, store().activeRun(SOURCE).orElseThrow().runId(), "the claim is its holder's to release");
        assertTrue(store().lookup(OTHER_SOURCE, DOC).isPresent(), "another source is not touched");

        // Released, the source can be claimed again as usual.
        store().finishRun(new IngestionRun(claim, SOURCE, IngestionRun.Status.MAINTENANCE, null, Instant.now(), 0, 0, 0, 0, 0, 0, 0.0,
                null));
        String next = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-2", null, null, next);
        assertEquals("hash-2", store().lookup(SOURCE, DOC).orElseThrow().contentHash());
    }

    @Test
    @DisplayName("a generation that is no longer the source's purges nothing")
    default void anOldGenerationPurgesNothing() {
        String run = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-new", null, null, run);
        closeRun(run, SOURCE, IngestionRun.Status.COMPLETED);
        // A run at another location began a new generation after the removal was owed.
        store().recordStateGeneration(SOURCE, new StateGeneration("gen-2", "sha256:b"));
        String claim = openRun(SOURCE);

        assertEquals(IIngestionStateStore.PurgeOutcome.NOT_CURRENT, store().purgeSourceGeneration(SOURCE, "gen-1", claim));
        assertEquals(IIngestionStateStore.PurgeOutcome.NOT_CURRENT, store().purgeSourceGeneration(SOURCE, null, claim),
                "no generation is not any generation");

        assertEquals("hash-new", store().lookup(SOURCE, DOC).orElseThrow().contentHash());
        List<String> history = store().listRuns(SOURCE, 10).stream().map(IngestionRun::runId).toList();
        assertEquals(2, history.size(), history.toString());
        assertTrue(history.contains(run), "the run history stays");
        assertEquals("gen-2", store().stateGeneration(SOURCE).orElseThrow().generation());
    }

    @Test
    @DisplayName("state with no generation recorded is purged by a removal that recorded none")
    default void stateWithoutAGenerationMatchesNone() {
        String run = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-legacy", null, null, run);
        closeRun(run, SOURCE, IngestionRun.Status.COMPLETED);
        store().recordStoreFingerprint(SOURCE, "store-epoch=1");
        String claim = openRun(SOURCE);

        assertEquals(IIngestionStateStore.PurgeOutcome.NOT_CURRENT, store().purgeSourceGeneration(SOURCE, "gen-1", claim));
        assertEquals(IIngestionStateStore.PurgeOutcome.PURGED, store().purgeSourceGeneration(SOURCE, null, claim));

        assertTrue(store().lookup(SOURCE, DOC).isEmpty());
        assertTrue(store().storeFingerprint(SOURCE).isEmpty());
    }

    @Test
    @DisplayName("a claim that was reaped purges nothing, and a replacement's state survives")
    default void aLostClaimPurgesNothing() {
        String run = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-1", null, null, run);
        closeRun(run, SOURCE, IngestionRun.Status.COMPLETED);
        store().recordStateGeneration(SOURCE, new StateGeneration("gen-1", "sha256:a"));
        String claim = openRun(SOURCE);
        // The removal outlived the claim's lease; a replacement run took the source.
        supersede(claim);
        String replacement = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-replacement", null, null, replacement);

        assertEquals(IIngestionStateStore.PurgeOutcome.CLAIM_LOST, store().purgeSourceGeneration(SOURCE, "gen-1", claim));

        assertEquals("hash-replacement", store().lookup(SOURCE, DOC).orElseThrow().contentHash());
        assertEquals("gen-1", store().stateGeneration(SOURCE).orElseThrow().generation());
        assertEquals(replacement, store().activeRun(SOURCE).orElseThrow().runId());
    }

    @Test
    @DisplayName("a generation purge takes only the rows its claim owns")
    default void aGenerationPurgeIsFencedOnTheClaim() {
        String run = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-1", null, null, run);
        store().recordIngested(SOURCE, DOC + "/other", "hash-2", null, null, run);
        closeRun(run, SOURCE, IngestionRun.Status.COMPLETED);
        String claim = openRun(SOURCE);
        // A row the claim does not own — as one a newer claim had taken over would be.
        forceDocumentOwner(SOURCE, DOC + "/other", "a-newer-claim");

        assertEquals(IIngestionStateStore.PurgeOutcome.PURGED, store().purgeSourceGeneration(SOURCE, null, claim));

        assertTrue(store().lookup(SOURCE, DOC).isEmpty());
        assertTrue(store().lookup(SOURCE, DOC + "/other").isPresent());
    }

    @Test
    @DisplayName("the resolved scope and the scope signature are read back, kept per source, and independent of the fingerprint")
    default void resolvedScopeAndSignatureAreRecordedPerSource() {
        assertTrue(store().resolvedScope(SOURCE).isEmpty());
        assertTrue(store().scopeSignature(SOURCE).isEmpty());

        store().recordStoreFingerprint(SOURCE, "store-epoch=a");
        store().recordResolvedScope(SOURCE, "{\"Sales/Offers\":\"1abc\"}");
        store().recordScopeSignature(SOURCE, "sig-1");
        store().recordResolvedScope(OTHER_SOURCE, "{}");

        assertEquals(Optional.of("{\"Sales/Offers\":\"1abc\"}"), store().resolvedScope(SOURCE));
        assertEquals(Optional.of("sig-1"), store().scopeSignature(SOURCE));
        assertEquals(Optional.of("store-epoch=a"), store().storeFingerprint(SOURCE), "writing the scope must not "
                + "touch the store fingerprint");

        store().recordScopeSignature(SOURCE, "sig-2");
        store().recordStoreFingerprint(SOURCE, "store-epoch=b");

        assertEquals(Optional.of("sig-2"), store().scopeSignature(SOURCE));
        assertEquals(Optional.of("{\"Sales/Offers\":\"1abc\"}"), store().resolvedScope(SOURCE), "writing the "
                + "fingerprint must not touch the resolved scope");
        assertEquals(Optional.of("{}"), store().resolvedScope(OTHER_SOURCE));
        assertTrue(store().scopeSignature(OTHER_SOURCE).isEmpty());
    }

    @Test
    @DisplayName("purging a source forgets its resolved scope and its scope signature")
    default void purgeForgetsTheScope() {
        store().recordResolvedScope(SOURCE, "{}");
        store().recordScopeSignature(SOURCE, "sig-1");
        store().recordScopeSignature(OTHER_SOURCE, "sig-x");

        store().purgeSource(SOURCE);

        assertTrue(store().resolvedScope(SOURCE).isEmpty());
        assertTrue(store().scopeSignature(SOURCE).isEmpty());
        assertEquals(Optional.of("sig-x"), store().scopeSignature(OTHER_SOURCE));
    }

    // === purge ===

    @Test
    @DisplayName("purging a source forgets its documents and its run history")
    default void purgeRemovesEverythingForOneSource() {
        String runA = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-a", null, null, runA);
        closeRun(runA, SOURCE, IngestionRun.Status.COMPLETED);
        String runB = openRun(OTHER_SOURCE);
        store().recordIngested(OTHER_SOURCE, DOC, "hash-b", null, null, runB);

        store().purgeSource(SOURCE);

        assertTrue(store().lookup(SOURCE, DOC).isEmpty());
        assertTrue(store().listRuns(SOURCE, 10).isEmpty());
        assertTrue(store().lookup(OTHER_SOURCE, DOC).isPresent(), "purge must not touch another source");
    }

    @Test
    @DisplayName("listing documents returns what the source holds, tombstones included")
    default void listDocumentsIncludesTombstones() {
        String runId = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-1", null, null, runId);
        store().recordIngested(SOURCE, DOC + "/other", "hash-2", null, null, runId);
        closeRun(runId, SOURCE, IngestionRun.Status.COMPLETED);

        List<DocumentState> documents = store().listDocuments(SOURCE, 100);

        assertEquals(2, documents.size());
    }

    @Test
    @DisplayName("retired documents are not counted as held, and do not use up the count's limit")
    default void theHeldCountSkipsRetiredDocuments() {
        String runOne = openRun(SOURCE);
        for (String id : List.of("gone-1", "gone-2", "gone-3", "kept-1", "kept-2")) {
            store().recordIngested(SOURCE, id, "hash", null, null, runOne);
        }
        closeRun(runOne, SOURCE, IngestionRun.Status.COMPLETED);
        String runTwo = openRun(SOURCE);
        store().recordSeen(SOURCE, "kept-1", runTwo);
        store().recordSeen(SOURCE, "kept-2", runTwo);
        assertEquals(3, store().tombstoneMissing(SOURCE, runTwo, 1).size());
        // The orphan sweep's marker is a row, not a document.
        store().recordIngested(SOURCE, IIngestionStateStore.SWEEP_MARKER, "marker", null, null, runTwo);

        assertEquals(2, store().countHeldDocuments(SOURCE, 2));
        assertEquals(2, store().countHeldDocuments(SOURCE, 10));
    }

    // === removals: what they may take, and what is still owed ===

    @Test
    @DisplayName("a run that lost the source marks nothing gone")
    default void tombstoningIsFenced() {
        String stale = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-1", null, null, stale);
        closeRun(stale, SOURCE, IngestionRun.Status.CANCELLED);
        String current = openRun(SOURCE);

        store().markTombstoned(SOURCE, stale, List.of(DOC));
        assertFalse(store().lookup(SOURCE, DOC).orElseThrow().tombstoned());

        store().markTombstoned(SOURCE, current, List.of(DOC));
        assertTrue(store().lookup(SOURCE, DOC).orElseThrow().tombstoned());
    }

    @Test
    @DisplayName("every run that may have written a document's chunks is listed, before it writes")
    default void theRunsThatWroteADocumentAreListed() {
        String first = openRun(SOURCE);
        assertEquals(Optional.empty(), store().chunkRuns(SOURCE, DOC));
        store().startPublishing(SOURCE, DOC, first);
        assertEquals(Optional.empty(), store().chunkRuns(SOURCE, DOC), "no row, nothing written");
        store().recordIngested(SOURCE, DOC, "hash-1", "etag", "lm", first);
        assertEquals(Optional.of(Set.of(first)), store().chunkRuns(SOURCE, DOC));
        closeRun(first, SOURCE, IngestionRun.Status.COMPLETED);

        String second = openRun(SOURCE);
        store().startPublishing(SOURCE, DOC, first);
        assertEquals("hash-1", store().lookup(SOURCE, DOC).orElseThrow().contentHash(), "fenced");
        store().startPublishing(SOURCE, DOC, second);

        DocumentState publishing = store().lookup(SOURCE, DOC).orElseThrow();
        assertNull(publishing.contentHash());
        assertNull(publishing.etag());
        assertNull(publishing.lastModified());
        assertEquals(Optional.of(Set.of(first, second)), store().chunkRuns(SOURCE, DOC));

        store().recordIngested(SOURCE, DOC, "hash-2", null, null, second);
        assertEquals(Optional.of(Set.of(first, second)), store().chunkRuns(SOURCE, DOC));
        store().invalidateContent(SOURCE);
        assertEquals(Optional.empty(), store().chunkRuns(SOURCE, DOC), "its chunks may be in another store");
        store().startPublishing(SOURCE, DOC, second);
        assertEquals(Optional.empty(), store().chunkRuns(SOURCE, DOC), "one run is not the whole list");
    }

    @Test
    @DisplayName("a run that starts to publish without a list that counts is in the list a later run vouches for")
    default void aLateWriterIsInTheSuccessorsList() {
        String recorded = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-1", null, null, recorded);
        closeRun(recorded, SOURCE, IngestionRun.Status.COMPLETED);
        String late = openRun(SOURCE);
        store().invalidateContent(SOURCE);
        store().startPublishing(SOURCE, DOC, late);
        assertEquals(Optional.empty(), store().chunkRuns(SOURCE, DOC));
        closeRun(late, SOURCE, IngestionRun.Status.CANCELLED);

        String second = openRun(SOURCE);
        store().startPublishing(SOURCE, DOC, second);
        store().recordIngested(SOURCE, DOC, "hash-2", null, null, second);

        assertEquals(Optional.of(Set.of(recorded, late, second)), store().chunkRuns(SOURCE, DOC));
    }

    @Test
    @DisplayName("a document that is queued and was never ingested has no list that counts")
    default void aDocumentNeverIngestedHasNoList() {
        String run = openRun(SOURCE);
        assertEquals(IngestionWorkQueue.EnqueueOutcome.QUEUED,
                store().enqueueWork(SOURCE, run, new IngestionWorkQueue.WorkRequest(DOC, "v1", "{}"), Instant.now()));

        store().startPublishing(SOURCE, DOC, run);

        assertEquals(Optional.empty(), store().chunkRuns(SOURCE, DOC));
    }

    @Test
    @DisplayName("a list that would lose an entry stops counting until the document has been recorded again")
    default void aFullListStopsCounting() {
        String run = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-1", null, null, run);
        for (int i = 1; i < IIngestionStateStore.MAX_CHUNK_RUNS; i++) {
            store().startPublishing(SOURCE, DOC, run);
        }
        assertEquals(Optional.of(Set.of(run)), store().chunkRuns(SOURCE, DOC));

        store().startPublishing(SOURCE, DOC, run);
        assertEquals(Optional.empty(), store().chunkRuns(SOURCE, DOC));

        store().recordIngested(SOURCE, DOC, "hash-2", null, null, run);
        store().startPublishing(SOURCE, DOC, run);
        assertEquals(Optional.of(Set.of(run)), store().chunkRuns(SOURCE, DOC), "with room again");
    }

    /**
     * Re-ingests a document as a node that does not keep {@code chunkRuns} would.
     */
    void ingestedByAnEarlierRelease(String sourceId, String documentId);

    @Test
    @DisplayName("the list no longer counts once a node of an earlier release has written the document")
    default void anEarlierReleaseVoidsTheListOfRuns() {
        String run = openRun(SOURCE);
        store().recordIngested(SOURCE, DOC, "hash-1", null, null, run);

        ingestedByAnEarlierRelease(SOURCE, DOC);

        assertEquals(Optional.empty(), store().chunkRuns(SOURCE, DOC));
    }

    @Test
    @DisplayName("owed removals are kept until settled, fenced for documents, and go with the source")
    default void owedRemovalsAreKeptUntilSettled() {
        String stale = openRun(SOURCE);
        closeRun(stale, SOURCE, IngestionRun.Status.CANCELLED);
        String run = openRun(SOURCE);
        var document = OwedRemoval.document(DOC);
        var ended = OwedRemoval.run(stale);

        assertFalse(store().oweRemovals(SOURCE, stale, List.of(document)), "not this run's source any more");
        assertThrows(IllegalArgumentException.class, () -> store().oweRemovals(SOURCE, null, List.of(document)));
        assertEquals(List.of(), store().owedRemovals(SOURCE));

        assertTrue(store().oweRemovals(SOURCE, run, List.of(document)));
        assertTrue(store().oweRemovals(SOURCE, run, List.of(document)), "again is no second one");
        assertTrue(store().oweRemovals(SOURCE, null, List.of(ended)));
        assertEquals(Set.of(document, ended), Set.copyOf(store().owedRemovals(SOURCE)));
        assertEquals(2, store().owedRemovals(SOURCE).size());
        assertEquals(List.of(), store().owedRemovals(SOURCE + "-other"));

        store().settleOwedRemovals(SOURCE, stale, List.of(document));
        assertEquals(2, store().owedRemovals(SOURCE).size(), "fenced");
        store().settleOwedRemovals(SOURCE, run, List.of(document));
        assertEquals(List.of(ended), store().owedRemovals(SOURCE));

        store().purgeSource(SOURCE);
        assertEquals(List.of(), store().owedRemovals(SOURCE));
    }

    @Test
    @DisplayName("a run's removal is recorded for a source that has no state left")
    default void aRunRemovalIsOwedWithoutSourceState() {
        var ended = OwedRemoval.run("run-of-a-purged-source");
        store().purgeSource(SOURCE);

        assertTrue(store().oweRemovals(SOURCE, null, List.of(ended)));
        assertTrue(store().oweRemovals(SOURCE, null, List.of(ended)), "again is no second one");

        assertEquals(List.of(ended), store().owedRemovals(SOURCE));
        assertEquals(Optional.empty(), store().stateGeneration(SOURCE));
        assertEquals(Optional.empty(), store().storeFingerprint(SOURCE));
        openRun(SOURCE);
        assertEquals(List.of(ended), store().owedRemovals(SOURCE), "the next run finds it");
        store().purgeSource(SOURCE);
    }

    @Test
    @DisplayName("a source owes a bounded number of removals, and says when it cannot take another")
    default void owedRemovalsAreBounded() {
        String run = openRun(SOURCE);
        List<OwedRemoval> most = IntStream.range(0, IIngestionStateStore.MAX_OWED_REMOVALS)
                .mapToObj(i -> OwedRemoval.document("doc-" + i)).toList();
        assertTrue(store().oweRemovals(SOURCE, run, most));

        assertFalse(store().oweRemovals(SOURCE, run, List.of(OwedRemoval.document("one-more"))));
        assertTrue(store().oweRemovals(SOURCE, run, List.of(OwedRemoval.document("doc-0"))), "already on record");
        assertEquals(IIngestionStateStore.MAX_OWED_REMOVALS, store().owedRemovals(SOURCE).size());
    }
}
