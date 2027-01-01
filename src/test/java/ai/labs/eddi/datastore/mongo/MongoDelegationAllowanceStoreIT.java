/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.mongo;

import ai.labs.eddi.engine.delegation.DelegationAllowanceStoreContract;
import ai.labs.eddi.engine.delegation.IDelegationAllowanceStore;
import ai.labs.eddi.engine.delegation.MongoDelegationAllowanceStore;
import org.junit.jupiter.api.DisplayName;

@DisplayName("MongoDelegationAllowanceStore")
class MongoDelegationAllowanceStoreIT extends MongoTestBase implements DelegationAllowanceStoreContract {

    @Override
    public IDelegationAllowanceStore store() {
        return new MongoDelegationAllowanceStore(getDatabase());
    }
}
