/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.connections.names;

import ai.labs.eddi.configs.connections.names.IConnectionNameClaimStore.Reliance;
import ai.labs.eddi.datastore.mongo.MongoTestBase;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link MongoConnectionNameClaimStore} against a real MongoDB: the
 * {@link ConnectionNameClaimStoreContract}, plus a claim written before the
 * marks existed.
 */
@DisplayName("MongoConnectionNameClaimStore — reliance and withdrawal")
class MongoConnectionNameClaimStoreIT extends MongoTestBase implements ConnectionNameClaimStoreContract {

    private MongoConnectionNameClaimStore store;

    @BeforeEach
    void setUp() {
        store = new MongoConnectionNameClaimStore(getDatabase());
    }

    @Override
    public IConnectionNameClaimStore store() {
        return store;
    }

    @Test
    @DisplayName("a claim without the mark fields reads as unmarked, and both marks work on it")
    void claimWithoutTheMarkFields() {
        getDatabase().getCollection(MongoConnectionNameClaimStore.COLLECTION)
                .insertOne(new Document("tenantId", "legacy-mongo").append("name", "jira").append("token", "t").append("connectionId", "c1"));

        var claim = store.find("legacy-mongo", "jira").orElseThrow();
        assertTrue(!claim.reliedOn() && !claim.withdrawing() && !claim.abandoned() && claim.reliants().isEmpty());
        assertEquals(Reliance.MARKED, store.markReliedOn("legacy-mongo", "jira", "c1", "import-a"));
        assertEquals(IConnectionNameClaimStore.Withdrawal.LEFT_TO_RELIERS, store.withdraw("legacy-mongo", "jira", "c1"));
        assertTrue(store.releaseReliance("legacy-mongo", "jira", "c1", "import-a"), "the last reliance taken back withdraws it");

        getDatabase().getCollection(MongoConnectionNameClaimStore.COLLECTION)
                .insertOne(new Document("tenantId", "legacy-mongo").append("name", "confluence").append("token", "t").append("connectionId", "c2"));
        assertEquals(IConnectionNameClaimStore.Withdrawal.WITHDRAWN, store.withdraw("legacy-mongo", "confluence", "c2"));
    }
}
