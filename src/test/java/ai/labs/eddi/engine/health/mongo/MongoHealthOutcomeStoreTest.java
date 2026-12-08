/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health.mongo;

import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;
import com.mongodb.bulk.BulkWriteResult;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.model.BulkWriteOptions;
import com.mongodb.client.model.DeleteOneModel;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.WriteModel;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.Date;
import java.util.Iterator;
import java.util.List;

import static com.mongodb.client.model.Filters.and;
import static com.mongodb.client.model.Filters.eq;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("MongoHealthOutcomeStore — which reads go to what has committed")
class MongoHealthOutcomeStoreTest {

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("a conversation's sessions — what a rating mark targets and an evaluation starts from — are read from the primary at "
            + "majority, never the client default")
    void conversationSessionsAreCommitted() {
        MongoCollection<Document> collection = mock(MongoCollection.class);
        MongoCollection<Document> primary = mock(MongoCollection.class);
        MongoCollection<Document> committed = mock(MongoCollection.class);
        when(collection.withReadPreference(ReadPreference.primary())).thenReturn(primary);
        when(primary.withReadConcern(ReadConcern.MAJORITY)).thenReturn(committed);
        FindIterable<Document> found = mock(FindIterable.class);
        MongoCursor<Document> rows = mock(MongoCursor.class);
        when(committed.find(any(Bson.class))).thenReturn(found);
        when(found.sort(any())).thenReturn(found);
        when(found.skip(anyInt())).thenReturn(found);
        when(found.iterator()).thenReturn(rows);
        MongoHealthOutcomeStore store = new MongoHealthOutcomeStore(collection, mock(MongoCollection.class), mock(MongoCollection.class));

        assertTrue(store.findByConversation("c1").isEmpty());

        verify(committed).find(any(Bson.class));
        verify(collection, never()).find(any(Bson.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("a trim selects the surplus by rank (newest first, skipping the bound) and deletes each only while its revision and time "
            + "are the ones read, so a mark kept again after the selection survives; a round that deletes nothing ends the trim")
    void trimSelectsByRankAndDeletesOnlyUnchangedMarks() {
        MongoCollection<Document> pending = mock(MongoCollection.class);
        FindIterable<Document> found = mock(FindIterable.class);
        when(pending.find()).thenReturn(found);
        when(found.projection(any())).thenReturn(found);
        when(found.sort(any())).thenReturn(found);
        when(found.skip(anyInt())).thenReturn(found);
        when(found.limit(anyInt())).thenReturn(found);
        Instant at = Instant.parse("2026-11-10T10:00:00Z");
        List<Document> surplus = List.of(new Document("_id", "c1").append("at", Date.from(at)).append("revision", "r1"),
                new Document("_id", "c2").append("at", Date.from(at)));
        Iterator<Document> rows = surplus.iterator();
        MongoCursor<Document> cursor = mock(MongoCursor.class);
        when(cursor.hasNext()).thenAnswer(inv -> rows.hasNext());
        when(cursor.next()).thenAnswer(inv -> rows.next());
        when(found.iterator()).thenReturn(cursor);
        BulkWriteResult none = mock(BulkWriteResult.class);
        when(pending.bulkWrite(any(List.class), any(BulkWriteOptions.class))).thenReturn(none);
        MongoHealthOutcomeStore store = new MongoHealthOutcomeStore(mock(MongoCollection.class), mock(MongoCollection.class), pending);

        // Both were kept again (or removed) after the selection: nothing deleted.
        assertEquals(0, store.trimPendingMarks(3));

        verify(found).sort(Sorts.descending(MongoHealthOutcomeStore.FIELD_AT, "_id"));
        verify(found).skip(3);
        ArgumentCaptor<List<WriteModel<Document>>> deletes = ArgumentCaptor.forClass(List.class);
        verify(pending, times(1)).bulkWrite(deletes.capture(), any(BulkWriteOptions.class));
        List<Bson> filters = deletes.getValue().stream().map(w -> ((DeleteOneModel<Document>) w).getFilter()).toList();
        assertEquals(List.of(and(eq("_id", "c1"), eq("revision", "r1"), eq("at", Date.from(at))).toBsonDocument(),
                and(eq("_id", "c2"), eq("revision", null), eq("at", Date.from(at))).toBsonDocument()),
                filters.stream().map(Bson::toBsonDocument).toList());
    }

    @Test
    @DisplayName("the revisions an evaluation fences its write on are read from the primary at majority: a lagging secondary would hand "
            + "out an older revision, and the write would lose for nothing")
    void revisionsAreCommitted() {
        MongoCollection<Document> collection = mock(MongoCollection.class);
        MongoCollection<Document> primary = mock(MongoCollection.class);
        MongoCollection<Document> committed = mock(MongoCollection.class);
        when(collection.withReadPreference(ReadPreference.primary())).thenReturn(primary);
        when(primary.withReadConcern(ReadConcern.MAJORITY)).thenReturn(committed);
        FindIterable<Document> found = mock(FindIterable.class);
        MongoCursor<Document> rows = mock(MongoCursor.class);
        when(committed.find(any(Bson.class))).thenReturn(found);
        when(found.projection(any())).thenReturn(found);
        when(found.iterator()).thenReturn(rows);
        MongoHealthOutcomeStore store = new MongoHealthOutcomeStore(collection, mock(MongoCollection.class), mock(MongoCollection.class));

        assertTrue(store.revisions("c1").isEmpty());

        verify(committed).find(any(Bson.class));
        verify(collection, never()).find(any(Bson.class));
    }
}
