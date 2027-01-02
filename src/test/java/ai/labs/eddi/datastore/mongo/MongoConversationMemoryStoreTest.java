/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.mongo;

import ai.labs.eddi.configs.hitl.HitlTimeoutPolicy;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.bootstrap.PersistenceModule;
import ai.labs.eddi.datastore.mongo.codec.JacksonProvider;
import ai.labs.eddi.datastore.serialization.SerializationCustomizer;
import ai.labs.eddi.engine.memory.ConcurrentConversationModificationException;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.ConversationMemoryStore;
import ai.labs.eddi.engine.memory.ConversationMemoryStoreTestAccess;
import ai.labs.eddi.engine.hitl.context.RenderedApprovalContext;
import ai.labs.eddi.engine.hitl.context.RenderedApprovalContext.Item;
import ai.labs.eddi.engine.memory.model.ConversationGenerationCandidate;
import ai.labs.eddi.engine.memory.model.GenerationUpgradeOutcome;
import ai.labs.eddi.engine.memory.model.ConversationListingSummary;
import ai.labs.eddi.engine.memory.model.ConversationActivitySummary;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.StepAgentVersions;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.configs.properties.model.Property;
import ai.labs.eddi.engine.memory.ConversationFencedException;
import ai.labs.eddi.engine.memory.ConversationTooLargeException;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch.PendingToolCall;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.org.OrgId;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.mongodb.MongoClientSettings;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import ai.labs.eddi.perf.ConversationCorpus;
import de.undercouch.bson4jackson.BsonFactory;
import de.undercouch.bson4jackson.BsonParser;
import java.time.Instant;
import org.bson.BsonBinaryReader;
import org.bson.BsonDocument;
import org.bson.BsonType;
import org.bson.Document;
import org.bson.RawBsonDocument;
import org.bson.types.ObjectId;
import java.util.LinkedHashMap;
import org.bson.codecs.*;
import org.bson.codecs.configuration.CodecRegistry;
import org.junit.jupiter.api.*;
import org.testcontainers.mongodb.MongoDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.TreeSet;
import java.util.Date;
import java.util.ArrayList;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Set;

import com.mongodb.ConnectionString;
import static ai.labs.eddi.engine.memory.ConversationMemoryUtilities.convertConversationMemory;
import static ai.labs.eddi.engine.memory.ConversationMemoryUtilities.convertConversationMemorySnapshot;
import static org.bson.codecs.configuration.CodecRegistries.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for {@link ConversationMemoryStore} (MongoDB) using
 * Testcontainers.
 * <p>
 * Requires a custom codec registry (JacksonProvider) because the store uses
 * {@code getCollection(name, ConversationMemorySnapshot.class)}.
 *
 * @since 6.0.0
 */
@Testcontainers
@DisplayName("MongoConversationMemoryStore IT")
class MongoConversationMemoryStoreTest {

    private static final String DB_NAME = "eddi_conv_test";

    @Container
    static final MongoDBContainer MONGO = new MongoDBContainer("mongo:6.0");

    private static MongoClient mongoClient;
    private static MongoDatabase database;
    private static ConversationMemoryStore store;

    @BeforeAll
    static void init() {
        // Build BSON-aware ObjectMapper matching production PersistenceModule
        BsonFactory bsonFactory = new BsonFactory();
        bsonFactory.enable(BsonParser.Feature.HONOR_DOCUMENT_LENGTH);
        var bsonMapper = new ObjectMapper(bsonFactory);
        bsonMapper.registerModule(new JavaTimeModule());
        bsonMapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        new SerializationCustomizer(false).customize(bsonMapper);

        CodecRegistry codecRegistry = fromRegistries(
                MongoClientSettings.getDefaultCodecRegistry(),
                fromCodecs(new RawBsonDocumentCodec()),
                fromProviders(
                        new ValueCodecProvider(),
                        new BsonValueCodecProvider(),
                        new DocumentCodecProvider(),
                        new IterableCodecProvider(),
                        new MapCodecProvider(),
                        new JacksonProvider(bsonMapper)));

        var settings = MongoClientSettings.builder()
                .applyConnectionString(new ConnectionString(MONGO.getConnectionString()))
                .codecRegistry(codecRegistry)
                .build();

        mongoClient = MongoClients.create(settings);
        database = mongoClient.getDatabase(DB_NAME);
        store = new ConversationMemoryStore(database);
    }

    @AfterAll
    static void closeMongo() {
        if (mongoClient != null) {
            mongoClient.close();
        }
    }

    @BeforeEach
    void clean() {
        database.getCollection("conversationmemories").drop();
    }

    // ─── Store + Load ───────────────────────────────────────────

    @Nested
    @DisplayName("Store and Load")
    class StoreAndLoad {

        @Test
        @DisplayName("store new snapshot — generates ID and round-trips")
        void storeNewSnapshot() throws IResourceStore.ResourceStoreException {
            var snapshot = createSnapshot(null, "agent1", 1, "user1",
                    ConversationState.IN_PROGRESS);

            String id = store.storeConversationMemorySnapshot(snapshot);
            assertNotNull(id);

            var loaded = store.loadConversationMemorySnapshot(id);
            assertNotNull(loaded);
            assertEquals(id, loaded.getConversationId());
            assertEquals("agent1", loaded.getAgentId());
            assertEquals(1, loaded.getAgentVersion());
            assertEquals(ConversationState.IN_PROGRESS, loaded.getConversationState());
        }

        @Test
        @DisplayName("update existing snapshot — preserves ID, updates state")
        void updateExistingSnapshot() throws IResourceStore.ResourceStoreException {
            var snapshot = createSnapshot(null, "agent1", 1, "user1",
                    ConversationState.IN_PROGRESS);
            String id = store.storeConversationMemorySnapshot(snapshot);

            snapshot.setConversationId(id);
            snapshot.setId(id);
            snapshot.setConversationState(ConversationState.ENDED);
            store.storeConversationMemorySnapshot(snapshot);

            var loaded = store.loadConversationMemorySnapshot(id);
            assertEquals(ConversationState.ENDED, loaded.getConversationState());
        }

        @Test
        @DisplayName("load non-existent — returns null")
        void loadNonExistent() {
            assertNull(store.loadConversationMemorySnapshot("000000000000000000000000"));
        }

        /**
         * A HITL resume may re-supply a secret only for a key the paused turn stored as
         * one, and reads that flag from the loaded snapshot. The stored document always
         * carried it; the load dropped it, so every such resume was refused with 400.
         */
        @Test
        @DisplayName("a secret context entry keeps its secret flag through a round trip")
        void secretContextEntryKeepsItsFlag() throws IResourceStore.ResourceStoreException {
            var snapshot = createSnapshot(null, "agent1", 1, "user1",
                    ConversationState.AWAITING_HUMAN);
            snapshot.getConversationSteps().add(stepWithSecretAndOrdinaryContext());

            String id = store.storeConversationMemorySnapshot(snapshot);

            var results = store.loadConversationMemorySnapshot(id).getConversationSteps().get(0)
                    .getWorkflows().get(0).getLifecycleTasks();
            var token = assertInstanceOf(Context.class, results.get(0).getResult());
            assertEquals(Boolean.TRUE, token.getSecret());
            assertEquals(MemoryKeys.SECRET_CONTEXT_PLACEHOLDER, token.getValue());
            var language = assertInstanceOf(Context.class, results.get(1).getResult());
            assertNull(language.getSecret(), "an ordinary entry stays unmarked");
            assertEquals("de", language.getValue());
        }

        /**
         * G12 against the REAL driver: {@code ConversationMemoryStoreResilienceTest}
         * proves the branch with a mocked {@code UpdateResult}, which cannot
         * substantiate the driver-semantics claim that a non-upserting
         * {@code replaceOne} against a deleted document reports
         * {@code matchedCount == 0} rather than silently re-inserting it.
         */
        @Test
        @DisplayName("G12 — a conversation deleted mid-turn surfaces as an error, not silent loss")
        void concurrentDeleteDuringTurnIsReported() throws IResourceStore.ResourceStoreException {
            var snapshot = createSnapshot(null, "agent1", 1, "user1", ConversationState.IN_PROGRESS);
            String id = store.storeConversationMemorySnapshot(snapshot);
            snapshot.setId(id);
            snapshot.setConversationId(id);

            // the turn is still running when the document is erased
            store.deleteConversationMemorySnapshot(id);

            var thrown = assertThrows(IResourceStore.ResourceStoreException.class,
                    () -> store.storeConversationMemorySnapshot(snapshot));
            assertTrue(thrown.getMessage().contains(id), thrown.getMessage());
            assertTrue(thrown.getMessage().contains("NOT persisted"), thrown.getMessage());
            assertNull(store.loadConversationMemorySnapshot(id),
                    "the store must not resurrect the erased conversation");
        }
    }

    // ─── State Management ───────────────────────────────────────

    @Nested
    @DisplayName("State Management")
    class StateManagement {

        @Test
        @DisplayName("setConversationState — updates state")
        void setConversationState() throws IResourceStore.ResourceStoreException {
            String id = store.storeConversationMemorySnapshot(
                    createSnapshot(null, "a", 1, "u", ConversationState.IN_PROGRESS));

            store.setConversationState(id, ConversationState.ENDED);
            assertEquals(ConversationState.ENDED, store.getConversationState(id));
        }

        @Test
        @DisplayName("getConversationState — returns null for non-existent")
        void getStateNonExistent() {
            assertNull(store.getConversationState("000000000000000000000000"));
        }
    }

    // ─── Delete ─────────────────────────────────────────────────

    @Test
    @DisplayName("deleteConversationMemorySnapshot — removes snapshot")
    void deleteSnapshot() throws IResourceStore.ResourceStoreException {
        String id = store.storeConversationMemorySnapshot(
                createSnapshot(null, "a", 1, "u", ConversationState.IN_PROGRESS));

        store.deleteConversationMemorySnapshot(id);
        assertNull(store.loadConversationMemorySnapshot(id));
    }

    // ─── Active Conversation Queries ────────────────────────────

    @Nested
    @DisplayName("Active Conversation Queries")
    class ActiveQueries {

        @Test
        @DisplayName("loadActiveConversationMemorySnapshot — excludes ENDED")
        void loadActive() throws IResourceStore.ResourceStoreException {
            store.storeConversationMemorySnapshot(
                    createSnapshot(null, "agent1", 1, "u1", ConversationState.IN_PROGRESS));
            store.storeConversationMemorySnapshot(
                    createSnapshot(null, "agent1", 1, "u2", ConversationState.IN_PROGRESS));
            String endedId = store.storeConversationMemorySnapshot(
                    createSnapshot(null, "agent1", 1, "u3", ConversationState.IN_PROGRESS));
            store.setConversationState(endedId, ConversationState.ENDED);

            List<ConversationMemorySnapshot> active = store.loadActiveConversationMemorySnapshot("agent1", 1);
            assertEquals(2, active.size());
        }

        @Test
        @DisplayName("getActiveConversationCountsByGeneration — groups open conversations by their own generation, across versions")
        void activeCountsByGeneration() throws Exception {
            // Generation 2 spread over three agent versions, as after compatible saves:
            // the count is by what the conversation is, not by where it last ran
            store.storeConversationMemorySnapshot(withGeneration("gen-agent", 1, 2, ConversationState.IN_PROGRESS));
            store.storeConversationMemorySnapshot(withGeneration("gen-agent", 2, 2, ConversationState.READY));
            store.storeConversationMemorySnapshot(withGeneration("gen-agent", 3, 2, ConversationState.IN_PROGRESS));
            store.storeConversationMemorySnapshot(withGeneration("gen-agent", 1, 1, ConversationState.IN_PROGRESS));
            store.storeConversationMemorySnapshot(withGeneration("gen-agent", 1, null, ConversationState.IN_PROGRESS));
            // ended and paused conversations do not count, as in getActiveConversationCount
            String endedId = store.storeConversationMemorySnapshot(withGeneration("gen-agent", 3, 2, ConversationState.IN_PROGRESS));
            store.setConversationState(endedId, ConversationState.ENDED);
            store.storeConversationMemorySnapshot(withGeneration("gen-agent", 3, 2, ConversationState.AWAITING_HUMAN));
            // another agent is never mixed in
            store.storeConversationMemorySnapshot(withGeneration("other-agent", 1, 2, ConversationState.IN_PROGRESS));

            Map<Integer, Long> counts = store.getActiveConversationCountsByGeneration("gen-agent");

            assertEquals(3, counts.size(), counts.toString());
            assertEquals(3L, counts.get(2));
            assertEquals(1L, counts.get(1));
            assertEquals(1L, counts.get(null), "a conversation without a generation is counted under null");
            assertTrue(counts.containsKey(null));
            assertTrue(store.getActiveConversationCountsByGeneration("nobody").isEmpty());
        }

        private ConversationMemorySnapshot withGeneration(String agentId, int agentVersion, Integer generation,
                                                          ConversationState state) {
            var snapshot = createSnapshot(null, agentId, agentVersion, "u", state);
            snapshot.setCompatibilityGeneration(generation);
            return snapshot;
        }

        @Test
        @DisplayName("getActiveConversationCount — counts non-ENDED only")
        void activeCount() throws IResourceStore.ResourceStoreException {
            store.storeConversationMemorySnapshot(
                    createSnapshot(null, "agent2", 1, "u1", ConversationState.IN_PROGRESS));
            String endedId = store.storeConversationMemorySnapshot(
                    createSnapshot(null, "agent2", 1, "u2", ConversationState.IN_PROGRESS));
            store.setConversationState(endedId, ConversationState.ENDED);

            assertEquals(1L, store.getActiveConversationCount("agent2", 1));
        }

        @Test
        @DisplayName("getEndedConversationIds — returns only ENDED")
        void endedIds() throws IResourceStore.ResourceStoreException {
            store.storeConversationMemorySnapshot(
                    createSnapshot(null, "a", 1, "u", ConversationState.IN_PROGRESS));
            String endedId = store.storeConversationMemorySnapshot(
                    createSnapshot(null, "a", 1, "u", ConversationState.IN_PROGRESS));
            store.setConversationState(endedId, ConversationState.ENDED);

            List<String> ended = store.getEndedConversationIds();
            assertEquals(1, ended.size());
            assertEquals(endedId, ended.getFirst());
        }

        @Test
        @DisplayName("getConversationUsage — counts across versions, active only non-ended, distinct users")
        void usage() throws IResourceStore.ResourceStoreException {
            store.storeConversationMemorySnapshot(createSnapshot(null, "usageAgent", 1, "u1", ConversationState.IN_PROGRESS));
            store.storeConversationMemorySnapshot(createSnapshot(null, "usageAgent", 2, "u1", ConversationState.IN_PROGRESS));
            String endedId = store.storeConversationMemorySnapshot(
                    createSnapshot(null, "usageAgent", 2, "u2", ConversationState.IN_PROGRESS));
            store.setConversationState(endedId, ConversationState.ENDED);
            store.storeConversationMemorySnapshot(createSnapshot(null, "otherAgent", 1, "u3", ConversationState.IN_PROGRESS));

            var usage = store.getConversationUsage("usageAgent");

            assertEquals(3, usage.total());
            assertEquals(2, usage.active());
            assertEquals(2, usage.distinctUsers());
        }
    }

    // ─── IResourceStore Adapter ─────────────────────────────────

    @Nested
    @DisplayName("IResourceStore Adapter")
    class ResourceStoreAdapter {

        @Test
        @DisplayName("create + read round-trip")
        void createAndRead() throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException {
            var snapshot = createSnapshot(null, "a", 1, "u", ConversationState.IN_PROGRESS);
            var resourceId = store.create(snapshot);
            assertNotNull(resourceId.getId());

            var loaded = store.read(resourceId.getId(), resourceId.getVersion());
            assertNotNull(loaded);
        }

        @Test
        @DisplayName("getCurrentResourceId — returns same ID")
        void getCurrentResourceId() {
            var resourceId = store.getCurrentResourceId("test-id");
            assertEquals("test-id", resourceId.getId());
            assertEquals(0, resourceId.getVersion());
        }
    }

    // ─── GDPR ───────────────────────────────────────────────────

    @Nested
    @DisplayName("GDPR Operations")
    class GdprOps {

        @Test
        @DisplayName("getConversationIdsByUserId — finds by userId")
        void getByUserId() throws IResourceStore.ResourceStoreException {
            store.storeConversationMemorySnapshot(
                    createSnapshot(null, "a", 1, "target_user", ConversationState.IN_PROGRESS));
            store.storeConversationMemorySnapshot(
                    createSnapshot(null, "a", 1, "target_user", ConversationState.ENDED));
            store.storeConversationMemorySnapshot(
                    createSnapshot(null, "a", 1, "other_user", ConversationState.IN_PROGRESS));

            List<String> ids = store.getConversationIdsByUserId("target_user");
            assertEquals(2, ids.size());
        }

        @Test
        @DisplayName("getConversationIdsByUserIdPrefix — finds what starts with it, compared literally")
        void getByUserIdPrefix() throws IResourceStore.ResourceStoreException {
            String first = store.storeConversationMemorySnapshot(createSnapshot(null, "a", 1, "agent-test:r.1:0:1", ConversationState.ENDED));
            String second = store.storeConversationMemorySnapshot(createSnapshot(null, "a", 1, "agent-test:r.1:12:3", ConversationState.READY));
            for (String other : List.of("agent-test:r.10:0:1", "agent-test:rx1:0:1", "x-agent-test:r.1:0:1", "AGENT-TEST:r.1:0:1")) {
                store.storeConversationMemorySnapshot(createSnapshot(null, "a", 1, other, ConversationState.ENDED));
            }

            assertEquals(Set.of(first, second), Set.copyOf(store.getConversationIdsByUserIdPrefix("agent-test:r.1:")));
        }

        @Test
        @DisplayName("deleteConversationsByUserId — removes all for user")
        void deleteByUserId() throws IResourceStore.ResourceStoreException {
            store.storeConversationMemorySnapshot(
                    createSnapshot(null, "a", 1, "delete_me", ConversationState.IN_PROGRESS));
            store.storeConversationMemorySnapshot(
                    createSnapshot(null, "a", 1, "delete_me", ConversationState.ENDED));
            store.storeConversationMemorySnapshot(
                    createSnapshot(null, "a", 1, "keep_me", ConversationState.IN_PROGRESS));

            long deleted = store.deleteConversationsByUserId("delete_me");
            assertEquals(2, deleted);
            assertTrue(store.getConversationIdsByUserId("delete_me").isEmpty());
            assertEquals(1, store.getConversationIdsByUserId("keep_me").size());
        }
    }

    // ─── HITL primitives ────────────────────────────────────────

    @Nested
    @DisplayName("HITL primitives")
    class HitlPrimitives {

        @Test
        @DisplayName("compareAndSetState succeeds only from the expected state")
        void compareAndSetState() throws IResourceStore.ResourceStoreException {
            var snapshot = createSnapshot(null, "agent1", 1, "user1", ConversationState.AWAITING_HUMAN);
            String id = store.storeConversationMemorySnapshot(snapshot);

            assertFalse(store.compareAndSetState(id, ConversationState.READY, ConversationState.IN_PROGRESS),
                    "CAS from a wrong expected state must fail");
            assertEquals(ConversationState.AWAITING_HUMAN, store.getConversationState(id));

            assertTrue(store.compareAndSetState(id, ConversationState.AWAITING_HUMAN, ConversationState.IN_PROGRESS));
            assertEquals(ConversationState.IN_PROGRESS, store.getConversationState(id));

            assertFalse(store.compareAndSetState(id, ConversationState.AWAITING_HUMAN, ConversationState.IN_PROGRESS),
                    "a second identical CAS must lose");
        }

        @Test
        @DisplayName("getStateAndPauseFromPrimary reports the state and the pause bookmark: absent, cleared and set")
        void stateAndPause() throws Exception {
            String plainId = store.storeConversationMemorySnapshot(createSnapshot(null, "agent1", 1, "user1", ConversationState.READY));
            assertEquals(new IConversationMemoryStore.StateAndPause(ConversationState.READY, false), store.getStateAndPauseFromPrimary(plainId));

            var resuming = createSnapshot(null, "agent1", 1, "user1", ConversationState.IN_PROGRESS);
            resuming.setHitlPausedAt(Instant.parse("2026-11-25T10:00:00Z"));
            String resumingId = store.storeConversationMemorySnapshot(resuming);
            assertEquals(new IConversationMemoryStore.StateAndPause(ConversationState.IN_PROGRESS, true),
                    store.getStateAndPauseFromPrimary(resumingId), "the bookmark is what endIfStateAndNotPaused refuses on");

            store.clearHitlBookmark(resumingId);
            assertEquals(new IConversationMemoryStore.StateAndPause(ConversationState.IN_PROGRESS, false),
                    store.getStateAndPauseFromPrimary(resumingId), "a cleared bookmark no longer counts");
            assertTrue(store.endIfStateAndNotPaused(resumingId, ConversationState.IN_PROGRESS), "and the write agrees with the read");
        }

        @Test
        @DisplayName("endIfStateAndNotPaused ends only from the expected state and only without a pause bookmark")
        void endIfStateAndNotPaused() throws Exception {
            var plain = createSnapshot(null, "agent1", 1, "user1", ConversationState.READY);
            String plainId = store.storeConversationMemorySnapshot(plain);
            assertFalse(store.endIfStateAndNotPaused(plainId, ConversationState.IN_PROGRESS), "a wrong expected state must miss");
            assertTrue(store.endIfStateAndNotPaused(plainId, ConversationState.READY));
            assertEquals(ConversationState.ENDED, store.getConversationState(plainId));

            // A resume in flight: IN_PROGRESS, the approval's bookmark still on the
            // document.
            var resuming = createSnapshot(null, "agent1", 1, "user1", ConversationState.IN_PROGRESS);
            resuming.setHitlPausedAt(Instant.parse("2026-11-25T10:00:00Z"));
            String resumingId = store.storeConversationMemorySnapshot(resuming);
            assertFalse(store.endIfStateAndNotPaused(resumingId, ConversationState.IN_PROGRESS),
                    "a conversation whose approval is still pending must not be ended");
            assertEquals(ConversationState.IN_PROGRESS, store.getConversationState(resumingId));
        }

        @Test
        @DisplayName("a no-op CAS (expected == target) succeeds even though nothing is modified")
        void compareAndSetStateNoOp() throws IResourceStore.ResourceStoreException {
            var snapshot = createSnapshot(null, "agent1", 1, "user1", ConversationState.AWAITING_HUMAN);
            String id = store.storeConversationMemorySnapshot(snapshot);

            // The filter matches (state is AWAITING_HUMAN) but the $set writes the same
            // value, so modifiedCount == 0. matchedCount-based CAS must still report
            // success — a false negative here would spuriously fail a caller's guard.
            assertTrue(store.compareAndSetState(id, ConversationState.AWAITING_HUMAN, ConversationState.AWAITING_HUMAN),
                    "a no-op CAS from the matching state must succeed (matchedCount, not modifiedCount)");
            assertEquals(ConversationState.AWAITING_HUMAN, store.getConversationState(id));
        }

        @Test
        @DisplayName("after a CAS the reloaded snapshot reports the new state (parity with the Postgres column-wins guarantee)")
        void loadReportsCasState() throws IResourceStore.ResourceStoreException {
            var snapshot = createSnapshot(null, "agent1", 1, "user1", ConversationState.AWAITING_HUMAN);
            String id = store.storeConversationMemorySnapshot(snapshot);

            assertTrue(store.compareAndSetState(id,
                    ConversationState.AWAITING_HUMAN, ConversationState.EXECUTION_INTERRUPTED));

            var loaded = store.loadConversationMemorySnapshot(id);
            assertNotNull(loaded);
            assertEquals(ConversationState.EXECUTION_INTERRUPTED, loaded.getConversationState(),
                    "load must not resurrect the terminally resolved pause");
        }

        @Test
        @DisplayName("storeConversationMemorySnapshotIfState persists only while the state matches (terminal writer wins)")
        void storeConversationMemorySnapshotIfState() throws IResourceStore.ResourceStoreException {
            var snapshot = createSnapshot(null, "agent1", 1, "user1", ConversationState.IN_PROGRESS);
            String id = store.storeConversationMemorySnapshot(snapshot);

            // CAS-store from the matching state succeeds and flips the state to READY.
            var resumed = store.loadConversationMemorySnapshot(id);
            resumed.setConversationState(ConversationState.READY);
            assertTrue(store.storeConversationMemorySnapshotIfState(resumed, ConversationState.IN_PROGRESS),
                    "store must succeed while the persisted state still matches");
            assertEquals(ConversationState.READY, store.getConversationState(id));

            // A concurrent terminal writer flips it to ENDED; a CAS-store expecting
            // IN_PROGRESS must NOT overwrite the terminal state (the resume clobber the
            // fix guards against).
            store.setConversationState(id, ConversationState.ENDED);
            var stale = store.loadConversationMemorySnapshot(id);
            stale.setConversationState(ConversationState.READY);
            assertFalse(store.storeConversationMemorySnapshotIfState(stale, ConversationState.IN_PROGRESS),
                    "store must be rejected once a terminal writer moved the state off the expected value");
            assertEquals(ConversationState.ENDED, store.getConversationState(id),
                    "the terminal ENDED state must survive — no resurrection");
        }

        @Test
        @DisplayName("findPendingApprovalSummaries projects the bookmark incl. approvalTimeout and honors the limit")
        void findPendingApprovalSummaries() throws IResourceStore.ResourceStoreException {
            var paused = createSnapshot(null, "agent1", 1, "user1", ConversationState.AWAITING_HUMAN);
            paused.setHitlPausedAt(Instant.now());
            paused.setHitlPauseReason("needs review");
            paused.setHitlTimeoutPolicy(HitlTimeoutPolicy.AUTO_REJECT);
            paused.setHitlApprovalTimeout("PT30M");
            String id = store.storeConversationMemorySnapshot(paused);
            store.storeConversationMemorySnapshot(
                    createSnapshot(null, "agent1", 1, "user2", ConversationState.AWAITING_HUMAN));
            // a READY conversation must never appear
            store.storeConversationMemorySnapshot(
                    createSnapshot(null, "agent1", 1, "user1", ConversationState.READY));

            var summaries = store.findPendingApprovalSummaries(10);
            assertEquals(2, summaries.size());
            var summary = summaries.stream().filter(s -> id.equals(s.getConversationId()))
                    .findFirst().orElseThrow();
            assertEquals("needs review", summary.getPauseReason());
            assertEquals("AUTO_REJECT", summary.getTimeoutPolicy());
            assertEquals("PT30M", summary.getApprovalTimeout());

            assertEquals(1, store.findPendingApprovalSummaries(1).size(), "limit must bound the result");
        }

        /**
         * The limit used to apply to an arbitrary order, so past it the OLDEST pause
         * could be the one dropped: the retention sweep never reached it and
         * eddi_hitl_pending_oldest_age_seconds under-reported, keeping
         * EddiApprovalWaitingLong quiet. Inserted newest first and undated in the
         * middle, so insertion order cannot pass for the right answer.
         */
        @Test
        @DisplayName("findPendingApprovalSummaries returns the oldest pauses first, undated ones last, before the limit")
        void findPendingApprovalSummariesOldestFirst() throws Exception {
            Instant now = Instant.now();
            var newest = createSnapshot(null, "agent1", 1, "user1", ConversationState.AWAITING_HUMAN);
            newest.setHitlPausedAt(now.minusSeconds(10));
            String newestId = store.storeConversationMemorySnapshot(newest);
            String undatedId = store.storeConversationMemorySnapshot(
                    createSnapshot(null, "agent1", 1, "user1", ConversationState.AWAITING_HUMAN));
            var oldest = createSnapshot(null, "agent1", 1, "user1", ConversationState.AWAITING_HUMAN);
            oldest.setHitlPausedAt(now.minusSeconds(7200));
            String oldestId = store.storeConversationMemorySnapshot(oldest);

            assertEquals(List.of(oldestId), store.findPendingApprovalSummaries(1).stream()
                    .map(s -> s.getConversationId()).toList(), "the limit must keep the OLDEST pause");
            assertEquals(List.of(oldestId, newestId, undatedId), store.findPendingApprovalSummaries(10).stream()
                    .map(s -> s.getConversationId()).toList());
            assertEquals(List.of(oldestId, newestId), store.findPendingApprovalSummaries("user1", 2).stream()
                    .map(s -> s.getConversationId()).toList(), "the owner-filtered listing is ordered the same way");
        }

        @Test
        @DisplayName("findPendingApprovalSummaries carries pauseType + toolNames (names only) for a TOOL_CALL pause")
        void findPendingApprovalSummariesCarriesPauseTypeAndToolNames() throws IResourceStore.ResourceStoreException {
            var toolPaused = createSnapshot(null, "agent1", 1, "user1", ConversationState.AWAITING_HUMAN);
            toolPaused.setHitlPauseType("TOOL_CALL");
            var batch = new PendingToolCallBatch();
            batch.setPauseEpoch("epoch-1");
            var call1 = new PendingToolCall();
            call1.setCallId("call-1");
            call1.setToolName("sendEmail");
            call1.setSource("mcp");
            call1.setArgumentsRaw("raw-secret-should-not-be-projected");
            call1.setArgumentsRedacted("redacted");
            var call2 = new PendingToolCall();
            call2.setCallId("call-2");
            call2.setToolName("chargeCard");
            call2.setSource("http");
            batch.setCalls(List.of(call1, call2));
            toolPaused.setHitlPendingToolCalls(batch);
            String toolPausedId = store.storeConversationMemorySnapshot(toolPaused);

            var rulePaused = createSnapshot(null, "agent1", 1, "user1", ConversationState.AWAITING_HUMAN);
            rulePaused.setHitlPauseType("RULE");
            store.storeConversationMemorySnapshot(rulePaused);

            var summaries = store.findPendingApprovalSummaries(10);
            var toolSummary = summaries.stream().filter(s -> toolPausedId.equals(s.getConversationId()))
                    .findFirst().orElseThrow();
            assertEquals("TOOL_CALL", toolSummary.getPauseType());
            assertEquals(List.of("sendEmail", "chargeCard"), toolSummary.getToolNames());

            var ruleSummary = summaries.stream().filter(s -> !toolPausedId.equals(s.getConversationId()))
                    .findFirst().orElseThrow();
            assertEquals("RULE", ruleSummary.getPauseType());
            assertTrue(ruleSummary.getToolNames() == null || ruleSummary.getToolNames().isEmpty(),
                    "a RULE pause carries no tool names");
        }

        @Test
        @DisplayName("a pause stored without a pause type (rule pauses before the fix) is reported as RULE")
        void findPendingApprovalSummariesDefaultsMissingPauseTypeToRule() throws IResourceStore.ResourceStoreException {
            var legacyRulePause = createSnapshot(null, "agent1", 1, "user1", ConversationState.AWAITING_HUMAN);
            String id = store.storeConversationMemorySnapshot(legacyRulePause);

            var summary = store.findPendingApprovalSummaries(10).stream()
                    .filter(s -> id.equals(s.getConversationId())).findFirst().orElseThrow();

            assertEquals("RULE", summary.getPauseType());
        }

        @Test
        @DisplayName("Task 14/6: a fully-populated PendingToolCallBatch survives a real BSON round-trip "
                + "(JacksonCodec) — every field, including nested traceSoFar maps")
        void pendingToolCallBatchFullRoundTrip() throws IResourceStore.ResourceStoreException {
            // Unlike PendingToolCallBatchSnapshotTest (plain Jackson ObjectMapper, no
            // Mongo involved), this exercises the ACTUAL codec path production uses:
            // JacksonProvider/JacksonCodec over a real BSON document in a real MongoDB
            // instance. Object-typed fields like traceSoFar's nested Map<String,Object>
            // are exactly the kind of thing that can silently lose fidelity (e.g.
            // Integer <-> Double, or key ordering) when the wire format changes from
            // plain JSON to BSON.
            var snapshot = createSnapshot(null, "agent1", 1, "user1", ConversationState.AWAITING_HUMAN);
            snapshot.setHitlPauseType("TOOL_CALL");
            snapshot.setHitlPausedAt(Instant.now());
            snapshot.setHitlPauseReason("gated tool calls awaiting review");
            snapshot.setHitlTimeoutPolicy(HitlTimeoutPolicy.AUTO_REJECT);
            snapshot.setHitlApprovalTimeout("PT30M");

            var batch = new PendingToolCallBatch();
            batch.setPauseEpoch("epoch-full-1");
            batch.setLlmTaskId("llm-task-1");
            batch.setLlmTaskIndex(2);
            batch.setWorkflowId("workflow-1");
            batch.setChatTranscriptJson("{\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");
            batch.setTranscriptOmitted(false);
            batch.setIterationIndex(3);
            batch.setActivatedToolNames(List.of("sendEmail", "chargeCard"));
            batch.setFingerprint("sha256:abc123");
            batch.setAutoApproveCount(2);
            batch.setPauseCountThisTurn(1);
            batch.setExecutedUngatedCallNames(List.of("readOnlyLookup"));

            var call1 = new PendingToolCall();
            call1.setCallId("call-1");
            call1.setToolName("sendEmail");
            call1.setSource("mcp");
            call1.setArgumentsRaw("{\"to\":\"user@example.com\",\"body\":\"hi\"}");
            call1.setArgsTruncated(false);
            call1.setArgumentsRedacted("{\"to\":\"[REDACTED]\",\"body\":\"hi\"}");
            call1.setGateReason("mcp:*");

            var call2 = new PendingToolCall();
            call2.setCallId("call-2");
            call2.setToolName("chargeCard");
            call2.setSource("http");
            call2.setArgumentsRaw("{\"amount\":100}");
            call2.setArgsTruncated(true);
            call2.setArgumentsRedacted("{\"amount\":100}");
            call2.setGateReason("http:chargeCard");
            batch.setCalls(List.of(call1, call2));

            // traceSoFar: a nested Map<String,Object> — the field most likely to lose
            // fidelity across a BSON round-trip (numeric widening, boolean/string
            // coercion, nested structures).
            var nested = new LinkedHashMap<String, Object>();
            nested.put("stringField", "value");
            nested.put("intField", 42);
            nested.put("boolField", true);
            nested.put("nestedList", List.of("a", "b", "c"));
            var traceEntry1 = new LinkedHashMap<String, Object>();
            traceEntry1.put("type", "tool_call");
            traceEntry1.put("tool", "readOnlyLookup");
            traceEntry1.put("detail", nested);
            var traceEntry2 = new LinkedHashMap<String, Object>();
            traceEntry2.put("type", "hitl_gate_tripped");
            traceEntry2.put("gatedCount", 2);
            batch.setTraceSoFar(List.of(traceEntry1, traceEntry2));

            snapshot.setHitlPendingToolCalls(batch);

            String id = store.storeConversationMemorySnapshot(snapshot);
            var loaded = store.loadConversationMemorySnapshot(id);

            assertNotNull(loaded);
            assertEquals("TOOL_CALL", loaded.getHitlPauseType());
            var loadedBatch = loaded.getHitlPendingToolCalls();
            assertNotNull(loadedBatch, "the pending batch itself must survive the round-trip");

            assertEquals("epoch-full-1", loadedBatch.getPauseEpoch());
            assertEquals("llm-task-1", loadedBatch.getLlmTaskId());
            assertEquals(2, loadedBatch.getLlmTaskIndex());
            assertEquals("workflow-1", loadedBatch.getWorkflowId());
            assertEquals("{\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}", loadedBatch.getChatTranscriptJson());
            assertFalse(loadedBatch.isTranscriptOmitted());
            assertEquals(3, loadedBatch.getIterationIndex());
            assertEquals(List.of("sendEmail", "chargeCard"), loadedBatch.getActivatedToolNames());
            assertEquals("sha256:abc123", loadedBatch.getFingerprint());
            assertEquals(2, loadedBatch.getAutoApproveCount());
            assertEquals(1, loadedBatch.getPauseCountThisTurn());
            assertEquals(List.of("readOnlyLookup"), loadedBatch.getExecutedUngatedCallNames());

            assertNotNull(loadedBatch.getCalls());
            assertEquals(2, loadedBatch.getCalls().size());
            var loadedCall1 = loadedBatch.getCalls().get(0);
            assertEquals("call-1", loadedCall1.getCallId());
            assertEquals("sendEmail", loadedCall1.getToolName());
            assertEquals("mcp", loadedCall1.getSource());
            assertEquals("{\"to\":\"user@example.com\",\"body\":\"hi\"}", loadedCall1.getArgumentsRaw());
            assertFalse(loadedCall1.isArgsTruncated());
            assertEquals("{\"to\":\"[REDACTED]\",\"body\":\"hi\"}", loadedCall1.getArgumentsRedacted());
            assertEquals("mcp:*", loadedCall1.getGateReason());

            var loadedCall2 = loadedBatch.getCalls().get(1);
            assertEquals("call-2", loadedCall2.getCallId());
            assertEquals("chargeCard", loadedCall2.getToolName());
            assertTrue(loadedCall2.isArgsTruncated());

            assertNotNull(loadedBatch.getTraceSoFar());
            assertEquals(2, loadedBatch.getTraceSoFar().size());
            var loadedTrace1 = loadedBatch.getTraceSoFar().get(0);
            assertEquals("tool_call", loadedTrace1.get("type"));
            assertEquals("readOnlyLookup", loadedTrace1.get("tool"));
            @SuppressWarnings("unchecked")
            var loadedNested = (Map<String, Object>) loadedTrace1.get("detail");
            assertNotNull(loadedNested, "the nested Map<String,Object> inside traceSoFar must survive");
            assertEquals("value", loadedNested.get("stringField"));
            assertEquals(42, ((Number) loadedNested.get("intField")).intValue());
            assertEquals(true, loadedNested.get("boolField"));
            assertEquals(List.of("a", "b", "c"), loadedNested.get("nestedList"));

            var loadedTrace2 = loadedBatch.getTraceSoFar().get(1);
            assertEquals("hitl_gate_tripped", loadedTrace2.get("type"));
            assertEquals(2, ((Number) loadedTrace2.get("gatedCount")).intValue());
        }

        @Test
        @DisplayName("owner-filtered summaries push the filter into the query (limit applies after the restriction)")
        void findPendingApprovalSummariesByOwner() throws IResourceStore.ResourceStoreException {
            store.storeConversationMemorySnapshot(
                    createSnapshot(null, "agent1", 1, "user1", ConversationState.AWAITING_HUMAN));
            store.storeConversationMemorySnapshot(
                    createSnapshot(null, "agent1", 1, "user1", ConversationState.AWAITING_HUMAN));
            store.storeConversationMemorySnapshot(
                    createSnapshot(null, "agent1", 1, "user2", ConversationState.AWAITING_HUMAN));

            var user1 = store.findPendingApprovalSummaries("user1", 10);
            assertEquals(2, user1.size());
            assertTrue(user1.stream().allMatch(s -> "user1".equals(s.getUserId())));

            assertEquals(1, store.findPendingApprovalSummaries("user2", 10).size());
            assertTrue(store.findPendingApprovalSummaries("nobody", 10).isEmpty());
            assertEquals(1, store.findPendingApprovalSummaries("user1", 1).size(),
                    "owner limit must bound the owner-filtered result");
        }

        @Test
        @DisplayName("clearHitlBookmark removes the bookmark fields but keeps the conversation")
        void clearHitlBookmark() throws IResourceStore.ResourceStoreException {
            var snapshot = createSnapshot(null, "agent1", 1, "user1", ConversationState.AWAITING_HUMAN);
            snapshot.setHitlPausedAt(Instant.now());
            snapshot.setHitlPauseReason("needs review");
            snapshot.setHitlTimeoutPolicy(HitlTimeoutPolicy.AUTO_REJECT);
            snapshot.setHitlApprovalTimeout("PT30M");
            snapshot.setHitlApprovalContext(RenderedApprovalContext.of(List.of(new Item("Draft", "text", false, "agent", null, null)), false));
            String id = store.storeConversationMemorySnapshot(snapshot);
            assertNotNull(store.loadConversationMemorySnapshot(id).getHitlApprovalContext(), "the context is persisted with the pause");

            store.clearHitlBookmark(id);

            var loaded = store.loadConversationMemorySnapshot(id);
            assertNull(loaded.getHitlApprovalContext(), "the context goes with the bookmark");
            assertNotNull(loaded, "the conversation itself must survive");
            assertNull(loaded.getHitlPausedAt());
            assertNull(loaded.getHitlPauseReason());
            assertNull(loaded.getHitlTimeoutPolicy());
            assertNull(loaded.getHitlApprovalTimeout());
        }
    }

    @Nested
    @DisplayName("loadListingSummaries")
    class ListingSummaries {

        @Test
        @DisplayName("one read returns, per stored conversation, exactly what a full load would show in a listing")
        void summariesMatchTheFullLoad() throws Exception {
            var withSteps = createSnapshot(null, "summaryAgent", 3, "summary-user", ConversationState.READY);
            withSteps.getConversationSteps().add(new ConversationMemorySnapshot.ConversationStepSnapshot());
            withSteps.getConversationSteps().add(new ConversationMemorySnapshot.ConversationStepSnapshot());
            String stepsId = store.storeConversationMemorySnapshot(withSteps);
            String endedId = store.storeConversationMemorySnapshot(
                    createSnapshot(null, "summaryAgent", 4, "other-user", ConversationState.IN_PROGRESS));
            // The narrow state write ending a conversation must show in the summary too.
            store.setConversationState(endedId, ConversationState.ENDED);

            Map<String, ConversationListingSummary> summaries = store.loadListingSummaries(
                    List.of(stepsId, endedId, "0123456789abcdef01234567", "not-an-id"));

            assertEquals(2, summaries.size(), "unknown and malformed ids have no entry: " + summaries.keySet());
            for (String id : List.of(stepsId, endedId)) {
                assertEquals(ConversationListingSummary.of(store.loadConversationMemorySnapshot(id), id), summaries.get(id));
            }
            var steps = summaries.get(stepsId);
            assertEquals(2, steps.conversationStepCount());
            assertEquals("summary-user", steps.userId());
            assertEquals("summaryAgent", steps.agentId());
            assertEquals(3, steps.agentVersion());
            assertEquals(Deployment.Environment.production, steps.environment());
            assertEquals(ConversationState.READY, steps.conversationState());
            assertEquals(ConversationState.ENDED, summaries.get(endedId).conversationState());
            assertEquals(0, summaries.get(endedId).conversationStepCount());
        }

        @Test
        @DisplayName("no ids, no query")
        void emptyRequest() {
            assertTrue(store.loadListingSummaries(List.of()).isEmpty());
        }
    }

    @Nested
    @DisplayName("loadStepAgentVersions")
    class StepVersions {

        private ConversationMemorySnapshot.ConversationStepSnapshot step(Map<String, Object> data) {
            var workflow = new ConversationMemorySnapshot.WorkflowRunSnapshot();
            data.forEach((key, value) -> workflow.getLifecycleTasks()
                    .add(new ConversationMemorySnapshot.ResultSnapshot(key, value, null, new Date(), "wf", true)));
            var step = new ConversationMemorySnapshot.ConversationStepSnapshot();
            step.getWorkflows().add(new ConversationMemorySnapshot.WorkflowRunSnapshot());
            step.getWorkflows().add(workflow);
            return step;
        }

        @Test
        @DisplayName("per step, in order, the versions it ran on — exactly what a full load would show")
        void versionsMatchTheFullLoad() throws Exception {
            var moved = createSnapshot(null, "versionAgent", 2, "version-user", ConversationState.READY);
            moved.getConversationSteps().add(step(Map.of("input:initial", "hi", "agent:version", 1)));
            moved.getConversationSteps().add(step(Map.of("input:initial", "no version", "agent:switch", Map.of("from", 1, "to", 2))));
            moved.getConversationSteps().add(step(Map.of("agent:version", 2, "agent:switch", Map.of("from", 1, "to", 2))));
            moved.getConversationSteps().add(step(Map.of("agent:version", 2, "agent:switch", Map.of("from", "garbage", "to", 2))));
            moved.getConversationSteps().add(step(Map.of("agent:version", 2, "agent:rerunOf", List.of(1))));
            moved.getConversationSteps().add(step(Map.of("agent:version", "garbage")));
            moved.getConversationSteps().add(step(Map.of("agent:version", 2)));
            String movedId = store.storeConversationMemorySnapshot(moved);
            String emptyId = store.storeConversationMemorySnapshot(
                    createSnapshot(null, "versionAgent", 2, "version-user", ConversationState.READY));

            var versions = store.loadStepAgentVersions(List.of(movedId, emptyId, "0123456789abcdef01234567", "not-an-id"));

            assertEquals(Set.of(movedId, emptyId), versions.keySet());
            assertEquals(List.of(Set.of(1), Set.of(1), Set.of(1, 2), Set.of(), Set.of(1, 2), Set.of(), Set.of(2)), versions.get(movedId));
            assertEquals(List.of(), versions.get(emptyId));
            assertEquals(StepAgentVersions.ofSteps(store.loadConversationMemorySnapshot(movedId).getConversationSteps()), versions.get(movedId));
        }
    }

    @Nested
    @DisplayName("existingConversationIds")
    class ExistingConversationIds {

        @Test
        @DisplayName("MongoDB (primary): stored ids are returned, unknown, deleted and malformed ones are not")
        void storedIdsOnly() throws Exception {
            String liveId = store.storeConversationMemorySnapshot(
                    createSnapshot(null, "existsAgent", 1, "exists-user", ConversationState.READY));
            String deletedId = store.storeConversationMemorySnapshot(
                    createSnapshot(null, "existsAgent", 1, "exists-user", ConversationState.ENDED));
            store.deleteConversationMemorySnapshot(deletedId);

            Set<String> existing = store.existingConversationIds(List.of(liveId, deletedId, "0123456789abcdef01234567", "not-an-id"));

            assertEquals(Set.of(liveId), existing);
            assertEquals(store.loadListingSummaries(List.of(liveId, deletedId)).keySet(), existing,
                    "the same answer as the listing read on a single node");
        }

        @Test
        @DisplayName("no ids, nothing exists")
        void emptyRequest() {
            assertTrue(store.existingConversationIds(List.of()).isEmpty());
        }
    }

    // ─── Cluster fencing ────────────────────────────────────────

    @Nested
    @DisplayName("Cluster fencing (_fence)")
    class Fencing {

        private ConversationMemorySnapshot loadForTurn(String id) {
            var loaded = store.loadConversationMemorySnapshot(id);
            loaded.setPersistedStepCount(loaded.getConversationSteps().size());
            return loaded;
        }

        private void addTurn(ConversationMemorySnapshot snapshot) {
            snapshot.getConversationSteps().add(new ConversationMemorySnapshot.ConversationStepSnapshot());
            snapshot.getConversationOutputs().add(new ConversationOutput());
        }

        private String newConversation() throws IResourceStore.ResourceStoreException {
            var snapshot = createSnapshot(null, "agent1", 1, "user1", ConversationState.READY);
            return store.storeConversationMemorySnapshot(snapshot);
        }

        @Test
        @DisplayName("an unfenced (single-node) write never writes _fence")
        void unfencedWriteHasNoFence() throws IResourceStore.ResourceStoreException {
            String id = newConversation();
            var turn = loadForTurn(id);
            addTurn(turn);
            store.storeConversationMemorySnapshot(turn);
            var full = store.loadConversationMemorySnapshot(id);
            store.storeConversationMemorySnapshot(full); // full replace, no token
            assertNull(store.loadConversationMemorySnapshot(id).getFence());
        }

        @Test
        @DisplayName("a zombie append with an older token is refused and NOT merge-retried")
        void staleAppendIsFenced() throws IResourceStore.ResourceStoreException {
            String id = newConversation();
            var zombie = loadForTurn(id);
            var winner = loadForTurn(id);
            addTurn(winner);
            winner.setFenceToken(9L);
            store.storeConversationMemorySnapshot(winner);
            assertEquals(9L, store.loadConversationMemorySnapshot(id).getFence());

            addTurn(zombie);
            zombie.setFenceToken(5L);
            var thrown = assertThrows(ConversationFencedException.class, () -> store.storeConversationMemorySnapshot(zombie));
            assertEquals(9L, thrown.getStoredFence());
            var stored = store.loadConversationMemorySnapshot(id);
            assertEquals(1, stored.getConversationSteps().size(), "the zombie's step was not appended");
            assertEquals(9L, stored.getFence());
        }

        @Test
        @DisplayName("a fence raised when the successor starts refuses a predecessor that has not written yet")
        void raisedFenceRefusesThePredecessor() throws IResourceStore.ResourceStoreException {
            String id = newConversation();
            var zombie = loadForTurn(id);
            var successor = loadForTurn(id);
            store.raiseFence(id, 9L); // the successor's lease started; nothing has been written yet
            assertEquals(9L, store.loadConversationMemorySnapshot(id).getFence());

            addTurn(zombie);
            zombie.setFenceToken(5L);
            assertThrows(ConversationFencedException.class, () -> store.storeConversationMemorySnapshot(zombie));
            assertEquals(0, store.loadConversationMemorySnapshot(id).getConversationSteps().size());

            // the raise moved no revision: the successor writes on the one it loaded
            addTurn(successor);
            successor.setFenceToken(9L);
            store.storeConversationMemorySnapshot(successor);
            assertEquals(1, store.loadConversationMemorySnapshot(id).getConversationSteps().size());

            store.raiseFence(id, 3L); // never lowers
            assertEquals(9L, store.loadConversationMemorySnapshot(id).getFence());
        }

        @Test
        @DisplayName("without fencing the same race merges both appends (today's behaviour)")
        void unfencedRaceStillMerges() throws IResourceStore.ResourceStoreException {
            String id = newConversation();
            var first = loadForTurn(id);
            var second = loadForTurn(id);
            addTurn(first);
            store.storeConversationMemorySnapshot(first);
            addTurn(second);
            store.storeConversationMemorySnapshot(second);
            assertEquals(2, store.loadConversationMemorySnapshot(id).getConversationSteps().size());
        }

        @Test
        @DisplayName("a size-guarded append that would be merged re-checks the merged document against its limit")
        void mergedAppendIsReCheckedAgainstTheSizeLimit() throws IResourceStore.ResourceStoreException {
            String id = newConversation();
            var first = loadForTurn(id);
            var second = loadForTurn(id);
            addTurn(first);
            store.storeConversationMemorySnapshot(first);
            addTurn(second);
            // Checked against the history it loaded; the merged document is larger.
            second.setMaxDocumentBytes(1L);

            var refused = assertThrows(ConversationTooLargeException.class, () -> store.storeConversationMemorySnapshot(second));
            assertEquals(1L, refused.getLimitBytes());
            assertEquals(1, store.loadConversationMemorySnapshot(id).getConversationSteps().size(), "not merged");

            var third = loadForTurn(id);
            var fourth = loadForTurn(id);
            addTurn(third);
            store.storeConversationMemorySnapshot(third);
            addTurn(fourth);
            fourth.setMaxDocumentBytes(10_000_000L);
            store.storeConversationMemorySnapshot(fourth);
            assertEquals(3, store.loadConversationMemorySnapshot(id).getConversationSteps().size(), "within the limit it still merges");
        }

        @Test
        @DisplayName("the state read reports the stored fence")
        void stateAndRevisionReportsTheFence() throws IResourceStore.ResourceStoreException {
            String id = newConversation();
            assertNull(store.getStateAndRevision(id).fence());
            store.raiseFence(id, 6L);
            assertEquals(6L, store.getStateAndRevision(id).fence());
        }

        @Test
        @DisplayName("a newer token raises the fence; an unfenced append keeps it")
        void fenceOnlyGrows() throws IResourceStore.ResourceStoreException {
            String id = newConversation();
            var a = loadForTurn(id);
            addTurn(a);
            a.setFenceToken(4L);
            store.storeConversationMemorySnapshot(a);
            var b = loadForTurn(id);
            addTurn(b);
            b.setFenceToken(11L);
            store.storeConversationMemorySnapshot(b);
            var c = loadForTurn(id);
            addTurn(c);
            store.storeConversationMemorySnapshot(c); // degraded-mode turn: no token
            var stored = store.loadConversationMemorySnapshot(id);
            assertEquals(11L, stored.getFence());
            assertEquals(3, stored.getConversationSteps().size());
        }

        @Test
        @DisplayName("a full-document write with an older token is refused as fenced")
        void staleFullWriteIsFenced() throws IResourceStore.ResourceStoreException {
            String id = newConversation();
            var winner = loadForTurn(id);
            addTurn(winner);
            winner.setFenceToken(9L);
            store.storeConversationMemorySnapshot(winner);
            var zombie = store.loadConversationMemorySnapshot(id); // current revision, unknown step count
            zombie.setFenceToken(3L);
            assertThrows(ConversationFencedException.class, () -> store.storeConversationMemorySnapshot(zombie));
            var fenced = store.loadConversationMemorySnapshot(id);
            fenced.setFenceToken(3L);
            // A6: refused as FENCED, not as a silent "state moved" miss, so the turn is
            // dead-lettered instead of discarded
            var thrown = assertThrows(ConversationFencedException.class,
                    () -> store.storeConversationMemorySnapshotIfState(fenced, ConversationState.READY),
                    "the conditional write is refused too, and says why");
            assertEquals(9L, thrown.getStoredFence());
            var current = store.loadConversationMemorySnapshot(id);
            current.setFenceToken(9L);
            store.storeConversationMemorySnapshot(current); // the holder itself may write again
        }

        @Test
        @DisplayName("A6: a conditional write that misses on its state, not its fence, is still a plain false")
        void conditionalStateMissIsNotFenced() throws IResourceStore.ResourceStoreException {
            String id = newConversation();
            var turn = store.loadConversationMemorySnapshot(id);
            turn.setFenceToken(9L);
            assertFalse(store.storeConversationMemorySnapshotIfState(turn, ConversationState.AWAITING_HUMAN));
        }

        @Test
        @DisplayName("A4: an unfenced full write after a raise never lowers _fence")
        void unfencedFullWriteAfterRaiseNeverLowersFence() throws IResourceStore.ResourceStoreException {
            String id = newConversation();
            var a = loadForTurn(id);
            addTurn(a);
            a.setFenceToken(4L);
            store.storeConversationMemorySnapshot(a);
            // an unfenced writer (degraded turn, schedule, undo) loads at fence 4 ...
            var unfenced = store.loadConversationMemorySnapshot(id);
            assertEquals(4L, unfenced.getFence());
            // ... a successor's lease starts and raises the fence (the revision does not
            // move) ...
            store.raiseFence(id, 9L);
            // ... and the unfenced full write still lands, without putting fence 4 back
            store.storeConversationMemorySnapshot(unfenced);
            var stored = store.loadConversationMemorySnapshot(id);
            assertEquals(9L, stored.getFence(), "the full write must not lower the fence the successor raised");
            // so the predecessor the raise shut out stays shut out
            var zombie = store.loadConversationMemorySnapshot(id);
            zombie.setFenceToken(4L);
            assertThrows(ConversationFencedException.class, () -> store.storeConversationMemorySnapshot(zombie));
        }

        @Test
        @DisplayName("A4: an unfenced conditional write after a raise lands and never lowers _fence")
        void unfencedConditionalWriteAfterRaiseNeverLowersFence() throws IResourceStore.ResourceStoreException {
            String id = newConversation();
            var unfenced = store.loadConversationMemorySnapshot(id); // no _fence at all yet
            assertNull(unfenced.getFence());
            store.raiseFence(id, 7L);
            assertTrue(store.storeConversationMemorySnapshotIfState(unfenced, ConversationState.READY));
            assertEquals(7L, store.loadConversationMemorySnapshot(id).getFence());
        }

        @Test
        @DisplayName("A5: a fenced state CAS lands under its own fence and is refused once a newer holder raised it")
        void fencedStateCas() throws IResourceStore.ResourceStoreException {
            String id = newConversation();
            store.setConversationState(id, ConversationState.IN_PROGRESS);
            store.raiseFence(id, 9L);
            assertTrue(store.compareAndSetStateFenced(id, ConversationState.IN_PROGRESS, ConversationState.AWAITING_HUMAN, 9L));
            assertEquals(ConversationState.AWAITING_HUMAN, store.getConversationState(id));

            store.setConversationState(id, ConversationState.IN_PROGRESS);
            store.raiseFence(id, 12L); // the conversation was taken over
            assertFalse(store.compareAndSetStateFenced(id, ConversationState.IN_PROGRESS, ConversationState.AWAITING_HUMAN, 9L));
            assertEquals(ConversationState.IN_PROGRESS, store.getConversationState(id));
        }

        @Test
        @DisplayName("A4: a fenced full write raises _fence to its token and never below the stored one")
        void fencedFullWriteRaisesTheFence() throws IResourceStore.ResourceStoreException {
            String id = newConversation();
            var holder = store.loadConversationMemorySnapshot(id);
            store.raiseFence(id, 12L);
            holder.setFenceToken(12L);
            store.storeConversationMemorySnapshot(holder);
            assertEquals(12L, store.loadConversationMemorySnapshot(id).getFence());
        }

        @Test
        @DisplayName("raiseFence answers below the fence when it moved it, and the stored fence when it did not")
        void raiseAnswersWhetherItMovedTheFence() throws IResourceStore.ResourceStoreException {
            String id = newConversation();
            assertTrue(store.raiseFence(id, 278352L) < 278352L, "the first raise moves it");
            assertEquals(278352L, store.raiseFence(id, 278352L), "the same fence again does not move it, and says so");
            // a lease from a revision range the bucket lost raised it higher
            assertTrue(store.raiseFence(id, 278765L) < 278765L);
            assertEquals(278765L, store.raiseFence(id, 278359L), "a lower fence does not move it, and says so");
            assertEquals(278765L, store.loadConversationMemorySnapshot(id).getFence());
        }

        @Test
        @DisplayName("failover: liftFence moves the fence by compare-and-set, fencing out the holder of the lost range")
        void liftFenceFencesOutTheLostRange() throws IResourceStore.ResourceStoreException {
            String id = newConversation();
            store.raiseFence(id, 278765L); // the lease of the lost range
            var ghost = loadForTurn(id);

            assertFalse(store.liftFence(id, 278700L, 278701L), "a lift from a value the document does not carry misses");
            assertTrue(store.liftFence(id, 278765L, 278766L));
            assertFalse(store.liftFence(id, 278765L, 278766L), "of two lifts from the same value only one wins");
            assertEquals(278766L, store.loadConversationMemorySnapshot(id).getFence());

            addTurn(ghost);
            ghost.setFenceToken(278765L);
            assertThrows(ConversationFencedException.class, () -> store.storeConversationMemorySnapshot(ghost));

            var current = loadForTurn(id);
            addTurn(current);
            current.setFenceToken(278766L);
            store.storeConversationMemorySnapshot(current);
            assertEquals(1, store.loadConversationMemorySnapshot(id).getConversationSteps().size());
        }
    }

    @Nested
    @DisplayName("idle conversation activity")
    class IdleActivity {

        private static final String SWEEP_AGENT = "idleAgent";

        /** A conversation whose step data carries exactly the given timestamps. */
        private ConversationMemorySnapshot withTimestamps(String agentId, ConversationState state, Instant... timestamps) {
            var snapshot = createSnapshot(null, agentId, 1, "idle-user", state);
            for (Instant timestamp : timestamps) {
                var result = new ConversationMemorySnapshot.ResultSnapshot();
                result.setKey("input");
                result.setTimestamp(Date.from(timestamp));
                var workflow = new ConversationMemorySnapshot.WorkflowRunSnapshot();
                workflow.setLifecycleTasks(List.of(result));
                var step = new ConversationMemorySnapshot.ConversationStepSnapshot();
                step.setWorkflows(List.of(workflow));
                snapshot.getConversationSteps().add(step);
            }
            return snapshot;
        }

        private String storeSnapshot(ConversationMemorySnapshot snapshot) throws Exception {
            return store.storeConversationMemorySnapshot(snapshot);
        }

        @Test
        @DisplayName("the projection reports the newest step timestamp, the state, the agent and its version — without a full load")
        void projectionReportsTheNewestTimestamp() throws Exception {
            Instant newest = Instant.now().minus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MILLIS);
            String id = storeSnapshot(withTimestamps(SWEEP_AGENT, ConversationState.READY, newest.minus(10, ChronoUnit.DAYS), newest,
                    newest.minus(5, ChronoUnit.DAYS)));

            ConversationActivitySummary activity = store.loadConversationActivity(id);

            assertEquals(new ConversationActivitySummary(id, ConversationState.READY, SWEEP_AGENT, 1, newest), activity);
            assertNull(store.loadConversationActivity("0123456789abcdef01234567"), "an unknown id has no summary");
            assertNull(store.loadConversationActivity("not-an-id"), "a malformed id has no summary");
        }

        /**
         * The persistence mapper writes dates as ISO strings, but a document written by
         * EDDI 5 (or another mapper configuration) can hold a BSON date or epoch
         * milliseconds. All three must age a conversation, or one shape would make it
         * look untimestamped (never ended) or — worse — old.
         */
        @Test
        @DisplayName("BSON dates, epoch milliseconds and ISO strings all count; the newest wins")
        void everyStoredTimestampShapeCounts() throws Exception {
            Instant bsonDate = Instant.now().minus(80, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MILLIS);
            Instant epochMillis = Instant.now().minus(60, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MILLIS);
            Instant isoString = Instant.now().minus(3, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MILLIS);
            var rawId = new ObjectId();
            database.getCollection("conversationmemories").insertOne(new Document("_id", rawId)
                    .append("agentId", SWEEP_AGENT).append("agentVersion", 1).append("conversationState", "READY")
                    .append("conversationSteps", List.of(rawStep(Date.from(bsonDate)), rawStep(epochMillis.toEpochMilli()),
                            rawStep(isoString.toString()))));

            assertEquals(isoString, store.loadConversationActivity(rawId.toHexString()).lastInteraction());
            // aged by that newest timestamp: not idle for 30 days, idle for 2
            assertEquals(0, store.endIdleConversations(Instant.now().minus(30, ChronoUnit.DAYS), SWEEP_AGENT, null, true));
            assertEquals(1, store.endIdleConversations(Instant.now().minus(2, ChronoUnit.DAYS), SWEEP_AGENT, null, true));
        }

        private Document rawStep(Object timestamp) {
            return new Document("workflows",
                    List.of(new Document("lifecycleTasks", List.of(new Document("key", "input").append("timestamp", timestamp)))));
        }

        @Test
        @DisplayName("a conversation without any timestamp has none to report")
        void noTimestamp() throws Exception {
            String id = storeSnapshot(withTimestamps(SWEEP_AGENT, ConversationState.READY));

            assertNull(store.loadConversationActivity(id).lastInteraction());
        }

        @Test
        @DisplayName("open conversations are paged in id order; ended ones and other agents' are not listed")
        void pagesOpenConversations() throws Exception {
            Instant old = Instant.now().minus(40, ChronoUnit.DAYS);
            var expected = new TreeSet<String>();
            for (int i = 0; i < 5; i++) {
                expected.add(storeSnapshot(withTimestamps(SWEEP_AGENT, ConversationState.READY, old)));
            }
            String ended = storeSnapshot(withTimestamps(SWEEP_AGENT, ConversationState.READY, old));
            store.setConversationState(ended, ConversationState.ENDED);
            storeSnapshot(withTimestamps("someOtherAgent", ConversationState.READY, old));

            List<String> seen = new ArrayList<>();
            String after = null;
            int batches = 0;
            while (true) {
                var batch = store.loadOpenConversationActivity(SWEEP_AGENT, 1, after, 2);
                if (batch.isEmpty()) {
                    break;
                }
                assertTrue(batch.size() <= 2, "a batch never exceeds the limit");
                batch.forEach(activity -> seen.add(activity.conversationId()));
                after = batch.getLast().conversationId();
                batches++;
            }

            assertEquals(3, batches);
            assertEquals(List.copyOf(expected), seen, "every open conversation exactly once, in id order");
            assertEquals(5, store.loadOpenConversationActivity(SWEEP_AGENT, null, null, 100).size(), "a null version means every version");
            assertEquals(0, store.loadOpenConversationActivity(SWEEP_AGENT, 2, null, 100).size());
        }

        @Test
        @DisplayName("endIdleConversations ends only READY conversations idle past the cutoff, records the reason, and leaves the revision alone")
        void endsOnlyIdleReadyConversations() throws Exception {
            Instant cutoff = Instant.now().minus(30, ChronoUnit.DAYS);
            String idle = storeSnapshot(withTimestamps(SWEEP_AGENT, ConversationState.READY, Instant.now().minus(90, ChronoUnit.DAYS)));
            // the NEWEST timestamp decides: an old first step does not make this idle
            String recentlyActive = storeSnapshot(withTimestamps(SWEEP_AGENT, ConversationState.READY,
                    Instant.now().minus(90, ChronoUnit.DAYS), Instant.now().minus(1, ChronoUnit.DAYS)));
            String paused = storeSnapshot(withTimestamps(SWEEP_AGENT, ConversationState.AWAITING_HUMAN, Instant.now().minus(90, ChronoUnit.DAYS)));
            String running = storeSnapshot(withTimestamps(SWEEP_AGENT, ConversationState.IN_PROGRESS, Instant.now().minus(90, ChronoUnit.DAYS)));
            // cannot be proven idle
            String untimestamped = storeSnapshot(withTimestamps(SWEEP_AGENT, ConversationState.READY));
            Long revisionBefore = store.getRevision(idle);

            long ended = store.endIdleConversations(cutoff, null, "idle", false);

            assertEquals(1, ended);
            assertEquals(ConversationState.ENDED, store.getConversationState(idle));
            assertEquals("idle", store.loadConversationMemorySnapshot(idle).getEndReason());
            assertEquals(revisionBefore, store.getRevision(idle), "a narrow write: the revision does not move");
            assertEquals(ConversationState.READY, store.getConversationState(recentlyActive));
            assertEquals(ConversationState.AWAITING_HUMAN, store.getConversationState(paused));
            assertEquals(ConversationState.IN_PROGRESS, store.getConversationState(running));
            assertEquals(ConversationState.READY, store.getConversationState(untimestamped));
            assertEquals(0, store.endIdleConversations(cutoff, null, "idle", false), "nothing left to end");
        }

        @Test
        @DisplayName("dryRun counts without ending anything")
        void dryRunChangesNothing() throws Exception {
            Instant old = Instant.now().minus(90, ChronoUnit.DAYS);
            String first = storeSnapshot(withTimestamps(SWEEP_AGENT, ConversationState.READY, old));
            String second = storeSnapshot(withTimestamps(SWEEP_AGENT, ConversationState.READY, old));

            assertEquals(2, store.endIdleConversations(Instant.now().minus(30, ChronoUnit.DAYS), null, "idle", true));

            assertEquals(ConversationState.READY, store.getConversationState(first));
            assertEquals(ConversationState.READY, store.getConversationState(second));
            assertNull(store.loadConversationMemorySnapshot(first).getEndReason());
        }

        @Test
        @DisplayName("an agentId restricts the bulk end to that agent")
        void agentFilter() throws Exception {
            Instant old = Instant.now().minus(90, ChronoUnit.DAYS);
            String mine = storeSnapshot(withTimestamps(SWEEP_AGENT, ConversationState.READY, old));
            String other = storeSnapshot(withTimestamps("someOtherAgent", ConversationState.READY, old));
            Instant cutoff = Instant.now().minus(30, ChronoUnit.DAYS);

            assertEquals(1, store.endIdleConversations(cutoff, SWEEP_AGENT, null, true));
            assertEquals(1, store.endIdleConversations(cutoff, SWEEP_AGENT, null, false));

            assertEquals(ConversationState.ENDED, store.getConversationState(mine));
            assertNull(store.loadConversationMemorySnapshot(mine).getEndReason(), "a null reason records none");
            assertEquals(ConversationState.READY, store.getConversationState(other));
        }

        @Test
        @DisplayName("more idle conversations than one batch are all ended")
        void endsMoreThanOneBatch() throws Exception {
            Instant old = Instant.now().minus(90, ChronoUnit.DAYS);
            for (int i = 0; i < 12; i++) {
                storeSnapshot(withTimestamps(SWEEP_AGENT, ConversationState.READY, old));
            }

            assertEquals(12, store.endIdleConversations(Instant.now().minus(30, ChronoUnit.DAYS), SWEEP_AGENT, "idle", false));
            assertEquals(0, store.loadOpenConversationActivity(SWEEP_AGENT, null, null, 100).size());
        }
    }

    // ─── Compatibility generation upgrade ───────────────────────

    @Nested
    @DisplayName("compatibility generation upgrade")
    class GenerationUpgrade {

        private static final String UPGRADE_AGENT = "upgradeAgent";
        private static final String MISSING_ID = "000000000000000000000000";

        private String put(String agentId, int version, ConversationState state, Integer generation) throws Exception {
            var snapshot = createSnapshot(null, agentId, version, "u", state);
            snapshot.setCompatibilityGeneration(generation);
            return store.storeConversationMemorySnapshot(snapshot);
        }

        private ConversationMemorySnapshot loadForTurn(String id) {
            var loaded = store.loadConversationMemorySnapshot(id);
            loaded.setPersistedStepCount(loaded.getConversationSteps().size());
            return loaded;
        }

        private void addTurn(ConversationMemorySnapshot snapshot) {
            snapshot.getConversationSteps().add(new ConversationMemorySnapshot.ConversationStepSnapshot());
            snapshot.getConversationOutputs().add(new ConversationOutput());
        }

        private List<String> ids(List<ConversationGenerationCandidate> candidates) {
            return candidates.stream().map(ConversationGenerationCandidate::conversationId).toList();
        }

        private void removeRevisionMarkers(String id) {
            database.getCollection("conversationmemories").updateOne(new Document("_id", new ObjectId(id)),
                    new Document("$unset", new Document("_rev", "").append("_histRev", "")));
        }

        @Test
        @DisplayName("candidates are this agent's live conversations with no generation or a lower one — ended, current and higher ones are not")
        void candidatesAreLowerOrAbsent() throws Exception {
            String none = put(UPGRADE_AGENT, 1, ConversationState.READY, null);
            String low = put(UPGRADE_AGENT, 2, ConversationState.AWAITING_HUMAN, 1);
            put(UPGRADE_AGENT, 2, ConversationState.ENDED, 1);
            put(UPGRADE_AGENT, 3, ConversationState.READY, 3);
            put(UPGRADE_AGENT, 3, ConversationState.READY, 4);
            put("otherAgent", 1, ConversationState.READY, null);

            var candidates = store.loadGenerationUpgradeCandidates(UPGRADE_AGENT, null, 3, null, 100);

            assertEquals(new TreeSet<>(List.of(none, low)), new TreeSet<>(ids(candidates)),
                    "an ended conversation is never written, so it must not be scanned");
            var paused = candidates.stream().filter(c -> c.conversationId().equals(low)).findFirst().orElseThrow();
            assertEquals(ConversationState.AWAITING_HUMAN, paused.conversationState());
            assertEquals(2, paused.agentVersion());
            assertEquals(1, paused.compatibilityGeneration());
            var ungenerated = candidates.stream().filter(c -> c.conversationId().equals(none)).findFirst().orElseThrow();
            assertNull(ungenerated.compatibilityGeneration());
        }

        @Test
        @DisplayName("ended candidates are counted per stored version, with the same filters")
        void endedCandidatesAreCountedPerVersion() throws Exception {
            put(UPGRADE_AGENT, 1, ConversationState.ENDED, null);
            put(UPGRADE_AGENT, 1, ConversationState.ENDED, 2);
            put(UPGRADE_AGENT, 2, ConversationState.ENDED, 1);
            put(UPGRADE_AGENT, 2, ConversationState.ENDED, 3); // already current
            put(UPGRADE_AGENT, 2, ConversationState.READY, 1); // not ended
            put("otherAgent", 1, ConversationState.ENDED, null);

            assertEquals(Map.of(1, 2L, 2, 1L), store.countEndedGenerationUpgradeCandidates(UPGRADE_AGENT, null, 3));
            assertEquals(Map.of(2, 1L), store.countEndedGenerationUpgradeCandidates(UPGRADE_AGENT, List.of(2), 3));
            assertEquals(Map.of(), store.countEndedGenerationUpgradeCandidates("nobody", null, 3));
        }

        @Test
        @DisplayName("a page of live candidates is not crowded out by ended conversations ahead of it")
        void endedDoNotCrowdTheScan() throws Exception {
            for (int i = 0; i < 5; i++) {
                put(UPGRADE_AGENT, 1, ConversationState.ENDED, null);
            }
            String live = put(UPGRADE_AGENT, 1, ConversationState.READY, null);

            assertEquals(List.of(live), ids(store.loadGenerationUpgradeCandidates(UPGRADE_AGENT, null, 3, null, 2)));
        }

        @Test
        @DisplayName("fromVersions narrows the candidates to those stored versions")
        void candidatesCanBeNarrowedToVersions() throws Exception {
            put(UPGRADE_AGENT, 1, ConversationState.READY, null);
            String two = put(UPGRADE_AGENT, 2, ConversationState.READY, 1);
            String three = put(UPGRADE_AGENT, 3, ConversationState.READY, 2);

            assertEquals(List.of(two), ids(store.loadGenerationUpgradeCandidates(UPGRADE_AGENT, List.of(2), 4, null, 100)));
            assertEquals(new TreeSet<>(List.of(two, three)),
                    new TreeSet<>(ids(store.loadGenerationUpgradeCandidates(UPGRADE_AGENT, List.of(2, 3), 4, null, 100))));
        }

        @Test
        @DisplayName("candidates are keyset-paged in ascending id order — every one once")
        void candidatesPageByKeyset() throws Exception {
            var expected = new ArrayList<String>();
            for (int i = 0; i < 7; i++) {
                expected.add(put(UPGRADE_AGENT, 1, ConversationState.READY, i % 2 == 0 ? null : 1));
            }
            expected.sort(String::compareTo);

            var seen = new ArrayList<String>();
            String after = null;
            while (true) {
                var page = ids(store.loadGenerationUpgradeCandidates(UPGRADE_AGENT, null, 3, after, 3));
                if (page.isEmpty()) {
                    break;
                }
                assertTrue(page.size() <= 3);
                seen.addAll(page);
                after = page.getLast();
            }

            assertEquals(expected, seen);
        }

        @Test
        @DisplayName("upgrading writes the generation and moves the revision and history revision — nothing else changes")
        void upgradeWritesOnlyTheGeneration() throws Exception {
            String id = put(UPGRADE_AGENT, 4, ConversationState.READY, null);
            var turn = loadForTurn(id);
            addTurn(turn);
            store.storeConversationMemorySnapshot(turn);
            var before = store.loadConversationMemorySnapshot(id);

            assertEquals(GenerationUpgradeOutcome.UPGRADED, store.upgradeCompatibilityGeneration(id, UPGRADE_AGENT, 3));

            var after = store.loadConversationMemorySnapshot(id);
            assertEquals(3, after.getCompatibilityGeneration());
            assertEquals(before.getRevision() + 1, after.getRevision());
            assertEquals(before.getRevision() + 1, after.getHistoryRevision());
            assertEquals(before.getRevision() + 1, store.getRevision(id));
            assertEquals(4, after.getAgentVersion(), "the version is the next turn's to move");
            assertEquals(ConversationState.READY, after.getConversationState());
            assertEquals("u", after.getUserId());
            assertEquals(before.getConversationSteps().size(), after.getConversationSteps().size());
            assertEquals(before.getConversationOutputs().size(), after.getConversationOutputs().size());
        }

        @Test
        @DisplayName("a generation is never lowered, and one already at the target is left alone")
        void neverLowers() throws Exception {
            String id = put(UPGRADE_AGENT, 4, ConversationState.READY, 5);
            long revision = store.getRevision(id);

            assertEquals(GenerationUpgradeOutcome.ALREADY_CURRENT, store.upgradeCompatibilityGeneration(id, UPGRADE_AGENT, 3));
            assertEquals(GenerationUpgradeOutcome.ALREADY_CURRENT, store.upgradeCompatibilityGeneration(id, UPGRADE_AGENT, 5));

            assertEquals(5, store.loadConversationMemorySnapshot(id).getCompatibilityGeneration());
            assertEquals(revision, store.getRevision(id), "nothing was written, so the revision did not move");
        }

        @Test
        @DisplayName("only states a turn can run from are written; ended, paused and in-progress conversations are left untouched and named")
        void onlyUpgradableStatesAreWritten() throws Exception {
            var refused = Map.of(ConversationState.ENDED, GenerationUpgradeOutcome.ENDED, ConversationState.AWAITING_HUMAN,
                    GenerationUpgradeOutcome.AWAITING_HUMAN, ConversationState.IN_PROGRESS, GenerationUpgradeOutcome.IN_PROGRESS);
            for (var entry : refused.entrySet()) {
                String id = put(UPGRADE_AGENT, 1, entry.getKey(), null);
                long revision = store.getRevision(id);

                assertEquals(entry.getValue(), store.upgradeCompatibilityGeneration(id, UPGRADE_AGENT, 3), entry.getKey().name());

                assertNull(store.loadConversationMemorySnapshot(id).getCompatibilityGeneration(), entry.getKey().name());
                assertEquals(revision, store.getRevision(id), entry.getKey().name());
            }
            for (var state : List.of(ConversationState.READY, ConversationState.ERROR, ConversationState.EXECUTION_INTERRUPTED)) {
                String id = put(UPGRADE_AGENT, 1, state, null);

                assertEquals(GenerationUpgradeOutcome.UPGRADED, store.upgradeCompatibilityGeneration(id, UPGRADE_AGENT, 3), state.name());

                var after = store.loadConversationMemorySnapshot(id);
                assertEquals(3, after.getCompatibilityGeneration(), state.name());
                assertEquals(state, after.getConversationState(), "the state is not touched");
            }
        }

        @Test
        @DisplayName("another agent's conversation, a missing one and a malformed id are reported and not written")
        void wrongAgentMissingAndMalformed() throws Exception {
            String id = put(UPGRADE_AGENT, 1, ConversationState.READY, null);

            assertEquals(GenerationUpgradeOutcome.WRONG_AGENT, store.upgradeCompatibilityGeneration(id, "otherAgent", 3));
            assertNull(store.loadConversationMemorySnapshot(id).getCompatibilityGeneration());
            assertEquals(GenerationUpgradeOutcome.NOT_FOUND, store.upgradeCompatibilityGeneration(MISSING_ID, UPGRADE_AGENT, 3));
            assertEquals(GenerationUpgradeOutcome.NOT_FOUND, store.upgradeCompatibilityGeneration("not-an-id", UPGRADE_AGENT, 3));
        }

        @Test
        @DisplayName("a conversation written before revisions existed is upgraded too")
        void documentWithoutRevisionMarkers() throws Exception {
            String id = put(UPGRADE_AGENT, 1, ConversationState.READY, null);
            removeRevisionMarkers(id);

            assertEquals(GenerationUpgradeOutcome.UPGRADED, store.upgradeCompatibilityGeneration(id, UPGRADE_AGENT, 3));

            var after = store.loadConversationMemorySnapshot(id);
            assertEquals(3, after.getCompatibilityGeneration());
            assertEquals(1, after.getRevision());
        }

        // ── the interleavings: a turn that loaded the conversation BEFORE the upgrade
        // ──

        @Test
        @DisplayName("a turn that loaded before the upgrade cannot append over it — refused, and the generation stays")
        void staleAppendDoesNotRevertTheGeneration() throws Exception {
            String id = put(UPGRADE_AGENT, 1, ConversationState.READY, null);
            var staleTurn = loadForTurn(id);
            addTurn(staleTurn);

            assertEquals(GenerationUpgradeOutcome.UPGRADED, store.upgradeCompatibilityGeneration(id, UPGRADE_AGENT, 3));

            assertThrows(ConcurrentConversationModificationException.class, () -> store.storeConversationMemorySnapshot(staleTurn));
            var stored = store.loadConversationMemorySnapshot(id);
            assertEquals(3, stored.getCompatibilityGeneration(), "the stale turn's old generation must not be written back");
            assertEquals(0, stored.getConversationSteps().size(), "and its step was not half-applied");
        }

        @Test
        @DisplayName("a full-document write from before the upgrade is refused on the revision — the generation stays")
        void staleFullWriteDoesNotRevertTheGeneration() throws Exception {
            String id = put(UPGRADE_AGENT, 1, ConversationState.READY, null);
            var staleDocument = store.loadConversationMemorySnapshot(id); // append baseline unknown: takes the full-replace path

            assertEquals(GenerationUpgradeOutcome.UPGRADED, store.upgradeCompatibilityGeneration(id, UPGRADE_AGENT, 3));

            assertThrows(ConcurrentConversationModificationException.class, () -> store.storeConversationMemorySnapshot(staleDocument));
            assertEquals(3, store.loadConversationMemorySnapshot(id).getCompatibilityGeneration());
        }

        @Test
        @DisplayName("a turn that loaded after the upgrade appends normally and carries the new generation forward")
        void freshTurnKeepsTheGeneration() throws Exception {
            String id = put(UPGRADE_AGENT, 1, ConversationState.READY, null);
            assertEquals(GenerationUpgradeOutcome.UPGRADED, store.upgradeCompatibilityGeneration(id, UPGRADE_AGENT, 3));

            var turn = loadForTurn(id);
            addTurn(turn);
            store.storeConversationMemorySnapshot(turn);

            var stored = store.loadConversationMemorySnapshot(id);
            assertEquals(3, stored.getCompatibilityGeneration());
            assertEquals(1, stored.getConversationSteps().size());
        }

        @Test
        @DisplayName("an upgrade after a committed turn keeps that turn's step")
        void upgradeAfterACommittedTurn() throws Exception {
            String id = put(UPGRADE_AGENT, 1, ConversationState.READY, null);
            var first = loadForTurn(id);
            addTurn(first);
            store.storeConversationMemorySnapshot(first);

            assertEquals(GenerationUpgradeOutcome.UPGRADED, store.upgradeCompatibilityGeneration(id, UPGRADE_AGENT, 3));

            var stored = store.loadConversationMemorySnapshot(id);
            assertEquals(3, stored.getCompatibilityGeneration());
            assertEquals(1, stored.getConversationSteps().size(), "the committed turn survives the upgrade");
        }
    }

    // ─── Helpers ────────────────────────────────────────────────

    /**
     * The turn-start read: state and revision in one round trip. It must agree with
     * the two reads it replaces, also after a write moved the revision on.
     */
    @Test
    @DisplayName("getStateAndRevision agrees with getConversationState and getRevision")
    void stateAndRevisionAgreeWithTheSeparateReads() throws Exception {
        var snapshot = createSnapshot(null, "agent1", 1, "user1", ConversationState.READY);
        String id = store.storeConversationMemorySnapshot(snapshot);

        var first = store.getStateAndRevision(id);
        assertEquals(new IConversationMemoryStore.StateAndRevision(store.getConversationState(id), store.getRevision(id)), first);
        assertEquals(ConversationState.READY, first.state());

        var reloaded = store.loadConversationMemorySnapshot(id);
        reloaded.setConversationState(ConversationState.ENDED);
        store.storeConversationMemorySnapshot(reloaded);

        var second = store.getStateAndRevision(id);
        assertEquals(new IConversationMemoryStore.StateAndRevision(ConversationState.ENDED, store.getRevision(id)), second);
        assertTrue(second.revision() > first.revision(), "a write moves the revision on, and the combined read sees it");
    }

    private static ConversationMemorySnapshot createSnapshot(String id, String agentId,
                                                             int agentVersion, String userId,
                                                             ConversationState state) {
        var snapshot = new ConversationMemorySnapshot();
        if (id != null) {
            snapshot.setId(id);
            snapshot.setConversationId(id);
        }
        snapshot.setAgentId(agentId);
        snapshot.setAgentVersion(agentVersion);
        snapshot.setUserId(userId);
        snapshot.setConversationState(state);
        snapshot.setEnvironment(Deployment.Environment.production);
        return snapshot;
    }

    /**
     * A step as a paused turn stores it: a secret context entry, replaced by the
     * placeholder and marked secret, next to an ordinary one.
     */
    private static ConversationMemorySnapshot.ConversationStepSnapshot stepWithSecretAndOrdinaryContext() {
        var secret = new Context(Context.ContextType.string, MemoryKeys.SECRET_CONTEXT_PLACEHOLDER);
        secret.setSecret(true);
        var token = new ConversationMemorySnapshot.ResultSnapshot();
        token.setKey("context:userToken");
        token.setResult(secret);
        var language = new ConversationMemorySnapshot.ResultSnapshot();
        language.setKey("context:language");
        language.setResult(new Context(Context.ContextType.string, "de"));
        var workflow = new ConversationMemorySnapshot.WorkflowRunSnapshot();
        workflow.setLifecycleTasks(new ArrayList<>(List.of(token, language)));
        var step = new ConversationMemorySnapshot.ConversationStepSnapshot();
        step.setWorkflows(new ArrayList<>(List.of(workflow)));
        return step;
    }

    // ─── Raw append encoding (the update is cut out of the encoded bytes) ───────

    /**
     * The append's update is cut out of the snapshot's encoded bytes instead of
     * being built from a decoded tree. Three conversations start from the same
     * stored document; the same next turn is written to them as the raw append (A),
     * as a full replace (B) and as the tree-built update the append used before
     * (C). A and C must be byte-for-byte the same document; A and B must hold the
     * same bytes under every key (the replace re-orders fields and marks itself in
     * {@code _histRev}). Runs on the production mapper and codec registry
     * ({@link PersistenceModule}), not the copy this class builds for the rest.
     */
    @Test
    @DisplayName("raw append leaves the document byte-for-byte as the tree-built append did, and as a full replace holds it")
    void rawAppendMatchesTreeAppendAndFullReplace() throws Exception {
        MongoDatabase production = productionDatabase();
        var productionStore = new ConversationMemoryStore(production);
        for (Long fenceToken : new Long[]{null, 9L}) {
            String a = insertBase(productionStore);
            String b = insertBase(productionStore);
            String c = insertBase(productionStore);

            var appended = nextTurn(a, 9, fenceToken);
            productionStore.storeConversationMemorySnapshot(appended);
            assertEquals(10, appended.getPersistedStepCount(), "the write took the append path");

            var replaced = nextTurn(b, ConversationMemorySnapshot.UNKNOWN_PERSISTED_STEP_COUNT, fenceToken);
            productionStore.storeConversationMemorySnapshot(replaced);

            var tree = nextTurn(c, 9, fenceToken);
            tree.setOrgId(OrgId.DEFAULT.value()); // the store stamps it before it encodes
            var update = ConversationMemoryStoreTestAccess.treeAppendUpdate(
                    ConversationMemoryStoreTestAccess.encodeWithTailOnly(productionStore, tree, 9), fenceToken);
            assertEquals(1,
                    production.getCollection("conversationmemories").updateOne(new Document("_id", new ObjectId(c)), update).getMatchedCount());

            Map<String, byte[]> docA = rawElements(production, a);
            Map<String, byte[]> docB = rawElements(production, b);
            Map<String, byte[]> docC = rawElements(production, c);
            docA.remove("_id");
            docB.remove("_id");
            docC.remove("_id");
            assertEquals(List.copyOf(docA.keySet()), List.copyOf(docC.keySet()), "same fields in the same order");
            docA.forEach((key, bytes) -> assertArrayEquals(docC.get(key), bytes, "raw vs tree append, field " + key));

            docA.remove("_histRev");
            docB.remove("_histRev");
            assertEquals(new TreeSet<>(docB.keySet()), new TreeSet<>(docA.keySet()), "same fields as the full replace");
            docA.forEach((key, bytes) -> assertArrayEquals(docB.get(key), bytes, "append vs full replace, field " + key));
        }
    }

    /**
     * A merged append — the turn lost the race to another append and is re-applied
     * on top of it — re-checks the size as the stored size plus {@code tailBytes},
     * which the raw path computes from the copied array lengths. The expectation is
     * the tree path's {@code bsonSize} of the two tails, so the arithmetic is
     * checked rather than repeated. At exactly that limit the retry lands (and the
     * snapshot forgets its baseline); one byte less and it is refused, leaving the
     * winner's document as it was.
     */
    @Test
    @DisplayName("a merged raw append re-checks the size with the tail bytes it pushes")
    void mergedRawAppendRechecksTheSizeWithTailBytes() throws Exception {
        MongoDatabase production = productionDatabase();
        var productionStore = new ConversationMemoryStore(production);
        for (int slack : new int[]{0, -1}) {
            String id = insertBase(productionStore);
            productionStore.storeConversationMemorySnapshot(nextTurn(id, 9, null));
            long stored = rawDocument(production, id).getByteBuffer().remaining();

            var loser = nextTurn(id, 9, null);
            long tail = ConversationMemoryStoreTestAccess.treeTailBytes(productionStore, loser, 9);
            loser.setMaxDocumentBytes(stored + tail + slack);
            if (slack == 0) {
                productionStore.storeConversationMemorySnapshot(loser);
                assertEquals(ConversationMemorySnapshot.UNKNOWN_PERSISTED_STEP_COUNT, loser.getPersistedStepCount(), "merged");
                assertEquals(1L, loser.getRevision(), "a merged append leaves the snapshot on its loaded revision");
                assertEquals(11, rawDocument(production, id).getArray("conversationSteps").size());
            } else {
                assertThrows(ConversationTooLargeException.class, () -> productionStore.storeConversationMemorySnapshot(loser));
                assertEquals(10, rawDocument(production, id).getArray("conversationSteps").size());
            }
        }
    }

    /** The test database with the production BSON mapper and codec registry. */
    private static MongoDatabase productionDatabase() {
        return database.withCodecRegistry(PersistenceModule.createCodecRegistry(PersistenceModule.createBsonObjectMapper()));
    }

    private static RawBsonDocument rawDocument(MongoDatabase db, String id) {
        RawBsonDocument raw = db.getCollection("conversationmemories", RawBsonDocument.class).find(new Document("_id", new ObjectId(id))).first();
        assertNotNull(raw);
        return raw;
    }

    private static String insertBase(ConversationMemoryStore target) throws Exception {
        var base = convertConversationMemory(ConversationCorpus.memory(9, 5));
        base.setConversationId(null);
        base.setId(null);
        base.setPersistedStepCount(ConversationMemorySnapshot.UNKNOWN_PERSISTED_STEP_COUNT);
        return target.storeConversationMemorySnapshot(base);
    }

    private static ConversationMemorySnapshot nextTurn(String id, int persistedStepCount, Long fenceToken) {
        var next = convertConversationMemory(ConversationCorpus.memory(10, 5));
        next.setId(id);
        next.setConversationId(id);
        next.setRevision(1L);
        next.setHistoryRevision(1L);
        next.setPersistedStepCount(persistedStepCount);
        next.setFenceToken(fenceToken);
        return next;
    }

    /**
     * The stored document's top-level elements (type, name, value), in order, as
     * raw bytes.
     */
    private static Map<String, byte[]> rawElements(MongoDatabase db, String id) {
        RawBsonDocument raw = rawDocument(db, id);
        ByteBuffer buffer = raw.getByteBuffer().asNIO();
        byte[] bytes = new byte[buffer.remaining()];
        buffer.get(bytes);
        Map<String, byte[]> elements = new LinkedHashMap<>();
        try (BsonBinaryReader reader = new BsonBinaryReader(ByteBuffer.wrap(bytes))) {
            reader.readStartDocument();
            while (true) {
                int start = reader.getBsonInput().getPosition();
                if (reader.readBsonType() == BsonType.END_OF_DOCUMENT) {
                    break;
                }
                String name = reader.readName();
                reader.skipValue();
                elements.put(name, Arrays.copyOfRange(bytes, start, reader.getBsonInput().getPosition()));
            }
        }
        return elements;
    }

    /**
     * Three turns in a row, each re-loaded from the stored document and appended,
     * then a rerun (a full-document replace), written once through the raw append
     * and once through the tree-built update the append used before. After every
     * write both documents must be byte-for-byte the same (but for {@code _id}).
     * Runs without and with a fence token; the stored conversation starts with a
     * HITL bookmark that the first turn clears (so the append must {@code $unset}
     * it).
     */
    @Test
    @DisplayName("three re-loaded appends and a rerun read back identically on the raw and the tree path")
    void threeAppendsAndARerunMatchTheTreePath() throws Exception {
        MongoDatabase production = productionDatabase();
        var productionStore = new ConversationMemoryStore(production);
        for (Long fenceToken : new Long[]{null, 4L}) {
            String raw = insertBookmarked(productionStore);
            String tree = insertBookmarked(productionStore);
            for (int turn = 1; turn <= 3; turn++) {
                var rawTurn = reloadedTurn(productionStore, raw, turn, fenceToken);
                productionStore.storeConversationMemorySnapshot(rawTurn);
                assertEquals(9 + turn, rawTurn.getPersistedStepCount(), "turn " + turn + " took the append path");

                var treeTurn = reloadedTurn(productionStore, tree, turn, fenceToken);
                treeTurn.setOrgId(OrgId.DEFAULT.value()); // the store stamps it before it encodes
                int baseline = treeTurn.getPersistedStepCount();
                var update = ConversationMemoryStoreTestAccess.treeAppendUpdate(
                        ConversationMemoryStoreTestAccess.encodeWithTailOnly(productionStore, treeTurn, baseline), fenceToken);
                assertEquals(1, production.getCollection("conversationmemories")
                        .updateOne(new Document("_id", new ObjectId(tree)).append("_rev", treeTurn.getRevision()), update).getMatchedCount());
                assertSameDocument(production, raw, tree, "after turn " + turn);
            }
            for (String id : List.of(raw, tree)) {
                var memory = convertConversationMemorySnapshot(productionStore.loadConversationMemorySnapshot(id));
                memory.getCurrentStep().storeData(new Data<>("output:text:rerun", "rerun answer é😀", null, new Date(1_765_200_000_000L), true));
                memory.setFenceToken(fenceToken);
                var rerun = convertConversationMemory(memory);
                assertEquals(rerun.getConversationSteps().size(), rerun.getPersistedStepCount(), "a rerun does not grow the history");
                productionStore.storeConversationMemorySnapshot(rerun);
            }
            assertSameAfterReload(production, raw, tree);
            var reloaded = productionStore.loadConversationMemorySnapshot(raw);
            assertEquals(12, reloaded.getConversationSteps().size());
            assertNull(reloaded.getHitlPauseReason(), "the cleared bookmark stays cleared");
        }
    }

    private static String insertBookmarked(ConversationMemoryStore target) throws Exception {
        var base = convertConversationMemory(ConversationCorpus.memory(9, 11));
        base.setConversationId(null);
        base.setId(null);
        base.setPersistedStepCount(ConversationMemorySnapshot.UNKNOWN_PERSISTED_STEP_COUNT);
        base.setHitlPauseReason("needs approval");
        base.setHitlPausedAt(Instant.parse("2026-12-16T08:00:00.250Z"));
        base.setHitlPauseType("turn");
        return target.storeConversationMemorySnapshot(base);
    }

    /**
     * Loads the stored conversation, starts a new step and fills it
     * deterministically.
     */
    private static ConversationMemorySnapshot reloadedTurn(ConversationMemoryStore target, String id, int turn, Long fenceToken) {
        var memory = (ConversationMemory) convertConversationMemorySnapshot(target.loadConversationMemorySnapshot(id));
        if (turn == 1) {
            memory.setHitlPauseReason(null);
            memory.setHitlPausedAt(null);
            memory.setHitlPauseType(null);
        }
        memory.startNextStep();
        var at = new Date(1_765_100_000_000L + turn * 1000L);
        memory.getCurrentStep().storeData(new Data<>("input", "turn " + turn + " grüß 𝄞", null, at, true));
        memory.getCurrentStep().storeData(new Data<Object>("audit:cost", 0.001 * turn, null, at, false));
        memory.getCurrentStep().getConversationOutput().put("input", "turn " + turn);
        ConversationCorpus.putProperty(memory, new Property("turn", "value " + turn, Property.Scope.conversation), at);
        memory.setFenceToken(fenceToken);
        return convertConversationMemory(memory);
    }

    /**
     * After a full-document replace both documents must match too, with one
     * pre-existing exception that has nothing to do with the append: loading a
     * conversation mirrors every property into the step that is current while the
     * properties are restored — step 0 — as {@code properties:<key>} entries
     * stamped with the load time ({@code ConversationProperties.putAll}), and a
     * full replace persists them. Those timestamps differ between the two loads;
     * everything else must be byte-for-byte the same.
     */
    private static void assertSameAfterReload(MongoDatabase db, String a, String b) {
        Map<String, byte[]> docA = rawElements(db, a);
        Map<String, byte[]> docB = rawElements(db, b);
        for (var key : List.of("_id", "conversationSteps")) {
            docA.remove(key);
            docB.remove(key);
        }
        assertEquals(List.copyOf(docB.keySet()), List.copyOf(docA.keySet()), "same fields in the same order after the rerun");
        docA.forEach((key, bytes) -> assertArrayEquals(docB.get(key), bytes, "field " + key + " after the rerun"));
        var stepsA = rawDocument(db, a).getArray("conversationSteps");
        var stepsB = rawDocument(db, b).getArray("conversationSteps");
        assertEquals(stepsB.size(), stepsA.size());
        for (int i = 0; i < stepsA.size(); i++) {
            assertEquals(withoutLoadStampedProperties(stepsB.get(i).asDocument(), i), withoutLoadStampedProperties(stepsA.get(i).asDocument(), i),
                    "step " + i + " after the rerun");
        }
    }

    private static BsonDocument withoutLoadStampedProperties(BsonDocument step, int index) {
        BsonDocument copy = BsonDocument.parse(step.toJson());
        if (index == 0) {
            for (var workflow : copy.getArray("workflows")) {
                for (var result : workflow.asDocument().getArray("lifecycleTasks")) {
                    if (result.asDocument().getString("key").getValue().startsWith("properties:")) {
                        result.asDocument().remove("timestamp");
                    }
                }
            }
        }
        return copy;
    }

    private static void assertSameDocument(MongoDatabase db, String a, String b, String when) {
        Map<String, byte[]> docA = rawElements(db, a);
        Map<String, byte[]> docB = rawElements(db, b);
        docA.remove("_id");
        docB.remove("_id");
        assertEquals(List.copyOf(docB.keySet()), List.copyOf(docA.keySet()), "same fields in the same order " + when);
        docA.forEach((key, bytes) -> assertArrayEquals(docB.get(key), bytes, "field " + key + " " + when));
    }
}
