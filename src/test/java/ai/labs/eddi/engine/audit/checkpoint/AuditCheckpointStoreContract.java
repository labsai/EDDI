/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit.checkpoint;

import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.audit.AuditLedgerTestFactory;
import ai.labs.eddi.engine.audit.IAuditStore;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointService.Outcome;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointService.RunResult;
import ai.labs.eddi.engine.audit.checkpoint.CheckpointTestSupport.TestClock;
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpoint;
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpointDelivery;
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpointLeaf;
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpointVerification;
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpointVerification.Result;
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpointVerification.Status;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.audit.model.AuditEntryRef;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the checkpoint store, and the two ledger reads the checkpoints use, must
 * do on every backend. Implemented by one integration test per database, so
 * both run the same assertions against a real server.
 * <p>
 * The last group drives the real {@link AuditCheckpointService} and a real,
 * signing {@link AuditLedgerService} through the backend: write, checkpoint,
 * verify, tamper, erase, and two nodes racing for the same checkpoint.
 */
public interface AuditCheckpointStoreContract {

    Instant T0 = Instant.parse("2026-12-01T00:00:00Z");

    /** The ledger store of this backend, empty. */
    IAuditStore auditStore();

    /** The checkpoint store of this backend, empty. */
    IAuditCheckpointStore checkpointStore();

    /**
     * The ledgers the tests below start keep a writer thread; it goes with the
     * test.
     */
    @AfterEach
    default void stopTheLedgers() {
        AuditLedgerTestFactory.shutdownAll();
    }

    /** The publication (delivery queue) store of this backend, empty. */
    IAuditCheckpointPublicationStore publicationStore();

    /** Overwrites a stored entry's HMAC in the database, as an attacker would. */
    void overwriteHmac(String entryId, String hmac);

    /** Removes a stored entry from the database, as an attacker would. */
    void deleteEntry(String entryId);

    private static AuditCheckpoint checkpoint(long number, String id) {
        return checkpoint(number, id, 2);
    }

    private static AuditCheckpoint checkpoint(long number, String id, int keyVersion) {
        return new AuditCheckpoint(id, number, "ab".repeat(32), 1_000L * number, 1_000L * (number + 1), 3, "cd".repeat(32),
                1_700_000_000_000L + number, keyVersion, "ef".repeat(32), "ML-DSA-87", "c2lnbmF0dXJl".repeat(500), "eddi-audit-checkpoint-v1");
    }

    private static List<AuditCheckpointLeaf> leaves(String checkpointId, String... entryIds) {
        List<AuditCheckpointLeaf> leaves = new ArrayList<>();
        for (int i = 0; i < entryIds.length; i++) {
            leaves.add(new AuditCheckpointLeaf(checkpointId, i, entryIds[i], String.format("%064x", i + 1), i % 2 == 0 ? "aa".repeat(32) : null));
        }
        return leaves;
    }

    private static AuditEntry entry(String conversationId, long sequence, Instant timestamp, String hmac, String agentSignature) {
        return CheckpointTestSupport.entry(conversationId, sequence, timestamp, hmac, agentSignature);
    }

    // === The publication store ===

    @Test
    default void aDeliveryRoundTrips_perSink_andTheLatestIsTheHighestNumber() {
        IAuditCheckpointPublicationStore store = publicationStore();
        assertTrue(store.latest("log").isEmpty());
        assertTrue(store.byNumber("log", 0).isEmpty());

        store.record(new AuditCheckpointDelivery("log", 0, "aa".repeat(32), 1_000L));
        store.record(new AuditCheckpointDelivery("log", 2, "cc".repeat(32), 3_000L));
        store.record(new AuditCheckpointDelivery("log", 1, "bb".repeat(32), 2_000L));
        store.record(new AuditCheckpointDelivery("webhook", 0, "dd".repeat(32), 4_000L));

        assertEquals(new AuditCheckpointDelivery("log", 2, "cc".repeat(32), 3_000L), store.latest("log").orElseThrow());
        assertEquals(new AuditCheckpointDelivery("log", 1, "bb".repeat(32), 2_000L), store.byNumber("log", 1).orElseThrow());
        assertEquals(new AuditCheckpointDelivery("webhook", 0, "dd".repeat(32), 4_000L), store.latest("webhook").orElseThrow());
        assertTrue(store.byNumber("webhook", 1).isEmpty());
        assertTrue(store.latest("other").isEmpty());
    }

    /**
     * A checkpoint deleted and signed again under its number is delivered again.
     */
    @Test
    default void aSecondDeliveryOfANumber_replacesTheFirst() {
        IAuditCheckpointPublicationStore store = publicationStore();
        store.record(new AuditCheckpointDelivery("webhook", 7, "aa".repeat(32), 1_000L));
        store.record(new AuditCheckpointDelivery("webhook", 7, "bb".repeat(32), 2_000L));

        assertEquals(new AuditCheckpointDelivery("webhook", 7, "bb".repeat(32), 2_000L), store.byNumber("webhook", 7).orElseThrow());
        assertEquals(7, store.latest("webhook").orElseThrow().number());
    }

    @Test
    default void deletingAboveANumber_dropsOnlyThatSinksHigherDeliveries() {
        IAuditCheckpointPublicationStore store = publicationStore();
        for (long number = 0; number < 4; number++) {
            store.record(new AuditCheckpointDelivery("log", number, "aa".repeat(32), 1_000L));
        }
        store.record(new AuditCheckpointDelivery("webhook", 3, "bb".repeat(32), 1_000L));

        store.deleteAbove("log", 1);

        assertEquals(1, store.latest("log").orElseThrow().number());
        assertTrue(store.byNumber("log", 2).isEmpty());
        assertEquals(3, store.latest("webhook").orElseThrow().number(), "another sink is untouched");

        store.deleteAbove("log", -1);

        assertTrue(store.latest("log").isEmpty(), "a negative number drops every delivery of the sink");
    }

    // === The checkpoint store ===

    @Test
    default void aCheckpointRoundTrips_withEveryField() {
        IAuditCheckpointStore store = checkpointStore();
        AuditCheckpoint written = checkpoint(0, UUID.randomUUID().toString());

        assertTrue(store.commit(written));

        assertEquals(written, store.byNumber(0).orElseThrow());
        assertEquals(written, store.latest().orElseThrow());
        assertEquals(1, store.count());
        assertTrue(store.byNumber(1).isEmpty());
    }

    @Test
    default void anEmptyStore_hasNoLatest() {
        IAuditCheckpointStore store = checkpointStore();

        assertTrue(store.latest().isEmpty());
        assertEquals(0, store.count());
        assertTrue(store.list(0, 10).isEmpty());
        assertTrue(store.range(0, 10).isEmpty());
        assertTrue(store.coveredEntryIds(List.of("x")).isEmpty());
        assertTrue(store.coveredEntryIds(List.of()).isEmpty());
    }

    @Test
    default void theSecondCommitOfANumber_isRefused_andTheFirstStands() {
        IAuditCheckpointStore store = checkpointStore();
        AuditCheckpoint first = checkpoint(0, "attempt-a");
        AuditCheckpoint second = checkpoint(0, "attempt-b");

        assertTrue(store.commit(first));
        assertFalse(store.commit(second));

        assertEquals("attempt-a", store.byNumber(0).orElseThrow().id());
        assertEquals(1, store.count());
    }

    @Test
    default void listIsNewestFirst_rangeIsOldestFirst_bothPaged() {
        IAuditCheckpointStore store = checkpointStore();
        for (int i = 0; i < 5; i++) {
            assertTrue(store.commit(checkpoint(i, "attempt-" + i)));
        }

        assertEquals(List.of(4L, 3L), store.list(0, 2).stream().map(AuditCheckpoint::number).toList());
        assertEquals(List.of(2L, 1L, 0L), store.list(2, 10).stream().map(AuditCheckpoint::number).toList());
        assertEquals(List.of(2L, 3L), store.range(2, 2).stream().map(AuditCheckpoint::number).toList());
        assertEquals(List.of(0L, 1L, 2L, 3L, 4L), store.range(0, 100).stream().map(AuditCheckpoint::number).toList());
        assertEquals(4, store.latest().orElseThrow().number());
    }

    @Test
    default void leavesComeBackInTreeOrder_inPages_withTheirDigests() {
        IAuditCheckpointStore store = checkpointStore();
        List<AuditCheckpointLeaf> written = leaves("attempt-a", "e0", "e1", "e2", "e3", "e4");
        store.insertLeaves(written);
        store.insertLeaves(leaves("attempt-b", "x0"));

        assertEquals(written, store.leaves("attempt-a", 0, 100));
        assertEquals(written.subList(0, 2), store.leaves("attempt-a", 0, 2));
        assertEquals(written.subList(2, 4), store.leaves("attempt-a", 2, 2));
        assertEquals(written.subList(4, 5), store.leaves("attempt-a", 4, 2));
        assertTrue(store.leaves("attempt-a", 5, 2).isEmpty());
        assertTrue(store.leaves("nobody", 0, 10).isEmpty());
        assertNull(store.leaves("attempt-a", 1, 1).getFirst().signatureDigest());
    }

    @Test
    default void onlyLeavesOfACommittedCheckpointCoverAnEntry() {
        IAuditCheckpointStore store = checkpointStore();
        store.insertLeaves(leaves("committed", "e0", "e1"));
        store.insertLeaves(leaves("abandoned", "e2", "e1"));
        assertTrue(store.coveredEntryIds(List.of("e0", "e1", "e2")).isEmpty(), "nothing is committed yet");

        assertTrue(store.commit(checkpoint(0, "committed")));

        assertEquals(Set.of("e0", "e1"), store.coveredEntryIds(List.of("e0", "e1", "e2", "e3")));
    }

    @Test
    default void deletingLeaves_removesAnAbandonedAttempt_andNeverACommittedOne() {
        IAuditCheckpointStore store = checkpointStore();
        store.insertLeaves(leaves("committed", "e0"));
        store.insertLeaves(leaves("abandoned", "e1"));
        assertTrue(store.commit(checkpoint(0, "committed")));

        store.deleteLeaves("abandoned");
        store.deleteLeaves("committed");

        assertTrue(store.leaves("abandoned", 0, 10).isEmpty());
        assertEquals(1, store.leaves("committed", 0, 10).size());
    }

    /**
     * What someone with database access could plant: a leaf row under a real
     * checkpoint at a position it does not sign, and a checkpoint row outside the
     * chain with leaves of its own.
     */
    @Test
    default void leafRowsNoCheckpointSigns_coverNothing_andAreCounted() {
        IAuditCheckpointStore store = checkpointStore();
        store.insertLeaves(leaves("committed", "e0", "e1", "e2"));
        assertTrue(store.commit(checkpoint(0, "committed")));
        assertEquals(0, store.strayLeafCount("committed", 3));
        assertEquals(0, store.countOutsideChain());

        store.insertLeaves(List.of(new AuditCheckpointLeaf("committed", -1, "below", "aa".repeat(32), null),
                new AuditCheckpointLeaf("committed", 3, "beyond", "bb".repeat(32), null),
                new AuditCheckpointLeaf("committed", 1_000_000, "far-beyond", "cc".repeat(32), null)));
        // a key version no checkpoint of the chain uses, so a lookup that ignores the
        // chain would find this row
        assertTrue(store.commit(checkpoint(-1, "outside-the-chain", 9)));
        store.insertLeaves(leaves("outside-the-chain", "planted"));

        assertEquals(Set.of("e0", "e1", "e2"),
                store.coveredEntryIds(List.of("e0", "e1", "e2", "below", "beyond", "far-beyond", "planted")));
        assertEquals(3, store.strayLeafCount("committed", 3));
        assertEquals(1, store.countOutsideChain());
        assertEquals(Map.of("e0", Set.of(0L), "e1", Set.of(0L), "e2", Set.of(0L)),
                store.coveringCheckpoints(List.of("e0", "e1", "e2", "below", "beyond", "far-beyond", "planted")));
        assertEquals(1, store.count());
        assertEquals(List.of(0L), store.list(0, 10).stream().map(AuditCheckpoint::number).toList());
        assertTrue(store.anySignedWithKeyVersion(9).isEmpty());
        assertEquals(List.of(2), store.signingKeyVersions());
        // The planted rows are invisible to the chain's own reads.
        assertEquals(0, store.latest().orElseThrow().number());
        assertEquals(List.of(0L), store.range(0, 10).stream().map(AuditCheckpoint::number).toList());
        assertEquals(3, store.leaves("committed", 0, 3).size());
    }

    @Test
    default void aCheckpointIsFoundByTheKeyVersionThatSignedIt() {
        IAuditCheckpointStore store = checkpointStore();
        assertTrue(store.anySignedWithKeyVersion(2).isEmpty());
        assertTrue(store.commit(checkpoint(0, "attempt-0")));
        assertTrue(store.commit(checkpoint(1, "attempt-1")));

        assertEquals(1, store.anySignedWithKeyVersion(2).orElseThrow().number());
        assertTrue(store.anySignedWithKeyVersion(1).isEmpty());
    }

    @Test
    default void everyKeyVersionThatSignedIsListed_withoutGaps() {
        IAuditCheckpointStore store = checkpointStore();
        assertEquals(List.of(), store.signingKeyVersions());
        assertTrue(store.commit(checkpoint(0, "attempt-0")));
        assertTrue(store.commit(checkpoint(1, "attempt-1")));

        assertEquals(List.of(2), store.signingKeyVersions());
    }

    @Test
    default void anEntryListedByTwoCheckpoints_namesBoth() {
        IAuditCheckpointStore store = checkpointStore();
        store.insertLeaves(leaves("attempt-0", "shared", "only-0"));
        store.insertLeaves(leaves("attempt-1", "only-1", "shared"));
        assertTrue(store.commit(checkpoint(0, "attempt-0")));
        assertTrue(store.commit(checkpoint(1, "attempt-1")));

        assertEquals(Map.of("shared", Set.of(0L, 1L), "only-0", Set.of(0L), "only-1", Set.of(1L)),
                store.coveringCheckpoints(List.of("shared", "only-0", "only-1", "nowhere")));
    }

    // === The ledger reads ===

    @Test
    default void entryRefsAreReadByTime_halfOpen_oldestFirst_withoutContent() {
        IAuditStore ledger = auditStore();
        AuditEntry before = entry("c1", 0, T0.minusMillis(1), "h-before", null);
        AuditEntry first = entry("c1", 1, T0, "h-first", "v1:sig");
        AuditEntry second = entry(null, AuditEntry.UNSEQUENCED, T0.plusMillis(5), null, null);
        AuditEntry atEnd = entry("c1", 2, T0.plusMillis(10), "h-end", null);
        ledger.appendBatch(List.of(atEnd, second, before, first));

        List<AuditEntryRef> refs = ledger.getEntryRefsByTimeRange(T0, T0.plusMillis(10), 100);

        assertEquals(List.of(AuditEntryRef.of(first), AuditEntryRef.of(second)), refs);
        assertEquals(List.of(AuditEntryRef.of(before)), ledger.getEntryRefsByTimeRange(Instant.EPOCH, T0, 100));
        assertEquals(List.of(first.id()), ledger.getEntryRefsByTimeRange(T0, T0.plusMillis(10), 1).stream().map(AuditEntryRef::id).toList());
        assertTrue(ledger.getEntryRefsByTimeRange(T0.plusSeconds(1), T0.plusSeconds(2), 100).isEmpty());
    }

    @Test
    default void entriesAreReadById_andUnknownIdsAreSimplyAbsent() {
        IAuditStore ledger = auditStore();
        AuditEntry a = entry("c1", 0, T0, "h-a", "v1:sig-a");
        AuditEntry b = entry("c1", 1, T0.plusMillis(1), "h-b", null);
        ledger.appendBatch(List.of(a, b));

        List<AuditEntry> found = ledger.getEntriesByIds(List.of(b.id(), UUID.randomUUID().toString(), "not-a-uuid", a.id()));

        assertEquals(Set.of(a.id(), b.id()), new HashSet<>(found.stream().map(AuditEntry::id).toList()));
        AuditEntry readA = found.stream().filter(e -> e.id().equals(a.id())).findFirst().orElseThrow();
        assertEquals("h-a", readA.hmac());
        assertEquals("v1:sig-a", readA.agentSignature());
        assertEquals(Map.of("input", "hello"), readA.input());
        assertTrue(ledger.getEntriesByIds(List.of()).isEmpty());
        assertTrue(ledger.getEntriesByIds(List.of("not-a-uuid")).isEmpty());
    }

    // === The whole path ===

    /** One "node": a checkpoint service over the shared stores. */
    private AuditCheckpointService node(AuditCheckpointKeys keys, AuditLedgerService ledger, TestClock clock, int maxEntries) {
        return new AuditCheckpointService(auditStore(), checkpointStore(), keys,
                CheckpointTestSupport.settings(Duration.ofMinutes(5), Duration.ofHours(1), maxEntries), ledger, new SimpleMeterRegistry(), clock);
    }

    private static void turn(AuditLedgerService ledger, String conversation, String userId, int step, Instant timestamp) {
        ledger.submit(new AuditEntry(UUID.randomUUID().toString(), conversation, "agent-1", 1, userId, "production", step, "ai.labs.llm", "llm", 0,
                5L, Map.of("input", "my ssn is 123-45-6789"), Map.of("output", "noted"), Map.of("prompt", "p"), null, List.of("reply"), 0.0,
                timestamp, null, null));
    }

    @Test
    default void entriesWrittenByTheLedger_areCheckpointed_andVerifyThroughTheStore() {
        IAuditStore store = auditStore();
        AuditLedgerService ledger = AuditLedgerTestFactory.signing(store, "master-key-for-checkpoint-its");
        for (int i = 0; i < 6; i++) {
            turn(ledger, "conv-a", "alice", i, T0.plusMillis(i * 7L));
        }
        AuditLedgerTestFactory.flush(ledger);
        TestClock clock = new TestClock(T0.plus(Duration.ofHours(1)));
        AuditCheckpointService service = node(CheckpointTestSupport.keys(), ledger, clock, 10_000);

        RunResult result = service.run(null);

        assertEquals(new RunResult(Outcome.CREATED, 1, 6, 0), result);
        AuditCheckpoint stored = checkpointStore().byNumber(0).orElseThrow();
        List<AuditCheckpointLeaf> leaves = checkpointStore().leaves(stored.id(), 0, 100);
        assertEquals(6, leaves.size());
        // The leaf is recomputable from what the database returns for the row.
        for (AuditCheckpointLeaf leaf : leaves) {
            AuditEntry row = store.getEntriesByIds(List.of(leaf.entryId())).getFirst();
            assertEquals(AuditCheckpointFormat.leafHash(row.id(), row.conversationId(), row.sequence(), row.hmac(),
                    AuditCheckpointFormat.signatureDigest(row.agentSignature())), leaf.leafHash());
        }
        AuditCheckpointVerification report = service.verify(0, 10);
        assertTrue(report.allValid(), report.toString());
        Result verdict = report.checkpoints().getFirst();
        assertEquals(6, verdict.intactEntries());
        assertEquals(0, verdict.uncoveredEntries());
        assertEquals(Map.of("VALID", 6L), verdict.ledgerIntegrity());
    }

    @Test
    default void tamperingInTheDatabase_isFound() {
        IAuditStore store = auditStore();
        AuditLedgerService ledger = AuditLedgerTestFactory.signing(store, "master-key-for-checkpoint-its");
        for (int i = 0; i < 4; i++) {
            turn(ledger, "conv-a", "alice", i, T0.plusMillis(i));
        }
        AuditLedgerTestFactory.flush(ledger);
        AuditCheckpointService service = node(CheckpointTestSupport.keys(), ledger, new TestClock(T0.plus(Duration.ofHours(1))), 10_000);
        service.run(null);
        List<AuditCheckpointLeaf> leaves = checkpointStore().leaves(checkpointStore().byNumber(0).orElseThrow().id(), 0, 100);

        overwriteHmac(leaves.get(1).entryId(), "v5:forged:forged");
        deleteEntry(leaves.get(3).entryId());
        // And one written straight into the covered period afterwards.
        AuditEntry backdated = entry("conv-forged", 0, T0.plusMillis(2), "v5:forged:forged", "v1:forged");
        store.appendEntry(backdated);

        Result verdict = service.verify(0, 10).checkpoints().getFirst();

        assertEquals(Status.ENTRIES_CHANGED, verdict.status());
        assertEquals(List.of(leaves.get(1).entryId()), verdict.changedEntryIds());
        assertEquals(List.of(leaves.get(3).entryId()), verdict.missingEntryIds());
        assertEquals(List.of(backdated.id()), verdict.uncoveredEntryIds());
        assertEquals(2, verdict.intactEntries());
    }

    @Test
    default void anErasureAfterTheCheckpoint_isReportedAsRedaction_notAsTampering() {
        IAuditStore store = auditStore();
        AuditLedgerService ledger = AuditLedgerTestFactory.signing(store, "master-key-for-checkpoint-its");
        for (int i = 0; i < 3; i++) {
            turn(ledger, "conv-a", "alice", i, T0.plusMillis(i));
        }
        turn(ledger, "conv-b", "bob", 0, T0.plusMillis(3));
        AuditLedgerTestFactory.flush(ledger);
        AuditCheckpointService service = node(CheckpointTestSupport.keys(), ledger, new TestClock(T0.plus(Duration.ofHours(1))), 10_000);
        service.run(null);

        assertTrue(ledger.eraseUser("alice").complete());

        Result verdict = service.verify(0, 10).checkpoints().getFirst();
        assertEquals(Status.VALID, verdict.status(), verdict.toString());
        assertEquals(3, verdict.redactedEntries());
        assertEquals(1, verdict.intactEntries());
        assertEquals(0, verdict.changedEntries() + verdict.missingEntries() + verdict.uncoveredEntries());
        assertEquals(Map.of("VALID", 4L), verdict.ledgerIntegrity());
    }

    /**
     * Two nodes whose schedule fired at the same moment. Whatever the interleaving,
     * the chain has no fork and no entry is covered twice or left out.
     */
    @Test
    default void twoNodesRunningAtOnce_writeOneChain_coveringEveryEntryOnce() throws Exception {
        IAuditStore store = auditStore();
        AuditLedgerService ledger = AuditLedgerTestFactory.signing(store, "master-key-for-checkpoint-its");
        int total = 60;
        for (int i = 0; i < total; i++) {
            turn(ledger, "conv-" + i % 3, "alice", i, T0.plusMillis(i));
        }
        AuditLedgerTestFactory.flush(ledger);
        // One vault: both nodes sign with the same key pair.
        AuditCheckpointKeys keys = CheckpointTestSupport.keys();
        TestClock clock = new TestClock(T0.plus(Duration.ofHours(1)));
        int rounds = 5;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < rounds; round++) {
                CyclicBarrier start = new CyclicBarrier(2);
                List<Future<RunResult>> runs = new ArrayList<>();
                for (int n = 0; n < 2; n++) {
                    AuditCheckpointService node = node(keys, ledger, clock, 10_000);
                    Callable<RunResult> run = () -> {
                        start.await(10, TimeUnit.SECONDS);
                        return node.run(null);
                    };
                    runs.add(pool.submit(run));
                }
                boolean created = false;
                for (Future<RunResult> run : runs) {
                    // The other node may be IDLE or LOST_RACE: the barrier does not make both read
                    // the same head.
                    created |= run.get(60, TimeUnit.SECONDS).outcome() == Outcome.CREATED;
                }
                assertTrue(created, "round " + round + " committed no checkpoint");
                // The next round has new entries to fight over.
                clock.advance(Duration.ofHours(1));
                for (int i = 0; i < 10; i++) {
                    turn(ledger, "conv-round-" + round, "alice", i, clock.instant().minus(Duration.ofMinutes(30)).plusMillis(i));
                }
                AuditLedgerTestFactory.flush(ledger);
            }
            // A last run on one node picks up whatever the final round left.
            clock.advance(Duration.ofHours(1));
            node(keys, ledger, clock, 10_000).run(null);
        } finally {
            pool.shutdownNow();
        }

        IAuditCheckpointStore checkpoints = checkpointStore();
        List<AuditCheckpoint> chain = checkpoints.range(0, 1_000);
        Set<String> covered = new HashSet<>();
        long leafTotal = 0;
        for (int i = 0; i < chain.size(); i++) {
            assertEquals(i, chain.get(i).number(), "numbers are gap-free");
            for (AuditCheckpointLeaf leaf : checkpoints.leaves(chain.get(i).id(), 0, 10_000)) {
                covered.add(leaf.entryId());
                leafTotal++;
            }
        }
        int written = total + rounds * 10;
        assertEquals(written, covered.size(), "every entry is covered");
        assertEquals(written, leafTotal, "and by one checkpoint only");
        AuditCheckpointVerification report = node(keys, ledger, clock, 10_000).verify(0, 1_000);
        assertTrue(report.allValid(), report.toString());
        assertEquals(chain.size(), report.verified());
        assertEquals(0, report.uncoveredEntries());
    }
}
