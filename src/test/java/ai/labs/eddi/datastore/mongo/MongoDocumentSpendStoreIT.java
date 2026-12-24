/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.mongo;

import ai.labs.eddi.engine.documents.spend.DocumentSpendStoreContract;
import ai.labs.eddi.engine.documents.spend.DocumentSpendStoreException;
import ai.labs.eddi.engine.documents.spend.IDocumentSpendStore;
import ai.labs.eddi.engine.documents.spend.IDocumentSpendStore.SubjectKind;
import ai.labs.eddi.engine.documents.spend.MongoDocumentSpendStore;
import com.mongodb.MongoException;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link MongoDocumentSpendStore} against a real MongoDB (Testcontainers): the
 * shared {@link DocumentSpendStoreContract} (atomic increments under
 * concurrency, retention, erasure) plus the indexes and the TTL backstop.
 */
@DisplayName("MongoDocumentSpendStore")
class MongoDocumentSpendStoreIT extends MongoTestBase implements DocumentSpendStoreContract {

    private static final String COLLECTION = "document_spend_days";

    private IDocumentSpendStore store;

    @BeforeEach
    void setUp() {
        store = new MongoDocumentSpendStore(getDatabase());
    }

    @Override
    public IDocumentSpendStore store() {
        return store;
    }

    @Test
    void createsTheLookupIndexesAndTheTtlBackstopOnFirstUse() {
        store.spent(SubjectKind.USER, "index-probe", TODAY);
        List<Document> indexes = getDatabase().getCollection(COLLECTION).listIndexes().into(new ArrayList<>());
        List<String> names = indexes.stream().map(index -> index.getString("name")).toList();
        assertTrue(names.containsAll(List.of("idx_document_spend_subject", "idx_document_spend_day", "idx_document_spend_ttl")), names.toString());
        Document ttl = indexes.stream().filter(index -> "idx_document_spend_ttl".equals(index.getString("name"))).findFirst().orElseThrow();
        assertEquals(0L, ((Number) ttl.get("expireAfterSeconds")).longValue());
    }

    @Test
    @DisplayName("a charge whose removal failed while deleting the empty bucket is finished by a retry, and taken off once")
    void removalIsRetrySafe() {
        String user = DocumentSpendStoreContract.fresh("user-");
        String other = DocumentSpendStoreContract.fresh("user-");
        String charge = DocumentSpendStoreContract.fresh("charge-");
        store.addOnce(charge, SubjectKind.USER, user, TODAY, 1.0, TODAY - 34);
        store.addOnce(DocumentSpendStoreContract.fresh("charge-"), SubjectKind.USER, other, TODAY, 2.0, TODAY - 34);
        IDocumentSpendStore failing = failingFirstDeletion();

        assertThrows(DocumentSpendStoreException.class, () -> failing.removeUserCharge(charge, TODAY, 1.0));
        failing.removeUserCharge(charge, TODAY, 1.0);

        assertTrue(store.findBySubject(SubjectKind.USER, user, 1).isEmpty(), "no empty bucket is left with the user's id");
        assertEquals(2.0, store.spent(SubjectKind.USER, other, TODAY), 1e-12);
    }

    @SuppressWarnings("unchecked")
    private static IDocumentSpendStore failingFirstDeletion() {
        MongoCollection<Document> real = getDatabase().getCollection(COLLECTION);
        MongoCollection<Document> days = mock(MongoCollection.class, delegatesTo(real));
        AtomicBoolean failed = new AtomicBoolean();
        Answer<Object> failOnce = call -> {
            if (failed.compareAndSet(false, true)) {
                throw new MongoException("primary stepped down");
            }
            return call.getMethod().invoke(real, call.getArguments());
        };
        doAnswer(failOnce).when(days).deleteMany(any(Bson.class));
        doAnswer(failOnce).when(days).deleteOne(any(Bson.class));
        MongoDatabase database = mock(MongoDatabase.class);
        when(database.getCollection(COLLECTION)).thenReturn(days);
        return new MongoDocumentSpendStore(database);
    }

    @Test
    void onlyAChargeWithAnIdIsRemembered() {
        String root = DocumentSpendStoreContract.fresh("root-");
        store.add(SubjectKind.DOCUMENT, root, TODAY, 0.0, TODAY - 34);
        store.addOnce("charge-1", SubjectKind.DOCUMENT, root, TODAY, 0.0, TODAY - 34);
        Document stored = getDatabase().getCollection(COLLECTION).find(new Document("subject", root)).first();
        assertEquals(List.of("charge-1"), stored.getList("charges", String.class));
        assertEquals(2L, stored.getLong("calls"));
    }

    @Test
    void aBucketExpiresWhenItLeavesTheRetention() {
        String user = DocumentSpendStoreContract.fresh("user-");
        store.add(SubjectKind.USER, user, TODAY, 1.0, TODAY - 34);
        Document stored = getDatabase().getCollection(COLLECTION).find(new Document("subject", user)).first();
        Date expected = Date.from(LocalDate.ofEpochDay(TODAY + 35).atStartOfDay(ZoneOffset.UTC).toInstant());
        assertEquals(expected, stored.getDate("expiresAt"), "35 retained days, today included");
    }
}
