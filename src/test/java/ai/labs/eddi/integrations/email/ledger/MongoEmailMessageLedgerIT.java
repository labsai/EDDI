/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.ledger;

import ai.labs.eddi.integrations.email.sendout.EmailSendOutErasureContract;
import ai.labs.eddi.datastore.mongo.MongoTestBase;
import org.bson.Document;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link EmailMessageLedgerContract} against MongoDB (Testcontainers). */
class MongoEmailMessageLedgerIT extends MongoTestBase implements EmailMessageLedgerContract, EmailSendOutErasureContract, EmailLedgerLogContract {

    private static MongoEmailMessageLedger store;

    @BeforeAll
    static void createStore() {
        // No late index build: the contract runs without those indexes, as on an
        // upgrading node whose background build has not finished.
        store = new MongoEmailMessageLedger(getDatabase(), task -> {
        });
    }

    @Test
    void lateIndexBuildCreatesTheThreadAndMailLogIndexes() {
        var collection = getDatabase().getCollection(MongoEmailMessageLedger.COLLECTION);
        MongoEmailMessageLedger.buildLateIndexes(collection);

        Set<String> names = new HashSet<>();
        for (Document index : collection.listIndexes()) {
            names.add(index.getString("name"));
        }
        assertTrue(names.containsAll(Set.of("idx_email_ledger_thread", "idx_email_ledger_integration_created")), names.toString());
    }

    @Override
    public IEmailMessageLedger ledger() {
        return store;
    }

    @Override
    public void clear() {
        getDatabase().getCollection(MongoEmailMessageLedger.COLLECTION).deleteMany(new Document());
        getDatabase().getCollection(MongoEmailMessageLedger.RECIPIENTS_COLLECTION).deleteMany(new Document());
    }

    @Override
    public Set<String> storedFieldNames() {
        Set<String> names = new HashSet<>();
        for (Document document : getDatabase().getCollection(MongoEmailMessageLedger.COLLECTION).find()) {
            for (String key : document.keySet()) {
                names.add(key.replace("_", "").toLowerCase(Locale.ROOT));
            }
        }
        return names;
    }
}
