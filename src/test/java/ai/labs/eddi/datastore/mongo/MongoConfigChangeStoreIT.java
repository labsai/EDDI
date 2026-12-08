/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.mongo;

import ai.labs.eddi.configs.changes.ConfigChangeStoreContract;
import ai.labs.eddi.configs.changes.IConfigChangeStore;
import ai.labs.eddi.configs.changes.mongo.ConfigChangeStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;

@DisplayName("Config change store (MongoDB)")
class MongoConfigChangeStoreIT extends MongoTestBase implements ConfigChangeStoreContract {

    private ConfigChangeStore store;

    @BeforeEach
    void setUp() {
        dropCollections("configchanges");
        store = new ConfigChangeStore(getDatabase());
    }

    @Override
    public IConfigChangeStore changeStore() {
        return store;
    }
}
