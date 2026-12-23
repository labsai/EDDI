/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.pricing;

import ai.labs.eddi.engine.documents.spend.IDocumentSpendStore;
import ai.labs.eddi.engine.documents.spend.IDocumentSpendStore.SubjectKind;
import ai.labs.eddi.engine.pricing.SpendCharge.Target;
import ai.labs.eddi.engine.tenancy.ITenantQuotaStore;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import ai.labs.eddi.engine.tenancy.model.TenantQuota;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Several nodes draining one real outbox into the real counters. */
public interface SpendOutboxDrainContract {

    Instant NOW = Instant.parse("2026-12-23T10:00:00Z");

    ISpendOutboxStore outboxStore();

    ITenantQuotaStore quotaStore(Clock clock);

    IDocumentSpendStore documentStore();

    @Test
    @DisplayName("nodes sweeping at once, and a node that died after posting, still count every charge once")
    default void everyChargeCountsOnce() throws Exception {
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        String tenant = "tenant-" + UUID.randomUUID();
        String user = "user-" + UUID.randomUUID();
        long day = LocalDate.ofInstant(NOW, ZoneOffset.UTC).toEpochDay();
        quotaStore(clock).setQuota(new TenantQuota(tenant, -1, -1, -1, 1_000.0, true));
        List<SpendEvent> events = Collections.synchronizedList(new ArrayList<>());

        for (int i = 0; i < 40; i++) {
            SpendCharge monthly = new SpendCharge(SpendCharge.newId(), Target.TENANT_MONTH, tenant, day, NOW, 0.25, 0, SpendEvent.Kind.DOCUMENT, user,
                    null, null, "d", 0, 0L, 0L);
            SpendCharge daily = SpendCharge.daily(Target.USER_DAY, user, day, NOW, 0.25, 35);
            outboxStore().add(monthly);
            outboxStore().add(daily);
            if (i % 4 == 0) {
                // a node posted these and died before it removed the rows
                quotaStore(clock).tryAddCostOnce(tenant, monthly.id(), monthly.month(), monthly.usd(), -1);
                documentStore().addOnce(daily.id(), SubjectKind.USER, user, day, daily.usd(), day - 34);
            }
        }

        try (var pool = Executors.newFixedThreadPool(4)) {
            for (int node = 0; node < 4; node++) {
                var quota = new TenantQuotaService(quotaStore(clock), new SimpleMeterRegistry(), "default");
                var outbox = new SpendOutbox(quota, documentStore(), new SpendSinks(List.of(events::add)), outboxStore(), clock);
                pool.submit(outbox::sweep);
            }
        }

        assertEquals(10.0, quotaStore(clock).getMonthlyCost(tenant), 1e-9);
        assertEquals(10.0, documentStore().spent(SubjectKind.USER, user, day), 1e-9);
        assertEquals(40, documentStore().findBySubject(SubjectKind.USER, user, 1).getFirst().calls());
        assertEquals(40, events.stream().filter(event -> tenant.equals(event.tenantId())).count(), "a sink sees each charge once");
        assertEquals(0, outboxStore().findByUser(user, 100).size());
    }

    @Test
    @DisplayName("a charge from a closed month does not use up the current month's budget")
    default void aClosedMonthStaysClosed() {
        String tenant = "tenant-" + UUID.randomUUID();
        Clock january = Clock.fixed(NOW.plus(Duration.ofDays(20)), ZoneOffset.UTC);
        quotaStore(january).setQuota(new TenantQuota(tenant, -1, -1, -1, 1_000.0, true));
        quotaStore(january).tryAddCost(tenant, 3.0, -1); // the counter is in January now
        outboxStore().add(new SpendCharge(SpendCharge.newId(), Target.TENANT_MONTH, tenant, 0L, NOW, 5.0, 0, SpendEvent.Kind.GROUP_SYSTEM, null,
                null, null, "d", 0, 0L, 0L));
        List<SpendEvent> events = new ArrayList<>();

        new SpendOutbox(new TenantQuotaService(quotaStore(january), new SimpleMeterRegistry(), "default"), documentStore(),
                new SpendSinks(List.of(events::add)), outboxStore(), january).sweep();

        assertEquals(3.0, quotaStore(january).getMonthlyCost(tenant), 1e-9);
        var reported = events.stream().filter(event -> tenant.equals(event.tenantId())).toList();
        assertEquals(1, reported.size());
        assertEquals(NOW, reported.getFirst().at(), "dated when it was incurred");
    }
}
