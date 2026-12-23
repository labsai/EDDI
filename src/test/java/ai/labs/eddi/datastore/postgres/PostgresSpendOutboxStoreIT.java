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

import java.time.Clock;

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
}
