/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.modules.ingestion.IIngestionStateStore.FolderMember;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.IngestionRun;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.StateGeneration;
import ai.labs.eddi.modules.ingestion.IngestionWorkQueue.WorkClaim;
import ai.labs.eddi.modules.ingestion.IngestionWorkQueue.WorkRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the change feed keeps in the state store — the cursor, the folder chain
 * of each document, deletions queued as work, and the run's feed status — run
 * against MongoDB, PostgreSQL and the in-memory double through the persistence
 * boundary.
 */
public interface IngestionChangeFeedContract {

    /** A store with no state for the ids this test uses. */
    IIngestionStateStore store();

    String FEED_SOURCE = "feed-src-1";
    String FEED_OTHER_SOURCE = "feed-src-2";

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MILLIS);
    }

    private String openRun(String sourceId) {
        return store().startRun(sourceId).orElseThrow(() -> new AssertionError("expected to claim a run"));
    }

    private void closeRun(String runId, String sourceId) {
        store().finishRun(new IngestionRun(runId, sourceId, IngestionRun.Status.COMPLETED, null, Instant.now(),
                0, 0, 0, 0, 0, 0, 0.0, null));
    }

    private static WorkRequest upsert(String documentId, String token, String chain) {
        return new WorkRequest(documentId, token, "{\"p\":\"0Adrive\"}", chain);
    }

    private List<String> under(String sourceId, String folderId) {
        List<String> ids = new ArrayList<>();
        String after = null;
        for (;;) {
            List<FolderMember> page = store().documentsUnderFolder(sourceId, folderId, after, 2);
            if (page.isEmpty()) {
                return ids;
            }
            page.forEach(member -> ids.add(member.documentId()));
            after = page.get(page.size() - 1).documentId();
        }
    }

    // === the cursor ===

    @Test
    @DisplayName("the change cursor moves only from the value the writer read")
    default void changeCursorIsACompareAndSet() {
        assertTrue(store().changeCursor(FEED_SOURCE).isEmpty());

        assertTrue(store().recordChangeCursor(FEED_SOURCE, null, "token-1"));
        assertEquals(Optional.of("token-1"), store().changeCursor(FEED_SOURCE));

        assertFalse(store().recordChangeCursor(FEED_SOURCE, null, "token-x"),
                "a second writer that also read 'none' must not overwrite the first");
        assertFalse(store().recordChangeCursor(FEED_SOURCE, "token-0", "token-x"),
                "a reaped run holding an older cursor must not move it");
        assertEquals(Optional.of("token-1"), store().changeCursor(FEED_SOURCE));

        assertTrue(store().recordChangeCursor(FEED_SOURCE, "token-1", "token-2"));
        assertEquals(Optional.of("token-2"), store().changeCursor(FEED_SOURCE));

        assertTrue(store().recordChangeCursor(FEED_SOURCE, "token-2", null), "a cursor can be cleared");
        assertTrue(store().changeCursor(FEED_SOURCE).isEmpty());
        assertTrue(store().recordChangeCursor(FEED_SOURCE, null, "token-3"), "and started again");
    }

    @Test
    @DisplayName("the cursor is kept per source, beside the fingerprint and the scope, and goes with a purge")
    default void changeCursorIsPerSourceAndPurged() {
        store().recordStoreFingerprint(FEED_SOURCE, "store-epoch=a");
        store().recordScopeSignature(FEED_SOURCE, "sig-1");
        store().recordResolvedScope(FEED_SOURCE, "{}");
        assertTrue(store().recordChangeCursor(FEED_SOURCE, null, "token-1"));
        assertTrue(store().recordChangeCursor(FEED_OTHER_SOURCE, null, "token-other"));

        assertEquals(Optional.of("store-epoch=a"), store().storeFingerprint(FEED_SOURCE),
                "writing the cursor must not touch the fingerprint");
        assertEquals(Optional.of("sig-1"), store().scopeSignature(FEED_SOURCE));
        assertEquals(Optional.of("{}"), store().resolvedScope(FEED_SOURCE));

        store().recordScopeSignature(FEED_SOURCE, "sig-2");
        assertEquals(Optional.of("token-1"), store().changeCursor(FEED_SOURCE),
                "writing the scope must not touch the cursor");

        store().purgeSource(FEED_SOURCE);

        assertTrue(store().changeCursor(FEED_SOURCE).isEmpty());
        assertEquals(Optional.of("token-other"), store().changeCursor(FEED_OTHER_SOURCE));
    }

    @Test
    @DisplayName("purging a generation takes the change cursor and the purged rows' folder chains")
    default void generationPurgeTakesTheCursorAndTheChains() {
        String run = openRun(FEED_SOURCE);
        store().recordIngested(FEED_SOURCE, "doc-a", "hash", null, null, run, null);
        store().recordFolderChain(FEED_SOURCE, "doc-a", run, "/1sales/");
        closeRun(run, FEED_SOURCE);
        store().recordStateGeneration(FEED_SOURCE, new StateGeneration("gen-1", "sha256:a"));
        assertTrue(store().recordChangeCursor(FEED_SOURCE, null, "token-1"));
        String purge = openRun(FEED_SOURCE);

        assertEquals(IIngestionStateStore.PurgeOutcome.PURGED,
                store().purgeSourceGeneration(FEED_SOURCE, "gen-1", purge));

        assertTrue(store().changeCursor(FEED_SOURCE).isEmpty());
        store().recordIngested(FEED_SOURCE, "doc-a", "hash", null, null, purge, null);
        assertTrue(store().lookup(FEED_SOURCE, "doc-a").orElseThrow().folderChain() == null,
                "a document recreated after the purge has no chain from before it");
    }

    // === folder chains ===

    @Test
    @DisplayName("queueing records a document's folder chain, and the documents under a folder are found by it")
    default void documentsUnderAFolderAreFoundByTheirChain() {
        String run = openRun(FEED_SOURCE);
        Instant at = now();
        store().enqueueWork(FEED_SOURCE, run, List.of(
                upsert("doc-a", "v1", "/1root/1sales/"),
                upsert("doc-b", "v1", "/1root/1sales/1offers/"),
                upsert("doc-c", "v1", "/1root/1hr/"),
                upsert("doc-d", "v1", "/1root/1sales/")), at);
        store().enqueueWork(FEED_OTHER_SOURCE, openRun(FEED_OTHER_SOURCE),
                List.of(upsert("doc-a", "v1", "/1root/1sales/")), at);

        assertEquals(List.of("doc-a", "doc-b", "doc-d"), under(FEED_SOURCE, "1sales"), "paged in id order");
        assertEquals(List.of("doc-b"), under(FEED_SOURCE, "1offers"));
        assertEquals(List.of("doc-a", "doc-b", "doc-c", "doc-d"), under(FEED_SOURCE, "1root"));
        assertEquals("/1root/1hr/", store().lookup(FEED_SOURCE, "doc-c").orElseThrow().folderChain());
        assertTrue(under(FEED_SOURCE, "1sal").isEmpty(), "a folder id matches whole segments only");
    }

    @Test
    @DisplayName("an underscore in a folder id is matched literally, never as a wildcard")
    default void folderIdsAreMatchedLiterally() {
        String run = openRun(FEED_SOURCE);
        store().enqueueWork(FEED_SOURCE, run, List.of(upsert("doc-a", "v1", "/1abc/"),
                upsert("doc-b", "v1", "/1a_c/")), now());

        assertEquals(List.of("doc-b"), under(FEED_SOURCE, "1a_c"));
    }

    @Test
    @DisplayName("a listing records the chain of an unchanged document, and only the owning run can")
    default void recordFolderChainIsFenced() {
        String first = openRun(FEED_SOURCE);
        store().recordIngested(FEED_SOURCE, "doc-a", "hash", null, null, first, null);
        closeRun(first, FEED_SOURCE);
        String second = openRun(FEED_SOURCE);

        store().recordFolderChain(FEED_SOURCE, "doc-a", first, "/1stale/");
        assertTrue(store().lookup(FEED_SOURCE, "doc-a").orElseThrow().folderChain() == null,
                "a run that no longer owns the source writes nothing");

        store().recordFolderChain(FEED_SOURCE, "doc-a", second, "/1sales/");
        assertEquals("/1sales/", store().lookup(FEED_SOURCE, "doc-a").orElseThrow().folderChain());
        assertEquals(List.of("doc-a"), under(FEED_SOURCE, "1sales"));
    }

    @Test
    @DisplayName("a gone document is not under any folder, unless it still has work queued")
    default void tombstonedDocumentsWithoutWorkAreNotUnderAFolder() {
        String run = openRun(FEED_SOURCE);
        store().recordIngested(FEED_SOURCE, "doc-gone", "hash", null, null, run, null);
        store().recordFolderChain(FEED_SOURCE, "doc-gone", run, "/1sales/");
        store().markTombstoned(FEED_SOURCE, run, List.of("doc-gone"));
        store().enqueueWork(FEED_SOURCE, run, List.of(upsert("doc-new", "v1", "/1sales/")), now());

        assertEquals(List.of("doc-new"), under(FEED_SOURCE, "1sales"),
                "a queued document with no vectors yet must be found, or a folder leaving the scope would "
                        + "leave its ingest work behind");
    }

    @Test
    @DisplayName("a queued deletion without a chain keeps the chain the row has")
    default void queueingWithoutAChainKeepsTheRecordedOne() {
        String run = openRun(FEED_SOURCE);
        store().enqueueWork(FEED_SOURCE, run, List.of(upsert("doc-a", "v1", "/1sales/")), now());
        store().enqueueWork(FEED_SOURCE, run, List.of(new WorkRequest("doc-a", IngestionWorkQueue.DELETE_TOKEN,
                "{\"p\":\"0Adrive\",\"a\":\"delete\"}")), now());

        assertEquals("/1sales/", store().lookup(FEED_SOURCE, "doc-a").orElseThrow().folderChain());
    }

    // === deletions as work ===

    @Test
    @DisplayName("a deletion queued over pending ingest work re-arms the row, and the reverse")
    default void deletionAndIngestWorkReplaceEachOther() {
        String run = openRun(FEED_SOURCE);
        Instant at = now();
        store().enqueueWork(FEED_SOURCE, run, List.of(new WorkRequest("doc-a", null, "{\"p\":\"0Adrive\"}")), at);
        store().enqueueWork(FEED_SOURCE, run, List.of(new WorkRequest("doc-a", IngestionWorkQueue.DELETE_TOKEN,
                "{\"p\":\"0Adrive\",\"a\":\"delete\"}")), at);

        List<WorkClaim> claims = store().claimWork(FEED_SOURCE, run, 10, at, at.plus(Duration.ofMinutes(5)));
        assertEquals(1, claims.size());
        assertEquals(IngestionWorkQueue.DELETE_TOKEN, claims.get(0).versionToken(),
                "a deletion over a native file's null token must not pass for equal work");
        assertEquals(2, claims.get(0).workVersion());
    }

    @Test
    @DisplayName("a queued deletion is visible on the row and on the folder lookup, and goes when work replaces it")
    default void queuedDeletionIsVisible() {
        String run = openRun(FEED_SOURCE);
        Instant at = now();
        store().enqueueWork(FEED_SOURCE, run, List.of(upsert("doc-a", "v1", "/1sales/")), at);
        assertFalse(store().lookup(FEED_SOURCE, "doc-a").orElseThrow().deletionPending());
        assertTrue(store().lookup(FEED_SOURCE, "doc-a").orElseThrow().holdsAnything(), "queued work counts");

        store().enqueueWork(FEED_SOURCE, run, List.of(new WorkRequest("doc-a", IngestionWorkQueue.DELETE_TOKEN,
                "{\"p\":\"0Adrive\",\"a\":\"delete\"}")), at);
        assertTrue(store().lookup(FEED_SOURCE, "doc-a").orElseThrow().deletionPending());
        assertTrue(store().documentsUnderFolder(FEED_SOURCE, "1sales", null, 10).get(0).deletionPending());

        store().enqueueWork(FEED_SOURCE, run, List.of(upsert("doc-a", "v2", "/1sales/")), at);
        assertFalse(store().lookup(FEED_SOURCE, "doc-a").orElseThrow().deletionPending());
        assertFalse(store().documentsUnderFolder(FEED_SOURCE, "1sales", null, 10).get(0).deletionPending());
    }

    @Test
    @DisplayName("a deletion that was poisoned still counts as a queued deletion, so a restored file is queued over it")
    default void poisonedDeletionStaysVisible() {
        String run = openRun(FEED_SOURCE);
        Instant at = now();
        store().enqueueWork(FEED_SOURCE, run, List.of(new WorkRequest("doc-a", IngestionWorkQueue.DELETE_TOKEN,
                "{\"p\":\"0Adrive\",\"a\":\"delete\"}")), at);
        var claim = store().claimWork(FEED_SOURCE, run, 10, at, at.plus(Duration.ofMinutes(5))).get(0);
        store().failWork(FEED_SOURCE, "doc-a", run, claim.workVersion(), "boom", at, 1);

        assertTrue(store().lookup(FEED_SOURCE, "doc-a").orElseThrow().deletionPending(),
                "a retry re-arms a poisoned deletion unchanged, so it must not read as nothing queued");
    }
    @Test
    @DisplayName("a poisoned upsert of a never-ingested document is still held work: found under its folder and not absent")
    default void poisonedUpsertStaysHeld() {
        String run = openRun(FEED_SOURCE);
        Instant at = now();
        store().enqueueWork(FEED_SOURCE, run, List.of(upsert("doc-p", "v1", "/1sales/")), at);
        var claim = store().claimWork(FEED_SOURCE, run, 10, at, at.plus(Duration.ofMinutes(5))).get(0);
        store().failWork(FEED_SOURCE, "doc-p", run, claim.workVersion(), "boom", at, 1);

        assertTrue(store().lookup(FEED_SOURCE, "doc-p").orElseThrow().holdsAnything(),
                "retryable work: the feed must be able to replace it with a deletion");
        assertEquals(1, store().documentsUnderFolder(FEED_SOURCE, "1sales", null, 10).size());
    }
    @Test
    @DisplayName("a tombstoned row with nothing queued holds nothing to delete")
    default void tombstonedRowHoldsNothing() {
        String run = openRun(FEED_SOURCE);
        store().recordIngested(FEED_SOURCE, "doc-a", "hash", null, null, run, null);
        assertTrue(store().lookup(FEED_SOURCE, "doc-a").orElseThrow().holdsAnything());
        store().markTombstoned(FEED_SOURCE, run, List.of("doc-a"));
        assertFalse(store().lookup(FEED_SOURCE, "doc-a").orElseThrow().holdsAnything());
    }

    @Test
    @DisplayName("a complete listing does not withdraw a queued deletion of a document it did not see")
    default void cancelUnlistedWorkKeepsDeletions() {
        String first = openRun(FEED_SOURCE);
        Instant at = now();
        store().enqueueWork(FEED_SOURCE, first, List.of(
                new WorkRequest("doc-removed", IngestionWorkQueue.DELETE_TOKEN, "{\"p\":\"0Adrive\",\"a\":\"delete\"}"),
                upsert("doc-unlisted", "v1", null)), at);
        closeRun(first, FEED_SOURCE);

        String second = openRun(FEED_SOURCE);
        assertEquals(1, store().cancelUnlistedWork(FEED_SOURCE, second));

        List<WorkClaim> left = store().claimWork(FEED_SOURCE, second, 10, at, at.plus(Duration.ofMinutes(5)));
        assertEquals(List.of("doc-removed"), left.stream().map(WorkClaim::documentId).toList());
    }

    // === the run ===

    @Test
    @DisplayName("a run records what it did with the change feed, and an older row reads as none")
    default void runRecordsItsChangeFeed() {
        String run = openRun(FEED_SOURCE);
        store().finishRun(new IngestionRun(run, FEED_SOURCE, IngestionRun.Status.COMPLETED, null, Instant.now(),
                3, 1, 0, 0, 1, 4, 0.0, null, 0, "COMPLETED", IngestionRun.Trigger.SCHEDULED, 0, null, "APPLIED", 7));
        String plain = openRun(FEED_OTHER_SOURCE);
        closeRun(plain, FEED_OTHER_SOURCE);

        IngestionRun recorded = store().listRuns(FEED_SOURCE, 1).get(0);
        assertEquals("APPLIED", recorded.changeFeed());
        assertEquals(7, recorded.changesSeen());
        IngestionRun without = store().listRuns(FEED_OTHER_SOURCE, 1).get(0);
        assertEquals(null, without.changeFeed());
        assertEquals(0, without.changesSeen());
    }
}
