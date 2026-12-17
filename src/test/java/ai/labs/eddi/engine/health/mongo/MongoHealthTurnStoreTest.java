/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health.mongo;

import ai.labs.eddi.engine.health.HealthStoreException;
import ai.labs.eddi.engine.health.model.HealthDeletedRows;
import ai.labs.eddi.engine.health.model.HealthFailure;
import ai.labs.eddi.engine.health.model.HealthTurn;
import ai.labs.eddi.engine.health.model.HealthUsagePoint;
import ai.labs.eddi.engine.health.model.HealthUsageQuery;
import com.mongodb.MongoClientSettings;
import com.mongodb.MongoException;
import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.client.AggregateIterable;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.model.UpdateOneModel;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.WriteModel;
import com.mongodb.client.result.DeleteResult;
import com.mongodb.client.result.UpdateResult;
import org.bson.BsonDocument;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("MongoHealthTurnStore — guarded replace, first-recorded day, sticky discard")
class MongoHealthTurnStoreTest {

    private MongoCollection<Document> collection;
    private MongoHealthTurnStore store;

    static HealthTurn turn(boolean discarded) {
        return new HealthTurn("conv", 3, "exec", "agent", 2, 1, "user", "api", LocalDate.of(2026, 11, 10), Instant.parse("2026-11-10T10:00:00Z"),
                Instant.parse("2026-11-10T11:00:00Z"), 0.25, 0.05, 10L, 5L, 15L, 900L, "TURN_ERROR", true,
                List.of(new HealthFailure("TIMEOUT", "m1", "cascade")), true, 2, 1, 4, 3, true, true, true, List.of("greet", "$ask"), discarded);
    }

    private static BsonDocument render(Bson bson) {
        return bson.toBsonDocument(BsonDocument.class, MongoClientSettings.getDefaultCodecRegistry());
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        collection = mock(MongoCollection.class);
        // The committed reads (primary, majority) see the same collection here.
        when(collection.withReadPreference(any())).thenReturn(collection);
        when(collection.withReadConcern(any())).thenReturn(collection);
        store = new MongoHealthTurnStore(collection);
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("the erasure-, rollup- and outcome-relevant reads go to the primary at majority, never the client default")
    void erasureRelevantReadsAreCommitted() {
        MongoCollection<Document> primary = mock(MongoCollection.class);
        MongoCollection<Document> committed = mock(MongoCollection.class);
        when(collection.withReadPreference(ReadPreference.primary())).thenReturn(primary);
        when(primary.withReadConcern(ReadConcern.MAJORITY)).thenReturn(committed);
        AggregateIterable<Document> aggregate = mock(AggregateIterable.class);
        MongoCursor<Document> cursor = mock(MongoCursor.class);
        when(committed.aggregate(anyList())).thenReturn(aggregate);
        when(aggregate.allowDiskUse(anyBoolean())).thenReturn(aggregate);
        when(aggregate.iterator()).thenReturn(cursor);
        when(cursor.hasNext()).thenReturn(true, false, true, false);
        when(cursor.next()).thenReturn(new Document("_id", new Document("a", "agent").append("d", "2026-11-10")));
        FindIterable<Document> found = mock(FindIterable.class);
        MongoCursor<Document> rows = mock(MongoCursor.class);
        when(committed.find(any(Bson.class))).thenReturn(found);
        when(found.iterator()).thenReturn(rows);
        when(found.projection(any())).thenReturn(found);
        when(found.sort(any())).thenReturn(found);
        when(found.limit(anyInt())).thenReturn(found);
        when(committed.deleteMany(any())).thenReturn(DeleteResult.acknowledged(1));
        when(collection.deleteMany(any())).thenReturn(DeleteResult.acknowledged(1));

        assertEquals(Map.of("agent", Set.of(LocalDate.of(2026, 11, 10))), store.agentDaysOfConversation("conv"));
        assertTrue(store.deleteConversationReturningDays("conv").daysKnown());
        store.forEachByAgentAndDay("agent", LocalDate.of(2026, 11, 10), turn -> {
        });
        // The days a write touched, and the rollup's and orphan sweep's window scans.
        store.daysOf("conv", List.of("exec"));
        Instant since = Instant.parse("2026-11-08T00:00:00Z");
        store.forEachAgentDayUpdatedSince(since, since.plusSeconds(3600), 10, (agent, day) -> {
        });
        store.forEachConversationAgentUpdatedSince(since, 10, (conversation, agent) -> {
        });
        store.forEachConversationUpdatedSince(since, 10, conversation -> {
        });
        // The outcome evaluation's feed and step ranges: an empty range from a
        // lagging secondary would delete the sessions stored for it.
        store.conversationsUpdatedBetween(since, null, since.plusSeconds(3600), 10);
        store.findByConversationSteps("conv", 0, 5, 10);

        verify(committed, times(6)).aggregate(anyList());
        verify(committed, times(3)).find(any(Bson.class));
        verify(collection, never()).aggregate(anyList());
        verify(collection, never()).find(any(Bson.class));
    }

    @Test
    @DisplayName("a document round-trips every field")
    void roundTrip() {
        HealthTurn turn = turn(true);
        assertEquals(turn, MongoHealthTurnStore.fromDocument(MongoHealthTurnStore.toDocument(turn)));
    }

    @Test
    @DisplayName("the upsert filter matches the row only while its updatedAt is not newer than the write")
    void guardedFilter() {
        String filter = render(MongoHealthTurnStore.guardedFilter(turn(false))).toJson();
        assertTrue(filter.contains("\"_id\": \"conv|exec\""), filter);
        assertTrue(filter.contains("\"updatedAt\": {\"$lte\""), filter);
        assertTrue(filter.contains("\"$exists\": false"), filter);
    }

    @Test
    @DisplayName("the pipeline sets literals, keeps the first day and timestamp, and ORs discarded — never an increment")
    void replacePipeline() {
        List<Bson> pipeline = MongoHealthTurnStore.replacePipeline(turn(false));
        assertEquals(1, pipeline.size());
        BsonDocument set = render(pipeline.get(0)).getDocument("$set");
        assertFalse(render(pipeline.get(0)).containsKey("$inc"));
        assertEquals(0.25, set.getDocument("costUsd").getDouble("$literal").getValue());
        assertEquals("$ask", set.getDocument("actions").getArray("$literal").get(1).asString().getValue(),
                "an action that looks like a field path stays a string");
        assertEquals("$day", set.getDocument("day").getArray("$ifNull").get(0).asString().getValue());
        assertEquals("$timestamp", set.getDocument("timestamp").getArray("$ifNull").get(0).asString().getValue());
        assertTrue(set.getDocument("updatedAt").containsKey("$literal"), "the capture time is replaced");
        assertTrue(set.getDocument("discarded").containsKey("$or"));
    }

    @Test
    @DisplayName("upsert sends the guarded pipeline with upsert on")
    void upsert() {
        store.upsert(turn(false));
        ArgumentCaptor<UpdateOptions> options = ArgumentCaptor.forClass(UpdateOptions.class);
        verify(collection).updateOne(any(Bson.class), anyList(), options.capture());
        assertTrue(options.getValue().isUpsert());
    }

    @Test
    @DisplayName("a duplicate key from a concurrent first insert is retried once, and the retry stores the row")
    void duplicateKeyRetried() {
        when(collection.updateOne(any(Bson.class), anyList(), any(UpdateOptions.class))).thenThrow(new MongoException(11000, "E11000 duplicate key"))
                .thenReturn(UpdateResult.acknowledged(1, 1L, null));
        assertDoesNotThrow(() -> store.upsert(turn(false)));
        verify(collection, times(2)).updateOne(any(Bson.class), anyList(), any(UpdateOptions.class));
    }

    @Test
    @DisplayName("a second duplicate key is a newer stored row: the stale write is ignored, not retried again")
    void duplicateKeyTwiceIgnored() {
        when(collection.updateOne(any(Bson.class), anyList(), any(UpdateOptions.class))).thenThrow(new MongoException(11000, "E11000 duplicate key"));
        assertDoesNotThrow(() -> store.upsert(turn(false)));
        verify(collection, times(2)).updateOne(any(Bson.class), anyList(), any(UpdateOptions.class));
    }

    @Test
    @DisplayName("a retry that fails otherwise is a HealthStoreException")
    void duplicateKeyThenOtherFailure() {
        when(collection.updateOne(any(Bson.class), anyList(), any(UpdateOptions.class))).thenThrow(new MongoException(11000, "E11000 duplicate key"))
                .thenThrow(new MongoException("down"));
        assertThrows(HealthStoreException.class, () -> store.upsert(turn(false)));
    }

    @Test
    @DisplayName("insertIfAbsent only sets on insert")
    void insertIfAbsent() {
        store.insertIfAbsent(turn(false));
        ArgumentCaptor<Bson> update = ArgumentCaptor.forClass(Bson.class);
        verify(collection).updateOne(any(Bson.class), update.capture(), any(UpdateOptions.class));
        BsonDocument rendered = render(update.getValue());
        assertEquals(1, rendered.size());
        assertTrue(rendered.containsKey("$setOnInsert"));
    }

    @Test
    @DisplayName("markDiscarded upserts one sticky marker per id; nothing to mark is no write")
    @SuppressWarnings("unchecked")
    void markDiscarded() {
        assertEquals(2L, store.markDiscarded(turn(false), List.of("a", "b", "a")));
        verify(collection).bulkWrite(anyList());

        MongoCollection<Document> untouched = mock(MongoCollection.class);
        MongoHealthTurnStore idle = new MongoHealthTurnStore(untouched);
        assertEquals(0L, idle.markDiscarded(turn(false), List.of()));
        assertEquals(0L, idle.markDiscarded(null, List.of("a")));
        verifyNoInteractions(untouched);
    }

    @Test
    @DisplayName("a discard sets discardedAt once, when the row flips, and never touches updatedAt")
    void discardPipeline() {
        Date now = new Date(1_000L);
        Document set = (Document) ((Document) MongoHealthTurnStore.discardPipeline(turn(false), "a", now).get(0)).get("$set");
        assertFalse(set.containsKey(MongoHealthTurnStore.FIELD_UPDATED));
        Document discardedAt = (Document) set.get(MongoHealthTurnStore.FIELD_DISCARDED_AT);
        List<?> branches = (List<?>) discardedAt.get("$cond");
        assertEquals(new Document("$eq", List.of("$" + MongoHealthTurnStore.FIELD_DISCARDED, true)), branches.get(0));
        assertEquals(new Document("$ifNull", List.of("$" + MongoHealthTurnStore.FIELD_DISCARDED_AT, new Document("$literal", now))),
                branches.get(1));
        assertEquals(new Document("$literal", now), branches.get(2));
        assertEquals(new Document("$literal", true), set.get(MongoHealthTurnStore.FIELD_DISCARDED));
    }

    @Test
    @DisplayName("the day range is an inclusive string range on the agent")
    void dayRange() {
        String rendered = render(MongoHealthTurnStore.agentDayRange("agent", LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 10))).toJson();
        assertTrue(rendered.contains("\"agentId\": \"agent\""), rendered);
        assertTrue(rendered.contains("\"$gte\": \"2026-11-01\""), rendered);
        assertTrue(rendered.contains("\"$lte\": \"2026-11-10\""), rendered);
    }

    @Test
    @DisplayName("retention deletes earlier days and markers written before the cutoff day")
    void olderThan() {
        String rendered = render(MongoHealthTurnStore.olderThan(LocalDate.of(2026, 8, 12))).toJson();
        assertTrue(rendered.contains("\"day\": {\"$lt\": \"2026-08-12\"}"), rendered);
        assertTrue(rendered.contains("\"discardedAt\""), rendered);
    }

    @Test
    @DisplayName("deletes: by user, by conversation, and for retention")
    void deletes() {
        when(collection.deleteMany(any(Bson.class))).thenReturn(DeleteResult.acknowledged(4));
        assertEquals(4L, store.deleteByUserId("user"));
        assertEquals(4L, store.deleteByConversationId("conv"));
        assertEquals(4L, store.deleteOlderThan(LocalDate.of(2026, 8, 12)));
        ArgumentCaptor<Bson> filters = ArgumentCaptor.forClass(Bson.class);
        verify(collection, times(3)).deleteMany(filters.capture());
        assertEquals("user", render(filters.getAllValues().get(0)).getString("userId").getValue());
        assertEquals("conv", render(filters.getAllValues().get(1)).getString("conversationId").getValue());
    }

    @Test
    @DisplayName("unreadable days: the returning delete still deletes, with the days null")
    void unreadableDays() {
        when(collection.aggregate(anyList())).thenThrow(new MongoException("down"));
        when(collection.deleteMany(any(Bson.class))).thenReturn(DeleteResult.acknowledged(2));

        HealthDeletedRows deleted = store.deleteConversationReturningDays("conv");
        assertEquals(2L, deleted.deleted());
        assertFalse(deleted.daysKnown());
        assertFalse(store.deleteByUserIdReturningDays("user").daysKnown());
    }

    @SuppressWarnings("unchecked")
    private void readsDays(Document... rounds) {
        AggregateIterable<Document> aggregate = mock(AggregateIterable.class);
        MongoCursor<Document> cursor = mock(MongoCursor.class);
        when(collection.aggregate(anyList())).thenReturn(aggregate);
        when(aggregate.allowDiskUse(anyBoolean())).thenReturn(aggregate);
        when(aggregate.iterator()).thenReturn(cursor);
        List<Boolean> hasNext = new ArrayList<>();
        for (int i = 0; i < rounds.length; i++) {
            hasNext.add(true);
            hasNext.add(false);
        }
        when(cursor.hasNext()).thenReturn(hasNext.get(0), hasNext.subList(1, hasNext.size()).toArray(new Boolean[0]));
        when(cursor.next()).thenReturn(rounds[0], Arrays.copyOfRange(rounds, 1, rounds.length));
    }

    private static Document pair(String agent, String day) {
        return new Document("_id", new Document("a", agent).append("d", day));
    }

    @Test
    @DisplayName("a returning delete removes only rows on the days it read; a row written meanwhile on another day waits for the next round")
    void deleteOnlyWhatWasRead() {
        readsDays(pair("agent", "2026-11-10"), pair("agent", "2026-11-11"));
        when(collection.deleteMany(any(Bson.class))).thenReturn(DeleteResult.acknowledged(3), DeleteResult.acknowledged(1));
        // A row on the 11th arrived after the first read; none remain after the second
        // round.
        when(collection.countDocuments(any(Bson.class))).thenReturn(1L, 0L);

        HealthDeletedRows deleted = store.deleteConversationReturningDays("conv");

        assertEquals(4L, deleted.deleted());
        assertEquals(Map.of("agent", Set.of(LocalDate.of(2026, 11, 10), LocalDate.of(2026, 11, 11))), deleted.agentDays());
        ArgumentCaptor<Bson> filters = ArgumentCaptor.forClass(Bson.class);
        verify(collection, times(2)).deleteMany(filters.capture());
        String first = render(filters.getAllValues().get(0)).toJson();
        assertTrue(first.contains("2026-11-10"), first);
        assertFalse(first.contains("2026-11-11"), "the first round must not delete a day it did not read: " + first);
        assertTrue(first.contains("\"conversationId\": \"conv\""), first);
    }

    @Test
    @DisplayName("a delete that fails part-way throws with the days read, so the caller can still have them recomputed")
    void partialDeleteKeepsTheDays() {
        readsDays(pair("agent", "2026-11-10"));
        when(collection.deleteMany(any(Bson.class))).thenThrow(new MongoException("interrupted"));

        HealthStoreException e = assertThrows(HealthStoreException.class, () -> store.deleteByUserIdReturningDays("user"));
        assertEquals(Map.of("agent", Set.of(LocalDate.of(2026, 11, 10))), e.mayHaveDeleted().agentDays());
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("daily distinct users are counted by grouping on (day, group, user), never by collecting every session's users")
    void dailyDistinctUsers() {
        AggregateIterable<Document> sessions = mock(AggregateIterable.class);
        AggregateIterable<Document> users = mock(AggregateIterable.class);
        MongoCursor<Document> sessionRows = mock(MongoCursor.class);
        MongoCursor<Document> userRows = mock(MongoCursor.class);
        when(collection.aggregate(anyList())).thenReturn(sessions, users);
        when(sessions.allowDiskUse(anyBoolean())).thenReturn(sessions);
        when(users.allowDiskUse(anyBoolean())).thenReturn(users);
        when(sessions.iterator()).thenReturn(sessionRows);
        when(users.iterator()).thenReturn(userRows);
        when(sessionRows.hasNext()).thenReturn(true, false);
        when(sessionRows.next()).thenReturn(new Document("_id", new Document("d", "2026-11-10").append("g", 8)).append("sessions", 3)
                .append("engaged", 1).append("turns", 5));
        when(userRows.hasNext()).thenReturn(true, false);
        when(userRows.next()).thenReturn(new Document("_id", new Document("d", "2026-11-10").append("g", 8)).append("users", 2));

        HealthUsageQuery query = new HealthUsageQuery("agent", LocalDate.of(2026, 11, 8), LocalDate.of(2026, 11, 10), null, List.of("api"));
        List<HealthUsagePoint> points = store.dailyUsage(query, "version");

        assertEquals(List.of(new HealthUsagePoint(LocalDate.of(2026, 11, 10), "8", 3, 1, 5, 2)), points);
        ArgumentCaptor<List<Document>> pipelines = ArgumentCaptor.forClass(List.class);
        verify(collection, times(2)).aggregate(pipelines.capture());
        for (List<Document> pipeline : pipelines.getAllValues()) {
            String json = new Document("p", pipeline.subList(1, pipeline.size())).toJson();
            assertFalse(json.contains("$push") || json.contains("$reduce") || json.contains("$addToSet"), json);
        }
        String userPipeline = new Document("p", pipelines.getAllValues().get(1).subList(1, 3)).toJson();
        assertTrue(userPipeline.contains("\"u\": \"$userId\""), userPipeline);
    }

    @Test
    @DisplayName("any other driver failure becomes a HealthStoreException")
    void failures() {
        when(collection.updateOne(any(Bson.class), anyList(), any(UpdateOptions.class))).thenThrow(new MongoException("down"));
        assertThrows(HealthStoreException.class, () -> store.upsert(turn(false)));
        when(collection.deleteMany(any(Bson.class))).thenThrow(new MongoException("down"));
        assertThrows(HealthStoreException.class, () -> store.deleteByUserId("u"));
    }

    @Test
    @DisplayName("the orphan sweep groups the conversations of rows and markers written since the instant, limited")
    void updatedSincePipeline() {
        List<Bson> pipeline = MongoHealthTurnStore.updatedSincePipeline(Instant.parse("2026-11-08T00:00:00Z"), 7);
        assertEquals(3, pipeline.size());
        String match = render(pipeline.get(0)).toJson();
        assertTrue(match.contains("\"updatedAt\": {\"$gte\""), match);
        assertTrue(match.contains("\"discardedAt\": {\"$gte\""), match);
        assertTrue(render(pipeline.get(1)).toJson().contains("\"_id\": \"$conversationId\""));
        assertEquals(7, render(pipeline.get(2)).getInt32("$limit").getValue());
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("the orphan sweep streams each grouped id, skips a null group, and wraps driver failures")
    void forEachConversationUpdatedSince() {
        AggregateIterable<Document> aggregate = mock(AggregateIterable.class);
        MongoCursor<Document> cursor = mock(MongoCursor.class);
        when(collection.aggregate(anyList())).thenReturn(aggregate);
        when(aggregate.allowDiskUse(anyBoolean())).thenReturn(aggregate);
        when(aggregate.iterator()).thenReturn(cursor);
        when(cursor.hasNext()).thenReturn(true, true, true, false);
        when(cursor.next()).thenReturn(new Document("_id", "c1"), new Document("_id", null), new Document("_id", "c2"));

        List<String> ids = new ArrayList<>();
        store.forEachConversationUpdatedSince(Instant.parse("2026-11-08T00:00:00Z"), 10, ids::add);

        assertEquals(List.of("c1", "c2"), ids);
        verify(aggregate).allowDiskUse(true);
        verify(cursor).close();

        when(collection.aggregate(anyList())).thenThrow(new MongoException("down"));
        assertThrows(HealthStoreException.class, () -> store.forEachConversationUpdatedSince(Instant.now(), 10, id -> {
        }));
    }

    @Test
    @DisplayName("a late write stamps writtenAt in the same pipeline; an on-time one removes the stamp")
    void lateWriteStamp() {
        Instant written = Instant.parse("2026-11-10T11:05:00Z");
        BsonDocument late = render(MongoHealthTurnStore.replacePipeline(turn(false), written).get(0)).getDocument("$set");
        assertEquals(written.toEpochMilli(), late.getDocument(MongoHealthTurnStore.FIELD_WRITTEN_LATE).getDateTime("$literal").getValue());
        BsonDocument onTime = render(MongoHealthTurnStore.replacePipeline(turn(false)).get(0)).getDocument("$set");
        assertEquals("$$REMOVE", onTime.getString(MongoHealthTurnStore.FIELD_WRITTEN_LATE).getValue(),
                "an on-time write leaves no stamp behind, so the sparse index holds late rows only");
    }

    @Test
    @DisplayName("insertIfAbsent sets the stamp on insert only when the write is late")
    void insertIfAbsentStamp() {
        Instant written = Instant.parse("2026-11-10T11:05:00Z");
        store.insertIfAbsent(turn(false), written);
        store.insertIfAbsent(turn(false));
        ArgumentCaptor<Bson> update = ArgumentCaptor.forClass(Bson.class);
        verify(collection, times(2)).updateOne(any(Bson.class), update.capture(), any(UpdateOptions.class));
        BsonDocument late = render(update.getAllValues().get(0)).getDocument("$setOnInsert");
        assertEquals(written.toEpochMilli(), late.getDateTime(MongoHealthTurnStore.FIELD_WRITTEN_LATE).getValue());
        assertFalse(render(update.getAllValues().get(1)).getDocument("$setOnInsert").containsKey(MongoHealthTurnStore.FIELD_WRITTEN_LATE));
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("a late discard is timed by the write, an on-time one by the replacing turn's capture")
    void lateDiscardTime() {
        Instant written = Instant.parse("2026-11-10T11:05:00Z");
        store.markDiscarded(turn(false), List.of("a"), written);
        store.markDiscarded(turn(false), List.of("a"));
        ArgumentCaptor<List<WriteModel<Document>>> writes = ArgumentCaptor.forClass(List.class);
        verify(collection, times(2)).bulkWrite(writes.capture());
        assertEquals(new Document("$literal", Date.from(written)), discardTime(writes.getAllValues().get(0)));
        assertEquals(new Document("$literal", Date.from(turn(false).updatedAt())), discardTime(writes.getAllValues().get(1)));
    }

    private static Object discardTime(List<WriteModel<Document>> writes) {
        UpdateOneModel<Document> model = (UpdateOneModel<Document>) writes.get(0);
        Document set = (Document) ((Document) model.getUpdatePipeline().get(0)).get("$set");
        return ((List<?>) ((Document) set.get(MongoHealthTurnStore.FIELD_DISCARDED_AT)).get("$cond")).get(2);
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("the self-heal matches rows written, discarded, or written late in the window")
    void selfHealMatchesTheStamp() {
        AggregateIterable<Document> aggregate = mock(AggregateIterable.class);
        MongoCursor<Document> cursor = mock(MongoCursor.class);
        when(collection.aggregate(anyList())).thenReturn(aggregate);
        when(aggregate.allowDiskUse(anyBoolean())).thenReturn(aggregate);
        when(aggregate.iterator()).thenReturn(cursor);

        store.forEachAgentDayUpdatedSince(Instant.parse("2026-11-10T11:00:00Z"), Instant.parse("2026-11-10T11:10:00Z"), 10, (a, d) -> {
        });

        ArgumentCaptor<List<Bson>> pipeline = ArgumentCaptor.forClass(List.class);
        verify(collection).aggregate(pipeline.capture());
        String match = render(pipeline.getValue().get(0)).toJson();
        for (String field : List.of(MongoHealthTurnStore.FIELD_UPDATED, MongoHealthTurnStore.FIELD_DISCARDED_AT,
                MongoHealthTurnStore.FIELD_WRITTEN_LATE)) {
            assertTrue(match.contains("{\"" + field + "\": {\"$gte\""), field + " in " + match);
            assertTrue(match.contains("{\"" + field + "\": {\"$lt\""), field + " in " + match);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("the outcome feed finds a row written late by its late-write stamp and orders it by the later of capture and stamp")
    void feedMatchesTheStamp() {
        AggregateIterable<Document> aggregate = mock(AggregateIterable.class);
        MongoCursor<Document> cursor = mock(MongoCursor.class);
        when(collection.aggregate(anyList())).thenReturn(aggregate);
        when(aggregate.allowDiskUse(anyBoolean())).thenReturn(aggregate);
        when(aggregate.iterator()).thenReturn(cursor);

        store.conversationsUpdatedBetween(Instant.parse("2026-11-10T11:00:00Z"), null, Instant.parse("2026-11-10T11:10:00Z"), 10);

        ArgumentCaptor<List<Bson>> pipeline = ArgumentCaptor.forClass(List.class);
        verify(collection).aggregate(pipeline.capture());
        String match = render(pipeline.getValue().get(0)).toJson();
        for (String field : List.of(MongoHealthTurnStore.FIELD_UPDATED, MongoHealthTurnStore.FIELD_WRITTEN_LATE)) {
            assertTrue(match.contains("{\"" + field + "\": {\"$gte\""), field + " in " + match);
            assertTrue(match.contains("{\"" + field + "\": {\"$lt\""),
                    "bounded above too, so a page never scans up to now: " + field + " in " + match);
        }
        String rest = pipeline.getValue().stream().skip(1).map(stage -> render(stage).toJson()).toList().toString();
        assertTrue(rest.contains("\"$max\": [\"$" + MongoHealthTurnStore.FIELD_UPDATED + "\", \"$" + MongoHealthTurnStore.FIELD_WRITTEN_LATE + "\"]"),
                rest);
        assertTrue(rest.contains("{\"activity\": {\"$lt\""), rest);
        assertTrue(rest.contains("\"last\": {\"$max\": \"$activity\"}"), rest);
    }
}