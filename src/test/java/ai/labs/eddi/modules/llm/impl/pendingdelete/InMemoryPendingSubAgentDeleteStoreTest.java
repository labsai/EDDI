/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl.pendingdelete;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;

/**
 * Keeps the unit tests' double honest: it passes the same contract as the
 * MongoDB and PostgreSQL stores' ITs.
 */
@DisplayName("InMemoryPendingSubAgentDeleteStore")
class InMemoryPendingSubAgentDeleteStoreTest implements PendingSubAgentDeleteStoreContract {

    private IPendingSubAgentDeleteStore store;

    @BeforeEach
    void setUp() {
        store = new InMemoryPendingSubAgentDeleteStore();
    }

    @Override
    public IPendingSubAgentDeleteStore store() {
        return store;
    }
}
