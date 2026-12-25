/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.index.DocumentIndexEligibility.Reference;
import ai.labs.eddi.engine.documents.index.DocumentIndexJobs;
import ai.labs.eddi.engine.documents.job.DocumentJob.ActingAs;
import ai.labs.eddi.engine.documents.job.DocumentJob.Progress;
import ai.labs.eddi.engine.documents.job.DocumentJob.Stage;
import ai.labs.eddi.engine.documents.job.DocumentJob.State;
import ai.labs.eddi.engine.documents.job.DocumentJobStage.Postponed;
import ai.labs.eddi.engine.documents.job.DocumentJobStage.Postponed.Outage;
import ai.labs.eddi.engine.documents.job.IDocumentJobStore.JobPage;
import ai.labs.eddi.engine.gdpr.GdprComplianceService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The {@link IDocumentJobStore} contract, run against a real database by
 * {@code MongoDocumentJobStoreIT} and {@code PostgresDocumentJobStoreIT}, and
 * against the in-memory double by {@code InMemoryDocumentJobStoreTest}. Every
 * test uses owners, roots and users of its own, so the tests do not need an
 * empty store; tests that make jobs stale use heartbeat times in the year 2000,
 * which no other test uses.
 */
public interface DocumentJobStoreContract {

    IDocumentJobStore store();

    List<Stage> BOTH = List.of(Stage.OUTLINE, Stage.STRUCTURE);
    Instant LONG_AGO = Instant.parse("2000-01-01T00:00:00Z");

    static String fresh(String prefix) {
        return prefix + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
    }

    static DocumentJob queued(String owner, String root, String user) {
        return DocumentJob.queued(OwnerScope.CONVERSATION, owner, root, BOTH, "cfg-1", new ActingAs(user, List.of("team:a"), "tenant-1"), user,
                Instant.now());
    }

    default DocumentJob created(String owner, String root, String user) {
        return store().create(queued(owner, root, user));
    }

    // ------------------------------------------------------------ create / key

    @Test
    @DisplayName("create stores a queued job with an id, and reads back what was stored")
    default void createAndRead() {
        String owner = fresh("conv-");
        String root = fresh("root-");
        String user = fresh("user-");
        DocumentJob job = created(owner, root, user);
        assertNotNull(job.id());
        DocumentJob read = store().read(job.id()).orElseThrow();
        assertEquals(State.QUEUED, read.state());
        assertEquals(OwnerScope.CONVERSATION, read.ownerScope());
        assertEquals(owner, read.ownerKey());
        assertEquals(root, read.rootRef());
        assertEquals(BOTH, read.stages());
        assertEquals("cfg-1", read.configHash());
        assertEquals(new ActingAs(user, List.of("team:a"), "tenant-1"), read.actingAs());
        assertEquals(user, read.requestedBy());
        assertEquals(0, read.attempts());
        assertNull(read.claimedBy());
        assertEquals(job.createdAt(), read.createdAt(), "instants round-trip at millisecond precision");
        assertEquals(Progress.NONE, read.progress());
        assertTrue(store().read(fresh("missing-")).isEmpty());
    }

    @Test
    @DisplayName("the same work requested twice is one job, whatever the stage order")
    default void createIsIdempotent() {
        String owner = fresh("conv-");
        String root = fresh("root-");
        DocumentJob first = created(owner, root, "u1");
        DocumentJob again = store().create(DocumentJob.queued(OwnerScope.CONVERSATION, owner, root,
                List.of(Stage.STRUCTURE, Stage.OUTLINE, Stage.OUTLINE), "cfg-1", ActingAs.NOBODY, "u2", Instant.now()));
        assertEquals(first.id(), again.id());
        assertEquals("u1", again.requestedBy(), "the stored job is returned, nothing is overwritten");
        assertEquals(first.id(), store().findByKey(owner, root, List.of(Stage.STRUCTURE, Stage.OUTLINE), "cfg-1").orElseThrow().id());
    }

    @Test
    @DisplayName("the owner is in the key: two owners of the same root and config get two jobs")
    default void ownerIsInTheKey() {
        String root = fresh("root-");
        DocumentJob a = created(fresh("conv-"), root, "u1");
        DocumentJob b = created(fresh("conv-"), root, "u1");
        assertNotEquals(a.id(), b.id());
        DocumentJob otherConfig = store()
                .create(DocumentJob.queued(OwnerScope.CONVERSATION, a.ownerKey(), root, BOTH, "cfg-2", ActingAs.NOBODY, null, Instant.now()));
        assertNotEquals(a.id(), otherConfig.id(), "the config hash is in the key");
        DocumentJob otherStages = store().create(
                DocumentJob.queued(OwnerScope.CONVERSATION, a.ownerKey(), root, List.of(Stage.OUTLINE), "cfg-1", ActingAs.NOBODY, null,
                        Instant.now()));
        assertNotEquals(a.id(), otherStages.id(), "the stages are in the key");
    }

    @Test
    @DisplayName("concurrent creates of one key store one job")
    default void concurrentCreatesStoreOneJob() throws Exception {
        String owner = fresh("conv-");
        String root = fresh("root-");
        Set<String> ids = race(8, () -> created(owner, root, "u").id()).stream().collect(Collectors.toSet());
        assertEquals(1, ids.size(), ids.toString());
    }

    // ------------------------------------------------------------ claim / lease

    @Test
    @DisplayName("claim moves QUEUED to RUNNING once: attempts + 1, claimedBy, heartbeat")
    default void claimOnce() {
        DocumentJob job = created(fresh("conv-"), fresh("root-"), "u");
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        DocumentJob claimed = store().claim(job.id(), "node-a", now).orElseThrow();
        assertEquals(State.RUNNING, claimed.state());
        assertEquals(1, claimed.attempts());
        assertEquals("node-a", claimed.claimedBy());
        assertEquals(now, claimed.heartbeatAt());
        assertTrue(store().claim(job.id(), "node-b", now).isEmpty(), "a running job cannot be claimed again");
        assertTrue(store().claim(fresh("missing-"), "node-b", now).isEmpty());
    }

    @Test
    @DisplayName("of concurrent claimers exactly one gets the job")
    default void concurrentClaimersOneWins() throws Exception {
        DocumentJob job = created(fresh("conv-"), fresh("root-"), "u");
        List<Optional<DocumentJob>> results = race(8, () -> store().claim(job.id(), "node-" + Thread.currentThread().threadId(), Instant.now()));
        assertEquals(1, results.stream().filter(Optional::isPresent).count());
        assertEquals(1, store().read(job.id()).orElseThrow().attempts());
    }

    @Test
    @DisplayName("only the holder of the current claim may heartbeat; progress is stored")
    default void heartbeatIsFenced() {
        DocumentJob job = created(fresh("conv-"), fresh("root-"), "u");
        DocumentJob claimed = store().claim(job.id(), "node-a", Instant.now()).orElseThrow();
        Progress progress = new Progress(2, List.of("w51-100"), 100, 300, 0.25);
        Instant beat = Instant.now().plusSeconds(5).truncatedTo(ChronoUnit.MILLIS);
        assertTrue(store().heartbeat(job.id(), "node-a", claimed.claims(), progress, beat));
        DocumentJob read = store().read(job.id()).orElseThrow();
        assertEquals(progress, read.progress());
        assertEquals(beat, read.heartbeatAt());
        assertFalse(store().heartbeat(job.id(), "node-b", claimed.claims(), progress, beat), "another instance");
        assertFalse(store().heartbeat(job.id(), "node-a", claimed.claims() + 1, progress, beat), "another claim");
        assertTrue(store().cancel(job.id(), DocumentJob.REASON_CANCELLED));
        assertFalse(store().heartbeat(job.id(), "node-a", claimed.claims(), progress, beat), "a cancelled job");
    }

    @Test
    @DisplayName("a stalled runner cannot write over a newer claim, even on the same instance")
    default void staleClaimIsFencedOut() {
        DocumentJob job = created(fresh("conv-"), fresh("root-"), "u");
        DocumentJob first = store().claim(job.id(), "node-a", LONG_AGO).orElseThrow();
        store().requeueStale(LONG_AGO.plusSeconds(60), 3);
        DocumentJob second = store().claim(job.id(), "node-a", Instant.now()).orElseThrow();
        assertEquals(2, second.attempts());
        assertFalse(store().heartbeat(job.id(), "node-a", first.claims(), Progress.NONE, Instant.now()));
        assertFalse(store().finish(job.id(), "node-a", first.claims(), State.READY, Progress.NONE, null));
        assertTrue(store().finish(job.id(), "node-a", second.claims(), State.READY, Progress.NONE, null));
    }

    @Test
    @DisplayName("a runner of a cancelled job cannot write once the job is re-opened and claimed again on the same instance")
    default void reopenedClaimIsFencedOut() {
        DocumentJob job = created(fresh("conv-"), fresh("root-"), "u");
        DocumentJob first = store().claim(job.id(), "node-a", Instant.now()).orElseThrow();
        assertTrue(store().cancel(job.id(), DocumentJob.REASON_CANCELLED));
        DocumentJob reopened = store().reopen(job.id(), ActingAs.NOBODY, "u", Instant.now()).orElseThrow();
        assertEquals(0, reopened.attempts(), "the retry budget is fresh");
        DocumentJob second = store().claim(job.id(), "node-a", Instant.now()).orElseThrow();
        assertEquals(1, second.attempts());
        assertEquals(first.claims() + 1, second.claims(), "the claim counter is never reset");
        assertFalse(store().heartbeat(job.id(), "node-a", first.claims(), Progress.NONE, Instant.now()));
        assertFalse(store().finish(job.id(), "node-a", first.claims(), State.READY, Progress.NONE, null));
        assertTrue(store().heartbeat(job.id(), "node-a", second.claims(), Progress.NONE, Instant.now()));
    }

    @Test
    @DisplayName("finish ends a running job once, and only in READY, PARTIAL or FAILED")
    default void finishOnce() {
        DocumentJob job = created(fresh("conv-"), fresh("root-"), "u");
        DocumentJob claimed = store().claim(job.id(), "node-a", Instant.now()).orElseThrow();
        assertThrows(IllegalArgumentException.class, () -> store().finish(job.id(), "node-a", 1, State.QUEUED, Progress.NONE, null));
        assertThrows(IllegalArgumentException.class, () -> store().finish(job.id(), "node-a", 1, State.CANCELLED, Progress.NONE, null));
        Progress done = new Progress(3, List.of("w1-50"), 150, 150, 0.0);
        assertTrue(store().finish(job.id(), "node-a", claimed.claims(), State.PARTIAL, done, null));
        DocumentJob read = store().read(job.id()).orElseThrow();
        assertEquals(State.PARTIAL, read.state());
        assertEquals(done, read.progress());
        assertFalse(store().finish(job.id(), "node-a", claimed.claims(), State.FAILED, done, "again"));
        assertFalse(store().cancel(job.id(), DocumentJob.REASON_CANCELLED), "a finished job is never cancelled");
        assertEquals(State.PARTIAL, store().read(job.id()).orElseThrow().state());
    }

    @Test
    @DisplayName("stale running jobs are re-queued while they have attempts left, then failed; fresh ones are left alone")
    default void staleJobsAreRequeuedThenFailed() {
        DocumentJob retry = created(fresh("conv-"), fresh("root-"), "u");
        DocumentJob exhausted = created(fresh("conv-"), fresh("root-"), "u");
        DocumentJob fresh = created(fresh("conv-"), fresh("root-"), "u");
        store().claim(retry.id(), "node-a", LONG_AGO);
        store().claim(exhausted.id(), "node-a", LONG_AGO);
        store().claim(fresh.id(), "node-a", Instant.now());
        Instant staleBefore = LONG_AGO.plusSeconds(300);

        // exhausted: claimed once, max-attempts 1 → failed; retry: requeued with max 2.
        assertTrue(store().failStale(staleBefore, 1) >= 2);
        assertEquals(State.FAILED, store().read(exhausted.id()).orElseThrow().state());
        assertEquals(DocumentJob.REASON_ATTEMPTS_EXHAUSTED, store().read(exhausted.id()).orElseThrow().reason());
        assertEquals(State.FAILED, store().read(retry.id()).orElseThrow().state(), "max-attempts 1 fails both stale jobs");
        assertEquals(State.RUNNING, store().read(fresh.id()).orElseThrow().state(), "a fresh heartbeat is never stale");

        DocumentJob again = created(fresh("conv-"), fresh("root-"), "u");
        store().claim(again.id(), "node-a", LONG_AGO);
        assertTrue(store().requeueStale(staleBefore, 2) >= 1);
        DocumentJob requeued = store().read(again.id()).orElseThrow();
        assertEquals(State.QUEUED, requeued.state());
        assertNull(requeued.claimedBy());
        assertEquals(1, requeued.attempts(), "attempts are kept");
        assertEquals(State.RUNNING, store().read(fresh.id()).orElseThrow().state());
    }

    // ------------------------------------------------------------ queue order

    @Test
    @DisplayName("the queue is read round-robin across owners, oldest first within an owner")
    default void roundRobinAcrossOwners() {
        String a = fresh("conv-a-");
        String b = fresh("conv-b-");
        Instant base = Instant.parse("2001-01-01T00:00:00Z").plusSeconds(UUID.randomUUID().hashCode() & 0xffff);
        List<DocumentJob> mine = new ArrayList<>();
        mine.add(store().create(at(a, base)));
        mine.add(store().create(at(a, base.plusSeconds(1))));
        mine.add(store().create(at(a, base.plusSeconds(2))));
        mine.add(store().create(at(b, base.plusSeconds(3))));
        Set<String> ids = mine.stream().map(DocumentJob::id).collect(Collectors.toSet());
        List<String> order = store().queuedRoundRobin(IDocumentJobStore.QUEUE_SCAN).stream().map(DocumentJob::id).filter(ids::contains).toList();
        assertEquals(List.of(mine.get(0).id(), mine.get(3).id(), mine.get(1).id(), mine.get(2).id()), order);
        assertTrue(store().queuedRoundRobin(0).isEmpty());
    }

    private static DocumentJob at(String owner, Instant createdAt) {
        return DocumentJob.queued(OwnerScope.CONVERSATION, owner, fresh("root-"), BOTH, "cfg-1", ActingAs.NOBODY, null, createdAt);
    }

    // ------------------------------------------------------------ cancel / delete

    @Test
    @DisplayName("cancel touches only queued and running jobs")
    default void cancelOnlyActive() {
        DocumentJob queued = created(fresh("conv-"), fresh("root-"), "u");
        assertTrue(store().cancel(queued.id(), DocumentJob.REASON_CANCELLED));
        DocumentJob read = store().read(queued.id()).orElseThrow();
        assertEquals(State.CANCELLED, read.state());
        assertEquals(DocumentJob.REASON_CANCELLED, read.reason());
        assertFalse(store().cancel(queued.id(), "twice"));
        assertTrue(store().claim(queued.id(), "node-a", Instant.now()).isEmpty(), "a cancelled job is never claimed");
    }

    @Test
    @DisplayName("a root's jobs are cancelled and deleted by root; other roots are untouched")
    default void byRoot() {
        String root = fresh("root-");
        DocumentJob one = created(fresh("conv-"), root, "u");
        DocumentJob two = created(fresh("conv-"), root, "u");
        DocumentJob other = created(fresh("conv-"), fresh("root-"), "u");
        store().claim(two.id(), "node-a", Instant.now());
        assertEquals(2, store().cancelByRoot(root));
        assertEquals(State.CANCELLED, store().read(two.id()).orElseThrow().state());
        assertEquals(DocumentJob.REASON_ROOT_DELETED, store().read(one.id()).orElseThrow().reason());
        assertEquals(2, store().findByRoot(root, 10).size());
        assertEquals(2L, store().deleteByRoot(root));
        assertTrue(store().read(one.id()).isEmpty());
        assertEquals(State.QUEUED, store().read(other.id()).orElseThrow().state());
    }

    @Test
    @DisplayName("a user's jobs — acting as or requested by — are cancelled, then all of them deleted")
    default void byUser() {
        String user = fresh("user-");
        DocumentJob acting = created(fresh("conv-"), fresh("root-"), user);
        DocumentJob requested = store().create(DocumentJob.queued(OwnerScope.CONVERSATION, fresh("conv-"), fresh("root-"), BOTH, "cfg-1",
                new ActingAs("someone-else", List.of(), null), user, Instant.now()));
        DocumentJob finished = created(fresh("conv-"), fresh("root-"), user);
        DocumentJob claimed = store().claim(finished.id(), "node-a", Instant.now()).orElseThrow();
        store().finish(finished.id(), "node-a", claimed.claims(), State.READY, Progress.NONE, null);
        DocumentJob stranger = created(fresh("conv-"), fresh("root-"), fresh("user-"));

        assertEquals(2, store().cancelByUser(user));
        assertEquals(State.CANCELLED, store().read(acting.id()).orElseThrow().state());
        assertEquals(DocumentJob.REASON_USER_ERASED, store().read(requested.id()).orElseThrow().reason());
        assertEquals(State.READY, store().read(finished.id()).orElseThrow().state(), "a finished job is not cancelled");
        assertEquals(3, store().findByUser(user, 10).size());

        assertEquals(3L, store().deleteByUser(user));
        assertTrue(store().findByUser(user, 10).isEmpty());
        assertEquals(0, store().countForUser(user, State.QUEUED));
        assertEquals(State.QUEUED, store().read(stranger.id()).orElseThrow().state(), "another user's job is untouched");
        assertEquals(0, store().cancelByUser(null));
        assertEquals(0L, store().deleteByUser(null));
    }

    // ------------------------------------------------------------ owner change /
    // reopen

    @Test
    @DisplayName("an owner change moves the root's jobs and their key; a clash keeps the new owner's job")
    default void rekeyOwner() {
        String root = fresh("root-");
        String library = fresh("tenant-");
        DocumentJob moved = created(fresh("conv-"), root, "u");
        store().claim(moved.id(), "node-a", Instant.now());
        assertEquals(1, store().rekeyOwner(root, library, OwnerScope.USER));
        DocumentJob read = store().read(moved.id()).orElseThrow();
        assertEquals(library, read.ownerKey());
        assertEquals(OwnerScope.USER, read.ownerScope());
        assertEquals(State.RUNNING, read.state(), "a running job keeps running");
        assertEquals(moved.id(), store().findByKey(library, root, BOTH, "cfg-1").orElseThrow().id());

        // The root moves on to a team, which already has the same work queued.
        String team = fresh("team-");
        DocumentJob teams = store().create(DocumentJob.queued(OwnerScope.TEAM, team, root, BOTH, "cfg-1", ActingAs.NOBODY, null, Instant.now()));
        assertEquals(0, store().rekeyOwner(root, team, OwnerScope.TEAM));
        assertTrue(store().read(moved.id()).isEmpty(), "the clashing job is deleted");
        assertEquals(teams.id(), store().findByKey(team, root, BOTH, "cfg-1").orElseThrow().id());
        assertEquals(1, store().findByRoot(root, 10).size());
    }

    @Test
    @DisplayName("one job is moved only while it has the owner the caller read; a clash keeps the new owner's job")
    default void rekeyJob() {
        String root = fresh("root-");
        String read = fresh("conv-");
        String library = fresh("tenant-");
        String team = fresh("team-");
        DocumentJob job = created(read, root, "u");

        // Moved on by its event after the caller read it.
        assertTrue(store().rekeyJob(job.id(), read, team, OwnerScope.TEAM));
        assertFalse(store().rekeyJob(job.id(), read, library, OwnerScope.USER), "a later move is not undone");
        DocumentJob now = store().read(job.id()).orElseThrow();
        assertEquals(team, now.ownerKey());
        assertEquals(OwnerScope.TEAM, now.ownerScope());

        DocumentJob librarys = store()
                .create(DocumentJob.queued(OwnerScope.USER, library, root, BOTH, "cfg-1", ActingAs.NOBODY, null, Instant.now()));
        assertFalse(store().rekeyJob(job.id(), read, library, OwnerScope.USER));
        assertTrue(store().read(job.id()).isPresent(), "nor is a job deleted that is no longer the one read");
        assertFalse(store().rekeyJob(job.id(), team, library, OwnerScope.USER));
        assertTrue(store().read(job.id()).isEmpty(), "the clashing job is deleted");
        assertEquals(librarys.id(), store().findByRoot(root, 10).getFirst().id());
        assertFalse(store().rekeyJob(fresh("no-job-"), read, library, OwnerScope.USER));
    }

    @Test
    @DisplayName("paging by id sees every job once")
    default void page() {
        Set<String> mine = new HashSet<>();
        for (int i = 0; i < 5; i++) {
            mine.add(created(fresh("conv-"), fresh("root-"), "u").id());
        }
        List<String> seen = new ArrayList<>();
        String last = null;
        while (true) {
            JobPage page = store().page(last, 2);
            assertTrue(page.jobs().size() <= 2);
            page.jobs().forEach(job -> seen.add(job.id()));
            last = page.next();
            if (last == null) {
                break;
            }
        }
        assertEquals(seen.size(), new HashSet<>(seen).size(), "no job twice");
        assertTrue(seen.containsAll(mine));
        assertTrue(store().page(null, 0).jobs().isEmpty());
    }

    /** Writes a raw value into a job's record, as a later release could. */
    interface RawWrite {
        void set(String jobId, String column, String value) throws Exception;
    }

    /**
     * Paging over records with a scope or state this release does not know; run by
     * the tests of the real stores, which can write such a record.
     */
    static void pagesOverUnreadableJobs(IDocumentJobStore store, String scopeColumn, RawWrite raw) throws Exception {
        String root = fresh("root-");
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            ids.add(store.create(queued(fresh("conv-"), root, "u")).id());
        }
        assertEquals(ids.stream().sorted().toList(), ids, "ids grow, so these are the last pages");
        try {
            raw.set(ids.get(1), scopeColumn, "GALAXY");
            raw.set(ids.get(2), "state", "PAUSED_LATER");

            JobPage unreadable = store.page(ids.get(0), 2);
            assertEquals(List.of(), unreadable.jobs());
            assertEquals(ids.get(2), unreadable.next(), "not the end: jobs follow");
            assertEquals(List.of(ids.get(3), ids.get(4)), store.page(unreadable.next(), 2).jobs().stream().map(DocumentJob::id).toList());

            JobPage mixed = store.page(ids.get(1), 2);
            assertEquals(List.of(ids.get(3)), mixed.jobs().stream().map(DocumentJob::id).toList());
            assertEquals(ids.get(3), mixed.next());
        } finally {
            store.deleteByRoot(root);
        }
    }

    /**
     * A job that leaves {@code RUNNING} gives up its places. An older instance, in
     * a rolling upgrade or a rollback, moves a job back to {@code RUNNING} without
     * writing places: one left on the record would collide with the job that holds
     * it since.
     */
    static void leavingRunningGivesUpThePlaces(IDocumentJobStore store, RawWrite raw) throws Exception {
        Map<String, Consumer<DocumentJob>> exits = new LinkedHashMap<>();
        exits.put("postpone", a -> store.postpone(a.id(), a.claimedBy(), a.claims(), Progress.NONE, true, "x"));
        exits.put("requeueStale", a -> store.requeueStale(LONG_AGO.plusSeconds(60), 3));
        exits.put("failStale", a -> store.failStale(LONG_AGO.plusSeconds(60), 1));
        exits.put("finish", a -> store.finish(a.id(), a.claimedBy(), a.claims(), State.READY, Progress.NONE, null));
        exits.put("cancel", a -> store.cancel(a.id(), "no"));
        exits.put("cancelClaimed", a -> store.cancelClaimed(a.id(), a.claimedBy(), a.claims(), "no"));
        exits.put("cancelByRoot", a -> store.cancelByRoot(a.rootRef()));
        exits.put("cancelByUser", a -> store.cancelByUser(a.actingAs().userId()));
        for (var exit : exits.entrySet()) {
            String user = fresh("user-");
            String team = fresh("team-");
            DocumentJob first = store.create(DocumentJob.queued(OwnerScope.TEAM, team, fresh("root-"), BOTH, "cfg-1",
                    new ActingAs(user, List.of(), null), null, Instant.now()));
            DocumentJob claimed = store.claim(first.id(), "node-a", LONG_AGO, 2, 2).orElseThrow();
            exit.getValue().accept(claimed);
            // cancelByUser ends every job of its user, so the next one is made afterwards.
            DocumentJob second = store.create(DocumentJob.queued(OwnerScope.TEAM, team, fresh("root-"), BOTH, "cfg-1",
                    new ActingAs(user, List.of(), null), null, Instant.now()));
            assertTrue(store.claim(second.id(), "node-a", Instant.now(), 2, 2).isPresent(), exit.getKey());

            assertDoesNotThrow(() -> raw.set(first.id(), "state", State.RUNNING.name()), exit.getKey());

            store.cancel(first.id(), "done");
            store.cancel(second.id(), "done");
        }
    }

    /**
     * The sweep's cleanup of a deleted root that has a job of a later release too;
     * on a real store.
     */
    static void deletesOnlyReadableJobs(IDocumentJobStore store, String scopeColumn, RawWrite raw) throws Exception {
        String root = fresh("root-");
        try {
            DocumentJob ours = store.create(queued(fresh("conv-"), root, "u"));
            DocumentJob laterScope = store.create(queued(fresh("conv-"), root, "u"));
            DocumentJob laterState = store.create(queued(fresh("conv-"), root, "u"));
            DocumentJob elsewhere = store.create(queued(fresh("conv-"), fresh("root-"), "u"));
            raw.set(laterScope.id(), scopeColumn, "GALAXY");
            raw.set(laterState.id(), "state", "PAUSED_LATER");

            assertEquals(1L, store.deleteReadableByRoot(root));

            assertTrue(store.read(ours.id()).isEmpty());
            assertTrue(store.read(elsewhere.id()).isPresent());
            raw.set(laterScope.id(), scopeColumn, OwnerScope.CONVERSATION.name());
            raw.set(laterState.id(), "state", State.QUEUED.name());
            assertEquals(laterScope, store.read(laterScope.id()).orElseThrow(), "as it was, for the release that wrote it");
            assertEquals(laterState, store.read(laterState.id()).orElseThrow());
        } finally {
            store.deleteByRoot(root);
        }
    }

    /**
     * A sweep over a queued and a stale running job with a scope this release does
     * not know, on a real store: neither changes, and the pass goes on.
     */
    @SuppressWarnings("unchecked")
    static void sweepsPastUnreadableJobs(IDocumentJobStore store, String scopeColumn, RawWrite raw) throws Exception {
        String root = fresh("root-");
        try {
            List<DocumentJob> later = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                later.add(store.create(DocumentJob.queued(OwnerScope.CONVERSATION, fresh("conv-"), root, BOTH, "cfg-1", ActingAs.NOBODY, "u",
                        LONG_AGO.plusSeconds(i))));
            }
            later.set(1, store.claim(later.get(1).id(), "node-gone", LONG_AGO).orElseThrow());
            for (DocumentJob job : later) {
                raw.set(job.id(), scopeColumn, "GALAXY");
            }
            DocumentJob ours = store.create(DocumentJob.queued(OwnerScope.CONVERSATION, fresh("conv-"), root, BOTH, "cfg-1", ActingAs.NOBODY, "u",
                    LONG_AGO.plusSeconds(5)));

            IAttachmentStore attachments = mock(IAttachmentStore.class);
            when(attachments.rootOf(anyString(), anyString())).thenAnswer(call -> call.getArgument(0));
            Instance<IAttachmentStore> instance = mock(Instance.class);
            when(instance.get()).thenReturn(attachments);
            DocumentJobMetrics metrics = new DocumentJobMetrics(new SimpleMeterRegistry());
            // The database is shared: room for whatever other tests left queued.
            DocumentJobLimits limits = new DocumentJobLimits(1000, 1000, 1000, 1000, 1000, 3, Duration.ofMinutes(5));
            DocumentJobService service = new DocumentJobService(store, instance, mock(GdprComplianceService.class), () -> limits, metrics, null,
                    Clock.systemUTC());
            List<DocumentJobStage> stages = BOTH.stream().map(stage -> DocumentJobSweeperTest.stage(stage, DocumentJobStage.Context::progress))
                    .toList();
            DocumentJobSweeper sweeper = new DocumentJobSweeper(store, service, () -> limits, metrics, () -> fresh("node-"), () -> stages,
                    Clock.systemUTC());
            DocumentReconciler reconciler = mock(DocumentReconciler.class);
            when(reconciler.reconcile()).thenReturn(new DocumentReconciler.Outcome(0, 0));
            sweeper.reconciler = mock(Instance.class);
            when(sweeper.reconciler.isResolvable()).thenReturn(true);
            when(sweeper.reconciler.get()).thenReturn(reconciler);

            sweeper.sweep();
            store.failStale(Instant.now(), 1);

            assertEquals(State.READY, store.read(ours.id()).orElseThrow().state());
            verify(reconciler).reconcile();
            assertEquals(List.of(ours.id()), store.findByRoot(root, 10).stream().map(DocumentJob::id).toList());
            assertEquals(List.of(ours.id()), store.findByRootWithout(root, Set.of(Stage.SUMMARY), 10).stream().map(DocumentJob::id).toList());
            for (DocumentJob job : later) {
                raw.set(job.id(), scopeColumn, OwnerScope.CONVERSATION.name());
                assertEquals(job, store.read(job.id()).orElseThrow(), "not claimed, requeued or failed");
            }
        } finally {
            store.deleteByRoot(root);
        }
    }

    @Test
    @DisplayName("an owner change keeps how often the job was re-opened")
    default void rekeyKeepsReopens() {
        String root = fresh("root-");
        String conv = fresh("conv-");
        DocumentJob job = created(conv, root, "u");
        store().cancel(job.id(), "no");
        store().reopen(job.id(), ActingAs.NOBODY, "u", Instant.now()).orElseThrow();

        assertTrue(store().rekeyJob(job.id(), conv, fresh("team-"), OwnerScope.TEAM));
        assertEquals(1, store().read(job.id()).orElseThrow().reopens(), "moved by the job");
        assertEquals(1, store().rekeyOwner(root, fresh("tenant-"), OwnerScope.USER));
        assertEquals(1, store().read(job.id()).orElseThrow().reopens(), "moved with its root");
    }

    @Test
    @DisplayName("claims that race for a user's or a team's last places: exactly as many get through as there are, each time")
    default void limitsHoldWhenClaimsRace() throws Exception {
        String user = fresh("user-");
        String team = fresh("team-");
        for (boolean ofTeam : new boolean[]{false, true}) {
            List<DocumentJob> waiting = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                waiting.add(store().create(DocumentJob.queued(ofTeam ? OwnerScope.TEAM : OwnerScope.CONVERSATION, ofTeam ? team : fresh("conv-"),
                        fresh("root-"), BOTH, "cfg-1", new ActingAs(ofTeam ? fresh("user-") : user, List.of(), null), null, Instant.now())));
            }
            for (int round = 0; round < 4; round++) {
                var next = new AtomicInteger();
                List<DocumentJob> claimed = race(12, () -> {
                    DocumentJob job = waiting.get(next.getAndIncrement());
                    return store().claim(job.id(), "node-" + job.id(), Instant.now(), 3, 3).orElse(null);
                }).stream().filter(Objects::nonNull).toList();
                assertEquals(3, claimed.size());
                assertEquals(3, ofTeam ? store().countForTeam(team, State.RUNNING) : store().countForUser(user, State.RUNNING));
                for (DocumentJob job : claimed) {
                    // One goes back to the queue, as after an outage, the others end.
                    if (job == claimed.getFirst()) {
                        assertTrue(store().postpone(job.id(), job.claimedBy(), job.claims(), Progress.NONE, true, "x"));
                    } else {
                        assertTrue(store().finish(job.id(), job.claimedBy(), job.claims(), State.READY, Progress.NONE, null));
                    }
                }
            }
        }
    }

    @Test
    @DisplayName("a job with a place above a limit that was lowered since counts for it, and does not take a place away")
    default void loweredLimit() {
        String user = fresh("user-");
        String team = fresh("team-");
        for (boolean ofTeam : new boolean[]{false, true}) {
            List<DocumentJob> jobs = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                jobs.add(ofTeam ? teamJob(team) : created(fresh("conv-"), fresh("root-"), user));
            }
            List<DocumentJob> running = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                running.add(claimWithin(jobs.get(i), 3).orElseThrow());
            }
            // The one left has the highest place.
            for (int i = 0; i < 2; i++) {
                assertTrue(store().finish(jobs.get(i).id(), "node-a", running.get(i).claims(), State.READY, Progress.NONE, null));
            }

            assertTrue(claimWithin(jobs.get(3), 1).isEmpty(), "one runs");
            assertTrue(claimWithin(jobs.get(3), 2).isPresent(), "a place is free");
            assertTrue(claimWithin(jobs.get(4), 2).isEmpty(), "two run");
            assertTrue(store().finish(jobs.get(2).id(), "node-a", running.get(2).claims(), State.READY, Progress.NONE, null));
            assertTrue(claimWithin(jobs.get(4), 2).isPresent());
        }
    }

    @Test
    @DisplayName("claims that race while a job has a place above a lowered limit: only as many get through as the limit leaves")
    default void loweredLimitHoldsWhenClaimsRace() throws Exception {
        String user = fresh("user-");
        String team = fresh("team-");
        for (boolean ofTeam : new boolean[]{false, true}) {
            for (int round = 0; round < 4; round++) {
                List<DocumentJob> jobs = new ArrayList<>();
                for (int i = 0; i < 16; i++) {
                    jobs.add(ofTeam ? teamJob(team) : created(fresh("conv-"), fresh("root-"), user));
                }
                List<DocumentJob> running = new ArrayList<>();
                for (int i = 0; i < 4; i++) {
                    running.add(claimWithin(jobs.get(i), 4).orElseThrow());
                }
                // Left are the lowest place and one above the new limit; two below it are free.
                for (int i = 1; i < 3; i++) {
                    assertTrue(store().finish(jobs.get(i).id(), "node-a", running.get(i).claims(), State.READY, Progress.NONE, null));
                }

                var next = new AtomicInteger(4);
                long claimed = race(12, () -> claimWithin(jobs.get(next.getAndIncrement()), 3).orElse(null)).stream().filter(Objects::nonNull)
                        .count();

                assertEquals(1, claimed);
                assertEquals(3, ofTeam ? store().countForTeam(team, State.RUNNING) : store().countForUser(user, State.RUNNING));
                jobs.forEach(job -> store().cancel(job.id(), "x"));
            }
        }
    }

    private Optional<DocumentJob> claimWithin(DocumentJob job, int limit) {
        return store().claim(job.id(), "node-a", Instant.now(), limit, limit);
    }

    @Test
    @DisplayName("a running job whose document moves keeps running, counts for its new team, and leaves its place in the earlier one")
    default void movedJobGivesUpItsPlace() {
        String from = fresh("team-");
        String to = fresh("team-");
        DocumentJob moving = teamJob(from);
        store().claim(moving.id(), "node-a", Instant.now(), 5, 1).orElseThrow();
        store().claim(teamJob(to).id(), "node-a", Instant.now(), 5, 1).orElseThrow();

        assertTrue(store().rekeyJob(moving.id(), from, to, OwnerScope.TEAM));

        assertEquals(State.RUNNING, store().read(moving.id()).orElseThrow().state());
        assertTrue(store().claim(teamJob(from).id(), "node-a", Instant.now(), 5, 1).isPresent(), "its earlier team has the place again");
        assertTrue(store().claim(teamJob(to).id(), "node-a", Instant.now(), 5, 2).isEmpty(), "two run for the new one");
        assertTrue(store().claim(teamJob(to).id(), "node-a", Instant.now(), 5, 3).isPresent());
    }

    private DocumentJob teamJob(String team) {
        return store().create(DocumentJob.queued(OwnerScope.TEAM, team, fresh("root-"), BOTH, "cfg-1",
                new ActingAs(fresh("user-"), List.of(), null), null, Instant.now()));
    }

    @Test
    @DisplayName("a re-open bound to an end leaves a job alone that was run again since and ended once more, or whose end was corrected")
    default void reopenOfAnOlderEnd() {
        DocumentJob job = created(fresh("conv-"), fresh("root-"), "u1");
        assertTrue(store().reopen(job.id(), ActingAs.NOBODY, "u2", Instant.now(), job).isEmpty(), "it has not ended");
        DocumentJob claimed = store().claim(job.id(), "node-a", LONG_AGO).orElseThrow();
        store().failStale(LONG_AGO.plusSeconds(60), 1);
        DocumentJob stale = store().read(job.id()).orElseThrow();
        assertEquals(State.FAILED, stale.state());
        assertTrue(store().finish(job.id(), "node-a", claimed.claims(), State.FAILED, Progress.NONE, "damaged"));
        assertTrue(store().reopen(job.id(), ActingAs.NOBODY, "u2", Instant.now(), stale).isEmpty(), "its runner corrected the end");

        DocumentJob first = store().read(job.id()).orElseThrow();
        assertEquals(1, store().reopen(job.id(), ActingAs.NOBODY, "u2", Instant.now(), first).orElseThrow().reopens());
        assertTrue(store().reopen(job.id(), ActingAs.NOBODY, "u3", Instant.now(), first).isEmpty(), "it waits already");
        DocumentJob again = store().claim(job.id(), "node-a", Instant.now()).orElseThrow();
        store().finish(job.id(), "node-a", again.claims(), State.FAILED, Progress.NONE, "damaged");
        assertTrue(store().reopen(job.id(), ActingAs.NOBODY, "u3", Instant.now(), first).isEmpty(), "the same end, but of a later run");
        assertEquals(State.FAILED, store().read(job.id()).orElseThrow().state());
        assertEquals(2, store().reopen(job.id(), ActingAs.NOBODY, "u3", Instant.now()).orElseThrow().reopens(), "any end");

        DocumentJob cancelled = created(fresh("conv-"), fresh("root-"), "u1");
        store().cancel(cancelled.id(), null);
        DocumentJob judged = store().read(cancelled.id()).orElseThrow();
        assertTrue(store().reopen(cancelled.id(), ActingAs.NOBODY, "u2", Instant.now(), judged).isPresent(), "an end without a reason");
    }

    @Test
    @DisplayName("a failed or cancelled job can be re-opened with a fresh snapshot; an active one cannot")
    default void reopen() {
        DocumentJob job = created(fresh("conv-"), fresh("root-"), "u1");
        assertTrue(store().reopen(job.id(), ActingAs.NOBODY, "u2", Instant.now()).isEmpty(), "QUEUED is not re-opened");
        DocumentJob claimed = store().claim(job.id(), "node-a", Instant.now()).orElseThrow();
        store().finish(job.id(), "node-a", claimed.claims(), State.FAILED, new Progress(1, List.of(), 50, 100, 0.1), "broke");
        DocumentJob reopened = store().reopen(job.id(), new ActingAs("u2", List.of("team:b"), null), "u2", Instant.now()).orElseThrow();
        assertEquals(State.QUEUED, reopened.state());
        assertEquals(0, reopened.attempts());
        assertNull(reopened.reason());
        assertNull(reopened.claimedBy());
        assertEquals(new Progress(0, List.of(), 0, null, 0.1), reopened.progress(), "what was spent stays spent");
        assertEquals("u2", reopened.actingAs().userId());
        assertEquals("u2", reopened.requestedBy());
        assertEquals(reopened, store().read(job.id()).orElseThrow());
    }

    // ------------------------------------------------------------ counts

    @Test
    @DisplayName("counts per instance, user and team library")
    default void counts() {
        String user = fresh("user-");
        String team = fresh("team-");
        String node = fresh("node-");
        DocumentJob mine = created(fresh("conv-"), fresh("root-"), user);
        created(fresh("conv-"), fresh("root-"), user);
        DocumentJob teamJob = store().create(DocumentJob.queued(OwnerScope.TEAM, team, fresh("root-"), BOTH, "cfg-1",
                new ActingAs(fresh("user-"), List.of(), null), null, Instant.now()));
        assertEquals(2, store().countForUser(user, State.QUEUED));
        store().claim(mine.id(), node, Instant.now());
        store().claim(teamJob.id(), node, Instant.now());
        assertEquals(1, store().countForUser(user, State.RUNNING));
        assertEquals(1, store().countForUser(user, State.QUEUED));
        assertEquals(2, store().countRunningOn(node));
        assertEquals(1, store().countForTeam(team, State.RUNNING));
        assertEquals(0, store().countForTeam(fresh("team-"), State.RUNNING));
        assertTrue(store().count(State.RUNNING) >= 2);
        assertEquals(0, store().countForUser(null, State.QUEUED));
    }

    @Test
    @DisplayName("a document's reading and index jobs take one waiting place, each summary its own; the excepted document's is left out")
    default void waitingPlaces() {
        String user = fresh("user-");
        String node = fresh("node-");
        String first = fresh("root-");
        String second = fresh("root-");
        List<Stage> index = List.of(Stage.OUTLINE, Stage.STRUCTURE, Stage.INDEX);
        List<Stage> summary = List.of(Stage.OUTLINE, Stage.STRUCTURE, Stage.SUMMARY);
        assertEquals(0, store().countWaitingPlaces(user, null));
        queued(first, BOTH, "read", user);
        queued(first, index, "index", user);
        assertEquals(1, store().countWaitingPlaces(user, null));
        assertEquals(0, store().countWaitingPlaces(user, first));
        DocumentJob running = queued(second, index, "index", user);
        assertEquals(2, store().countWaitingPlaces(user, null));
        assertEquals(1, store().countWaitingPlaces(user, first));
        queued(first, summary, "focus-1", user);
        queued(first, summary, "focus-2", user);
        assertEquals(4, store().countWaitingPlaces(user, null));
        assertEquals(3, store().countWaitingPlaces(user, first));
        store().claim(running.id(), node, Instant.now());
        assertEquals(3, store().countWaitingPlaces(user, null));
        assertEquals(0, store().countWaitingPlaces(fresh("user-"), null));
        assertEquals(0, store().countWaitingPlaces(null, null));
    }

    private DocumentJob queued(String root, List<Stage> stages, String hash, String user) {
        return store().create(DocumentJob.queued(OwnerScope.CONVERSATION, "conv-" + root, root, stages, hash, new ActingAs(user, List.of(), null),
                user, Instant.now()));
    }

    // ------------------------------------------------------------ WP-4.3b:
    // postpone and daily page counts

    @Test
    @DisplayName("postpone puts a held job back in the queue with its progress and gives the attempt back; claims stay")
    default void postponeGivesTheAttemptBack() {
        DocumentJob job = created(fresh("conv-"), fresh("root-"), fresh("user-"));
        DocumentJob claimed = store().claim(job.id(), "node-a", Instant.now()).orElseThrow();
        Progress progress = new Progress(2, List.of("w11-20"), 20, 35, 0.0);

        assertFalse(store().postpone(job.id(), "node-b", claimed.claims(), progress, false, "the daily pages are used up"),
                "another instance does not hold the claim");
        assertFalse(store().postpone(job.id(), "node-a", claimed.claims() + 1, progress, false, "the daily pages are used up"),
                "a stale claim does not hold it");
        assertTrue(store().postpone(job.id(), "node-a", claimed.claims(), progress, false, "the daily pages are used up"));

        DocumentJob read = store().read(job.id()).orElseThrow();
        assertEquals(State.QUEUED, read.state());
        assertNull(read.claimedBy());
        assertEquals(0, read.attempts());
        assertEquals(claimed.claims(), read.claims());
        assertEquals(progress, read.progress());
        assertEquals("the daily pages are used up", read.reason());
        assertTrue(read.delayed(), "also with no attempt counted");
        assertFalse(store().postpone(job.id(), "node-a", claimed.claims(), progress, false, "the daily pages are used up"),
                "a queued job is not held");

        DocumentJob again = store().claim(job.id(), "node-a", Instant.now()).orElseThrow();
        assertEquals(claimed.claims() + 1, again.claims(), "the fencing token keeps counting");
        assertNull(again.reason(), "a running job waits for nothing");
        assertTrue(store().postpone(job.id(), "node-a", again.claims(), progress, true, "the document store could not be reached"));
        assertEquals(1, store().read(job.id()).orElseThrow().attempts(), "a postponement that counts keeps the attempt");
        assertEquals("the document store could not be reached", store().read(job.id()).orElseThrow().waitsFor());
    }

    @Test
    @DisplayName("a job put back because its runner stopped reporting says so, and its next claim clears it")
    default void requeuedJobSaysItWasInterrupted() {
        DocumentJob job = created(fresh("conv-"), fresh("root-"), fresh("user-"));
        Instant long_ago = Instant.now().minus(Duration.ofDays(30));
        store().claim(job.id(), "node-a", long_ago).orElseThrow();
        assertTrue(store().requeueStale(long_ago.plusSeconds(60), 3) >= 1);

        DocumentJob waiting = store().read(job.id()).orElseThrow();
        assertEquals(DocumentJob.REASON_INTERRUPTED, waiting.reason());
        assertEquals(DocumentJob.REASON_INTERRUPTED, waiting.waitsFor());
        assertNull(store().claim(job.id(), "node-b", Instant.now()).orElseThrow().reason());
    }

    @Test
    @DisplayName("every request that runs an ended job again is counted, and the count outlives its next end")
    default void reopensAreCounted() {
        DocumentJob job = created(fresh("conv-"), fresh("root-"), fresh("user-"));
        assertEquals(0, job.reopens());
        for (int i = 1; i <= 3; i++) {
            DocumentJob claimed = store().claim(job.id(), "node-a", Instant.now()).orElseThrow();
            assertTrue(store().finish(job.id(), "node-a", claimed.claims(), State.FAILED, Progress.NONE, "x"));
            assertEquals(i, store().reopen(job.id(), ActingAs.NOBODY, null, Instant.now()).orElseThrow().reopens());
            assertEquals(i, store().read(job.id()).orElseThrow().reopens());
        }
    }

    @Test
    @DisplayName("a runner cut off from this store corrects the end the staleness rule wrote, under its own claim only, and no other end")
    default void aStaleEndIsCorrected() {
        DocumentJob job = created(fresh("conv-"), fresh("root-"), fresh("user-"));
        Instant long_ago = Instant.now().minus(Duration.ofDays(30));
        DocumentJob claimed = store().claim(job.id(), "node-a", long_ago).orElseThrow();
        assertTrue(store().failStale(long_ago.plusSeconds(60), 1) >= 1);
        assertEquals(DocumentJob.REASON_ATTEMPTS_EXHAUSTED, store().read(job.id()).orElseThrow().reason());
        String outage = DocumentJob.outageReason(1, "the document store could not be reached");

        assertFalse(store().finish(job.id(), "node-b", claimed.claims(), State.FAILED, Progress.NONE, outage));
        assertFalse(store().finish(job.id(), "node-a", claimed.claims() + 1, State.FAILED, Progress.NONE, outage));
        assertTrue(store().finish(job.id(), "node-a", claimed.claims(), State.FAILED, Progress.NONE, outage));
        assertTrue(store().read(job.id()).orElseThrow().endedByOutage());
        assertFalse(store().finish(job.id(), "node-a", claimed.claims(), State.READY, Progress.NONE, null), "it is ended now");
        assertFalse(store().heartbeat(job.id(), "node-a", claimed.claims(), Progress.NONE, Instant.now()));
    }

    @Test
    @DisplayName("a postponement owed by a runner cut off from this store takes back the end the staleness rule wrote, under its own claim only")
    default void aStaleEndIsPostponed() {
        for (boolean counts : new boolean[]{true, false}) {
            DocumentJob job = created(fresh("conv-"), fresh("root-"), fresh("user-"));
            Instant long_ago = Instant.now().minus(Duration.ofDays(30));
            DocumentJob claimed = store().claim(job.id(), "node-a", long_ago).orElseThrow();
            assertTrue(store().failStale(long_ago.plusSeconds(60), 1) >= 1);
            Progress spent = new Progress(1, List.of(), 5, 9, 0.5);

            assertFalse(store().postpone(job.id(), "node-b", claimed.claims(), spent, counts, "a limit"));
            assertFalse(store().postpone(job.id(), "node-a", claimed.claims() + 1, spent, counts, "a limit"));
            assertTrue(store().postpone(job.id(), "node-a", claimed.claims(), spent, counts, "a limit"));
            DocumentJob waiting = store().read(job.id()).orElseThrow();
            assertEquals(State.QUEUED, waiting.state());
            assertEquals("a limit", waiting.reason());
            assertEquals(counts ? 1 : 0, waiting.attempts());
            assertEquals(0.5, waiting.progress().costUsd());

            DocumentJob again = store().claim(job.id(), "node-a", Instant.now()).orElseThrow();
            assertTrue(store().finish(job.id(), "node-a", again.claims(), State.FAILED, Progress.NONE, "another end"));
            assertFalse(store().postpone(job.id(), "node-a", again.claims(), spent, counts, "a limit"), "an end the runner wrote stays");
        }
    }

    @Test
    @DisplayName("a job that met an outage: a healthy one passes it, its attempts are spaced, and once it failed a later request runs it again")
    default void outageAndRecovery() throws Exception {
        MutableClock clock = new MutableClock(DocumentJob.millis(Instant.now()));
        IAttachmentStore attachments = mock(IAttachmentStore.class);
        when(attachments.rootOf(anyString(), anyString())).thenAnswer(call -> call.getArgument(0));
        @SuppressWarnings("unchecked")
        Instance<IAttachmentStore> instance = mock(Instance.class);
        when(instance.get()).thenReturn(attachments);
        DocumentJobLimits limits = new DocumentJobLimits(1, 1, 2, 3, 1_000, 3, Duration.ofDays(20_000));
        var service = new DocumentJobService(store(), instance, mock(GdprComplianceService.class), () -> limits, null, null, clock);
        AtomicBoolean down = new AtomicBoolean(true);
        String broken = "65f0aa11bb22cc33dd44ee77";
        // The one stage: jobs other tests left in the store need others too.
        DocumentJobStage index = new DocumentJobStage() {
            @Override
            public Stage stage() {
                return Stage.INDEX;
            }

            @Override
            public Progress run(Context context) {
                if (down.get() && DocumentIndexJobs.indexOf(context.job().configHash()).orElseThrow().id().equals(broken)) {
                    throw new Postponed("unreachable", true, "the vector store could not be reached", Outage.DOCUMENT_INDEX);
                }
                return context.progress();
            }
        };
        String node = fresh("node-");
        List<Runnable> waiting = new ArrayList<>();
        var runner = new DocumentJobRunner(service, store(), () -> attachments, null, DocumentJobRunLimits::defaults, () -> 5,
                () -> Duration.ofSeconds(5), () -> 1_000_000L, null, waiting::add, 1, clock);
        var sweeper = new DocumentJobSweeper(store(), service, () -> limits, null, () -> node, () -> List.of(index), runner, clock);
        runner.whenRoom(sweeper::startWaiting);
        Runnable sweep = () -> {
            sweeper.sweep();
            while (!waiting.isEmpty()) {
                waiting.removeFirst().run();
            }
        };
        String owner = fresh("conv-");
        String user = fresh("user-");
        var request = new DocumentJobService.Request(OwnerScope.CONVERSATION, owner, fresh("root-"), List.of(Stage.INDEX),
                DocumentIndexJobs.configHash("structure-v1", new Reference(broken, null), owner), new ActingAs(user, List.of(), null), user);
        String delayed = service.request(request).job().id();
        String other = fresh("conv-");
        String healthy = service.request(new DocumentJobService.Request(OwnerScope.CONVERSATION, other, fresh("root-"), List.of(Stage.INDEX),
                DocumentIndexJobs.configHash("structure-v1", new Reference("65f0aa11bb22cc33dd44ee88", null), other),
                new ActingAs(other, List.of(), null), other)).job().id();

        sweep.run();
        assertEquals(State.READY, store().read(healthy).orElseThrow().state());
        assertTrue(store().read(delayed).orElseThrow().delayed());
        sweep.run();
        assertEquals(1, store().read(delayed).orElseThrow().attempts(), "not due yet");
        for (int i = 0; i < 2; i++) {
            clock.advance(Duration.ofSeconds(60));
            sweep.run();
        }
        DocumentJob failed = store().read(delayed).orElseThrow();
        assertEquals(State.FAILED, failed.state());
        assertTrue(failed.endedByOutage(), failed.reason());
        assertFalse(service.mayRunAgain(failed));

        down.set(false);
        clock.advance(DocumentJobService.FIRST_COOL_DOWN);
        assertTrue(service.mayRunAgain(failed));
        assertEquals(delayed, service.request(request).job().id());
        sweep.run();
        assertEquals(State.READY, store().read(delayed).orElseThrow().state());
    }

    @Test
    @DisplayName("chargePages counts while the day's count is below the limit, per user and per day")
    default void chargePagesStopsAtTheLimit() {
        String user = fresh("user-");
        LocalDate day = LocalDate.of(2026, 12, 5);
        assertEquals(0, store().pagesCharged(user, day));
        assertTrue(store().chargePages(user, day, 50, 120));
        assertTrue(store().chargePages(user, day, 50, 120));
        assertTrue(store().chargePages(user, day, 50, 120), "100 is below 120: the window is charged whole");
        assertFalse(store().chargePages(user, day, 50, 120), "150 is not below 120");
        assertEquals(150, store().pagesCharged(user, day));
        assertTrue(store().chargePages(user, day.plusDays(1), 50, 120), "a new day starts at zero");
        assertTrue(store().chargePages(fresh("user-"), day, 50, 120), "another user has a count of their own");
        assertTrue(store().chargePages(null, day, 50, 1), "a job for no user is not counted");
        assertEquals(Map.of(day, 150L, day.plusDays(1), 50L), store().pageCountsOfUser(user));
    }

    @Test
    @DisplayName("concurrent charges never both pass a full count")
    default void chargePagesIsAtomic() throws Exception {
        String user = fresh("user-");
        LocalDate day = LocalDate.of(2026, 12, 6);
        store().chargePages(user, day, 1, 100);
        List<Boolean> results = race(8, () -> store().chargePages(user, day, 10, 11));
        assertEquals(1, results.stream().filter(Boolean::booleanValue).count(), results.toString());
        assertEquals(11, store().pagesCharged(user, day));
    }

    @Test
    @DisplayName("old daily counts are pruned; deleteByUser removes the user's counts with the jobs")
    default void pageCountsPrunedAndErased() {
        String user = fresh("user-");
        LocalDate old = LocalDate.of(2001, 1, 1);
        LocalDate recent = LocalDate.of(2026, 12, 7);
        store().chargePages(user, old, 10, 100);
        store().chargePages(user, recent, 10, 100);
        assertTrue(store().prunePageCounts(LocalDate.of(2001, 1, 2)) >= 1);
        assertEquals(0, store().pagesCharged(user, old));
        assertEquals(10, store().pagesCharged(user, recent));

        created(fresh("conv-"), fresh("root-"), user);
        assertEquals(2, store().deleteByUser(user), "one job and one daily count");
        assertEquals(Map.of(), store().pageCountsOfUser(user));
        assertEquals(0, store().pagesCharged(user, recent));
    }

    @Test
    @DisplayName("refundPages takes a charge back, deletes an empty count and never creates a row")
    default void refundPagesNeverCreatesARow() {
        String user = fresh("user-");
        LocalDate day = LocalDate.of(2026, 12, 8);
        store().refundPages(user, day, 10);
        assertEquals(Map.of(), store().pageCountsOfUser(user), "nothing to refund: no row appears");

        store().chargePages(user, day, 30, 100);
        store().refundPages(user, day, 10);
        assertEquals(20, store().pagesCharged(user, day));
        store().refundPages(user, day, 20);
        assertEquals(Map.of(), store().pageCountsOfUser(user), "a count back at zero is deleted");
    }

    @Test
    @DisplayName("cancelQueued cancels only the QUEUED row that was read, not a successor of a cancel and reopen")
    default void cancelQueuedNeedsTheSnapshot() {
        DocumentJob snapshot = store().read(created(fresh("conv-"), fresh("root-"), fresh("user-")).id()).orElseThrow();
        assertFalse(store().cancelQueued(snapshot.id(), snapshot.updatedAt().minusSeconds(1), "x"), "another version of the row");
        assertEquals(State.QUEUED, store().read(snapshot.id()).orElseThrow().state());

        assertTrue(store().cancel(snapshot.id(), "first"));
        store().reopen(snapshot.id(), ActingAs.NOBODY, "u2", Instant.now().plusSeconds(5)).orElseThrow();
        // Read back, as the sweeper does: the stored updatedAt is at the backend's
        // precision.
        DocumentJob successor = store().read(snapshot.id()).orElseThrow();
        assertFalse(store().cancelQueued(snapshot.id(), snapshot.updatedAt(), "x"), "the snapshot belongs to the cancelled generation");
        assertEquals(State.QUEUED, store().read(snapshot.id()).orElseThrow().state());

        assertTrue(store().cancelQueued(successor.id(), successor.updatedAt(), "restricted"));
        DocumentJob read = store().read(snapshot.id()).orElseThrow();
        assertEquals(State.CANCELLED, read.state());
        assertEquals("restricted", read.reason());
    }
    @Test
    @DisplayName("cancelClaimed cancels only for the holder of the current claim")
    default void cancelClaimedNeedsTheClaim() {
        DocumentJob job = created(fresh("conv-"), fresh("root-"), fresh("user-"));
        DocumentJob first = store().claim(job.id(), "node-a", Instant.now()).orElseThrow();
        assertFalse(store().cancelClaimed(job.id(), "node-b", first.claims(), "x"), "another instance");
        assertFalse(store().cancelClaimed(job.id(), "node-a", first.claims() + 1, "x"), "another claim");
        assertEquals(State.RUNNING, store().read(job.id()).orElseThrow().state());

        store().requeueStale(Instant.now().plusSeconds(3600), 5);
        DocumentJob second = store().claim(job.id(), "node-a", Instant.now()).orElseThrow();
        assertFalse(store().cancelClaimed(job.id(), "node-a", first.claims(), "x"), "the stalled run's claim is not the current one");
        assertEquals(State.RUNNING, store().read(job.id()).orElseThrow().state());
        assertTrue(store().cancelClaimed(job.id(), "node-a", second.claims(), "x"));
        assertEquals(State.CANCELLED, store().read(job.id()).orElseThrow().state());
    }

    // ------------------------------------------------------------ helpers

    private static <T> List<T> race(int threads, Callable<T> task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return task.call();
                }));
            }
            start.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get(30, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("the jobs of a root can be listed without some stages, filtered before the limit")
    default void findByRootWithoutStages() {
        String root = fresh("root-");
        DocumentJob reading = created(fresh("conv-"), root, "u1");
        store().create(DocumentJob.queued(OwnerScope.CONVERSATION, fresh("conv-"), root,
                List.of(Stage.OUTLINE, Stage.STRUCTURE, Stage.SUMMARY), "newer", ActingAs.NOBODY, null, Instant.now().plusSeconds(60)));

        assertEquals(List.of(reading.id()),
                store().findByRootWithout(root, Set.of(Stage.SUMMARY, Stage.INDEX), 1).stream().map(DocumentJob::id).toList());
        assertEquals(2, store().findByRootWithout(root, Set.of(), 10).size());
    }
}
