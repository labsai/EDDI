/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore;

import ai.labs.eddi.datastore.mongo.MongoTestBase;
import ai.labs.eddi.datastore.mongo.codec.JacksonProvider;
import ai.labs.eddi.datastore.postgres.PostgresConversationMemoryStore;
import ai.labs.eddi.datastore.postgres.PostgresScheduleStore;
import ai.labs.eddi.datastore.postgres.PostgresTestBase;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.continuation.ContinuationFireHandler;
import ai.labs.eddi.engine.continuation.ContinuationPolicy;
import ai.labs.eddi.engine.continuation.ConversationContinuations;
import ai.labs.eddi.engine.lifecycle.IConversation;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.ConversationMemoryStore;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.ContinuationWithdrawal;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.memory.model.PendingContinuation;
import ai.labs.eddi.engine.memory.model.PendingContinuationCandidate;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.engine.schedule.mongo.MongoScheduleStore;
import ai.labs.eddi.engine.security.CallerIdentity;
import ai.labs.eddi.datastore.serialization.SerializationCustomizer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import de.undercouch.bson4jackson.BsonFactory;
import de.undercouch.bson4jackson.BsonParser;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.bson.Document;
import org.bson.codecs.RawBsonDocumentCodec;
import org.bson.codecs.configuration.CodecRegistries;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static ai.labs.eddi.engine.memory.ConversationMemoryUtilities.convertConversationMemory;
import static ai.labs.eddi.engine.memory.ConversationMemoryUtilities.convertConversationMemorySnapshot;
import static ai.labs.eddi.engine.memory.ConversationMemoryUtilities.refreshContinuationWithdrawal;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

/**
 * The self-continuation outbox record (#1180) through the real stores — a real
 * MongoDB and a real PostgreSQL: written with the step on the insert, append
 * and full-replace paths, read back by the real loaders, found by the sweep's
 * indexed query, and marked or removed by the narrow updates the sweep, cancel
 * and end use. Plus the insert-if-absent both schedule stores now offer, which
 * is what makes a recovered arm idempotent.
 */
@DisplayName("Continuation outbox record — MongoDB and PostgreSQL")
class PendingContinuationStoreParityTest extends MongoTestBase {

    private static final ContinuationPolicy POLICY = new ContinuationPolicy(5, "carry on");

    static Stream<Arguments> conversationStores() {
        // The production codec setup (PersistenceModule): a BSON-aware mapper behind
        // the
        // JacksonProvider, without which the snapshot cannot be written at all.
        Supplier<IConversationMemoryStore> mongo = () -> new ConversationMemoryStore(getDatabase().withCodecRegistry(
                CodecRegistries.fromRegistries(getDatabase().getCodecRegistry(), CodecRegistries.fromCodecs(new RawBsonDocumentCodec()),
                        CodecRegistries.fromProviders(new JacksonProvider(bsonMapper())))));
        Supplier<IConversationMemoryStore> postgres = () -> new PostgresConversationMemoryStore(PostgresTestBase.createDataSourceInstance(),
                jsonSerialization);
        return Stream.of(Arguments.of("mongo", mongo), Arguments.of("postgres", postgres));
    }

    private static ObjectMapper bsonMapper() {
        BsonFactory bsonFactory = new BsonFactory();
        bsonFactory.enable(BsonParser.Feature.HONOR_DOCUMENT_LENGTH);
        var mapper = new ObjectMapper(bsonFactory);
        mapper.registerModule(new JavaTimeModule());
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        new SerializationCustomizer(false).customize(mapper);
        return mapper;
    }

    static Stream<Arguments> scheduleStores() {
        Supplier<IScheduleStore> mongo = () -> new MongoScheduleStore(getDatabase(), jsonSerialization, documentBuilder, 100);
        Supplier<IScheduleStore> postgres = () -> new PostgresScheduleStore(PostgresTestBase.createDataSourceInstance(), jsonSerialization, 100);
        return Stream.of(Arguments.of("mongo", mongo), Arguments.of("postgres", postgres));
    }

    private final ConversationContinuations continuations = new ConversationContinuations(null, new SimpleMeterRegistry());

    /** A new conversation whose first turn decided continuation 1, stored. */
    private String storeDecidingTurn(IConversationMemoryStore store) throws Exception {
        var memory = new ConversationMemory(null, "agent-pc", 1, "user-pc");
        memory.setConversationState(ConversationState.READY);
        memory.setContinuationPolicy(POLICY);
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ACTIONS.key(), new ArrayList<>(List.of(IConversation.CONTINUE_CONVERSATION))));
        assertEquals(1, continuations.decide(memory, Environment.production));
        return store.storeConversationMemorySnapshot(convertConversationMemory(memory));
    }

    /**
     * {@link #storeDecidingTurn}, driven by {@code caller}, with the booking the
     * record carries then replaced by {@code booking} when it is not
     * {@code "as decided"} — {@code null} writes a record as it was stored before
     * the booking existed.
     */
    private String storeDecidingTurn(IConversationMemoryStore store, CallerIdentity caller, String booking) throws Exception {
        var memory = new ConversationMemory(null, "agent-pc", 1, "user-pc");
        memory.setConversationState(ConversationState.READY);
        memory.setContinuationPolicy(POLICY);
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ACTIONS.key(), new ArrayList<>(List.of(IConversation.CONTINUE_CONVERSATION))));
        ConversationContinuations.recordBookingCaller(memory, caller);
        assertEquals(1, continuations.decide(memory, Environment.production));
        if (!"as decided".equals(booking)) {
            memory.getPendingContinuation().setBooking(booking);
        }
        return store.storeConversationMemorySnapshot(convertConversationMemory(memory));
    }

    /**
     * Loads the conversation and commits one more turn on it, as a say turn does.
     */
    private void storeNextTurn(IConversationMemoryStore store, String conversationId, boolean continues) throws Exception {
        IConversationMemory memory = convertConversationMemorySnapshot(store.loadConversationMemorySnapshot(conversationId));
        memory.setContinuationPolicy(POLICY);
        ((ConversationMemory) memory).startNextStep();
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ACTIONS.key(),
                new ArrayList<>(List.of(continues ? IConversation.CONTINUE_CONVERSATION : "done"))));
        continuations.decide(memory, Environment.production);
        ConversationMemorySnapshot snapshot = convertConversationMemory(memory);
        assertTrue(snapshot.getPersistedStepCount() >= 0, "the next turn takes the append path");
        store.storeConversationMemorySnapshot(snapshot);
    }

    private static PendingContinuation stored(IConversationMemoryStore store, String conversationId) throws Exception {
        return store.loadConversationMemorySnapshot(conversationId).getPendingContinuation();
    }

    /**
     * The sweep's query for one conversation, waiting for the index the store's
     * first sweep read starts building.
     */
    private static PendingContinuationCandidate awaitCandidate(IConversationMemoryStore store, String conversationId) throws Exception {
        long deadline = System.nanoTime() + 30_000_000_000L;
        while (System.nanoTime() < deadline) {
            PendingContinuationCandidate found = candidate(store, conversationId);
            if (found != null) {
                return found;
            }
            Thread.sleep(200);
        }
        return null;
    }

    /** The sweep's query for one conversation, once. */
    private static PendingContinuationCandidate candidate(IConversationMemoryStore store, String conversationId) throws Exception {
        return store.findPendingContinuations(System.currentTimeMillis() + 1, 10_000).stream()
                .filter(c -> conversationId.equals(c.conversationId())).findFirst().orElse(null);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("conversationStores")
    @DisplayName("the record is stored with the deciding turn, read back in full, and the next turn replaces or removes it")
    void recordRoundTrips(String backend, Supplier<IConversationMemoryStore> factory) throws Exception {
        IConversationMemoryStore store = factory.get();
        String id = storeDecidingTurn(store);

        PendingContinuation first = stored(store, id);
        assertNotNull(first, backend + ": the insert carries the record");
        assertEquals(1, first.getNumber());
        assertEquals(5, first.getMaxContinuations());
        assertEquals("carry on", first.getInput());
        assertEquals("production", first.getEnvironment());
        assertNotNull(first.getDecidedAt());
        assertNotNull(first.getDecisionId(), backend + ": the decision id round-trips");

        storeNextTurn(store, id, true);
        PendingContinuation second = stored(store, id);
        assertNotNull(second, backend + ": an appended turn that decides again replaces the record");
        assertEquals(1, second.getNumber(), "continuation 1 has not run yet, so the next decision is 1 again");
        assertNotNull(second.getDecisionId());
        assertNotEquals(first.getDecisionId(), second.getDecisionId(),
                backend + ": the stored record is the second decision, not the first one kept");

        storeNextTurn(store, id, false);
        assertNull(stored(store, id), backend + ": an appended turn that does not continue removes it");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("conversationStores")
    @DisplayName("the chain's booking round-trips through the loader, the sweep's query, the fence's read and a mark")
    void bookingRoundTrips(String backend, Supplier<IConversationMemoryStore> factory) throws Exception {
        IConversationMemoryStore store = factory.get();
        String admin = storeDecidingTurn(store, new CallerIdentity(null, "user-pc", null, Map.of(), true), "as decided");
        String person = storeDecidingTurn(store, new CallerIdentity(null, "user-pc", null, Map.of(), false), "as decided");
        String old = storeDecidingTurn(store, new CallerIdentity(null, "user-pc", null, Map.of(), true), null);

        assertEquals(PendingContinuation.BOOKING_ADMIN, stored(store, admin).getBooking(), backend + ": the loader reads the booking");
        assertEquals(PendingContinuation.BOOKING_PERSON, stored(store, person).getBooking(), backend);
        assertNull(stored(store, old).getBooking(), backend + ": a record without a booking reads back without one");

        PendingContinuationCandidate swept = awaitCandidate(store, admin);
        assertNotNull(swept, backend + ": the query lists the stored decision");
        assertEquals(PendingContinuation.BOOKING_ADMIN, swept.pending().getBooking(), backend + ": the sweep's query reads the booking");
        assertEquals(PendingContinuation.BOOKING_PERSON, candidate(store, person).pending().getBooking(), backend);
        assertNull(candidate(store, old).pending().getBooking(), backend);
        assertEquals(PendingContinuation.BOOKING_ADMIN, store.readPendingContinuation(admin).pending().getBooking(),
                backend + ": the fence's read reads the booking");
        assertNull(store.readPendingContinuation(old).pending().getBooking(), backend);

        assertTrue(store.markPendingContinuationHandled(admin, 1, swept.pending().getDecisionId()));
        assertEquals(PendingContinuation.BOOKING_ADMIN, store.readPendingContinuation(admin).pending().getBooking(),
                backend + ": marking the record handled keeps the booking");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("conversationStores")
    @DisplayName("the sweep's query lists an unhandled record; marking it takes it out, and only cancel or end removes it")
    void sweepQueryMarkAndClear(String backend, Supplier<IConversationMemoryStore> factory) throws Exception {
        IConversationMemoryStore store = factory.get();
        String id = storeDecidingTurn(store);

        PendingContinuationCandidate found = awaitCandidate(store, id);
        assertNotNull(found, backend + ": the query lists the stored decision");
        assertEquals("agent-pc", found.agentId());
        assertEquals("user-pc", found.userId());
        assertEquals(ConversationState.READY, found.state());
        assertEquals(1, found.pending().getNumber());
        assertEquals("carry on", found.pending().getInput());

        // Records decided after the cutoff are not read.
        assertTrue(store.findPendingContinuations(found.pending().getDecidedAt(), 10_000).stream()
                .noneMatch(c -> id.equals(c.conversationId())), backend + ": the cutoff is exclusive and honoured");

        String decision = found.pending().getDecisionId();
        assertNotNull(decision, backend + ": the query reads the decision id");
        assertFalse(store.markPendingContinuationHandled(id, 2, decision), backend + ": another number does not match");
        assertFalse(store.markPendingContinuationHandled(id, 1, "another-decision"),
                backend + ": another decision of the same number does not match");
        assertNotNull(candidate(store, id), backend + ": a mismatched mark leaves the record in the query");
        assertTrue(store.markPendingContinuationHandled(id, 1, decision), backend + ": the record names this decision");
        assertTrue(store.markPendingContinuationHandled(id, 1, decision), backend + ": a handled record still names it — what two sweeps see");
        assertNull(candidate(store, id), backend + ": a handled record is out of the query");
        PendingContinuation handled = stored(store, id);
        assertNotNull(handled, backend + ": marking keeps the record");
        assertNull(handled.getDecidedAt());
        assertEquals(decision, handled.getDecisionId(), backend + ": marking keeps the decision id");

        assertFalse(store.clearPendingContinuation(id, null, null), backend + ": removing a handled record reports nothing pending");
        assertNull(stored(store, id), backend + ": but removes it");
        assertFalse(store.markPendingContinuationHandled(id, 1, decision), backend + ": a removed record names nothing — what a cancel looks like");

        String other = storeDecidingTurn(store);
        String otherDecision = stored(store, other).getDecisionId();
        assertFalse(store.clearPendingContinuation(other, 3, otherDecision), backend + ": a guarded clear of another number removes nothing");
        assertFalse(store.clearPendingContinuation(other, 1, "another-decision"),
                backend + ": a guarded clear of another decision of the same number removes nothing");
        assertNotNull(stored(store, other));
        assertTrue(store.clearPendingContinuation(other, 1, otherDecision), backend + ": removing this unhandled decision reports it");
        assertNull(stored(store, other));

        String third = storeDecidingTurn(store);
        assertTrue(store.clearPendingContinuation(third, null, null), backend + ": an unguarded clear (end, cancel) removes and reports it");
        assertNull(stored(store, third));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("conversationStores")
    @DisplayName("the sweep's queue: a record stands at its decision time, a defer moves it back only from where it was read, a mark takes it out")
    void sweepQueueDefer(String backend, Supplier<IConversationMemoryStore> factory) throws Exception {
        IConversationMemoryStore store = factory.get();
        String id = storeDecidingTurn(store);
        Long revision = store.getRevision(id);

        PendingContinuationCandidate found = awaitCandidate(store, id);
        assertNotNull(found, backend + ": the query lists the stored decision");
        long sweepAt = found.pending().getSweepAt();
        assertEquals(found.pending().getDecidedAt(), sweepAt, backend + ": a stored decision stands at its decision time");
        String decision = found.pending().getDecisionId();

        long later = sweepAt + 3_600_000L;
        assertFalse(store.deferPendingContinuation(id, 1, decision, sweepAt - 1, later, 1),
                backend + ": a record no longer where the sweep read it is not moved");
        assertFalse(store.deferPendingContinuation(id, 1, "another-decision", sweepAt, later, 1),
                backend + ": another decision is not moved");
        assertTrue(store.deferPendingContinuation(id, 1, decision, sweepAt, later, 1), backend + ": moved back");
        assertEquals(revision, store.getRevision(id), backend + ": a defer does not move the revision");

        assertTrue(store.findPendingContinuations(later, 10_000).stream().noneMatch(c -> id.equals(c.conversationId())),
                backend + ": not due before its new place");
        PendingContinuationCandidate due = store.findPendingContinuations(later + 1, 10_000).stream()
                .filter(c -> id.equals(c.conversationId())).findFirst().orElse(null);
        assertNotNull(due, backend + ": due again at its new place");
        assertEquals(later, due.pending().getSweepAt());
        assertEquals(1, due.pending().getSweepAttempts(), backend + ": the attempts are read back");
        assertEquals(found.pending().getDecidedAt(), due.pending().getDecidedAt(), backend + ": the decision time stays");

        assertTrue(store.markPendingContinuationHandled(id, 1, decision));
        PendingContinuation handled = stored(store, id);
        assertNull(handled.getSweepAt(), backend + ": a mark removes the record's place in the queue");
        assertFalse(store.deferPendingContinuation(id, 1, decision, later, later + 1, 2), backend + ": a handled record is not moved");

        storeNextTurn(store, id, false);
        assertNull(stored(store, id), backend + ": the next turn commits over the deferred record");
    }

    @Test
    @DisplayName("postgres: a record whose sweepAt is not a number neither fails the sweep's index build nor hides the other records")
    void malformedQueuePlaceDoesNotBlockPostgresRecovery() throws Exception {
        var dataSource = PostgresTestBase.createDataSourceInstance();
        IConversationMemoryStore store = new PostgresConversationMemoryStore(dataSource, jsonSerialization);
        String malformed = storeDecidingTurn(store);
        String valid = storeDecidingTurn(store);
        try (Connection conn = dataSource.get().getConnection(); Statement statement = conn.createStatement()) {
            // Built anew over the malformed row: an index an earlier test left behind
            // would otherwise only be maintained, not built.
            statement.execute("DROP INDEX CONCURRENTLY IF EXISTS " + PostgresConversationMemoryStore.PENDING_CONTINUATION_INDEX);
            try (PreparedStatement update = conn.prepareStatement("UPDATE conversation_memories SET data = jsonb_set(data, "
                    + "'{pendingContinuation,sweepAt}', '\"not-a-number\"'::jsonb) WHERE id = ?::uuid")) {
                update.setString(1, malformed);
                assertEquals(1, update.executeUpdate());
            }
        }

        IConversationMemoryStore fresh = new PostgresConversationMemoryStore(dataSource, jsonSerialization);
        assertNotNull(awaitCandidate(fresh, valid), "the index is built and the valid decision is listed");
        assertNull(candidate(fresh, malformed), "the malformed record is out of the sweep's reach");

        // A write to the malformed row is not refused by the index either.
        assertTrue(fresh.clearPendingContinuation(malformed, null, null));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("conversationStores")
    @DisplayName("writing the same decision again keeps its place in the sweep's queue; a new decision gets its own")
    void rewriteKeepsTheQueuePlace(String backend, Supplier<IConversationMemoryStore> factory) throws Exception {
        IConversationMemoryStore store = factory.get();
        String id = storeDecidingTurn(store);
        PendingContinuation decided = stored(store, id);
        long sweepAt = decided.getSweepAt();

        // No move in between: the rewrite keeps the decision time.
        ConversationMemorySnapshot copy = store.loadConversationMemorySnapshot(id);
        assertTrue(store.storeConversationMemorySnapshotIfState(copy, ConversationState.READY));
        assertEquals(sweepAt, stored(store, id).getSweepAt(), backend);
        assertNull(stored(store, id).getSweepAttempts(), backend);

        // A copy loaded before a move and written after it (the move does not move the
        // revision, so the write is accepted) keeps the moved place.
        ConversationMemorySnapshot stale = store.loadConversationMemorySnapshot(id);
        long later = sweepAt + 3_600_000L;
        assertTrue(store.deferPendingContinuation(id, 1, decided.getDecisionId(), sweepAt, later, 2));
        assertTrue(store.storeConversationMemorySnapshotIfState(stale, ConversationState.READY));
        assertEquals(later, stored(store, id).getSweepAt(), backend + ": the rewrite did not put the old place back");
        assertEquals(2, stored(store, id).getSweepAttempts(), backend + ": nor the old attempts");

        // A new decision of the next turn starts at its own decision time.
        storeNextTurn(store, id, true);
        PendingContinuation next = stored(store, id);
        assertNotEquals(decided.getDecisionId(), next.getDecisionId(), backend);
        assertEquals(next.getDecidedAt(), next.getSweepAt(), backend + ": a new decision is not moved back");
        assertNull(next.getSweepAttempts(), backend);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("conversationStores")
    @DisplayName("a narrow update to the record moves neither the revision nor blocks the next turn's append")
    void narrowUpdatesDoNotConflictWithATurn(String backend, Supplier<IConversationMemoryStore> factory) throws Exception {
        IConversationMemoryStore store = factory.get();
        String id = storeDecidingTurn(store);
        Long revision = store.getRevision(id);

        assertTrue(store.markPendingContinuationHandled(id, 1, stored(store, id).getDecisionId()));
        assertEquals(revision, store.getRevision(id), backend + ": marking does not move the revision");

        storeNextTurn(store, id, false);
        assertNull(stored(store, id), backend + ": the turn committed over the marked record");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scheduleStores")
    @DisplayName("createScheduleIfAbsent writes a row once per id, whoever calls it")
    void createScheduleIfAbsent(String backend, Supplier<IScheduleStore> factory) throws Exception {
        IScheduleStore store = factory.get();
        String conversationId = UUID.randomUUID().toString();
        String id = ConversationContinuations.scheduleId(conversationId, 1, "decision-pc");

        assertTrue(store.createScheduleIfAbsent(schedule(id, conversationId)), backend + ": the first writer writes");
        assertFalse(store.createScheduleIfAbsent(schedule(id, conversationId)), backend + ": the second finds it");
        assertEquals(1, store.countPendingSchedulesByName(ConversationContinuations.scheduleName(conversationId)));
        assertEquals(id, store.readSchedule(id).getId());

        store.deleteSchedule(id);
        assertTrue(store.createScheduleIfAbsent(schedule(id, conversationId)), backend + ": a deleted id can be written again");
        try {
            store.createScheduleIfAbsent(new ScheduleConfiguration());
            fail(backend + ": a schedule without an id is refused");
        } catch (IllegalArgumentException expected) {
            // refused
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scheduleStores")
    @DisplayName("transitionDisabledSchedule moves only a row disabled for the expected reason, and never inserts")
    void transitionDisabledSchedule(String backend, Supplier<IScheduleStore> factory) throws Exception {
        IScheduleStore store = factory.get();
        String conversationId = UUID.randomUUID().toString();
        String id = ConversationContinuations.scheduleId(conversationId, 1, "decision-tr");

        assertFalse(store.transitionDisabledSchedule(id, ConversationContinuations.DISABLED_ARMING, null), backend + ": no row, no write");
        assertThrows(IResourceStore.ResourceNotFoundException.class, () -> store.readSchedule(id), backend + ": and nothing inserted");

        var arming = schedule(id, conversationId);
        arming.setEnabled(false);
        arming.setDisabledReason(ConversationContinuations.DISABLED_ARMING);
        assertTrue(store.createScheduleIfAbsent(arming));
        assertEquals(ConversationContinuations.DISABLED_ARMING, store.readSchedule(id).getDisabledReason(), backend + ": the reason is stored");
        assertFalse(store.transitionDisabledSchedule(id, ConversationContinuations.DISABLED_WITHDRAWN, null),
                backend + ": another expected reason does not match");
        assertFalse(store.readSchedule(id).isEnabled());

        assertTrue(store.transitionDisabledSchedule(id, ConversationContinuations.DISABLED_ARMING, null), backend + ": enabled");
        ScheduleConfiguration enabled = store.readSchedule(id);
        assertTrue(enabled.isEnabled());
        assertNull(enabled.getDisabledReason());
        assertNotNull(enabled.getNextFire(), backend + ": the next fire is kept");
        assertFalse(store.transitionDisabledSchedule(id, ConversationContinuations.DISABLED_ARMING, ConversationContinuations.DISABLED_WITHDRAWN),
                backend + ": an enabled row is never moved");
        assertTrue(store.readSchedule(id).isEnabled());
    }

    static Stream<Arguments> backends() {
        var conversations = conversationStores().toList();
        var schedules = scheduleStores().toList();
        return Stream.of(Arguments.of("mongo", conversations.get(0).get()[1], schedules.get(0).get()[1]),
                Arguments.of("postgres", conversations.get(1).get()[1], schedules.get(1).get()[1]));
    }

    private static final Duration LEASE = Duration.ofMinutes(5);

    /** Whether the poller would pick the row up and could claim it. */
    private static boolean fireable(IScheduleStore store, String scheduleId) throws Exception {
        Instant later = Instant.now().plusSeconds(60);
        boolean due = store.findDueSchedules(later, LEASE, 5).stream().anyMatch(s -> scheduleId.equals(s.getId()));
        return due || store.tryClaim(scheduleId, "node-test", later, LEASE).isPresent();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("backends")
    @DisplayName("a cancel before the recovery inserts its row: the row never fires, even when its compensating delete fails")
    void cancelBeforeRecoveryInsertNeverFires(String backend, Supplier<IConversationMemoryStore> conversationFactory,
                                              Supplier<IScheduleStore> scheduleFactory)
            throws Exception {
        IConversationMemoryStore memoryStore = conversationFactory.get();
        IScheduleStore schedules = spy(scheduleFactory.get());
        doThrow(new IResourceStore.ResourceStoreException("down")).when(schedules).deleteSchedule(anyString());
        var continuations = new ConversationContinuations(schedules, memoryStore, new SimpleMeterRegistry());
        String id = storeDecidingTurn(memoryStore);
        // The sweep reads the record ...
        PendingContinuationCandidate stale = awaitCandidate(memoryStore, id);
        assertNotNull(stale, backend);
        String rowId = ConversationContinuations.scheduleId(id, 1, stale.pending().getDecisionId());

        // ... the user cancels before the sweep writes ...
        assertNotEquals(ConversationContinuations.WITHDRAWAL_FAILED, continuationsOver(scheduleFactory.get(), memoryStore).disarm(id),
                backend);
        // ... and the sweep goes on with what it read; its compensating delete fails.
        assertEquals(ConversationContinuations.Recovery.SUPERSEDED, continuations.recover(stale), backend);

        assertEquals(ConversationContinuations.DISABLED_ABANDONED, schedules.readSchedule(rowId).getDisabledReason(),
                backend + ": the row the failed delete left behind was taken back first, from the arming reason");
        assertFalse(fireable(schedules, rowId), backend + ": the poller neither selects nor claims it");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("backends")
    @DisplayName("a cancel between the recovery's check and its enable: the row never fires, even when the cancel's delete fails")
    void cancelBetweenCheckAndEnableNeverFires(String backend, Supplier<IConversationMemoryStore> conversationFactory,
                                               Supplier<IScheduleStore> scheduleFactory)
            throws Exception {
        IConversationMemoryStore realMemory = conversationFactory.get();
        IScheduleStore realSchedules = scheduleFactory.get();
        IScheduleStore cancelSchedules = spy(realSchedules);
        doThrow(new IResourceStore.ResourceStoreException("down")).when(cancelSchedules).deleteSchedule(anyString());
        var cancelling = new ConversationContinuations(cancelSchedules, realMemory, new SimpleMeterRegistry());
        String id = storeDecidingTurn(realMemory);
        PendingContinuationCandidate candidate = awaitCandidate(realMemory, id);
        assertNotNull(candidate, backend);
        String rowId = ConversationContinuations.scheduleId(id, 1, candidate.pending().getDecisionId());

        // The recovery reads the record (still there), then the cancel runs in full
        // before the recovery enables its row.
        IConversationMemoryStore sweepMemory = spy(realMemory);
        doAnswer(inv -> {
            Object stillThere = inv.callRealMethod();
            cancelling.disarm(id);
            return stillThere;
        }).when(sweepMemory).readPendingContinuation(id);
        // The recovery's own compensating delete fails too: only the fence can stop it.
        IScheduleStore sweepSchedules = spy(realSchedules);
        doThrow(new IResourceStore.ResourceStoreException("down")).when(sweepSchedules).deleteSchedule(anyString());
        var recovering = new ConversationContinuations(sweepSchedules, sweepMemory, new SimpleMeterRegistry());

        ConversationContinuations.Recovery outcome = null;
        try {
            outcome = recovering.recover(candidate);
        } catch (IResourceStore.ResourceStoreException e) {
            // asserted below: what matters first is whether the row can fire
        }
        assertFalse(fireable(realSchedules, rowId), backend + ": the poller neither selects nor claims it");
        assertEquals(ConversationContinuations.Recovery.SUPERSEDED, outcome, backend);
        assertEquals(ConversationContinuations.DISABLED_WITHDRAWN, realSchedules.readSchedule(rowId).getDisabledReason(),
                backend + ": the cancel fenced the row before it removed the record");
        assertNull(stored(realMemory, id), backend + ": and the record is gone");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("backends")
    @DisplayName("a recovery that stopped after its insert leaves a disabled row, which the next sweep enables")
    void interruptedRecoveryIsFinishedByTheNextSweep(String backend, Supplier<IConversationMemoryStore> conversationFactory,
                                                     Supplier<IScheduleStore> scheduleFactory)
            throws Exception {
        IConversationMemoryStore memoryStore = conversationFactory.get();
        IScheduleStore schedules = spy(scheduleFactory.get());
        doThrow(new IResourceStore.ResourceStoreException("node stopped")).doCallRealMethod().when(schedules)
                .transitionDisabledSchedule(anyString(), any(), any());
        var continuations = new ConversationContinuations(schedules, memoryStore, new SimpleMeterRegistry());
        String id = storeDecidingTurn(memoryStore);
        PendingContinuationCandidate candidate = awaitCandidate(memoryStore, id);
        assertNotNull(candidate, backend);
        String rowId = ConversationContinuations.scheduleId(id, 1, candidate.pending().getDecisionId());

        assertThrows(IResourceStore.ResourceStoreException.class, () -> continuations.recover(candidate));
        assertFalse(fireable(schedules, rowId), backend + ": nothing fires before the decision was confirmed");

        PendingContinuationCandidate again = awaitCandidate(memoryStore, id);
        assertNotNull(again, backend + ": the record is still unhandled");
        assertEquals(ConversationContinuations.Recovery.RECOVERED, continuations.recover(again), backend);
        assertTrue(fireable(schedules, rowId), backend + ": the recovered continuation is due");
        assertNull(candidate(memoryStore, id), backend + ": and its record handled");
    }

    // --- what a cancel leaves behind (#1580)

    private static final String CONVERSATION_MESSAGE = "the schedule's own message";

    private ConversationContinuations continuationsOver(IScheduleStore schedules, IConversationMemoryStore memoryStore) {
        return new ConversationContinuations(schedules, memoryStore, new SimpleMeterRegistry());
    }

    /**
     * Fires the row through the production handler, as the executor does with a
     * claimed one.
     *
     * @return whether the fire got as far as starting a turn
     */
    private boolean fireStartsATurn(IConversationMemoryStore memoryStore, IScheduleStore schedules, ScheduleConfiguration row) throws Exception {
        IConversationService service = mock(IConversationService.class);
        var handler = new ContinuationFireHandler(service, memoryStore, continuationsOver(schedules, memoryStore));
        var started = new boolean[1];
        doAnswer(inv -> started[0] = true).when(service).say(any(), any(), any(), any(), any(), anyBoolean(), any());
        handler.fire(row.getMetadata(), row.getId(), row.getUserId(), CONVERSATION_MESSAGE, Duration.ofMillis(100));
        return started[0];
    }

    /**
     * Commits a turn that decides to continue, and returns it as the node still
     * holds it.
     */
    private ConversationMemory decidingTurnInFlight(IConversationMemoryStore store, String conversationId) throws Exception {
        var memory = (ConversationMemory) convertConversationMemorySnapshot(store.loadConversationMemorySnapshot(conversationId));
        memory.setContinuationPolicy(POLICY);
        memory.startNextStep();
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ACTIONS.key(), new ArrayList<>(List.of(IConversation.CONTINUE_CONVERSATION))));
        continuations.decide(memory, Environment.production);
        assertNotNull(memory.getPendingContinuation());
        return memory;
    }

    /** The document as a node that does not know the field would leave it. */
    private static void dropWithdrawal(String backend, String conversationId) throws Exception {
        if ("mongo".equals(backend)) {
            getDatabase().getCollection("conversationmemories").updateOne(new Document("_id", new ObjectId(conversationId)),
                    new Document("$unset", new Document("continuationWithdrawal", "")));
            return;
        }
        try (Connection conn = PostgresTestBase.createDataSourceInstance().get().getConnection();
                PreparedStatement update = conn
                        .prepareStatement("UPDATE conversation_memories SET data = data - 'continuationWithdrawal' WHERE id = ?::uuid")) {
            update.setString(1, conversationId);
            assertEquals(1, update.executeUpdate());
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("backends")
    @DisplayName("a full write of a copy loaded before the cancel succeeds, and does not bring the withdrawn decision back")
    void staleFullWriteKeepsTheWithdrawal(String backend, Supplier<IConversationMemoryStore> conversationFactory,
                                          Supplier<IScheduleStore> scheduleFactory)
            throws Exception {
        IConversationMemoryStore store = conversationFactory.get();
        String id = storeDecidingTurn(store);
        ConversationMemorySnapshot staleIfState = store.loadConversationMemorySnapshot(id);
        ConversationMemorySnapshot staleFull = store.loadConversationMemorySnapshot(id);
        assertNotNull(staleFull.getPendingContinuation());
        Long revision = store.getRevision(id);

        assertEquals(1, continuationsOver(scheduleFactory.get(), store).disarm(id), backend);
        assertEquals(revision, store.getRevision(id), backend + ": a cancel moves no revision, so a turn in flight still commits");
        ContinuationWithdrawal withdrawn = store.readContinuationWithdrawal(id);
        assertNotNull(withdrawn, backend);

        assertTrue(store.storeConversationMemorySnapshotIfState(staleIfState, ConversationState.READY), backend + ": the write goes through");
        assertNull(stored(store, id), backend + ": without the withdrawn decision");
        assertEquals(withdrawn, store.readContinuationWithdrawal(id), backend + ": and the withdrawal stays");

        String other = storeDecidingTurn(store);
        ConversationMemorySnapshot full = store.loadConversationMemorySnapshot(other);
        assertEquals(1, continuationsOver(scheduleFactory.get(), store).disarm(other), backend);
        store.storeConversationMemorySnapshot(full);
        assertNull(stored(store, other), backend + ": the same for the replace guarded by the revision");
        assertNotNull(store.readContinuationWithdrawal(other), backend);
        assertEquals(withdrawn, store.loadConversationMemorySnapshot(id).getContinuationWithdrawal(), backend + ": the loader reads it too");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("backends")
    @DisplayName("a cancel on another node during a turn: the turn commits, its decision does not, and its arm leaves no row")
    void cancelDuringATurnOnAnotherNode(String backend, Supplier<IConversationMemoryStore> conversationFactory,
                                        Supplier<IScheduleStore> scheduleFactory)
            throws Exception {
        IConversationMemoryStore store = conversationFactory.get();
        IScheduleStore schedules = scheduleFactory.get();
        String id = storeDecidingTurn(store);
        ConversationMemory turn = decidingTurnInFlight(store, id);

        continuationsOver(schedules, store).disarm(id);
        store.storeConversationMemorySnapshot(convertConversationMemory(turn));

        ConversationMemorySnapshot committed = store.loadConversationMemorySnapshot(id);
        assertEquals(2, committed.getConversationSteps().size(), backend + ": the turn is stored");
        assertNull(committed.getPendingContinuation(), backend + ": without the decision the cancel withdrew");
        assertFalse(continuationsOver(schedules, store).armIfDecided(id, turn, Environment.production), backend);
        assertEquals(0, schedules.countPendingSchedulesByName(ConversationContinuations.scheduleName(id)), backend + ": no row is left");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("backends")
    @DisplayName("a turn admitted before a cancel and started after it: its decision is stored and armed; a cancel after its start outdates it")
    void turnQueuedAcrossACancel(String backend, Supplier<IConversationMemoryStore> conversationFactory,
                                 Supplier<IScheduleStore> scheduleFactory)
            throws Exception {
        IConversationMemoryStore store = conversationFactory.get();
        IScheduleStore schedules = scheduleFactory.get();
        for (boolean cancelledAgain : new boolean[]{false, true}) {
            String id = storeDecidingTurn(store);
            assertNull(store.getStateAndRevision(id).withdrawal(), backend);
            var queued = (ConversationMemory) convertConversationMemorySnapshot(store.loadConversationMemorySnapshot(id));
            continuationsOver(schedules, store).disarm(id);

            var atStart = store.getStateAndRevision(id);
            assertEquals(queued.getRevision(), atStart.revision(), backend + ": nothing makes the turn reload");
            assertEquals(store.readContinuationWithdrawal(id), atStart.withdrawal(), backend);
            refreshContinuationWithdrawal(queued, atStart.withdrawal());
            assertNull(queued.getPendingContinuation(), backend + ": the withdrawn decision it was loaded with is gone");
            queued.setContinuationPolicy(POLICY);
            queued.startNextStep();
            queued.getCurrentStep().storeData(
                    new Data<>(MemoryKeys.ACTIONS.key(), new ArrayList<>(List.of(IConversation.CONTINUE_CONVERSATION))));
            continuations.decide(queued, Environment.production);
            if (cancelledAgain) {
                continuationsOver(schedules, store).disarm(id);
            }
            store.storeConversationMemorySnapshot(convertConversationMemory(queued));

            PendingContinuation committed = store.loadConversationMemorySnapshot(id).getPendingContinuation();
            assertEquals(cancelledAgain, committed == null, backend + ": stored unless cancelled while it ran");
            assertEquals(!cancelledAgain, continuationsOver(schedules, store).armIfDecided(id, queued, Environment.production), backend);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("backends")
    @DisplayName("a decision taken after the cancel is stored, recovered and fired")
    void decisionAfterTheCancelRuns(String backend, Supplier<IConversationMemoryStore> conversationFactory,
                                    Supplier<IScheduleStore> scheduleFactory)
            throws Exception {
        IConversationMemoryStore store = conversationFactory.get();
        IScheduleStore schedules = scheduleFactory.get();
        String id = storeDecidingTurn(store);
        continuationsOver(schedules, store).disarm(id);

        storeNextTurn(store, id, true);
        PendingContinuation next = stored(store, id);
        assertNotNull(next, backend + ": the new decision is not covered by the old cancel");
        assertEquals(store.readContinuationWithdrawal(id).epoch(), next.getEpoch(), backend);
        PendingContinuationCandidate candidate = awaitCandidate(store, id);
        assertNotNull(candidate, backend);
        assertEquals(ConversationContinuations.Recovery.RECOVERED, continuationsOver(schedules, store).recover(candidate), backend);
        ScheduleConfiguration row = schedules.readSchedule(ConversationContinuations.scheduleId(id, 1, next.getDecisionId()));
        assertTrue(fireStartsATurn(store, schedules, row), backend + ": and its fire runs");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("backends")
    @DisplayName("a row that outlived the cancel, because its delete failed, is refused at fire time")
    void survivingRowIsRefusedAtFireTime(String backend, Supplier<IConversationMemoryStore> conversationFactory,
                                         Supplier<IScheduleStore> scheduleFactory)
            throws Exception {
        IConversationMemoryStore store = conversationFactory.get();
        IScheduleStore schedules = spy(scheduleFactory.get());
        doThrow(new IResourceStore.ResourceStoreException("down")).when(schedules).deleteSchedule(anyString());
        String id = storeDecidingTurn(store);
        assertEquals(ConversationContinuations.Recovery.RECOVERED, continuationsOver(schedules, store).recover(awaitCandidate(store, id)));
        ScheduleConfiguration row = schedules
                .readSchedule(ConversationContinuations.scheduleId(id, 1, stored(store, id).getDecisionId()));

        assertEquals(ConversationContinuations.WITHDRAWAL_FAILED, continuationsOver(schedules, store).disarm(id), backend);

        assertTrue(schedules.readSchedule(row.getId()).isEnabled(), backend + ": the row is still there and enabled");
        assertFalse(fireStartsATurn(store, schedules, row), backend + ": but its fire starts no turn");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("backends")
    @DisplayName("two recoveries and a cancel in between: the row the second one wrote after the cancel's delete does not run")
    void rowWrittenAfterTheCancelIsTakenBack(String backend, Supplier<IConversationMemoryStore> conversationFactory,
                                             Supplier<IScheduleStore> scheduleFactory)
            throws Exception {
        IConversationMemoryStore store = conversationFactory.get();
        IScheduleStore real = scheduleFactory.get();
        String id = storeDecidingTurn(store);
        PendingContinuationCandidate candidate = awaitCandidate(store, id);
        assertNotNull(candidate, backend);
        String rowId = ConversationContinuations.scheduleId(id, 1, candidate.pending().getDecisionId());
        IScheduleStore racing = spy(real);
        doThrow(new IResourceStore.ResourceStoreException("down")).when(racing).deleteSchedule(anyString());
        doAnswer(inv -> {
            // Just before this recovery enables its row: the cancel runs in full, its
            // delete
            // included, and a second recovery that read the record earlier writes the row
            // anew.
            ScheduleConfiguration arming = real.readSchedule(rowId);
            continuationsOver(real, store).disarm(id);
            assertTrue(real.createScheduleIfAbsent(arming), "the cancel deleted the row");
            return inv.callRealMethod();
        }).when(racing).transitionDisabledSchedule(rowId, ConversationContinuations.DISABLED_ARMING, null);

        assertEquals(ConversationContinuations.Recovery.SUPERSEDED, continuationsOver(racing, store).recover(candidate), backend);

        // Taking it back failed too, so the row stands enabled: the fire has the last
        // word.
        assertTrue(real.readSchedule(rowId).isEnabled(), backend);
        assertFalse(fireStartsATurn(store, real, real.readSchedule(rowId)), backend + ": a withdrawn continuation never runs");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("backends")
    @DisplayName("a record and a row written before the epoch existed run as before, until a cancel names them")
    void recordsWithoutAnEpoch(String backend, Supplier<IConversationMemoryStore> conversationFactory,
                               Supplier<IScheduleStore> scheduleFactory)
            throws Exception {
        IConversationMemoryStore store = conversationFactory.get();
        IScheduleStore schedules = spy(scheduleFactory.get());
        String id = storeDecidingTurn(store);
        // An earlier cancel of this conversation does not reach decisions it cannot
        // name.
        continuationsOver(schedules, store).disarm(id);
        ConversationMemory turn = decidingTurnInFlight(store, id);
        turn.getPendingContinuation().setEpoch(null);
        store.storeConversationMemorySnapshot(convertConversationMemory(turn));
        PendingContinuation old = stored(store, id);
        assertNotNull(old, backend);
        assertNull(old.getEpoch(), backend);
        // As 6.7 armed: a random id and neither a decision nor an epoch in the
        // metadata.
        ScheduleConfiguration row = schedule(UUID.randomUUID().toString(), id);
        assertTrue(schedules.createScheduleIfAbsent(row));
        assertTrue(fireStartsATurn(store, schedules, row), backend + ": not withdrawn, so it runs");
        ConversationMemorySnapshot stale = store.loadConversationMemorySnapshot(id);

        doThrow(new IResourceStore.ResourceStoreException("down")).when(schedules).deleteSchedule(anyString());
        continuationsOver(schedules, store).disarm(id);

        assertFalse(fireStartsATurn(store, schedules, row), backend + ": the cancel named the row");
        assertTrue(store.storeConversationMemorySnapshotIfState(stale, ConversationState.READY), backend);
        assertNull(stored(store, id), backend + ": and the decision, which a stale write does not bring back");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("backends")
    @DisplayName("an older node dropped the withdrawal from the document: the next cancel still covers a decision of a higher epoch")
    void epochGrowsAfterTheFieldWasDropped(String backend, Supplier<IConversationMemoryStore> conversationFactory,
                                           Supplier<IScheduleStore> scheduleFactory)
            throws Exception {
        IConversationMemoryStore store = conversationFactory.get();
        IScheduleStore schedules = scheduleFactory.get();
        String id = storeDecidingTurn(store);
        long ahead = System.currentTimeMillis() + 3_600_000L;
        store.withdrawContinuations(id, ahead, List.of());
        storeNextTurn(store, id, true);
        assertEquals(ahead, stored(store, id).getEpoch(), backend);
        dropWithdrawal(backend, id);
        assertNull(store.readContinuationWithdrawal(id), backend);
        ConversationMemorySnapshot stale = store.loadConversationMemorySnapshot(id);

        assertEquals(1, continuationsOver(schedules, store).disarm(id), backend);

        assertTrue(store.readContinuationWithdrawal(id).epoch() > ahead, backend);
        assertTrue(store.storeConversationMemorySnapshotIfState(stale, ConversationState.READY));
        assertNull(stored(store, id), backend);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("conversationStores")
    @DisplayName("withdrawing one decision leaves a newer one and the epoch alone, and remembers only the latest")
    void singleDecisionWithdrawal(String backend, Supplier<IConversationMemoryStore> factory) throws Exception {
        IConversationMemoryStore store = factory.get();
        String id = storeDecidingTurn(store);
        ConversationMemorySnapshot stale = store.loadConversationMemorySnapshot(id);
        String first = stored(store, id).getDecisionId();

        assertFalse(store.withdrawContinuation(id, 1, "$another", "row"), backend + ": the record names another decision");
        assertNotNull(stored(store, id), backend);
        assertEquals(0, store.readContinuationWithdrawal(id).epoch(), backend + ": the epoch stays");
        assertEquals(List.of("$another"), store.readContinuationWithdrawal(id).withdrawn(), backend);
        assertTrue(store.withdrawContinuation(id, 1, first, "row"), backend);
        assertNull(stored(store, id), backend);
        assertTrue(store.storeConversationMemorySnapshotIfState(stale, ConversationState.READY), backend);
        assertNull(stored(store, id), backend + ": a stale write does not bring it back");

        for (int i = 0; i < ContinuationWithdrawal.MAX_WITHDRAWN + 8; i++) {
            store.withdrawContinuation(id, 1, null, "row-" + i);
        }
        List<String> latest = store.readContinuationWithdrawal(id).withdrawn();
        assertEquals(ContinuationWithdrawal.MAX_WITHDRAWN, latest.size(), backend + ": bounded");
        assertEquals("row-" + (ContinuationWithdrawal.MAX_WITHDRAWN + 7), latest.getLast(), backend);
        assertFalse(latest.contains(first), backend);

        assertFalse(store.withdrawContinuations("not-an-id", 1, List.of()), backend);
        assertNull(store.readContinuationWithdrawal("not-an-id"), backend);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("backends")
    @DisplayName("a turn that decides and arms a job while a cancel is still deleting rows keeps that job's schedule")
    void cancelDeletesOnlyWhatItWithdrew(String backend, Supplier<IConversationMemoryStore> conversationFactory,
                                         Supplier<IScheduleStore> scheduleFactory)
            throws Exception {
        IConversationMemoryStore store = conversationFactory.get();
        IScheduleStore schedules = scheduleFactory.get();
        String id = storeDecidingTurn(store);
        assertEquals(ConversationContinuations.Recovery.RECOVERED, continuationsOver(schedules, store).recover(awaitCandidate(store, id)));
        String withdrawnRow = ConversationContinuations.scheduleId(id, 1, stored(store, id).getDecisionId());

        // Right after the cancel stored its epoch, a queued user turn takes it, commits
        // and arms a new job.
        var successor = new AtomicReference<String>();
        IConversationMemoryStore racing = spy(store);
        doAnswer(inv -> {
            Object recordCleared = inv.callRealMethod();
            ConversationMemory next = decidingTurnInFlight(store, id);
            PendingContinuation decided = next.getPendingContinuation();
            store.storeConversationMemorySnapshot(convertConversationMemory(next));
            assertTrue(continuationsOver(schedules, store).armIfDecided(id, next, Environment.production), backend);
            successor.set(ConversationContinuations.scheduleId(id, decided.getNumber(), decided.getDecisionId()));
            return recordCleared;
        }).when(racing).withdrawContinuations(eq(id), anyLong(), any());

        assertEquals(1, continuationsOver(schedules, racing).disarm(id), backend + ": the new job is not counted as cancelled");

        assertNotNull(successor.get(), backend + ": the turn ran inside the cancel");
        assertThrows(IResourceStore.ResourceNotFoundException.class, () -> schedules.readSchedule(withdrawnRow), backend);
        ScheduleConfiguration row = schedules.readSchedule(successor.get());
        assertTrue(row.isEnabled(), backend);
        assertTrue(fireStartsATurn(store, schedules, row), backend + ": and its fire runs");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("backends")
    @DisplayName("a cancel removes the rows written before the epoch existed, spent and undeploy-disabled ones included")
    void cancelRemovesRowsWithoutAnEpoch(String backend, Supplier<IConversationMemoryStore> conversationFactory,
                                         Supplier<IScheduleStore> scheduleFactory)
            throws Exception {
        IConversationMemoryStore store = conversationFactory.get();
        IScheduleStore schedules = scheduleFactory.get();
        String id = storeDecidingTurn(store);
        ScheduleConfiguration pending = schedule(UUID.randomUUID().toString(), id);
        ScheduleConfiguration spent = schedule(UUID.randomUUID().toString(), id);
        spent.setEnabled(false);
        spent.setNextFire(null);
        ScheduleConfiguration undeployed = schedule(UUID.randomUUID().toString(), id);
        undeployed.setEnabled(false);
        undeployed.setDisabledReason(ScheduleConfiguration.DISABLED_BY_UNDEPLOY);
        for (ScheduleConfiguration row : List.of(pending, spent, undeployed)) {
            assertTrue(schedules.createScheduleIfAbsent(row));
        }

        continuationsOver(schedules, store).disarm(id);

        assertEquals(List.of(), schedules.readSchedulesByName(ConversationContinuations.scheduleName(id), 100), backend);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("backends")
    @DisplayName("cancel removes rows without an epoch beyond the first page too")
    void cancelRemovesMoreRowsWithoutAnEpochThanOnePage(String backend, Supplier<IConversationMemoryStore> conversationFactory,
                                                        Supplier<IScheduleStore> scheduleFactory)
            throws Exception {
        IConversationMemoryStore store = conversationFactory.get();
        IScheduleStore schedules = scheduleFactory.get();
        String id = storeDecidingTurn(store);
        for (int i = 0; i < 105; i++) {
            assertTrue(schedules.createScheduleIfAbsent(schedule(UUID.randomUUID().toString(), id)));
        }

        assertNotEquals(ConversationContinuations.WITHDRAWAL_FAILED, continuationsOver(schedules, store).disarm(id), backend);

        assertEquals(List.of(), schedules.readSchedulesByName(ConversationContinuations.scheduleName(id), 1000), backend);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("backends")
    @DisplayName("the end of a conversation removes every row, one of the current epoch included")
    void endRemovesEveryRow(String backend, Supplier<IConversationMemoryStore> conversationFactory,
                            Supplier<IScheduleStore> scheduleFactory)
            throws Exception {
        IConversationMemoryStore store = conversationFactory.get();
        IScheduleStore schedules = scheduleFactory.get();
        String id = storeDecidingTurn(store);
        continuationsOver(schedules, store).disarm(id);
        // A row no withdrawal written so far covers: armed after the cancel.
        ScheduleConfiguration row = schedule(UUID.randomUUID().toString(), id);
        row.getMetadata().put(ConversationContinuations.METADATA_EPOCH_KEY, Long.MAX_VALUE);
        assertTrue(schedules.createScheduleIfAbsent(row));

        assertNotEquals(ConversationContinuations.WITHDRAWAL_FAILED, continuationsOver(schedules, store).disarmEnded(id), backend);

        assertEquals(List.of(), schedules.readSchedulesByName(ConversationContinuations.scheduleName(id), 100), backend);
    }

    private static ScheduleConfiguration schedule(String id, String conversationId) {
        Instant now = Instant.now();
        var schedule = new ScheduleConfiguration();
        schedule.setId(id);
        schedule.setName(ConversationContinuations.scheduleName(conversationId));
        schedule.setAgentId("agent-pc");
        schedule.setUserId("user-pc");
        schedule.setMessage("");
        schedule.setOneTimeAt(now.toString());
        schedule.setNextFire(now);
        schedule.setEnabled(true);
        schedule.setMetadata(ConversationContinuations.metadata(conversationId, 1, 5));
        return schedule;
    }
}
