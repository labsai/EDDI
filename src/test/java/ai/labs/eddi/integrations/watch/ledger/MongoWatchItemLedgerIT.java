/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.watch.ledger;

import ai.labs.eddi.datastore.mongo.MongoTestBase;
import org.bson.Document;
import org.junit.jupiter.api.BeforeAll;

/** {@link WatchItemLedgerContract} against MongoDB (Testcontainers). */
class MongoWatchItemLedgerIT extends MongoTestBase implements WatchItemLedgerContract {

    private static MongoWatchItemLedger store;

    @BeforeAll
    static void createStore() {
        store = new MongoWatchItemLedger(getDatabase());
    }

    @Override
    public IWatchItemLedger ledger() {
        return store;
    }

    @Override
    public IWatchItemLedger otherLedger() {
        return new MongoWatchItemLedger(getDatabase());
    }

    @Override
    public void clear() {
        getDatabase().getCollection(MongoWatchItemLedger.COLLECTION).deleteMany(new Document());
        getDatabase().getCollection(MongoWatchItemLedger.LOCKS).deleteMany(new Document());
    }
}
