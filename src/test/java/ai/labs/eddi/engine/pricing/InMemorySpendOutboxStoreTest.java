/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.pricing;

import org.junit.jupiter.api.DisplayName;

@DisplayName("InMemorySpendOutboxStore")
class InMemorySpendOutboxStoreTest implements SpendOutboxStoreContract {

    private final ISpendOutboxStore store = new InMemorySpendOutboxStore();

    @Override
    public ISpendOutboxStore store() {
        return store;
    }
}
