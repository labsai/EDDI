/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.mongo;

import ai.labs.eddi.engine.documents.spend.IDocumentSpendStore;
import ai.labs.eddi.engine.documents.spend.MongoDocumentSpendStore;
import ai.labs.eddi.engine.pricing.ISpendOutboxStore;
import ai.labs.eddi.engine.pricing.MongoSpendOutboxStore;
import ai.labs.eddi.engine.pricing.SpendCharge;
import ai.labs.eddi.engine.pricing.SpendOutboxDrainContract;
import ai.labs.eddi.engine.pricing.SpendOutboxStoreContract;
import ai.labs.eddi.engine.tenancy.ITenantQuotaStore;
import ai.labs.eddi.engine.tenancy.MongoTenantQuotaStore;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;

import java.time.Clock;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("MongoSpendOutboxStore")
class MongoSpendOutboxStoreIT extends MongoTestBase implements SpendOutboxStoreContract, SpendOutboxDrainContract {

    @Override
    public ISpendOutboxStore store() {
        return new MongoSpendOutboxStore(getDatabase());
    }

    @Override
    public ISpendOutboxStore outboxStore() {
        return store();
    }

    @Override
    public ITenantQuotaStore quotaStore(Clock clock) {
        return new MongoTenantQuotaStore(getDatabase(), clock);
    }

    @Override
    public IDocumentSpendStore documentStore() {
        return new MongoDocumentSpendStore(getDatabase());
    }

    @Test
    @DisplayName("a daily charge stored between the erasure's delete and its update keeps its user, so it is still found")
    void lateDailyChargeIsNotAnonymized() {
        String user = "user-" + UUID.randomUUID();
        SpendCharge late = SpendCharge.daily(SpendCharge.Target.USER_DAY, user, 20_810L, T0, 0.25, 35);

        storeRunningAfterDelete(() -> store().add(late)).eraseUser(user);
        assertEquals(List.of(late), store().findByUser(user, 10), "the next erasure pass deletes it");

        store().settle(late.id());
        storeRunningAfterDelete(() -> store().add(late)).eraseCharge(late.id());
        assertEquals(List.of(late), store().findByUser(user, 10));

        assertEquals(1L, store().eraseUser(user));
        assertFalse(store().settle(late.id()), "deleted");
    }

    @SuppressWarnings("unchecked")
    private static ISpendOutboxStore storeRunningAfterDelete(Runnable hook) {
        MongoCollection<Document> real = getDatabase().getCollection("spend_outbox");
        MongoCollection<Document> charges = mock(MongoCollection.class, delegatesTo(real));
        Answer<Object> thenHook = call -> {
            Object result = call.getMethod().invoke(real, call.getArguments());
            hook.run();
            return result;
        };
        doAnswer(thenHook).when(charges).deleteMany(any(Bson.class));
        doAnswer(thenHook).when(charges).deleteOne(any(Bson.class));
        MongoDatabase database = mock(MongoDatabase.class);
        when(database.getCollection("spend_outbox")).thenReturn(charges);
        return new MongoSpendOutboxStore(database);
    }
}
