/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.watch.ledger;

import ai.labs.eddi.datastore.mongo.MongoTestBase;
import org.bson.Document;
import org.junit.jupiter.api.BeforeAll;

/** {@link WatchStateStoreContract} against MongoDB (Testcontainers). */
class MongoWatchStateStoreIT extends MongoTestBase implements WatchStateStoreContract {

    private static MongoWatchStateStore store;

    @BeforeAll
    static void createStore() {
        store = new MongoWatchStateStore(getDatabase());
    }

    @Override
    public IWatchStateStore store() {
        return store;
    }

    @Override
    public IWatchStateStore otherStore() {
        return new MongoWatchStateStore(getDatabase());
    }

    @Override
    public void clear() {
        for (String collection : new String[]{MongoWatchStateStore.SOURCES, MongoWatchStateStore.USAGE, MongoWatchStateStore.NOTICES,
                MongoWatchStateStore.COSTS}) {
            getDatabase().getCollection(collection).deleteMany(new Document());
        }
    }
}
