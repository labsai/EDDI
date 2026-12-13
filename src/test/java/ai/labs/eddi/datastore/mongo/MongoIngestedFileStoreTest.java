/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.mongo;

import ai.labs.eddi.modules.ingestion.files.IIngestedFileStore;
import ai.labs.eddi.modules.ingestion.files.IngestedFileIds;
import ai.labs.eddi.modules.ingestion.files.IngestedFileStoreContract;
import ai.labs.eddi.modules.ingestion.mongo.MongoIngestedFileStore;
import ai.labs.eddi.modules.ingestion.mongo.MongoIngestionStateStore;
import com.mongodb.client.gridfs.GridFSBuckets;
import com.mongodb.client.gridfs.model.GridFSUploadOptions;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Updates;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The shared {@link IngestedFileStoreContract} against MongoDB GridFS. */
@DisplayName("MongoIngestedFileStore")
class MongoIngestedFileStoreTest extends MongoTestBase implements IngestedFileStoreContract {

    private MongoIngestedFileStore store;

    @BeforeEach
    void setUp() {
        dropCollections("rag_ingested_files.files", "rag_ingested_files.chunks", "rag_ingested_files.seq", "rag_ingested_files.admission",
                "rag_ingestion_runs");
        // Rebuilt per test: the constructor creates the index the queries rely on,
        // and dropping the collections drops it with them.
        store = new MongoIngestedFileStore(getDatabase());
    }

    @Override
    public IIngestedFileStore store() {
        return store;
    }

    @Test
    @DisplayName("deleting a version takes the spare copy it superseded too, so that copy never becomes current (#1179)")
    void deletingAVersionTakesTheSpareCopyItSuperseded() {
        // Two same-name uploads racing each leave the other's copy: a spare, older copy
        // under the same file id, hidden behind the newest.
        var older = store.store(SOURCE, "handbook.pdf", "application/pdf", "older".getBytes(StandardCharsets.UTF_8));
        uploadRaw(older.fileId(), "newer", 2L, null);
        var listed = store.list(SOURCE).get(0);
        assertNotEquals(older.version(), listed.version());

        assertTrue(store.deleteVersion(SOURCE, listed));

        assertTrue(store.find(SOURCE, older.fileId()).isEmpty(), "the older copy must not resurface");
    }

    @Test
    @DisplayName("a same-name upload that completes after the listing survives the removal even when its writer's clock runs behind")
    void aLaterUploadWithAnEarlierClockSurvivesTheRemoval() {
        var first = store.store(SOURCE, "handbook.pdf", "application/pdf", "one".getBytes(StandardCharsets.UTF_8));
        var listed = store.list(SOURCE).get(0);
        // Another instance finishes a same-name upload after the listing; its clock is
        // an
        // hour behind, so its uploadDate sorts before the listed copy's.
        uploadRaw(first.fileId(), "two", 1_000L, new Date(listed.uploadedAt().toEpochMilli() - 3_600_000L));

        assertTrue(store.deleteVersion(SOURCE, listed));

        var current = store.find(SOURCE, first.fileId());
        assertTrue(current.isPresent(), "the later upload must survive");
        assertNotEquals(listed.version(), current.get().version(), "the survivor is the later upload, not the removed copy");
        assertEquals("two".length(), current.get().sizeBytes());
    }

    @Test
    @DisplayName("a copy still being uploaded is invisible to listings, reads and the usage count")
    void aStagedCopyIsInvisible() {
        String fileId = IngestedFileIds.forFileName("handbook.pdf");
        uploadRaw(fileId, "pending", null, null, true);

        assertTrue(store.list(SOURCE).isEmpty());
        assertTrue(store.find(SOURCE, fileId).isEmpty());
        assertTrue(store.load(SOURCE, fileId).isEmpty());
        assertEquals(0, store.usage(SOURCE).fileCount());
    }

    @Test
    @DisplayName("a stored copy is visible once its sequence is committed")
    void aCommittedCopyIsVisible() {
        var stored = store.store(SOURCE, "handbook.pdf", "application/pdf", "done".getBytes(StandardCharsets.UTF_8));

        assertEquals(1, store.list(SOURCE).size());
        assertEquals(1, store.usage(SOURCE).fileCount());
        assertTrue(stored.version().contains(":"));
    }

    @Test
    @DisplayName("deleting the newest of two legacy copies takes the older one too, so it does not resurface")
    void deletingALegacyVersionTakesTheOlderLegacyCopy() {
        String fileId = IngestedFileIds.forFileName("handbook.pdf");
        uploadRaw(fileId, "older", null, new Date(1_000L), false);
        uploadRaw(fileId, "newer", null, new Date(2_000L), false);
        var listed = store.list(SOURCE).get(0);
        assertEquals("newer".length(), listed.sizeBytes());

        assertTrue(store.deleteVersion(SOURCE, listed));

        assertTrue(store.find(SOURCE, fileId).isEmpty(), "the older legacy copy must not resurface");
    }

    @Test
    @DisplayName("deleting a sequenced version takes the legacy copies below it, and spares one being uploaded")
    void deletingASequencedVersionTakesLegacyCopiesButNotStagedOnes() {
        String fileId = IngestedFileIds.forFileName("handbook.pdf");
        uploadRaw(fileId, "legacy", null, new Date(1_000L), false);
        // Written raw: store() would itself delete the legacy copy as a previous one.
        uploadRaw(fileId, "now", 1L, null);
        uploadRaw(fileId, "inflight", null, null, true);
        var files = getDatabase().getCollection("rag_ingested_files.files");
        assertEquals(2, files.countDocuments(Filters.ne("metadata.staged", true)), "both visible copies exist");

        assertTrue(store.deleteVersion(SOURCE, store.list(SOURCE).get(0)));

        assertTrue(store.find(SOURCE, fileId).isEmpty(), "the legacy copy must not resurface");
        assertEquals(1, getDatabase().getCollection("rag_ingested_files.files")
                .countDocuments(Filters.eq("metadata.staged", true)), "the upload in flight must survive");
    }

    @Test
    @DisplayName("a copy published after the listing but not yet sequenced survives the removal")
    void aPublishedUnsequencedCopySurvivesTheRemoval() {
        var first = store.store(SOURCE, "handbook.pdf", "application/pdf", "one".getBytes(StandardCharsets.UTF_8));
        var listed = store.list(SOURCE).get(0);
        // A same-name upload became visible after the listing and has not taken its
        // number yet.
        uploadRaw(first.fileId(), "two", null, null, false, true);

        assertTrue(store.deleteVersion(SOURCE, listed));

        assertEquals("two".length(), store.find(SOURCE, first.fileId()).orElseThrow().sizeBytes());
    }

    @Test
    @DisplayName("a copy published long ago and never sequenced is deleted with the version that superseded it")
    void anAbandonedUnsequencedCopyIsDeletedAsASpare() {
        String fileId = IngestedFileIds.forFileName("handbook.pdf");
        uploadRaw(fileId, "stuck", null, new Date(1_000L), false, true);
        uploadRaw(fileId, "now", 1L, null);

        assertTrue(store.deleteVersion(SOURCE, store.list(SOURCE).get(0)));

        assertTrue(store.find(SOURCE, fileId).isEmpty(), "the abandoned copy must not resurface");
    }

    @Test
    @DisplayName("an upload interrupted before it was published is reclaimed by the next upload of that file, a fresh one is not")
    void anAbandonedStagedCopyIsReclaimed() {
        String fileId = IngestedFileIds.forFileName("handbook.pdf");
        uploadRaw(fileId, "abandoned", null, new Date(1_000L), true);
        uploadRaw(fileId, "inflight", null, null, true);
        var files = getDatabase().getCollection("rag_ingested_files.files");

        store.store(SOURCE, "handbook.pdf", "application/pdf", "next".getBytes(StandardCharsets.UTF_8));

        assertEquals(1, files.countDocuments(Filters.eq("metadata.staged", true)), "only the fresh one is left");
        assertEquals(2, files.countDocuments(), "the abandoned copy is gone");
        assertEquals(2, getDatabase().getCollection("rag_ingested_files.chunks").countDocuments(),
                "and so are its chunks");
    }

    @Test
    @DisplayName("an upload that started before a listing survives the removal of the listed version, whichever side of it it publishes")
    void aSlowUploadSurvivesTheRemovalInBothPublicationOrders() throws Exception {
        for (boolean publishesBeforeRemoval : new boolean[]{true, false}) {
            dropCollections("rag_ingested_files.files", "rag_ingested_files.chunks", "rag_ingested_files.seq", "rag_ingestion_runs");
            var slowGate = new CountDownLatch(1);
            var publishedGate = new CountDownLatch(1);
            var uploadedSeen = new CountDownLatch(1);
            var publishedSeen = new CountDownLatch(1);
            var gated = new MongoIngestedFileStore(getDatabase()) {
                @Override
                protected void afterStep(String step, ObjectId copy) {
                    if (!"slow".equals(Thread.currentThread().getName())) {
                        return;
                    }
                    try {
                        if (STEP_UPLOADED.equals(step)) {
                            uploadedSeen.countDown();
                            slowGate.await();
                        } else if (STEP_PUBLISHED.equals(step)) {
                            publishedSeen.countDown();
                            publishedGate.await();
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            };
            var slow = new AtomicReference<IIngestedFileStore.StoredFile>();
            // A different length from the fast copy, so the assertions below tell the two
            // apart.
            byte[] slowBytes = "slow upload".getBytes(StandardCharsets.UTF_8);
            Thread slowUpload = new Thread(() -> slow.set(gated.store(SOURCE, "handbook.pdf", "application/pdf", slowBytes)), "slow");
            slowUpload.setDaemon(true);
            slowUpload.start();
            try {
                assertTrue(uploadedSeen.await(30, TimeUnit.SECONDS));
                // The slow upload has written its bytes and waits; another finishes and is
                // listed.
                gated.store(SOURCE, "handbook.pdf", "application/pdf", "fast".getBytes(StandardCharsets.UTF_8));
                var listed = gated.list(SOURCE).get(0);

                if (publishesBeforeRemoval) {
                    slowGate.countDown();
                    publishedGate.countDown();
                    slowUpload.join(30_000);
                    assertTrue(gated.deleteVersion(SOURCE, listed));
                } else {
                    // The removal runs while the slow upload is still unpublished: its gate
                    // stays closed until the listed version is gone.
                    assertTrue(gated.deleteVersion(SOURCE, listed));
                    slowGate.countDown();
                    assertTrue(publishedSeen.await(30, TimeUnit.SECONDS));
                    publishedGate.countDown();
                    slowUpload.join(30_000);
                }
                assertTrue(slow.get() != null, "the slow upload must have reported success");
                var surviving = gated.find(SOURCE, slow.get().fileId()).orElseThrow();
                assertEquals(slow.get().version(), surviving.version(),
                        "the upload that reported success must still be there (publishes before removal: " + publishesBeforeRemoval + ")");
                assertEquals(slowBytes.length, surviving.sizeBytes());
            } finally {
                // A failed assertion must not leave the worker blocked on a gate.
                slowGate.countDown();
                publishedGate.countDown();
                slowUpload.join(30_000);
            }
        }
    }

    @Test
    @DisplayName("a copy stays invisible until one write gives it its number and publishes it")
    void aCopyIsPublishedWithItsNumberInOneWrite() {
        var seenWhileUploaded = new AtomicReference<Integer>();
        var seenAfterPublished = new AtomicReference<IIngestedFileStore.StoredFile>();
        var observing = new MongoIngestedFileStore(getDatabase()) {
            @Override
            protected void afterStep(String step, ObjectId copy) {
                if (STEP_UPLOADED.equals(step)) {
                    seenWhileUploaded.set(list(SOURCE).size());
                } else if (STEP_PUBLISHED.equals(step)) {
                    seenAfterPublished.set(list(SOURCE).get(0));
                }
            }
        };

        var stored = observing.store(SOURCE, "handbook.pdf", "application/pdf", "one".getBytes(StandardCharsets.UTF_8));

        assertEquals(0, seenWhileUploaded.get(), "not listable before it is published");
        assertTrue(seenAfterPublished.get().version().contains(":"), "listable only with its number");
        assertEquals(stored.version(), seenAfterPublished.get().version());
    }

    @Test
    @DisplayName("a publication whose outcome was lost after it was applied is kept, not rolled back")
    void anAppliedPublicationIsNotRolledBack() {
        var timingOut = new MongoIngestedFileStore(getDatabase()) {
            @Override
            protected void afterStep(String step, ObjectId copy) {
                if (STEP_PUBLISHED.equals(step)) {
                    // The update was applied; the acknowledgement is what failed.
                    throw new IllegalStateException("write concern timed out");
                }
            }
        };

        var stored = timingOut.store(SOURCE, "handbook.pdf", "application/pdf", "one".getBytes(StandardCharsets.UTF_8));

        assertEquals(1, store.list(SOURCE).size(), "the published copy is still there");
        assertTrue(store.find(SOURCE, stored.fileId()).isPresent());
    }

    @Test
    @DisplayName("an expired upload admission is taken over; a released one leaves no lease behind")
    void anExpiredAdmissionIsTakenOver() {
        var admissions = getDatabase().getCollection("rag_ingested_files.admission");
        admissions.insertOne(new Document("_id", SOURCE).append("holder", "dead")
                .append("until", new Date(System.currentTimeMillis() - 1_000L)));

        assertEquals("ran", store.withUploadAdmission(SOURCE, () -> "ran"));

        assertEquals(0, admissions.countDocuments(Filters.eq("_id", SOURCE)), "released by its holder");
    }

    @Test
    @DisplayName("a delete under a held claim removes the listed version")
    void aHeldClaimDeletesTheListedVersion() {
        var state = new MongoIngestionStateStore(getDatabase());
        String claim = state.startRun(SOURCE).orElseThrow();
        var stored = store.store(SOURCE, "handbook.pdf", "application/pdf", "one".getBytes(StandardCharsets.UTF_8));

        assertTrue(store.deleteVersionUnderClaim(SOURCE, store.list(SOURCE).get(0), claim));

        assertTrue(store.find(SOURCE, stored.fileId()).isEmpty());
    }

    @Test
    @DisplayName("a delete under a claim that was reaped and taken over is refused and removes nothing")
    void aLostClaimDeletesNothing() {
        var state = new MongoIngestionStateStore(getDatabase());
        String stale = state.startRun(SOURCE).orElseThrow();
        var stored = store.store(SOURCE, "handbook.pdf", "application/pdf", "one".getBytes(StandardCharsets.UTF_8));
        var listed = store.list(SOURCE).get(0);
        state.reapStaleRuns(SOURCE, Instant.now().plusSeconds(60));
        state.startRun(SOURCE).orElseThrow();

        assertThrows(IIngestedFileStore.ClaimNotHeldException.class, () -> store.deleteVersionUnderClaim(SOURCE, listed, stale));

        assertTrue(store.find(SOURCE, stored.fileId()).isPresent(), "the new holder's file is untouched");
    }

    @Test
    @DisplayName("a claim of another source does not authorise a delete, and neither does an unknown one")
    void aClaimOfAnotherSourceOrNoneIsRefused() {
        var state = new MongoIngestionStateStore(getDatabase());
        String other = state.startRun(OTHER_SOURCE).orElseThrow();
        store.store(SOURCE, "handbook.pdf", "application/pdf", "one".getBytes(StandardCharsets.UTF_8));
        var listed = store.list(SOURCE).get(0);

        assertThrows(IIngestedFileStore.ClaimNotHeldException.class, () -> store.deleteVersionUnderClaim(SOURCE, listed, other));
        assertThrows(IIngestedFileStore.ClaimNotHeldException.class, () -> store.deleteVersionUnderClaim(SOURCE, listed, "nope"));
        assertEquals(1, store.list(SOURCE).size());
    }

    @Test
    @DisplayName("a claim that is no longer RUNNING stops the delete before any copy, spare or listed, is removed")
    void aClaimThatEndedDeletesNoCopy() {
        var state = new MongoIngestionStateStore(getDatabase());
        String claim = state.startRun(SOURCE).orElseThrow();
        var older = store.store(SOURCE, "handbook.pdf", "application/pdf", "older".getBytes(StandardCharsets.UTF_8));
        uploadRaw(older.fileId(), "newer", 2L, null);
        var listed = store.list(SOURCE).get(0);
        getDatabase().getCollection("rag_ingestion_runs").updateOne(Filters.eq("runId", claim), Updates.set("status", "FAILED"));

        assertThrows(IIngestedFileStore.ClaimNotHeldException.class, () -> store.deleteVersionUnderClaim(SOURCE, listed, claim));

        assertEquals(2, getDatabase().getCollection("rag_ingested_files.files").countDocuments(), "no copy was deleted");
    }

    private void uploadRaw(String fileId, String content, long seq, Date uploadDate) {
        uploadRaw(fileId, content, seq, uploadDate, false);
    }

    private void uploadRaw(String fileId, String content, Long seq, Date uploadDate, boolean staged) {
        uploadRaw(fileId, content, seq, uploadDate, staged, false);
    }

    private void uploadRaw(String fileId, String content, Long seq, Date uploadDate, boolean staged,
                           boolean published) {
        Document metadata = new Document("sourceKey", SOURCE).append("fileId", fileId)
                .append("mimeType", "application/pdf").append("contentHash", "h");
        if (seq != null) {
            metadata.append("seq", seq);
        }
        if (staged) {
            metadata.append("staged", true);
        } else if (published) {
            metadata.append("staged", false);
        }
        ObjectId id = GridFSBuckets.create(getDatabase(), "rag_ingested_files").uploadFromStream("handbook.pdf",
                new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)),
                new GridFSUploadOptions().metadata(metadata));
        if (uploadDate != null) {
            getDatabase().getCollection("rag_ingested_files.files").updateOne(Filters.eq("_id", id),
                    Updates.set("uploadDate", uploadDate));
        }
    }
}
