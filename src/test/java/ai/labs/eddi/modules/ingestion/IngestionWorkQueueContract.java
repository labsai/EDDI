/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.modules.ingestion.IIngestionStateStore.DocumentState;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.IngestionRun;
import ai.labs.eddi.modules.ingestion.IngestionWorkQueue.EnqueueOutcome;
import ai.labs.eddi.modules.ingestion.IngestionWorkQueue.FailOutcome;
import ai.labs.eddi.modules.ingestion.IngestionWorkQueue.WorkClaim;
import ai.labs.eddi.modules.ingestion.IngestionWorkQueue.WorkCounts;
import ai.labs.eddi.modules.ingestion.IngestionWorkQueue.WorkRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The behaviour every backend of the work table ({@link IngestionWorkQueue})
 * must share, run against MongoDB, PostgreSQL and the in-memory double —
 * through the persistence boundary, not around it.
 */
public interface IngestionWorkQueueContract {

    /** A store with no state for the ids this test uses. */
    IIngestionStateStore store();

    String WORK_SOURCE = "work-src-1";
    String WORK_OTHER_SOURCE = "work-src-2";

    /** Truncated, as both databases store time to the millisecond or coarser. */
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

    private static WorkRequest request(String documentId, String token) {
        return new WorkRequest(documentId, token, "{\"p\":\"implicit\",\"d\":\"" + documentId + "\"}");
    }

    private List<WorkClaim> claimAll(String sourceId, String runId, Instant at) {
        return store().claimWork(sourceId, runId, 1_000, at, at.plus(Duration.ofMinutes(30)));
    }

    @Test
    @DisplayName("a queued document the source never held is a row with no vectors, stamped by the listing run")
    default void queueingANewDocumentWritesARowWithoutVectors() {
        String run = openRun(WORK_SOURCE);
        assertEquals(EnqueueOutcome.QUEUED, store().enqueueWork(WORK_SOURCE, run, request("doc-a", "v1"), now()));

        DocumentState state = store().lookup(WORK_SOURCE, "doc-a").orElseThrow();
        assertTrue(state.tombstoned(), "a queued document has no vectors yet");
        assertNull(state.contentHash(), "and no content hash: it was never ingested");
        assertNull(state.lastIngestedAt());
        assertEquals(run, state.lastRunId(), "the listing saw it, so it must not count as missed");
        assertTrue(state.hasChanged("v1"), "it must read as needing an embedding");
        assertTrue(store().bumpAndFindMissing(WORK_SOURCE, run, 1).isEmpty(),
                "a row without vectors is never reported gone: there is nothing to delete");
    }

    @Test
    @DisplayName("queueing never touches what a document was ingested as")
    default void queueingAnIngestedDocumentKeepsItsState() {
        String first = openRun(WORK_SOURCE);
        store().recordIngested(WORK_SOURCE, "doc-a", "hash-1", "etag", "lm", first, "cite");
        closeRun(first, WORK_SOURCE);

        String second = openRun(WORK_SOURCE);
        assertEquals(EnqueueOutcome.QUEUED, store().enqueueWork(WORK_SOURCE, second, request("doc-a", "v2"), now()));
        DocumentState state = store().lookup(WORK_SOURCE, "doc-a").orElseThrow();
        assertEquals("hash-1", state.contentHash(), "the old hash stays until the new vectors are stored");
        assertFalse(state.tombstoned(), "its old vectors stay live meanwhile");
        assertEquals("etag", state.etag());
        assertEquals(second, state.lastRunId(), "but it counts as seen by the listing");
    }

    @Test
    @DisplayName("queueing equal work again keeps its deferral and its attempts")
    default void enqueueingEqualWorkIsANoOp() {
        String run = openRun(WORK_SOURCE);
        Instant start = now();
        store().enqueueWork(WORK_SOURCE, run, request("doc-a", "v1"), start);
        WorkClaim claim = claimAll(WORK_SOURCE, run, start).get(0);
        assertEquals(FailOutcome.RETRY, store().failWork(WORK_SOURCE, "doc-a", run, claim.workVersion(), "boom",
                start.plus(Duration.ofHours(1)), 5));

        assertEquals(EnqueueOutcome.ALREADY_QUEUED,
                store().enqueueWork(WORK_SOURCE, run, request("doc-a", "v1"), start.plusSeconds(1)));

        assertTrue(claimAll(WORK_SOURCE, run, start.plusSeconds(2)).isEmpty(),
                "re-listing must not reset the backoff, or a throttle's deferral is undone by every cron");
        WorkClaim later = claimAll(WORK_SOURCE, run, start.plus(Duration.ofHours(2))).get(0);
        assertEquals(1, later.attempts(), "nor the attempt count");
        assertEquals(claim.workVersion(), later.workVersion());
    }

    @Test
    @DisplayName("a new version re-arms the row and bumps its work version")
    default void aNewVersionRearms() {
        String run = openRun(WORK_SOURCE);
        Instant start = now();
        store().enqueueWork(WORK_SOURCE, run, request("doc-a", "v1"), start);
        WorkClaim first = claimAll(WORK_SOURCE, run, start).get(0);
        store().failWork(WORK_SOURCE, "doc-a", run, first.workVersion(), "boom", start.plus(Duration.ofHours(1)), 5);

        assertEquals(EnqueueOutcome.QUEUED, store().enqueueWork(WORK_SOURCE, run, request("doc-a", "v2"), start));
        WorkClaim second = claimAll(WORK_SOURCE, run, start).get(0);
        assertEquals("v2", second.versionToken());
        assertEquals(0, second.attempts(), "a new version starts with no attempts");
        assertTrue(second.workVersion() > first.workVersion());
    }

    @Test
    @DisplayName("a completion for a superseded version leaves the newer work pending")
    default void completionIsConditionalOnTheClaimedVersion() {
        String run = openRun(WORK_SOURCE);
        Instant start = now();
        store().enqueueWork(WORK_SOURCE, run, request("doc-a", "v1"), start);
        WorkClaim held = claimAll(WORK_SOURCE, run, start).get(0);

        // Discovery queues version 2 while a worker still holds version 1.
        store().enqueueWork(WORK_SOURCE, run, request("doc-a", "v2"), start);
        assertFalse(store().completeWork(WORK_SOURCE, "doc-a", run, held.workVersion()),
                "the old version's completion must match nothing");
        List<WorkClaim> again = claimAll(WORK_SOURCE, run, start);
        assertEquals(1, again.size(), "the newer work is not lost");
        assertEquals("v2", again.get(0).versionToken());
    }

    @Test
    @DisplayName("a completion from a claimer that does not hold the row matches nothing")
    default void completionIsConditionalOnTheClaimer() {
        String run = openRun(WORK_SOURCE);
        Instant start = now();
        store().enqueueWork(WORK_SOURCE, run, request("doc-a", "v1"), start);
        WorkClaim held = claimAll(WORK_SOURCE, run, start).get(0);
        assertFalse(store().completeWork(WORK_SOURCE, "doc-a", "someone-else", held.workVersion()));
        assertEquals(1, store().workCounts(WORK_SOURCE, start).inFlight());
        assertTrue(store().completeWork(WORK_SOURCE, "doc-a", run, held.workVersion()));
        assertEquals(1, store().workCounts(WORK_SOURCE, start).done());
    }

    @Test
    @DisplayName("concurrent claimers never share a row")
    default void concurrentClaimersNeverShareARow() throws Exception {
        String run = openRun(WORK_SOURCE);
        Instant start = now();
        int documents = 200;
        for (int i = 0; i < documents; i++) {
            store().enqueueWork(WORK_SOURCE, run, request("doc-" + i, "v1"), start);
        }
        int claimers = 8;
        ExecutorService pool = Executors.newFixedThreadPool(claimers);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<List<String>>> futures = new ArrayList<>();
        for (int c = 0; c < claimers; c++) {
            futures.add(pool.submit(() -> {
                go.await();
                List<String> mine = new ArrayList<>();
                List<WorkClaim> batch;
                while (!(batch = store().claimWork(WORK_SOURCE, run, 7, start, start.plus(Duration.ofMinutes(30))))
                        .isEmpty()) {
                    batch.forEach(claim -> mine.add(claim.documentId()));
                }
                return mine;
            }));
        }
        go.countDown();
        List<String> all = Collections.synchronizedList(new ArrayList<>());
        for (Future<List<String>> future : futures) {
            all.addAll(future.get(60, TimeUnit.SECONDS));
        }
        pool.shutdownNow();
        Set<String> distinct = new HashSet<>(all);
        assertEquals(all.size(), distinct.size(), "a row was handed to two claimers");
        assertEquals(documents, distinct.size(), "every row was claimed exactly once");
    }

    @Test
    @DisplayName("a claim whose lease has passed can be claimed again, so a crash loses no document")
    default void anExpiredClaimIsReclaimable() {
        String run = openRun(WORK_SOURCE);
        Instant start = now();
        store().enqueueWork(WORK_SOURCE, run, request("doc-a", "v1"), start);
        Instant lease = start.plus(Duration.ofMinutes(10));
        assertEquals(1, store().claimWork(WORK_SOURCE, run, 10, start, lease).size());

        assertTrue(store().claimWork(WORK_SOURCE, run, 10, start.plusSeconds(60), lease).isEmpty(),
                "a live claim is not handed out again");
        List<WorkClaim> reclaimed = store().claimWork(WORK_SOURCE, run, 10, lease.plusSeconds(1),
                lease.plus(Duration.ofMinutes(10)));
        assertEquals(1, reclaimed.size(), "the crashed worker's row comes back once its lease passes");
    }

    @Test
    @DisplayName("reaping a dead run returns its claims at once")
    default void reapingReleasesTheDeadRunsClaims() {
        String dead = store().startRun(WORK_SOURCE, Instant.now().minusSeconds(1)).orElseThrow();
        Instant start = now();
        store().enqueueWork(WORK_SOURCE, dead, request("doc-a", "v1"), start);
        assertEquals(1, store().claimWork(WORK_SOURCE, dead, 10, start, start.plus(Duration.ofHours(1))).size());

        assertEquals(1, store().reapStaleRuns(WORK_SOURCE, Instant.now()));
        String next = openRun(WORK_SOURCE);
        assertEquals(1, claimAll(WORK_SOURCE, next, now()).size(),
                "the next run takes over the dead run's document without waiting out its lease");
    }

    @Test
    @DisplayName("a run lost while it processed a document costs that document an attempt, and only that one")
    default void aLostRunCountsAgainstTheDocumentItWasWorkingOn() {
        String dead = store().startRun(WORK_SOURCE, Instant.now().minusSeconds(1)).orElseThrow();
        Instant start = now();
        store().enqueueWork(WORK_SOURCE, dead, List.of(request("doc-a", "v1"), request("doc-b", "v1")), start);
        long version = version(claimAll(WORK_SOURCE, dead, start), "doc-a");
        assertTrue(store().startWork(WORK_SOURCE, "doc-a", dead, version));
        assertFalse(store().startWork(WORK_SOURCE, "doc-a", "someone-else", version), "only the claimer starts it");

        for (int lost = 1; lost <= 2; lost++) {
            assertEquals(1, store().reapStaleRuns(WORK_SOURCE, Instant.now()));
            String next = store().startRun(WORK_SOURCE, Instant.now().minusSeconds(1)).orElseThrow();
            List<WorkClaim> claims = claimAll(WORK_SOURCE, next, now());
            WorkClaim working = claims.stream().filter(claim -> claim.documentId().equals("doc-a")).findFirst().orElseThrow();
            WorkClaim waiting = claims.stream().filter(claim -> claim.documentId().equals("doc-b")).findFirst().orElseThrow();
            assertEquals(lost, working.attempts());
            assertTrue(working.interrupted());
            assertEquals(0, waiting.attempts(), "claimed by the dead run, but not what it was working on");
            assertFalse(waiting.interrupted());
            assertTrue(store().startWork(WORK_SOURCE, "doc-a", next, working.workVersion()));
        }
    }

    @Test
    @DisplayName("a started document that is deferred, released, failed or completed is not counted as lost")
    default void aSettledStartIsNotCounted() {
        String run = openRun(WORK_SOURCE);
        Instant start = now();
        store().enqueueWork(WORK_SOURCE, run, request("doc-a", "v1"), start);
        WorkClaim claim = claimAll(WORK_SOURCE, run, start).get(0);

        store().startWork(WORK_SOURCE, "doc-a", run, claim.workVersion());
        store().deferWork(WORK_SOURCE, "doc-a", run, claim.workVersion(), start);
        claim = claimAll(WORK_SOURCE, run, start).get(0);
        assertEquals(0, claim.attempts());
        assertFalse(claim.interrupted());

        store().startWork(WORK_SOURCE, "doc-a", run, claim.workVersion());
        store().releaseClaims(WORK_SOURCE, run);
        claim = claimAll(WORK_SOURCE, run, start).get(0);
        assertEquals(0, claim.attempts());
        assertFalse(claim.interrupted());

        store().startWork(WORK_SOURCE, "doc-a", run, claim.workVersion());
        store().failWork(WORK_SOURCE, "doc-a", run, claim.workVersion(), "boom", start, 5);
        claim = claimAll(WORK_SOURCE, run, start).get(0);
        assertEquals(1, claim.attempts(), "the failure itself, once");
        assertFalse(claim.interrupted());

        store().startWork(WORK_SOURCE, "doc-a", run, claim.workVersion());
        store().completeWork(WORK_SOURCE, "doc-a", run, claim.workVersion());
        store().enqueueWork(WORK_SOURCE, run, request("doc-a", "v2"), start);
        claim = claimAll(WORK_SOURCE, run, start).get(0);
        assertEquals(0, claim.attempts());
        assertFalse(claim.interrupted());
    }

    @Test
    @DisplayName("a run that no longer owns the source claims nothing")
    default void claimsAreFenced() {
        String run = openRun(WORK_SOURCE);
        Instant start = now();
        store().enqueueWork(WORK_SOURCE, run, request("doc-a", "v1"), start);
        assertTrue(store().claimWork(WORK_SOURCE, "not-the-owner", 10, start, start.plusSeconds(600)).isEmpty());
        assertEquals(EnqueueOutcome.FENCED,
                store().enqueueWork(WORK_SOURCE, "not-the-owner", request("doc-a", "v2"), start));
    }

    @Test
    @DisplayName("notBefore is honoured, and the earliest due row is claimed first")
    default void notBeforeIsHonoured() {
        String run = openRun(WORK_SOURCE);
        Instant start = now();
        store().enqueueWork(WORK_SOURCE, run, request("doc-late", "v1"), start);
        store().enqueueWork(WORK_SOURCE, run, request("doc-early", "v1"), start);
        List<WorkClaim> both = claimAll(WORK_SOURCE, run, start);
        assertEquals(2, both.size());
        WorkClaim late = both.stream().filter(c -> c.documentId().equals("doc-late")).findFirst().orElseThrow();
        WorkClaim early = both.stream().filter(c -> c.documentId().equals("doc-early")).findFirst().orElseThrow();
        assertTrue(store().deferWork(WORK_SOURCE, "doc-late", run, late.workVersion(), start.plus(Duration.ofMinutes(20))));
        assertTrue(store().deferWork(WORK_SOURCE, "doc-early", run, early.workVersion(), start.plus(Duration.ofMinutes(5))));

        assertTrue(claimAll(WORK_SOURCE, run, start.plus(Duration.ofMinutes(1))).isEmpty(), "neither is due yet");
        WorkCounts counts = store().workCounts(WORK_SOURCE, start.plus(Duration.ofMinutes(1)));
        assertEquals(2, counts.waiting());
        assertEquals(start.plus(Duration.ofMinutes(5)), counts.nextAttemptAt());

        List<WorkClaim> due = store().claimWork(WORK_SOURCE, run, 1, start.plus(Duration.ofMinutes(30)),
                start.plus(Duration.ofHours(1)));
        assertEquals("doc-early", due.get(0).documentId(), "the oldest due row goes first");
    }

    @Test
    @DisplayName("a queued deletion is claimed before upserts that have been due for longer")
    default void deletionsAreClaimedFirst() {
        String run = openRun(WORK_SOURCE);
        Instant start = now();
        store().enqueueWork(WORK_SOURCE, run, request("doc-a", "v1"), start);
        store().enqueueWork(WORK_SOURCE, run, request("doc-b", "v1"), start);
        store().enqueueWork(WORK_SOURCE, run, request("doc-z", IngestionWorkQueue.DELETE_TOKEN),
                start.plus(Duration.ofMinutes(1)));
        Instant at = start.plus(Duration.ofMinutes(2));

        List<WorkClaim> first = store().claimWork(WORK_SOURCE, run, 1, at, at.plus(Duration.ofMinutes(30)));

        assertEquals("doc-z", first.get(0).documentId(), "the deletion, though it was queued last");
        List<WorkClaim> rest = claimAll(WORK_SOURCE, run, at);
        assertEquals(List.of("doc-a", "doc-b"), rest.stream().map(WorkClaim::documentId).toList());
    }

    @Test
    @DisplayName("deferring keeps the attempts; failing counts one and poisons at the cap")
    default void deferIsNotFailAndTheCapPoisons() {
        String run = openRun(WORK_SOURCE);
        Instant at = now();
        store().enqueueWork(WORK_SOURCE, run, request("doc-a", "v1"), at);
        WorkClaim claim = claimAll(WORK_SOURCE, run, at).get(0);
        store().deferWork(WORK_SOURCE, "doc-a", run, claim.workVersion(), at);
        claim = claimAll(WORK_SOURCE, run, at).get(0);
        assertEquals(0, claim.attempts(), "a deferral is not an attempt");

        for (int attempt = 1; attempt < 3; attempt++) {
            assertEquals(FailOutcome.RETRY, store().failWork(WORK_SOURCE, "doc-a", run, claim.workVersion(), "boom",
                    at, 3));
            claim = claimAll(WORK_SOURCE, run, at).get(0);
            assertEquals(attempt, claim.attempts());
        }
        assertEquals(FailOutcome.POISONED, store().failWork(WORK_SOURCE, "doc-a", run, claim.workVersion(),
                "boom again", at, 3));
        assertTrue(claimAll(WORK_SOURCE, run, at.plus(Duration.ofDays(1))).isEmpty(), "a poisoned row is never claimed");
        assertEquals(1, store().workCounts(WORK_SOURCE, at).failed());
        assertEquals(EnqueueOutcome.ALREADY_QUEUED, store().enqueueWork(WORK_SOURCE, run, request("doc-a", "v1"), at),
                "re-listing the same version does not re-arm it");

        assertEquals(1, store().retryFailedWork(WORK_SOURCE, at));
        WorkClaim rearmed = claimAll(WORK_SOURCE, run, at).get(0);
        assertEquals(0, rearmed.attempts(), "retry-failed starts it over");
    }

    @Test
    @DisplayName("a poisoned deletion is re-armed for the run that owns it, and nothing else is")
    default void aPoisonedDeletionIsRearmed() {
        String run = openRun(WORK_SOURCE);
        Instant at = now();
        store().enqueueWork(WORK_SOURCE, run, request("doc-a", IngestionWorkQueue.DELETE_TOKEN), at);
        store().enqueueWork(WORK_SOURCE, run, request("doc-b", "v1"), at);
        for (WorkClaim claim : claimAll(WORK_SOURCE, run, at)) {
            store().failWork(WORK_SOURCE, claim.documentId(), run, claim.workVersion(), "boom", at, 1);
        }
        assertEquals(2, store().workCounts(WORK_SOURCE, at).failed());

        assertEquals(0, store().rearmFailedDeletions(WORK_SOURCE, run + "-other", at), "fenced");
        assertEquals(1, store().rearmFailedDeletions(WORK_SOURCE, run, at));

        List<WorkClaim> claims = claimAll(WORK_SOURCE, run, at);
        assertEquals(List.of("doc-a"), claims.stream().map(WorkClaim::documentId).toList());
        assertEquals(1, claims.getFirst().attempts(), "its attempts stand, so it goes on to be tried once a day");
        assertEquals(1, store().workCounts(WORK_SOURCE, at).failed(), "the upsert stays poisoned");
    }

    @Test
    @DisplayName("releasing a run's claims returns them unchanged; counts are by state")
    default void releaseAndCounts() {
        String run = openRun(WORK_SOURCE);
        Instant at = now();
        for (String id : List.of("a", "b", "c", "d")) {
            store().enqueueWork(WORK_SOURCE, run, request(id, "v1"), at);
        }
        List<WorkClaim> claims = claimAll(WORK_SOURCE, run, at);
        store().completeWork(WORK_SOURCE, "a", run, version(claims, "a"));
        store().deferWork(WORK_SOURCE, "b", run, version(claims, "b"), at.plus(Duration.ofHours(1)));
        store().failWork(WORK_SOURCE, "c", run, version(claims, "c"), "boom", at.plus(Duration.ofHours(1)), 1);

        WorkCounts counts = store().workCounts(WORK_SOURCE, at);
        assertEquals(1, counts.done());
        assertEquals(1, counts.waiting());
        assertEquals(1, counts.failed());
        assertEquals(1, counts.inFlight());
        assertEquals(0, counts.queued());

        assertEquals(1, store().releaseClaims(WORK_SOURCE, run));
        counts = store().workCounts(WORK_SOURCE, at);
        assertEquals(1, counts.queued(), "the released row is due again");
        assertEquals(0, counts.inFlight());
        assertEquals(WorkCounts.NONE, store().workCounts(WORK_OTHER_SOURCE, at), "counts are per source");
    }

    @Test
    @DisplayName("a complete listing withdraws the work of documents it did not see, and only those")
    default void cancelUnlistedWorkWithdrawsOnlyUnseenDocuments() {
        String first = openRun(WORK_SOURCE);
        Instant at = now();
        store().enqueueWork(WORK_SOURCE, first, request("kept", "v1"), at);
        store().enqueueWork(WORK_SOURCE, first, request("gone", "v1"), at);
        closeRun(first, WORK_SOURCE);

        String second = openRun(WORK_SOURCE);
        store().enqueueWork(WORK_SOURCE, second, request("kept", "v1"), at);
        assertEquals(1, store().cancelUnlistedWork(WORK_SOURCE, second));

        List<WorkClaim> left = claimAll(WORK_SOURCE, second, at);
        assertEquals(List.of("kept"), left.stream().map(WorkClaim::documentId).toList());
    }

    @Test
    @DisplayName("an unlisted document's claim left by a closed run is withdrawn too; the run's own claim stays")
    default void cancelUnlistedWorkWithdrawsInheritedClaims() {
        String first = openRun(WORK_SOURCE);
        Instant at = now();
        store().enqueueWork(WORK_SOURCE, first, request("held", "v1"), at);
        closeRun(first, WORK_SOURCE);
        // Claimed by a run that is closed and released nothing, as a reaped one.
        assertEquals(1, claimAll(WORK_SOURCE, first, at).size());

        String second = openRun(WORK_SOURCE);
        assertEquals(1, store().cancelUnlistedWork(WORK_SOURCE, second));
        assertEquals(List.of(), claimAll(WORK_SOURCE, second, at));

        store().enqueueWork(WORK_SOURCE, second, request("own", "v1"), at);
        assertEquals(1, claimAll(WORK_SOURCE, second, at).size());
        assertEquals(0, store().cancelUnlistedWork(WORK_SOURCE, second));
        closeRun(second, WORK_SOURCE);
    }

    @Test
    @DisplayName("a deletion withdraws the pending work of that one document, fenced on the run")
    default void cancelWorkWithdrawsOneDocument() {
        String first = openRun(WORK_SOURCE);
        Instant at = now();
        store().enqueueWork(WORK_SOURCE, first, request("deleted", "v1"), at);
        store().enqueueWork(WORK_SOURCE, first, request("kept", "v1"), at);
        closeRun(first, WORK_SOURCE);

        String second = openRun(WORK_SOURCE);
        assertFalse(store().cancelWork(WORK_SOURCE, "deleted", first), "a run that no longer owns the source");
        assertTrue(store().cancelWork(WORK_SOURCE, "deleted", second));
        assertFalse(store().cancelWork(WORK_SOURCE, "deleted", second), "nothing left to withdraw");
        assertFalse(store().cancelWork(WORK_SOURCE, "never-queued", second));

        List<WorkClaim> left = claimAll(WORK_SOURCE, second, at);
        assertEquals(List.of("kept"), left.stream().map(WorkClaim::documentId).toList());
    }

    @Test
    @DisplayName("withdrawing a deleted document's work leaves a claim the run itself holds")
    default void cancelWorkLeavesTheRunsOwnClaim() {
        String run = openRun(WORK_SOURCE);
        Instant at = now();
        store().enqueueWork(WORK_SOURCE, run, request("claimed", "v1"), at);
        assertEquals(1, claimAll(WORK_SOURCE, run, at).size());

        assertFalse(store().cancelWork(WORK_SOURCE, "claimed", run), "the drain holding it settles it itself");
        assertEquals(1, store().workCounts(WORK_SOURCE, at).inFlight());
        closeRun(run, WORK_SOURCE);
    }

    @Test
    @DisplayName("withdrawing a deleted document's work also takes a claim a closed run left behind")
    default void cancelWorkWithdrawsAClaimAClosedRunLeft() {
        String first = openRun(WORK_SOURCE);
        Instant at = now();
        store().enqueueWork(WORK_SOURCE, first, request("stranded", "v1"), at);
        assertEquals(1, claimAll(WORK_SOURCE, first, at).size());
        closeRun(first, WORK_SOURCE);

        String second = openRun(WORK_SOURCE);
        // A release that did not land: the row still names the first run as claimer.
        forceClaimedBy(WORK_SOURCE, "stranded", first);

        assertTrue(store().cancelWork(WORK_SOURCE, "stranded", second));
        assertEquals(0, store().workCounts(WORK_SOURCE, at).outstanding());
        closeRun(second, WORK_SOURCE);
    }

    @Test
    @DisplayName("work survives a new run taking over the source, and goes with a purge")
    default void workSurvivesRunsAndGoesWithAPurge() {
        String first = openRun(WORK_SOURCE);
        Instant at = now();
        store().enqueueWork(WORK_SOURCE, first, request("doc-a", "v1"), at);
        closeRun(first, WORK_SOURCE);

        String second = openRun(WORK_SOURCE);
        WorkClaim claim = claimAll(WORK_SOURCE, second, at).get(0);
        assertEquals("v1", claim.versionToken());
        assertEquals(request("doc-a", "v1").payload(), claim.payload(), "the payload round-trips unchanged");
        store().recordIngested(WORK_SOURCE, "doc-a", "v1", null, null, second, null);
        assertTrue(store().completeWork(WORK_SOURCE, "doc-a", second, claim.workVersion()));
        DocumentState state = store().lookup(WORK_SOURCE, "doc-a").orElseThrow();
        assertFalse(state.tombstoned(), "recording it lifts the no-vectors mark");
        assertEquals("v1", state.contentHash());

        store().enqueueWork(WORK_SOURCE, second, request("doc-b", "v1"), at);
        closeRun(second, WORK_SOURCE);
        store().purgeSource(WORK_SOURCE);
        assertEquals(WorkCounts.NONE, store().workCounts(WORK_SOURCE, at));
    }

    /**
     * Sets a claimed row's claimer directly, as a release that did not land leaves
     * it.
     */
    void forceClaimedBy(String sourceId, String documentId, String claimer);

    @Test
    @DisplayName("two null version tokens are equal work: re-listing keeps the deferral")
    default void nullTokensAreEqualWork() {
        String run = openRun(WORK_SOURCE);
        Instant start = now();
        store().enqueueWork(WORK_SOURCE, run, request("doc-a", null), start);
        WorkClaim claim = claimAll(WORK_SOURCE, run, start).get(0);
        store().deferWork(WORK_SOURCE, "doc-a", run, claim.workVersion(), start.plus(Duration.ofHours(1)));

        assertEquals(EnqueueOutcome.ALREADY_QUEUED, store().enqueueWork(WORK_SOURCE, run, request("doc-a", null), start));
        assertTrue(claimAll(WORK_SOURCE, run, start).isEmpty(), "still deferred");
    }

    /** A row for {@code doc} with work pending, ingested earlier when asked. */
    private String runWithRow(String documentId, boolean ingested) {
        String run = openRun(WORK_SOURCE);
        store().enqueueWork(WORK_SOURCE, run, request(documentId, "v1"), now());
        if (ingested) {
            WorkClaim claim = claimAll(WORK_SOURCE, run, now()).get(0);
            store().recordIngested(WORK_SOURCE, documentId, "hash", null, null, run, null);
            store().completeWork(WORK_SOURCE, documentId, run, claim.workVersion());
        }
        return run;
    }

    private String queuedToken(String run) {
        List<WorkClaim> claims = claimAll(WORK_SOURCE, run, now().plusSeconds(1));
        assertEquals(1, claims.size());
        return claims.get(0).versionToken();
    }

    @Test
    @DisplayName("a deletion then the live document again, in one page: the live document stays queued")
    default void theLastRequestWinsOnAPendingRow() {
        String run = runWithRow("doc-a", false);

        List<EnqueueOutcome> outcomes = store().enqueueWork(WORK_SOURCE, run,
                List.of(request("doc-a", IngestionWorkQueue.DELETE_TOKEN), request("doc-a", "v1")), now());

        assertEquals(List.of(EnqueueOutcome.ALREADY_QUEUED, EnqueueOutcome.ALREADY_QUEUED), outcomes);
        assertEquals("v1", queuedToken(run));
    }

    @Test
    @DisplayName("a deletion then the live document again leaves no deletion on an ingested row")
    default void theLastRequestWinsOnAnIngestedRow() {
        String run = runWithRow("doc-a", true);

        List<EnqueueOutcome> outcomes = store().enqueueWork(WORK_SOURCE, run,
                List.of(request("doc-a", IngestionWorkQueue.DELETE_TOKEN), request("doc-a", "v1")), now());

        assertEquals(List.of(EnqueueOutcome.ALREADY_QUEUED, EnqueueOutcome.QUEUED), outcomes,
                "only the last request is judged");
        assertEquals("v1", queuedToken(run));
    }

    @Test
    @DisplayName("a real deletion replaces a queued media withdrawal, though both carry the deletion token")
    default void aDeletionReplacesAQueuedWithdrawal() {
        String run = runWithRow("doc-a", true);
        WorkRequest withdrawal = new WorkRequest("doc-a", IngestionWorkQueue.DELETE_TOKEN, "withdrawal");
        WorkRequest deletion = new WorkRequest("doc-a", IngestionWorkQueue.DELETE_TOKEN, "deletion");
        store().enqueueWork(WORK_SOURCE, run, withdrawal, now());

        assertEquals(EnqueueOutcome.ALREADY_QUEUED, store().enqueueWork(WORK_SOURCE, run, withdrawal, now()));
        assertEquals(EnqueueOutcome.QUEUED, store().enqueueWork(WORK_SOURCE, run, deletion, now()));

        assertEquals("deletion", claimAll(WORK_SOURCE, run, now().plusSeconds(1)).get(0).payload());
    }

    @Test
    @DisplayName("the live document then its deletion, in one page: the deletion is queued")
    default void aLaterDeletionWins() {
        String run = runWithRow("doc-a", true);

        List<EnqueueOutcome> outcomes = store().enqueueWork(WORK_SOURCE, run,
                List.of(request("doc-a", "v2"), request("doc-a", IngestionWorkQueue.DELETE_TOKEN)), now());

        assertEquals(List.of(EnqueueOutcome.ALREADY_QUEUED, EnqueueOutcome.QUEUED), outcomes,
                "only the last request is judged");
        assertEquals(IngestionWorkQueue.DELETE_TOKEN, queuedToken(run));
    }

    @Test
    @DisplayName("a new document named twice in one page is queued once and never reads as another run's")
    default void aNewDocumentTwiceIsNotFenced() {
        String run = openRun(WORK_SOURCE);

        List<EnqueueOutcome> outcomes = store().enqueueWork(WORK_SOURCE, run, List.of(
                request("doc-new", IngestionWorkQueue.DELETE_TOKEN), request("doc-new", "v1")), now());

        assertEquals(List.of(EnqueueOutcome.ALREADY_QUEUED, EnqueueOutcome.QUEUED), outcomes);
        assertEquals("v1", queuedToken(run));
    }

    @Test
    @DisplayName("a queued deletion is withdrawn by the run that owns the row, and only a deletion")
    default void aQueuedDeletionCanBeWithdrawn() {
        String run = runWithRow("doc-a", true);
        store().enqueueWork(WORK_SOURCE, run, List.of(request("doc-a", "v2"), request("doc-b", "v1")), now());

        assertFalse(store().cancelQueuedDeletion(WORK_SOURCE, "doc-a", run), "other work stays");

        store().enqueueWork(WORK_SOURCE, run, request("doc-a", IngestionWorkQueue.DELETE_TOKEN), now());
        assertFalse(store().cancelQueuedDeletion(WORK_SOURCE, "doc-a", "another-run"), "fenced");
        assertTrue(store().cancelQueuedDeletion(WORK_SOURCE, "doc-a", run));

        List<WorkClaim> claims = claimAll(WORK_SOURCE, run, now().plusSeconds(1));
        assertEquals(List.of("doc-b"), claims.stream().map(WorkClaim::documentId).toList());
    }

    @Test
    @DisplayName("a claimed, a poisoned and an earlier run's deletion can all be withdrawn")
    default void aDeletionInAnyHeldStateCanBeWithdrawn() {
        String run = runWithRow("doc-a", true);
        WorkRequest delete = request("doc-a", IngestionWorkQueue.DELETE_TOKEN);

        store().enqueueWork(WORK_SOURCE, run, delete, now());
        claimAll(WORK_SOURCE, run, now().plusSeconds(1));
        assertTrue(store().cancelQueuedDeletion(WORK_SOURCE, "doc-a", run), "claimed");

        store().enqueueWork(WORK_SOURCE, run, delete, now());
        WorkClaim claim = claimAll(WORK_SOURCE, run, now().plusSeconds(1)).get(0);
        assertEquals(FailOutcome.POISONED,
                store().failWork(WORK_SOURCE, "doc-a", run, claim.workVersion(), "boom", now(), 1));
        assertTrue(store().cancelQueuedDeletion(WORK_SOURCE, "doc-a", run), "poisoned");

        store().enqueueWork(WORK_SOURCE, run, delete, now());
        closeRun(run, WORK_SOURCE);
        String next = openRun(WORK_SOURCE);
        assertTrue(store().cancelQueuedDeletion(WORK_SOURCE, "doc-a", next), "queued by an earlier run");

        assertTrue(claimAll(WORK_SOURCE, next, now().plusSeconds(1)).isEmpty());
        assertEquals(0, store().workCounts(WORK_SOURCE, now()).outstanding());
    }

    @Test
    @DisplayName("a deletion withdrawn and queued again by the same run is claimable again")
    default void aWithdrawnDeletionCanBeQueuedAgain() {
        String run = runWithRow("doc-a", true);
        WorkRequest delete = request("doc-a", IngestionWorkQueue.DELETE_TOKEN);
        store().enqueueWork(WORK_SOURCE, run, delete, now());
        assertTrue(store().cancelQueuedDeletion(WORK_SOURCE, "doc-a", run));

        assertEquals(EnqueueOutcome.QUEUED, store().enqueueWork(WORK_SOURCE, run, delete, now()));

        assertEquals(List.of("doc-a"),
                claimAll(WORK_SOURCE, run, now().plusSeconds(1)).stream().map(WorkClaim::documentId).toList());
    }

    @Test
    @DisplayName("an oversized payload is refused even when a later request would replace it")
    default void everyPayloadIsValidated() {
        String run = openRun(WORK_SOURCE);
        WorkRequest huge = new WorkRequest("doc-a", "v1", "x".repeat(IngestionWorkQueue.MAX_PAYLOAD_LENGTH + 1), null);

        assertThrows(IllegalArgumentException.class,
                () -> store().enqueueWork(WORK_SOURCE, run, List.of(huge, request("doc-a", "v2")), now()));
    }

    @Test
    @DisplayName("a page is queued in one call, with an outcome per document")
    default void aPageIsQueuedInOneCall() {
        String run = openRun(WORK_SOURCE);
        Instant start = now();
        store().enqueueWork(WORK_SOURCE, run, request("old", "v1"), start);
        List<WorkRequest> page = new ArrayList<>();
        page.add(request("old", "v1"));
        for (int i = 0; i < 250; i++) {
            page.add(request("new-" + i, "v1"));
        }
        List<EnqueueOutcome> outcomes = store().enqueueWork(WORK_SOURCE, run, page, start);
        assertEquals(251, outcomes.size());
        assertEquals(EnqueueOutcome.ALREADY_QUEUED, outcomes.get(0));
        assertTrue(outcomes.subList(1, 251).stream().allMatch(outcome -> outcome == EnqueueOutcome.QUEUED));
        assertEquals(251, store().workCounts(WORK_SOURCE, start).queued());
        assertEquals(List.of(EnqueueOutcome.FENCED),
                store().enqueueWork(WORK_SOURCE, "not-the-owner", List.of(request("old", "v2")), start));
    }

    @Test
    @DisplayName("a document never ingested and done at the same version is not queued again")
    default void doneNeverIngestedIsNotQueuedAgain() {
        String run = openRun(WORK_SOURCE);
        Instant start = now();
        store().enqueueWork(WORK_SOURCE, run, request("no-text", "v1"), start);
        WorkClaim claim = claimAll(WORK_SOURCE, run, start).get(0);
        store().completeWork(WORK_SOURCE, "no-text", run, claim.workVersion());

        assertEquals(EnqueueOutcome.ALREADY_QUEUED,
                store().enqueueWork(WORK_SOURCE, run, request("no-text", "v1"), start),
                "a file with no text is not downloaded again every listing");
        assertEquals(EnqueueOutcome.QUEUED, store().enqueueWork(WORK_SOURCE, run, request("no-text", "v2"), start));

        // Once ingested, a document listed as changed is always queued again.
        store().enqueueWork(WORK_SOURCE, run, request("ingested", "v1"), start);
        WorkClaim second = claimAll(WORK_SOURCE, run, start).stream()
                .filter(c -> c.documentId().equals("ingested")).findFirst().orElseThrow();
        store().recordIngested(WORK_SOURCE, "ingested", "v1", null, null, run, null);
        store().completeWork(WORK_SOURCE, "ingested", run, second.workVersion());
        assertEquals(EnqueueOutcome.QUEUED, store().enqueueWork(WORK_SOURCE, run, request("ingested", "v1"), start));
    }

    @Test
    @DisplayName("a claim another run left behind is taken over at once, and a finished run holds none")
    default void strandedClaimsAreTakenOver() {
        String first = openRun(WORK_SOURCE);
        Instant start = now();
        store().enqueueWork(WORK_SOURCE, first, request("doc-a", "v1"), start);
        store().enqueueWork(WORK_SOURCE, first, request("doc-b", "v1"), start);
        assertEquals(2, store().claimWork(WORK_SOURCE, first, 10, start, start.plus(Duration.ofHours(1))).size());

        closeRun(first, WORK_SOURCE);
        assertEquals(0, store().workCounts(WORK_SOURCE, start).inFlight(), "finishing a run releases its claims");

        // A release that did not land: the rows still name the first run as claimer
        // while a second run owns the source.
        String second = openRun(WORK_SOURCE);
        claimAll(WORK_SOURCE, second, start);
        forceClaimedBy(WORK_SOURCE, "doc-a", first);
        forceClaimedBy(WORK_SOURCE, "doc-b", first);
        // The owner claims them at once, long before the lease ends.
        assertEquals(2, store().claimWork(WORK_SOURCE, second, 10, start, start.plus(Duration.ofHours(1))).size(),
                "the claims of a run that has ended are not stranded until their lease");
    }

    @Test
    @DisplayName("a budget stop defers what is due to the window's end; deletions, later rows and attempts are kept")
    default void budgetDeferralMovesOnlyDueWork() {
        String run = openRun(WORK_SOURCE);
        Instant start = now();
        Instant windowEnd = start.plus(Duration.ofHours(6));
        Instant later = start.plus(Duration.ofHours(9));
        store().enqueueWork(WORK_SOURCE, run, request("doc-due", "v1"), start);
        store().enqueueWork(WORK_SOURCE, run, request("doc-failed", "v1"), start);
        store().enqueueWork(WORK_SOURCE, run, request("doc-later", "v1"), start);
        store().enqueueWork(WORK_SOURCE, run, new WorkRequest("doc-gone", IngestionWorkQueue.DELETE_TOKEN,
                "{\"p\":\"implicit\",\"a\":\"delete\"}"), start);
        store().enqueueWork(WORK_OTHER_SOURCE, openRun(WORK_OTHER_SOURCE), request("doc-other", "v1"), start);
        List<WorkClaim> claims = claimAll(WORK_SOURCE, run, start);
        store().failWork(WORK_SOURCE, "doc-failed", run, version(claims, "doc-failed"), "boom", start, 5);
        store().deferWork(WORK_SOURCE, "doc-later", run, version(claims, "doc-later"), later);
        store().deferWork(WORK_SOURCE, "doc-due", run, version(claims, "doc-due"), start);
        store().deferWork(WORK_SOURCE, "doc-gone", run, version(claims, "doc-gone"), start);

        assertEquals(2, store().deferDueWork(WORK_SOURCE, run, windowEnd), "the due document and the failed one");

        assertEquals(List.of("doc-gone"),
                claimAll(WORK_SOURCE, run, windowEnd.minusSeconds(1)).stream().map(WorkClaim::documentId).toList(),
                "before the window ends only the deletion is due — it costs nothing");
        List<WorkClaim> atEnd = claimAll(WORK_SOURCE, run, windowEnd);
        Set<String> dueAtEnd = new HashSet<>();
        atEnd.forEach(claim -> dueAtEnd.add(claim.documentId()));
        assertTrue(dueAtEnd.containsAll(Set.of("doc-due", "doc-failed")), "both are due at the window's end");
        assertFalse(dueAtEnd.contains("doc-later"), "a row due after the window keeps its own time");
        assertEquals(1, atEnd.stream().filter(claim -> claim.documentId().equals("doc-failed")).findFirst()
                .orElseThrow().attempts(), "a deferral is not an attempt: the failure's count is kept");
        assertEquals(1, claimAll(WORK_OTHER_SOURCE, store().activeRun(WORK_OTHER_SOURCE).orElseThrow().runId(),
                start).size(), "another source's work is its own");
    }

    @Test
    @DisplayName("what was deferred to exactly a window's end can be made due again, and nothing else")
    default void deferredWorkCanBeResumed() {
        String run = openRun(WORK_SOURCE);
        Instant start = now();
        Instant windowEnd = start.plus(Duration.ofHours(6));
        Instant later = start.plus(Duration.ofHours(7));
        store().enqueueWork(WORK_SOURCE, run, request("doc-held", "v1"), start);
        store().deferDueWork(WORK_SOURCE, run, windowEnd);
        store().enqueueWork(WORK_SOURCE, run, request("doc-later", "v1"), later);

        assertEquals(0, store().resumeDeferredWork(WORK_SOURCE, "not-the-owner", windowEnd, start), "fenced");
        assertEquals(1, store().resumeDeferredWork(WORK_SOURCE, run, windowEnd, start));

        assertEquals(List.of("doc-held"),
                claimAll(WORK_SOURCE, run, start).stream().map(WorkClaim::documentId).toList());
    }

    @Test
    @DisplayName("a run that no longer owns the source defers nothing")
    default void aSupersededRunDefersNothing() {
        String old = openRun(WORK_SOURCE);
        Instant start = now();
        store().enqueueWork(WORK_SOURCE, old, request("doc-due", "v1"), start);
        store().finishRun(new IIngestionStateStore.IngestionRun(old, WORK_SOURCE,
                IIngestionStateStore.IngestionRun.Status.COMPLETED, null, start, 0, 0, 0, 0, 0, 0, 0.0, null, 0, null,
                IIngestionStateStore.IngestionRun.Trigger.MANUAL, 0, null));
        String next = openRun(WORK_SOURCE);

        assertEquals(0, store().deferDueWork(WORK_SOURCE, old, start.plus(Duration.ofHours(6))));

        assertEquals(1, claimAll(WORK_SOURCE, next, start).size(), "the work is still due");
    }

    @Test
    @DisplayName("a priced-out document is queued again only once a ceiling covers its cost")
    default void aPricedOutDocumentReturnsWhenACeilingCoversIt() {
        String run = openRun(WORK_SOURCE);
        store().enqueueWork(WORK_SOURCE, run, request("doc-big", "v1"), now());
        long claimed = version(claimAll(WORK_SOURCE, run, now()), "doc-big");
        assertTrue(store().completeWorkPricedOut(WORK_SOURCE, "doc-big", run, claimed, 5_000));
        assertEquals(EnqueueOutcome.ALREADY_QUEUED,
                store().enqueueWork(WORK_SOURCE, run, request("doc-big", "v1"), now()), "nothing changed");

        assertEquals(0, store().forgetPricedOut(WORK_SOURCE, run, 4_999), "still too costly");
        assertEquals(0, store().forgetPricedOut(WORK_SOURCE, "not-the-owner", Long.MAX_VALUE), "fenced");
        assertEquals(1, store().forgetPricedOut(WORK_SOURCE, run, 5_000), "exactly the ceiling fits");

        assertEquals(EnqueueOutcome.QUEUED, store().enqueueWork(WORK_SOURCE, run, request("doc-big", "v1"), now()));
    }

    @Test
    @DisplayName("a later run that queued nothing removes a document: cleared, tombstoned, its work withdrawn")
    default void aListingRemovalByALaterRun() {
        String first = openRun("src-removal");
        store().recordIngested("src-removal", "gone", "hash-1", null, null, first);
        store().enqueueWork("src-removal", first, request("gone", "v2"), now());
        closeRun(first, "src-removal");
        String second = openRun("src-removal");

        store().recordContentVersion("src-removal", "gone", second, null, null, null);
        store().markTombstoned("src-removal", second, List.of("gone"));
        assertTrue(store().cancelWork("src-removal", "gone", second));

        var state = store().lookup("src-removal", "gone").orElseThrow();
        assertNull(state.contentHash());
        assertTrue(state.tombstoned());
        assertEquals(0, store().workCounts("src-removal", now()).outstanding());
    }

    private static long version(List<WorkClaim> claims, String documentId) {
        return claims.stream().filter(claim -> claim.documentId().equals(documentId)).findFirst().orElseThrow()
                .workVersion();
    }
}
