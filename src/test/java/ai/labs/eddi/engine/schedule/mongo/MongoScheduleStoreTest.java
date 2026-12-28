/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.schedule.mongo;

import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.schedule.ScheduleOwnerScope;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration.FireStatus;
import ai.labs.eddi.engine.schedule.model.ScheduleFireLog;
import ai.labs.eddi.engine.schedule.model.ScheduleTiming;
import ai.labs.eddi.utils.LogCaptureSupport;
import com.mongodb.MongoClientSettings;
import com.mongodb.ReadPreference;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.result.DeleteResult;
import com.mongodb.client.result.UpdateResult;
import org.bson.BsonArray;
import org.bson.BsonDocument;
import org.bson.BsonNull;
import org.bson.BsonString;
import org.bson.BsonValue;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static ai.labs.eddi.utils.LogCaptureSupport.assertNoForgedRecordBoundary;
import static ai.labs.eddi.utils.LogCaptureSupport.captureLogsOf;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SuppressWarnings("unchecked")
class MongoScheduleStoreTest {

    private MongoCollection<Document> scheduleCollection;
    private MongoCollection<Document> fireLogCollection;
    private IJsonSerialization jsonSerialization;
    private IDocumentBuilder documentBuilder;
    private MongoScheduleStore store;

    @BeforeEach
    void setUp() throws Exception {
        MongoDatabase database = mock(MongoDatabase.class);
        scheduleCollection = mock(MongoCollection.class);
        fireLogCollection = mock(MongoCollection.class);
        jsonSerialization = mock(IJsonSerialization.class);
        documentBuilder = mock(IDocumentBuilder.class);

        when(database.getCollection("eddi_schedules")).thenReturn(scheduleCollection);
        when(database.getCollection("eddi_schedule_fire_logs")).thenReturn(fireLogCollection);

        // The store keeps a primary-read view of the schedule collection for the two
        // reads the erasure guarantee rests on. Every test here runs against a single
        // logical node, so the two views are the same mock and existing stubs on
        // scheduleCollection keep applying to both. That they are DISTINCT views on a
        // replica set is what logFire_probesTheScheduleOnThePrimary pins.
        when(scheduleCollection.withReadPreference(any(ReadPreference.class))).thenReturn(scheduleCollection);

        stubFireLogCascadeDefaults();

        store = new MongoScheduleStore(database, jsonSerialization, documentBuilder, 100);
    }

    /**
     * Every delete path now cascades to the schedule's fire logs — they are
     * unreachable once the schedule is gone, and each carries a conversationId.
     * These are permissive defaults so that tests about the schedule delete itself
     * do not have to care; tests that assert on the cascade re-stub them.
     */
    private void stubFireLogCascadeDefaults() {
        DeleteResult noneDeleted = mock(DeleteResult.class);
        when(noneDeleted.getDeletedCount()).thenReturn(0L);
        when(fireLogCollection.deleteMany(any(Bson.class))).thenReturn(noneDeleted);
        when(scheduleCollection.deleteOne(any(Bson.class))).thenReturn(noneDeleted);

        FindIterable<Document> empty = mock(FindIterable.class);
        MongoCursor<Document> emptyCursor = mock(MongoCursor.class);
        when(emptyCursor.hasNext()).thenReturn(false);
        when(empty.projection(any())).thenReturn(empty);
        when(empty.iterator()).thenReturn(emptyCursor);
        when(scheduleCollection.find(any(Bson.class))).thenReturn(empty);
    }

    // ==================== createSchedule ====================

    @Test
    @DisplayName("createSchedule — stores and returns generated ID")
    void createSchedule() throws Exception {
        ScheduleConfiguration config = new ScheduleConfiguration();
        config.setName("test-schedule");
        config.setAgentId("agent1");

        when(jsonSerialization.serialize(any())).thenReturn("{}");
        when(jsonSerialization.deserialize(anyString(), eq(Document.class))).thenReturn(new Document());

        String id = store.createSchedule(config);
        assertNotNull(id);
        assertNotNull(config.getId());
        assertNotNull(config.getCreatedAt());
        assertNotNull(config.getUpdatedAt());
        verify(scheduleCollection).insertOne(any(Document.class));
    }

    /**
     * {@code cronDescription} is computed for the API response, not state. The
     * field is marked {@code transient}, but that is a Java-serialization marker
     * and Jackson ignores it here (PROPAGATE_TRANSIENT_MARKER is off), so a PUT
     * that echoed a GET body persisted a stale description — which then read back
     * as though it had been configured. The store strips it explicitly.
     */
    @Test
    @DisplayName("createSchedule — never persists the computed cronDescription")
    void createScheduleStripsCronDescription() throws Exception {
        ScheduleConfiguration config = new ScheduleConfiguration();
        config.setName("test-schedule");
        config.setAgentId("agent1");

        when(jsonSerialization.serialize(any())).thenReturn("{}");
        when(jsonSerialization.deserialize(anyString(), eq(Document.class)))
                .thenReturn(new Document("name", "test-schedule").append("cronDescription", "Every day at 09:00"));

        store.createSchedule(config);

        ArgumentCaptor<Document> inserted = ArgumentCaptor.forClass(Document.class);
        verify(scheduleCollection).insertOne(inserted.capture());
        assertFalse(inserted.getValue().containsKey("cronDescription"),
                "a computed description must not be stored as state: " + inserted.getValue());
        assertEquals("test-schedule", inserted.getValue().getString("name"),
                "stripping the description must not take the rest of the document with it");
    }

    @Test
    @DisplayName("createSchedule — wraps exception in ResourceStoreException")
    void createScheduleError() throws Exception {
        ScheduleConfiguration config = new ScheduleConfiguration();
        when(jsonSerialization.serialize(any())).thenThrow(new IOException("serialize fail"));

        assertThrows(IResourceStore.ResourceStoreException.class, () -> store.createSchedule(config));
    }

    // ==================== readSchedule ====================

    @Test
    @DisplayName("readSchedule — returns config when found")
    void readScheduleFound() throws Exception {
        Document doc = new Document("_id", "sched-1").append("id", "sched-1");
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(scheduleCollection.find(any(Bson.class))).thenReturn(iterable);
        when(iterable.first()).thenReturn(doc);

        ScheduleConfiguration expected = new ScheduleConfiguration();
        when(documentBuilder.build(any(Document.class), eq(ScheduleConfiguration.class))).thenReturn(expected);

        ScheduleConfiguration result = store.readSchedule("sched-1");
        assertSame(expected, result);
    }

    /**
     * The occurrence record is kept out of JSON (a client can neither see nor set
     * it), so the Jackson build cannot read it: the store reads it from the
     * document itself. A row written before the fields existed reads as none.
     */
    @Test
    @DisplayName("readSchedule — reads the occurrence record from the document; an old row has none")
    void readScheduleReadsTheOccurrenceRecord() throws Exception {
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(scheduleCollection.find(any(Bson.class))).thenReturn(iterable);
        ArgumentCaptor<Document> built = ArgumentCaptor.forClass(Document.class);
        when(documentBuilder.build(built.capture(), eq(ScheduleConfiguration.class))).thenReturn(new ScheduleConfiguration(),
                new ScheduleConfiguration());

        when(iterable.first()).thenReturn(new Document("_id", "sched-1").append("occurrenceRunId", "sched-1@5000")
                .append("occurrenceConversationId", "conv-7"));
        ScheduleConfiguration recorded = store.readSchedule("sched-1");
        assertEquals("sched-1@5000", recorded.getOccurrenceRunId());
        assertEquals("conv-7", recorded.getOccurrenceConversationId());
        assertFalse(built.getValue().containsKey("occurrenceConversationId"), "read by the store, not handed to the JSON build");

        when(iterable.first()).thenReturn(new Document("_id", "sched-1"));
        ScheduleConfiguration legacy = store.readSchedule("sched-1");
        assertNull(legacy.getOccurrenceRunId());
        assertNull(legacy.getOccurrenceConversationId());
    }

    @Test
    @DisplayName("recordOccurrenceConversation — two-field $set, first record of a run wins")
    void recordOccurrenceConversationIsConditional() throws Exception {
        UpdateResult matched = mock(UpdateResult.class);
        when(matched.getMatchedCount()).thenReturn(1L);
        UpdateResult missed = mock(UpdateResult.class);
        when(missed.getMatchedCount()).thenReturn(0L);
        when(scheduleCollection.updateOne(any(Bson.class), any(Bson.class))).thenReturn(matched, missed);

        assertTrue(store.recordOccurrenceConversation("sched-1", "sched-1@5000", "conv-a", null, null));
        assertFalse(store.recordOccurrenceConversation("sched-1", "sched-1@5000", "conv-b", null, "sched-1_fire-b"));

        ArgumentCaptor<Bson> filter = ArgumentCaptor.forClass(Bson.class);
        ArgumentCaptor<Bson> update = ArgumentCaptor.forClass(Bson.class);
        verify(scheduleCollection, times(2)).updateOne(filter.capture(), update.capture());
        String where = filter.getAllValues().get(0).toString();
        assertTrue(where.contains("occurrenceRunId") && where.contains("$ne") && where.contains("sched-1@5000"), where);
        assertTrue(where.contains("occurrenceConversationId"), "a replaced conversation may be overwritten: " + where);
        assertFalse(where.contains("fireId"), "no claim, no fence: " + where);
        String fenced = filter.getAllValues().get(1).toString();
        assertTrue(fenced.contains("fireId") && fenced.contains("sched-1_fire-b"), "fenced to the attempt's claim: " + fenced);
        String set = update.getAllValues().get(0).toString();
        assertTrue(set.contains("conv-a") && set.contains("occurrenceRunId"), set);
        assertFalse(set.contains("fireStatus") || set.contains("nextFire") || set.contains("enabled"), "nothing but the record: " + set);
    }

    @Test
    @DisplayName("readSchedule — reads the PRIMARY, not a lagging replica")
    void readSchedule_readsThePrimary() throws Exception {
        MongoDatabase database = mock(MongoDatabase.class);
        MongoCollection<Document> nearestView = mock(MongoCollection.class);
        MongoCollection<Document> primaryView = mock(MongoCollection.class);
        when(database.getCollection("eddi_schedules")).thenReturn(nearestView);
        when(database.getCollection("eddi_schedule_fire_logs")).thenReturn(mock(MongoCollection.class));
        when(nearestView.withReadPreference(ReadPreference.primary())).thenReturn(primaryView);

        // A secondary that has not seen the row yet answers with nothing; the primary
        // holds the claimed row. A fire resolves its run from this read.
        FindIterable<Document> stale = mock(FindIterable.class);
        when(stale.first()).thenReturn(null);
        FindIterable<Document> current = mock(FindIterable.class);
        when(current.first()).thenReturn(new Document("_id", "sched-1").append("fireStatus", "CLAIMED"));
        when(nearestView.find(any(Bson.class))).thenReturn(stale);
        when(primaryView.find(any(Bson.class))).thenReturn(current);
        when(documentBuilder.build(any(Document.class), eq(ScheduleConfiguration.class))).thenReturn(new ScheduleConfiguration());

        var replicaSetStore = new MongoScheduleStore(database, jsonSerialization, documentBuilder, 100);

        assertNotNull(replicaSetStore.readSchedule("sched-1"));
        verify(primaryView).find(any(Bson.class));
        verify(nearestView, never()).find(any(Bson.class));
    }

    @Test
    @DisplayName("readSchedule — throws ResourceNotFoundException when not found")
    void readScheduleNotFound() {
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(scheduleCollection.find(any(Bson.class))).thenReturn(iterable);
        when(iterable.first()).thenReturn(null);

        assertThrows(IResourceStore.ResourceNotFoundException.class, () -> store.readSchedule("missing"));
    }

    // ==================== updateSchedule ====================

    /** Stubs the pipeline overload updateSchedule writes through. */
    private void stubPipelineUpdate(long matched) {
        UpdateResult updateResult = mock(UpdateResult.class);
        when(updateResult.getMatchedCount()).thenReturn(matched);
        when(scheduleCollection.updateOne(any(Bson.class), anyList())).thenReturn(updateResult);
    }

    /**
     * The {@code $set} stage of the ONE pipeline update updateSchedule sends,
     * encoded exactly as the driver encodes it before putting the command on the
     * wire. Also asserts that it is the only write: the configuration and the due
     * time must commit together.
     */
    @SuppressWarnings("unchecked")
    private BsonDocument pipelineSet() {
        ArgumentCaptor<List<Bson>> pipeline = ArgumentCaptor.forClass(List.class);
        verify(scheduleCollection).updateOne(any(Bson.class), pipeline.capture());
        verify(scheduleCollection, never()).updateOne(any(Bson.class), any(Bson.class));
        assertEquals(1, pipeline.getValue().size(), "a single $set stage");
        return pipeline.getValue().get(0).toBsonDocument(Document.class, MongoClientSettings.getDefaultCodecRegistry()).getDocument("$set");
    }

    /**
     * The {@code $set} sub-document of an update, encoded exactly as the driver
     * encodes it before putting the command on the wire.
     */
    private static BsonDocument encodedSet(Bson update) {
        return update.toBsonDocument(Document.class, MongoClientSettings.getDefaultCodecRegistry()).getDocument("$set");
    }

    /** The value a pipeline field is set to, through its {@code $literal}. */
    private static BsonValue literalOf(BsonDocument set, String field) {
        assertTrue(set.isDocument(field) && set.getDocument(field).containsKey("$literal"),
                field + " must be a $literal - in a pipeline a '$' string is a field path and an object an expression: " + set.toJson());
        return set.getDocument(field).get("$literal");
    }

    @Test
    @DisplayName("updateSchedule — updates existing schedule")
    void updateSchedule() throws Exception {
        ScheduleConfiguration config = new ScheduleConfiguration();
        stubPipelineUpdate(1L);

        assertDoesNotThrow(() -> store.updateSchedule("sched-1", config));
    }

    @Test
    @DisplayName("updateSchedule — throws ResourceNotFoundException when no match")
    void updateScheduleNotFound() throws Exception {
        ScheduleConfiguration config = new ScheduleConfiguration();
        stubPipelineUpdate(0L);

        assertThrows(IResourceStore.ResourceNotFoundException.class, () -> store.updateSchedule("missing", config));
    }

    /**
     * An absent triggerType has to be written as null: calling {@code name()}
     * unguarded would throw an NPE from inside the update builder and fail the
     * whole PUT; PostgreSQL binds SQL NULL for the same case, and the two backends
     * must agree. Asserted on the ENCODED document, both directions: null stays
     * null, and a real value is still written by name.
     */
    @Test
    @DisplayName("updateSchedule — a null triggerType is written as null, never as an invented default")
    void updateScheduleWithNullTriggerTypeWritesNull() throws Exception {
        stubPipelineUpdate(1L);
        ScheduleConfiguration config = new ScheduleConfiguration();
        config.setTriggerType(null);
        store.updateSchedule("sched-1", config);

        BsonDocument set = pipelineSet();
        assertTrue(literalOf(set, "triggerType").isNull(),
                "an absent trigger type must be written as null, not as an invented default: " + set.toJson());

        clearInvocations(scheduleCollection);
        stubPipelineUpdate(1L);
        ScheduleConfiguration withType = new ScheduleConfiguration();
        withType.setTriggerType(ScheduleConfiguration.TriggerType.HEARTBEAT);
        store.updateSchedule("sched-1", withType);

        BsonValue typed = literalOf(pipelineSet(), "triggerType");
        assertTrue(typed.isString(), "a real trigger type must be written as a string: " + typed);
        assertEquals("HEARTBEAT", typed.asString().getValue(), "a real trigger type must still be written by name");
    }

    /**
     * updateSchedule was {@code replaceOne(eq(_id), toDocument(schedule))} — a
     * whole-document replace built from the request body. A normal PUT omits the
     * read-only fields, so every edit nulled createdAt/createdBy/lastFired and
     * wiped the claim record of a fire that was still running.
     */
    @Test
    @DisplayName("updateSchedule — sets editable fields only, never provenance or claim state")
    void updateScheduleDoesNotTouchProvenanceOrClaimState() throws Exception {
        stubPipelineUpdate(1L);
        ScheduleConfiguration config = new ScheduleConfiguration();
        config.setName("edited");
        store.updateSchedule("sched-1", config);

        verify(scheduleCollection, never()).replaceOne(any(Bson.class), any(Document.class));
        BsonDocument set = pipelineSet();
        assertEquals("edited", literalOf(set, "name").asString().getValue(), "the editable fields must still be written");
        for (String forbidden : List.of("createdAt", "createdBy", "lastFired", "claimedBy", "claimedAt", "fireId",
                "persistentConversationId")) {
            assertFalse(set.containsKey(forbidden), forbidden + " must not be written by an ordinary update");
        }
    }

    /**
     * {@code enabled} is a runtime switch owned by {@code setScheduleEnabled}.
     * Writing it from the caller's object let an editor whose copy predated another
     * operator's disable re-enable the schedule just by saving.
     */
    @Test
    @DisplayName("updateSchedule — never writes enabled")
    void updateScheduleDoesNotWriteEnabled() throws Exception {
        stubPipelineUpdate(1L);
        ScheduleConfiguration config = new ScheduleConfiguration();
        config.setName("edited");
        config.setEnabled(true);
        store.updateSchedule("sched-1", config);

        BsonDocument set = pipelineSet();
        assertFalse(set.containsKey("enabled"), "only /enable and /disable may change enabled: " + set.toJson());
    }

    /**
     * A configuration update must not write the fire lifecycle: {@code fireStatus}
     * and {@code failCount} written from the caller's object made every PUT a
     * read-modify-write over live state that could un-claim a running fire.
     */
    @Test
    @DisplayName("updateSchedule — never writes fireStatus or failCount")
    void updateScheduleDoesNotTouchTheFireLifecycle() throws Exception {
        stubPipelineUpdate(1L);
        ScheduleConfiguration config = new ScheduleConfiguration();
        config.setName("edited");
        config.setFireStatus(FireStatus.PENDING);
        config.setFailCount(0);
        store.updateSchedule("sched-1", config);

        BsonDocument set = pipelineSet();
        assertFalse(set.containsKey("fireStatus"), "writing fireStatus from a PUT un-claims a running fire: " + set.toJson());
        assertFalse(set.containsKey("failCount"), "failCount is owned by markFailed/markCompleted, not by an edit: " + set.toJson());
    }

    /**
     * The configuration and nextFire commit in ONE update. They used to be two
     * writes: the poller could claim the row in between and fire the new message at
     * the old time, two concurrent PUTs could each leave half of their edit, and a
     * failed second write left a partial save. nextFire is a {@code $cond} on the
     * row's status when the write lands: a CLAIMED, FAILED or DEAD_LETTERED row
     * keeps the due time that names its run, any other takes the edit's.
     */
    @Test
    @DisplayName("updateSchedule — nextFire is decided in the same update, against the stored fireStatus")
    void updateScheduleDecidesNextFireInTheSameUpdate() throws Exception {
        stubPipelineUpdate(1L);
        ScheduleConfiguration config = new ScheduleConfiguration();
        config.setName("edited");
        config.setNextFire(Instant.ofEpochMilli(7_000));
        store.updateSchedule("sched-1", config);

        ArgumentCaptor<Bson> filter = ArgumentCaptor.forClass(Bson.class);
        verify(scheduleCollection).updateOne(filter.capture(), anyList());
        BsonDocument condition = filter.getValue().toBsonDocument(Document.class, MongoClientSettings.getDefaultCodecRegistry());
        // A clean write is conditional on the stored row not being email-tainted; a
        // miss falls through to an id-only write, which is where a missing row is a
        // 404.
        assertEquals(Set.of("$and"), condition.keySet(), condition.toJson());
        assertEquals(new BsonDocument("_id", new BsonString("sched-1")), condition.getArray("$and").get(0), condition.toJson());

        BsonDocument set = pipelineSet();
        assertEquals("edited", literalOf(set, "name").asString().getValue(), "the configuration is in the same write");
        BsonArray cond = set.getDocument("nextFire").getArray("$cond");
        BsonArray in = cond.get(0).asDocument().getArray("$in");
        assertEquals(new BsonArray(List.of(new BsonString("$fireStatus"), new BsonNull())),
                in.get(0).asDocument().getArray("$ifNull"), set.toJson());
        assertEquals(new BsonArray(List.of(new BsonString("CLAIMED"), new BsonString("FAILED"), new BsonString("DEAD_LETTERED"))), in.get(1),
                set.toJson());
        assertEquals(new BsonString("$nextFire"), cond.get(1).asDocument().getArray("$ifNull").get(0), "an unresolved run keeps its due time");
        assertEquals(7_000L, cond.get(2).asDocument().get("$literal").asInt64().getValue(), "any other row takes the edit's");
    }

    /**
     * Every editable value is a {@code $literal}: in a pipeline a string starting
     * with {@code $} would be read as a field path - a message "$name" would store
     * the schedule's own name - and an object or array as an expression.
     */
    @Test
    @DisplayName("updateSchedule — a value starting with '$' is stored as it is")
    void updateScheduleWritesDollarValuesLiterally() throws Exception {
        stubPipelineUpdate(1L);
        ScheduleConfiguration config = new ScheduleConfiguration();
        config.setName("$name");
        config.setMessage("$concat");
        store.updateSchedule("sched-1", config);

        BsonDocument set = pipelineSet();
        assertEquals("$name", literalOf(set, "name").asString().getValue());
        assertEquals("$concat", literalOf(set, "message").asString().getValue());
        for (String field : set.keySet()) {
            if (!"nextFire".equals(field) && !"metadata".equals(field)) {
                literalOf(set, field);
            }
        }
        // metadata keeps a stored email approval gate, so it is a $cond whose edited
        // value is a $literal.
        literalOf(metadataCond(set), 2);
    }

    @Test
    @DisplayName("updateSchedule — a stored email approval gate survives an edit written from a copy read before it")
    void updateScheduleKeepsAStoredEmailApprovalGate() throws Exception {
        stubPipelineUpdate(1L);
        store.updateSchedule("sched-1", new ScheduleConfiguration());

        String cond = metadataCond(pipelineSet()).toJson();
        assertTrue(cond.contains("\"$metadata.emailApprovalGate\"") && cond.contains("$mergeObjects"), cond);
    }

    /**
     * The edit's metadata: the {@code $cond} that keeps a stored email approval
     * gate ({@code $mergeObjects} of the edit and the stored gate) falls back to
     * the edit as a {@code $literal}.
     */
    private static BsonValue editedMetadata(BsonDocument set) {
        BsonDocument cond = metadataCond(set);
        BsonDocument edited = cond.getArray("$cond").get(2).asDocument();
        assertTrue(edited.containsKey("$literal"), "the edited metadata must be a $literal: " + set.toJson());
        return edited.get("$literal");
    }

    private static BsonDocument metadataCond(BsonDocument set) {
        assertTrue(set.isDocument("metadata") && set.getDocument("metadata").containsKey("$cond"), set.toJson());
        return set.getDocument("metadata");
    }

    private static void literalOf(BsonDocument cond, int index) {
        assertTrue(cond.getArray("$cond").get(index).asDocument().containsKey("$literal"), cond.toJson());
    }

    /**
     * {@code metadata} is a plain {@code Map} inside a {@code $literal}. That only
     * encodes because the driver's default codec registry carries a
     * {@code MapCodecProvider}, and a mocked collection never encodes anything, so
     * it is rendered here through the registry the driver uses - with the nested
     * map and list shapes HITL and cadence schedules actually store.
     */
    @Test
    @DisplayName("updateSchedule — a nested metadata Map encodes with the driver's own codec registry")
    void updateScheduleEncodesTheMetadataMap() throws Exception {
        stubPipelineUpdate(1L);
        ScheduleConfiguration config = new ScheduleConfiguration();
        config.setName("edited");
        config.setMetadata(Map.of(
                "hitlType", "hitl_timeout",
                "nested", Map.of("policy", "AUTO_APPROVE", "attempts", 3),
                "surfaces", List.of("slack", "mcp")));

        store.updateSchedule("sched-1", config);

        BsonDocument metadata = assertDoesNotThrow(() -> editedMetadata(pipelineSet()).asDocument(),
                "the update must encode with the driver's default registry — a plain Map needs MapCodecProvider");
        assertEquals("hitl_timeout", metadata.getString("hitlType").getValue());
        assertEquals("AUTO_APPROVE", metadata.getDocument("nested").getString("policy").getValue());
        assertEquals(3, metadata.getDocument("nested").getInt32("attempts").getValue());
        assertEquals(2, metadata.getArray("surfaces").size());
    }

    // ==================== resolutions conditional on the stored timing
    // ====================

    /**
     * A resolution that re-arms from the stored timing is conditional on it: the
     * filter adds the five timing fields, with a CRON expectation also matching a
     * row that has no trigger type (it reads back as CRON).
     */
    @Test
    @DisplayName("completeIfTimingUnchanged — fenced on the claim and on the timing it was computed from")
    void completeIfTimingUnchangedFiltersOnTheTiming() throws Exception {
        UpdateResult matched = mock(UpdateResult.class);
        when(matched.getMatchedCount()).thenReturn(1L);
        when(scheduleCollection.updateOne(any(Bson.class), any(Bson.class))).thenReturn(matched);

        ScheduleConfiguration timing = new ScheduleConfiguration();
        timing.setTriggerType(ScheduleConfiguration.TriggerType.CRON);
        timing.setCronExpression("*/5 * * * *");
        timing.setTimeZone("UTC");
        assertTrue(store.completeIfTimingUnchanged("sched-1", "sched-1_9", Instant.ofEpochMilli(5_000), null,
                ScheduleTiming.of(timing)));

        ArgumentCaptor<Bson> filter = ArgumentCaptor.forClass(Bson.class);
        verify(scheduleCollection).updateOne(filter.capture(), any(Bson.class));
        String json = filter.getValue().toBsonDocument(Document.class, MongoClientSettings.getDefaultCodecRegistry()).toJson();
        for (String expected : List.of("\"fireId\": \"sched-1_9\"", "\"cronExpression\": \"*/5 * * * *\"", "\"timeZone\": \"UTC\"",
                "\"heartbeatIntervalSeconds\": null", "\"oneTimeAt\": null", "\"triggerType\": \"CRON\"", "\"triggerType\": null")) {
            assertTrue(json.contains(expected), expected + " missing from " + json);
        }
    }

    @Test
    @DisplayName("completeIfTimingUnchanged — false when the timing changed since it was read")
    void completeIfTimingUnchangedReportsAMiss() throws Exception {
        UpdateResult none = mock(UpdateResult.class);
        when(none.getMatchedCount()).thenReturn(0L);
        when(scheduleCollection.updateOne(any(Bson.class), any(Bson.class))).thenReturn(none);

        assertFalse(store.completeIfTimingUnchanged("sched-1", "sched-1_9", Instant.ofEpochMilli(5_000), null,
                ScheduleTiming.of(new ScheduleConfiguration())));
    }

    /**
     * The fire path records the persistent conversation with a single-field $set.
     * It used to call updateSchedule with the PRE-claim copy of the schedule, which
     * un-claimed the row while its own fire was still running: the next poll (15s
     * by default) claimed it again and pushed a second turn into that very same
     * conversation.
     */
    @Test
    @DisplayName("setPersistentConversationId — single-field $set, no claim state")
    void setPersistentConversationIdIsNarrow() throws Exception {
        store.setPersistentConversationId("sched-1", "conv-42");

        ArgumentCaptor<Bson> update = ArgumentCaptor.forClass(Bson.class);
        verify(scheduleCollection).updateOne(any(Bson.class), update.capture());
        String rendered = update.getValue().toString();
        assertTrue(rendered.contains("persistentConversationId"));
        assertTrue(rendered.contains("conv-42"));
        assertFalse(rendered.contains("fireStatus"), "must not touch the claim state mid-fire");
        assertFalse(rendered.contains("nextFire"), "must not touch the arming mid-fire");
    }

    /**
     * Enabling clears the failure state even when no nextFire could be computed.
     * Gating that reset on a non-null nextFire left a re-enabled schedule stuck in
     * FAILED/DEAD_LETTERED with a non-zero failCount, so it could never be claimed.
     */
    @Test
    @DisplayName("setScheduleEnabled — clears failure state even without a nextFire")
    void setScheduleEnabledWithoutNextFireStillResets() throws Exception {
        UpdateResult updateResult = mock(UpdateResult.class);
        when(updateResult.getMatchedCount()).thenReturn(1L);
        when(scheduleCollection.updateOne(any(Bson.class), any(Bson.class))).thenReturn(updateResult);

        store.setScheduleEnabled("sched-1", true, null);

        // Two writes: the reset, which leaves out a row a fire holds (the container
        // test shows a claim surviving), and then the switch itself — in that order,
        // so a stop between them cannot leave an enabled row nothing can claim.
        ArgumentCaptor<Bson> filter = ArgumentCaptor.forClass(Bson.class);
        ArgumentCaptor<Bson> update = ArgumentCaptor.forClass(Bson.class);
        verify(scheduleCollection, times(2)).updateOne(filter.capture(), update.capture());
        String switched = update.getAllValues().get(1).toString();
        assertTrue(switched.contains("enabled"), "the switch must be the second write: " + switched);
        assertFalse(switched.contains("fireStatus"), "the unconditional write must not reset a running fire's claim: " + switched);
        String resetFilter = filter.getAllValues().get(0).toBsonDocument(Document.class, MongoClientSettings.getDefaultCodecRegistry()).toJson();
        assertTrue(resetFilter.contains("CLAIMED") && resetFilter.contains("$ne"), resetFilter);
        String rendered = update.getAllValues().get(0).toString();
        assertTrue(rendered.contains("fireStatus"));
        assertTrue(rendered.contains("PENDING"));
        assertTrue(rendered.contains("failCount"));
    }

    /**
     * The operator's {@code /enable} releases a claim, so its reset has no row to
     * leave out and goes into the switch itself: one write under the timing
     * condition, so a 409 (the timing changed) writes nothing at all. Two writes
     * could reset the row and then miss the switch.
     */
    @Test
    @DisplayName("enableIfTimingUnchanged — one write: reset and switch together, claimed row included")
    void enableIfTimingUnchangedIsOneWrite() throws Exception {
        UpdateResult updateResult = mock(UpdateResult.class);
        when(updateResult.getMatchedCount()).thenReturn(1L);
        when(scheduleCollection.updateOne(any(Bson.class), any(Bson.class))).thenReturn(updateResult);
        ScheduleConfiguration timing = new ScheduleConfiguration();
        timing.setTriggerType(ScheduleConfiguration.TriggerType.CRON);
        timing.setCronExpression("*/5 * * * *");
        timing.setTimeZone("UTC");

        assertTrue(store.enableIfTimingUnchanged("sched-1", Instant.ofEpochMilli(9_000), ScheduleTiming.of(timing)));

        ArgumentCaptor<Bson> filter = ArgumentCaptor.forClass(Bson.class);
        ArgumentCaptor<Bson> update = ArgumentCaptor.forClass(Bson.class);
        verify(scheduleCollection).updateOne(filter.capture(), update.capture());
        String rendered = update.getValue().toString();
        assertTrue(rendered.contains("enabled") && rendered.contains("fireStatus") && rendered.contains("PENDING")
                && rendered.contains("failCount") && rendered.contains("nextFire"), rendered);
        String json = filter.getValue().toBsonDocument(Document.class, MongoClientSettings.getDefaultCodecRegistry()).toJson();
        assertFalse(json.contains("CLAIMED"), "/enable releases a claim: " + json);
        assertTrue(json.contains("*/5 * * * *"), "conditional on the timing: " + json);
    }

    /**
     * Fire logs are unreachable once their schedule is gone, and each carries a
     * conversationId — leaving them behind orphans personal data that no erasure
     * path can find again.
     * <p>
     * Like the bulk cascades, the single delete runs the cascade TWICE and the
     * order is the point. This is the everyday path — {@code DELETE
     * /schedulestore/schedules/{id}}, the one an operator reaches for to remove a
     * schedule that is firing right now — so the window it has to close is the more
     * likely one, not the rarer: a fire log written by an executor mid-fire on
     * another instance, landing between the first cascade and the schedule delete,
     * would outlive its schedule with nothing left to find it by.
     */
    @Test
    @DisplayName("deleteSchedule — cascades the fire logs, before AND after")
    void deleteScheduleCascadesFireLogs() throws Exception {
        DeleteResult logResult = mock(DeleteResult.class);
        when(logResult.getDeletedCount()).thenReturn(4L);
        when(fireLogCollection.deleteMany(any(Bson.class))).thenReturn(logResult);
        when(scheduleCollection.deleteOne(any(Bson.class))).thenReturn(mock(DeleteResult.class));

        store.deleteSchedule("sched-1");

        ArgumentCaptor<Bson> logFilter = ArgumentCaptor.forClass(Bson.class);
        verify(fireLogCollection, times(2)).deleteMany(logFilter.capture());
        for (Bson filter : logFilter.getAllValues()) {
            String rendered = filter.toString();
            assertTrue(rendered.contains("scheduleId"), "the cascade must scope by scheduleId: " + rendered);
            assertTrue(rendered.contains("sched-1"), "the cascade must scope to the deleted schedule: " + rendered);
        }
        var inOrder = inOrder(fireLogCollection, scheduleCollection);
        inOrder.verify(fireLogCollection).deleteMany(any(Bson.class));
        inOrder.verify(scheduleCollection).deleteOne(any(Bson.class));
        inOrder.verify(fireLogCollection).deleteMany(any(Bson.class));
    }

    @Test
    @DisplayName("deleteFireLogsOlderThan — prunes by startedAt")
    void deleteFireLogsOlderThanPrunes() throws Exception {
        DeleteResult logResult = mock(DeleteResult.class);
        when(logResult.getDeletedCount()).thenReturn(7L);
        when(fireLogCollection.deleteMany(any(Bson.class))).thenReturn(logResult);

        assertEquals(7, store.deleteFireLogsOlderThan(Instant.now().minusSeconds(3600)));
    }

    /**
     * The bulk delete paths cascade too, and the GDPR one is the reason the cascade
     * exists: every fire log carries a conversationId of the user being erased, and
     * once the schedule row is gone nothing can find those logs again — an erasure
     * that reports success while leaving them behind is a compliance failure, not a
     * tidiness one.
     * <p>
     * The three pre-existing bulk-delete tests assert only the returned count and
     * were given permissive cascade stubs in {@code setUp}, so they are silent
     * about whether the cascade runs at all. These are what pin it.
     * <p>
     * The cascade runs TWICE, and the order is the point. MongoDB cannot span the
     * two collections in one transaction, so a fire log written between the first
     * pass and the schedule delete — by an executor mid-fire on one of these
     * schedules — would outlive its schedule carrying the erased user's
     * conversationId. The second pass, over the same resolved ids and after the
     * schedules are gone, closes that window.
     */
    @Test
    @DisplayName("deleteSchedulesByUserId — cascades the fire logs of every matched schedule, before AND after")
    void deleteSchedulesByUserIdCascadesFireLogs() throws Exception {
        stubScheduleIdProjection("sched-1", "sched-2");
        DeleteResult deleteResult = mock(DeleteResult.class);
        when(deleteResult.getDeletedCount()).thenReturn(2L);
        when(scheduleCollection.deleteMany(any(Bson.class))).thenReturn(deleteResult);

        assertEquals(2, store.deleteSchedulesByUserId("user-1"));

        ArgumentCaptor<Bson> logFilter = ArgumentCaptor.forClass(Bson.class);
        verify(fireLogCollection, times(2)).deleteMany(logFilter.capture());
        for (Bson filter : logFilter.getAllValues()) {
            String rendered = filter.toString();
            assertTrue(rendered.contains("scheduleId"), "the cascade must scope by scheduleId: " + rendered);
            assertTrue(rendered.contains("sched-1") && rendered.contains("sched-2"),
                    "every matched schedule's logs must go, not just the first: " + rendered);
        }
        var inOrder = inOrder(fireLogCollection, scheduleCollection);
        inOrder.verify(fireLogCollection).deleteMany(any(Bson.class));
        inOrder.verify(scheduleCollection).deleteMany(any(Bson.class));
        inOrder.verify(fireLogCollection).deleteMany(any(Bson.class));
    }

    @Test
    @DisplayName("deleteSchedulesByAgentId — cascades the fire logs of every matched schedule, before AND after")
    void deleteSchedulesByAgentIdCascadesFireLogs() throws Exception {
        stubScheduleIdProjection("sched-7");
        DeleteResult deleteResult = mock(DeleteResult.class);
        when(deleteResult.getDeletedCount()).thenReturn(1L);
        when(scheduleCollection.deleteMany(any(Bson.class))).thenReturn(deleteResult);

        assertEquals(1, store.deleteSchedulesByAgentId("agent-1"));

        ArgumentCaptor<Bson> logFilter = ArgumentCaptor.forClass(Bson.class);
        verify(fireLogCollection, times(2)).deleteMany(logFilter.capture());
        assertTrue(logFilter.getAllValues().stream().allMatch(f -> f.toString().contains("sched-7")), logFilter.getAllValues().toString());
        var inOrder = inOrder(fireLogCollection, scheduleCollection);
        inOrder.verify(fireLogCollection).deleteMany(any(Bson.class));
        inOrder.verify(scheduleCollection).deleteMany(any(Bson.class));
        inOrder.verify(fireLogCollection).deleteMany(any(Bson.class));
    }

    @Test
    @DisplayName("countPendingSchedulesByName — counts enabled and undeploy-disabled rows of the name, not fired one-shots")
    void countPendingSchedulesByNameFiltersOnPendingRows() throws Exception {
        when(scheduleCollection.countDocuments(any(Bson.class))).thenReturn(1L);

        assertEquals(1, store.countPendingSchedulesByName("continuation-conv-1"));

        ArgumentCaptor<Bson> filter = ArgumentCaptor.forClass(Bson.class);
        verify(scheduleCollection).countDocuments(filter.capture());
        String rendered = filter.getValue().toString();
        assertTrue(rendered.contains("continuation-conv-1") && rendered.contains("enabled")
                && rendered.contains(ScheduleConfiguration.DISABLED_BY_UNDEPLOY), rendered);
    }

    @Test
    @DisplayName("readSchedulesByName — every row of the name, bounded")
    void readSchedulesByNameReadsEveryRowOfTheName() throws Exception {
        FindIterable<Document> found = findingDocs(new Document("_id", "sched-1"));
        when(scheduleCollection.find(any(Bson.class))).thenReturn(found);
        when(documentBuilder.build(any(Document.class), eq(ScheduleConfiguration.class))).thenReturn(new ScheduleConfiguration());

        assertEquals(1, store.readSchedulesByName("hitl-timeout-conv-1", 100).size());

        ArgumentCaptor<Bson> filter = ArgumentCaptor.forClass(Bson.class);
        verify(scheduleCollection).find(filter.capture());
        assertEquals(new BsonDocument("name", new BsonString("hitl-timeout-conv-1")), encodedFilter(filter.getValue()),
                "an equality on the name and nothing else");
        // the limit plus the allowance for undecodable rows the read may skip
        verify(found).limit(200);
    }

    @Test
    @DisplayName("readSchedulesByName — reads the PRIMARY, not a lagging replica")
    void readSchedulesByName_readsThePrimary() throws Exception {
        MongoDatabase database = mock(MongoDatabase.class);
        MongoCollection<Document> nearestView = mock(MongoCollection.class);
        MongoCollection<Document> primaryView = mock(MongoCollection.class);
        when(database.getCollection("eddi_schedules")).thenReturn(nearestView);
        when(database.getCollection("eddi_schedule_fire_logs")).thenReturn(mock(MongoCollection.class));
        when(nearestView.withReadPreference(ReadPreference.primary())).thenReturn(primaryView);

        // A secondary that has not seen the armed row yet answers with nothing; the
        // primary holds it. Built before the when(...) calls, never inside them.
        FindIterable<Document> stale = findingDocs();
        FindIterable<Document> current = findingDocs(new Document("_id", "armed-row"));
        when(nearestView.find(any(Bson.class))).thenReturn(stale);
        when(primaryView.find(any(Bson.class))).thenReturn(current);
        when(documentBuilder.build(any(Document.class), eq(ScheduleConfiguration.class))).thenReturn(new ScheduleConfiguration());

        var replicaSetStore = new MongoScheduleStore(database, jsonSerialization, documentBuilder, 100);

        assertEquals(1, replicaSetStore.readSchedulesByName("hitl-timeout-conv-1", 100).size());
        verify(primaryView).find(any(Bson.class));
        verify(nearestView, never()).find(any(Bson.class));
    }

    @Test
    @DisplayName("countPendingSchedulesByName — reads the PRIMARY: a lagging replica's 0 never hides a row that can still fire")
    void countPendingSchedulesByName_readsThePrimary() throws Exception {
        MongoDatabase database = mock(MongoDatabase.class);
        MongoCollection<Document> nearestView = mock(MongoCollection.class);
        MongoCollection<Document> primaryView = mock(MongoCollection.class);
        when(database.getCollection("eddi_schedules")).thenReturn(nearestView);
        when(database.getCollection("eddi_schedule_fire_logs")).thenReturn(mock(MongoCollection.class));
        when(nearestView.withReadPreference(ReadPreference.primary())).thenReturn(primaryView);
        // A secondary has not applied the enable another node wrote a moment ago.
        when(nearestView.countDocuments(any(Bson.class))).thenReturn(0L);
        when(primaryView.countDocuments(any(Bson.class))).thenReturn(1L);

        var replicaSetStore = new MongoScheduleStore(database, jsonSerialization, documentBuilder, 100);

        assertEquals(1, replicaSetStore.countPendingSchedulesByName("continuation-conv-1"));
        verify(nearestView, never()).countDocuments(any(Bson.class));
    }

    @Test
    @DisplayName("readScheduleFromPrimary — a row a lagging replica has not seen yet is not reported missing")
    void readScheduleFromPrimary_readsThePrimary() throws Exception {
        MongoDatabase database = mock(MongoDatabase.class);
        MongoCollection<Document> nearestView = mock(MongoCollection.class);
        MongoCollection<Document> primaryView = mock(MongoCollection.class);
        when(database.getCollection("eddi_schedules")).thenReturn(nearestView);
        when(database.getCollection("eddi_schedule_fire_logs")).thenReturn(mock(MongoCollection.class));
        when(nearestView.withReadPreference(ReadPreference.primary())).thenReturn(primaryView);

        // The secondary has not seen the row another node just enabled; the primary
        // has.
        FindIterable<Document> stale = mock(FindIterable.class);
        FindIterable<Document> current = mock(FindIterable.class);
        when(stale.first()).thenReturn(null);
        when(current.first()).thenReturn(new Document("_id", "continuation-row"));
        when(nearestView.find(any(Bson.class))).thenReturn(stale);
        when(primaryView.find(any(Bson.class))).thenReturn(current);
        var decoded = new ScheduleConfiguration();
        when(documentBuilder.build(any(Document.class), eq(ScheduleConfiguration.class))).thenReturn(decoded);

        var replicaSetStore = new MongoScheduleStore(database, jsonSerialization, documentBuilder, 100);

        assertSame(decoded, replicaSetStore.readScheduleFromPrimary("continuation-row"));
        verify(nearestView, never()).find(any(Bson.class));
        // readSchedule reads the primary too: a fire and /enable re-arm from it.
        assertSame(decoded, replicaSetStore.readSchedule("continuation-row"));
        verify(nearestView, never()).find(any(Bson.class));
    }

    @Test
    @DisplayName("readSchedulesByName — a row that cannot be decoded is skipped, its readable siblings are returned")
    void readSchedulesByName_skipsAnUndecodableRow() throws Exception {
        Document broken = new Document("_id", "broken-row");
        Document readable = new Document("_id", "readable-row");
        FindIterable<Document> both = findingDocs(broken, readable);
        when(scheduleCollection.find(any(Bson.class))).thenReturn(both);
        var decoded = new ScheduleConfiguration();
        when(documentBuilder.build(any(Document.class), eq(ScheduleConfiguration.class))).thenAnswer(invocation -> {
            Document doc = invocation.getArgument(0);
            if ("broken-row".equals(doc.get("_id"))) {
                throw new IOException("unexpected field type");
            }
            return decoded;
        });

        List<ScheduleConfiguration> result = store.readSchedulesByName("hitl-timeout-conv-1", 100);

        assertEquals(List.of(decoded), result);
    }

    @Test
    @DisplayName("readSchedulesByName — reads past an undecodable row, so a protected row beyond the limit is still returned")
    void readSchedulesByName_readsPastSkippedRowsToTheLimit() throws Exception {
        // One undecodable row in the first page of 100, then 99 stale rows, then the
        // row that matters (a hand-disabled timeout of the current pause) at raw #101.
        List<Document> docs = new ArrayList<>();
        docs.add(new Document("_id", "broken-row"));
        for (int i = 0; i < 99; i++) {
            docs.add(new Document("_id", "stale-" + i));
        }
        docs.add(new Document("_id", "protected-row"));
        FindIterable<Document> found = findingDocs(docs.toArray(new Document[0]));
        when(scheduleCollection.find(any(Bson.class))).thenReturn(found);
        when(documentBuilder.build(any(Document.class), eq(ScheduleConfiguration.class))).thenAnswer(invocation -> {
            Document doc = invocation.getArgument(0);
            if ("broken-row".equals(doc.get("_id"))) {
                throw new IOException("unexpected field type");
            }
            var config = new ScheduleConfiguration();
            config.setName(String.valueOf(doc.get("_id")));
            return config;
        });

        List<ScheduleConfiguration> result = store.readSchedulesByName("hitl-timeout-conv-1", 100);

        assertEquals(100, result.size(), "100 decodable rows: the result is capped, and the caller sees it is");
        assertEquals("protected-row", result.get(99).getName());
        verify(found).limit(200);
    }

    @Test
    @DisplayName("readSchedulesByName — too many undecodable rows to read completely: the read fails instead of looking complete")
    void readSchedulesByName_failsWhenTheSkipAllowanceIsUsedUp() throws Exception {
        List<Document> docs = new ArrayList<>();
        for (int i = 0; i < 101; i++) {
            docs.add(new Document("_id", "broken-" + i));
        }
        FindIterable<Document> found = findingDocs(docs.toArray(new Document[0]));
        when(scheduleCollection.find(any(Bson.class))).thenReturn(found);
        when(documentBuilder.build(any(Document.class), eq(ScheduleConfiguration.class))).thenThrow(new IOException("unreadable"));

        assertThrows(IResourceStore.ResourceStoreException.class, () -> store.readSchedulesByName("hitl-timeout-conv-1", 1));
    }

    /** A find whose cursor yields {@code docs}, accepting any limit. */
    private static FindIterable<Document> findingDocs(Document... docs) {
        FindIterable<Document> iterable = mock(FindIterable.class);
        MongoCursor<Document> cursor = mock(MongoCursor.class);
        Iterator<Document> source = List.of(docs).iterator();
        when(iterable.limit(anyInt())).thenReturn(iterable);
        doReturn(cursor).when(iterable).iterator();
        when(cursor.hasNext()).thenAnswer(invocation -> source.hasNext());
        when(cursor.next()).thenAnswer(invocation -> source.next());
        return iterable;
    }

    @Test
    @DisplayName("readSchedulesByName — a limit of zero reads nothing (Mongo's limit(0) would mean no limit)")
    void readSchedulesByNameZeroLimitIsEmpty() throws Exception {
        assertTrue(store.readSchedulesByName("hitl-timeout-conv-1", 0).isEmpty());

        verify(scheduleCollection, never()).find(any(Bson.class));
    }

    @Test
    @DisplayName("countPendingSchedulesByName — a driver failure becomes a ResourceStoreException")
    void countPendingSchedulesByNameStoreFailureIsWrapped() {
        when(scheduleCollection.countDocuments(any(Bson.class))).thenThrow(new IllegalStateException("cluster down"));

        assertThrows(IResourceStore.ResourceStoreException.class, () -> store.countPendingSchedulesByName("continuation-conv-1"));
    }

    @Test
    @DisplayName("deleteSchedulesByName — cascades the fire logs of every matched schedule, before AND after")
    void deleteSchedulesByNameCascadesFireLogs() throws Exception {
        stubScheduleIdProjection("sched-9");
        DeleteResult deleteResult = mock(DeleteResult.class);
        when(deleteResult.getDeletedCount()).thenReturn(1L);
        when(scheduleCollection.deleteMany(any(Bson.class))).thenReturn(deleteResult);

        assertEquals(1, store.deleteSchedulesByName("hitl-timeout-conv-1"));

        ArgumentCaptor<Bson> logFilter = ArgumentCaptor.forClass(Bson.class);
        verify(fireLogCollection, times(2)).deleteMany(logFilter.capture());
        assertTrue(logFilter.getAllValues().stream().allMatch(f -> f.toString().contains("sched-9")), logFilter.getAllValues().toString());
        var inOrder = inOrder(fireLogCollection, scheduleCollection);
        inOrder.verify(fireLogCollection).deleteMany(any(Bson.class));
        inOrder.verify(scheduleCollection).deleteMany(any(Bson.class));
        inOrder.verify(fireLogCollection).deleteMany(any(Bson.class));
    }

    /**
     * The bulk cascade's own failure must surface as a store exception rather than
     * a raw driver error, and it must never be mistaken for "nothing matched": a
     * caller that reads 0 back from a failed erasure records a compliance sweep
     * that did not happen.
     */
    @Test
    @DisplayName("deleteSchedulesByName — a driver failure becomes a ResourceStoreException")
    void deleteSchedulesByNameStoreFailureIsWrapped() {
        stubScheduleIdProjection("sched-9");
        when(scheduleCollection.deleteMany(any(Bson.class))).thenThrow(new IllegalStateException("cluster down"));

        var thrown = assertThrows(IResourceStore.ResourceStoreException.class,
                () -> store.deleteSchedulesByName("hitl-timeout-conv-1"));
        assertTrue(thrown.getMessage().contains("hitl-timeout-conv-1"), thrown.getMessage());
    }

    /**
     * The SECOND cascade pass — the one that runs after the schedule row is gone —
     * must not fail quietly. Its whole purpose is to catch a fire log written
     * mid-delete, so a caller told the delete "succeeded" while the sweep threw
     * would believe the erasure complete when a log carrying a conversationId
     * outlived it.
     */
    @Test
    @DisplayName("deleteSchedule — a failing post-delete sweep is reported, not swallowed")
    void deleteScheduleReportsAFailingPostDeleteSweep() {
        DeleteResult firstPass = mock(DeleteResult.class);
        when(firstPass.getDeletedCount()).thenReturn(2L);
        when(fireLogCollection.deleteMany(any(Bson.class))).thenReturn(firstPass)
                .thenThrow(new IllegalStateException("cluster down"));
        when(scheduleCollection.deleteOne(any(Bson.class))).thenReturn(mock(DeleteResult.class));

        var thrown = assertThrows(IResourceStore.ResourceStoreException.class, () -> store.deleteSchedule("sched-1"));
        assertTrue(thrown.getMessage().contains("sweep"),
                "the second pass must be distinguishable from the first in the error: " + thrown.getMessage());
    }

    /**
     * A cascade over a filter that matches no schedule must not issue an unscoped
     * {@code deleteMany} — an {@code $in} over an empty id list would be harmless,
     * but the guard against it is what keeps a future refactor from turning "no
     * matches" into "delete everything". That covers BOTH passes: the post-delete
     * sweep carries the same empty-id guard.
     */
    @Test
    @DisplayName("bulk delete with no matching schedules touches no fire logs")
    void bulkDeleteWithNoMatchesDoesNotTouchFireLogs() throws Exception {
        stubScheduleIdProjection(); // no ids
        DeleteResult deleteResult = mock(DeleteResult.class);
        when(deleteResult.getDeletedCount()).thenReturn(0L);
        when(scheduleCollection.deleteMany(any(Bson.class))).thenReturn(deleteResult);

        assertEquals(0, store.deleteSchedulesByUserId("nobody"));

        verify(fireLogCollection, never()).deleteMany(any(Bson.class));
    }

    /**
     * Stub the id-only projection the cascade uses to resolve which schedules a
     * bulk filter matches.
     */
    private void stubScheduleIdProjection(String... scheduleIds) {
        FindIterable<Document> iterable = mock(FindIterable.class);
        MongoCursor<Document> cursor = mock(MongoCursor.class);
        when(scheduleCollection.find(any(Bson.class))).thenReturn(iterable);
        when(iterable.projection(any())).thenReturn(iterable);
        doReturn(cursor).when(iterable).iterator();

        Boolean[] hasNext = new Boolean[scheduleIds.length + 1];
        for (int i = 0; i < scheduleIds.length; i++) {
            hasNext[i] = true;
        }
        hasNext[scheduleIds.length] = false;
        when(cursor.hasNext()).thenReturn(hasNext[0], Arrays.copyOfRange(hasNext, 1, hasNext.length));
        if (scheduleIds.length > 0) {
            Document[] rest = new Document[scheduleIds.length - 1];
            for (int i = 1; i < scheduleIds.length; i++) {
                rest[i - 1] = new Document("_id", scheduleIds[i]);
            }
            when(cursor.next()).thenReturn(new Document("_id", scheduleIds[0]), rest);
        }
    }

    // ==================== setScheduleEnabled ====================

    @Test
    @DisplayName("setScheduleEnabled — enables with nextFire")
    void setScheduleEnabledTrue() throws Exception {
        UpdateResult updateResult = mock(UpdateResult.class);
        when(updateResult.getMatchedCount()).thenReturn(1L);
        when(scheduleCollection.updateOne(any(Bson.class), any(Bson.class))).thenReturn(updateResult);

        assertDoesNotThrow(() -> store.setScheduleEnabled("sched-1", true, Instant.now().plusSeconds(60)));
    }

    @Test
    @DisplayName("setScheduleEnabled — disables without nextFire")
    void setScheduleEnabledFalse() throws Exception {
        UpdateResult updateResult = mock(UpdateResult.class);
        when(updateResult.getMatchedCount()).thenReturn(1L);
        when(scheduleCollection.updateOne(any(Bson.class), any(Bson.class))).thenReturn(updateResult);

        assertDoesNotThrow(() -> store.setScheduleEnabled("sched-1", false, null));
    }

    @Test
    @DisplayName("setScheduleEnabled — throws when not found")
    void setScheduleEnabledNotFound() {
        UpdateResult updateResult = mock(UpdateResult.class);
        when(updateResult.getMatchedCount()).thenReturn(0L);
        when(scheduleCollection.updateOne(any(Bson.class), any(Bson.class))).thenReturn(updateResult);

        assertThrows(IResourceStore.ResourceNotFoundException.class,
                () -> store.setScheduleEnabled("missing", true, Instant.now()));
    }

    // ==================== deleteSchedule ====================

    @Test
    @DisplayName("deleteSchedule — deletes by id")
    void deleteSchedule() throws Exception {
        assertDoesNotThrow(() -> store.deleteSchedule("sched-1"));
        verify(scheduleCollection).deleteOne(any(Bson.class));
    }

    // ==================== deleteSchedulesByAgentId ====================

    @Test
    @DisplayName("deleteSchedulesByAgentId — returns deleted count")
    void deleteSchedulesByAgentId() throws Exception {
        DeleteResult deleteResult = mock(DeleteResult.class);
        when(deleteResult.getDeletedCount()).thenReturn(3L);
        when(scheduleCollection.deleteMany(any(Bson.class))).thenReturn(deleteResult);

        int count = store.deleteSchedulesByAgentId("agent1");
        assertEquals(3, count);
    }

    /**
     * The retention sweep deletes on {@code startedAt} alone, and MongoDB cannot
     * use a compound index without its leading field — so neither
     * {@code (scheduleId, startedAt)} nor {@code (status, startedAt)} serves it.
     * Without a standalone index the hourly prune scans the whole fire-log
     * collection, which is exactly what it exists to keep bounded.
     */
    @Test
    @DisplayName("indexes — a standalone startedAt index backs the retention sweep")
    void fireLogIndexesIncludeAStandaloneStartedAt() {
        var options = ArgumentCaptor.forClass(IndexOptions.class);
        verify(fireLogCollection, atLeastOnce()).createIndex(any(Bson.class), options.capture());
        assertTrue(options.getAllValues().stream().anyMatch(o -> "idx_fire_logs_startedAt".equals(o.getName())),
                "the prune has no index it can use: "
                        + options.getAllValues().stream().map(IndexOptions::getName).toList());
    }

    /**
     * Dead-lettered rows keep their old {@code nextFire} and so sort first in
     * {@code (enabled, nextFire, fireStatus)}; with the status ahead of the time
     * the due query's three statuses are three ranges that never include them.
     */
    @Test
    @DisplayName("indexes — the due query has an index with fireStatus ahead of nextFire")
    void scheduleIndexesIncludeTheDueIndexByStatus() {
        var keys = ArgumentCaptor.forClass(Bson.class);
        var options = ArgumentCaptor.forClass(IndexOptions.class);
        verify(scheduleCollection, atLeastOnce()).createIndex(keys.capture(), options.capture());
        int at = options.getAllValues().stream().map(IndexOptions::getName).toList().indexOf("idx_schedules_due_by_status");
        assertTrue(at >= 0, "missing index: " + options.getAllValues().stream().map(IndexOptions::getName).toList());
        var rendered = keys.getAllValues().get(at)
                .toBsonDocument(Document.class, MongoClientSettings.getDefaultCodecRegistry()).toJson();
        assertTrue(rendered.contains("fireStatus") && rendered.contains("nextFire"), rendered);
        assertTrue(rendered.indexOf("fireStatus") < rendered.indexOf("nextFire"), rendered);
    }

    // ==================== readAllSchedules ====================

    @Test
    @DisplayName("readAllSchedules — returns list of configs")
    void readAllSchedules() throws Exception {
        setupScheduleIteration();

        List<ScheduleConfiguration> result = store.readAllSchedules(100);
        assertEquals(1, result.size());
    }

    /**
     * The HITL redaction belongs in the QUERY, not in a filter over the returned
     * page. Filtering afterwards counted limit/offset over rows a non-admin cannot
     * see, so an editor's first page could come back short — or empty — while later
     * pages held their own schedules, and a client obeying the documented "a full
     * page may be truncated" rule stopped paging and never saw them.
     * <p>
     * {@code $ne} also matches documents with no {@code metadata} at all, so only
     * an explicit {@code hitlType=hitl_timeout} is excluded.
     */
    @Test
    @DisplayName("readAllSchedules — excludes HITL timeouts in the filter, not after the page")
    void readAllSchedulesExcludingHitlTimeoutsFiltersInTheQuery() throws Exception {
        setupSchedulePageIteration();

        store.readAllSchedules(50, 0, true);

        var filter = ArgumentCaptor.forClass(Bson.class);
        verify(scheduleCollection).find(filter.capture());
        assertRedactsHitlTimeouts(filter.getValue());
    }

    @Test
    @DisplayName("readAllSchedules — an admin listing carries no redaction filter")
    void readAllSchedulesForAnAdminIsUnfiltered() throws Exception {
        setupSchedulePageIteration();

        store.readAllSchedules(50, 0, false);

        var filter = ArgumentCaptor.forClass(Bson.class);
        verify(scheduleCollection).find(filter.capture());
        assertFalse(filter.getValue().toString().contains("hitlType"),
                "an admin listing must not be filtered: " + filter.getValue());
    }

    /**
     * The owner scope, like the HITL redaction, is part of the filter: a
     * post-filter counted limit/offset over other users' rows and handed a
     * non-admin a short page the paging contract reads as the end.
     */
    @Test
    @DisplayName("readAllSchedules — owner scope is an $or of own + shared owners in the filter")
    void readAllSchedulesOwnerScopedFiltersInTheQuery() throws Exception {
        setupSchedulePageIteration();

        store.readAllSchedules(50, 0, true, ScheduleOwnerScope.visibleTo("editor-1"));

        var filter = ArgumentCaptor.forClass(Bson.class);
        verify(scheduleCollection).find(filter.capture());
        BsonDocument rendered = encodedFilter(filter.getValue());
        assertRedactsHitlTimeouts(filter.getValue());
        BsonArray owners = null;
        for (BsonValue clause : rendered.getArray("$and")) {
            if (clause.asDocument().containsKey("$or")) {
                owners = clause.asDocument().getArray("$or");
            }
        }
        assertNotNull(owners, "the owner scope must be ANDed into the filter: " + rendered.toJson());
        List<BsonValue> userIds = owners.stream().map(o -> o.asDocument().get("userId")).toList();
        assertEquals(4, userIds.size(), rendered.toJson());
        assertTrue(userIds.get(0).isNull(), "no owner is shared (also matches a missing field)");
        assertEquals("^\\s*$", userIds.get(1).asRegularExpression().getPattern(), "a blank owner is shared");
        assertEquals(ScheduleOwnerScope.SHARED_OWNER, userIds.get(2).asString().getValue());
        assertEquals("editor-1", userIds.get(3).asString().getValue());
    }

    @Test
    @DisplayName("readAllSchedules — shared rows restricted to their creator, in the filter")
    void readAllSchedulesSharedOnlyIfCreatedByCallerFiltersOnCreatedBy() throws Exception {
        setupSchedulePageIteration();

        store.readAllSchedules(50, 0, false, ScheduleOwnerScope.visibleTo("alice").sharedOnlyIfCreatedByCaller());

        var filter = ArgumentCaptor.forClass(Bson.class);
        verify(scheduleCollection).find(filter.capture());
        String rendered = encodedFilter(filter.getValue()).toJson();
        assertTrue(rendered.contains("\"userId\": \"alice\""), rendered);
        assertTrue(rendered.contains("\"createdBy\": \"alice\""), rendered);
        assertFalse(rendered.contains("teamCadenceType"), rendered);
    }

    @Test
    @DisplayName("readAllSchedules — team cadences on request, shared rows unrestricted")
    void readAllSchedulesWithTeamCadencesAdmitsCadencesByMetadata() throws Exception {
        setupSchedulePageIteration();

        store.readAllSchedules(50, 0, false, ScheduleOwnerScope.visibleTo("alice").withTeamCadences());

        var filter = ArgumentCaptor.forClass(Bson.class);
        verify(scheduleCollection).find(filter.capture());
        String rendered = encodedFilter(filter.getValue()).toJson();
        assertTrue(rendered.contains("\"metadata.teamCadenceType\": \"team_cadence\""), rendered);
        assertFalse(rendered.contains("createdBy"), rendered);
    }

    @Test
    @DisplayName("readAllSchedules — a scope that admits nothing matches no document")
    void readAllSchedulesScopeAdmittingNothingMatchesNothing() throws Exception {
        setupSchedulePageIteration();

        store.readAllSchedules(50, 0, false, ScheduleOwnerScope.visibleTo(null).sharedOnlyIfCreatedByCaller());

        var filter = ArgumentCaptor.forClass(Bson.class);
        verify(scheduleCollection).find(filter.capture());
        String rendered = encodedFilter(filter.getValue()).toJson();
        assertTrue(rendered.contains("\"_id\": null"), rendered);
        assertFalse(rendered.contains("$or"), "an empty $or is rejected by the server: " + rendered);
    }

    @Test
    @DisplayName("readAllSchedules — an unrestricted scope adds no owner filter")
    void readAllSchedulesUnrestrictedScopeHasNoOwnerFilter() throws Exception {
        setupSchedulePageIteration();

        store.readAllSchedules(50, 0, false, ScheduleOwnerScope.ALL);

        var filter = ArgumentCaptor.forClass(Bson.class);
        verify(scheduleCollection).find(filter.capture());
        assertFalse(filter.getValue().toString().contains("userId"), "unrestricted must not filter owners: " + filter.getValue());
    }

    // ==================== readSchedulesByAgentId ====================

    @Test
    @DisplayName("readSchedulesByAgentId — returns configs for agent")
    void readSchedulesByAgentId() throws Exception {
        setupScheduleIteration();

        List<ScheduleConfiguration> result = store.readSchedulesByAgentId("agent1");
        assertEquals(1, result.size());
    }

    @Test
    @DisplayName("readSchedulesByAgentId — ANDs the redaction onto the agent filter")
    void readSchedulesByAgentIdExcludingHitlTimeouts() throws Exception {
        setupSchedulePageIteration();

        store.readSchedulesByAgentId("agent1", 50, 0, true);

        var filter = ArgumentCaptor.forClass(Bson.class);
        verify(scheduleCollection).find(filter.capture());
        BsonDocument rendered = encodedFilter(filter.getValue());
        assertEquals("agent1", clauseFor(rendered, "agentId").asString().getValue(),
                "the agent filter must survive the redaction: " + rendered.toJson());
        assertRedactsHitlTimeouts(filter.getValue());
    }

    /**
     * The redaction has to be the {@code $ne} clause, and the operator is the whole
     * behaviour: {@code $eq} on the same field and value renders with the same two
     * substrings a string-contains check looks for, but returns ONLY the HITL
     * timeouts to a non-admin — the exact inverse of the redaction. {@code $ne} is
     * also what makes documents carrying no {@code metadata} at all match, so only
     * an explicit {@code hitlType=hitl_timeout} is excluded.
     */
    private static void assertRedactsHitlTimeouts(Bson filter) {
        BsonDocument rendered = encodedFilter(filter);
        BsonValue marker = clauseFor(rendered, "metadata.hitlType");
        assertNotNull(marker, "the redaction must be part of the query filter: " + rendered.toJson());
        assertTrue(marker.isDocument() && marker.asDocument().containsKey("$ne"),
                "the redaction must EXCLUDE the marker with $ne — an equality match returns only the HITL timeouts: "
                        + rendered.toJson());
        assertEquals("hitl_timeout", marker.asDocument().getString("$ne").getValue(),
                "the redaction must name the marker value: " + rendered.toJson());
    }

    /** The filter as the driver encodes it before putting the query on the wire. */
    private static BsonDocument encodedFilter(Bson filter) {
        return filter.toBsonDocument(Document.class, MongoClientSettings.getDefaultCodecRegistry());
    }

    /**
     * The clause a rendered filter binds to {@code field}, whether the driver
     * flattened the AND into one document or fell back to an explicit {@code $and}
     * array. {@code null} when the field is not constrained at all.
     */
    private static BsonValue clauseFor(BsonDocument rendered, String field) {
        if (rendered.containsKey(field)) {
            return rendered.get(field);
        }
        if (rendered.containsKey("$and")) {
            for (BsonValue clause : rendered.getArray("$and")) {
                BsonValue found = clauseFor(clause.asDocument(), field);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    /** {@link #setupScheduleIteration} plus the sort/skip a paged read applies. */
    private void setupSchedulePageIteration() throws Exception {
        Document doc = new Document("_id", "sched-1");
        MongoCursor<Document> cursor = mock(MongoCursor.class);
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(scheduleCollection.find(any(Bson.class))).thenReturn(iterable);
        when(iterable.sort(any(Document.class))).thenReturn(iterable);
        when(iterable.skip(anyInt())).thenReturn(iterable);
        when(iterable.limit(anyInt())).thenReturn(iterable);
        doReturn(cursor).when(iterable).iterator();
        when(cursor.hasNext()).thenReturn(true, false);
        when(cursor.next()).thenReturn(doc);

        when(documentBuilder.build(any(Document.class), eq(ScheduleConfiguration.class))).thenReturn(new ScheduleConfiguration());
    }

    // ==================== findDueSchedules ====================

    @Test
    @DisplayName("findDueSchedules — a row that cannot be decoded is skipped, the readable due rows still reach the poller")
    void findDueSchedules_skipsAnUndecodableRow() throws Exception {
        FindIterable<Document> both = findingDocs(new Document("_id", "broken-row"), new Document("_id", "readable-row"));
        when(scheduleCollection.find(any(Bson.class))).thenReturn(both);
        when(both.sort(any(Document.class))).thenReturn(both);
        var decoded = new ScheduleConfiguration();
        when(documentBuilder.build(any(Document.class), eq(ScheduleConfiguration.class))).thenAnswer(invocation -> {
            Document doc = invocation.getArgument(0);
            if ("broken-row".equals(doc.get("_id"))) {
                throw new IOException("unexpected field type");
            }
            return decoded;
        });

        assertEquals(List.of(decoded), store.findDueSchedules(Instant.now(), Duration.ofMinutes(1), 3));
    }

    @Test
    @DisplayName("findDueSchedules — reads past undecodable rows at the head of the order until the batch is full")
    void findDueSchedules_readsPastUndecodableRowsToAFullBatch() throws Exception {
        MongoDatabase database = mock(MongoDatabase.class);
        when(database.getCollection("eddi_schedules")).thenReturn(scheduleCollection);
        when(database.getCollection("eddi_schedule_fire_logs")).thenReturn(fireLogCollection);
        var batchOfOne = new MongoScheduleStore(database, jsonSerialization, documentBuilder, 1);
        FindIterable<Document> due = findingDocs(new Document("_id", "broken-row"), new Document("_id", "readable-row"),
                new Document("_id", "next-row"));
        when(scheduleCollection.find(any(Bson.class))).thenReturn(due);
        when(due.sort(any(Document.class))).thenReturn(due);
        when(documentBuilder.build(any(Document.class), eq(ScheduleConfiguration.class))).thenAnswer(invocation -> {
            Document doc = invocation.getArgument(0);
            if ("broken-row".equals(doc.get("_id"))) {
                throw new IOException("unexpected field type");
            }
            var schedule = new ScheduleConfiguration();
            schedule.setId(String.valueOf(doc.get("_id")));
            return schedule;
        });

        List<ScheduleConfiguration> result = batchOfOne.findDueSchedules(Instant.now(), Duration.ofMinutes(1), 3);

        assertEquals(1, result.size(), "a full batch of decodable rows, no more");
        assertEquals("readable-row", result.get(0).getId(), "the undecodable head row does not take the batch's only slot");
        verify(due).limit(101); // the batch plus the allowance for skipped rows
    }

    @Test
    @DisplayName("findDueSchedules — returns due schedules, most overdue first")
    void findDueSchedules() throws Exception {
        setupSchedulePageIteration();

        List<ScheduleConfiguration> result = store.findDueSchedules(Instant.now(), Duration.ofMinutes(1), 3);
        assertEquals(1, result.size());

        // An unsorted limit returns the same arbitrary subset every poll once more
        // rows are due than one batch holds; the oldest due fire must come first.
        FindIterable<Document> iterable = scheduleCollection.find(new Document());
        ArgumentCaptor<Document> sort = ArgumentCaptor.forClass(Document.class);
        verify(iterable).sort(sort.capture());
        assertEquals(new Document("nextFire", 1).append("_id", 1), sort.getValue());
    }

    // ==================== tryClaim ====================

    @Test
    @DisplayName("tryClaim — returns true when claimed")
    void tryClaimSuccess() throws Exception {
        Document result = new Document("_id", "sched-1").append("occurrenceRunId", "sched-1@1#manual");
        when(scheduleCollection.findOneAndUpdate(any(Bson.class), anyList())).thenReturn(result);
        when(documentBuilder.build(any(Document.class), eq(ScheduleConfiguration.class))).thenReturn(new ScheduleConfiguration());

        var claimed = store.tryClaim("sched-1", "instance-1", Instant.now(), Duration.ofMinutes(5));

        assertTrue(claimed.isPresent());
        assertEquals("sched-1@1#manual", claimed.get().getOccurrenceRunId(), "the claimed row, decoded from the pre-image");
    }

    @Test
    @DisplayName("tryClaim — returns false when already claimed")
    void tryClaimFail() throws Exception {
        when(scheduleCollection.findOneAndUpdate(any(Bson.class), anyList())).thenReturn(null);

        assertFalse(store.tryClaim("sched-1", "instance-1", Instant.now(), Duration.ofMinutes(5)).isPresent());
    }

    // ==================== markCompleted ====================

    @Test
    @DisplayName("markCompleted — with nextFire sets PENDING")
    void markCompletedWithNextFire() throws Exception {
        when(scheduleCollection.updateOne(any(Bson.class), any(Bson.class))).thenReturn(mock(UpdateResult.class));
        assertDoesNotThrow(() -> store.markCompleted("sched-1", Instant.now().plusSeconds(3600)));
        verify(scheduleCollection).updateOne(any(Bson.class), any(Bson.class));
    }

    @Test
    @DisplayName("markCompleted — null nextFire disables one-shot")
    void markCompletedOneShot() throws Exception {
        when(scheduleCollection.updateOne(any(Bson.class), any(Bson.class))).thenReturn(mock(UpdateResult.class));
        assertDoesNotThrow(() -> store.markCompleted("sched-1", null));
    }

    /**
     * Lease stealing is deliberate — {@code tryClaim} reclaims a CLAIMED row whose
     * lease expired — so a fire that overran its lease and the replacement fire
     * that stole it can be in flight at once. An outcome write filtered on
     * {@code _id} alone lets the loser release or fail the WINNER's claim on its
     * way out: the document goes back to PENDING while a fire is still running, and
     * the next poll starts a third copy into the same conversation. Matching
     * {@code fireId} as well makes the stale write match no document, which is the
     * correct outcome.
     * <p>
     * All four transitions are covered together: fencing three and forgetting the
     * fourth only moves the damage.
     */
    @Test
    @DisplayName("mark* — every outcome write is fenced to the claim's fireId")
    void outcomeWritesAreFencedByTheClaimsFireId() throws Exception {
        when(scheduleCollection.updateOne(any(Bson.class), any(Bson.class))).thenReturn(mock(UpdateResult.class));

        store.markCompleted("sched-1", "sched-1_fire-a", Instant.parse("2099-01-01T00:00:00Z"));
        store.markFailed("sched-1", "sched-1_fire-a", Instant.parse("2099-01-01T00:00:00Z"));
        store.markSkipped("sched-1", "sched-1_fire-a", Instant.parse("2099-01-01T00:00:00Z"));
        store.markDeadLettered("sched-1", "sched-1_fire-a");

        ArgumentCaptor<Bson> filter = ArgumentCaptor.forClass(Bson.class);
        verify(scheduleCollection, times(4)).updateOne(filter.capture(), any(Bson.class));
        for (Bson captured : filter.getAllValues()) {
            String rendered = captured.toString();
            assertTrue(rendered.contains("fireId") && rendered.contains("sched-1_fire-a"),
                    "a late fire must not be able to overwrite a newer claim by schedule id alone: " + rendered);
            assertTrue(rendered.contains("fireStatus") && rendered.contains("CLAIMED"),
                    "a claim /enable or /retry released keeps its fireId; only a held claim may be written: " + rendered);
        }
    }

    @Test
    @DisplayName("releaseClaim — fenced, and counts no failure")
    void releaseClaimIsFencedAndCountsNoFailure() throws Exception {
        when(scheduleCollection.updateOne(any(Bson.class), any(Bson.class))).thenReturn(mock(UpdateResult.class));

        store.releaseClaim("sched-1", "sched-1_fire-a", Instant.parse("2099-01-01T00:00:00Z"));

        ArgumentCaptor<Bson> filter = ArgumentCaptor.forClass(Bson.class);
        ArgumentCaptor<Bson> update = ArgumentCaptor.forClass(Bson.class);
        verify(scheduleCollection).updateOne(filter.capture(), update.capture());
        BsonDocument rendered = encodedFilter(filter.getValue());
        assertEquals(new BsonString("sched-1"), clauseFor(rendered, "_id"), rendered.toJson());
        assertEquals(new BsonString("sched-1_fire-a"), clauseFor(rendered, "fireId"), rendered.toJson());
        assertEquals(new BsonString("CLAIMED"), clauseFor(rendered, "fireStatus"), rendered.toJson());
        BsonDocument set = encodedSet(update.getValue());
        assertEquals(new BsonString("FAILED"), set.get("fireStatus"), set.toJson());
        assertEquals(Instant.parse("2099-01-01T00:00:00Z").toEpochMilli(), set.get("nextRetryAt").asNumber().longValue(), set.toJson());
        assertEquals(BsonNull.VALUE, set.get("claimedBy"), set.toJson());
        assertEquals(BsonNull.VALUE, set.get("claimedAt"), set.toJson());
        assertFalse(set.containsKey("failCount"), "a release uses up no retry: " + set.toJson());
    }

    /**
     * A cron with no further match is completed and disabled with its reason in ONE
     * update, filtered on the fire's claim. The reason used to be a second,
     * unfenced write by id, which overwrote an operator who re-enabled the schedule
     * or changed its cron in between.
     */
    @Test
    @DisplayName("markCompleted — the no-next-fire reason is part of the fenced completion")
    void markCompletedRecordsTheDisableReasonInTheFencedWrite() throws Exception {
        when(scheduleCollection.updateOne(any(Bson.class), any(Bson.class))).thenReturn(mock(UpdateResult.class));

        store.markCompleted("sched-1", "sched-1_fire-a", null, ScheduleConfiguration.DISABLED_NO_NEXT_FIRE);
        store.markCompleted("sched-1", "sched-1_fire-b", null);

        ArgumentCaptor<Bson> filter = ArgumentCaptor.forClass(Bson.class);
        ArgumentCaptor<Bson> update = ArgumentCaptor.forClass(Bson.class);
        verify(scheduleCollection, times(2)).updateOne(filter.capture(), update.capture());
        assertTrue(filter.getAllValues().get(0).toString().contains("sched-1_fire-a"), filter.getAllValues().get(0).toString());
        String exhausted = update.getAllValues().get(0).toString();
        assertTrue(exhausted.contains("disabledReason") && exhausted.contains(ScheduleConfiguration.DISABLED_NO_NEXT_FIRE), exhausted);
        BsonDocument exhaustedSet = encodedSet(update.getAllValues().get(0));
        assertTrue(exhaustedSet.isBoolean("enabled") && !exhaustedSet.getBoolean("enabled").getValue(),
                "an exhausted schedule must be disabled in the same update: " + exhaustedSet.toJson());
        assertTrue(exhaustedSet.containsKey("nextFire") && exhaustedSet.get("nextFire").isNull(),
                "an exhausted schedule must be left with no next fire: " + exhaustedSet.toJson());
        assertFalse(update.getAllValues().get(1).toString().contains("disabledReason"),
                "a used-up one-shot keeps no reason: " + update.getAllValues().get(1));
    }

    /**
     * The unfenced overload exists for the one caller holding no claim —
     * {@code dismissDeadLetter}, where no fire is running by definition — and must
     * still match by id alone, or dismissing a dead letter would silently do
     * nothing.
     */
    @Test
    @DisplayName("mark* — an unfenced caller still matches by schedule id alone")
    void unfencedOutcomeWriteMatchesByScheduleIdAlone() throws Exception {
        when(scheduleCollection.updateOne(any(Bson.class), any(Bson.class))).thenReturn(mock(UpdateResult.class));

        store.markCompleted("sched-1", Instant.parse("2099-01-01T00:00:00Z"));

        ArgumentCaptor<Bson> filter = ArgumentCaptor.forClass(Bson.class);
        verify(scheduleCollection).updateOne(filter.capture(), any(Bson.class));
        assertFalse(filter.getValue().toString().contains("fireId"),
                "an unfenced write must not filter on a fireId it was not given: " + filter.getValue());
    }

    // ==================== dismissDeadLetter ====================

    @Test
    @DisplayName("dismissDeadLetter — conditional on DEAD_LETTERED, so it can never reset a live claim")
    void dismissDeadLetterIsStateConditional() throws Exception {
        UpdateResult matched = mock(UpdateResult.class);
        when(matched.getMatchedCount()).thenReturn(1L);
        when(scheduleCollection.updateOne(any(Bson.class), any(Bson.class))).thenReturn(matched);

        store.dismissDeadLetter("sched-1", Instant.parse("2099-01-01T00:00:00Z"));

        ArgumentCaptor<Bson> filter = ArgumentCaptor.forClass(Bson.class);
        ArgumentCaptor<Bson> update = ArgumentCaptor.forClass(Bson.class);
        verify(scheduleCollection).updateOne(filter.capture(), update.capture());
        String renderedFilter = filter.getValue().toBsonDocument().toJson();
        assertTrue(renderedFilter.contains("\"fireStatus\": \"DEAD_LETTERED\""), renderedFilter);
        String renderedUpdate = update.getValue().toBsonDocument().toJson();
        assertTrue(renderedUpdate.contains("\"fireStatus\": \"PENDING\""), renderedUpdate);
        assertFalse(renderedUpdate.contains("lastFired"), "nothing fired, so lastFired must not move: " + renderedUpdate);
    }

    @Test
    @DisplayName("dismissDeadLetter — a forged schedule id cannot forge a log record (CWE-117)")
    void dismissDeadLetterSanitizesTheLoggedId() throws Exception {
        UpdateResult matched = mock(UpdateResult.class);
        when(matched.getMatchedCount()).thenReturn(1L);
        when(scheduleCollection.updateOne(any(Bson.class), any(Bson.class))).thenReturn(matched);
        String forgedId = "sched-1" + LogCaptureSupport.FORGED_RECORD;

        List<String> logged = captureLogsOf(MongoScheduleStore.class, () -> {
            try {
                store.dismissDeadLetter(forgedId, null);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });

        assertNoForgedRecordBoundary(logged, "MongoScheduleStore's dismissed-dead-letter line");
        assertTrue(logged.stream().anyMatch(value -> value.contains("sched-1")), "the id is sanitized, not dropped: " + logged);
    }

    @Test
    @DisplayName("dismissDeadLetter — a row that is not dead-lettered is reported, not silently skipped")
    void dismissDeadLetterNotDeadLettered() throws Exception {
        UpdateResult none = mock(UpdateResult.class);
        when(none.getMatchedCount()).thenReturn(0L);
        when(scheduleCollection.updateOne(any(Bson.class), any(Bson.class))).thenReturn(none);

        assertThrows(IResourceStore.ResourceNotFoundException.class, () -> store.dismissDeadLetter("sched-1", Instant.now()));
    }

    @Test
    @DisplayName("dismissDeadLetter — a recurring schedule's enabled flag is left as the operator set it")
    void dismissDeadLetterLeavesEnabledUntouched() throws Exception {
        // Dead-lettering never clears enabled, so a disabled dead-lettered row was
        // disabled on purpose (operator or undeploy); dismissal must not re-enable it.
        UpdateResult matched = mock(UpdateResult.class);
        when(matched.getMatchedCount()).thenReturn(1L);
        when(scheduleCollection.updateOne(any(Bson.class), any(Bson.class))).thenReturn(matched);

        store.dismissDeadLetter("sched-1", Instant.parse("2099-01-01T00:00:00Z"));

        ArgumentCaptor<Bson> update = ArgumentCaptor.forClass(Bson.class);
        verify(scheduleCollection).updateOne(any(Bson.class), update.capture());
        String renderedUpdate = update.getValue().toBsonDocument().toJson();
        assertFalse(renderedUpdate.contains("\"enabled\""), "dismissal must not override an operator's enable/disable: " + renderedUpdate);
    }

    @Test
    @DisplayName("dismissDeadLetter — a one-shot with nothing left to fire is disabled")
    void dismissDeadLetterOneShotDisables() throws Exception {
        UpdateResult matched = mock(UpdateResult.class);
        when(matched.getMatchedCount()).thenReturn(1L);
        when(scheduleCollection.updateOne(any(Bson.class), any(Bson.class))).thenReturn(matched);

        store.dismissDeadLetter("sched-1", null);

        ArgumentCaptor<Bson> update = ArgumentCaptor.forClass(Bson.class);
        verify(scheduleCollection).updateOne(any(Bson.class), update.capture());
        assertTrue(update.getValue().toBsonDocument().toJson().contains("\"enabled\": false"));
    }

    // ==================== markFailed ====================

    @Test
    @DisplayName("markFailed — increments fail count")
    void markFailed() throws Exception {
        when(scheduleCollection.updateOne(any(Bson.class), any(Bson.class))).thenReturn(mock(UpdateResult.class));
        assertDoesNotThrow(() -> store.markFailed("sched-1", Instant.now().plusSeconds(30)));
    }

    // ==================== markSkipped ====================

    /**
     * A skipped fire releases the claim and re-arms the cadence — and touches
     * NOTHING else. The whole point of the method is what it does not write: not
     * {@code failCount} (incrementing it dead-letters a healthy heartbeat during a
     * human pause; clearing it lets a fail/skip/fail schedule dodge max-retries),
     * not {@code lastFired} (nothing fired), not {@code nextRetryAt} (the schedule
     * is not in retry).
     */
    @Test
    @DisplayName("markSkipped — re-arms and releases the claim without touching the retry state")
    void markSkippedLeavesTheRetryStateAlone() throws Exception {
        when(scheduleCollection.updateOne(any(Bson.class), any(Bson.class))).thenReturn(mock(UpdateResult.class));

        store.markSkipped("sched-1", Instant.parse("2099-01-01T00:00:00Z"));

        ArgumentCaptor<Bson> update = ArgumentCaptor.forClass(Bson.class);
        verify(scheduleCollection).updateOne(any(Bson.class), update.capture());
        String rendered = update.getValue().toString();
        assertTrue(rendered.contains("nextFire"), "the cadence must be re-armed: " + rendered);
        assertTrue(rendered.contains("PENDING"), "the claim must be released: " + rendered);
        assertTrue(rendered.contains("claimedBy"), "the claim owner must be cleared: " + rendered);
        assertFalse(rendered.contains("failCount"), "a skip is neither a failure nor a success: " + rendered);
        assertFalse(rendered.contains("lastFired"), "nothing fired, so lastFired must not move: " + rendered);
        assertFalse(rendered.contains("nextRetryAt"), "a skip does not put the schedule into (or out of) retry: " + rendered);
    }

    /**
     * A failed re-arm must be reported. The poller logs it and moves on, but if
     * this threw a raw driver exception instead of a store exception the poller's
     * own {@code catch} would still swallow it while the schedule stayed CLAIMED
     * with a past nextFire — reclaimed on every lease expiry and never able to
     * dead-letter.
     */
    @Test
    @DisplayName("markSkipped — a driver failure becomes a ResourceStoreException naming the schedule")
    void markSkippedStoreFailureIsWrapped() {
        when(scheduleCollection.updateOne(any(Bson.class), any(Bson.class))).thenThrow(new IllegalStateException("cluster down"));

        var thrown = assertThrows(IResourceStore.ResourceStoreException.class,
                () -> store.markSkipped("sched-1", Instant.parse("2099-01-01T00:00:00Z")));
        assertTrue(thrown.getMessage().contains("sched-1"), thrown.getMessage());
    }

    // ==================== markDeadLettered ====================

    @Test
    @DisplayName("markDeadLettered — sets DEAD_LETTERED status")
    void markDeadLettered() throws Exception {
        when(scheduleCollection.updateOne(any(Bson.class), any(Bson.class))).thenReturn(mock(UpdateResult.class));
        assertDoesNotThrow(() -> store.markDeadLettered("sched-1"));

        // dismissDeadLetter leaves enabled untouched on the premise that running out
        // of retries never disables a schedule; this pins that premise.
        ArgumentCaptor<Bson> update = ArgumentCaptor.forClass(Bson.class);
        verify(scheduleCollection).updateOne(any(Bson.class), update.capture());
        String renderedUpdate = update.getValue().toBsonDocument().toJson();
        assertTrue(renderedUpdate.contains("\"fireStatus\": \"DEAD_LETTERED\""), renderedUpdate);
        assertFalse(renderedUpdate.contains("\"enabled\""), "dead-lettering must not disable the schedule: " + renderedUpdate);
    }

    // ==================== requeueDeadLetter ====================

    @Test
    @DisplayName("requeueDeadLetter — succeeds when found in DEAD_LETTERED state")
    void requeueDeadLetterSuccess() throws Exception {
        UpdateResult updateResult = mock(UpdateResult.class);
        when(updateResult.getMatchedCount()).thenReturn(1L);
        when(scheduleCollection.updateOne(any(Bson.class), any(Bson.class))).thenReturn(updateResult);

        assertDoesNotThrow(() -> store.requeueDeadLetter("sched-1"));
    }

    @Test
    @DisplayName("requeueDeadLetter — throws when not found")
    void requeueDeadLetterNotFound() {
        UpdateResult updateResult = mock(UpdateResult.class);
        when(updateResult.getMatchedCount()).thenReturn(0L);
        when(scheduleCollection.updateOne(any(Bson.class), any(Bson.class))).thenReturn(updateResult);

        assertThrows(IResourceStore.ResourceNotFoundException.class, () -> store.requeueDeadLetter("missing"));
    }

    // ==================== logFire ====================

    @Test
    @DisplayName("logFire — inserts fire log document")
    void logFire() throws Exception {
        ScheduleFireLog fireLog = new ScheduleFireLog("log-1", "sched-1", "fire-1",
                Instant.now(), Instant.now(), Instant.now(), "COMPLETED", "inst-1", "conv-1", null, 1, 0.5);

        when(jsonSerialization.serialize(any())).thenReturn("{}");
        when(jsonSerialization.deserialize(anyString(), eq(Document.class))).thenReturn(new Document());
        stubScheduleExists(true);

        assertDoesNotThrow(() -> store.logFire(fireLog));
        verify(fireLogCollection).insertOne(any(Document.class));
    }

    /**
     * The write-side half of the erasure guarantee, and the half that actually
     * closes the window.
     * <p>
     * The two cascade passes remove the fire logs that exist when they run, but
     * neither can stop a fire that is mid-flight at that moment from inserting its
     * log afterwards — and an erasure is exactly when a schedule is most likely to
     * be mid-fire. That late document carries the erased user's conversationId and
     * is findable only by a scheduleId that no longer resolves, so no erasure path
     * can ever reach it: a GDPR erasure would report success over personal data it
     * left behind.
     * <p>
     * MongoDB has no conditional insert, and a pre-check would only move the race
     * (the delete can land between the read and the insert). Verifying AFTER the
     * insert has no such gap: either the schedule is already gone when we look and
     * we remove our own document, or it is still there and the delete's own two
     * passes catch the document we have by then written.
     */
    @Test
    @DisplayName("logFire — removes the log again when the schedule was deleted mid-fire")
    void logFireRemovesTheLogWhenTheScheduleIsGone() throws Exception {
        ScheduleFireLog fireLog = new ScheduleFireLog("log-late", "sched-erased", "fire-1",
                Instant.now(), Instant.now(), Instant.now(), "COMPLETED", "inst-1", "conv-erased", null, 1, 0.5);

        when(jsonSerialization.serialize(any())).thenReturn("{}");
        when(jsonSerialization.deserialize(anyString(), eq(Document.class))).thenReturn(new Document());
        stubScheduleExists(false);

        assertDoesNotThrow(() -> store.logFire(fireLog));

        ArgumentCaptor<Bson> deleted = ArgumentCaptor.forClass(Bson.class);
        verify(fireLogCollection).deleteOne(deleted.capture());
        String filter = filterJson(deleted.getValue());
        assertTrue(filter.contains("_id") && filter.contains("log-late"),
                "the compensating delete must target the log this call just wrote: " + filter);
    }

    /**
     * The compensating delete must fire ONLY when the schedule is gone — otherwise
     * every fire would silently discard its own log.
     */
    @Test
    @DisplayName("logFire — keeps the log while its schedule still exists")
    void logFireKeepsTheLogWhenTheScheduleExists() throws Exception {
        ScheduleFireLog fireLog = new ScheduleFireLog("log-1", "sched-1", "fire-1",
                Instant.now(), Instant.now(), Instant.now(), "COMPLETED", "inst-1", "conv-1", null, 1, 0.5);

        when(jsonSerialization.serialize(any())).thenReturn("{}");
        when(jsonSerialization.deserialize(anyString(), eq(Document.class))).thenReturn(new Document());
        stubScheduleExists(true);

        store.logFire(fireLog);

        verify(fireLogCollection).insertOne(any(Document.class));
        verify(fireLogCollection, never()).deleteOne(any(Bson.class));
    }

    /**
     * The post-insert probe has to be answered by the PRIMARY, or the ordering
     * argument the whole guarantee rests on is not true.
     * <p>
     * {@code PersistenceModule} builds the client with
     * {@code ReadPreference.nearest()}, applied AFTER the connection string, so an
     * unqualified read from this collection can be served by a secondary that has
     * not yet replicated the delete. The probe would then see a schedule that is
     * already gone on the primary, skip the compensating delete, and leave a fire
     * log carrying the erased user's conversationId behind with nothing left to
     * find it by — a GDPR erasure reporting success over data it did not remove.
     * The Javadoc asserted the primary read; only the deployment happening to be a
     * standalone {@code mongod} made it so.
     * <p>
     * Modelled here as two distinct views of one collection that disagree: the
     * default (nearest) view still holds the schedule, the primary view knows it is
     * gone. The compensation must fire, which it can only do by reading the latter.
     */
    @Test
    @DisplayName("logFire — probes the schedule on the PRIMARY, not on a lagging replica")
    void logFire_probesTheScheduleOnThePrimary() throws Exception {
        MongoDatabase database = mock(MongoDatabase.class);
        MongoCollection<Document> nearestView = mock(MongoCollection.class);
        MongoCollection<Document> primaryView = mock(MongoCollection.class);
        MongoCollection<Document> fireLogs = mock(MongoCollection.class);

        when(database.getCollection("eddi_schedules")).thenReturn(nearestView);
        when(database.getCollection("eddi_schedule_fire_logs")).thenReturn(fireLogs);
        when(nearestView.withReadPreference(ReadPreference.primary())).thenReturn(primaryView);

        // The secondary is behind: it still reports the just-erased schedule.
        FindIterable<Document> stale = mock(FindIterable.class);
        when(stale.projection(any())).thenReturn(stale);
        when(stale.first()).thenReturn(new Document("_id", "sched-erased"));
        when(nearestView.find(any(Bson.class))).thenReturn(stale);

        // The primary has committed the delete.
        FindIterable<Document> current = mock(FindIterable.class);
        when(current.projection(any())).thenReturn(current);
        when(current.first()).thenReturn(null);
        when(primaryView.find(any(Bson.class))).thenReturn(current);

        when(fireLogs.deleteOne(any(Bson.class))).thenReturn(mock(DeleteResult.class));
        when(jsonSerialization.serialize(any())).thenReturn("{}");
        when(jsonSerialization.deserialize(anyString(), eq(Document.class))).thenReturn(new Document());

        var replicaSetStore = new MongoScheduleStore(database, jsonSerialization, documentBuilder, 100);
        replicaSetStore.logFire(new ScheduleFireLog("log-late", "sched-erased", "fire-1",
                Instant.now(), Instant.now(), Instant.now(), "COMPLETED", "inst-1", "conv-erased", null, 1, 0.5));

        verify(primaryView).find(any(Bson.class));
        verify(nearestView, never()).find(any(Bson.class));
        verify(fireLogs).deleteOne(any(Bson.class));
    }

    /**
     * Same reasoning for the delete side. The ids resolved here are the input to
     * BOTH cascade passes, so a stale secondary omitting a schedule that the
     * primary's {@code deleteMany} then removes strands that schedule's fire logs
     * permanently — no later pass ever knows to look for them.
     */
    @Test
    @DisplayName("cascade — resolves the schedule ids on the PRIMARY, not on a lagging replica")
    void cascade_resolvesScheduleIdsOnThePrimary() throws Exception {
        MongoDatabase database = mock(MongoDatabase.class);
        MongoCollection<Document> nearestView = mock(MongoCollection.class);
        MongoCollection<Document> primaryView = mock(MongoCollection.class);
        MongoCollection<Document> fireLogs = mock(MongoCollection.class);

        when(database.getCollection("eddi_schedules")).thenReturn(nearestView);
        when(database.getCollection("eddi_schedule_fire_logs")).thenReturn(fireLogs);
        when(nearestView.withReadPreference(ReadPreference.primary())).thenReturn(primaryView);

        // The secondary has not replicated the newest schedule of this user yet.
        // Built before the when(...), never inside it: findingIds() stubs mocks of its
        // own, and Mockito reads that as an unfinished stubbing of the outer call.
        FindIterable<Document> staleIds = findingIds();
        FindIterable<Document> currentIds = findingIds("sched-fresh");
        when(nearestView.find(any(Bson.class))).thenReturn(staleIds);
        when(primaryView.find(any(Bson.class))).thenReturn(currentIds);

        DeleteResult deleted = mock(DeleteResult.class);
        when(deleted.getDeletedCount()).thenReturn(1L);
        when(nearestView.deleteMany(any(Bson.class))).thenReturn(deleted);
        when(fireLogs.deleteMany(any(Bson.class))).thenReturn(mock(DeleteResult.class));

        var replicaSetStore = new MongoScheduleStore(database, jsonSerialization, documentBuilder, 100);
        replicaSetStore.deleteSchedulesByUserId("user-erased");

        verify(primaryView).find(any(Bson.class));
        verify(nearestView, never()).find(any(Bson.class));

        // Both cascade passes must have seen the id the secondary was missing.
        ArgumentCaptor<Bson> logFilters = ArgumentCaptor.forClass(Bson.class);
        verify(fireLogs, times(2)).deleteMany(logFilters.capture());
        for (Bson filter : logFilters.getAllValues()) {
            assertTrue(filterJson(filter).contains("sched-fresh"),
                    "a schedule missing from the id resolution is stranded in both passes: " + filterJson(filter));
        }
    }

    /** A {@code find(...).projection(...)} that iterates the given schedule ids. */
    private static FindIterable<Document> findingIds(String... ids) {
        List<Document> docs = Arrays.stream(ids).map(id -> new Document("_id", id)).toList();
        // Built before the when(...) for the same reason as at the call site.
        MongoCursor<Document> cursor = cursorOver(docs);
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(iterable.projection(any())).thenReturn(iterable);
        when(iterable.iterator()).thenReturn(cursor);
        return iterable;
    }

    /** A one-shot cursor over {@code docs}; Mockito's default is an empty one. */
    private static MongoCursor<Document> cursorOver(List<Document> docs) {
        MongoCursor<Document> cursor = mock(MongoCursor.class);
        var it = docs.iterator();
        when(cursor.hasNext()).thenAnswer(inv -> it.hasNext());
        when(cursor.next()).thenAnswer(inv -> it.next());
        return cursor;
    }

    /**
     * Make {@code logFire}'s schedule lookup report the schedule present or absent.
     * The permissive default in {@link #stubFireLogCascadeDefaults()} leaves
     * {@code first()} returning null, i.e. absent.
     */
    private void stubScheduleExists(boolean exists) {
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(iterable.projection(any())).thenReturn(iterable);
        when(iterable.first()).thenReturn(exists ? new Document("_id", "sched-1") : null);
        when(scheduleCollection.find(any(Bson.class))).thenReturn(iterable);
    }

    /** Canonical JSON of a filter, so an assertion can read what it matched on. */
    private static String filterJson(Bson filter) {
        return filter.toBsonDocument(BsonDocument.class, MongoClientSettings.getDefaultCodecRegistry()).toJson();
    }

    // ==================== readFireLogs ====================

    @Test
    @DisplayName("readFireLogs — returns logs for schedule")
    void readFireLogs() throws Exception {
        Document doc = new Document("_id", "log-1").append("id", "log-1");
        MongoCursor<Document> cursor = mock(MongoCursor.class);
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(fireLogCollection.find(any(Bson.class))).thenReturn(iterable);
        when(iterable.sort(any(Document.class))).thenReturn(iterable);
        when(iterable.limit(anyInt())).thenReturn(iterable);
        doReturn(cursor).when(iterable).iterator();
        when(cursor.hasNext()).thenReturn(true, false);
        when(cursor.next()).thenReturn(doc);

        ScheduleFireLog fireLog = new ScheduleFireLog("log-1", "sched-1", "fire-1",
                Instant.now(), Instant.now(), Instant.now(), "COMPLETED", "inst-1", "conv-1", null, 1, 0.5);
        when(documentBuilder.build(any(Document.class), eq(ScheduleFireLog.class))).thenReturn(fireLog);

        List<ScheduleFireLog> result = store.readFireLogs("sched-1", 10);
        assertEquals(1, result.size());
    }

    // ==================== readFailedFireLogs ====================

    @Test
    @DisplayName("readFailedFireLogs — returns failed and dead-lettered logs")
    void readFailedFireLogs() throws Exception {
        Document doc = new Document("_id", "log-1");
        MongoCursor<Document> cursor = mock(MongoCursor.class);
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(fireLogCollection.find(any(Bson.class))).thenReturn(iterable);
        when(iterable.sort(any(Document.class))).thenReturn(iterable);
        when(iterable.limit(anyInt())).thenReturn(iterable);
        doReturn(cursor).when(iterable).iterator();
        when(cursor.hasNext()).thenReturn(true, false);
        when(cursor.next()).thenReturn(doc);

        ScheduleFireLog fireLog = new ScheduleFireLog("log-1", "sched-1", "fire-1",
                Instant.now(), Instant.now(), null, "FAILED", "inst-1", null, "error", 1, 0.0);
        when(documentBuilder.build(any(Document.class), eq(ScheduleFireLog.class))).thenReturn(fireLog);

        List<ScheduleFireLog> result = store.readFailedFireLogs(50);
        assertEquals(1, result.size());
    }

    // ==================== Helper ====================

    private void setupScheduleIteration() throws Exception {
        Document doc = new Document("_id", "sched-1");
        MongoCursor<Document> cursor = mock(MongoCursor.class);
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(scheduleCollection.find(any(Bson.class))).thenReturn(iterable);
        when(iterable.limit(anyInt())).thenReturn(iterable);
        doReturn(cursor).when(iterable).iterator();
        when(cursor.hasNext()).thenReturn(true, false);
        when(cursor.next()).thenReturn(doc);

        ScheduleConfiguration config = new ScheduleConfiguration();
        when(documentBuilder.build(any(Document.class), eq(ScheduleConfiguration.class))).thenReturn(config);
    }

    // ==================== G15: user-scoped erasure ====================

    /**
     * A schedule keeps the {@code userId} it fires conversations as. Left behind by
     * a GDPR erasure it goes on starting new conversations under the erased
     * identity — indefinitely recreating the data that was just removed.
     */
    @Test
    @DisplayName("deleteSchedulesByUserId — bulk-deletes on the userId field")
    void deleteSchedulesByUserId() throws Exception {
        DeleteResult deleteResult = mock(DeleteResult.class);
        when(deleteResult.getDeletedCount()).thenReturn(2L);
        when(scheduleCollection.deleteMany(any(Bson.class))).thenReturn(deleteResult);

        int count = store.deleteSchedulesByUserId("user-1");

        assertEquals(2, count);
        var captor = ArgumentCaptor.forClass(Bson.class);
        verify(scheduleCollection).deleteMany(captor.capture());
        assertTrue(captor.getValue().toString().contains("userId"),
                "the filter must scope the delete to the user: " + captor.getValue());
    }

    @Test
    @DisplayName("deleteSchedulesByUserId — a blank user deletes nothing")
    void deleteSchedulesByBlankUserIdDeletesNothing() throws Exception {
        assertEquals(0, store.deleteSchedulesByUserId(null));
        assertEquals(0, store.deleteSchedulesByUserId("  "));
        verify(scheduleCollection, never()).deleteMany(any(Bson.class));
    }
}
