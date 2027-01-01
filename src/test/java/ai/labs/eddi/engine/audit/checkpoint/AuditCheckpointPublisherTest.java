/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit.checkpoint;

import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointPublicationSink.PublicationException;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointPublisher.SinkStatus;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointService.Outcome;
import ai.labs.eddi.engine.audit.checkpoint.CheckpointTestSupport.InMemoryCheckpointStore;
import ai.labs.eddi.engine.audit.checkpoint.CheckpointTestSupport.InMemoryLedger;
import ai.labs.eddi.engine.audit.checkpoint.CheckpointTestSupport.InMemoryPublicationStore;
import ai.labs.eddi.engine.audit.checkpoint.CheckpointTestSupport.TestClock;
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpoint;
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpointDelivery;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Publication of checkpoints: what is sent, in which order, what is held back,
 * and that nothing here can fail a checkpoint run.
 */
class AuditCheckpointPublisherTest {

    private static final Instant T0 = Instant.parse("2026-12-01T00:00:00Z");

    /** A sink that records what it was given and fails on demand. */
    static final class RecordingSink implements AuditCheckpointPublicationSink {
        final String name;
        boolean enabled = true;
        int failuresLeft;
        boolean throwUnchecked;
        final List<Long> numbers = new ArrayList<>();
        final List<String> hashes = new ArrayList<>();
        final List<String> statements = new ArrayList<>();

        RecordingSink(String name) {
            this.name = name;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public boolean enabled() {
            return enabled;
        }

        @Override
        public void publish(AuditCheckpoint checkpoint, String statement, String hash) throws PublicationException {
            if (throwUnchecked) {
                throw new IllegalStateException("sink exploded");
            }
            if (failuresLeft > 0) {
                failuresLeft--;
                throw new PublicationException("receiver down");
            }
            numbers.add(checkpoint.number());
            hashes.add(hash);
            statements.add(statement);
        }
    }

    private InMemoryLedger ledger;
    private InMemoryCheckpointStore checkpoints;
    private InMemoryPublicationStore deliveries;
    private SimpleMeterRegistry meters;
    private TestClock clock;
    private AuditCheckpointService service;
    private AuditCheckpointKeys keys;
    private RecordingSink log;
    private RecordingSink webhook;
    private AuditCheckpointPublisher publisher;

    @BeforeEach
    void setUp() {
        ledger = new InMemoryLedger();
        checkpoints = new InMemoryCheckpointStore();
        deliveries = new InMemoryPublicationStore();
        meters = new SimpleMeterRegistry();
        clock = new TestClock(T0);
        keys = CheckpointTestSupport.keys();
        service = new AuditCheckpointService(ledger, checkpoints, keys, CheckpointTestSupport.settings(Duration.ZERO, Duration.ZERO, 2), null,
                meters, clock);
        log = new RecordingSink("log");
        webhook = new RecordingSink("webhook");
        publisher = publisher(100);
        service.publisher = publisher;
    }

    private AuditCheckpointPublisher publisher(int maxPerRun) {
        return new AuditCheckpointPublisher(checkpoints, deliveries, List.of(log, webhook), settings(maxPerRun), meters, clock);
    }

    static AuditCheckpointPublicationSettings settings(int maxPerRun) {
        return new AuditCheckpointPublicationSettings(true, true, Optional.empty(), "Authorization", Optional.empty(), Duration.ofSeconds(10),
                maxPerRun);
    }

    /**
     * Writes this many checkpoints: one entry and one run (which also publishes)
     * each.
     */
    private void checkpoints(int count) {
        for (int i = 0; i < count; i++) {
            ledger.appendEntry(CheckpointTestSupport.entry("conv", ledger.rows().size(), clock.instant(), "v5:k:" + ledger.rows().size(), null));
            clock.advance(Duration.ofSeconds(1));
            service.run(null);
        }
    }

    private double count(String sink, String outcome) {
        Counter counter = meters.find(AuditCheckpointPublisher.METRIC_PUBLICATIONS).tag("sink", sink).tag("outcome", outcome).counter();
        return counter == null ? 0 : counter.count();
    }

    private String storedHash(long number) {
        return AuditCheckpointFormat.statementHash(checkpoints.byNumber(number).orElseThrow());
    }

    @Test
    @DisplayName("every committed checkpoint goes to every enabled sink, in order, with its verbatim statement and hash")
    void publishesEveryCheckpointInOrder() {
        checkpoints(3);

        assertEquals(List.of(0L, 1L, 2L), log.numbers);
        assertEquals(List.of(0L, 1L, 2L), webhook.numbers);
        for (int i = 0; i < 3; i++) {
            assertEquals(storedHash(i), log.hashes.get(i));
            assertEquals(new String(AuditCheckpointFormat.statement(checkpoints.byNumber(i).orElseThrow())), log.statements.get(i));
            assertEquals(storedHash(i), deliveries.byNumber("log", i).orElseThrow().hash());
        }
        assertEquals(3, count("log", "delivered"));

        checkpoints(1);
        assertEquals(List.of(0L, 1L, 2L, 3L), log.numbers, "the next run sends only the new one");
    }

    @Test
    @DisplayName("a disabled sink is sent nothing and has no state")
    void disabledSinkIsLeftAlone() {
        webhook.enabled = false;
        checkpoints(1);

        assertEquals(List.of(0L), log.numbers);
        assertTrue(webhook.numbers.isEmpty());
        assertTrue(deliveries.latest("webhook").isEmpty());
    }

    @Test
    @DisplayName("a failed delivery stops that sink only, does not fail the run, and is retried by the next run even when it is idle")
    void failedDeliveryIsRetriedByTheNextRun() {
        webhook.failuresLeft = 1;
        checkpoints(1);

        assertEquals(List.of(0L), log.numbers);
        assertTrue(webhook.numbers.isEmpty(), "the webhook stops at the first failure");
        assertEquals(1, count("webhook", "failed"));
        SinkStatus status = publisher.status().stream().filter(s -> s.sink().equals("webhook")).findFirst().orElseThrow();
        assertNotNull(status.lastProblem());
        assertNull(status.lastDeliveredNumber());

        clock.advance(Duration.ofMinutes(1));
        assertEquals(Outcome.IDLE, service.run(null).outcome());
        assertEquals(List.of(0L), webhook.numbers, "an idle run delivers what is pending");
        assertEquals(List.of(0L), log.numbers, "and does not send the log sink anything twice");
        SinkStatus after = publisher.status().stream().filter(s -> s.sink().equals("webhook")).findFirst().orElseThrow();
        assertEquals(0L, after.lastDeliveredNumber());
        assertNull(after.lastProblem());
    }

    @Test
    @DisplayName("a sink that throws an unchecked exception never fails the checkpoint run")
    void anExplodingSinkNeverFailsTheRun() {
        log.throwUnchecked = true;
        assertDoesNotThrow(() -> checkpoints(1));

        assertTrue(checkpoints.byNumber(0).isPresent(), "the checkpoint is written");
        assertEquals(List.of(0L), webhook.numbers, "the other sink still gets it");
        assertEquals(1, count("log", "failed"));
    }

    @Test
    @DisplayName("a stored checkpoint whose signature does not verify is not published, and nothing after it")
    void aCheckpointThatDoesNotVerifyIsHeldBack() {
        webhook.enabled = false;
        publisher = null;
        service.publisher = null;
        checkpoints(3); // nothing published
        AuditCheckpoint one = checkpoints.byNumber(1).orElseThrow();
        checkpoints.tamper(new AuditCheckpoint(one.id(), 1, one.previousHash(), one.fromInclusive(), one.toExclusive(), one.leafCount(),
                "ee".repeat(32), one.createdAt(), one.keyVersion(), one.keyId(), one.algorithm(), one.signature(), one.format()));

        publisher(100).publishPending(service::publicationRefusal);

        assertEquals(List.of(0L), log.numbers);
        assertEquals(1, count("log", "refused"));
    }

    @Test
    @DisplayName("a gap in the stored chain holds publication at the gap")
    void aGapHoldsPublication() {
        webhook.enabled = false;
        service.publisher = null;
        checkpoints(3);
        checkpoints.remove(1);

        publisher.publishPending(service::publicationRefusal);

        assertEquals(List.of(0L), log.numbers);
        assertEquals(1, count("log", "refused"));
    }

    @Test
    @DisplayName("checkpoints deleted after delivery and signed again are reported, and the new ones are delivered")
    void deletedAndResignedCheckpointsAreReportedAndDeliveredAgain() {
        webhook.enabled = false;
        checkpoints(3); // 0, 1, 2 delivered
        String oldOne = storedHash(1);
        checkpoints.remove(2);
        checkpoints.remove(1);

        // The next run covers both entries again, in a new checkpoint 1, then
        // publishes.
        clock.advance(Duration.ofMinutes(1));
        service.run(null);

        assertEquals(1, checkpoints.latest().orElseThrow().number());
        assertNotEquals(oldOne, storedHash(1), "a re-signed checkpoint has another statement");
        assertEquals(1, count("log", "superseded"), "the deletion is reported");
        assertEquals(List.of(0L, 1L, 2L, 1L), log.numbers, "the new 1 is delivered");
        assertEquals(storedHash(1), deliveries.byNumber("log", 1).orElseThrow().hash());
    }

    @Test
    @DisplayName("a delivered checkpoint that is gone from the store is reported, and its stale delivery record is dropped")
    void deletedCheckpointsAreReportedAndTheirRecordsDropped() {
        webhook.enabled = false;
        checkpoints(3); // 0, 1, 2 delivered
        checkpoints.remove(2);

        publisher.publishPending(service::publicationRefusal);
        publisher.publishPending(service::publicationRefusal);

        assertEquals(1, count("log", "superseded"), "reported once; the state then matches the store");
        assertEquals(List.of(0L, 1L, 2L), log.numbers, "nothing is sent again");
        assertTrue(publisher.status().getFirst().lastProblem().contains("2 to 2"), "the problem stays visible until a delivery succeeds");
        assertEquals(1, deliveries.latest("log").orElseThrow().number());
    }

    @Test
    @DisplayName("a replaced checkpoint whose number was already delivered is found by its hash, not its number")
    void aReplacedCheckpointIsFoundByItsHash() {
        webhook.enabled = false;
        checkpoints(2); // 0, 1 delivered
        // Someone rewrites delivery state for 1 with a hash the stored checkpoint does
        // not have.
        deliveries.record(new AuditCheckpointDelivery("log", 1, "00".repeat(32), 0));

        publisher.publishPending(service::publicationRefusal);

        assertEquals(List.of(0L, 1L, 1L), log.numbers, "checkpoint 1 is sent again");
        assertEquals(storedHash(1), deliveries.byNumber("log", 1).orElseThrow().hash());
        assertEquals(1, count("log", "superseded"));
    }

    @Test
    @DisplayName("one pass delivers at most max-per-run checkpoints per sink; the next pass continues")
    void aPassIsCapped() {
        service.publisher = null;
        checkpoints(5);
        AuditCheckpointPublisher capped = publisher(2);

        capped.publishPending(service::publicationRefusal);
        assertEquals(List.of(0L, 1L), log.numbers);
        capped.publishPending(service::publicationRefusal);
        assertEquals(List.of(0L, 1L, 2L, 3L), log.numbers);
        capped.publishPending(service::publicationRefusal);
        assertEquals(List.of(0L, 1L, 2L, 3L, 4L), log.numbers);
    }

    @Test
    @DisplayName("a disabled checkpoint job publishes nothing")
    void disabledJobPublishesNothing() {
        AuditCheckpointService disabled = new AuditCheckpointService(ledger, checkpoints, CheckpointTestSupport.keys(),
                new AuditCheckpointSettings(false, Duration.ofHours(1), Duration.ZERO, Duration.ZERO, 2, 1), null, meters, clock);
        disabled.publisher = publisher;
        assertEquals(Outcome.DISABLED, disabled.run(null).outcome());
        assertTrue(log.numbers.isEmpty());
    }

    /**
     * Stores a checkpoint signed with the deployment's real key: a forgery only a
     * key holder could make.
     */
    private void storeSigned(AuditCheckpoint unsigned) {
        checkpoints.tamper(unsigned.withSignature(keys.sign(keys.existingKey(1).orElseThrow(), AuditCheckpointFormat.statement(unsigned))));
    }

    private String lastProblem(String sink) {
        return publisher.status().stream().filter(s -> s.sink().equals(sink)).findFirst().orElseThrow().lastProblem();
    }

    @Test
    @DisplayName("a validly signed checkpoint that does not name its predecessor's hash is held back by the chain check")
    void aSignedCheckpointOffTheChainIsNotPublished() {
        webhook.enabled = false;
        service.publisher = null;
        checkpoints(3);
        AuditCheckpoint one = checkpoints.byNumber(1).orElseThrow();
        storeSigned(new AuditCheckpoint(one.id(), 1, "ab".repeat(32), one.fromInclusive(), one.toExclusive(), one.leafCount(), one.merkleRoot(),
                one.createdAt(), one.keyVersion(), one.keyId(), one.algorithm(), null, one.format()));
        assertEquals(null, keysCheck(1), "the forgery's signature is valid");

        publisher.publishPending(service::publicationRefusal);

        assertEquals(List.of(0L), log.numbers);
        assertTrue(lastProblem("log").contains("previous does not match"), lastProblem("log"));
    }

    @Test
    @DisplayName("a validly signed checkpoint whose window does not join its predecessor's is held back by the chain check")
    void aSignedCheckpointWithAGapInTimeIsNotPublished() {
        webhook.enabled = false;
        service.publisher = null;
        checkpoints(3);
        AuditCheckpoint one = checkpoints.byNumber(1).orElseThrow();
        storeSigned(new AuditCheckpoint(one.id(), 1, one.previousHash(), one.fromInclusive() + 1, one.toExclusive(), one.leafCount(),
                one.merkleRoot(), one.createdAt(), one.keyVersion(), one.keyId(), one.algorithm(), null, one.format()));

        publisher.publishPending(service::publicationRefusal);

        assertEquals(List.of(0L), log.numbers);
        assertTrue(lastProblem("log").contains("does not start where checkpoint 0 ended"), lastProblem("log"));
    }

    /**
     * Null when checkpoint {@code number} would be accepted as the head (signature
     * only, no chain).
     */
    private String keysCheck(long number) {
        AuditCheckpoint checkpoint = checkpoints.byNumber(number).orElseThrow();
        return AuditCheckpointKeys.verify(keys.existingKey(1).orElseThrow().publicKey(), AuditCheckpointFormat.statement(checkpoint),
                checkpoint.signature()) ? null : "invalid";
    }

    @Test
    @DisplayName("the rewind starts at the store's newest checkpoint, so deliveries far above it do not use up the budget")
    void theRewindStartsAtTheStoresHead() {
        webhook.enabled = false;
        checkpoints(3); // 0, 1, 2 delivered
        for (long number = 3; number <= 50; number++) {
            // Deliveries of checkpoints that have since been deleted.
            deliveries.record(new AuditCheckpointDelivery("log", number, "00".repeat(32), 0));
        }
        publisher.maxRewind = 2;

        assertEquals(3, publisher.resumePoint(log), "resumes after the newest checkpoint the store still holds as delivered");
        assertEquals(1, count("log", "superseded"));
    }

    @Test
    @DisplayName("when no unchanged delivery is within the rewind budget, the whole stored chain is delivered again")
    void anExhaustedRewindStartsFromTheBeginning() {
        webhook.enabled = false;
        checkpoints(4); // 0..3 delivered
        for (long number = 1; number <= 3; number++) {
            deliveries.record(new AuditCheckpointDelivery("log", number, "00".repeat(32), 0));
        }
        publisher.maxRewind = 2;

        publisher.publishPending(service::publicationRefusal);

        assertEquals(List.of(0L, 1L, 2L, 3L, 0L, 1L, 2L, 3L), log.numbers);
        assertEquals(1, count("log", "superseded"));
    }

    @Test
    @DisplayName("a replay that restarts from the beginning and is capped continues where it stopped on the next pass")
    void aCappedReplayAdvancesAcrossPasses() {
        webhook.enabled = false;
        checkpoints(5); // 0..4 delivered
        for (long number = 0; number <= 4; number++) {
            deliveries.record(new AuditCheckpointDelivery("log", number, "00".repeat(32), 0));
        }
        service.publisher = null;
        AuditCheckpointPublisher capped = publisher(2);
        capped.maxRewind = 2; // fewer than the five stale records, so every pass starts from 0

        capped.publishPending(service::publicationRefusal);
        capped.publishPending(service::publicationRefusal);
        capped.publishPending(service::publicationRefusal);

        assertEquals(List.of(0L, 1L, 2L, 3L, 4L, 0L, 1L, 2L, 3L, 4L), log.numbers, "the replay is delivered once, in order, across the passes");
        assertEquals(4, deliveries.latest("log").orElseThrow().number());
        assertEquals(storedHash(4), deliveries.latest("log").orElseThrow().hash());
    }

}
