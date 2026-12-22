/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups.mongo;

import ai.labs.eddi.datastore.mongo.MongoResourceStorageFactory;
import ai.labs.eddi.datastore.mongo.MongoTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("AgentGroupStore on MongoDB — allowedGroupTargets round trip")
class AllowedGroupTargetsMongoContainerTest extends MongoTestBase {

    private AgentGroupStore store;

    @BeforeEach
    void setUp() {
        dropCollections("groups", "groups.history");
        store = new AgentGroupStore(new MongoResourceStorageFactory(getDatabase()), documentBuilder);
    }

    @Test
    @DisplayName("stored and read back; an old document without the field loads")
    void roundTrip() throws Exception {
        AllowedGroupTargetsRoundTrip.assertRoundTrip(store, documentBuilder);
    }
}
