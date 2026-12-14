/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.connections.names;

import org.junit.jupiter.api.DisplayName;

/**
 * The claim-store contract against the in-memory model the import tests use, so
 * the model behaves like the databases it stands in for.
 */
@DisplayName("InMemoryConnectionNameClaimStore — the name-claim contract")
class InMemoryConnectionNameClaimStoreContractTest implements ConnectionNameClaimStoreContract {

    private final InMemoryConnectionNameClaimStore store = new InMemoryConnectionNameClaimStore();

    @Override
    public IConnectionNameClaimStore store() {
        return store;
    }
}
