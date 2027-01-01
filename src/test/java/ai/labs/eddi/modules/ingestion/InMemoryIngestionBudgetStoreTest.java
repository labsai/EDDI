/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;

/**
 * The in-memory double held to the same contract as the real stores, so a unit
 * test that uses it is not testing something the databases would not do.
 */
@DisplayName("InMemoryIngestionBudgetStore")
class InMemoryIngestionBudgetStoreTest implements IngestionBudgetStoreContract {

    private InMemoryIngestionBudgetStore store;

    @BeforeEach
    void setUp() {
        store = new InMemoryIngestionBudgetStore();
    }

    @Override
    public IIngestionBudgetStore budgetStore() {
        return store;
    }
}
