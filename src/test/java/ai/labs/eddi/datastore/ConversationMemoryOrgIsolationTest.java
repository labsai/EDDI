/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore;

import ai.labs.eddi.datastore.mongo.MongoTestBase;
import ai.labs.eddi.datastore.mongo.codec.JacksonProvider;
import ai.labs.eddi.datastore.postgres.PostgresConversationCheckpointStore;
import ai.labs.eddi.datastore.postgres.PostgresConversationMemoryStore;
import ai.labs.eddi.datastore.postgres.PostgresTestBase;
import ai.labs.eddi.datastore.serialization.SerializationCustomizer;
import ai.labs.eddi.engine.memory.ConversationMemoryStore;
import ai.labs.eddi.engine.memory.IConversationCheckpointStore;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.IConversationMemoryStore.StateAndRevision;
import ai.labs.eddi.engine.memory.MongoConversationCheckpointStore;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ConversationStepSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ResultSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.WorkflowRunSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.GenerationUpgradeOutcome;
import ai.labs.eddi.engine.memory.model.MemoryCheckpoint;
import ai.labs.eddi.engine.memory.model.PendingContinuation;
import ai.labs.eddi.engine.memory.model.PendingContinuationCandidate;
import ai.labs.eddi.engine.model.PendingApprovalSummary;
import ai.labs.eddi.engine.org.OrgContext;
import ai.labs.eddi.engine.org.OrgId;
import ai.labs.eddi.engine.org.OrgTestLayout;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.mongodb.client.model.Filters;
import de.undercouch.bson4jackson.BsonFactory;
import de.undercouch.bson4jackson.BsonParser;
import org.bson.Document;
import org.bson.codecs.configuration.CodecRegistries;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The conversation memory and checkpoint stores keep each org's conversations
 * to itself (organizations Phase 1, package 7b), on MongoDB and PostgreSQL
 * alike.
 * <p>
 * Every write stamps the bound org on the stored record, whichever write path
 * it takes. In multi mode, where the predicates are always strict, every method
 * of {@link IConversationMemoryStore} is called once from another org and
 * finds, counts, changes and deletes nothing. A wrong bind index or a misplaced
 * fragment is valid SQL before the marker and broken after it, so this runs in
 * multi mode on purpose.
 */
@DisplayName("Conversation memory: one org's conversations are invisible to another (MongoDB and PostgreSQL)")
class ConversationMemoryOrgIsolationTest extends MongoTestBase {

    private static final OrgId ACME = OrgId.of("acme");
    private static final OrgId BETA = OrgId.of("beta");

    private static ConversationMemoryStore mongoStore;
    private static PostgresConversationMemoryStore postgresStore;
    private static MongoConversationCheckpointStore mongoCheckpoints;
    private static PostgresConversationCheckpointStore postgresCheckpoints;
    private static DataSource postgresDataSource;

    @BeforeAll
    static void initStores() {
        // The production codec (PersistenceModule): a BSON-backed Jackson mapper.
        BsonFactory bsonFactory = new BsonFactory();
        bsonFactory.enable(BsonParser.Feature.HONOR_DOCUMENT_LENGTH);
        var bsonMapper = new ObjectMapper(bsonFactory);
        bsonMapper.registerModule(new JavaTimeModule());
        bsonMapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        new SerializationCustomizer(false).customize(bsonMapper);
        var database = getDatabase().withCodecRegistry(
                CodecRegistries.fromRegistries(getDatabase().getCodecRegistry(), CodecRegistries.fromProviders(new JacksonProvider(bsonMapper))));
        mongoStore = new ConversationMemoryStore(database);
        mongoCheckpoints = new MongoConversationCheckpointStore(database);

        var dataSourceInstance = PostgresTestBase.createDataSourceInstance();
        postgresDataSource = dataSourceInstance.get();
        postgresStore = new PostgresConversationMemoryStore(dataSourceInstance, jsonSerialization);
        postgresCheckpoints = new PostgresConversationCheckpointStore(dataSourceInstance, jsonSerialization);
    }

    // ─── stamping ───────────────────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mongo", "postgres"})
    @DisplayName("every write path stamps the bound org: insert, append, full replace, conditional store")
    void everyWritePathStampsTheOrg(String backend) throws Exception {
        var store = store(backend);
        String agentId = newAgentId();
        String id = inAcme(() -> store.storeConversationMemorySnapshot(conversation(agentId, "u-" + agentId, 2)));
        assertEquals("acme", rawOrg(backend, id), "insert");

        inAcme(() -> {
            // an append: the loaded steps are persisted, one turn is added
            var loaded = store.loadConversationMemorySnapshot(id);
            loaded.setPersistedStepCount(loaded.getConversationSteps().size());
            addTurn(loaded, 9);
            store.storeConversationMemorySnapshot(loaded);
            return null;
        });
        assertEquals("acme", rawOrg(backend, id), "append");
        assertEquals(3, inAcme(() -> store.loadConversationMemorySnapshot(id)).getConversationSteps().size(), "the append landed");

        inAcme(() -> {
            // a full replace: the persisted step count is unknown
            var loaded = store.loadConversationMemorySnapshot(id);
            loaded.setPersistedStepCount(ConversationMemorySnapshot.UNKNOWN_PERSISTED_STEP_COUNT);
            loaded.setOrgId("beta"); // a carried org never survives the write
            store.storeConversationMemorySnapshot(loaded);
            return null;
        });
        assertEquals("acme", rawOrg(backend, id), "full replace");

        assertTrue(inAcme(() -> {
            var loaded = store.loadConversationMemorySnapshot(id);
            loaded.setOrgId(null);
            return store.storeConversationMemorySnapshotIfState(loaded, ConversationState.READY);
        }));
        assertEquals("acme", rawOrg(backend, id), "conditional store");
        assertEquals("acme", inAcme(() -> store.loadConversationMemorySnapshot(id)).getOrgId(), "the snapshot reads back its org");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mongo", "postgres"})
    @DisplayName("before the marker a conversation written before Phase 1 stays readable and is stamped on its next write")
    void aPrePhaseOneConversationIsStampedOnItsNextWrite(String backend) throws Exception {
        var store = store(backend);
        String agentId = newAgentId();
        // single mode, no marker: no predicate, and the default org is bound
        String id = OrgContext.callAs(OrgId.DEFAULT, () -> store.storeConversationMemorySnapshot(conversation(agentId, "u-" + agentId, 1)));
        eraseOrg(backend, id);

        var loaded = OrgContext.callAs(OrgId.DEFAULT, () -> store.loadConversationMemorySnapshot(id));
        assertNotNull(loaded, "an unstamped conversation is still found before the marker");
        assertNull(loaded.getOrgId());
        loaded.setPersistedStepCount(loaded.getConversationSteps().size());
        addTurn(loaded, 5);
        OrgContext.callAs(OrgId.DEFAULT, () -> store.storeConversationMemorySnapshot(loaded));
        assertEquals("default", rawOrg(backend, id), "the next write, an append, stamps it");
    }

    // ─── isolation ──────────────────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mongo", "postgres"})
    @DisplayName("in multi mode another org neither sets nor sees the A2A peer mark, and the owner's later write keeps it")
    void theA2aPeerMarkStaysWithItsOrg(String backend) throws Exception {
        var store = store(backend);
        String agentId = newAgentId();
        OrgTestLayout.inMultiMode(() -> {
            String id = OrgContext.callAs(ACME, () -> store.storeConversationMemorySnapshot(conversation(agentId, "u-" + agentId, 1)));
            OrgContext.callAs(BETA, () -> {
                store.markA2aPeer(id);
                return null;
            });
            OrgContext.callAs(ACME, () -> {
                assertFalse(store.isA2aPeer(id), "beta's mark reached nothing");
                var loadedBefore = store.loadConversationMemorySnapshot(id);
                store.markA2aPeer(id);
                assertTrue(store.isA2aPeer(id), "the owner's mark");
                loadedBefore.setPersistedStepCount(ConversationMemorySnapshot.UNKNOWN_PERSISTED_STEP_COUNT);
                store.storeConversationMemorySnapshot(loadedBefore);
                assertTrue(store.isA2aPeer(id), "a full write of a snapshot loaded before the mark keeps it");
                return null;
            });
            assertFalse(OrgContext.callAs(BETA, () -> store.isA2aPeer(id)), "beta does not see it");
            assertEquals("acme", rawOrg(backend, id));
            return null;
        });
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mongo", "postgres"})
    @DisplayName("in multi mode another org finds, counts, changes and deletes none of the conversation")
    void anotherOrgCannotSeeOrChangeTheConversation(String backend) throws Exception {
        var store = store(backend);
        String agentId = newAgentId();
        String userId = "u-" + agentId;
        OrgTestLayout.inMultiMode(() -> {
            String id = OrgContext.callAs(ACME, () -> store.storeConversationMemorySnapshot(conversation(agentId, userId, 2)));
            // one ended and one paused conversation, so the sweeps have something to find
            String ended = OrgContext.callAs(ACME, () -> {
                var conversation = conversation(agentId, userId, 1);
                conversation.setConversationState(ConversationState.ENDED);
                return store.storeConversationMemorySnapshot(conversation);
            });
            String paused = OrgContext.callAs(ACME, () -> {
                var conversation = conversation(agentId, userId, 1);
                conversation.setConversationState(ConversationState.AWAITING_HUMAN);
                conversation.setHitlPausedAt(Instant.now());
                return store.storeConversationMemorySnapshot(conversation);
            });
            var before = OrgContext.callAs(ACME, () -> store.getStateAndRevision(id));
            assertEquals(ConversationState.READY, before.state());
            // so the sweeps below are not empty by construction
            assertEquals(1, OrgContext.callAs(ACME, () -> store.endIdleConversations(Instant.now(), agentId, "idle", true)),
                    "acme's own sweep counts its idle conversation");
            OrgContext.callAs(ACME, () -> {
                assertEquals(Set.of(id, ended, paused), store.loadListingSummaries(List.of(id, ended, paused)).keySet(), "acme's listing summaries");
                assertTrue(store.loadActiveConversationMemorySnapshot(agentId, null).stream().anyMatch(s -> id.equals(s.getConversationId())
                        || id.equals(s.getId())), "acme's active snapshots");
                assertFalse(store.loadOpenConversationActivity(agentId, null, null, 10).isEmpty(), "acme's open activity");
                assertFalse(store.loadGenerationUpgradeCandidates(agentId, null, 99, null, 10).isEmpty(), "acme's upgrade candidates");
                assertEquals(Map.of(1, 1L), store.countEndedGenerationUpgradeCandidates(agentId, null, 99), "acme's ended upgrade candidates");
                assertEquals(1L, store.getActiveConversationCount(agentId, 1), "acme's active count");
                assertEquals(1L, store.getActiveConversationCountsByGeneration(agentId).values().stream().mapToLong(Long::longValue).sum(),
                        "acme's active counts by generation");
                return null;
            });

            OrgContext.callAs(BETA, () -> {
                assertNull(store.loadConversationMemorySnapshot(id), "load");
                assertNull(store.loadConversationMemoryTail(id), "tail");
                assertNull(store.loadConversationMemorySnapshotForApprover(id), "approver load");
                assertTrue(store.loadListingSummaries(List.of(id, ended, paused)).isEmpty(), "listing summaries");
                assertTrue(store.loadActiveConversationMemorySnapshot(agentId, null).isEmpty(), "active snapshots");
                assertTrue(store.loadOpenConversationActivity(agentId, null, null, 10).isEmpty(), "open activity");
                assertNull(store.loadConversationActivity(id), "activity");
                assertTrue(store.loadGenerationUpgradeCandidates(agentId, null, 99, null, 10).isEmpty(), "upgrade candidates");
                assertTrue(store.countEndedGenerationUpgradeCandidates(agentId, null, 99).isEmpty(), "ended upgrade candidates");
                assertEquals(GenerationUpgradeOutcome.NOT_FOUND, store.upgradeCompatibilityGeneration(id, agentId, 99), "generation upgrade");
                assertEquals(0, store.endIdleConversations(Instant.now().plusSeconds(3600), agentId, "idle", true), "idle count");
                assertEquals(0, store.endIdleConversations(Instant.now().plusSeconds(3600), agentId, "idle", false), "idle end");
                store.setConversationState(id, ConversationState.ENDED);
                store.setConversationEndReason(id, "beta ended it");
                assertNull(store.getConversationState(id), "state");
                assertNull(store.getRevision(id), "revision");
                assertEquals(new StateAndRevision(null, null), store.getStateAndRevision(id), "state and revision");
                assertEquals(0L, store.getActiveConversationCount(agentId, 1), "active count");
                assertTrue(store.getActiveConversationCountsByGeneration(agentId).isEmpty(), "active counts by generation");
                assertEquals(new IConversationMemoryStore.ConversationUsage(0, 0, 0), store.getConversationUsage(agentId), "usage");
                assertFalse(store.getEndedConversationIds().contains(ended), "ended ids");
                assertFalse(store.compareAndSetState(id, ConversationState.READY, ConversationState.ENDED), "compare-and-set");
                store.raiseFence(id, 1_000);
                assertFalse(store.compareAndSetStateFenced(id, ConversationState.READY, ConversationState.ENDED, 1_000), "fenced CAS");
                assertFalse(store.findConversationIdsByState(ConversationState.READY).contains(id), "ids by state");
                assertFalse(ids(store.findPendingApprovalSummaries(100)).contains(paused), "pending approvals");
                assertFalse(ids(store.findPendingApprovalSummaries(userId, 100)).contains(paused), "pending approvals of the owner");
                store.clearHitlBookmark(paused);
                assertTrue(store.getConversationIdsByUserId(userId).isEmpty(), "ids by user");
                assertTrue(store.getConversationIdsByUserIdPrefix(userId).isEmpty(), "ids by user prefix");
                assertEquals(0, store.deleteConversationsByUserId(userId), "delete by user");
                store.deleteConversationMemorySnapshot(id);

                // a forged write with acme's id: the full replace and the conditional store
                // find no row, so another org's conversation reads as gone, not as modified
                var forged = conversation(agentId, userId, 1);
                forged.setId(id);
                forged.setRevision(before.revision());
                forged.setPersistedStepCount(ConversationMemorySnapshot.UNKNOWN_PERSISTED_STEP_COUNT);
                var refused = assertThrows(IResourceStore.ResourceStoreException.class, () -> store.storeConversationMemorySnapshot(forged));
                assertTrue(refused.getMessage().contains("no longer exists"), "reported as gone: " + refused.getMessage());
                forged.setRevision(before.revision());
                assertFalse(store.storeConversationMemorySnapshotIfState(forged, ConversationState.READY), "conditional store");
                // a forged append: its re-read after the miss must not see acme's row either,
                // or it would retry against it and report a concurrent modification
                var forgedAppend = conversation(agentId, userId, 2);
                forgedAppend.setId(id);
                forgedAppend.setRevision(before.revision());
                forgedAppend.setPersistedStepCount(1);
                var appendRefused = assertThrows(IResourceStore.ResourceStoreException.class,
                        () -> store.storeConversationMemorySnapshot(forgedAppend));
                assertTrue(appendRefused.getMessage().contains("no longer exists"), "an append reports it as gone: " + appendRefused.getMessage());
                return null;
            });

            OrgContext.callAs(ACME, () -> {
                var after = store.loadConversationMemorySnapshot(id);
                assertNotNull(after, "still there for its own org");
                assertEquals(ConversationState.READY, after.getConversationState());
                assertNull(after.getEndReason());
                assertNull(after.getFence(), "the fence was not raised");
                assertEquals(2, after.getConversationSteps().size());
                assertEquals(before, store.getStateAndRevision(id));
                assertNotNull(store.loadConversationMemorySnapshot(paused).getHitlPausedAt(), "the pause bookmark was not cleared");
                assertEquals(3, store.getConversationIdsByUserId(userId).size());
                assertEquals(3, store.getConversationIdsByUserIdPrefix(userId).size());
                assertTrue(store.getEndedConversationIds().contains(ended));
                assertTrue(ids(store.findPendingApprovalSummaries(userId, 100)).contains(paused));
                assertEquals(3, store.getConversationUsage(agentId).total());
                return null;
            });
            return null;
        });
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mongo", "postgres"})
    @DisplayName("in multi mode another org neither ends, swaps nor fences the conversation, nor sees that it exists")
    void anotherOrgCannotMoveTheConversationsState(String backend) throws Exception {
        var store = store(backend);
        String agentId = newAgentId();
        OrgTestLayout.inMultiMode(() -> {
            String id = OrgContext.callAs(ACME, () -> store.storeConversationMemorySnapshot(conversation(agentId, "u-" + agentId, 1)));
            OrgContext.callAs(ACME, () -> {
                store.raiseFence(id, 5);
                assertEquals(Set.of(id), store.existingConversationIds(List.of(id)), "the owner sees that it exists");
                assertNotNull(store.getStateAndPauseFromPrimary(id), "the owner reads its state");
                return null;
            });

            OrgContext.callAs(BETA, () -> {
                assertTrue(store.existingConversationIds(List.of(id)).isEmpty(), "existing ids");
                assertNull(store.getStateAndPauseFromPrimary(id), "state and pause");
                assertNull(store.swapConversationState(id, ConversationState.ENDED), "state swap");
                assertFalse(store.endIfStateAndNotPaused(id, ConversationState.READY), "end if not paused");
                assertFalse(store.liftFence(id, 5, 6), "lift the fence");
                assertFalse(store.findConversationIdsByState(ConversationState.READY, 100_000).contains(id), "bounded ids by state");
                return null;
            });

            OrgContext.callAs(ACME, () -> {
                assertEquals(ConversationState.READY, store.getConversationState(id), "another org moved nothing");
                assertEquals(5L, store.loadConversationMemorySnapshot(id).getFence(), "nor lifted the fence");
                assertTrue(store.findConversationIdsByState(ConversationState.READY, 100_000).contains(id));
                assertTrue(store.liftFence(id, 5, 6), "its own org lifts it");
                assertEquals(ConversationState.READY, store.swapConversationState(id, ConversationState.IN_PROGRESS), "and swaps the state");
                assertTrue(store.endIfStateAndNotPaused(id, ConversationState.IN_PROGRESS), "and ends it");
                return null;
            });
            return null;
        });
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mongo", "postgres"})
    @DisplayName("in multi mode another org finds, defers, handles and clears none of the pending continuations")
    void anotherOrgCannotTouchAPendingContinuation(String backend) throws Exception {
        var store = store(backend);
        String agentId = newAgentId();
        OrgTestLayout.inMultiMode(() -> {
            long decidedAt = System.currentTimeMillis() - 60_000;
            String id = OrgContext.callAs(ACME, () -> {
                var conversation = conversation(agentId, "u-" + agentId, 1);
                var pending = new PendingContinuation(1, 5, "carry on", "production", decidedAt, "decision-1");
                pending.setSweepAt(decidedAt);
                conversation.setPendingContinuation(pending);
                return store.storeConversationMemorySnapshot(conversation);
            });
            assertTrue(OrgContext.callAs(ACME, () -> awaitPendingContinuation(store, id)), "the owner's sweep finds it");

            OrgContext.callAs(BETA, () -> {
                assertTrue(pendingIds(store).stream().noneMatch(id::equals), "sweep");
                assertNull(store.readPendingContinuation(id), "read");
                assertFalse(store.deferPendingContinuation(id, 1, "decision-1", decidedAt, decidedAt + 1, 1), "defer");
                assertFalse(store.markPendingContinuationHandled(id, 1, "decision-1"), "mark as handled");
                assertFalse(store.clearPendingContinuation(id, 1, "decision-1"), "clear");
                assertFalse(store.clearPendingContinuation(id, null, null), "clear whatever is there");
                return null;
            });

            OrgContext.callAs(ACME, () -> {
                var kept = store.readPendingContinuation(id).pending();
                assertEquals(decidedAt, kept.getSweepAt(), "another org deferred nothing");
                assertEquals(decidedAt, kept.getDecidedAt(), "nor marked it as handled");
                assertTrue(store.deferPendingContinuation(id, 1, "decision-1", decidedAt, decidedAt + 1, 1), "its own org defers it");
                assertTrue(store.markPendingContinuationHandled(id, 1, "decision-1"), "marks it as handled");
                assertTrue(store.loadConversationMemorySnapshot(id).getPendingContinuation() != null, "which keeps the record");
                store.clearPendingContinuation(id, 1, "decision-1");
                assertNull(store.loadConversationMemorySnapshot(id).getPendingContinuation(), "and clears it");
                return null;
            });
            return null;
        });
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mongo", "postgres"})
    @DisplayName("checkpoints are stamped, and in multi mode another org finds and deletes none of them")
    void checkpointsStayWithTheirOrg(String backend) throws Exception {
        IConversationCheckpointStore checkpoints = backend.equals("mongo") ? mongoCheckpoints : postgresCheckpoints;
        String conversationId = UUID.randomUUID().toString();
        OrgTestLayout.inMultiMode(() -> {
            var first = MemoryCheckpoint.create(conversationId, 1, Map.of(), "test", "Test");
            var second = MemoryCheckpoint.create(conversationId, 2, Map.of(), "test", "Test");
            OrgContext.callAs(ACME, () -> {
                checkpoints.create(first);
                checkpoints.create(second);
                return null;
            });
            assertEquals("acme", rawCheckpointOrg(backend, first.checkpointId()));

            OrgContext.callAs(BETA, () -> {
                assertTrue(checkpoints.findByConversationId(conversationId, 10).isEmpty(), "find by conversation");
                assertNull(checkpoints.findById(first.checkpointId()), "find by id");
                assertEquals(0, checkpoints.pruneOldest(conversationId, 1), "prune");
                checkpoints.deleteById(first.checkpointId());
                // a checkpoint of beta's own for the same conversation: the prune then keeps it
                // and runs its delete, which must not reach acme's two
                checkpoints.create(MemoryCheckpoint.create(conversationId, 3, Map.of(), "test", "Test"));
                assertEquals(0, checkpoints.pruneOldest(conversationId, 1), "prune past beta's own");
                assertEquals(1, checkpoints.deleteByConversationId(conversationId), "delete by conversation: beta's own only");
                return null;
            });

            OrgContext.callAs(ACME, () -> {
                assertEquals(2, checkpoints.findByConversationId(conversationId, 10).size(), "both still there for their org");
                assertNotNull(checkpoints.findById(first.checkpointId()));
                return null;
            });
            return null;
        });
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mongo", "postgres"})
    @DisplayName("in multi mode another org neither withdraws a continuation nor reads what was withdrawn")
    void anotherOrgCannotWithdrawAContinuation(String backend) throws Exception {
        var store = store(backend);
        String agentId = newAgentId();
        OrgTestLayout.inMultiMode(() -> {
            String id = OrgContext.callAs(ACME, () -> {
                var conversation = conversation(agentId, "u-" + agentId, 1);
                conversation.setPendingContinuation(
                        new PendingContinuation(1, 5, "carry on", "production", System.currentTimeMillis(), "decision-1"));
                return store.storeConversationMemorySnapshot(conversation);
            });

            OrgContext.callAs(BETA, () -> {
                assertFalse(store.withdrawContinuation(id, 1, "decision-1", "row"), "one decision");
                assertFalse(store.withdrawContinuations(id, 0, List.of("row")), "all of them");
                return null;
            });
            OrgContext.callAs(ACME, () -> {
                assertNull(store.readContinuationWithdrawal(id), "another org recorded nothing");
                assertNotNull(store.loadConversationMemorySnapshot(id).getPendingContinuation(), "nor removed the record");
                assertTrue(store.withdrawContinuation(id, 1, "decision-1", "row"), "its own org withdraws it");
                assertNotNull(store.readContinuationWithdrawal(id));
                assertEquals(store.readContinuationWithdrawal(id), store.getStateAndRevision(id).withdrawal());
                assertFalse(store.withdrawContinuations(id, 0, List.of()), "nothing is left to remove");
                return null;
            });
            OrgContext.callAs(BETA, () -> {
                assertNull(store.readContinuationWithdrawal(id), "read");
                assertNull(store.getStateAndRevision(id).withdrawal(), "state and revision");
                return null;
            });
            return null;
        });
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mongo", "postgres"})
    @DisplayName("in multi mode every turn write, fenced or not, keeps the withdrawal and drops the decision it covers")
    void everyTurnWriteKeepsTheWithdrawalInItsOrg(String backend) throws Exception {
        var store = store(backend);
        String agentId = newAgentId();
        OrgTestLayout.inMultiMode(() -> OrgContext.callAs(ACME, () -> {
            for (String write : List.of("append", "full replace", "conditional store")) {
                for (Long fenceToken : new Long[]{null, 7L}) {
                    String path = write + (fenceToken == null ? "" : ", fenced");
                    String id = store.storeConversationMemorySnapshot(conversation(agentId, "u-" + agentId, 2));
                    var loadedBefore = store.loadConversationMemorySnapshot(id);
                    store.withdrawContinuations(id, 0, List.of());
                    var withdrawal = store.readContinuationWithdrawal(id);
                    assertNotNull(withdrawal, path);

                    var decided = new PendingContinuation(1, 5, "carry on", "production", System.currentTimeMillis(), "decision-1");
                    decided.setEpoch(0L);
                    write(store, write, loadedBefore, decided, fenceToken);
                    assertEquals(withdrawal, store.readContinuationWithdrawal(id), path + ": the withdrawal stays");
                    var stored = store.loadConversationMemorySnapshot(id);
                    assertNull(stored.getPendingContinuation(), path + ": without the withdrawn decision");
                    assertEquals(write.equals("append") ? 3 : 2, stored.getConversationSteps().size(), path + ": the write landed");

                    var newer = new PendingContinuation(2, 5, "carry on", "production", System.currentTimeMillis(), "decision-2");
                    newer.setEpoch(withdrawal.epoch());
                    write(store, write, stored, newer, fenceToken);
                    assertEquals(withdrawal, store.readContinuationWithdrawal(id), path + ": still there");
                    assertNotNull(store.loadConversationMemorySnapshot(id).getPendingContinuation(), path + ": a newer decision is stored");
                    assertEquals("acme", rawOrg(backend, id), path);
                }
            }
            return null;
        }));
    }

    // ─── fixtures ───────────────────────────────────────────────

    private static void write(IConversationMemoryStore store, String write, ConversationMemorySnapshot snapshot, PendingContinuation decided,
                              Long fenceToken)
            throws Exception {
        snapshot.setPendingContinuation(decided);
        snapshot.setFenceToken(fenceToken);
        if (write.equals("conditional store")) {
            assertTrue(store.storeConversationMemorySnapshotIfState(snapshot, ConversationState.READY));
            return;
        }
        if (write.equals("append")) {
            snapshot.setPersistedStepCount(snapshot.getConversationSteps().size());
            addTurn(snapshot, 9);
        } else {
            snapshot.setPersistedStepCount(ConversationMemorySnapshot.UNKNOWN_PERSISTED_STEP_COUNT);
        }
        store.storeConversationMemorySnapshot(snapshot);
    }

    private static IConversationMemoryStore store(String backend) {
        return backend.equals("mongo") ? mongoStore : postgresStore;
    }

    private static <T> T inAcme(Callable<T> work) throws Exception {
        return OrgTestLayout.inMultiMode(() -> OrgContext.callAs(ACME, work));
    }

    /**
     * A fresh agent id per test, so counts and sweeps see only this test's rows.
     */
    private static String newAgentId() {
        return new ObjectId().toHexString();
    }

    private static ConversationMemorySnapshot conversation(String agentId, String userId, int turns) {
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setAgentId(agentId);
        snapshot.setAgentVersion(1);
        snapshot.setUserId(userId);
        snapshot.setConversationState(ConversationState.READY);
        for (int turn = 0; turn < turns; turn++) {
            addTurn(snapshot, turn);
        }
        return snapshot;
    }

    private static void addTurn(ConversationMemorySnapshot snapshot, int turn) {
        // an old step timestamp: the idle sweep only selects a conversation it can
        // prove idle
        var run = new WorkflowRunSnapshot();
        run.getLifecycleTasks().add(new ResultSnapshot("input:initial", "message " + turn, null, new Date(1_700_000_000_000L + turn), "wf", true));
        var step = new ConversationStepSnapshot();
        step.getWorkflows().add(run);
        snapshot.getConversationSteps().add(step);
        var output = new ConversationOutput();
        output.put("input", "message " + turn);
        snapshot.getConversationOutputs().add(output);
    }

    private static List<String> pendingIds(IConversationMemoryStore store) throws Exception {
        return store.findPendingContinuations(System.currentTimeMillis() + 1, 100_000).stream()
                .map(PendingContinuationCandidate::conversationId).toList();
    }

    /**
     * Waits for the index the store's first sweep read starts building: until it is
     * there a sweep finds nothing, for every org.
     */
    private static boolean awaitPendingContinuation(IConversationMemoryStore store, String id) throws Exception {
        long deadline = System.nanoTime() + 30_000_000_000L;
        while (System.nanoTime() < deadline) {
            if (pendingIds(store).contains(id)) {
                return true;
            }
            Thread.sleep(200);
        }
        return false;
    }

    private static List<String> ids(List<PendingApprovalSummary> summaries) {
        List<String> ids = new ArrayList<>();
        summaries.forEach(summary -> ids.add(summary.getConversationId()));
        return ids;
    }

    /**
     * The org on the stored record: the document's field on MongoDB; the column and
     * the copy in {@code data} on PostgreSQL, which must agree.
     */
    private static String rawOrg(String backend, String conversationId) throws Exception {
        if (backend.equals("mongo")) {
            Document raw = getDatabase().getCollection("conversationmemories").find(Filters.eq("_id", new ObjectId(conversationId))).first();
            assertNotNull(raw);
            return raw.getString("orgId");
        }
        try (Connection conn = postgresDataSource.getConnection();
                PreparedStatement ps = conn
                        .prepareStatement("SELECT org_id, data->>'orgId' AS data_org FROM conversation_memories WHERE id = ?::uuid")) {
            ps.setString(1, conversationId);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(rs.getString("org_id"), rs.getString("data_org"), "the column and data agree");
                return rs.getString("org_id");
            }
        }
    }

    /**
     * Makes the record look written before Phase 1: no org on MongoDB, the column
     * default and no org in {@code data} on PostgreSQL.
     */
    private static void eraseOrg(String backend, String conversationId) throws Exception {
        if (backend.equals("mongo")) {
            getDatabase().getCollection("conversationmemories").updateOne(Filters.eq("_id", new ObjectId(conversationId)),
                    new Document("$unset", new Document("orgId", "")));
            return;
        }
        try (Connection conn = postgresDataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(
                        "UPDATE conversation_memories SET data = data - 'orgId', org_id = DEFAULT WHERE id = ?::uuid")) {
            ps.setString(1, conversationId);
            assertEquals(1, ps.executeUpdate());
        }
    }

    private static String rawCheckpointOrg(String backend, String checkpointId) throws Exception {
        if (backend.equals("mongo")) {
            Document raw = getDatabase().getCollection("conversation_checkpoints").find(Filters.eq("checkpointId", checkpointId)).first();
            assertNotNull(raw);
            return raw.getString("orgId");
        }
        try (Connection conn = postgresDataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement("SELECT org_id FROM conversation_checkpoints WHERE checkpoint_id = ?")) {
            ps.setString(1, checkpointId);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getString("org_id");
            }
        }
    }
}
