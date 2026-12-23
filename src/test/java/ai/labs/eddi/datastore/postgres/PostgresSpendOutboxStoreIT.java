/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.engine.documents.spend.IDocumentSpendStore;
import ai.labs.eddi.engine.documents.spend.PostgresDocumentSpendStore;
import ai.labs.eddi.engine.pricing.ISpendOutboxStore;
import ai.labs.eddi.engine.pricing.PostgresSpendOutboxStore;
import ai.labs.eddi.engine.pricing.SpendCharge;
import ai.labs.eddi.engine.pricing.SpendOutboxDrainContract;
import ai.labs.eddi.engine.pricing.SpendOutboxStoreContract;
import ai.labs.eddi.engine.tenancy.ITenantQuotaStore;
import ai.labs.eddi.engine.tenancy.PostgresTenantQuotaStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("PostgresSpendOutboxStore")
class PostgresSpendOutboxStoreIT extends PostgresTestBase implements SpendOutboxStoreContract, SpendOutboxDrainContract {

    private final ISpendOutboxStore store = new PostgresSpendOutboxStore(createDataSourceInstance());

    @Override
    public ISpendOutboxStore store() {
        return store;
    }

    @Override
    public ISpendOutboxStore outboxStore() {
        return store;
    }

    @Override
    public ITenantQuotaStore quotaStore(Clock clock) {
        return new PostgresTenantQuotaStore(createDataSourceInstance(), clock);
    }

    @Override
    public IDocumentSpendStore documentStore() {
        return new PostgresDocumentSpendStore(createDataSourceInstance());
    }

    @Test
    @DisplayName("a daily charge stored between the erasure's delete and its update keeps its user, so it is still found")
    void lateDailyChargeIsNotAnonymized() {
        String user = "user-" + UUID.randomUUID();
        SpendCharge late = SpendCharge.daily(SpendCharge.Target.USER_DAY, user, 20_810L, T0, 0.25, 35);

        storeRunningAfterDelete(() -> store().add(late)).eraseUser(user);
        assertEquals(List.of(late), store().findByUser(user, 10), "the next erasure pass deletes it");

        store().settle(late.id());
        storeRunningAfterDelete(() -> store().add(late)).eraseCharge(late.id());
        assertEquals(List.of(late), store().findByUser(user, 10));

        assertEquals(1L, store().eraseUser(user));
        assertFalse(store().settle(late.id()), "deleted");
    }

    private static ISpendOutboxStore storeRunningAfterDelete(Runnable hook) {
        return new PostgresSpendOutboxStore(instanceOf(HookedDataSource.afterUpdate(createDataSource(), sql -> {
            if (sql.startsWith("DELETE FROM spend_outbox")) {
                hook.run();
            }
        })));
    }

    @Test
    @DisplayName("the sweep of expired tenant charge ids has an index")
    void chargeIdsAreIndexedByExpiry() throws Exception {
        quotaStore(Clock.systemUTC()).getUsage("tenant-index");
        try (var connection = createDataSourceInstance().get().getConnection();
                var statement = connection.createStatement();
                var rows = statement.executeQuery("SELECT 1 FROM pg_indexes WHERE indexname = 'idx_tenant_cost_charges_expiry'")) {
            assertTrue(rows.next());
        }
    }
}
