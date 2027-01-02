/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.pricing;

import ai.labs.eddi.utils.LogCaptureSupport;
import ai.labs.eddi.engine.documents.spend.DocumentSpendGate;
import ai.labs.eddi.engine.documents.spend.DocumentSpendGdprParticipant;
import ai.labs.eddi.engine.documents.spend.DocumentSpendLimits;
import ai.labs.eddi.engine.documents.spend.DocumentSpendStoreException;
import ai.labs.eddi.engine.documents.spend.IDocumentSpendStore.SubjectKind;
import ai.labs.eddi.engine.documents.spend.InMemoryDocumentSpendStore;
import ai.labs.eddi.engine.gdpr.erasure.AsyncErasureWriter;
import ai.labs.eddi.engine.gdpr.erasure.ErasureGuard;
import ai.labs.eddi.engine.gdpr.erasure.ErasureMetrics;
import ai.labs.eddi.engine.gdpr.erasure.InMemoryErasureTombstoneStore;
import ai.labs.eddi.engine.tenancy.InMemoryTenantQuotaStore;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import ai.labs.eddi.engine.tenancy.model.CostPosting;
import ai.labs.eddi.engine.tenancy.model.TenantQuota;
import ai.labs.eddi.modules.llm.pricing.PriceOverride;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Charges made while a store is down, through the meter and the daily gate. */
class SpendOutboxTest {

    private static final Instant DECEMBER = Instant.parse("2026-12-31T23:30:00Z");
    private static final String USER = "user-1";
    private static final SpendOwner OWNER = new SpendOwner("doc", USER, "team:a", "acme");

    /** A clock the test moves. */
    private static final class TestClock extends Clock {
        private Instant now = DECEMBER;

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private final TestClock clock = new TestClock();
    private CountDownLatch inAdd;
    private CountDownLatch releaseAdd;
    private final InMemorySpendOutboxStore rows = new InMemorySpendOutboxStore() {
        @Override
        public void add(SpendCharge charge) {
            CountDownLatch entered = inAdd;
            if (entered != null && entered.getCount() > 0) {
                entered.countDown();
                try {
                    releaseAdd.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            super.add(charge);
        }
    };
    private boolean daysDown;
    private long oldestKept;
    private final List<SpendEvent> events = new ArrayList<>();
    private boolean countersDown;
    private boolean answerLost;
    private boolean rowGoneDuringPost;
    private boolean failReadsAfterPost;
    private boolean erasedDuringPost;
    private boolean removalsDown;
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private CountDownLatch inCounter;
    private CountDownLatch releaseCounter;
    private final InMemoryErasureTombstoneStore tombstones = new InMemoryErasureTombstoneStore();

    private final InMemoryTenantQuotaStore quotas = new InMemoryTenantQuotaStore(new TenantQuota("unused", -1, -1, -1, -1.0, true), clock) {
        @Override
        public CostPosting tryAddCostOnce(String tenantId, String chargeId, YearMonth month, double cost, double limit) {
            if (countersDown) {
                return CostPosting.UNAVAILABLE;
            }
            CostPosting posting = super.tryAddCostOnce(tenantId, chargeId, month, cost, limit);
            return answerLost ? CostPosting.UNAVAILABLE : posting;
        }
    };
    private final InMemoryDocumentSpendStore days = new InMemoryDocumentSpendStore() {
        @Override
        public DayPosting addOnce(String chargeId, SubjectKind kind, String subject, long epochDay, double usd, long oldestRetainedDay) {
            if (countersDown || daysDown) {
                throw new DocumentSpendStoreException("down", null);
            }
            if (kind == SubjectKind.USER) {
                oldestKept = oldestRetainedDay;
            }
            if (kind == SubjectKind.USER && inCounter != null) {
                inCounter.countDown();
                try {
                    releaseCounter.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (rowGoneDuringPost) {
                rows.settle(chargeId);
            }
            if (kind == SubjectKind.USER && failReadsAfterPost) {
                tombstones.failReads = true;
            }
            if (kind == SubjectKind.USER && erasedDuringPost) {
                guard().tombstoneUser(USER, List.of());
            }
            return super.addOnce(chargeId, kind, subject, epochDay, usd, oldestRetainedDay);
        }

        @Override
        public synchronized void removeUserCharge(String chargeId, long epochDay, double usd) {
            if (removalsDown) {
                throw new DocumentSpendStoreException("down", null);
            }
            super.removeUserCharge(chargeId, epochDay, usd);
        }
    };

    private SpendOutbox outbox;

    @BeforeEach
    void setUp() {
        quotas.setQuota(new TenantQuota("acme", -1, -1, -1, 100.0, true));
        outbox = node();
    }

    /** A node over the shared stores, with its meter installed. */
    private SpendOutbox node() {
        var quota = new TenantQuotaService(quotas, meters, "default");
        var created = new SpendOutbox(quota, days, new SpendSinks(List.of(events::add)), rows, guard(), clock);
        SystemSpendMeter
                .install(new SystemSpendMeter(quota, created, new DocumentSpendGate(quota, days, DocumentSpendLimits::defaults, clock, created)));
        return created;
    }

    @AfterEach
    void tearDown() {
        SystemSpendMeter.install(null);
    }

    @Test
    void theChargeThatUsesUpTheBudgetIsLoggedWithWhatIncurredIt() {
        var logged = LogCaptureSupport.captureRecordsOf(SpendOutbox.class,
                () -> SystemSpendMeter.charge(OWNER, "k", PriceOverride.of(200.0, null), Map.of("inputTokens", 1_000_000, "outputTokens", 0),
                        "summary:leaf"));

        assertTrue(
                logged.stream()
                        .anyMatch(line -> line.message().contains("tenant 'acme' is used up: the last charge was $200.00 for DOCUMENT summary:leaf")),
                logged.toString());
    }

    private static void chargeOneDollar() {
        SystemSpendMeter.charge(OWNER, "k", PriceOverride.of(1.0, null), Map.of("inputTokens", 1_000_000, "outputTokens", 0), "d");
    }

    private double usageMetric() {
        var counter = meters.find("eddi.tenant.usage.cost").tag("tenant", "acme").counter();
        return counter != null ? counter.count() : 0.0;
    }

    private static long day(Instant at) {
        return LocalDate.ofInstant(at, ZoneOffset.UTC).toEpochDay();
    }

    @Test
    @DisplayName("a healthy store: nothing is written to the outbox")
    void noRowsWhenHealthy() {
        chargeOneDollar();
        assertTrue(rows.rows().isEmpty());
        assertEquals(1.0, quotas.getMonthlyCost("acme"));
        assertEquals(1, events.size());
        assertEquals(1.0, usageMetric());
    }

    @Test
    @DisplayName("the usage metric leaves out a tenant without an enabled quota, which has no counter")
    void noMetricWithoutAQuota() {
        quotas.setQuota(new TenantQuota("acme", -1, -1, -1, 100.0, false));
        chargeOneDollar();
        assertEquals(1, events.size(), "the sinks see it");
        assertEquals(0.0, usageMetric());
    }

    @Test
    @DisplayName("another node posts what a dead node left, into the day it was incurred")
    void survivesARestart() {
        countersDown = true;
        chargeOneDollar();
        assertEquals(3, rows.rows().size(), "tenant, user and team");
        assertTrue(events.isEmpty(), "no sink sees a charge no counter took");

        countersDown = false;
        clock.now = DECEMBER.plus(Duration.ofHours(12)); // January
        node().sweep(); // the first node is gone

        assertEquals(1.0, days.spent(SubjectKind.USER, USER, day(DECEMBER)));
        assertEquals(1.0, days.spent(SubjectKind.TEAM, "team:a", day(DECEMBER)));
        assertEquals(0.0, days.spent(SubjectKind.USER, USER, day(clock.now)), "not today's ceiling");
        assertEquals(0.0, quotas.getMonthlyCost("acme"), "December's spend is not January's");
        assertEquals(1, events.size());
        assertEquals(0.0, usageMetric(), "no counter took it");
        assertEquals(DECEMBER, events.getFirst().at());
        assertTrue(rows.rows().isEmpty());
    }

    @Test
    @DisplayName("within the month the tenant counter gets the amount")
    void sameMonth() {
        countersDown = true;
        chargeOneDollar();
        countersDown = false;
        outbox.sweep();
        outbox.sweep();
        assertEquals(1.0, quotas.getMonthlyCost("acme"));
        assertEquals(1, events.size());
    }

    @Test
    @DisplayName("a posting whose answer was lost is not counted twice")
    void lostAnswer() {
        answerLost = true;
        chargeOneDollar();
        answerLost = false;
        assertEquals(1.0, quotas.getMonthlyCost("acme"), "the write had landed");
        assertEquals(0.0, usageMetric(), "not settled yet");
        outbox.sweep();
        outbox.sweep();
        assertEquals(1.0, quotas.getMonthlyCost("acme"));
        assertEquals(1, events.size());
        assertEquals(1.0, usageMetric(), "counted when settled, although the counter already had it");
    }

    @Test
    @DisplayName("with the outbox down too, charges wait in memory, bounded, and are stored by the next sweep")
    void memoryFallback() {
        countersDown = true;
        rows.down = true;
        chargeOneDollar();
        assertEquals(3, outbox.inMemoryCount());
        rows.down = false;
        outbox.sweep();
        assertEquals(0, outbox.inMemoryCount());
        assertEquals(3, rows.rows().size(), "durable now, though the counters are still down");

        rows.down = true;
        for (int i = 0; i < SpendOutbox.MAX_IN_MEMORY; i++) {
            chargeOneDollar();
        }
        assertEquals(SpendOutbox.MAX_IN_MEMORY, outbox.inMemoryCount());
        rows.down = false;
        outbox.storeBeforeShutdown();
        assertEquals(0, outbox.inMemoryCount(), "an orderly shutdown stores them");
    }

    @Test
    @DisplayName("erasing the user drops their waiting daily charges; the tenant still owes its own, without the user")
    void erasure() {
        countersDown = true;
        chargeOneDollar();
        rows.down = true;
        chargeOneDollar();
        rows.down = false;
        var participant = new DocumentSpendGdprParticipant(days, outbox, null);
        assertEquals(4, ((List<?>) ((Map<?, ?>) participant.export(USER)).get("pendingCharges")).size());

        participant.erase(USER);

        assertNull(participant.export(USER));
        countersDown = false;
        outbox.sweep();
        assertEquals(0.0, days.spent(SubjectKind.USER, USER, day(DECEMBER)), "a replay must not recreate the bucket");
        assertEquals(2.0, days.spent(SubjectKind.TEAM, "team:a", day(DECEMBER)));
        assertEquals(2.0, quotas.getMonthlyCost("acme"));
        assertEquals(2, events.size());
        events.forEach(event -> assertNull(event.userId()));
    }

    @Test
    @DisplayName("after a failed outbox write the next charges go straight to memory, until the pause ends or a sweep runs")
    void failedWritesPause() {
        countersDown = true;
        rows.down = true;
        chargeOneDollar();
        rows.down = false;
        chargeOneDollar();
        assertTrue(rows.rows().isEmpty(), "not asked again yet");
        assertEquals(6, outbox.inMemoryCount());

        clock.now = clock.now.plus(SpendOutbox.WRITE_PAUSE);
        chargeOneDollar();
        assertEquals(3, rows.rows().size());
        outbox.sweep();
        assertEquals(9, rows.rows().size());
        assertEquals(0, outbox.inMemoryCount());
    }

    private ErasureGuard guard(AsyncErasureWriter... writers) {
        return new ErasureGuard(tombstones, List.of(writers), new ErasureMetrics(new SimpleMeterRegistry()), Duration.ofDays(400),
                Duration.ofMillis(300), Duration.ofMinutes(5), clock);
    }

    /** As the cascade: tombstone, drain, then the participant on this node. */
    private void erase(ErasureGuard guard, SpendOutbox node) {
        guard.tombstoneUser(USER, List.of());
        assertTrue(guard.drainLocal().isEmpty(), "drained");
        new DocumentSpendGdprParticipant(days, node, guard).erase(USER);
    }

    private SpendErasureWriter writer(SpendOutbox node) {
        return new SpendErasureWriter(node, rows, days);
    }

    @Test
    @DisplayName("erased on node A while node B holds the charges in memory: B drops the user's and keeps the tenant's without the user")
    void erasureOnAnotherNode() {
        SpendOutbox nodeB = node();
        countersDown = true;
        rows.down = true;
        chargeOneDollar();
        assertEquals(3, nodeB.inMemoryCount());
        rows.down = false;

        erase(guard(writer(outbox), writer(nodeB)), outbox);
        nodeB.sweep();

        assertTrue(rows.findByUser(USER, 10).isEmpty(), "B must not store the user again");
        countersDown = false;
        clock.now = clock.now.plus(SpendOutbox.LEASE);
        nodeB.sweep();
        assertTrue(days.findBySubject(SubjectKind.USER, USER, 10).isEmpty());
        assertEquals(1.0, days.spent(SubjectKind.TEAM, "team:a", day(DECEMBER)));
        assertEquals(1.0, quotas.getMonthlyCost("acme"));
        assertEquals(1, events.size());
        assertNull(events.getFirst().userId());
    }

    @Test
    @DisplayName("tombstones that cannot be read delay a charge and never drop it, in memory or in the outbox")
    void failedErasureCheckIsRetried() {
        countersDown = true;
        chargeOneDollar(); // three rows
        rows.down = true;
        chargeOneDollar(); // three in memory
        rows.down = false;
        countersDown = false;
        tombstones.failReads = true;
        chargeOneDollar(); // the user's waits in memory

        outbox.sweep();
        assertEquals(0.0, days.spent(SubjectKind.USER, USER, day(DECEMBER)));
        assertEquals(3.0, days.spent(SubjectKind.TEAM, "team:a", day(DECEMBER)), "charges without a user go on");
        assertEquals(2.0, quotas.getMonthlyCost("acme"), "one tenant charge still waits in memory");

        tombstones.failReads = false;
        clock.now = clock.now.plus(SpendOutbox.LEASE);
        outbox.sweep();
        assertEquals(3.0, days.spent(SubjectKind.USER, USER, LocalDate.ofInstant(DECEMBER, ZoneOffset.UTC).toEpochDay()));
        assertEquals(3.0, quotas.getMonthlyCost("acme"));
        assertEquals(3, events.size());
        assertEquals(0, outbox.inMemoryCount());
        assertTrue(rows.rows().isEmpty());
    }

    @Test
    @DisplayName("shutting down while the tombstones cannot be read stores the tenant's charge without the user")
    void shutdownWithoutTombstones() {
        countersDown = true;
        rows.down = true;
        chargeOneDollar();
        rows.down = false;
        tombstones.failReads = true;
        outbox.storeBeforeShutdown();
        assertTrue(rows.findByUser(USER, 10).isEmpty());
        assertEquals(2, rows.rows().size(), "tenant and team");
        assertEquals(1, outbox.inMemoryCount(), "the user's own");
    }

    @Test
    @DisplayName("an erasure waits for a post in flight, and reports a counter that does not answer in time")
    void erasureWaitsForAPostInFlight() throws Exception {
        inCounter = new CountDownLatch(1);
        releaseCounter = new CountDownLatch(1);
        Thread posting = Thread.ofVirtual().start(SpendOutboxTest::chargeOneDollar);
        assertTrue(inCounter.await(10, TimeUnit.SECONDS));

        ErasureGuard guard = guard(writer(outbox));
        guard.tombstoneUser(USER, List.of());
        assertEquals(List.of(SpendErasureWriter.NAME), guard.drainLocal());

        releaseCounter.countDown();
        posting.join();
        assertTrue(guard.drainLocal().isEmpty());
        assertTrue(days.findBySubject(SubjectKind.USER, USER, 10).isEmpty(), "taken back after the write");
        assertEquals(1.0, quotas.getMonthlyCost("acme"));
        events.forEach(event -> assertNull(event.userId()));
        outbox.sweep();
        assertEquals(0, outbox.inMemoryCount());
        assertTrue(rows.rows().isEmpty());
        assertTrue(days.findBySubject(SubjectKind.USER, USER, 10).isEmpty());
    }

    @Test
    @DisplayName("an unreadable tombstone right after a post takes only that charge back, and it is posted again")
    void failedCheckAfterThePost() {
        chargeOneDollar();
        failReadsAfterPost = true;
        chargeOneDollar();
        assertEquals(1.0, days.spent(SubjectKind.USER, USER, day(DECEMBER)));
        failReadsAfterPost = false;
        tombstones.failReads = false;
        outbox.sweep();
        outbox.sweep();
        assertEquals(2.0, days.spent(SubjectKind.USER, USER, day(DECEMBER)));
    }

    @Test
    @DisplayName("a removal that fails is recorded without the user id and finished later")
    void pendingRemoval() {
        erasedDuringPost = true;
        removalsDown = true;
        chargeOneDollar();
        assertEquals(1.0, days.spent(SubjectKind.USER, USER, day(DECEMBER)), "could not be taken back");
        var pending = tombstones.pendingRemovals(SpendErasureWriter.NAME, null, null, null, 10);
        assertEquals(1, pending.size());
        assertFalse(pending.getFirst().toString().contains(USER));

        ErasureGuard guard = guard(writer(outbox));
        assertEquals(0, guard.retryPending(SpendErasureWriter.NAME, null, null), "still down");
        assertEquals(1L, guard.pendingRemovalBacklog());

        removalsDown = false;
        assertEquals(1, guard.retryPending(SpendErasureWriter.NAME, null, null));
        assertEquals(0L, guard.pendingRemovalBacklog());
        assertTrue(days.findBySubject(SubjectKind.USER, USER, 10).isEmpty());
        assertEquals(1.0, days.spent(SubjectKind.TEAM, "team:a", day(DECEMBER)));
    }

    @Test
    @DisplayName("a removal recorded because the check failed does not undo the charge a later replay settles")
    void replayCancelsThePendingRemoval() {
        failReadsAfterPost = true;
        removalsDown = true;
        chargeOneDollar();
        assertEquals(1L, guard().pendingRemovalBacklog(), "neither checked nor removed");

        failReadsAfterPost = false;
        tombstones.failReads = false;
        removalsDown = false;
        outbox.sweep();
        assertTrue(rows.rows().isEmpty(), "settled");

        guard(writer(outbox)).retryPending(SpendErasureWriter.NAME, null, null);
        assertEquals(1.0, days.spent(SubjectKind.USER, USER, day(DECEMBER)));
        assertEquals(0L, guard().pendingRemovalBacklog());
    }

    @Test
    @DisplayName("a charge replayed days later keeps its bucket for the full retention")
    void replayKeepsTheFullRetention() {
        countersDown = true;
        chargeOneDollar();
        countersDown = false;
        clock.now = clock.now.plus(Duration.ofDays(20));
        outbox.sweep();

        assertEquals(day(DECEMBER) - DocumentSpendLimits.defaults().retentionDays() + 1, oldestKept);
    }

    @Test
    @DisplayName("daily charges that keep failing do not hold up a tenant charge behind them")
    void failingDailyChargesDoNotHoldUpTheTenant() {
        daysDown = true;
        for (int i = 0; i < 4; i++) {
            chargeOneDollar();
            clock.now = clock.now.plusSeconds(1);
        }
        countersDown = true;
        chargeOneDollar();
        countersDown = false;
        double before = quotas.getMonthlyCost("acme");

        outbox.sweep();

        assertEquals(before + 1.0, quotas.getMonthlyCost("acme"));
    }

    @Test
    @DisplayName("a shutdown flush during a sweep does not delete the charge the sweep stored")
    void flushesDoNotRace() throws Exception {
        countersDown = true;
        rows.down = true;
        chargeOneDollar();
        rows.down = false;
        inAdd = new CountDownLatch(1);
        releaseAdd = new CountDownLatch(1);
        Thread sweeping = Thread.ofVirtual().start(outbox::sweep);
        assertTrue(inAdd.await(10, TimeUnit.SECONDS));

        Thread stopping = Thread.ofVirtual().start(outbox::storeBeforeShutdown);
        stopping.join(Duration.ofSeconds(1));
        releaseAdd.countDown();
        sweeping.join();
        stopping.join();

        assertEquals(3, rows.rows().size());
        assertEquals(0, outbox.inMemoryCount());
    }

    @Test
    @DisplayName("a row id names one charge, in the outbox or in its day's bucket")
    void removesOneRow() {
        SpendErasureWriter writer = writer(outbox);
        SpendCharge daily = SpendCharge.daily(SpendCharge.Target.USER_DAY, USER, day(DECEMBER), DECEMBER, 0.5, 35);
        SpendCharge other = SpendCharge.daily(SpendCharge.Target.USER_DAY, USER, day(DECEMBER), DECEMBER, 0.25, 35);
        List.of(daily, other).forEach(outbox::post);
        rows.add(daily);
        assertFalse(SpendErasureWriter.dayRowId(daily).contains(USER));

        writer.removeRow(SpendErasureWriter.dayRowId(daily));
        writer.removeRow(SpendErasureWriter.outboxRowId(daily));

        assertEquals(0.25, days.spent(SubjectKind.USER, USER, day(DECEMBER)));
        assertTrue(rows.rows().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> writer.removeRow("other"));
    }

    @Test
    @DisplayName("a row that is gone when its charge has been posted says nothing about an erasure: the user's buckets stay")
    void missingRowIsNotAnErasure() {
        chargeOneDollar();
        countersDown = true;
        chargeOneDollar();
        countersDown = false;
        rowGoneDuringPost = true;
        outbox.sweep();
        assertEquals(2.0, days.spent(SubjectKind.USER, USER, day(DECEMBER)));
    }
}
