/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health.mongo;

import ai.labs.eddi.engine.health.model.HealthOutcome;
import ai.labs.eddi.engine.health.model.HealthOutcomeRevision;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;
import com.mongodb.bulk.BulkWriteResult;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.model.BulkWriteOptions;
import com.mongodb.client.model.DeleteOneModel;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.UpdateOneModel;
import com.mongodb.client.model.WriteModel;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
    @DisplayName("a trim counts the surplus first, selects at most half of it, oldest first, and deletes each only while its revision and "
            + "time are the ones read, so a mark kept again after the selection survives; a round that deletes nothing ends the trim")
    void trimSelectsByRankAndDeletesOnlyUnchangedMarks() {
        MongoCollection<Document> pending = mock(MongoCollection.class);
        FindIterable<Document> found = mock(FindIterable.class);
        when(pending.countDocuments()).thenReturn(7L);
        when(pending.find()).thenReturn(found);
        when(found.projection(any())).thenReturn(found);
        when(found.sort(any())).thenReturn(found);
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
        assertEquals(0, store.trimPendingMarks(3, null));

        verify(found).sort(Sorts.ascending(MongoHealthOutcomeStore.FIELD_AT, "_id"));
        verify(found).limit(2); // a surplus of 4: half of it, so a mark removed meanwhile costs none of the
                                // newest
        ArgumentCaptor<List<WriteModel<Document>>> deletes = ArgumentCaptor.forClass(List.class);
        verify(pending, times(1)).bulkWrite(deletes.capture(), any(BulkWriteOptions.class));
        List<Bson> filters = deletes.getValue().stream().map(w -> ((DeleteOneModel<Document>) w).getFilter()).toList();
        assertEquals(List.of(and(eq("_id", "c1"), eq("revision", "r1"), eq("at", Date.from(at))).toBsonDocument(),
                and(eq("_id", "c2"), eq("revision", null), eq("at", Date.from(at))).toBsonDocument()),
                filters.stream().map(Bson::toBsonDocument).toList());
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("a trim with its budget spent reads and deletes nothing")
    void trimWithoutBudgetDoesNothing() {
        MongoCollection<Document> pending = mock(MongoCollection.class);
        MongoHealthOutcomeStore store = new MongoHealthOutcomeStore(mock(MongoCollection.class), mock(MongoCollection.class), pending);

        assertEquals(0, store.trimPendingMarks(3, Duration.ZERO));

        verify(pending, never()).countDocuments();
        verify(pending, never()).bulkWrite(any(List.class), any(BulkWriteOptions.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("a trim at or below the bound reads no marks")
    void trimAtTheBoundSelectsNothing() {
        MongoCollection<Document> pending = mock(MongoCollection.class);
        when(pending.countDocuments()).thenReturn(3L);
        MongoHealthOutcomeStore store = new MongoHealthOutcomeStore(mock(MongoCollection.class), mock(MongoCollection.class), pending);

        assertEquals(0, store.trimPendingMarks(3, null));

        verify(pending, never()).find();
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("observed sessions are replaced in one bulk write; when every update matched, nothing is read back and nothing lost")
    void observedUpsertsAreOneBulkWrite() {
        MongoCollection<Document> collection = mock(MongoCollection.class);
        BulkWriteResult all = mock(BulkWriteResult.class);
        when(all.getMatchedCount()).thenReturn(2);
        when(collection.bulkWrite(any(List.class), any(BulkWriteOptions.class))).thenReturn(all);
        MongoHealthOutcomeStore store = new MongoHealthOutcomeStore(collection, mock(MongoCollection.class), mock(MongoCollection.class));

        Set<Integer> lost = store.upsert(List.of(session(0), session(1)),
                Map.of(0, new HealthOutcomeRevision(3, null), 1, new HealthOutcomeRevision(1, null)));

        assertTrue(lost.isEmpty());
        ArgumentCaptor<List<WriteModel<Document>>> writes = ArgumentCaptor.forClass(List.class);
        verify(collection, times(1)).bulkWrite(writes.capture(), any(BulkWriteOptions.class));
        assertEquals(2, writes.getValue().size());
        String update = ((UpdateOneModel<Document>) writes.getValue().getFirst()).getUpdatePipeline().getFirst().toBsonDocument().toJson();
        assertTrue(update.contains("\"writeId\""), "each update stamps the call's write id: " + update);
        verify(collection, never()).withReadPreference(any());
        verify(collection, never()).updateOne(any(Bson.class), any(List.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("when fewer updates matched than were sent, the rows holding this call's write id are the written ones; the rest lost "
            + "and are made due in one more bulk write")
    void unmatchedObservedUpsertsAreFoundByTheirWriteId() {
        MongoCollection<Document> collection = mock(MongoCollection.class);
        MongoCollection<Document> primary = mock(MongoCollection.class);
        BulkWriteResult one = mock(BulkWriteResult.class);
        when(one.getMatchedCount()).thenReturn(1);
        ArgumentCaptor<List<WriteModel<Document>>> writes = ArgumentCaptor.forClass(List.class);
        when(collection.bulkWrite(writes.capture(), any(BulkWriteOptions.class))).thenReturn(one);
        when(collection.withReadPreference(ReadPreference.primary())).thenReturn(primary);
        FindIterable<Document> found = mock(FindIterable.class);
        when(primary.find(any(Bson.class))).thenReturn(found);
        when(found.projection(any())).thenReturn(found);
        Iterator<Document> rows = List.of(new Document("_id", "c1|0")).iterator();
        MongoCursor<Document> cursor = mock(MongoCursor.class);
        when(cursor.hasNext()).thenAnswer(inv -> rows.hasNext());
        when(cursor.next()).thenAnswer(inv -> rows.next());
        when(found.iterator()).thenReturn(cursor);
        MongoHealthOutcomeStore store = new MongoHealthOutcomeStore(collection, mock(MongoCollection.class), mock(MongoCollection.class));

        Set<Integer> lost = store.upsert(List.of(session(0), session(1)),
                Map.of(0, new HealthOutcomeRevision(3, null), 1, new HealthOutcomeRevision(1, null)));

        assertEquals(Set.of(1), lost);
        ArgumentCaptor<Bson> readBack = ArgumentCaptor.forClass(Bson.class);
        verify(primary).find(readBack.capture());
        assertTrue(readBack.getValue().toBsonDocument().toJson().contains("\"writeId\""), readBack.getValue().toBsonDocument().toJson());
        List<WriteModel<Document>> due = writes.getAllValues().get(1);
        assertEquals(1, due.size(), "only the session that lost is made due");
        assertEquals(eq("_id", "c1|1").toBsonDocument(), ((UpdateOneModel<Document>) due.getFirst()).getFilter().toBsonDocument());
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("the observed deletes are one bulk write, each still conditional on its own row; unobserved sessions are not sent")
    void observedDeletesAreOneBulkWrite() {
        MongoCollection<Document> collection = mock(MongoCollection.class);
        BulkWriteResult result = mock(BulkWriteResult.class);
        when(result.getDeletedCount()).thenReturn(1);
        ArgumentCaptor<List<WriteModel<Document>>> writes = ArgumentCaptor.forClass(List.class);
        when(collection.bulkWrite(writes.capture(), any(BulkWriteOptions.class))).thenReturn(result);
        MongoHealthOutcomeStore store = new MongoHealthOutcomeStore(collection, mock(MongoCollection.class), mock(MongoCollection.class));

        assertEquals(1, store.deleteObservedSessions("c1", List.of(0, 1, 2), Map.of(0, new HealthOutcomeRevision(3, null),
                2, new HealthOutcomeRevision(1, null))));
        assertEquals(0, store.deleteObservedSessions("c1", List.of(5), Map.of(0, new HealthOutcomeRevision(3, null))));

        verify(collection, times(1)).bulkWrite(any(List.class), any(BulkWriteOptions.class));
        assertEquals(2, writes.getValue().size());
        assertTrue(writes.getValue().stream().allMatch(w -> w instanceof DeleteOneModel));
    }

    private static HealthOutcome session(int sessionNo) {
        Instant at = Instant.parse("2026-11-10T10:00:00Z");
        return new HealthOutcome("c1", sessionNo, "agent-1", 1, "user-1", "interactive", true, at, at, 2, 0.0, 0, "SUCCEEDED", "explicit", false,
                at.atZone(ZoneOffset.UTC).toLocalDate(), null, 0, List.of(), at);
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
