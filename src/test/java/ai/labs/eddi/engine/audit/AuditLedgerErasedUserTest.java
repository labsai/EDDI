/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit;

import ai.labs.eddi.datastore.postgres.PostgresText;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.cluster.AuditClusterSupport;
import ai.labs.eddi.engine.cluster.ClusterConfig;
import ai.labs.eddi.engine.cluster.ClusterUnavailableException;
import ai.labs.eddi.engine.cluster.KvKeys;
import ai.labs.eddi.engine.cluster.NatsSharedStateFactory;
import ai.labs.eddi.engine.cluster.events.ClusterEvent;
import ai.labs.eddi.engine.cluster.events.IClusterEventBus;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Field;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * H9b review follow-up: a turn the erasure cancelled keeps running until its
 * LLM or HTTP call returns, then flushes its audit buffer — after the cascade
 * has pseudonymised the stored rows. Those late entries, and entries already
 * queued, must carry the pseudonym too.
 */
class AuditLedgerErasedUserTest {

    private IAuditStore auditStore;
    private AuditLedgerService ledger;

    @BeforeEach
    void setUp() {
        auditStore = mock(IAuditStore.class);
        when(auditStore.maxSequence(anyString())).thenReturn(AuditEntry.UNSEQUENCED);
        when(auditStore.maxSequenceOrNoEntries(anyString())).thenCallRealMethod();
        ledger = AuditLedgerService.createForTesting(auditStore, true, 60, "master-key", new SimpleMeterRegistry());
        ledger.init();
    }

    // ==================== a redelivered gdpr.user-erased event

    /** A clustered ledger on the real cluster support, and what it subscribed. */
    @SuppressWarnings("unchecked")
    private Consumer<ClusterEvent> clusteredErasureHandler() {
        IClusterEventBus bus = mock(IClusterEventBus.class);
        Instance<IClusterEventBus> events = mock(Instance.class);
        when(events.get()).thenReturn(bus);
        Instance<NatsSharedStateFactory> sharedState = mock(Instance.class);
        when(sharedState.get()).thenThrow(new ClusterUnavailableException("no counters in this test"));
        var cluster = new AuditClusterSupport(ClusterConfig.defaults().withMessagingType(ClusterConfig.NATS), sharedState, null, events,
                new SimpleMeterRegistry());
        ledger = new AuditLedgerService(auditStore, true, 60, Optional.of("master-key"), "deadletter.jsonl", false, "default",
                AuditLedgerService.DEFAULT_MAX_QUEUE_SIZE, true, 500, new SimpleMeterRegistry(), cluster, null, new ObjectMapper());
        ledger.init();
        ArgumentCaptor<Consumer<ClusterEvent>> handler = ArgumentCaptor.forClass(Consumer.class);
        verify(bus).subscribeIdempotent(eq(ClusterEvent.GDPR_USER_ERASED), handler.capture());
        return handler.getValue();
    }

    private static ClusterEvent erasureEvent(String id) {
        return new ClusterEvent(ClusterEvent.VERSION, id, ClusterEvent.GDPR_USER_ERASED, "other-node", "boot",
                System.currentTimeMillis(), null, Map.of("userIdHash", KvKeys.sha256("erased-user")));
    }

    /** Until when the ledger rewrites the users other nodes erased, by hash. */
    @SuppressWarnings("unchecked")
    private Map<String, Instant> remoteMarks() throws Exception {
        Field field = AuditLedgerService.class.getDeclaredField("recentlyErasedUserHashes");
        field.setAccessible(true);
        return (Map<String, Instant>) field.get(ledger);
    }

    @Test
    void aRedeliveredErasureEventDoesNotOpenItsWindowAgain() throws Exception {
        var handler = clusteredErasureHandler();
        var event = erasureEvent("event-1");
        handler.accept(event);
        String hash = KvKeys.sha256("erased-user");
        Instant firstEnd = remoteMarks().get(hash);
        // as after the pruning of an expired mark: nothing but the event is left
        remoteMarks().remove(hash);
        while (!Instant.now().plus(AuditLedgerService.ERASED_USER_REWRITE_WINDOW).isAfter(firstEnd)) {
            Thread.onSpinWait();
        }

        handler.accept(event);

        assertEquals(firstEnd, remoteMarks().get(hash));
    }

    @Test
    void aNewErasureAfterTheWindowOpensItAgain() throws Exception {
        var handler = clusteredErasureHandler();
        handler.accept(erasureEvent("event-1"));
        remoteMarks().put(KvKeys.sha256("erased-user"), Instant.now().minusSeconds(1));

        handler.accept(erasureEvent("event-2"));
        ledger.submit(entryFor("erased-user", "late"));

        assertKeyedPseudonym(flushed().getFirst().userId());
    }

    @Test
    void neitherARedeliveryNorAnotherEventShortensALaterWindow() throws Exception {
        var handler = clusteredErasureHandler();
        var event = erasureEvent("event-1");
        handler.accept(event);
        // what a newer erasure opened
        Instant later = Instant.now().plus(AuditLedgerService.ERASED_USER_REWRITE_WINDOW).plusSeconds(600);
        remoteMarks().put(KvKeys.sha256("erased-user"), later);

        handler.accept(event);
        assertEquals(later, remoteMarks().get(KvKeys.sha256("erased-user")));
        handler.accept(erasureEvent("event-2"));
        assertEquals(later, remoteMarks().get(KvKeys.sha256("erased-user")));
    }

    private static AuditEntry entryFor(String userId, String id) {
        return new AuditEntry(id, "conv-1", "agent-1", 1, userId, "production", 0, "taskId", "LlmTask", 0, 1L,
                Map.of("text", "hello"), Map.of("text", "response"), null, null, List.of(), 0.0, Instant.now(), null, null);
    }

    @SuppressWarnings("unchecked")
    private List<AuditEntry> flushed() {
        ledger.flush();
        ArgumentCaptor<List<AuditEntry>> batch = ArgumentCaptor.forClass(List.class);
        verify(auditStore, atLeastOnce()).appendBatch(batch.capture());
        return batch.getAllValues().stream().flatMap(List::stream).toList();
    }

    @Test
    void entriesSubmittedAfterTheErasureCarryThePseudonym() {
        ledger.markUserErased("erased-user");

        ledger.submit(entryFor("erased-user", "late"));
        ledger.submit(entryFor("someone-else", "other"));

        var stored = flushed();
        assertKeyedPseudonym(stored.get(0).userId());
        assertEquals("someone-else", stored.get(1).userId());
    }

    /**
     * The peer's gdpr-stop reply lets the erasing node sweep the stored rows: it
     * must not go out while a batch drained before the mark is still being
     * committed.
     */
    @Test
    void theClusterStopReplyWaitsForABatchThatIsBeingCommitted() throws Exception {
        var committing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(invocation -> {
            committing.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            return null;
        }).when(auditStore).appendBatch(anyList());
        ledger.submit(entryFor("erased-user", "queued"));
        var flusher = new Thread(ledger::flush);
        flusher.start();
        assertTrue(committing.await(10, TimeUnit.SECONDS));

        var replied = new AtomicBoolean();
        var stop = new Thread(() -> {
            ledger.stopInFlightWorkByHash(KvKeys.sha256("erased-user"));
            replied.set(true);
        });
        stop.start();
        // No timing: the stop thread is either blocked on the flush (the fix) or has
        // already finished (the regression), and state polling tells the two apart.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (stop.getState() != Thread.State.BLOCKED && stop.getState() != Thread.State.TERMINATED && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertEquals(Thread.State.BLOCKED, stop.getState(), "the stop thread must be waiting for the batch being written");
        assertFalse(replied.get(), "the reply went out while the batch was still being written");

        release.countDown();
        stop.join(10_000);
        flusher.join(10_000);
        assertTrue(replied.get());
    }

    @Test
    void entriesQueuedBeforeTheErasureArePseudonymisedWhenTheyAreDrained() {
        ledger.submit(entryFor("erased-user", "queued"));

        ledger.markUserErased("erased-user");

        assertKeyedPseudonym(flushed().getFirst().userId());
    }

    /**
     * The rewrite is what IAuditStore.pseudonymizeByUserId does to stored rows, so
     * the v3 signature — which covers the identity token, not the raw id — must
     * still verify.
     */
    @Test
    void theSignatureStillVerifiesAfterTheRewrite() {
        ledger.markUserErased("erased-user");
        ledger.submit(entryFor("erased-user", "late"));

        var stored = flushed().getFirst();

        assertNotNull(stored.hmac());
        assertEquals(AuditVerificationStatus.VALID, ledger.verifyEntry(stored));
    }

    // ==================== a user id the store changes (PostgreSQL, U+0000)

    /** The caller's id; PostgreSQL stores it with U+FFFD in place of U+0000. */
    private static final String NUL_USER = "erased\u0000user";

    private void storeReplacesNul() {
        when(auditStore.storableText()).thenReturn(PostgresText::text);
    }

    private static void assertRedacted(AuditEntry stored) {
        assertTrue(AuditLedgerService.isRedacted(stored), "the erased user's content reached the store: " + stored.input());
        assertNull(stored.output());
    }

    /**
     * The entry is queued with the stored form of the id, the erasure marks the id
     * as the caller has it: the drain-time check must still find it, or the content
     * lands after the erasure's sweep and stays.
     */
    @Test
    void anEntryQueuedUnderAnIdTheStoreChangesIsRedactedWhenDrained() {
        storeReplacesNul();
        ledger.submit(entryFor(NUL_USER, "queued"));

        ledger.markUserErased(NUL_USER);

        var stored = flushed().getFirst();
        assertRedacted(stored);
        assertEquals(ledger.pseudonymOf(NUL_USER), stored.userId(), "the pseudonym the erasure sweeps for");
        assertEquals(AuditVerificationStatus.VALID, ledger.verifyEntry(stored));
    }

    /**
     * A failed flush re-queues the entry: it is checked again on the next drain.
     */
    @Test
    void anEntryRequeuedAfterAFailedFlushIsRedactedWhenTheErasureComesInBetween() {
        storeReplacesNul();
        var outage = new RuntimeException("connection lost", new SQLException("connection lost", "08006"));
        doThrow(outage).doNothing().when(auditStore).appendBatch(anyList());
        doThrow(outage).when(auditStore).appendEntry(any());
        ledger.submit(entryFor(NUL_USER, "queued"));
        ledger.flush();
        assertEquals(1, ledger.getQueueSize(), "precondition: the entry went back into the queue");

        ledger.markUserErased(NUL_USER);

        assertRedacted(flushed().getLast());
    }

    /**
     * Cluster mode: the gdpr-stop of the erasing node names the user by the hash of
     * the id it was asked to erase; the node holding the queued entry only has the
     * stored form.
     */
    @Test
    void anEntryQueuedOnAPeerIsRedactedAfterTheGdprStopForTheCallersId() {
        storeReplacesNul();
        ledger.submit(entryFor(NUL_USER, "queued"));

        ledger.stopInFlightWorkByHash(KvKeys.sha256(NUL_USER));

        assertRedacted(flushed().getFirst());
    }

    @Test
    void theErasureCountsAnEntryRedactedOnDrainUnderTheStoredId() {
        storeReplacesNul();
        ledger.submit(entryFor(NUL_USER, "queued"));

        var result = ledger.eraseUser(NUL_USER);

        assertEquals(1, result.redacted(), "the queued entry is the erasure's own work");
        assertTrue(result.complete());
    }

    /**
     * The GDPR cascade's pseudonymize step derives its pseudonym from the id as
     * given; a re-run of the erasure must still find rows moved under it.
     */
    @Test
    void theSweepStillVisitsThePseudonymOfTheIdAsGiven() {
        storeReplacesNul();
        var moved = entryFor(AuditHmac.pseudonymFor(NUL_USER), "moved");
        when(auditStore.getEntriesByUserId(AuditHmac.pseudonymFor(NUL_USER), 0, AuditLedgerService.REDACTION_PAGE_SIZE))
                .thenReturn(List.of(moved));
        when(auditStore.redactEntry(any(), any())).thenReturn(true);

        var result = ledger.eraseUser(NUL_USER);

        verify(auditStore).redactEntry(argThat(e -> e.id().equals("moved") && AuditLedgerService.isRedacted(e)), any());
        assertEquals(1, result.redacted());
    }

    @Test
    void theErasingNodeAnnouncesTheStoredFormToo() {
        storeReplacesNul();
        IAuditClusterSupport cluster = mock(IAuditClusterSupport.class);
        var clustered = new AuditLedgerService(auditStore, true, 60, Optional.of("master-key"), "deadletter.jsonl", false, "default",
                AuditLedgerService.DEFAULT_MAX_QUEUE_SIZE, true, 500, new SimpleMeterRegistry(), cluster, null, new ObjectMapper());

        clustered.markUserErased(NUL_USER);

        verify(cluster).announceUserErased(NUL_USER);
        verify(cluster).announceUserErased(PostgresText.text(NUL_USER));
    }

    @Test
    void anotherUserIsNotTouched() {
        storeReplacesNul();
        ledger.submit(entryFor("someone\u0000else", "other"));

        ledger.markUserErased(NUL_USER);

        assertEquals("someone\uFFFDelse", flushed().getFirst().userId());
    }

    /**
     * The ledger signs, so the late entry carries the keyed pseudonym the stores
     * write into v5 rows — never the raw id, never the unkeyed hash.
     */
    private static void assertKeyedPseudonym(String userId) {
        assertTrue(userId.startsWith(AuditHmac.KEYED_PSEUDONYM_PREFIX), userId);
        assertNotEquals(AuditHmac.pseudonymFor("erased-user"), userId);
    }
}
