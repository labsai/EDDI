/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health.mongo;

import ai.labs.eddi.engine.health.HealthStoreException;
import ai.labs.eddi.engine.health.IHealthOutcomeStore.PendingMark;
import ai.labs.eddi.engine.health.model.HealthOutcome;
import ai.labs.eddi.engine.health.model.HealthOutcomeRevision;
import com.mongodb.MongoBulkWriteException;
import com.mongodb.MongoWriteException;
import com.mongodb.WriteError;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.ServerAddress;
import com.mongodb.bulk.WriteConcernError;
import com.mongodb.bulk.BulkWriteError;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;
import com.mongodb.bulk.BulkWriteResult;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.model.BulkWriteOptions;
import com.mongodb.client.model.DeleteOneModel;
import com.mongodb.client.model.InsertOneModel;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.UpdateOneModel;
import com.mongodb.client.model.WriteModel;
import com.mongodb.client.result.UpdateResult;
import org.bson.BsonDocument;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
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
        // The trim reads the primary.
        when(pending.withReadPreference(ReadPreference.primary())).thenReturn(pending);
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

        verify(pending).withReadPreference(ReadPreference.primary());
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
        // The trim reads the primary.
        when(pending.withReadPreference(ReadPreference.primary())).thenReturn(pending);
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
        // The trim reads the primary.
        when(pending.withReadPreference(ReadPreference.primary())).thenReturn(pending);
        when(pending.countDocuments()).thenReturn(3L);
        MongoHealthOutcomeStore store = new MongoHealthOutcomeStore(mock(MongoCollection.class), mock(MongoCollection.class), pending);

        assertEquals(0, store.trimPendingMarks(3, null));

        verify(pending, never()).find();
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("each observed session is one conditional update whose own matched count decides: a later replacement of a written row "
            + "cannot turn it into a loss, and only the session whose update matched nothing is made due")
    void observedUpsertsAreDecidedPerOperation() {
        MongoCollection<Document> collection = mock(MongoCollection.class);
        when(collection.updateOne(any(Bson.class), any(List.class))).thenAnswer(inv -> {
            String filter = ((Bson) inv.getArgument(0)).toBsonDocument().toJson();
            return UpdateResult.acknowledged(filter.contains("c1|0") ? 1 : 0, filter.contains("c1|0") ? 1L : 0L, null);
        });
        ArgumentCaptor<List<WriteModel<Document>>> writes = ArgumentCaptor.forClass(List.class);
        when(collection.bulkWrite(writes.capture(), any(BulkWriteOptions.class))).thenReturn(mock(BulkWriteResult.class));
        MongoHealthOutcomeStore store = new MongoHealthOutcomeStore(collection, mock(MongoCollection.class), mock(MongoCollection.class));

        Set<Integer> lost = store.upsert(List.of(session(0), session(1)),
                Map.of(0, new HealthOutcomeRevision(3, null), 1, new HealthOutcomeRevision(1, null)));

        assertEquals(Set.of(1), lost);
        verify(collection, times(2)).updateOne(any(Bson.class), any(List.class));
        verify(collection, never()).withReadPreference(any());
        List<WriteModel<Document>> due = writes.getValue();
        assertEquals(1, due.size(), "only the session that lost is made due");
        assertEquals(eq("_id", "c1|1").toBsonDocument(), ((UpdateOneModel<Document>) due.getFirst()).getFilter().toBsonDocument());
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("when an observed session lost, the evaluation's new sessions are not inserted: its view of the boundaries is outdated")
    void insertsFollowOnlyAnUncontendedUpdate() {
        MongoCollection<Document> collection = mock(MongoCollection.class);
        when(collection.updateOne(any(Bson.class), any(List.class))).thenReturn(UpdateResult.acknowledged(0, 0L, null));
        ArgumentCaptor<List<WriteModel<Document>>> writes = ArgumentCaptor.forClass(List.class);
        when(collection.bulkWrite(writes.capture(), any(BulkWriteOptions.class))).thenReturn(mock(BulkWriteResult.class));
        MongoHealthOutcomeStore store = new MongoHealthOutcomeStore(collection, mock(MongoCollection.class), mock(MongoCollection.class));

        assertEquals(Set.of(0, 10), store.upsert(List.of(session(0), session(10)), Map.of(0, new HealthOutcomeRevision(3, null))));

        assertTrue(writes.getAllValues().stream().flatMap(List::stream).noneMatch(w -> w instanceof InsertOneModel), "nothing inserted");
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("a session stored meanwhile that the evaluation did not observe refuses its inserts and makes the conversation due")
    void unobservedSessionRefusesTheInserts() {
        MongoCollection<Document> collection = committedSessions(List.of(0, 8));
        when(collection.updateOne(any(Bson.class), any(List.class))).thenReturn(UpdateResult.acknowledged(1, 1L, null));
        ArgumentCaptor<List<WriteModel<Document>>> writes = ArgumentCaptor.forClass(List.class);
        when(collection.bulkWrite(writes.capture(), any(BulkWriteOptions.class))).thenReturn(mock(BulkWriteResult.class));
        MongoHealthOutcomeStore store = new MongoHealthOutcomeStore(collection, mock(MongoCollection.class), mock(MongoCollection.class));

        assertEquals(Set.of(10), store.upsert(List.of(session(0), session(10)), Map.of(0, new HealthOutcomeRevision(3, null))));

        assertTrue(writes.getAllValues().stream().flatMap(List::stream).noneMatch(w -> w instanceof InsertOneModel), "nothing inserted");
        verify(collection).updateMany(any(Bson.class), any(List.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("an uncontended evaluation inserts its new sessions in session order, each at a fresh revision, in one ordered write")
    void uncontendedInsertsAreOrdered() {
        MongoCollection<Document> collection = committedSessions(List.of());
        ArgumentCaptor<List<WriteModel<Document>>> writes = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<BulkWriteOptions> options = ArgumentCaptor.forClass(BulkWriteOptions.class);
        when(collection.bulkWrite(writes.capture(), options.capture())).thenReturn(mock(BulkWriteResult.class));
        MongoHealthOutcomeStore store = new MongoHealthOutcomeStore(collection, mock(MongoCollection.class), mock(MongoCollection.class));

        assertEquals(Set.of(), store.upsert(List.of(session(3), session(0)), Map.of()));

        List<Document> inserted = writes.getValue().stream().map(w -> ((InsertOneModel<Document>) w).getDocument()).toList();
        assertEquals(List.of("c1|0", "c1|3"), inserted.stream().map(d -> d.getString("_id")).toList());
        assertTrue(options.getValue().isOrdered());
        long first = inserted.get(0).getLong(MongoHealthOutcomeStore.FIELD_REVISION);
        assertTrue(first > 1, "not the 1 every insert used to start at: " + first);
        verify(collection, never()).updateMany(any(Bson.class), any(List.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("an ordered insert stopped by a duplicate key loses that session and every one after it")
    void duplicateStopsTheInserts() {
        MongoCollection<Document> collection = committedSessions(List.of());
        BulkWriteError duplicate = new BulkWriteError(11000, "duplicate key", new BsonDocument(), 1);
        when(collection.bulkWrite(any(List.class), any(BulkWriteOptions.class)))
                .thenThrow(new MongoBulkWriteException(BulkWriteResult.acknowledged(1, 0, 0, 0, List.of(), List.of()), List.of(duplicate), null,
                        new ServerAddress(), Set.of()))
                .thenReturn(mock(BulkWriteResult.class));
        MongoHealthOutcomeStore store = new MongoHealthOutcomeStore(collection, mock(MongoCollection.class), mock(MongoCollection.class));

        assertEquals(Set.of(1, 2), store.upsert(List.of(session(0), session(1), session(2)), Map.of()));
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("a write-concern error of the inserts is rethrown: unacknowledged rows are not a complete insert")
    void writeConcernErrorIsNotSuccess() {
        MongoCollection<Document> collection = committedSessions(List.of());
        when(collection.bulkWrite(any(List.class), any(BulkWriteOptions.class)))
                .thenThrow(new MongoBulkWriteException(BulkWriteResult.acknowledged(1, 0, 0, 0, List.of(), List.of()), List.of(),
                        new WriteConcernError(64, "", "waiting for replication timed out", new BsonDocument()), new ServerAddress(), Set.of()));
        MongoHealthOutcomeStore store = new MongoHealthOutcomeStore(collection, mock(MongoCollection.class), mock(MongoCollection.class));

        assertThrows(HealthStoreException.class, () -> store.upsert(List.of(session(0)), Map.of()));
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("while another node holds the removal lease, a trim removes nothing within its budget and a replay leaves its marks")
    void removalLeaseHeldElsewhere() {
        MongoCollection<Document> state = mock(MongoCollection.class);
        MongoCollection<Document> pending = mock(MongoCollection.class);
        // The trim reads the primary.
        when(pending.withReadPreference(ReadPreference.primary())).thenReturn(pending);
        when(state.updateOne(any(Bson.class), any(Bson.class), any(UpdateOptions.class)))
                .thenThrow(new MongoWriteException(new WriteError(11000, "duplicate key", new BsonDocument()), new ServerAddress(), Set.of()));
        MongoHealthOutcomeStore store = new MongoHealthOutcomeStore(mock(MongoCollection.class), state, pending);

        assertEquals(0, store.trimPendingMarks(3, Duration.ofMillis(150)));
        store.deletePendingMarks(List.of(new PendingMark("c1", Instant.parse("2026-11-10T10:00:00Z"), "r1")));

        verify(pending, never()).countDocuments();
        verify(pending, never()).bulkWrite(any(List.class), any(BulkWriteOptions.class));
    }

    /**
     * A collection whose committed read of a conversation's revisions answers these
     * sessions.
     */
    @SuppressWarnings("unchecked")
    private static MongoCollection<Document> committedSessions(List<Integer> sessions) {
        MongoCollection<Document> collection = mock(MongoCollection.class);
        MongoCollection<Document> primary = mock(MongoCollection.class);
        MongoCollection<Document> committed = mock(MongoCollection.class);
        when(collection.withReadPreference(ReadPreference.primary())).thenReturn(primary);
        when(primary.withReadConcern(ReadConcern.MAJORITY)).thenReturn(committed);
        FindIterable<Document> found = mock(FindIterable.class);
        when(committed.find(any(Bson.class))).thenReturn(found);
        when(found.projection(any())).thenReturn(found);
        when(found.iterator()).thenAnswer(inv -> {
            Iterator<Document> rows = sessions.stream().map(n -> new Document(MongoHealthOutcomeStore.FIELD_SESSION, n)
                    .append(MongoHealthOutcomeStore.FIELD_REVISION, 5L)).iterator();
            MongoCursor<Document> cursor = mock(MongoCursor.class);
            when(cursor.hasNext()).thenAnswer(i -> rows.hasNext());
            when(cursor.next()).thenAnswer(i -> rows.next());
            return cursor;
        });
        return collection;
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
