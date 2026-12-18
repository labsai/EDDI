/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.connections.grants;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;

/**
 * The credential-binding contract against {@link InMemoryConnectionGrantStore}:
 * the token-service tests rely on the double carrying the binding exactly as
 * the real stores do, and {@code MongoConnectionGrantStoreIT} and
 * {@code PostgresConnectionGrantStoreIT} run the same contract against them.
 */
@DisplayName("Connection grant credential binding (in-memory double)")
class InMemoryConnectionGrantStoreBindingTest implements ConnectionGrantCredentialBindingContract {

    private InMemoryConnectionGrantStore store;

    @BeforeEach
    void setUp() {
        store = new InMemoryConnectionGrantStore();
    }

    @Override
    public IConnectionGrantStore grants() {
        return store;
    }
}
