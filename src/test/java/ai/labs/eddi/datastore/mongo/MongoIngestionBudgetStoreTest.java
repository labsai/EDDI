/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.mongo;

import ai.labs.eddi.modules.ingestion.IIngestionBudgetStore;
import ai.labs.eddi.modules.ingestion.IngestionBudgetStoreContract;
import ai.labs.eddi.modules.ingestion.mongo.MongoIngestionBudgetStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;

/** The shared {@link IngestionBudgetStoreContract} against MongoDB. */
@DisplayName("MongoIngestionBudgetStore")
class MongoIngestionBudgetStoreTest extends MongoTestBase implements IngestionBudgetStoreContract {

    private MongoIngestionBudgetStore store;

    @BeforeEach
    void setUp() {
        dropCollections("rag_ingestion_budgets");
        store = new MongoIngestionBudgetStore(getDatabase());
    }

    @Override
    public IIngestionBudgetStore budgetStore() {
        return store;
    }
}
