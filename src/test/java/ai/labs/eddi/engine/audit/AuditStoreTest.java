/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit;

import ai.labs.eddi.engine.audit.model.AuditEntry;
import com.mongodb.MongoBulkWriteException;
import com.mongodb.MongoClientSettings;
import com.mongodb.MongoWriteException;
import com.mongodb.ServerAddress;
import com.mongodb.WriteError;
import com.mongodb.bulk.BulkWriteError;
import com.mongodb.bulk.BulkWriteResult;
import com.mongodb.bulk.WriteConcernError;
import com.mongodb.client.AggregateIterable;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.InsertManyOptions;
import com.mongodb.client.result.UpdateResult;
import jakarta.enterprise.inject.Instance;
import org.bson.BsonDocument;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.*;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SuppressWarnings("unchecked")
class AuditStoreTest {

    private MongoCollection<Document> collection;
    private AuditStore store;

    @BeforeEach
    void setUp() {
        MongoDatabase database = mock(MongoDatabase.class);
        collection = mock(MongoCollection.class);
        when(database.getCollection("audit_ledger")).thenReturn(collection);
        store = new AuditStore(database);
    }

    // ==================== appendEntry ====================

    @Test
    @DisplayName("appendEntry — inserts single document")
    void appendEntry() {
        AuditEntry entry = createEntry("conv-1", "agent-1");
        store.appendEntry(entry);
        verify(collection).insertOne(any(Document.class));
    }

    @Test
    @DisplayName("firstSignedSequences — one aggregation, with a bounded branch per conversation")
    void firstSignedSequences() {
        AggregateIterable<Document> found = mock(AggregateIterable.class);
        ArgumentCaptor<List<Document>> pipeline = ArgumentCaptor.captor();
        when(collection.aggregate(pipeline.capture())).thenReturn(found);
        doAnswer(call -> {
            call.<Consumer<Document>>getArgument(0).accept(new Document("conversationId", "conv-2").append("sequence", 4L));
            return null;
        }).when(found).forEach(any());

        assertEquals(Map.of("conv-2", 4L), store.firstSignedSequences(List.of("conv-1", "conv-2", "conv-2")));

        List<Document> asked = pipeline.getValue();
        assertEquals("conv-1", asked.getFirst().get("$match", Document.class).getString("conversationId"));
        assertTrue(asked.contains(new Document("$limit", 1)));
        assertEquals(1, asked.stream().filter(stage -> stage.containsKey("$unionWith")).count());
        List<Document> second = asked.getLast().get("$unionWith", Document.class).getList("pipeline", Document.class);
        assertEquals("conv-2", second.getFirst().get("$match", Document.class).getString("conversationId"));
        assertTrue(second.contains(new Document("$limit", 1)));

        assertTrue(store.firstSignedSequences(List.of()).isEmpty());
        verify(collection, times(1)).aggregate(anyList());
    }

    // ==================== appendBatch ====================

    /**
     * Unordered, deliberately: an ordered {@code insertMany} persists the prefix
     * and abandons everything behind the first rejected document, which combined
     * with the ledger's whole-batch retry meant a single bad entry discarded three
     * flush windows of unrelated conversations' records.
     */
    @Test
    @DisplayName("appendBatch — inserts multiple documents, unordered")
    void appendBatch() {
        List<AuditEntry> entries = List.of(
                createEntry("conv-1", "agent-1"),
                createEntry("conv-2", "agent-2"));
        store.appendBatch(entries);

        var options = ArgumentCaptor.forClass(InsertManyOptions.class);
        verify(collection).insertMany(anyList(), options.capture());
        assertFalse(options.getValue().isOrdered(), "one rejected document must not stop the ones behind it");
    }

    @Test
    @DisplayName("appendBatch — skips null input")
    void appendBatchNull() {
        store.appendBatch(null);
        verify(collection, never()).insertMany(anyList(), any(InsertManyOptions.class));
    }

    @Test
    @DisplayName("appendBatch — skips empty input")
    void appendBatchEmpty() {
        store.appendBatch(List.of());
        verify(collection, never()).insertMany(anyList(), any(InsertManyOptions.class));
    }

    /**
     * The ledger retries a failed batch entry by entry, and a bulk write is atomic
     * in neither backend — so the retry necessarily re-offers documents that
     * already landed. Treating {@code E11000} as success is what makes that
     * possible; the PostgreSQL insert carries {@code ON CONFLICT (id) DO NOTHING}
     * for the same reason.
     */
    @Test
    @DisplayName("appendEntry — a duplicate id is accepted, not raised")
    void appendEntryToleratesDuplicates() {
        doThrow(writeException(11000)).when(collection).insertOne(any(Document.class));
        assertDoesNotThrow(() -> store.appendEntry(createEntry("conv-1", "agent-1")));
    }

    @Test
    @DisplayName("appendEntry — any other write error still propagates")
    void appendEntryPropagatesRealFailures() {
        doThrow(writeException(121)).when(collection).insertOne(any(Document.class));
        assertThrows(MongoWriteException.class, () -> store.appendEntry(createEntry("conv-1", "agent-1")));
    }

    @Test
    @DisplayName("appendBatch — duplicate-key errors are ignored, other errors are not")
    void appendBatchToleratesDuplicatesOnly() {
        List<AuditEntry> entries = List.of(createEntry("conv-1", "agent-1"));

        doThrow(bulkWriteException(11000)).when(collection).insertMany(anyList(), any(InsertManyOptions.class));
        assertDoesNotThrow(() -> store.appendBatch(entries));

        doThrow(bulkWriteException(121)).when(collection).insertMany(anyList(), any(InsertManyOptions.class));
        assertThrows(MongoBulkWriteException.class, () -> store.appendBatch(entries),
                "a genuinely broken store must not be hidden behind the duplicate tolerance");
    }

    /**
     * Finding 03: a sequence counter has to be seeded from the highest position the
     * store holds, not from a row count — with a dead-lettered gap the two are
     * different numbers, and the count re-issues positions already handed out.
     */
    @Test
    @DisplayName("maxSequence — reads the highest stored position, UNSEQUENCED when there is none")
    void maxSequenceReadsTheHighestPosition() {
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(collection.find(any(Document.class))).thenReturn(iterable);
        when(iterable.sort(any(Bson.class))).thenReturn(iterable);
        when(iterable.projection(any(Bson.class))).thenReturn(iterable);
        when(iterable.limit(anyInt())).thenReturn(iterable);

        when(iterable.first()).thenReturn(new Document("sequence", 9L));
        assertEquals(9L, store.maxSequence("conv-1"));

        when(iterable.first()).thenReturn(null);
        assertEquals(AuditEntry.UNSEQUENCED, store.maxSequence("conv-1"));
    }

    /**
     * GDPR export and erasure both select on {@code userId}, and per-conversation
     * reads filter on {@code conversationId} and sort by timestamp — the ledger is
     * the largest never-pruned collection in the system, so both were full scans.
     * <p>
     * The third index is the one {@link AuditStore#maxSequence} needs, and it sits
     * on the submit hot path: seeding a conversation's chain counter now asks for
     * the highest stored sequence instead of a row count, and without an index that
     * descending sort is a collection scan on the largest collection in the system
     * — once per conversation, inline on the pipeline thread.
     */
    @Test
    @DisplayName("the constructor indexes userId, (conversationId, timestamp) and (conversationId, sequence)")
    void indexesCoverTheGdprAndConversationReads() {
        var indexes = ArgumentCaptor.forClass(Bson.class);
        verify(collection, atLeastOnce()).createIndex(indexes.capture());
        // Indexes.compoundIndex has no useful toString; render the key document.
        List<String> created = indexes.getAllValues().stream()
                .map(bson -> bson.toBsonDocument(BsonDocument.class, MongoClientSettings.getDefaultCodecRegistry()).toJson())
                .toList();

        assertTrue(created.stream().anyMatch(i -> i.contains("userId")), "GDPR export/erasure scan by userId: " + created);
        assertTrue(created.stream().anyMatch(i -> i.contains("conversationId") && i.contains("timestamp")),
                "per-conversation reads filter and sort together: " + created);
        assertTrue(created.stream().anyMatch(i -> i.contains("conversationId") && i.contains("sequence")),
                "maxSequence sorts by sequence within a conversation on the submit path: " + created);
        assertTrue(created.contains("{\"taskId\": 1, \"timestamp\": -1, \"_id\": -1}"),
                "the listing by task filters and sorts together: " + created);
    }

    private static MongoWriteException writeException(int code) {
        return new MongoWriteException(new WriteError(code, "write error", new BsonDocument()), new ServerAddress(), Set.of());
    }

    /**
     * The failover shape: {@code w=majority} could not be acknowledged, so the
     * driver raises {@code MongoBulkWriteException} with an EMPTY write-error list
     * and a write-concern error. Filtering only the per-document errors treated
     * that as success — the ledger cleared its in-flight batch, reset its failure
     * counter and left the chain counters past positions a rollback could still
     * erase: no retry, no dead-letter record, no dropped-counter increment, and
     * {@code /auditstore/verify} reporting the conversation BROKEN later on. The
     * production connection string sets {@code w=majority}, so this is the ordinary
     * election shape rather than an exotic one.
     */
    @Test
    @DisplayName("appendBatch — a write-concern failure with no document errors is not success")
    void appendBatchPropagatesAWriteConcernError() {
        List<AuditEntry> entries = List.of(createEntry("conv-1", "agent-1"));

        doThrow(writeConcernFailure()).when(collection).insertMany(anyList(), any(InsertManyOptions.class));

        assertThrows(MongoBulkWriteException.class, () -> store.appendBatch(entries),
                "an unacknowledged batch must not be counted as persisted");
    }

    /**
     * And the same shape alongside a tolerated duplicate: the duplicate is not what
     * makes it safe to swallow.
     */
    @Test
    @DisplayName("appendBatch — a write-concern failure propagates even when the only document error is a duplicate")
    void appendBatchPropagatesAWriteConcernErrorEvenWithDuplicates() {
        List<AuditEntry> entries = List.of(createEntry("conv-1", "agent-1"));

        doThrow(new MongoBulkWriteException(
                BulkWriteResult.acknowledged(0, 0, 0, 0, List.of(), List.of()),
                List.of(new BulkWriteError(11000, "duplicate key", new BsonDocument(), 0)),
                writeConcernError(), new ServerAddress(), Set.of()))
                .when(collection).insertMany(anyList(), any(InsertManyOptions.class));

        assertThrows(MongoBulkWriteException.class, () -> store.appendBatch(entries));
    }

    private static MongoBulkWriteException bulkWriteException(int code) {
        return new MongoBulkWriteException(
                BulkWriteResult.acknowledged(0, 0, 0, 0, List.of(), List.of()),
                List.of(new BulkWriteError(code, "write error", new BsonDocument(), 0)),
                null, new ServerAddress(), Set.of());
    }

    private static MongoBulkWriteException writeConcernFailure() {
        return new MongoBulkWriteException(
                BulkWriteResult.acknowledged(1, 0, 0, 0, List.of(), List.of()),
                List.of(), writeConcernError(), new ServerAddress(), Set.of());
    }

    /** 64 is {@code WriteConcernFailed} — what a majority write times out with. */
    private static WriteConcernError writeConcernError() {
        return new WriteConcernError(64, "WriteConcernFailed", "waiting for replication timed out", new BsonDocument());
    }

    // ==================== getEntries ====================

    @Test
    @DisplayName("getEntries — returns entries for conversation")
    void getEntries() {
        setupQueryIteration(createAuditDoc());

        List<AuditEntry> result = store.getEntries("conv-1", 0, 10);
        assertEquals(1, result.size());
    }

    @Test
    @DisplayName("getEntries — handles skip and limit")
    void getEntriesWithSkipLimit() {
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(collection.find(any(Document.class))).thenReturn(iterable);
        when(iterable.sort(any(Document.class))).thenReturn(iterable);
        when(iterable.skip(5)).thenReturn(iterable);
        when(iterable.limit(10)).thenReturn(iterable);
        MongoCursor<Document> cursor = mock(MongoCursor.class);
        doReturn(cursor).when(iterable).iterator();
        when(cursor.hasNext()).thenReturn(false);

        List<AuditEntry> result = store.getEntries("conv-1", 5, 10);
        assertTrue(result.isEmpty());
    }

    // ==================== getEntriesByAgent ====================

    @Test
    @DisplayName("getEntriesByAgent — without version filter")
    void getEntriesByAgentNoVersion() {
        setupQueryIteration(createAuditDoc());

        List<AuditEntry> result = store.getEntriesByAgent("agent-1", null, 0, 10);
        assertEquals(1, result.size());
    }

    @Test
    @DisplayName("getEntriesByAgent — with version filter")
    void getEntriesByAgentWithVersion() {
        setupQueryIteration(createAuditDoc());

        List<AuditEntry> result = store.getEntriesByAgent("agent-1", 1, 0, 10);
        assertEquals(1, result.size());
    }

    // ==================== countByConversation ====================

    @Test
    @DisplayName("countByConversation — returns document count")
    void countByConversation() {
        when(collection.countDocuments(any(Document.class))).thenReturn(42L);
        assertEquals(42L, store.countByConversation("conv-1"));
    }

    // ==================== getEntriesByUserId ====================

    @Test
    @DisplayName("getEntriesByUserId — returns entries for user")
    void getEntriesByUserId() {
        setupQueryIteration(createAuditDoc());

        List<AuditEntry> result = store.getEntriesByUserId("user-1", 0, 10);
        assertEquals(1, result.size());
    }

    // ==================== pseudonymizeByUserId ====================

    @Test
    @DisplayName("pseudonymizeByUserId — returns modified count")
    void pseudonymizeByUserId() {
        UpdateResult updateResult = mock(UpdateResult.class);
        when(updateResult.getModifiedCount()).thenReturn(5L);
        when(collection.updateMany(any(Document.class), any(Document.class))).thenReturn(updateResult);

        assertEquals(5L, store.pseudonymizeByUserId("real-user", "pseudo-user"));
    }

    /**
     * L-S2: v5 rows sign a keyed pseudonym, so each key's rows get the pseudonym
     * computed under that key first, and only the remaining rows get the caller's
     * unkeyed one. Writing the unkeyed pseudonym into a v5 row would make an
     * erasure look like tampering.
     */
    @Test
    @DisplayName("pseudonymizeByUserId — v5 rows get the keyed pseudonym of the key that signed them, then the rest")
    @SuppressWarnings("unchecked")
    void pseudonymizeByUserIdKeysV5Rows() {
        AuditKeyring keyring = AuditKeyring.fromMasterKey("master-key-1234567890");
        Instance<AuditKeyring> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(true);
        when(instance.get()).thenReturn(keyring);
        MongoDatabase database = mock(MongoDatabase.class);
        when(database.getCollection(anyString())).thenReturn(collection);
        var keyed = new AuditStore(database, instance);

        UpdateResult updateResult = mock(UpdateResult.class);
        when(updateResult.getModifiedCount()).thenReturn(2L);
        when(collection.updateMany(any(Bson.class), any(Document.class))).thenReturn(updateResult);

        assertEquals(4L, keyed.pseudonymizeByUserId("real-user", "pseudo-user"));

        var filters = ArgumentCaptor.forClass(Bson.class);
        var updates = ArgumentCaptor.forClass(Document.class);
        verify(collection, times(2)).updateMany(filters.capture(), updates.capture());
        var key = keyring.signingKey();
        String keyedFilter = filters.getAllValues().get(0).toBsonDocument(BsonDocument.class, MongoClientSettings.getDefaultCodecRegistry()).toJson();
        assertTrue(keyedFilter.contains("v5:" + key.id() + ":"), keyedFilter);
        assertEquals(AuditHmac.keyedPseudonymFor("real-user", key.pseudonymKey()),
                updates.getAllValues().get(0).get("$set", Document.class).get("userId"));
        assertEquals("pseudo-user", updates.getAllValues().get(1).get("$set", Document.class).get("userId"));
    }

    // ==================== Helpers ====================

    private AuditEntry createEntry(String conversationId, String agentId) {
        return new AuditEntry("entry-1", conversationId, agentId, 1, "user-1",
                "production", 0, "task-1", "LlmTask", 0, 100L,
                Map.of("text", "hello"), Map.of("response", "hi"),
                null, null, List.of("action1"), 0.01,
                Instant.now(), null, null);
    }

    private Document createAuditDoc() {
        Document doc = new Document();
        doc.put("_id", "entry-1");
        doc.put("conversationId", "conv-1");
        doc.put("agentId", "agent-1");
        doc.put("agentVersion", 1);
        doc.put("userId", "user-1");
        doc.put("environment", "production");
        doc.put("stepIndex", 0);
        doc.put("taskId", "task-1");
        doc.put("taskType", "LlmTask");
        doc.put("taskIndex", 0);
        doc.put("durationMs", 100L);
        doc.put("actions", List.of("action1"));
        doc.put("cost", 0.01);
        doc.put("timestamp", Date.from(Instant.now()));
        return doc;
    }

    private void setupQueryIteration(Document doc) {
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(collection.find(any(Document.class))).thenReturn(iterable);
        when(iterable.sort(any(Document.class))).thenReturn(iterable);
        when(iterable.skip(anyInt())).thenReturn(iterable);
        when(iterable.limit(anyInt())).thenReturn(iterable);
        MongoCursor<Document> cursor = mock(MongoCursor.class);
        doReturn(cursor).when(iterable).iterator();
        when(cursor.hasNext()).thenReturn(true, false);
        when(cursor.next()).thenReturn(doc);
    }

    // ==================== G18: sequence round-trip ====================

    /**
     * The sequence is part of the signed payload, so a store that dropped it on
     * write would make every one of its rows verify as tampered. This store
     * advertises support for it — and must actually persist it.
     */
    @Test
    @DisplayName("supportsSequence — the sequence survives a write")
    void sequenceIsPersisted() {
        AuditEntry entry = createEntry("conv-1", "agent-1").withSequence(11);

        assertTrue(store.supportsSequence());

        store.appendEntry(entry);

        var captor = org.mockito.ArgumentCaptor.forClass(Document.class);
        verify(collection).insertOne(captor.capture());
        assertEquals(11L, ((Number) captor.getValue().get("sequence")).longValue());
    }

    @Test
    @DisplayName("a document written before sequencing reads back as unsequenced")
    void legacyDocumentReadsBackUnsequenced() {
        // createAuditDoc() has no "sequence" field — exactly a pre-upgrade row.
        setupQueryIteration(createAuditDoc());

        List<AuditEntry> result = store.getEntries("conv-1", 0, 10);

        assertEquals(1, result.size());
        assertEquals(AuditEntry.UNSEQUENCED, result.getFirst().sequence());
    }

    @Test
    @DisplayName("a stored sequence reads back unchanged")
    void storedSequenceReadsBack() {
        Document doc = createAuditDoc();
        doc.put("sequence", 11L);
        setupQueryIteration(doc);

        List<AuditEntry> result = store.getEntries("conv-1", 0, 10);

        assertEquals(11L, result.getFirst().sequence());
    }

    // ==================== GDPR: redactEntry ====================

    private static AuditEntry redactedEntry(String hmac) {
        return new AuditEntry("entry-1", "conv-1", "agent-1", 1, "gdpr-erased:k1:abc", "production", 0, "ai.labs.llm", "llm", 0, 5L,
                Map.of("gdprRedaction", Map.of("reason", "GDPR Art. 17 erasure")), null, null, null, List.of("reply"), 0.0, Instant.now(), hmac,
                null, 3L);
    }

    @Test
    @DisplayName("redactEntry — sets the redacted fields, unsets the removed ones, conditional on id and HMAC")
    void redactEntry_rewritesOnlyTheErasureFields() {
        UpdateResult result = mock(UpdateResult.class);
        when(result.getModifiedCount()).thenReturn(1L);
        when(collection.updateOne(any(Bson.class), any(Document.class))).thenReturn(result);

        assertTrue(store.redactEntry(redactedEntry("v5:new"), "v5:old"));

        ArgumentCaptor<Bson> filter = ArgumentCaptor.forClass(Bson.class);
        ArgumentCaptor<Document> update = ArgumentCaptor.forClass(Document.class);
        verify(collection).updateOne(filter.capture(), update.capture());
        BsonDocument rendered = filter.getValue().toBsonDocument(BsonDocument.class, MongoClientSettings.getDefaultCodecRegistry());
        assertTrue(rendered.toJson().contains("\"_id\": \"entry-1\""), rendered.toJson());
        assertTrue(rendered.toJson().contains("\"hmac\": \"v5:old\""), "conditional on the HMAC that was read: " + rendered.toJson());

        Document set = update.getValue().get("$set", Document.class);
        assertEquals("gdpr-erased:k1:abc", set.getString("userId"));
        assertEquals("v5:new", set.getString("hmac"));
        assertTrue(set.containsKey("input"));
        Document unset = update.getValue().get("$unset", Document.class);
        assertTrue(unset.keySet().containsAll(List.of("output", "llmDetail", "toolCalls", "agentSignature")), unset.toJson());
        assertFalse(set.containsKey("sequence"), "the chain position is never rewritten");
        assertFalse(set.containsKey("timestamp"));
    }

    @Test
    @DisplayName("redactEntry — a row whose HMAC changed since it was read is not overwritten")
    void redactEntry_reportsAStaleRow() {
        UpdateResult result = mock(UpdateResult.class);
        when(result.getModifiedCount()).thenReturn(0L);
        when(collection.updateOne(any(Bson.class), any(Document.class))).thenReturn(result);

        assertFalse(store.redactEntry(redactedEntry("v5:new"), "v5:old"));
    }

    @Test
    @DisplayName("getEntriesByTask — filters by taskId and, when given, the actor")
    void getEntriesByTask_filtersByTaskAndActor() {
        FindIterable<Document> iterable = mock(FindIterable.class);
        MongoCursor<Document> cursor = mock(MongoCursor.class);
        when(collection.find(any(Bson.class))).thenReturn(iterable);
        when(iterable.sort(any(Bson.class))).thenReturn(iterable);
        when(iterable.skip(anyInt())).thenReturn(iterable);
        when(iterable.limit(anyInt())).thenReturn(iterable);
        when(iterable.iterator()).thenReturn(cursor);
        when(cursor.hasNext()).thenReturn(false);

        store.getEntriesByTask("ai.labs.admin", "admin-ann", 0, 10);
        store.getEntriesByTask("ai.labs.admin", null, 0, 10);
        store.getEntriesByTask("ai.labs.documents.library", null, "00ff", 0, 10);

        ArgumentCaptor<Bson> filters = ArgumentCaptor.forClass(Bson.class);
        verify(collection, times(3)).find(filters.capture());
        assertEquals(new Document("taskId", "ai.labs.admin").append("userId", "admin-ann"), filters.getAllValues().get(0));
        assertEquals(new Document("taskId", "ai.labs.documents.library").append("output.documentId", "00ff"), filters.getAllValues().get(2));
        assertEquals(new Document("taskId", "ai.labs.admin"), filters.getAllValues().get(1));
        verify(iterable, times(3)).sort(new Document("timestamp", -1).append("_id", -1));
    }
}
