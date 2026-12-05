/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health.mongo;

import ai.labs.eddi.engine.health.model.HealthTurnAggregate;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.result.UpdateResult;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("MongoHealthDailyStore — the day's claim fences replaceDay")
class MongoHealthDailyStoreTest {

    private static final LocalDate DAY = LocalDate.of(2026, 11, 10);

    private MongoCollection<Document> collection;
    private MongoHealthDailyStore store;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        collection = mock(MongoCollection.class);
        store = new MongoHealthDailyStore(collection);
    }

    private static HealthTurnAggregate row() {
        return new HealthTurnAggregate("agent", 1, "api", DAY, 3, 1, 1, 0, Map.of(), 0, 0, Map.of(), 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                List.of(), 4000, 0, 0);
    }

    @Test
    @DisplayName("the replace is one update of the day's document, filtered on the claimed generation")
    void replaceFiltersOnGeneration() {
        ArgumentCaptor<Bson> filter = ArgumentCaptor.forClass(Bson.class);
        ArgumentCaptor<Bson> update = ArgumentCaptor.forClass(Bson.class);
        when(collection.updateOne(filter.capture(), update.capture())).thenReturn(UpdateResult.acknowledged(1, 1L, null));

        assertTrue(store.replaceDay("agent", DAY, 4, List.of(row())));

        String json = filter.getValue().toBsonDocument().toJson();
        assertTrue(json.contains("\"_id\": \"agent|2026-11-10\""), json);
        assertTrue(json.contains("\"generation\": 4"), json);
        assertTrue(update.getValue().toBsonDocument().toJson().contains("\"$set\": {\"rows\": [{\"agentVersion\": 1, \"origin\": \"api\""));
    }

    @Test
    @DisplayName("a claim superseded by a newer one matches no document and stores nothing")
    void superseded() {
        when(collection.updateOne(any(Bson.class), any(Bson.class))).thenReturn(UpdateResult.acknowledged(0, 0L, null));
        assertFalse(store.replaceDay("agent", DAY, 4, List.of(row())));
    }

    @Test
    @DisplayName("a claim increments the day's generation, creating the day if needed, and returns the new value")
    void claim() {
        ArgumentCaptor<Bson> update = ArgumentCaptor.forClass(Bson.class);
        when(collection.findOneAndUpdate(any(Bson.class), update.capture(), any(FindOneAndUpdateOptions.class)))
                .thenReturn(new Document("generation", 5L));

        assertEquals(5L, store.claimDay("agent", DAY));

        String json = update.getValue().toBsonDocument().toJson();
        assertTrue(json.contains("\"$inc\": {\"generation\": 1}"), json);
        verify(collection).findOneAndUpdate(any(Bson.class), any(Bson.class), any(FindOneAndUpdateOptions.class));
    }
}
