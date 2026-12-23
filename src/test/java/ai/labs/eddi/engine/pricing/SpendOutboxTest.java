/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.pricing;

import ai.labs.eddi.engine.documents.spend.DocumentSpendGate;
import ai.labs.eddi.engine.documents.spend.DocumentSpendGdprParticipant;
import ai.labs.eddi.engine.documents.spend.DocumentSpendLimits;
import ai.labs.eddi.engine.documents.spend.DocumentSpendStoreException;
import ai.labs.eddi.engine.documents.spend.IDocumentSpendStore.SubjectKind;
import ai.labs.eddi.engine.documents.spend.InMemoryDocumentSpendStore;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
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
    private final InMemorySpendOutboxStore rows = new InMemorySpendOutboxStore();
    private final List<SpendEvent> events = new ArrayList<>();
    private boolean countersDown;
    private boolean answerLost;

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
            if (countersDown) {
                throw new DocumentSpendStoreException("down", null);
            }
            return super.addOnce(chargeId, kind, subject, epochDay, usd, oldestRetainedDay);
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
        var quota = new TenantQuotaService(quotas, new SimpleMeterRegistry(), "default");
        var created = new SpendOutbox(quota, days, new SpendSinks(List.of(events::add)), rows, clock);
        SystemSpendMeter
                .install(new SystemSpendMeter(quota, created, new DocumentSpendGate(quota, days, DocumentSpendLimits::defaults, clock, created)));
        return created;
    }

    @AfterEach
    void tearDown() {
        SystemSpendMeter.install(null);
    }

    private static void chargeOneDollar() {
        SystemSpendMeter.charge(OWNER, "k", PriceOverride.of(1.0, null), Map.of("inputTokens", 1_000_000, "outputTokens", 0), "d");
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
        outbox.sweep();
        assertEquals(1.0, quotas.getMonthlyCost("acme"));
        assertEquals(1, events.size());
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
        var participant = new DocumentSpendGdprParticipant(days, outbox);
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
    @DisplayName("an erasure between claiming a daily charge and posting it leaves no bucket behind")
    void erasureDuringAReplay() {
        countersDown = true;
        chargeOneDollar();
        countersDown = false;
        var erasing = new InMemoryDocumentSpendStore() {
            @Override
            public DayPosting addOnce(String chargeId, SubjectKind kind, String subject, long epochDay, double usd, long oldestRetainedDay) {
                rows.eraseUser(USER);
                return super.addOnce(chargeId, kind, subject, epochDay, usd, oldestRetainedDay);
            }
        };
        new SpendOutbox(new TenantQuotaService(quotas, new SimpleMeterRegistry(), "default"), erasing, new SpendSinks(List.of()), rows, clock)
                .sweep();
        assertTrue(erasing.findBySubject(SubjectKind.USER, USER, 10).isEmpty());
        assertEquals(1.0, erasing.spent(SubjectKind.TEAM, "team:a", day(DECEMBER)));
    }
}
