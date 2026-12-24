/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.ledger;

import ai.labs.eddi.integrations.email.sendout.EmailSendOutErasureContract;
import ai.labs.eddi.integrations.email.sendout.EmailSendOutRerunContract;
import ai.labs.eddi.datastore.mongo.MongoTestBase;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.Direction;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.Kind;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.LedgerEntry;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.State;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

/** {@link EmailMessageLedgerContract} against MongoDB (Testcontainers). */
class MongoEmailMessageLedgerIT extends MongoTestBase
        implements
            EmailMessageLedgerContract,
            EmailSendOutErasureContract,
            EmailSendOutRerunContract,
            EmailLedgerLogContract {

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

    @Test
    @DisplayName("a completion between the erasure's read and its write keeps the category it recorded")
    @SuppressWarnings("unchecked")
    void erasureKeepsTheCategoryOfACompletionThatRacedIt() {
        clear();
        MongoCollection<Document> real = getDatabase().getCollection(MongoEmailMessageLedger.COLLECTION);
        MongoCollection<Document> rows = mock(MongoCollection.class, delegatesTo(real));
        MongoDatabase database = mock(MongoDatabase.class, delegatesTo(getDatabase()));
        doReturn(rows).when(database).getCollection(MongoEmailMessageLedger.COLLECTION);
        var racing = new MongoEmailMessageLedger(database, task -> {
        });
        Instant now = EmailLedgerLogContract.T0;
        LedgerEntry row = new LedgerEntry("raced-row", "int-race", Kind.SENDOUT, Direction.OUT, "<raced@company.com>", null, "sendout:agent",
                IEmailMessageLedger.sendOutKey("call", "mail"), "jane@customer.com", State.PENDING, 1, now, "claim", null, null, now, now,
                now.plusSeconds(3600), "sendout");
        assertTrue(store.insertIfAbsent(row));
        doAnswer(call -> {
            assertTrue(store.complete(row.id(), "claim", State.FAILED, null, "CONNECT: refused jane@customer.com", now));
            return real.updateOne(call.<Bson>getArgument(0), call.<List<Bson>>getArgument(1));
        }).when(rows).updateOne(any(Bson.class), anyList());

        assertEquals(1, racing.deleteByRecipient("jane@customer.com"));

        LedgerEntry stripped = store.findById(row.id()).orElseThrow();
        assertEquals(State.FAILED, stripped.state());
        assertEquals("CONNECT", stripped.lastError());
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

    @Override
    public void storeKind(String id, String kind) {
        getDatabase().getCollection(MongoEmailMessageLedger.COLLECTION).updateOne(new Document(MongoEmailMessageLedger.F_ID, id),
                new Document("$set", new Document(MongoEmailMessageLedger.F_KIND, kind)));
    }
}
