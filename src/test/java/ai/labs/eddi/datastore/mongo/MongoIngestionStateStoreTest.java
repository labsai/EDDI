/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.mongo;

import ai.labs.eddi.modules.ingestion.IIngestionStateStore;
import ai.labs.eddi.modules.ingestion.IngestionCursorStoreContract;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.IngestionRun;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.StateGeneration;
import ai.labs.eddi.modules.ingestion.IngestionChangeFeedContract;
import ai.labs.eddi.modules.ingestion.IngestionMediaContract;
import ai.labs.eddi.modules.ingestion.IngestionStateStoreContract;
import ai.labs.eddi.modules.ingestion.IngestionWorkQueue.EnqueueOutcome;
import ai.labs.eddi.modules.ingestion.IngestionWorkQueue.WorkCounts;
import ai.labs.eddi.modules.ingestion.IngestionWorkQueue.WorkRequest;
import ai.labs.eddi.modules.ingestion.IngestionWorkQueueContract;
import ai.labs.eddi.modules.ingestion.mongo.MongoIngestionStateStore;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Updates;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The shared {@link IngestionStateStoreContract} against MongoDB.
 */
@DisplayName("MongoIngestionStateStore")
class MongoIngestionStateStoreTest extends MongoTestBase
        implements
            IngestionStateStoreContract,
            IngestionWorkQueueContract,
            IngestionChangeFeedContract,
            IngestionCursorStoreContract,
            IngestionMediaContract {

    private MongoIngestionStateStore store;

    @BeforeEach
    void setUp() {
        dropCollections("rag_ingestion_documents", "rag_ingestion_runs", "rag_ingestion_sources", "rag_ingestion_pending_cleanups",
                "rag_ingestion_spend");
        // Rebuilt per test: the constructor creates the indexes, including the
        // partial unique index that enforces one in-flight run per source, and
        // dropping the collections drops those with them.
        store = new MongoIngestionStateStore(getDatabase());
    }

    @Override
    public IIngestionStateStore store() {
        return store;
    }

    @Test
    @DisplayName("a pending cleanup written before forgotten content was noted reads as not noted, and takes the note")
    void aCleanupWithoutTheNoteReads() {
        getDatabase().getCollection("rag_ingestion_pending_cleanups").insertOne(new Document("cleanupKey", "kb-1:a@loc")
                .append("ragConfigId", "kb-1").append("recordId", "r").append("vectorsRemoved", false));

        var owed = store.pendingCleanup("kb-1:a@loc").orElseThrow();
        assertFalse(owed.contentForgotten());
        assertTrue(store.markPendingCleanupContentForgotten(owed));
        assertTrue(store.pendingCleanup("kb-1:a@loc").orElseThrow().contentForgotten());
    }

    @Test
    @DisplayName("a document written before the work table reads as having no work, and takes work")
    void aRowWrittenBeforeTheWorkTableHasNoWork() {
        getDatabase().getCollection("rag_ingestion_documents").insertOne(new Document("sourceId", "legacy")
                .append("documentId", "doc").append("contentHash", "hash").append("missedRuns", 0)
                .append("tombstoned", false));

        assertEquals("hash", store.lookup("legacy", "doc").orElseThrow().contentHash());
        assertEquals(WorkCounts.NONE, store.workCounts("legacy", Instant.now()));
        String run = store.startRun("legacy").orElseThrow();
        assertEquals(EnqueueOutcome.QUEUED,
                store.enqueueWork("legacy", run, new WorkRequest("doc", "v2", "{}"), Instant.now()));
        assertEquals(1, store.claimWork("legacy", run, 10, Instant.now(), Instant.now().plusSeconds(60)).size());
    }

    @Override
    public void forceClaimedBy(String sourceId, String documentId, String claimer) {
        getDatabase().getCollection("rag_ingestion_documents").updateOne(
                Filters.and(Filters.eq("sourceId", sourceId), Filters.eq("documentId", documentId)),
                Updates.set("claimedBy", claimer));
    }

    @Override
    public void ingestedByAnEarlierRelease(String sourceId, String documentId) {
        getDatabase().getCollection("rag_ingestion_documents").updateOne(
                Filters.and(Filters.eq("sourceId", sourceId), Filters.eq("documentId", documentId)),
                Updates.set("lastIngestedAt", Date.from(Instant.now().plusSeconds(5))));
    }

    @Override
    public void forceDocumentOwner(String sourceId, String documentId, String runId) {
        getDatabase().getCollection("rag_ingestion_documents").updateOne(
                Filters.and(Filters.eq("sourceId", sourceId), Filters.eq("documentId", documentId)),
                Updates.set("fencingRunId", runId));
    }
    @Test
    @DisplayName("a claim whose source-row stamp fails is closed before the failure is thrown, so the next start is not blocked")
    void aFailedClaimStartReleasesItsReservation() {
        var failing = new MongoIngestionStateStore(getDatabase()) {
            private boolean failed;

            @Override
            protected void stampOwner(String sourceId, String runId) {
                if (!failed) {
                    failed = true;
                    throw new IllegalStateException("the source row write failed");
                }
                super.stampOwner(sourceId, runId);
            }
        };

        assertThrows(IllegalStateException.class, () -> failing.startRun(SOURCE));

        assertTrue(failing.activeRun(SOURCE).isEmpty(), "the orphaned claim is closed");
        assertTrue(failing.startRun(SOURCE).isPresent(), "an immediate retry can claim the source");
    }

    @Test
    @DisplayName("a generation purge takes run rows written before runs were numbered, and keeps the claim")
    void aGenerationPurgeTakesUnnumberedRunRows() {
        String legacy = store.startRun(SOURCE).orElseThrow();
        store.finishRun(new IngestionRun(legacy, SOURCE, IngestionRun.Status.COMPLETED, null, Instant.now(), 0, 0, 0, 0, 0, 0, 0.0, null));
        // A row from before claims carried a sequence number has no generation field.
        getDatabase().getCollection("rag_ingestion_runs").updateOne(Filters.eq("runId", legacy), Updates.unset("generation"));
        store.recordStateGeneration(SOURCE, new StateGeneration("gen-1", "sha256:a"));
        String claim = store.startRun(SOURCE).orElseThrow();

        assertEquals(IIngestionStateStore.PurgeOutcome.PURGED, store.purgeSourceGeneration(SOURCE, "gen-1", claim));

        assertEquals(List.of(claim), store.listRuns(SOURCE, 10).stream().map(IngestionRun::runId).toList(),
                "the unnumbered row goes; the claim stays");
    }

    @Test
    @DisplayName("a replacement run that records its fingerprint after the last claim check keeps its source row: the purge answers CLAIM_LOST")
    void aSourceRowWrittenAfterTheLastClaimCheckIsNotDeleted() {
        store.recordStateGeneration(SOURCE, new StateGeneration("gen-1", "sha256:a"));
        String claim = store.startRun(SOURCE).orElseThrow();
        var racing = new MongoIngestionStateStore(getDatabase()) {
            @Override
            protected void beforeSourceRowDelete() {
                // The claim was reaped after its last check and a replacement run, at the
                // same location, kept the generation and recorded its fingerprint.
                recordStoreFingerprint(SOURCE, "replacement-fingerprint");
            }
        };

        assertEquals(IIngestionStateStore.PurgeOutcome.CLAIM_LOST, racing.purgeSourceGeneration(SOURCE, "gen-1", claim));

        assertEquals("replacement-fingerprint", store.storeFingerprint(SOURCE).orElseThrow(), "the replacement's row is kept");
        assertEquals("gen-1", store.stateGeneration(SOURCE).orElseThrow().generation());
    }

    @Test
    @DisplayName("a replacement claim that keeps the generation and records nothing still protects the source row")
    void aReplacementClaimThatRecordsNothingProtectsTheRow() {
        store.recordStateGeneration(SOURCE, new StateGeneration("gen-1", "sha256:a"));
        store.recordStoreFingerprint(SOURCE, "fp");
        String claim = store.startRun(SOURCE).orElseThrow();
        var racing = new MongoIngestionStateStore(getDatabase()) {
            @Override
            protected void beforeSourceRowDelete() {
                // Reaped, and a run of the re-added source claims the slot at the same
                // location; it records nothing yet.
                reapStaleRuns(SOURCE, Instant.now().plusSeconds(60));
                startRun(SOURCE).orElseThrow();
            }
        };

        assertEquals(IIngestionStateStore.PurgeOutcome.CLAIM_LOST, racing.purgeSourceGeneration(SOURCE, "gen-1", claim));

        assertEquals("fp", store.storeFingerprint(SOURCE).orElseThrow());
        assertEquals("gen-1", store.stateGeneration(SOURCE).orElseThrow().generation());
    }

    @Test
    @DisplayName("a source row written before revisions existed is purged, and a write after the read still protects it")
    void aRowWithoutARevisionIsPurgedUnlessWrittenSince() {
        store.recordStateGeneration(SOURCE, new StateGeneration("gen-1", "sha256:a"));
        // A claim stamps the row, so it is taken first; the token is removed after.
        String claim = store.startRun(SOURCE).orElseThrow();
        getDatabase().getCollection("rag_ingestion_sources").updateOne(Filters.eq("sourceId", SOURCE), Updates.unset("rev"));

        assertEquals(IIngestionStateStore.PurgeOutcome.PURGED, store.purgeSourceGeneration(SOURCE, "gen-1", claim));
        assertTrue(store.stateGeneration(SOURCE).isEmpty());

        store.recordStateGeneration(SOURCE, new StateGeneration("gen-1", "sha256:a"));
        getDatabase().getCollection("rag_ingestion_sources").updateOne(Filters.eq("sourceId", SOURCE), Updates.unset("rev"));
        var racing = new MongoIngestionStateStore(getDatabase()) {
            @Override
            protected void beforeSourceRowDelete() {
                recordStoreFingerprint(SOURCE, "written-since");
            }
        };
        assertEquals(IIngestionStateStore.PurgeOutcome.CLAIM_LOST, racing.purgeSourceGeneration(SOURCE, "gen-1", claim));
        assertEquals("written-since", store.storeFingerprint(SOURCE).orElseThrow());
    }
}
