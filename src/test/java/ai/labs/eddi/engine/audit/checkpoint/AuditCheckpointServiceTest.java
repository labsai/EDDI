/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit.checkpoint;

import ai.labs.eddi.engine.audit.AuditHmac;
import ai.labs.eddi.engine.audit.AuditKeyring;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.audit.AuditLedgerTestFactory;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointKeys.CheckpointKey;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointService.LeafMatch;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointService.Outcome;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointService.RunResult;
import ai.labs.eddi.engine.audit.checkpoint.CheckpointTestSupport.InMemoryCheckpointStore;
import ai.labs.eddi.engine.audit.checkpoint.CheckpointTestSupport.InMemoryLedger;
import ai.labs.eddi.engine.audit.checkpoint.CheckpointTestSupport.TestClock;
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpoint;
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpointLeaf;
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpointVerification;
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpointVerification.Result;
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpointVerification.Status;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.secrets.ISecretProvider;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.security.KeyPairGenerator;
import java.security.spec.NamedParameterSpec;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static ai.labs.eddi.engine.audit.checkpoint.CheckpointTestSupport.entry;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AuditCheckpointServiceTest {

    private static final Instant T0 = Instant.parse("2026-12-01T00:00:00Z");
    private static final Duration SETTLE = Duration.ofMinutes(5);
    private static final Duration LOOKBACK = Duration.ofHours(1);

    private InMemoryLedger ledger;
    private InMemoryCheckpointStore checkpoints;
    private AuditCheckpointKeys keys;
    private TestClock clock;
    private SimpleMeterRegistry meters;
    private AuditCheckpointService service;

    @BeforeEach
    void setUp() {
        ledger = new InMemoryLedger();
        checkpoints = new InMemoryCheckpointStore();
        keys = CheckpointTestSupport.keys();
        clock = new TestClock(T0.plus(Duration.ofHours(1)));
        meters = new SimpleMeterRegistry();
        service = service(CheckpointTestSupport.settings(SETTLE, LOOKBACK, 10_000), null);
    }

    private AuditCheckpointService service(AuditCheckpointSettings settings, AuditLedgerService ledgerService) {
        return new AuditCheckpointService(ledger, checkpoints, keys, settings, ledgerService, meters, clock);
    }

    /** Adds {@code count} signed entries, one per second from {@code start}. */
    private List<AuditEntry> append(Instant start, int count) {
        List<AuditEntry> added = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            AuditEntry e = entry("conv-" + start.getEpochSecond(), i, start.plusSeconds(i), "v5:key:hmac-" + start.getEpochSecond() + "-" + i,
                    i % 2 == 0 ? "v1:sig-" + i : null);
            ledger.appendEntry(e);
            added.add(e);
        }
        return added;
    }

    private Result verifyOnly() {
        AuditCheckpointVerification report = service.verify(0, 100);
        assertEquals(1, report.verified());
        return report.checkpoints().getFirst();
    }

    private double runs(String outcome) {
        var counter = meters.find(AuditCheckpointService.METRIC_RUNS).tag("outcome", outcome).counter();
        return counter == null ? 0 : counter.count();
    }

    /** A checkpoint properly signed by this deployment's key, with any content. */
    private AuditCheckpoint signed(AuditCheckpoint c) {
        CheckpointKey key = keys.signingKey(1);
        AuditCheckpoint withKey = new AuditCheckpoint(c.id(), c.number(), c.previousHash(), c.fromInclusive(), c.toExclusive(), c.leafCount(),
                c.merkleRoot(), c.createdAt(), key.version(), key.keyId(), c.algorithm(), null, c.format());
        return withKey.withSignature(keys.sign(key, AuditCheckpointFormat.statement(withKey)));
    }

    @Nested
    class Writing {

        @Test
        void switchedOff_writesNothingAndCountsNothing() {
            append(T0, 3);
            AuditCheckpointService off = service(new AuditCheckpointSettings(false, Duration.ofHours(1), SETTLE, LOOKBACK, 100, 1), null);

            assertEquals(Outcome.DISABLED, off.run(null).outcome());

            assertEquals(0, checkpoints.count());
            assertTrue(checkpoints.leafOwners().isEmpty());
            assertEquals(0, runs("disabled"));
        }

        @Test
        void emptyLedger_isIdle_andSignsNoEmptyCheckpoint() {
            RunResult result = service.run(null);

            assertEquals(Outcome.IDLE, result.outcome());
            assertEquals(-1, result.latestNumber());
            assertEquals(0, checkpoints.count());
            assertEquals(1, runs("idle"));
        }

        @Test
        void firstCheckpoint_startsTheChain_coversEveryEntry_inTimestampThenIdOrder() {
            List<AuditEntry> entries = append(T0, 5);
            // Two more in the same millisecond as the first, to pin the tie-break.
            AuditEntry tieA = entry("conv-x", 0, T0, "v5:key:tie-a", null);
            AuditEntry tieB = entry("conv-x", 1, T0, "v5:key:tie-b", null);
            ledger.appendEntry(tieA);
            ledger.appendEntry(tieB);

            RunResult result = service.run(null);

            assertEquals(new RunResult(Outcome.CREATED, 1, 7, 0), result);
            AuditCheckpoint c = checkpoints.byNumber(0).orElseThrow();
            assertEquals(AuditCheckpointFormat.GENESIS_PREVIOUS, c.previousHash());
            assertEquals(0, c.fromInclusive());
            assertEquals(clock.millis() - SETTLE.toMillis(), c.toExclusive());
            assertEquals(clock.millis(), c.createdAt());
            assertEquals(7, c.leafCount());
            assertEquals("ML-DSA-87", c.algorithm());
            assertEquals("eddi-audit-checkpoint-v1", c.format());
            assertEquals(1, c.keyVersion());

            List<AuditCheckpointLeaf> leaves = checkpoints.leaves(c.id(), 0, 100);
            List<String> firstMillisecond = new ArrayList<>(List.of(entries.getFirst().id(), tieA.id(), tieB.id()));
            firstMillisecond.sort(String::compareTo);
            assertEquals(firstMillisecond, leaves.subList(0, 3).stream().map(AuditCheckpointLeaf::entryId).toList());
            assertEquals(entries.subList(1, 5).stream().map(AuditEntry::id).toList(),
                    leaves.subList(3, 7).stream().map(AuditCheckpointLeaf::entryId).toList());
            for (int i = 0; i < leaves.size(); i++) {
                assertEquals(i, leaves.get(i).index());
            }
            assertEquals(AuditCheckpointFormat.merkleRoot(leaves.stream().map(AuditCheckpointLeaf::leafHash).toList()), c.merkleRoot());
        }

        @Test
        void theSignatureIsMlDsa87OverTheStatement_underThePinnedPublicKey() {
            append(T0, 3);
            service.run(null);
            AuditCheckpoint c = checkpoints.byNumber(0).orElseThrow();
            CheckpointKey key = keys.existingKey(1).orElseThrow();

            assertEquals(key.keyId(), c.keyId());
            assertEquals("ML-DSA-87", ((NamedParameterSpec) key.publicKey().getParams()).getName());
            assertTrue(AuditCheckpointKeys.verify(key.publicKey(), AuditCheckpointFormat.statement(c), c.signature()));
            // An ML-DSA-87 signature is 4627 bytes.
            assertEquals(4627, Base64.getDecoder().decode(c.signature()).length);
            AuditCheckpoint altered = new AuditCheckpoint(c.id(), c.number(), c.previousHash(), c.fromInclusive(), c.toExclusive() + 1, c.leafCount(),
                    c.merkleRoot(), c.createdAt(), c.keyVersion(), c.keyId(), c.algorithm(), c.signature(), c.format());
            assertFalse(AuditCheckpointKeys.verify(key.publicKey(), AuditCheckpointFormat.statement(altered), c.signature()));
        }

        @Test
        void aLeafCommitsToTheEntrysIdentityPositionHmacAndAgentSignature() {
            AuditEntry e = append(T0, 1).getFirst();
            service.run(null);
            AuditCheckpointLeaf leaf = checkpoints.leaves(checkpoints.byNumber(0).orElseThrow().id(), 0, 10).getFirst();

            assertEquals(e.id(), leaf.entryId());
            assertEquals(AuditCheckpointFormat.signatureDigest(e.agentSignature()), leaf.signatureDigest());
            assertEquals(AuditCheckpointFormat.leafHash(e.id(), e.conversationId(), e.sequence(), e.hmac(), leaf.signatureDigest()), leaf.leafHash());
        }

        @Test
        void theNextCheckpoint_chainsToThePrevious_andCoversOnlyWhatIsNew() {
            append(T0, 4);
            service.run(null);
            AuditCheckpoint first = checkpoints.byNumber(0).orElseThrow();
            clock.advance(Duration.ofHours(1));
            List<AuditEntry> later = append(T0.plus(Duration.ofMinutes(70)), 3);

            RunResult result = service.run(null);

            assertEquals(new RunResult(Outcome.CREATED, 1, 3, 1), result);
            AuditCheckpoint second = checkpoints.byNumber(1).orElseThrow();
            assertEquals(AuditCheckpointFormat.statementHash(first), second.previousHash());
            assertEquals(first.toExclusive(), second.fromInclusive());
            assertEquals(later.stream().map(AuditEntry::id).toList(),
                    checkpoints.leaves(second.id(), 0, 10).stream().map(AuditCheckpointLeaf::entryId).toList());
            assertTrue(service.verify(0, 10).allValid());
        }

        @Test
        void nothingNew_isIdle_andLeavesTheChainAlone() {
            append(T0, 4);
            service.run(null);
            clock.advance(Duration.ofHours(1));

            assertEquals(new RunResult(Outcome.IDLE, 0, 0, 0), service.run(null));
            assertEquals(1, checkpoints.count());
        }

        @Test
        void entriesInsideTheSettleDelay_waitForTheNextRun() {
            AuditEntry settled = entry("c", 0, Instant.ofEpochMilli(clock.millis()).minus(SETTLE).minusMillis(1), "h1", null);
            AuditEntry atTheEdge = entry("c", 1, Instant.ofEpochMilli(clock.millis()).minus(SETTLE), "h2", null);
            ledger.appendEntry(settled);
            ledger.appendEntry(atTheEdge);

            service.run(null);

            AuditCheckpoint first = checkpoints.byNumber(0).orElseThrow();
            assertEquals(List.of(settled.id()), checkpoints.leaves(first.id(), 0, 10).stream().map(AuditCheckpointLeaf::entryId).toList());
            assertEquals(atTheEdge.timestamp().toEpochMilli(), first.toExclusive(), "the window is half-open: the edge belongs to the next one");

            clock.advance(Duration.ofMinutes(1));
            service.run(null);
            assertEquals(List.of(atTheEdge.id()),
                    checkpoints.leaves(checkpoints.byNumber(1).orElseThrow().id(), 0, 10).stream().map(AuditCheckpointLeaf::entryId).toList());
        }

        @Test
        void aBacklog_isCutIntoSeveralCheckpoints_withNoEntryTwiceOrMissing_andJoinedWindows() {
            int total = 2 * AuditCheckpointService.PAGE + 500;
            clock.set(T0.plus(Duration.ofDays(1)));
            for (int i = 0; i < total; i++) {
                ledger.appendEntry(entry("c", i, T0.plusMillis(i), "h" + i, null));
            }
            AuditCheckpointService small = service(CheckpointTestSupport.settings(SETTLE, LOOKBACK, 1), null);

            RunResult result = small.run(null);

            assertEquals(Outcome.CREATED, result.outcome());
            assertEquals(total, result.entries());
            assertEquals(3, result.checkpoints());
            Set<String> seen = new HashSet<>();
            long expectedFrom = 0;
            for (AuditCheckpoint c : checkpoints.range(0, 10)) {
                assertEquals(expectedFrom, c.fromInclusive());
                expectedFrom = c.toExclusive();
                for (AuditCheckpointLeaf leaf : checkpoints.leaves(c.id(), 0, 10_000)) {
                    assertTrue(seen.add(leaf.entryId()), "an entry is a leaf of one checkpoint only");
                }
            }
            assertEquals(total, seen.size());
            assertEquals(clock.millis() - SETTLE.toMillis(), expectedFrom, "the last window ends at the horizon");
            AuditCheckpointVerification report = service.verify(0, 10);
            assertTrue(report.allValid());
            assertEquals(0, report.uncoveredEntries());
        }

        @Test
        void moreEntriesInOneMillisecondThanAPage_areReadWithALargerPage_notSplit() {
            int total = AuditCheckpointService.PAGE + 500;
            for (int i = 0; i < total; i++) {
                ledger.appendEntry(entry("c", i, T0, "h" + i, null));
            }
            ledger.appendEntry(entry("c", total, T0.plusMillis(1), "after", null));

            RunResult result = service.run(null);

            assertEquals(new RunResult(Outcome.CREATED, 1, total + 1, 0), result);
            List<String> ids = checkpoints.leaves(checkpoints.byNumber(0).orElseThrow().id(), 0, 10_000).stream().map(AuditCheckpointLeaf::entryId)
                    .toList();
            List<String> sameMillisecond = new ArrayList<>(ids.subList(0, total));
            List<String> sorted = new ArrayList<>(sameMillisecond);
            sorted.sort(String::compareTo);
            assertEquals(sorted, sameMillisecond);
        }

        @Test
        void anEntryThatArrivesAfterItsWindowClosed_isCoveredByTheNextCheckpoint() {
            append(T0, 3);
            service.run(null);
            AuditCheckpoint first = checkpoints.byNumber(0).orElseThrow();
            // Lands in the store now, with a timestamp inside the closed window.
            AuditEntry late = entry("conv-late", 0, Instant.ofEpochMilli(first.toExclusive()).minus(Duration.ofMinutes(10)), "late", "v1:late");
            ledger.appendEntry(late);
            assertEquals(1, verifyOnly().uncoveredEntries(), "until then it shows as uncovered");
            clock.advance(Duration.ofMinutes(30));

            RunResult result = service.run(null);

            assertEquals(new RunResult(Outcome.CREATED, 1, 1, 1), result);
            AuditCheckpoint second = checkpoints.byNumber(1).orElseThrow();
            assertEquals(List.of(late.id()), checkpoints.leaves(second.id(), 0, 10).stream().map(AuditCheckpointLeaf::entryId).toList());
            assertEquals(first.toExclusive(), second.fromInclusive());
            AuditCheckpointVerification report = service.verify(0, 10);
            assertTrue(report.allValid());
            assertEquals(0, report.uncoveredEntries());
        }

        @Test
        void anEntryOlderThanTheLookback_staysUncovered_untilARunLooksFurtherBack() {
            append(T0, 3);
            service.run(null);
            AuditCheckpoint first = checkpoints.byNumber(0).orElseThrow();
            AuditEntry old = entry("conv-old", 0, Instant.ofEpochMilli(first.toExclusive()).minus(LOOKBACK).minusSeconds(1), "old", null);
            ledger.appendEntry(old);
            clock.advance(Duration.ofMinutes(30));

            assertEquals(Outcome.IDLE, service.run(null).outcome());
            assertEquals(1, service.verify(0, 10).uncoveredEntries());
            assertEquals(List.of(old.id()), verifyOnly().uncoveredEntryIds());
            assertEquals(Status.VALID, verifyOnly().status(), "the checkpoint never claimed that entry");

            assertEquals(new RunResult(Outcome.CREATED, 1, 1, 1), service.run(Duration.ofDays(2)));
            assertEquals(0, service.verify(0, 10).uncoveredEntries());
        }

        /**
         * The look-back region can hold more late entries than one checkpoint takes.
         * The checkpoints after the first must go on from where it stopped reading, not
         * from the start of the new window.
         */
        @Test
        void aLateBacklogLargerThanOneCheckpoint_isCoveredCompletely_inOneRun() {
            ledger.appendEntry(entry("conv-first", 0, T0.plus(Duration.ofMinutes(50)), "first", null));
            service.run(null);
            AuditCheckpoint first = checkpoints.byNumber(0).orElseThrow();
            int late = 2 * AuditCheckpointService.PAGE + 500;
            for (int i = 0; i < late; i++) {
                ledger.appendEntry(entry("conv-late", i, T0.plus(Duration.ofMinutes(10)).plusMillis(i), "late-" + i, null));
            }
            ledger.appendEntry(entry("conv-new", 0, Instant.ofEpochMilli(first.toExclusive()).plusSeconds(1), "new", null));
            clock.advance(Duration.ofMinutes(1));
            AuditCheckpointService small = service(CheckpointTestSupport.settings(SETTLE, LOOKBACK, 1), null);

            RunResult result = small.run(null);

            assertEquals(Outcome.CREATED, result.outcome());
            assertEquals(late + 1, result.entries(), "every late entry and the new one, in this run");
            assertTrue(result.checkpoints() >= 3, "the backlog needed several checkpoints: " + result);
            AuditCheckpointVerification report = service.verify(0, 100);
            assertTrue(report.allValid(), report.toString());
            assertEquals(0, report.uncoveredEntries());
            assertEquals(Outcome.IDLE, small.run(null).outcome(), "nothing was left for a later run");
        }

        /**
         * A vault restored from before the key was made no longer holds it. A new pair
         * under the same version number would sign checkpoints the pinned key does not
         * verify.
         */
        @Test
        void aKeyVersionThatAlreadySignedIsNeverCreatedAgain() {
            append(T0, 2);
            service.run(null);
            clock.advance(Duration.ofHours(1));
            append(T0.plus(Duration.ofMinutes(70)), 2);
            Map<String, String> restoredVault = new ConcurrentHashMap<>();
            keys = new AuditCheckpointKeys(CheckpointTestSupport.vault(restoredVault));
            AuditCheckpointService afterRestore = service(CheckpointTestSupport.settings(SETTLE, LOOKBACK, 100), null);

            AuditCheckpointKeys.CheckpointKeyException refused = assertThrows(AuditCheckpointKeys.CheckpointKeyException.class,
                    () -> afterRestore.run(null));

            assertTrue(refused.getMessage().contains("holds no key of that version"), refused.getMessage());
            assertTrue(restoredVault.isEmpty(), "no key was created");
            assertEquals(1, checkpoints.count());
            assertEquals(1, runs("failed"));
            assertThrows(AuditCheckpointKeys.CheckpointKeyException.class, afterRestore::signingKey);
        }

        /**
         * Two valid ML-DSA-87 keys that are not a pair would sign checkpoints nobody
         * can verify.
         */
        @Test
        void aVaultRecordWhoseHalvesAreNotAPair_isRefused() throws Exception {
            Map<String, String> vaultValues = new ConcurrentHashMap<>();
            new AuditCheckpointKeys(CheckpointTestSupport.vault(vaultValues)).signingKey(1);
            String recordKey = vaultValues.keySet().iterator().next();
            String[] parts = vaultValues.get(recordKey).split(":");
            KeyPairGenerator generator = KeyPairGenerator.getInstance("ML-DSA-87");
            String foreignPublic = Base64.getEncoder().encodeToString(generator.generateKeyPair().getPublic().getEncoded());
            vaultValues.put(recordKey, parts[0] + ":" + parts[1] + ":" + foreignPublic);

            AuditCheckpointKeys.CheckpointKeyException refused = assertThrows(AuditCheckpointKeys.CheckpointKeyException.class,
                    () -> new AuditCheckpointKeys(CheckpointTestSupport.vault(vaultValues)).signingKey(1));

            assertTrue(refused.getMessage().contains("matching key pair"), refused.getMessage());
        }

        /**
         * {@code Duration.toMillis()} throws for the largest durations; settings are
         * pulled back to a usable bound.
         */
        @Test
        void aPeriodTooLongForMilliseconds_isPulledBack() {
            Duration huge = Duration.ofSeconds(10_000_000_000_000_000L);
            AuditCheckpointSettings settings = new AuditCheckpointSettings(true, huge, huge, huge, 100, 1);

            assertEquals(AuditCheckpointSettings.MAX_DURATION, settings.interval());
            assertEquals(AuditCheckpointSettings.MAX_DURATION, settings.settleDelay());
            assertEquals(AuditCheckpointSettings.MAX_DURATION, settings.lookback());
            assertTrue(settings.interval().toMillis() > 0);
        }

        /**
         * A warm node must not sign from its decoded cache once the vault record is
         * gone: a cold node refuses the same run.
         */
        @Test
        void aKeyTheVaultNoLongerHolds_isNotSignedWithFromTheCache() {
            Map<String, String> vaultValues = new ConcurrentHashMap<>();
            keys = new AuditCheckpointKeys(CheckpointTestSupport.vault(vaultValues));
            AuditCheckpointService warm = service(CheckpointTestSupport.settings(SETTLE, LOOKBACK, 100), null);
            append(T0, 2);
            assertEquals(Outcome.CREATED, warm.run(null).outcome());
            assertFalse(vaultValues.isEmpty(), "the first run pinned the key");
            clock.advance(Duration.ofHours(1));
            append(T0.plus(Duration.ofMinutes(70)), 2);
            vaultValues.clear();

            AuditCheckpointKeys.CheckpointKeyException refused = assertThrows(AuditCheckpointKeys.CheckpointKeyException.class,
                    () -> warm.run(null));

            assertTrue(refused.getMessage().contains("holds no key of that version"), refused.getMessage());
            assertTrue(vaultValues.isEmpty(), "no replacement key was created");
            assertEquals(1, checkpoints.count());
        }

        /**
         * The head was signed with version 1. After a vault restore that dropped it, a
         * warm node's cache must not let it extend the chain: a cold one refuses.
         */
        @Test
        void aHeadWhoseKeyTheVaultNoLongerHolds_isNotExtendedFromTheCache() {
            Map<String, String> vaultValues = new ConcurrentHashMap<>();
            keys = new AuditCheckpointKeys(CheckpointTestSupport.vault(vaultValues));
            AuditCheckpointService warm = service(CheckpointTestSupport.settings(SETTLE, LOOKBACK, 100), null);
            append(T0, 2);
            assertEquals(Outcome.CREATED, warm.run(null).outcome());
            keys.signingKey(2);
            vaultValues.keySet().removeIf(name -> name.endsWith("1"));
            AuditCheckpointService rotated = service(new AuditCheckpointSettings(true, Duration.ofHours(1), SETTLE, LOOKBACK, 100, 2), null);
            clock.advance(Duration.ofHours(1));
            append(T0.plus(Duration.ofMinutes(70)), 2);

            assertThrows(IllegalStateException.class, () -> rotated.run(null));

            assertEquals(1, checkpoints.count());
        }

        @Test
        void anotherKeyUnderAVersionThatAlreadySigned_isRefusedToo() {
            append(T0, 2);
            service.run(null);
            clock.advance(Duration.ofHours(1));
            append(T0.plus(Duration.ofMinutes(70)), 2);
            keys = CheckpointTestSupport.keys();
            keys.signingKey(1);
            AuditCheckpointService withForeignKey = service(CheckpointTestSupport.settings(SETTLE, LOOKBACK, 100), null);

            AuditCheckpointKeys.CheckpointKeyException refused = assertThrows(AuditCheckpointKeys.CheckpointKeyException.class,
                    () -> withForeignKey.run(null));

            assertTrue(refused.getMessage().contains("holds another key under it"), refused.getMessage());
            assertEquals(1, checkpoints.count());
        }

        @Test
        void anUnusedKeyVersionIsCreatedOnFirstUse_evenWhenOtherVersionsHaveSigned() {
            append(T0, 2);
            service.run(null);
            AuditCheckpointService rotated = service(new AuditCheckpointSettings(true, Duration.ofHours(1), SETTLE, LOOKBACK, 100, 2), null);

            assertEquals(2, rotated.signingKey().version());
        }

        /** A row someone wrote into the store as the next checkpoint. */
        private AuditCheckpoint forgedAfter(AuditCheckpoint head, long to, long created) {
            return new AuditCheckpoint("forged", head.number() + 1, AuditCheckpointFormat.statementHash(head), head.toExclusive(), to, 1,
                    "88".repeat(32), created, 1, head.keyId(), "ML-DSA-87", Base64.getEncoder().encodeToString(new byte[4627]),
                    "eddi-audit-checkpoint-v1");
        }

        private double lastCreatedGauge() {
            return meters.find(AuditCheckpointService.METRIC_LAST_CREATED).gauge().value();
        }

        /**
         * Without a check of the newest row, a forged one whose window ends far in the
         * future made every run find nothing to do: idle, no failure, no fire log, and
         * a gauge that looked fresh.
         */
        @Test
        void aForgedNewestRowClaimingTheFuture_failsTheRun_insteadOfSilencingIt() {
            append(T0, 2);
            service.run(null);
            AuditCheckpoint head = checkpoints.byNumber(0).orElseThrow();
            double gaugeBefore = lastCreatedGauge();
            long farFuture = T0.plus(Duration.ofDays(3650)).toEpochMilli();
            checkpoints.tamper(forgedAfter(head, farFuture, farFuture));
            clock.advance(Duration.ofHours(1));
            append(T0.plus(Duration.ofMinutes(70)), 2);

            IllegalStateException refused = assertThrows(IllegalStateException.class, () -> service.run(null));

            assertTrue(refused.getMessage().contains("Audit checkpoint 1, the newest row in the checkpoint store, does not verify"),
                    refused.getMessage());
            assertTrue(refused.getMessage().contains("SIGNATURE_INVALID"), refused.getMessage());
            assertEquals(1, runs("failed"));
            assertEquals(0, runs("idle"));
            assertEquals(gaugeBefore, lastCreatedGauge(), "the gauge never shows a row that was not verified");
            assertEquals(2, checkpoints.count(), "nothing was chained onto the forged row");
            // Once the row is gone, the next run covers what waited.
            checkpoints.remove(1);
            assertEquals(new RunResult(Outcome.CREATED, 1, 2, 1), service.run(null));
        }

        /**
         * The other use of a forged newest row: a plausible window and leaf rows of its
         * own, so the real key would sign the next checkpoint onto it and its leaves
         * would pass for coverage.
         */
        @Test
        void aForgedNewestRowWithLeaves_isNotChainedOnto_andItsLeavesCoverNothing() {
            append(T0, 2);
            service.run(null);
            AuditCheckpoint head = checkpoints.byNumber(0).orElseThrow();
            clock.advance(Duration.ofHours(1));
            List<AuditEntry> hidden = append(T0.plus(Duration.ofMinutes(70)), 1);
            checkpoints.tamper(forgedAfter(head, clock.millis() - SETTLE.toMillis() - 1000, clock.millis() - 1000));
            checkpoints.insertLeaves(List.of(new AuditCheckpointLeaf("forged", 0, hidden.getFirst().id(), "99".repeat(32), null)));

            assertThrows(IllegalStateException.class, () -> service.run(null));

            assertEquals(2, checkpoints.count());
            List<Result> results = service.verify(0, 10).checkpoints();
            assertEquals(List.of(Status.VALID, Status.SIGNATURE_INVALID), results.stream().map(Result::status).toList());
            assertEquals(0, results.get(1).uncoveredEntries(), "a row that is no checkpoint has no window to scan");
            // Removed, the entry it claimed is covered for real.
            checkpoints.remove(1);
            assertEquals(new RunResult(Outcome.CREATED, 1, 1, 1), service.run(null));
            assertEquals(List.of(hidden.getFirst().id()),
                    checkpoints.leaves(checkpoints.byNumber(1).orElseThrow().id(), 0, 10).stream().map(AuditCheckpointLeaf::entryId).toList());
        }

        /**
         * A row in the middle of the chain that someone replaced, keeping its leaves:
         * the entries it lists are not covered by anything that verifies.
         */
        @Test
        void leavesUnderACheckpointRowThatDoesNotVerify_coverNothing() {
            List<AuditEntry> first = append(T0, 2);
            service.run(null);
            clock.advance(Duration.ofHours(1));
            append(T0.plus(Duration.ofMinutes(70)), 2);
            service.run(null);
            AuditCheckpoint replaced = checkpoints.byNumber(0).orElseThrow();
            checkpoints.tamper(replaced.withSignature(Base64.getEncoder().encodeToString(new byte[4627])));
            clock.advance(Duration.ofMinutes(10));

            RunResult result = service.run(Duration.ofDays(1));

            assertEquals(new RunResult(Outcome.CREATED, 1, 2, 2), result);
            assertEquals(first.stream().map(AuditEntry::id).toList(),
                    checkpoints.leaves(checkpoints.byNumber(2).orElseThrow().id(), 0, 10).stream().map(AuditCheckpointLeaf::entryId).toList());
        }

        /**
         * The signed root binds each leaf's hash, not the entry id stored next to it.
         * Someone who can write to the database points a real leaf at an entry they
         * want to keep out of every checkpoint; the root still verifies. The leaf does
         * not recompute from that entry, so it covers neither it nor the entry it was
         * taken from, and the next run signs both.
         */
        @Test
        void aSignedLeafRepointedAtAnotherEntry_coversNeither_andTheNextRunSignsBoth() {
            List<AuditEntry> first = append(T0, 3);
            service.run(null);
            AuditCheckpoint signedFirst = checkpoints.byNumber(0).orElseThrow();
            AuditEntry hidden = entry("conv-hidden", 0, T0.plusSeconds(10), "v5:key:hidden", null);
            ledger.appendEntry(hidden);
            AuditCheckpointLeaf leaf = checkpoints.leaves(signedFirst.id(), 0, 10).get(1);
            checkpoints.tamperLeaf(signedFirst.id(), 1,
                    new AuditCheckpointLeaf(leaf.checkpointId(), leaf.index(), hidden.id(), leaf.leafHash(), leaf.signatureDigest()));
            clock.advance(Duration.ofMinutes(10));

            RunResult result = service.run(null);

            assertEquals(new RunResult(Outcome.CREATED, 1, 2, 1), result);
            assertEquals(List.of(first.get(1).id(), hidden.id()),
                    checkpoints.leaves(checkpoints.byNumber(1).orElseThrow().id(), 0, 10).stream().map(AuditCheckpointLeaf::entryId).toList());
            // The earlier checkpoint keeps saying what happened to it.
            assertEquals(Status.ENTRIES_CHANGED, service.verify(0, 1).checkpoints().getFirst().status());
        }

        /**
         * A run keeps the signed leaves of only a few checkpoints at once. A look-back
         * that reaches more checkpoints than that reads the dropped ones again: every
         * entry still counts as covered and nothing is signed twice.
         */
        @Test
        void aLookBackOverMoreCheckpointsThanTheCacheHolds_findsEverythingCovered() {
            int checkpointCount = AuditCheckpointService.SIGNED_LEAVES_HELD + 3;
            service = service(CheckpointTestSupport.settings(SETTLE, Duration.ofDays(1), 10_000), null);
            // One entry and one checkpoint per run; every run looks back over all of them.
            for (int i = 0; i < checkpointCount; i++) {
                ledger.appendEntry(entry("conv-cache", i, clock.instant().minus(SETTLE).minusSeconds(30), "v5:key:cache-" + i, null));
                assertEquals(1, service.run(null).checkpoints(), "run " + i);
                clock.advance(Duration.ofMinutes(1));
            }
            clock.advance(Duration.ofMinutes(10));

            assertEquals(Outcome.IDLE, service.run(null).outcome());
            assertEquals(0, service.verify(0, 100).uncoveredEntries());
        }

        /**
         * Leaf rows that no longer hash to the signed root are not the signed leaves:
         * none of them covers anything, and a run whose look-back reaches the entries
         * signs them again.
         */
        @Test
        void leavesThatNoLongerHashToTheSignedRoot_coverNothing() {
            List<AuditEntry> first = append(T0, 3);
            service.run(null);
            AuditCheckpoint signedFirst = checkpoints.byNumber(0).orElseThrow();
            AuditCheckpointLeaf leaf = checkpoints.leaves(signedFirst.id(), 0, 10).get(2);
            checkpoints.tamperLeaf(signedFirst.id(), 2,
                    new AuditCheckpointLeaf(leaf.checkpointId(), leaf.index(), leaf.entryId(), "33".repeat(32), leaf.signatureDigest()));
            clock.advance(Duration.ofMinutes(10));

            assertEquals(new RunResult(Outcome.CREATED, 1, 3, 1), service.run(null));
            assertEquals(first.stream().map(AuditEntry::id).toList(),
                    checkpoints.leaves(checkpoints.byNumber(1).orElseThrow().id(), 0, 10).stream().map(AuditCheckpointLeaf::entryId).toList());
        }

        /**
         * A row beyond the signed count is bound by nothing: it does not cover the
         * entry it names, and it does not take coverage away from the signed leaves.
         */
        @Test
        void aLeafRowBeyondTheSignedCount_coversNothing_andTheSignedLeavesStillCover() {
            append(T0, 3);
            service.run(null);
            AuditCheckpoint signedFirst = checkpoints.byNumber(0).orElseThrow();
            AuditEntry hidden = entry("conv-hidden", 0, T0.plusSeconds(10), "v5:key:hidden", null);
            ledger.appendEntry(hidden);
            String hiddenLeaf = AuditCheckpointFormat.leafHash(hidden.id(), hidden.conversationId(), hidden.sequence(), hidden.hmac(),
                    AuditCheckpointFormat.signatureDigest(null));
            checkpoints.insertLeaves(List.of(new AuditCheckpointLeaf(signedFirst.id(), 3, hidden.id(), hiddenLeaf, null)));
            clock.advance(Duration.ofMinutes(10));

            assertEquals(new RunResult(Outcome.CREATED, 1, 1, 1), service.run(null));
            assertEquals(List.of(hidden.id()),
                    checkpoints.leaves(checkpoints.byNumber(1).orElseThrow().id(), 0, 10).stream().map(AuditCheckpointLeaf::entryId).toList());
        }

        /**
         * No attacker needed: a node whose clock runs ahead signs a valid checkpoint
         * with a window that ends in this node's future.
         */
        @Test
        void aValidNewestCheckpointFromANodeWhoseClockRunsAhead_failsTheRun() {
            append(T0, 2);
            service.run(null);
            AuditCheckpoint head = checkpoints.byNumber(0).orElseThrow();
            long theirHorizon = clock.millis() - SETTLE.toMillis() + Duration.ofHours(8).toMillis();
            checkpoints.tamper(signed(new AuditCheckpoint("ahead", 1, AuditCheckpointFormat.statementHash(head), head.toExclusive(), theirHorizon, 0,
                    AuditCheckpointFormat.merkleRoot(List.of()), clock.millis() + Duration.ofHours(8).toMillis(), 1, null, "ML-DSA-87", null,
                    "eddi-audit-checkpoint-v1")));
            append(Instant.ofEpochMilli(clock.millis()).minus(Duration.ofMinutes(20)), 1);
            clock.advance(Duration.ofMinutes(30));

            IllegalStateException refused = assertThrows(IllegalStateException.class, () -> service.run(null));

            assertTrue(refused.getMessage().contains("ahead of where this node's clock puts the end of a window"), refused.getMessage());
            assertEquals(1, runs("failed"));
            assertEquals(2, checkpoints.count());
        }

        @Test
        void aNewestCheckpointWithinTheClockTolerance_isContinued() {
            append(T0, 2);
            service.run(null);
            AuditCheckpoint head = checkpoints.byNumber(0).orElseThrow();
            long slightlyAhead = clock.millis() - SETTLE.toMillis() + AuditCheckpointService.HEAD_CLOCK_TOLERANCE.toMillis();
            AuditCheckpoint theirs = signed(new AuditCheckpoint("slightly-ahead", 1, AuditCheckpointFormat.statementHash(head), head.toExclusive(),
                    slightlyAhead, 0, AuditCheckpointFormat.merkleRoot(List.of()), clock.millis(), 1, null, "ML-DSA-87", null,
                    "eddi-audit-checkpoint-v1"));
            checkpoints.tamper(theirs);
            // Exactly at the tolerance: accepted, and there is nothing to cover yet.
            assertEquals(Outcome.IDLE, service.run(null).outcome());
            clock.advance(Duration.ofHours(1));
            append(Instant.ofEpochMilli(slightlyAhead).plusSeconds(60), 1);

            RunResult result = service.run(null);

            assertEquals(new RunResult(Outcome.CREATED, 1, 1, 2), result);
            assertEquals(AuditCheckpointFormat.statementHash(theirs), checkpoints.byNumber(2).orElseThrow().previousHash());
        }

        /**
         * A commit that throws may still have landed. Its leaves must stay: removing
         * them would leave a committed checkpoint without the leaves its root needs.
         */
        @Test
        void aCommitThatThrowsAfterLanding_keepsItsLeaves_andTheCheckpointVerifies() {
            append(T0, 3);
            checkpoints.failAfterCommit = true;

            assertThrows(IllegalStateException.class, () -> service.run(null));

            assertEquals(1, runs("failed"));
            AuditCheckpoint landed = checkpoints.byNumber(0).orElseThrow();
            assertEquals(3, checkpoints.leaves(landed.id(), 0, 10).size());
            assertTrue(service.verify(0, 10).allValid());
            assertEquals(Outcome.IDLE, service.run(null).outcome(), "and the next run continues after it");
        }

        @Test
        void whenAnotherNodeCommitsTheSameNumberFirst_thisAttemptIsDiscarded_andTheNextRunCoversTheEntries() {
            List<AuditEntry> entries = append(T0, 3);
            // The other node's checkpoint 0: a properly signed one over nothing of ours.
            AuditCheckpoint theirs = signed(new AuditCheckpoint("their-attempt", 0, AuditCheckpointFormat.GENESIS_PREVIOUS, 0, 1, 1,
                    AuditCheckpointFormat.merkleRoot(List.of("11".repeat(32))), clock.millis(), 1, null, "ML-DSA-87", null,
                    "eddi-audit-checkpoint-v1"));
            checkpoints.beforeCommit = () -> assertTrue(checkpoints.commit(theirs));

            RunResult lost = service.run(null);

            assertEquals(new RunResult(Outcome.LOST_RACE, 0, 0, 0), lost);
            assertEquals(1, checkpoints.count());
            assertEquals("their-attempt", checkpoints.byNumber(0).orElseThrow().id(), "the first writer's checkpoint stands");
            assertTrue(checkpoints.leafOwners().isEmpty(), "the loser removes its leaves");
            assertEquals(1, runs("lost_race"));

            RunResult next = service.run(null);

            assertEquals(new RunResult(Outcome.CREATED, 1, 3, 1), next);
            AuditCheckpoint ours = checkpoints.byNumber(1).orElseThrow();
            assertEquals(AuditCheckpointFormat.statementHash(theirs), ours.previousHash());
            assertEquals(entries.stream().map(AuditEntry::id).toList(),
                    checkpoints.leaves(ours.id(), 0, 10).stream().map(AuditCheckpointLeaf::entryId).toList());
        }

        @Test
        void leavesOfAnAttemptThatNeverCommitted_coverNothing() {
            AuditEntry e = append(T0, 1).getFirst();
            checkpoints.insertLeaves(List.of(new AuditCheckpointLeaf("crashed-attempt", 0, e.id(), "22".repeat(32), null)));

            RunResult result = service.run(null);

            assertEquals(new RunResult(Outcome.CREATED, 1, 1, 0), result);
            assertEquals(0, service.verify(0, 10).uncoveredEntries());
        }

        @Test
        void aSecondRunOnTheSameNodeWhileOneIsWriting_isRefused() {
            append(T0, 2);
            List<RunResult> inner = new ArrayList<>();
            checkpoints.beforeCommit = () -> inner.add(service.run(null));

            assertEquals(Outcome.CREATED, service.run(null).outcome());

            assertEquals(List.of(new RunResult(Outcome.BUSY, 0, 0, -1)), inner);
            assertEquals(1, checkpoints.count());
        }

        @Test
        @SuppressWarnings("unchecked")
        void withoutAVault_theRunFails_isCounted_andWritesNothing() {
            append(T0, 2);
            Instance<ISecretProvider> noVault = mock(Instance.class);
            when(noVault.isUnsatisfied()).thenReturn(true);
            keys = new AuditCheckpointKeys(noVault);
            AuditCheckpointService failing = service(CheckpointTestSupport.settings(SETTLE, LOOKBACK, 100), null);

            assertThrows(AuditCheckpointKeys.CheckpointKeyException.class, () -> failing.run(null));

            assertEquals(1, runs("failed"));
            assertEquals(0, checkpoints.count());
            assertTrue(checkpoints.leafOwners().isEmpty());
            assertEquals(2, ledger.rows().size(), "the ledger is not touched");
            // And the node is not left "busy".
            assertThrows(AuditCheckpointKeys.CheckpointKeyException.class, () -> failing.run(null));
        }

        @Test
        void runsAndEntriesAreCounted() {
            append(T0, 4);
            service.run(null);

            assertEquals(1, runs("created"));
            assertEquals(4, meters.find(AuditCheckpointService.METRIC_ENTRIES).counter().count());
            assertEquals(1, meters.find(AuditCheckpointService.METRIC_DURATION).timer().count());
            assertEquals(clock.millis() / 1000, meters.find(AuditCheckpointService.METRIC_LAST_CREATED).gauge().value());
        }

        @Test
        void aNewKeyVersion_signsNewCheckpoints_andOldOnesStillVerify() {
            append(T0, 2);
            service.run(null);
            clock.advance(Duration.ofHours(1));
            append(T0.plus(Duration.ofMinutes(70)), 2);
            AuditCheckpointService rotated = service(new AuditCheckpointSettings(true, Duration.ofHours(1), SETTLE, LOOKBACK, 100, 2), null);

            rotated.run(null);

            AuditCheckpoint first = checkpoints.byNumber(0).orElseThrow();
            AuditCheckpoint second = checkpoints.byNumber(1).orElseThrow();
            assertEquals(1, first.keyVersion());
            assertEquals(2, second.keyVersion());
            assertNotEquals(first.keyId(), second.keyId());
            assertTrue(rotated.verify(0, 10).allValid());
        }
    }

    @Nested
    class Verifying {

        private List<AuditEntry> entries;
        private AuditCheckpoint checkpoint;

        @BeforeEach
        void checkpointOverFiveEntries() {
            entries = append(T0, 5);
            service.run(null);
            checkpoint = checkpoints.byNumber(0).orElseThrow();
        }

        @Test
        void anUntouchedLedger_isValid() {
            AuditCheckpointVerification report = service.verify(0, 10);

            assertTrue(report.allValid());
            assertEquals(1, report.totalCheckpoints());
            Result result = report.checkpoints().getFirst();
            assertEquals(Status.VALID, result.status());
            assertNull(result.detail());
            assertEquals(5, result.intactEntries());
            assertEquals(0, result.redactedEntries() + result.missingEntries() + result.changedEntries() + result.uncoveredEntries());
            assertTrue(result.ledgerIntegrity().isEmpty(), "no ledger key in this test");
        }

        @Test
        void anAlteredHmac_isAChangedEntry() {
            AuditEntry victim = entries.get(2);
            ledger.tamper(victim.withHmac("v5:key:forged"));

            Result result = verifyOnly();

            assertEquals(Status.ENTRIES_CHANGED, result.status());
            assertEquals(1, result.changedEntries());
            assertEquals(4, result.intactEntries());
            assertEquals(List.of(victim.id()), result.changedEntryIds());
            assertEquals(0, result.uncoveredEntries(), "a changed entry is reported as changed, not also as one nobody covered");
            assertEquals(List.of(), result.uncoveredEntryIds());
            assertFalse(service.verify(0, 10).allValid());
        }

        @Test
        void anAlteredRemovedOrAddedAgentSignature_isAChangedEntry() {
            ledger.tamper(entries.get(0).withAgentSignature("v1:forged"));
            ledger.tamper(entries.get(2).withAgentSignature(null));
            ledger.tamper(entries.get(1).withAgentSignature("v1:added-later"));

            Result result = verifyOnly();

            assertEquals(Status.ENTRIES_CHANGED, result.status());
            assertEquals(3, result.changedEntries());
        }

        @Test
        void reorderedEntries_areChangedEntries() {
            AuditEntry a = entries.get(1);
            AuditEntry b = entries.get(3);
            ledger.tamper(a.withSequence(b.sequence()));
            ledger.tamper(b.withSequence(a.sequence()));

            Result result = verifyOnly();

            assertEquals(Status.ENTRIES_CHANGED, result.status());
            assertEquals(2, result.changedEntries());
            assertEquals(Set.of(a.id(), b.id()), new HashSet<>(result.changedEntryIds()));
        }

        @Test
        void anEntryMovedToAnotherConversation_isAChangedEntry() {
            AuditEntry e = entries.get(4);
            ledger.tamper(new AuditEntry(e.id(), "another-conversation", e.agentId(), e.agentVersion(), e.userId(), e.environment(), e.stepIndex(),
                    e.taskId(), e.taskType(), e.taskIndex(), e.durationMs(), e.input(), e.output(), e.llmDetail(), e.toolCalls(), e.actions(),
                    e.cost(), e.timestamp(), e.hmac(), e.agentSignature(), e.sequence()));

            assertEquals(1, verifyOnly().changedEntries());
        }

        @Test
        void aDeletedEntry_isMissing_andNamed() {
            ledger.delete(entries.get(3).id());

            Result result = verifyOnly();

            assertEquals(Status.ENTRIES_CHANGED, result.status());
            assertEquals(1, result.missingEntries());
            assertEquals(4, result.intactEntries());
            assertEquals(List.of(entries.get(3).id()), result.missingEntryIds());
        }

        @Test
        void aBackdatedEntry_isUncovered_andDoesNotInvalidateTheCheckpoint() {
            AuditEntry backdated = entry("conv-forged", 0, T0.plusSeconds(2), "v5:key:forged", "v1:forged-with-a-broken-ed25519");
            ledger.appendEntry(backdated);

            Result result = verifyOnly();

            assertEquals(Status.VALID, result.status());
            assertEquals(1, result.uncoveredEntries());
            assertEquals(List.of(backdated.id()), result.uncoveredEntryIds());
            assertEquals(5, result.intactEntries());
        }

        /**
         * Someone who can write to the database hides a back-dated entry by adding a
         * leaf row for it under a real checkpoint, at a position that checkpoint does
         * not sign.
         */
        @Test
        void aLeafRowAtAPositionTheCheckpointDoesNotSign_coversNothing_andIsFlagged() {
            AuditEntry backdated = entry("conv-forged", 0, T0.plusSeconds(2), "v5:key:forged", "v1:forged");
            ledger.appendEntry(backdated);
            checkpoints.insertLeaves(List.of(new AuditCheckpointLeaf(checkpoint.id(), -1, backdated.id(), "66".repeat(32), null)));

            Result result = verifyOnly();

            assertEquals(1, result.uncoveredEntries(), "the planted row does not cover the entry");
            assertEquals(List.of(backdated.id()), result.uncoveredEntryIds());
            assertEquals(Status.ROOT_MISMATCH, result.status());
            assertEquals("1 leaf row(s) are stored at positions the checkpoint does not sign", result.detail());
            assertEquals(5, result.intactEntries(), "the signed leaves are still checked");
            assertFalse(service.verify(0, 10).allValid());
        }

        @Test
        void aLeafRowBeyondTheSignedCount_coversNothing() {
            AuditEntry backdated = entry("conv-forged", 0, T0.plusSeconds(2), "v5:key:forged", null);
            ledger.appendEntry(backdated);
            checkpoints.insertLeaves(List.of(new AuditCheckpointLeaf(checkpoint.id(), 5, backdated.id(), "66".repeat(32), null)));

            Result result = verifyOnly();

            assertEquals(1, result.uncoveredEntries());
            assertEquals(Status.ROOT_MISMATCH, result.status());
        }

        @Test
        void aStrayLeafRowDoesNotHideAMissingSignedEntry() {
            AuditEntry backdated = entry("conv-forged", 0, T0.plusSeconds(2), "v5:key:forged", null);
            ledger.appendEntry(backdated);
            checkpoints.insertLeaves(List.of(new AuditCheckpointLeaf(checkpoint.id(), 5, backdated.id(), "66".repeat(32), null)));
            ledger.delete(entries.get(3).id());

            Result result = verifyOnly();

            assertEquals(Status.ROOT_MISMATCH, result.status());
            assertEquals(1, result.missingEntries(), "the signed leaves are still checked");
            assertEquals(List.of(entries.get(3).id()), result.missingEntryIds());
            assertEquals(4, result.intactEntries());
        }

        /**
         * The same with a whole checkpoint row: verification starts at number 0, so a
         * row numbered below it would never be looked at.
         */
        @Test
        void aCheckpointRowOutsideTheChain_coversNothing_andIsFlagged() {
            AuditEntry backdated = entry("conv-forged", 0, T0.plusSeconds(2), "v5:key:forged", "v1:forged");
            ledger.appendEntry(backdated);
            checkpoints.tamper(new AuditCheckpoint("planted", -1, AuditCheckpointFormat.GENESIS_PREVIOUS, 0, 1, 1, "77".repeat(32), clock.millis(),
                    1, checkpoint.keyId(), "ML-DSA-87", "c2ln", "eddi-audit-checkpoint-v1"));
            checkpoints.insertLeaves(List.of(new AuditCheckpointLeaf("planted", 0, backdated.id(), "66".repeat(32), null)));

            AuditCheckpointVerification report = service.verify(-5, 10);

            assertEquals(1, report.strayCheckpointRows());
            assertFalse(report.allValid());
            assertEquals(1, report.verified(), "the planted row is not a checkpoint of the chain");
            Result result = report.checkpoints().getFirst();
            assertEquals(Status.VALID, result.status(), "the real checkpoint is untouched");
            assertEquals(List.of(backdated.id()), result.uncoveredEntryIds());
            // And the next run covers the entry for real instead of believing the row.
            clock.advance(Duration.ofMinutes(10));
            assertEquals(new RunResult(Outcome.CREATED, 1, 1, 1), service.run(null));
        }

        @Test
        void anAlteredSignedField_failsTheSignature() {
            checkpoints.tamper(new AuditCheckpoint(checkpoint.id(), 0, checkpoint.previousHash(), 0, checkpoint.toExclusive() + 1,
                    checkpoint.leafCount(), checkpoint.merkleRoot(), checkpoint.createdAt(), 1, checkpoint.keyId(), checkpoint.algorithm(),
                    checkpoint.signature(), checkpoint.format()));

            Result result = verifyOnly();

            assertEquals(Status.SIGNATURE_INVALID, result.status());
            assertFalse(service.verify(0, 10).allValid());
        }

        @Test
        void aBackdatedCreationTime_failsTheSignature() {
            checkpoints.tamper(new AuditCheckpoint(checkpoint.id(), 0, checkpoint.previousHash(), 0, checkpoint.toExclusive(), checkpoint.leafCount(),
                    checkpoint.merkleRoot(), checkpoint.createdAt() - 86_400_000L, 1, checkpoint.keyId(), checkpoint.algorithm(),
                    checkpoint.signature(), checkpoint.format()));

            assertEquals(Status.SIGNATURE_INVALID, verifyOnly().status());
        }

        @Test
        void aSignatureFromAnotherKey_isInvalid_evenWhenTheCheckpointNamesThatKeysId() {
            AuditCheckpointKeys foreign = CheckpointTestSupport.keys();
            CheckpointKey theirs = foreign.signingKey(1);
            AuditCheckpoint forged = new AuditCheckpoint(checkpoint.id(), 0, checkpoint.previousHash(), 0, checkpoint.toExclusive(),
                    checkpoint.leafCount(), checkpoint.merkleRoot(), checkpoint.createdAt(), 1, theirs.keyId(), checkpoint.algorithm(), null,
                    checkpoint.format());
            checkpoints.tamper(forged.withSignature(foreign.sign(theirs, AuditCheckpointFormat.statement(forged))));

            Result result = verifyOnly();

            assertEquals(Status.SIGNATURE_INVALID, result.status());
            assertTrue(result.detail().contains("key id"), result.detail());
        }

        @Test
        void aSignatureFromAnotherKey_underOurKeyId_isInvalid() {
            AuditCheckpointKeys foreign = CheckpointTestSupport.keys();
            checkpoints.tamper(checkpoint.withSignature(foreign.sign(foreign.signingKey(1), AuditCheckpointFormat.statement(checkpoint))));

            assertEquals(Status.SIGNATURE_INVALID, verifyOnly().status());
        }

        @Test
        void garbageInPlaceOfTheSignature_isInvalid() {
            checkpoints.tamper(checkpoint.withSignature("not base64 !!"));
            assertEquals(Status.SIGNATURE_INVALID, verifyOnly().status());
            checkpoints.tamper(checkpoint.withSignature(null));
            assertEquals(Status.SIGNATURE_INVALID, verifyOnly().status());
        }

        @Test
        void anUnknownFormatOrAMalformedField_isInvalid() {
            checkpoints.tamper(new AuditCheckpoint(checkpoint.id(), 0, checkpoint.previousHash(), 0, checkpoint.toExclusive(), checkpoint.leafCount(),
                    checkpoint.merkleRoot(), checkpoint.createdAt(), 1, checkpoint.keyId(), checkpoint.algorithm(), checkpoint.signature(),
                    "eddi-audit-checkpoint-v9"));
            assertEquals(Status.SIGNATURE_INVALID, verifyOnly().status());

            checkpoints.tamper(new AuditCheckpoint(checkpoint.id(), 0, checkpoint.previousHash(), 0, checkpoint.toExclusive(), checkpoint.leafCount(),
                    "zz", checkpoint.createdAt(), 1, checkpoint.keyId(), checkpoint.algorithm(), checkpoint.signature(), checkpoint.format()));
            assertEquals(Status.SIGNATURE_INVALID, verifyOnly().status());
        }

        @Test
        void aKeyVersionTheVaultDoesNotHold_cannotBeChecked() {
            checkpoints.tamper(new AuditCheckpoint(checkpoint.id(), 0, checkpoint.previousHash(), 0, checkpoint.toExclusive(), checkpoint.leafCount(),
                    checkpoint.merkleRoot(), checkpoint.createdAt(), 7, checkpoint.keyId(), checkpoint.algorithm(), checkpoint.signature(),
                    checkpoint.format()));

            assertEquals(Status.KEY_UNAVAILABLE, verifyOnly().status());
        }

        @Test
        void aLeafWithoutAHash_failsTheRoot_insteadOfAbortingTheVerification() {
            AuditCheckpointLeaf leaf = checkpoints.leaves(checkpoint.id(), 0, 10).get(1);
            checkpoints.tamperLeaf(checkpoint.id(), 1,
                    new AuditCheckpointLeaf(leaf.checkpointId(), leaf.index(), leaf.entryId(), null, leaf.signatureDigest()));

            Result result = verifyOnly();

            assertEquals(Status.ROOT_MISMATCH, result.status());
            assertEquals(0, result.intactEntries());
        }

        @Test
        void anAlteredLeafHash_failsTheRoot() {
            AuditCheckpointLeaf leaf = checkpoints.leaves(checkpoint.id(), 0, 10).get(2);
            checkpoints.tamperLeaf(checkpoint.id(), 2,
                    new AuditCheckpointLeaf(leaf.checkpointId(), leaf.index(), leaf.entryId(), "33".repeat(32), leaf.signatureDigest()));

            Result result = verifyOnly();

            assertEquals(Status.ROOT_MISMATCH, result.status());
            assertEquals(0, result.intactEntries(), "entries are not judged against leaves that are not the signed ones");
        }

        @Test
        void aRemovedLeaf_failsTheRoot_andTheReportSaysHowManyAreLeft() {
            checkpoints.removeLeaf(checkpoint.id(), 4);

            Result result = verifyOnly();

            assertEquals(Status.ROOT_MISMATCH, result.status());
            assertEquals("The checkpoint signs 5 leaves, the store holds 4", result.detail());
        }

        @Test
        void anAddedLeaf_failsTheRoot_andTheReportSaysThereAreMore() {
            checkpoints.insertLeaves(List.of(new AuditCheckpointLeaf(checkpoint.id(), 5, entries.get(0).id(), "44".repeat(32), null),
                    new AuditCheckpointLeaf(checkpoint.id(), 6, entries.get(1).id(), "55".repeat(32), null)));

            Result result = verifyOnly();

            assertEquals(Status.ROOT_MISMATCH, result.status());
            assertEquals("The checkpoint signs 5 leaves, the store holds more", result.detail());
        }

        @Test
        void aLeafPointedAtAnotherEntry_isCaughtAsAChangedEntry() {
            AuditCheckpointLeaf leaf = checkpoints.leaves(checkpoint.id(), 0, 10).get(1);
            checkpoints.tamperLeaf(checkpoint.id(), 1,
                    new AuditCheckpointLeaf(leaf.checkpointId(), leaf.index(), entries.get(3).id(), leaf.leafHash(), leaf.signatureDigest()));

            Result result = verifyOnly();

            assertEquals(Status.ENTRIES_CHANGED, result.status());
            assertEquals(1, result.changedEntries());
        }
    }

    @Nested
    class Chain {

        @BeforeEach
        void threeCheckpoints() {
            for (int i = 0; i < 3; i++) {
                append(T0.plus(Duration.ofHours(i)), 2);
                clock.set(T0.plus(Duration.ofHours(i + 1)));
                service.run(null);
            }
            assertEquals(3, checkpoints.count());
            assertTrue(service.verify(0, 10).allValid());
        }

        @Test
        void aRemovedCheckpoint_breaksTheChainAtItsSuccessor() {
            checkpoints.remove(1);

            AuditCheckpointVerification report = service.verify(0, 10);

            assertFalse(report.allValid());
            assertEquals(List.of(Status.VALID, Status.CHAIN_BROKEN), report.checkpoints().stream().map(Result::status).toList());
            assertTrue(report.checkpoints().get(1).detail().contains("Checkpoint 1 is missing"));
        }

        @Test
        void aCallStopsAtItsLeafBudget_andSaysWhereToContinue() {
            service.verifyLeafBudget = 3;

            AuditCheckpointVerification first = service.verify(0, 10);

            assertEquals(1, first.verified(), "two leaves fit, four do not");
            assertTrue(first.truncated());
            assertEquals(1L, first.nextFrom());
            assertTrue(first.allValid());

            service.verifyLeafBudget = 4;
            AuditCheckpointVerification rest = service.verify(first.nextFrom(), 10);

            assertEquals(List.of(1L, 2L), rest.checkpoints().stream().map(Result::number).toList());
            assertFalse(rest.truncated());
            assertNull(rest.nextFrom(), "the chain was verified to its end");
        }

        @Test
        void aForgedLeafCount_isNotChargedToTheBudget_andDoesNotStopTheCall() {
            AuditCheckpoint second = checkpoints.byNumber(1).orElseThrow();
            checkpoints.tamper(new AuditCheckpoint(second.id(), 1, second.previousHash(), second.fromInclusive(), second.toExclusive(), 1_000_000L,
                    second.merkleRoot(), second.createdAt(), 1, second.keyId(), second.algorithm(), second.signature(), second.format()));
            service.verifyLeafBudget = 4;

            AuditCheckpointVerification report = service.verify(0, 10);

            assertEquals(3, report.verified());
            assertFalse(report.truncated());
            assertEquals(Status.SIGNATURE_INVALID, report.checkpoints().get(1).status());
        }

        @Test
        void oneCheckpointIsAlwaysVerified_howeverLarge() {
            service.verifyLeafBudget = 1;

            AuditCheckpointVerification report = service.verify(1, 10);

            assertEquals(List.of(1L), report.checkpoints().stream().map(Result::number).toList());
            assertTrue(report.truncated());
            assertEquals(2L, report.nextFrom());
        }

        @Test
        void aCallCutShortByItsLimit_alsoSaysWhereToContinue() {
            AuditCheckpointVerification report = service.verify(0, 2);

            assertEquals(2, report.verified());
            assertFalse(report.truncated());
            assertEquals(2L, report.nextFrom());
            assertNull(service.verify(5, 2).nextFrom(), "nothing was verified, so there is nothing to continue from");
        }

        @Test
        void verifyingFromTheMiddle_stillChecksTheLinkToThePredecessor() {
            assertEquals(List.of(Status.VALID), service.verify(2, 1).checkpoints().stream().map(Result::status).toList());
            checkpoints.remove(1);
            assertEquals(List.of(Status.CHAIN_BROKEN), service.verify(2, 1).checkpoints().stream().map(Result::status).toList());
        }

        @Test
        void aProperlySignedCheckpointThatDoesNotContinueItsPredecessor_breaksTheChain() {
            AuditCheckpoint second = checkpoints.byNumber(1).orElseThrow();
            checkpoints.tamper(signed(new AuditCheckpoint(second.id(), 1, "ab".repeat(32), second.fromInclusive(), second.toExclusive(),
                    second.leafCount(), second.merkleRoot(), second.createdAt(), 1, null, second.algorithm(), null, second.format())));

            List<Result> results = service.verify(0, 10).checkpoints();

            assertEquals(Status.CHAIN_BROKEN, results.get(1).status());
            assertEquals(Status.CHAIN_BROKEN, results.get(2).status(), "the successor no longer names the statement that is stored");
        }

        @Test
        void aProperlySignedCheckpointWhoseWindowLeavesAGap_breaksTheChain() {
            AuditCheckpoint first = checkpoints.byNumber(0).orElseThrow();
            AuditCheckpoint second = checkpoints.byNumber(1).orElseThrow();
            checkpoints.tamper(signed(new AuditCheckpoint(second.id(), 1, AuditCheckpointFormat.statementHash(first), second.fromInclusive() + 1,
                    second.toExclusive(), second.leafCount(), second.merkleRoot(), second.createdAt(), 1, null, second.algorithm(), null,
                    second.format())));

            Result result = service.verify(1, 1).checkpoints().getFirst();

            assertEquals(Status.CHAIN_BROKEN, result.status());
            assertTrue(result.detail().contains("window"), result.detail());
        }

        @Test
        void aProperlySignedFirstCheckpointThatDoesNotStartTheChain_breaksIt() {
            AuditCheckpoint first = checkpoints.byNumber(0).orElseThrow();
            checkpoints.tamper(signed(new AuditCheckpoint(first.id(), 0, "ab".repeat(32), 0, first.toExclusive(), first.leafCount(),
                    first.merkleRoot(), first.createdAt(), 1, null, first.algorithm(), null, first.format())));
            assertEquals(Status.CHAIN_BROKEN, service.verify(0, 1).checkpoints().getFirst().status());

            checkpoints.tamper(signed(new AuditCheckpoint(first.id(), 0, AuditCheckpointFormat.GENESIS_PREVIOUS, 5, first.toExclusive(),
                    first.leafCount(), first.merkleRoot(), first.createdAt(), 1, null, first.algorithm(), null, first.format())));
            assertEquals(Status.CHAIN_BROKEN, service.verify(0, 1).checkpoints().getFirst().status());
        }

        @Test
        void aProperlySignedCheckpointWhoseWindowRunsBackwards_breaksTheChain() {
            AuditCheckpoint first = checkpoints.byNumber(0).orElseThrow();
            AuditCheckpoint second = checkpoints.byNumber(1).orElseThrow();
            checkpoints.tamper(signed(new AuditCheckpoint(second.id(), 1, AuditCheckpointFormat.statementHash(first), second.fromInclusive(),
                    second.fromInclusive() - 1, second.leafCount(), second.merkleRoot(), second.createdAt(), 1, null, second.algorithm(), null,
                    second.format())));

            assertEquals(Status.CHAIN_BROKEN, service.verify(1, 1).checkpoints().getFirst().status());
        }
    }

    @Nested
    class Erasure {

        private static final String USER = "alice";
        private static final String MASTER_KEY = "master-key-for-checkpoint-tests";
        private AuditLedgerService ledgerService;

        @BeforeEach
        void aSigningLedger() {
            ledgerService = AuditLedgerTestFactory.signing(ledger, MASTER_KEY);
            service = service(CheckpointTestSupport.settings(SETTLE, LOOKBACK, 10_000), ledgerService);
        }

        @AfterEach
        void stopTheLedger() {
            AuditLedgerTestFactory.shutdown(ledgerService);
        }

        private void turn(String userId, int step) {
            ledgerService.submit(new AuditEntry(UUID.randomUUID().toString(), "conv-erasure", "agent-1", 1, userId, "production", step,
                    "ai.labs.llm", "llm", 0, 5L, Map.of("input", "my ssn is 123-45-6789"), Map.of("output", "noted"), Map.of("prompt", "p"),
                    null, List.of("reply"), 0.0, T0.plusSeconds(step), null, null));
        }

        @Test
        void aRealErasureAfterTheCheckpoint_leavesItValid_andIsReportedAsRedaction() {
            for (int i = 0; i < 4; i++) {
                turn(USER, i);
            }
            turn("bob", 4);
            AuditLedgerTestFactory.flush(ledgerService);
            service.run(null);
            Map<String, String> hmacBefore = new LinkedHashMap<>();
            ledger.rows().forEach(row -> hmacBefore.put(row.id(), row.hmac()));

            assertTrue(ledgerService.eraseUser(USER).complete());

            long resigned = ledger.rows().stream().filter(row -> !row.hmac().equals(hmacBefore.get(row.id()))).count();
            assertEquals(4, resigned, "precondition: the erasure re-signed alice's rows");
            Result result = verifyOnly();
            assertEquals(Status.VALID, result.status());
            assertEquals(4, result.redactedEntries());
            assertEquals(1, result.intactEntries());
            assertEquals(0, result.changedEntries() + result.missingEntries());
            assertEquals(Map.of("VALID", 5L), result.ledgerIntegrity(), "the redacted rows verify under the ledger's key as well");
        }

        /**
         * Coverage recomputes each leaf from the row. An erased row no longer gives its
         * leaf from its own HMAC, only through its marker; it must still count as
         * covered, or every run whose look-back reaches it would sign it again.
         */
        @Test
        void anErasedEntry_staysCovered_andIsNotSignedAgain() {
            for (int i = 0; i < 3; i++) {
                turn(USER, i);
            }
            AuditLedgerTestFactory.flush(ledgerService);
            service.run(null);
            assertTrue(ledgerService.eraseUser(USER).complete());
            clock.advance(Duration.ofMinutes(10));

            assertEquals(Outcome.IDLE, service.run(null).outcome());
            assertEquals(0, verifyOnly().uncoveredEntries());
            assertEquals(3, verifyOnly().redactedEntries());
        }

        @Test
        void anErasureBeforeTheCheckpoint_isJustAnIntactEntry() {
            turn(USER, 0);
            AuditLedgerTestFactory.flush(ledgerService);
            assertTrue(ledgerService.eraseUser(USER).complete());

            service.run(null);

            Result result = verifyOnly();
            assertEquals(Status.VALID, result.status());
            assertEquals(1, result.intactEntries());
            assertEquals(0, result.redactedEntries());
        }

        @Test
        void contentAlteredUnderAForgedRedactionMarker_isCaughtByTheLedgersOwnCheck() {
            turn(USER, 0);
            AuditLedgerTestFactory.flush(ledgerService);
            service.run(null);
            AuditEntry row = ledger.rows().getFirst();
            // Someone with database access but without the HMAC key rewrites the row as
            // "redacted", naming the true original HMAC.
            ledger.tamper(row.withPayload(Map.of(AuditLedgerService.REDACTION_MARKER_KEY, Map.of("originalHmac", row.hmac())), null, null, null)
                    .withHmac("v5:forged:forged"));

            Result result = verifyOnly();

            assertEquals(1, result.redactedEntries(), "the marker leads back to the leaf");
            assertFalse(result.ledgerIntegrity().containsKey("VALID"), "but the row does not verify under the ledger's key: " + result);
            assertEquals(Status.LEDGER_CHECK_FAILED, result.status());
            assertEquals(1, result.ledgerFailedEntries());
            assertEquals(List.of(row.id()), result.ledgerFailedEntryIds());
            assertFalse(service.verify(0, 10).allValid());
        }

        /**
         * A real erasure reseals the row with a new HMAC, so an erasure-shaped row that
         * names an original HMAC and carries none of its own was rewritten by someone
         * without the key. It must not pass as an erasure.
         */
        @Test
        void anErasureShapedRowWithNoHmac_isALedgerFailure() {
            turn(USER, 0);
            AuditLedgerTestFactory.flush(ledgerService);
            service.run(null);
            AuditEntry row = ledger.rows().getFirst();
            ledger.tamper(row.withPayload(Map.of(AuditLedgerService.REDACTION_MARKER_KEY, Map.of("originalHmac", row.hmac())), null, null, null)
                    .withHmac(null));

            Result result = verifyOnly();

            assertEquals(1, result.redactedEntries(), "the marker leads back to the leaf");
            assertEquals(Status.LEDGER_CHECK_FAILED, result.status());
            assertEquals(1, result.ledgerFailedEntries());
            assertEquals(List.of(row.id()), result.ledgerFailedEntryIds());
        }

        /**
         * The leaf binds the HMAC, not the content. Content rewritten under the
         * untouched HMAC and signature leaves every leaf intact.
         */
        @Test
        void contentRewrittenUnderAnUntouchedHmac_isNotValid_andTheEntryIsNamed() {
            turn(USER, 0);
            turn(USER, 1);
            AuditLedgerTestFactory.flush(ledgerService);
            service.run(null);
            AuditEntry row = ledger.rows().getFirst();
            ledger.tamper(row.withPayload(Map.of("input", "something else entirely"), row.output(), row.llmDetail(), row.toolCalls()));

            Result result = verifyOnly();

            assertEquals(2, result.intactEntries(), "every leaf still matches");
            assertEquals(0, result.changedEntries());
            assertEquals(Status.LEDGER_CHECK_FAILED, result.status());
            assertEquals(1, result.ledgerFailedEntries());
            assertEquals(List.of(row.id()), result.ledgerFailedEntryIds());
            assertTrue(result.detail().contains("fail the ledger's own check"), result.detail());
        }

        /**
         * A marker written by hand whose originalHmac is the row's own HMAC: the row
         * looks redacted, and its leaf is intact because the HMAC never changed.
         */
        @Test
        void aPlantedRedactionMarkerOverAnUntouchedHmac_isNotValid() {
            turn(USER, 0);
            AuditLedgerTestFactory.flush(ledgerService);
            service.run(null);
            AuditEntry row = ledger.rows().getFirst();
            ledger.tamper(row.withPayload(Map.of(AuditLedgerService.REDACTION_MARKER_KEY, Map.of("originalHmac", row.hmac())), null, null, null));

            Result result = verifyOnly();

            assertEquals(1, result.intactEntries());
            assertEquals(Status.LEDGER_CHECK_FAILED, result.status());
            assertEquals(List.of(row.id()), result.ledgerFailedEntryIds());
        }

        /**
         * The case only a holder of the ledger's HMAC key can produce: the content is
         * replaced, a marker naming the true original HMAC is added, and the row is
         * re-signed, so it verifies under the ledger's key. It is not the shape an
         * erasure leaves, so it is a changed entry.
         */
        @Test
        void contentReplacedAndResignedWithTheLedgersKey_underAMarker_isAChangedEntry() {
            turn(USER, 0);
            AuditLedgerTestFactory.flush(ledgerService);
            service.run(null);
            AuditEntry row = ledger.rows().getFirst();
            AuditEntry rewritten = row.withPayload(
                    Map.of(AuditLedgerService.REDACTION_MARKER_KEY, Map.of("originalHmac", row.hmac()), "input", "what the attacker wants read"),
                    Map.of("output", "and its answer"), null, null);
            ledger.tamper(rewritten.withHmac(AuditHmac.computeHmac(rewritten, AuditKeyring.fromMasterKey(MASTER_KEY).signingKey())));

            Result result = verifyOnly();

            assertEquals(Map.of("VALID", 1L), result.ledgerIntegrity(), "precondition: the forged row verifies under the ledger's key");
            assertEquals(Status.ENTRIES_CHANGED, result.status());
            assertEquals(List.of(row.id()), result.changedEntryIds());
            assertEquals(0, result.redactedEntries());
        }

        @Test
        void aRowThatFailsBothWays_isReportedAsChanged_once() {
            turn(USER, 0);
            AuditLedgerTestFactory.flush(ledgerService);
            service.run(null);
            AuditEntry row = ledger.rows().getFirst();
            ledger.tamper(row.withHmac("v5:forged:forged"));

            Result result = verifyOnly();

            assertEquals(Status.ENTRIES_CHANGED, result.status());
            assertEquals(1, result.changedEntries());
            assertEquals(0, result.ledgerFailedEntries());
        }
    }

    @Nested
    class MatchingALeaf {

        private final AuditEntry original = entry("conv-1", 3, T0, "v5:key:original-hmac", "v1:original-signature");
        private final AuditCheckpointLeaf leaf = new AuditCheckpointLeaf("cp", 0, original.id(),
                AuditCheckpointFormat.leafHash(original.id(), "conv-1", 3, "v5:key:original-hmac",
                        AuditCheckpointFormat.signatureDigest("v1:original-signature")),
                AuditCheckpointFormat.signatureDigest("v1:original-signature"));

        private AuditEntry redacted(String originalHmac, String newHmac, String newSignature) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("reason", "GDPR Art. 17 erasure");
            if (originalHmac != null) {
                details.put("originalHmac", originalHmac);
            }
            return original.withPayload(Map.of(AuditLedgerService.REDACTION_MARKER_KEY, details), null, null, null).withHmac(newHmac)
                    .withAgentSignature(newSignature);
        }

        @Test
        void theUntouchedRow_isIntact() {
            assertEquals(LeafMatch.INTACT, AuditCheckpointService.matchLeaf(leaf, original));
        }

        @Test
        void pseudonymisingTheUser_doesNotChangeTheLeaf() {
            assertEquals(LeafMatch.INTACT, AuditCheckpointService.matchLeaf(leaf, original.withUserId("pseudonym-1234")));
        }

        @Test
        void aRedactedRow_resignedByTheAgent_matchesThroughTheMarkerAndTheKeptDigest() {
            assertEquals(LeafMatch.REDACTED, AuditCheckpointService.matchLeaf(leaf, redacted("v5:key:original-hmac", "v5:key:new", "v1:new-sig")));
        }

        @Test
        void aRedactedRow_whoseSignatureWasDropped_matchesToo() {
            assertEquals(LeafMatch.REDACTED, AuditCheckpointService.matchLeaf(leaf, redacted("v5:key:original-hmac", "v5:key:new", null)));
        }

        @Test
        void aRedactedRow_thatKeptItsHmacBecauseItDidNotVerify_isIntact() {
            assertEquals(LeafMatch.INTACT,
                    AuditCheckpointService.matchLeaf(leaf, redacted("v5:key:original-hmac", "v5:key:original-hmac", "v1:original-signature")));
        }

        @Test
        void aMarkerNamingAnotherHmac_isAChange() {
            assertEquals(LeafMatch.CHANGED, AuditCheckpointService.matchLeaf(leaf, redacted("v5:key:some-other", "v5:key:new", "v1:new-sig")));
        }

        @Test
        void aMarkerWithoutAnOriginalHmac_isAChange() {
            assertEquals(LeafMatch.CHANGED, AuditCheckpointService.matchLeaf(leaf, redacted(null, "v5:key:new", "v1:new-sig")));
        }

        @Test
        void aChangedHmacWithoutAMarker_isAChange_whateverTheRowSaysElsewhere() {
            AuditEntry noMarker = original.withPayload(Map.of("originalHmac", "v5:key:original-hmac"), null, null, null).withHmac("v5:key:new");
            assertEquals(LeafMatch.CHANGED, AuditCheckpointService.matchLeaf(leaf, noMarker));
        }

        @Test
        void aRedactedRowMovedToAnotherPosition_isAChange() {
            assertEquals(LeafMatch.CHANGED,
                    AuditCheckpointService.matchLeaf(leaf, redacted("v5:key:original-hmac", "v5:key:new", null).withSequence(4)));
        }

        /**
         * A redaction leaves nothing but the marker. A marker next to content is not a
         * redaction, whatever it says.
         */
        @Test
        void aMarkerNextToOtherContent_isAChange_notARedaction() {
            Map<String, Object> marker = Map.of("originalHmac", "v5:key:original-hmac");
            AuditEntry extraInput = original
                    .withPayload(Map.of(AuditLedgerService.REDACTION_MARKER_KEY, marker, "note", "rewritten by hand"), null, null, null)
                    .withHmac("v5:key:new").withAgentSignature(null);
            AuditEntry withOutput = original
                    .withPayload(Map.of(AuditLedgerService.REDACTION_MARKER_KEY, marker), Map.of("output", "rewritten by hand"), null, null)
                    .withHmac("v5:key:new").withAgentSignature(null);
            AuditEntry withLlmDetail = original
                    .withPayload(Map.of(AuditLedgerService.REDACTION_MARKER_KEY, marker), null, Map.of("prompt", "rewritten"), null)
                    .withHmac("v5:key:new").withAgentSignature(null);
            AuditEntry withToolCalls = original
                    .withPayload(Map.of(AuditLedgerService.REDACTION_MARKER_KEY, marker), null, null, Map.of("tool", "rewritten"))
                    .withHmac("v5:key:new").withAgentSignature(null);
            AuditEntry emptyMaps = original.withPayload(Map.of(AuditLedgerService.REDACTION_MARKER_KEY, marker), Map.of(), Map.of(), Map.of())
                    .withHmac("v5:key:new").withAgentSignature(null);

            assertEquals(LeafMatch.CHANGED, AuditCheckpointService.matchLeaf(leaf, extraInput));
            assertEquals(LeafMatch.CHANGED, AuditCheckpointService.matchLeaf(leaf, withOutput));
            assertEquals(LeafMatch.CHANGED, AuditCheckpointService.matchLeaf(leaf, withLlmDetail));
            assertEquals(LeafMatch.CHANGED, AuditCheckpointService.matchLeaf(leaf, withToolCalls));
            assertEquals(LeafMatch.REDACTED, AuditCheckpointService.matchLeaf(leaf, emptyMaps), "a store may return an absent map as empty");
        }

        @Test
        void aKeptDigestThatWasAltered_isAChange_notAnError() {
            AuditCheckpointLeaf otherDigest = new AuditCheckpointLeaf("cp", 0, original.id(), leaf.leafHash(),
                    AuditCheckpointFormat.signatureDigest("v1:another"));
            AuditCheckpointLeaf malformed = new AuditCheckpointLeaf("cp", 0, original.id(), leaf.leafHash(), "xyz");
            AuditEntry row = redacted("v5:key:original-hmac", "v5:key:new", null);

            assertEquals(LeafMatch.CHANGED, AuditCheckpointService.matchLeaf(otherDigest, row));
            assertEquals(LeafMatch.CHANGED, AuditCheckpointService.matchLeaf(malformed, row));
        }
    }

    @Nested
    class Keys {

        @Test
        void aKeyIsGeneratedOnce_andEveryReplicaAdoptsTheOnePinnedFirst() {
            Map<String, String> vault = new ConcurrentHashMap<>();
            AuditCheckpointKeys nodeA = new AuditCheckpointKeys(CheckpointTestSupport.vault(vault));
            AuditCheckpointKeys nodeB = new AuditCheckpointKeys(CheckpointTestSupport.vault(vault));

            CheckpointKey a = nodeA.signingKey(1);
            CheckpointKey b = nodeB.signingKey(1);

            assertEquals(a.keyId(), b.keyId());
            assertEquals(1, vault.size());
            assertTrue(vault.containsKey("audit-checkpoint-key:v1"));
            assertTrue(AuditCheckpointKeys.verify(a.publicKey(), new byte[]{1, 2, 3}, nodeB.sign(b, new byte[]{1, 2, 3})));
        }

        /**
         * Both replicas read the vault before either has pinned a key, so both generate
         * a candidate. The vault keeps the first pin; the loser must take that key, not
         * its own candidate.
         */
        @Test
        void aReplicaThatLosesThePin_adoptsTheWinnersKey_notItsOwnCandidate() {
            Map<String, String> vault = new ConcurrentHashMap<>();
            AuditCheckpointKeys nodeA = new AuditCheckpointKeys(CheckpointTestSupport.vault(vault));
            // Node B's read comes before A's pin: it finds nothing and generates its own.
            AuditCheckpointKeys nodeB = new AuditCheckpointKeys(CheckpointTestSupport.vaultWhoseReadsMiss(vault));
            CheckpointKey a = nodeA.signingKey(1);

            CheckpointKey b = nodeB.signingKey(1);

            assertEquals(a.keyId(), b.keyId(), "B adopted the key A pinned");
            assertEquals(1, vault.size());
            assertTrue(AuditCheckpointKeys.verify(a.publicKey(), new byte[]{4, 5, 6}, nodeB.sign(b, new byte[]{4, 5, 6})),
                    "what B signs verifies under A's public key");
        }

        @Test
        void readingAKeyNeverCreatesOne() {
            Map<String, String> vault = new ConcurrentHashMap<>();
            AuditCheckpointKeys node = new AuditCheckpointKeys(CheckpointTestSupport.vault(vault));

            assertTrue(node.existingKey(1).isEmpty());
            assertTrue(vault.isEmpty());
        }

        @Test
        void theKeyIdIsTheHashOfThePublicKey_andThePrivateHalfIsNotPrinted() {
            CheckpointKey key = keys.signingKey(1);

            assertEquals(AuditCheckpointFormat.sha256Hex(key.publicKey().getEncoded()), key.keyId());
            assertEquals("CheckpointKey[version=1, keyId=" + key.keyId() + "]", key.toString());
        }

        @Test
        void aVaultRecordThatIsNotAnMlDsa87Key_isRefused() throws Exception {
            Map<String, String> vault = new ConcurrentHashMap<>();
            var weaker = KeyPairGenerator.getInstance("ML-DSA-65").generateKeyPair();
            var base64 = Base64.getEncoder();
            vault.put("audit-checkpoint-key:v1", "ML-DSA-87:" + base64.encodeToString(weaker.getPrivate().getEncoded()) + ":"
                    + base64.encodeToString(weaker.getPublic().getEncoded()));
            vault.put("audit-checkpoint-key:v2", "Ed25519:AAAA:AAAA");
            vault.put("audit-checkpoint-key:v3", "garbage");
            AuditCheckpointKeys node = new AuditCheckpointKeys(CheckpointTestSupport.vault(vault));

            assertThrows(AuditCheckpointKeys.CheckpointKeyException.class, () -> node.existingKey(1));
            assertThrows(AuditCheckpointKeys.CheckpointKeyException.class, () -> node.signingKey(2));
            assertThrows(AuditCheckpointKeys.CheckpointKeyException.class, () -> node.existingKey(3));
        }
    }
}
