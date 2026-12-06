/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health.mongo;

import ai.labs.eddi.engine.health.HealthStoreException;
import ai.labs.eddi.engine.health.model.HealthEvent;
import com.mongodb.MongoBulkWriteException;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.bulk.BulkWriteError;
import com.mongodb.bulk.WriteConcernError;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.InsertManyOptions;
import org.bson.BsonDocument;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("MongoHealthEventStore — committed erasure counts and bulk insert failures")
class MongoHealthEventStoreTest {

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("countByUserId and countByConversationId read the primary at majority, never the client default")
    void erasureCountsAreCommitted() {
        MongoCollection<Document> collection = mock(MongoCollection.class);
        MongoCollection<Document> primary = mock(MongoCollection.class);
        MongoCollection<Document> committed = mock(MongoCollection.class);
        when(collection.withReadPreference(ReadPreference.primary())).thenReturn(primary);
        when(primary.withReadConcern(ReadConcern.MAJORITY)).thenReturn(committed);
        when(committed.countDocuments(any(Bson.class))).thenReturn(2L, 3L);
        MongoHealthEventStore store = new MongoHealthEventStore(collection);

        assertEquals(2L, store.countByUserId("user"));
        assertEquals(3L, store.countByConversationId("conv"));
        verify(collection, never()).countDocuments(any(Bson.class));
    }

    private static HealthEvent event(String id) {
        Instant at = Instant.parse("2026-11-10T10:00:00Z");
        return new HealthEvent(id, "i", "agent", "x", null, null, "c1", null, at, at, LocalDate.of(2026, 11, 10), HealthEvent.PENDING, null, null,
                null, null, null, null);
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("a bulk insert whose write concern failed throws — even without a write error — so the sender retries")
    void writeConcernFailureThrows() {
        MongoCollection<Document> collection = mock(MongoCollection.class);
        MongoBulkWriteException failure = mock(MongoBulkWriteException.class);
        when(failure.getWriteErrors()).thenReturn(List.of());
        when(failure.getWriteConcernError()).thenReturn(new WriteConcernError(64, "WriteConcernFailed", "waiting for replication timed out",
                new BsonDocument()));
        when(collection.insertMany(anyList(), any(InsertManyOptions.class))).thenThrow(failure);
        MongoHealthEventStore store = new MongoHealthEventStore(collection);
        assertThrows(HealthStoreException.class, () -> store.insert(List.of(event("e1"))));
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("a bulk insert that only hit duplicates counts the new ones")
    void duplicatesOnlyCounted() {
        MongoCollection<Document> collection = mock(MongoCollection.class);
        MongoBulkWriteException failure = mock(MongoBulkWriteException.class);
        when(failure.getWriteErrors()).thenReturn(List.of(new BulkWriteError(11000, "duplicate key", new BsonDocument(), 0)));
        when(failure.getWriteConcernError()).thenReturn(null);
        when(collection.insertMany(anyList(), any(InsertManyOptions.class))).thenThrow(failure);
        MongoHealthEventStore store = new MongoHealthEventStore(collection);
        assertEquals(1, store.insert(List.of(event("e1"), event("e2"))));
    }
}
