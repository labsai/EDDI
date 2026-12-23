/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.mongo;

import ai.labs.eddi.engine.documents.spend.IDocumentSpendStore;
import ai.labs.eddi.engine.documents.spend.MongoDocumentSpendStore;
import ai.labs.eddi.engine.pricing.ISpendOutboxStore;
import ai.labs.eddi.engine.pricing.MongoSpendOutboxStore;
import ai.labs.eddi.engine.pricing.SpendOutboxDrainContract;
import ai.labs.eddi.engine.pricing.SpendOutboxStoreContract;
import ai.labs.eddi.engine.tenancy.ITenantQuotaStore;
import ai.labs.eddi.engine.tenancy.MongoTenantQuotaStore;
import org.junit.jupiter.api.DisplayName;

import java.time.Clock;

@DisplayName("MongoSpendOutboxStore")
class MongoSpendOutboxStoreIT extends MongoTestBase implements SpendOutboxStoreContract, SpendOutboxDrainContract {

    @Override
    public ISpendOutboxStore store() {
        return new MongoSpendOutboxStore(getDatabase());
    }

    @Override
    public ISpendOutboxStore outboxStore() {
        return store();
    }

    @Override
    public ITenantQuotaStore quotaStore(Clock clock) {
        return new MongoTenantQuotaStore(getDatabase(), clock);
    }

    @Override
    public IDocumentSpendStore documentStore() {
        return new MongoDocumentSpendStore(getDatabase());
    }
}
