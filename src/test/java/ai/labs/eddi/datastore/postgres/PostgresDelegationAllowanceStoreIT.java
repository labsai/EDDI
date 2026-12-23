/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.engine.delegation.DelegationAllowanceStoreContract;
import ai.labs.eddi.engine.delegation.IDelegationAllowanceStore;
import ai.labs.eddi.engine.delegation.PostgresDelegationAllowanceStore;
import org.junit.jupiter.api.DisplayName;

@DisplayName("PostgresDelegationAllowanceStore")
class PostgresDelegationAllowanceStoreIT extends PostgresTestBase implements DelegationAllowanceStoreContract {

    private final IDelegationAllowanceStore store = new PostgresDelegationAllowanceStore(createDataSourceInstance());

    @Override
    public IDelegationAllowanceStore store() {
        return store;
    }
}
