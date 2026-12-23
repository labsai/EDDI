/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.engine.documents.spend.IDocumentSpendStore;
import ai.labs.eddi.engine.documents.spend.PostgresDocumentSpendStore;
import ai.labs.eddi.engine.pricing.ISpendOutboxStore;
import ai.labs.eddi.engine.pricing.PostgresSpendOutboxStore;
import ai.labs.eddi.engine.pricing.SpendOutboxDrainContract;
import ai.labs.eddi.engine.pricing.SpendOutboxStoreContract;
import ai.labs.eddi.engine.tenancy.ITenantQuotaStore;
import ai.labs.eddi.engine.tenancy.PostgresTenantQuotaStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;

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
    @DisplayName("the sweep of old tenant charge ids has an index")
    void chargeIdsAreIndexedByAge() throws Exception {
        quotaStore(Clock.systemUTC()).getUsage("tenant-index");
        try (var connection = createDataSourceInstance().get().getConnection();
                var statement = connection.createStatement();
                var rows = statement.executeQuery("SELECT 1 FROM pg_indexes WHERE indexname = 'idx_tenant_cost_charges_applied'")) {
            assertTrue(rows.next());
        }
    }
}
