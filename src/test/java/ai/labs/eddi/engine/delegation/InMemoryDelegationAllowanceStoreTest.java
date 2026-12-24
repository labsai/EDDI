/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.delegation;

import org.junit.jupiter.api.DisplayName;

@DisplayName("InMemoryDelegationAllowanceStore")
class InMemoryDelegationAllowanceStoreTest implements DelegationAllowanceStoreContract {

    private final IDelegationAllowanceStore store = new InMemoryDelegationAllowanceStore();

    @Override
    public IDelegationAllowanceStore store() {
        return store;
    }
}
