/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.continuation;

import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryEnvironment;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryEnvironment.Readers;
import ai.labs.eddi.engine.lifecycle.IConversation;
import ai.labs.eddi.engine.memory.DiscussionAudience;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.ConversationMemoryUtilities;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.memory.descriptor.model.ConversationDescriptor;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ContinuationWithdrawal;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.memory.model.PendingContinuation;
import ai.labs.eddi.engine.memory.model.PendingContinuationCandidate;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.engine.security.CallerIdentity;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.CallerTokenChainPolicy;
import ai.labs.eddi.engine.userevents.UserEvent;
import ai.labs.eddi.engine.userevents.UserEventAudience;
import ai.labs.eddi.engine.userevents.UserEventPublisher;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import java.util.EnumSet;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class ConversationContinuationsTest {

    private static final String CONVERSATION_ID = "0123456789abcdef89abcdef";
    private static final Instant NOW = Instant.parse("2026-10-24T10:00:00Z");

    private IScheduleStore scheduleStore;
    private SimpleMeterRegistry meters;
    private ConversationContinuations continuations;

    @BeforeEach
    void setUp() {
        scheduleStore = mock(IScheduleStore.class);
        try {
            // Both real stores answer true when they wrote the row.
            doReturn(true).when(scheduleStore).createScheduleIfAbsent(any());
        } catch (IResourceStore.ResourceStoreException e) {
            throw new IllegalStateException(e);
        }
        meters = new SimpleMeterRegistry();
        continuations = new ConversationContinuations(scheduleStore, meters, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    /** A settled turn on the current step that emitted the given actions. */
    private static ConversationMemory memoryWith(ContinuationPolicy policy, String... actions) {
        return memoryOf("user-1", policy, actions);
    }

    /** {@link #memoryWith} in a conversation {@code owner} owns. */
    private static ConversationMemory memoryOf(String owner, ContinuationPolicy policy, String... actions) {
        var memory = new ConversationMemory(CONVERSATION_ID, "agent-1", 1, owner);
        memory.setContinuationPolicy(policy);
        memory.setConversationState(ConversationState.READY);
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ACTIONS.key(), new ArrayList<>(List.of(actions))));
        return memory;
    }

    /**
     * Appends {@code count} earlier steps, each marked as a continuation that ran.
     */
    private static void ranBefore(ConversationMemory memory, int count) {
        // The current step becomes history; a fresh current step keeps the actions.
        var actions = memory.getCurrentStep().getLatestData(MemoryKeys.ACTIONS);
        for (int i = 1; i <= count; i++) {
            memory.getCurrentStep().storeData(new Data<>(ConversationContinuations.STEP_NUMBER, i));
            memory.startNextStep();
        }
        if (actions != null) {
            memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ACTIONS.key(), actions.getResult()));
        }
    }

    private double refused(String reason) {
        var counter = meters.find(ConversationContinuations.METRIC_REFUSED).tag("reason", reason).counter();
        return counter == null ? 0 : counter.count();
    }

    private static Object stepValue(IConversationMemory memory, String key) {
        var data = memory.getCurrentStep().getData(key);
        return data == null ? null : data.getResult();
    }

    @Nested
    @DisplayName("decide — before the turn is persisted")
    class Decide {

        @Test
        @DisplayName("a turn that did not ask to continue decides nothing and records nothing")
        void notRequested() {
            var memory = memoryWith(new ContinuationPolicy(5, ""), "greet");

            assertNull(continuations.decide(memory));
            assertNull(stepValue(memory, ConversationContinuations.STEP_NEXT));
            assertNull(stepValue(memory, ConversationContinuations.STEP_REFUSED));
        }

        @Test
        @DisplayName("default off: maxContinuations unset ignores the action, with the reason on the step and a refused count")
        void defaultOff() {
            var memory = memoryWith(ContinuationPolicy.OFF, IConversation.CONTINUE_CONVERSATION);

            assertNull(continuations.decide(memory));
            assertEquals(ConversationContinuations.REASON_DISABLED, stepValue(memory, ConversationContinuations.STEP_REFUSED));
            assertNull(stepValue(memory, ConversationContinuations.STEP_NEXT));
            assertEquals(1.0, refused(ConversationContinuations.REASON_DISABLED));
        }

        @Test
        @DisplayName("the first continuation is number 1")
        void firstContinuation() {
            var memory = memoryWith(new ContinuationPolicy(3, ""), IConversation.CONTINUE_CONVERSATION);

            assertEquals(1, continuations.decide(memory));
            assertEquals(1, stepValue(memory, ConversationContinuations.STEP_NEXT));
        }

        @Test
        @DisplayName("maxContinuations bounds the conversation: the last allowed one is scheduled, the next is refused")
        void boundIsInclusive() {
            var belowLimit = memoryWith(new ContinuationPolicy(3, ""), IConversation.CONTINUE_CONVERSATION);
            ranBefore(belowLimit, 2);
            assertEquals(3, continuations.decide(belowLimit), "two ran, the third of three may still be scheduled");

            var atLimit = memoryWith(new ContinuationPolicy(3, ""), IConversation.CONTINUE_CONVERSATION);
            ranBefore(atLimit, 3);
            assertNull(continuations.decide(atLimit), "three of three ran: no fourth");
            assertEquals(ConversationContinuations.REASON_LIMIT, stepValue(atLimit, ConversationContinuations.STEP_REFUSED));
            assertEquals(1.0, refused(ConversationContinuations.REASON_LIMIT));
        }

        @Test
        @DisplayName("the count is the conversation's, across user turns in between")
        void countsAcrossTheConversation() {
            var memory = memoryWith(new ContinuationPolicy(2, ""), IConversation.CONTINUE_CONVERSATION);
            memory.getCurrentStep().storeData(new Data<>(ConversationContinuations.STEP_NUMBER, 1));
            memory.startNextStep(); // a user turn: no marker
            memory.startNextStep();
            memory.getCurrentStep().storeData(new Data<>(ConversationContinuations.STEP_NUMBER, 2));
            memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ACTIONS.key(), List.of(IConversation.CONTINUE_CONVERSATION)));

            assertEquals(2, ConversationContinuations.usedContinuations(memory));
            assertNull(continuations.decide(memory));
        }

        @Test
        @DisplayName("a continuation runs withheld when the newest step that asked for its number did, and when no step is known to have asked")
        void newestAskingStepDecidesTheWithholding() {
            for (boolean newestWithheld : new boolean[]{true, false}) {
                // The first one never ran (cancelled), so the number was asked for again.
                var memory = memoryWith(new ContinuationPolicy(3, ""), IConversation.CONTINUE_CONVERSATION);
                memory.getCurrentStep().storeData(new Data<>(ConversationContinuations.STEP_NEXT, 1));
                CallerTokenChainPolicy.recordWithheld(memory, !newestWithheld);
                memory.startNextStep();
                memory.getCurrentStep().storeData(new Data<>(ConversationContinuations.STEP_NEXT, 1));
                CallerTokenChainPolicy.recordWithheld(memory, newestWithheld);
                memory.startNextStep(); // the step the continuation runs in

                assertEquals(newestWithheld, ConversationContinuations.decidedWithheld(memory, 1));
                assertTrue(ConversationContinuations.decidedWithheld(memory, 2));
            }
        }

        @Test
        @DisplayName("the cost ceiling refuses before anything is armed once the conversation's spend reached it")
        void costCeiling() {
            var memory = memoryWith(new ContinuationPolicy(10, ""), IConversation.CONTINUE_CONVERSATION);
            memory.setConversationCostCeilingUsd(1.0);
            memory.getCurrentStep().storeData(new Data<>(MemoryKeys.AUDIT_COST, 0.6));
            ranBefore(memory, 1);
            memory.getCurrentStep().storeData(new Data<>(MemoryKeys.AUDIT_COST, 0.4));

            assertNull(continuations.decide(memory), "0.6 + 0.4 across two turns reaches the 1.0 ceiling");
            assertEquals(ConversationContinuations.REASON_COST_CEILING, stepValue(memory, ConversationContinuations.STEP_REFUSED));
        }

        @Test
        @DisplayName("below the cost ceiling the continuation is scheduled")
        void belowCostCeiling() {
            var memory = memoryWith(new ContinuationPolicy(10, ""), IConversation.CONTINUE_CONVERSATION);
            memory.setConversationCostCeilingUsd(1.0);
            memory.getCurrentStep().storeData(new Data<>(MemoryKeys.AUDIT_COST, 0.99));

            assertEquals(1, continuations.decide(memory));
        }

        @Test
        @DisplayName("a turn that did not settle READY never continues (failed, ended, paused)")
        void notSettled() {
            for (ConversationState state : List.of(ConversationState.ERROR, ConversationState.ENDED, ConversationState.AWAITING_HUMAN,
                    ConversationState.EXECUTION_INTERRUPTED)) {
                var memory = memoryWith(new ContinuationPolicy(5, ""), IConversation.CONTINUE_CONVERSATION);
                memory.setConversationState(state);
                assertNull(continuations.decide(memory), state.name());
                assertEquals(ConversationContinuations.REASON_NOT_SETTLED, stepValue(memory, ConversationContinuations.STEP_REFUSED));
            }
        }

        @Test
        @DisplayName("a group member's turn does not continue itself: the group orchestrates its members")
        void groupMember() {
            var memory = memoryWith(new ContinuationPolicy(5, ""), IConversation.CONTINUE_CONVERSATION);
            memory.getCurrentStep().storeData(new Data<>("context:groupConversationId", new Context(Context.ContextType.string, "gc-1")));

            assertNull(continuations.decide(memory));
            assertEquals(ConversationContinuations.REASON_GROUP_MEMBER, stepValue(memory, ConversationContinuations.STEP_REFUSED));
        }

        /** Marks the current step as work handed over from the discussion gc-1. */
        private void handedOver(ConversationMemory memory) {
            memory.getCurrentStep().storeData(
                    new Data<>("context:" + DiscussionAudience.CONTEXT_KEY, new Context(Context.ContextType.string, "gc-1")));
        }

        private void rosterSays(boolean shared) {
            rosterSays(shared ? Readers.OTHERS : Readers.STARTER_ONLY);
        }

        private void rosterSays(Readers readers) {
            var roster = mock(TeamLibraryEnvironment.class);
            when(roster.readersOf("gc-1")).thenReturn(readers);
            @SuppressWarnings("unchecked")
            Instance<TeamLibraryEnvironment> instance = mock(Instance.class);
            when(instance.isResolvable()).thenReturn(true);
            when(instance.get()).thenReturn(roster);
            continuations.teamLibraryEnvironment = instance;
        }

        private void assertRefusedAsShared(ConversationMemory memory) {
            double before = refused(ConversationContinuations.REASON_SHARED_DISCUSSION);
            assertNull(continuations.decide(memory));
            assertEquals(ConversationContinuations.REASON_SHARED_DISCUSSION, stepValue(memory, ConversationContinuations.STEP_REFUSED));
            assertEquals(before + 1, refused(ConversationContinuations.REASON_SHARED_DISCUSSION));
        }

        @Test
        @DisplayName("work of a discussion other people read does not continue by itself, nor when nobody can say who reads it")
        void workOfASharedDiscussion() {
            rosterSays(true);
            var memory = memoryWith(new ContinuationPolicy(5, ""), IConversation.CONTINUE_CONVERSATION);
            handedOver(memory);
            assertRefusedAsShared(memory);

            continuations.teamLibraryEnvironment = null;
            var unreadable = memoryWith(new ContinuationPolicy(5, ""), IConversation.CONTINUE_CONVERSATION);
            handedOver(unreadable);
            assertRefusedAsShared(unreadable);
        }

        @Test
        @DisplayName("a discussion that could not be read when the turn asked does not end the job: the fire asks again")
        void aFailedReadLeavesTheDecisionToTheFire() {
            rosterSays(Readers.UNKNOWN);
            var memory = memoryWith(new ContinuationPolicy(5, ""), IConversation.CONTINUE_CONVERSATION);
            handedOver(memory);

            assertEquals(1, continuations.decide(memory));
        }

        @Test
        @DisplayName("work of a discussion only its starter reads continues")
        void workOfTheStartersOwnDiscussion() {
            rosterSays(false);
            var memory = memoryWith(new ContinuationPolicy(5, ""), IConversation.CONTINUE_CONVERSATION);
            handedOver(memory);

            assertEquals(1, continuations.decide(memory));
        }

        @Test
        @DisplayName("a later turn of such a job names no discussion, and is still the discussion's work")
        void aContinuationTurnFollowsItsJobBack() {
            rosterSays(false);
            var memory = memoryWith(new ContinuationPolicy(5, ""), IConversation.CONTINUE_CONVERSATION);
            handedOver(memory);
            assertEquals(1, continuations.decide(memory));
            memory.startNextStep();
            memory.getCurrentStep().storeData(new Data<>(ConversationContinuations.STEP_NUMBER, 1));
            memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ACTIONS.key(), List.of(IConversation.CONTINUE_CONVERSATION)));

            rosterSays(true);
            assertRefusedAsShared(memory);
        }

        @Test
        @DisplayName("the user's own turn in a conversation such work went into continues as ever")
        void theUsersOwnTurnContinues() {
            rosterSays(true);
            var memory = memoryWith(new ContinuationPolicy(5, ""));
            handedOver(memory);
            memory.startNextStep();
            memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ACTIONS.key(), List.of(IConversation.CONTINUE_CONVERSATION)));

            assertEquals(1, continuations.decide(memory));
        }
    }

    @Nested
    @DisplayName("armIfDecided — after the turn was committed")
    class Arm {

        @Test
        @DisplayName("arms one one-shot schedule due now, carrying the conversation, the number, the input and the owner")
        void armsTheDecidedContinuation() throws Exception {
            var memory = memoryWith(new ContinuationPolicy(4, "next phase"), IConversation.CONTINUE_CONVERSATION);
            continuations.decide(memory);

            assertTrue(continuations.armIfDecided(CONVERSATION_ID, memory, Environment.production));

            var captor = ArgumentCaptor.forClass(ScheduleConfiguration.class);
            verify(scheduleStore).createScheduleIfAbsent(captor.capture());
            ScheduleConfiguration schedule = captor.getValue();
            assertEquals(ConversationContinuations.scheduleName(CONVERSATION_ID), schedule.getName());
            assertEquals(NOW, schedule.getNextFire());
            assertEquals(NOW.toString(), schedule.getOneTimeAt());
            assertEquals("agent-1", schedule.getAgentId());
            assertEquals("user-1", schedule.getUserId(), "erasure deletes a user's schedules by userId");
            assertEquals("production", schedule.getEnvironment());
            assertEquals("next phase", schedule.getMessage());
            assertTrue(ConversationContinuations.isContinuationSchedule(schedule.getMetadata()));
            assertEquals(CONVERSATION_ID, schedule.getMetadata().get(ConversationContinuations.METADATA_CONVERSATION_ID_KEY));
            assertEquals(1, schedule.getMetadata().get(ConversationContinuations.METADATA_NUMBER_KEY));
            assertEquals(4, schedule.getMetadata().get(ConversationContinuations.METADATA_MAX_KEY));
            assertEquals(1.0, meters.find(ConversationContinuations.METRIC_SCHEDULED).counter().count());
        }

        private Object bookedMarker(ConversationMemory memory) throws Exception {
            continuations.decide(memory);
            assertTrue(continuations.armIfDecided(CONVERSATION_ID, memory, Environment.production));
            var captor = ArgumentCaptor.forClass(ScheduleConfiguration.class);
            verify(scheduleStore).createScheduleIfAbsent(captor.capture());
            return captor.getValue().getMetadata().getOrDefault(ConversationContinuations.METADATA_BOOKED_BY_ADMIN_KEY, "absent");
        }

        @Test
        @DisplayName("booked by an administrator in their own conversation: the schedule records it")
        void adminBookingIsRecorded() throws Exception {
            var memory = memoryWith(new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            ConversationContinuations.recordBookingCaller(memory, new CallerIdentity(null, "user-1", null, Map.of(), true));
            assertEquals(Boolean.TRUE, bookedMarker(memory));
        }

        @Test
        @DisplayName("the arm reads the recorded booking, never the caller bound when it runs")
        void armIgnoresTheLiveBinding() throws Exception {
            var context = new CallerIdentityContext(null, null);
            var memory = memoryWith(new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            context.bind(new CallerIdentity(null, "user-1", null, Map.of(), true));
            try {
                assertEquals(Boolean.FALSE, bookedMarker(memory), "nothing was recorded while the turn ran");
            } finally {
                context.clear();
            }
        }

        @Test
        @DisplayName("booked by anyone else, or an admin in somebody else's conversation: recorded as not an administrator's")
        void ordinaryBookingIsRecordedAsSuch() throws Exception {
            var memory = memoryWith(new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            ConversationContinuations.recordBookingCaller(memory, new CallerIdentity(null, "user-1", null, Map.of(), false));
            ConversationContinuations.recordBookingCaller(memory, new CallerIdentity(null, "someone-else", null, Map.of(), true));
            assertEquals(Boolean.FALSE, bookedMarker(memory));
        }

        @Test
        @DisplayName("a rerun of an administrator's step by an ordinary caller replaces the marker: the chain is re-checked")
        void rerunByAnOrdinaryCallerReplacesAnAdminMarker() throws Exception {
            var memory = memoryWith(new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            ConversationContinuations.recordBookingCaller(memory, new CallerIdentity(null, "user-1", null, Map.of(), true));
            // the rerun runs on the same step, driven by somebody who is no administrator
            ConversationContinuations.recordBookingCaller(memory, new CallerIdentity(null, "user-1", null, Map.of(), false));
            assertEquals(Boolean.FALSE, bookedMarker(memory));
        }

        @Test
        @DisplayName("a rerun of an administrator's step with no caller bound replaces the marker too")
        void rerunWithNoCallerReplacesAnAdminMarker() throws Exception {
            var memory = memoryWith(new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            ConversationContinuations.recordBookingCaller(memory, new CallerIdentity(null, "user-1", null, Map.of(), true));
            ConversationContinuations.recordBookingCaller(memory, null, false);
            assertEquals(Boolean.FALSE, bookedMarker(memory));
        }

        @Test
        @DisplayName("a rerun by a person of a channel step no person drove is re-checked: the no-person marker does not stand for it")
        void rerunByAPersonOfANoPersonStepIsReChecked() throws Exception {
            var memory = memoryOf("slack:T1:U2", new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            ConversationContinuations.recordBookingCaller(memory, null, false);
            ConversationContinuations.recordBookingCaller(memory, new CallerIdentity(null, "user-1", null, Map.of(), false), false);
            assertEquals(Boolean.FALSE, bookedMarker(memory));
        }

        @Test
        @DisplayName("a continuation turn hands on its chain's marker, and a legacy chain stays unmarked")
        void continuationTurnInheritsTheMarker() throws Exception {
            var memory = memoryWith(new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            var input = new InputData("", Map.of());
            input.setContinuationNumber(1);
            input.setContinuationBookedByAdmin(true);
            ConversationContinuations.recordContinuationTurn(memory.getCurrentStep(), input);
            assertEquals(Boolean.TRUE, bookedMarker(memory));

            reset(scheduleStore);
            var legacy = memoryWith(new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            var legacyInput = new InputData("", Map.of());
            legacyInput.setContinuationNumber(1);
            ConversationContinuations.recordContinuationTurn(legacy.getCurrentStep(), legacyInput);
            assertEquals("absent", bookedMarker(legacy));
        }

        @Test
        @DisplayName("a chain no person started in a channel user's conversation carries no marker, so it is not re-checked")
        void noPersonBookingInAReservedOwnersConversationCarriesNoMarker() throws Exception {
            var memory = memoryOf("slack:T1:U2", new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            ConversationContinuations.recordBookingCaller(memory, null, false);
            assertEquals("absent", bookedMarker(memory));
        }

        @Test
        @DisplayName("a turn with no caller in a person's conversation (a schedule fire, a HITL resume) stays re-checked against them")
        void noCallerInAPersonsConversationIsAnOrdinaryBooking() throws Exception {
            var memory = memoryWith(new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            ConversationContinuations.recordBookingCaller(memory, null, false);
            assertNull(memory.getCurrentStep().getData(ConversationContinuations.STEP_STARTED_BY_NO_PERSON));
            assertEquals(Boolean.FALSE, bookedMarker(memory));
        }

        @Test
        @DisplayName("a schedule running as system:scheduler (any non-admin may create one) stays re-checked, reserved or not")
        void schedulerOwnedConversationIsAnOrdinaryBooking() throws Exception {
            var memory = memoryOf("system:scheduler", new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            ConversationContinuations.recordBookingCaller(memory, null, false);
            assertNull(memory.getCurrentStep().getData(ConversationContinuations.STEP_STARTED_BY_NO_PERSON));
            assertEquals(Boolean.FALSE, bookedMarker(memory));
        }

        @Test
        @DisplayName("a fire of a schedule an administrator created books its chain as an administrator's, whoever it runs as")
        void adminScheduleFireIsAnAdministratorsBooking() throws Exception {
            var memory = memoryOf("system:scheduler", new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            ConversationContinuations.recordBookingCaller(memory, null, false, true);
            assertEquals(Boolean.TRUE, bookedMarker(memory));
        }

        @Test
        @DisplayName("a rerun of the step by a fire without that authority replaces the administrator's marker")
        void rerunWithoutTheSchedulesAuthorityIsAnOrdinaryBooking() throws Exception {
            var memory = memoryOf("system:scheduler", new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            ConversationContinuations.recordBookingCaller(memory, null, false, true);
            ConversationContinuations.recordBookingCaller(memory, null, false, false);
            assertEquals(Boolean.FALSE, bookedMarker(memory));
        }

        @Test
        @DisplayName("the schedule's authority counts only for the unbound fire turn itself: a bound caller is judged as themselves")
        void adminScheduleAuthorityDoesNotCoverABoundCaller() throws Exception {
            var memory = memoryWith(new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            // A continuation turn carries its chain's marker, not the flag of a fire.
            var continuation = memoryWith(new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            ConversationContinuations.recordBookingCaller(continuation, null, true, true);
            assertNull(continuation.getCurrentStep().getData(ConversationContinuations.STEP_BOOKED_BY_ADMIN));

            ConversationContinuations.recordBookingCaller(memory, new CallerIdentity(null, "someone-else", null, Map.of(), false), false, true);
            assertEquals(Boolean.FALSE, bookedMarker(memory));
        }

        @Test
        @DisplayName("every inbound channel's minted user is a channel user; people, the scheduler and other reserved ids are not")
        void channelUsers() {
            for (String channel : List.of("slack:T1:U2", "email:int-1:a@b.c", "email-anon:abc", "webhook:int-1", "watch:int-1", "Slack:T1:U2")) {
                assertTrue(ConversationContinuations.isChannelUser(channel), channel);
            }
            for (String other : new String[]{null, "user-1", "system:scheduler", "openwebui:alice", "a2a:peer", "anonymous-1", "U123"}) {
                assertFalse(ConversationContinuations.isChannelUser(other), String.valueOf(other));
            }
        }

        @Test
        @DisplayName("a no-person marker in a person's conversation is ignored: it never exempts the chain")
        void strayNoPersonMarkerInAPersonsConversationIsIgnored() throws Exception {
            var memory = memoryWith(new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            var stray = new Data<Object>(ConversationContinuations.STEP_STARTED_BY_NO_PERSON, Boolean.TRUE);
            memory.getCurrentStep().storeData(stray);
            assertEquals(Boolean.FALSE, bookedMarker(memory));
        }

        @Test
        @DisplayName("a bound identity is a person even without a principal name: the chain stays re-checked")
        void tokenOnlyCallerIsAPerson() throws Exception {
            var tokenOnly = memoryOf("slack:T1:U2", new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            ConversationContinuations.recordBookingCaller(tokenOnly, new CallerIdentity("token", null, null, Map.of(), false), false);
            assertEquals(Boolean.FALSE, bookedMarker(tokenOnly));
        }

        @Test
        @DisplayName("a continuation turn runs with no caller by design: it keeps its chain's marker, never the no-person one")
        void continuationTurnIsNotANoPersonBooking() throws Exception {
            var memory = memoryWith(new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            var input = new InputData("", Map.of());
            input.setContinuationNumber(1);
            input.setContinuationBookedByAdmin(false);
            ConversationContinuations.recordBookingCaller(memory, null, true);
            ConversationContinuations.recordContinuationTurn(memory.getCurrentStep(), input);
            assertEquals(Boolean.FALSE, bookedMarker(memory));

            reset(scheduleStore);
            var bare = memoryOf("slack:T1:U2", new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            ConversationContinuations.recordBookingCaller(bare, null, true);
            assertNull(bare.getCurrentStep().getData(ConversationContinuations.STEP_STARTED_BY_NO_PERSON));
        }

        @Test
        @DisplayName("nothing is armed for a turn that did not decide to continue")
        void nothingDecided() throws Exception {
            var memory = memoryWith(ContinuationPolicy.OFF, IConversation.CONTINUE_CONVERSATION);
            continuations.decide(memory);

            assertFalse(continuations.armIfDecided(CONVERSATION_ID, memory, Environment.production));
            verify(scheduleStore, never()).createScheduleIfAbsent(any());
            verify(scheduleStore, never()).deleteUsedUpOneShotsByName(anyString());
        }

        @Test
        @DisplayName("arming prunes the conversation's used-up continuations before it writes the next one")
        void armPrunesBeforeItWrites() throws Exception {
            var memory = memoryWith(new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            continuations.decide(memory);

            assertTrue(continuations.armIfDecided(CONVERSATION_ID, memory, Environment.production));

            var order = inOrder(scheduleStore);
            order.verify(scheduleStore).deleteUsedUpOneShotsByName(ConversationContinuations.scheduleName(CONVERSATION_ID));
            order.verify(scheduleStore).createScheduleIfAbsent(any());
        }

        @Test
        @DisplayName("a prune that fails is logged and the continuation is still armed")
        void pruneFailureStillArms() throws Exception {
            var memory = memoryWith(new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            continuations.decide(memory);
            doThrow(new IResourceStore.ResourceStoreException("down")).when(scheduleStore).deleteUsedUpOneShotsByName(anyString());

            assertTrue(continuations.armIfDecided(CONVERSATION_ID, memory, Environment.production));
            verify(scheduleStore).createScheduleIfAbsent(any());
            assertEquals(1.0, meters.find(ConversationContinuations.METRIC_SCHEDULED).counter().count());
        }

        @Test
        @DisplayName("the last continuation turn of a job arms nothing but still prunes, so the one before it does not stay behind")
        void lastContinuationTurnPrunes() throws Exception {
            var memory = memoryWith(new ContinuationPolicy(2, ""), IConversation.CONTINUE_CONVERSATION);
            ranBefore(memory, 1);
            memory.getCurrentStep().storeData(new Data<>(ConversationContinuations.STEP_NUMBER, 2));
            continuations.decide(memory); // refused: limit

            assertFalse(continuations.armIfDecided(CONVERSATION_ID, memory, Environment.production));
            verify(scheduleStore).deleteUsedUpOneShotsByName(ConversationContinuations.scheduleName(CONVERSATION_ID));
            verify(scheduleStore, never()).createScheduleIfAbsent(any());
        }

        @Test
        @DisplayName("the last continuation turn of a job tells its owner the job finished, and why it stopped")
        void lastContinuationTurnAnnouncesFinished() {
            var publisher = mock(UserEventPublisher.class);
            continuations.userEventPublisher = publisher;
            var memory = memoryWith(new ContinuationPolicy(2, ""), IConversation.CONTINUE_CONVERSATION);
            ranBefore(memory, 1);
            memory.getCurrentStep().storeData(new Data<>(ConversationContinuations.STEP_NUMBER, 2));
            continuations.decide(memory); // refused: limit

            continuations.armIfDecided(CONVERSATION_ID, memory, Environment.production);

            var event = ArgumentCaptor.forClass(UserEvent.class);
            var audience = ArgumentCaptor.forClass(UserEventAudience.class);
            verify(publisher).publish(event.capture(), audience.capture());
            assertEquals(UserEvent.KIND_JOB_FINISHED, event.getValue().kind());
            assertEquals(CONVERSATION_ID, event.getValue().conversationId());
            assertEquals(UserEvent.JOB_CONTINUATION, event.getValue().jobKind());
            assertEquals(ConversationContinuations.REASON_LIMIT, event.getValue().state());
            assertEquals(UserEventAudience.principal("user-1"), audience.getValue());
        }

        @Test
        @DisplayName("a turn that arms its successor, or is no continuation at all, announces nothing")
        void runningJobAnnouncesNothing() {
            var publisher = mock(UserEventPublisher.class);
            continuations.userEventPublisher = publisher;
            var armed = memoryWith(new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            continuations.decide(armed);
            continuations.armIfDecided(CONVERSATION_ID, armed, Environment.production);
            var plain = memoryWith(ContinuationPolicy.OFF);
            continuations.armIfDecided(CONVERSATION_ID, plain, Environment.production);

            verify(publisher, never()).publish(any(), any());
        }

        @Test
        @DisplayName("a schedule that cannot be written is counted and logged; it never throws into the committed turn")
        void storeFailure() throws Exception {
            var memory = memoryWith(new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            continuations.decide(memory);
            doThrow(new IResourceStore.ResourceStoreException("down")).when(scheduleStore).createScheduleIfAbsent(any());

            assertFalse(continuations.armIfDecided(CONVERSATION_ID, memory, Environment.production));
            assertEquals(1.0, refused(ConversationContinuations.REASON_SCHEDULE_FAILED));
            verify(scheduleStore, times(ConversationContinuations.ARM_ATTEMPTS)).createScheduleIfAbsent(any());
        }

        @Test
        @DisplayName("a schedule that cannot be written ends the job, and its owner hears so: job.finished with schedule_failed")
        void storeFailureAnnouncesFinished() throws Exception {
            var publisher = mock(UserEventPublisher.class);
            continuations.userEventPublisher = publisher;
            var memory = memoryWith(new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            continuations.decide(memory);
            doThrow(new IResourceStore.ResourceStoreException("down")).when(scheduleStore).createScheduleIfAbsent(any());

            assertFalse(continuations.armIfDecided(CONVERSATION_ID, memory, Environment.production));

            var event = ArgumentCaptor.forClass(UserEvent.class);
            var audience = ArgumentCaptor.forClass(UserEventAudience.class);
            verify(publisher).publish(event.capture(), audience.capture());
            assertEquals(UserEvent.KIND_JOB_FINISHED, event.getValue().kind());
            assertEquals(ConversationContinuations.REASON_SCHEDULE_FAILED, event.getValue().state());
            assertEquals(UserEventAudience.principal("user-1"), audience.getValue());
        }

        @Test
        @DisplayName("with the recovery sweep on, a failed write is not the end of the job: no job.finished, the sweep arms it")
        void storeFailureLeftToTheSweep() throws Exception {
            var publisher = mock(UserEventPublisher.class);
            var memoryStore = mock(IConversationMemoryStore.class);
            var withStore = new ConversationContinuations(scheduleStore, memoryStore, meters, Clock.fixed(NOW, ZoneOffset.UTC));
            withStore.userEventPublisher = publisher;
            withStore.recoveryEnabled = true;
            var memory = memoryWith(new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            withStore.decide(memory, Environment.production);
            doThrow(new IResourceStore.ResourceStoreException("down")).when(scheduleStore).createScheduleIfAbsent(any());

            assertFalse(withStore.armIfDecided(CONVERSATION_ID, memory, Environment.production));

            assertEquals(1.0, refused(ConversationContinuations.REASON_SCHEDULE_FAILED), "the failed write is still counted");
            assertNotNull(memory.getPendingContinuation(), "the decision the sweep arms from is still there");
            // ...and in the store: neither cleared nor marked handled, or the sweep would
            // find nothing to arm.
            verify(memoryStore, never()).withdrawContinuation(anyString(), anyInt(), any(), any());
            verify(memoryStore, never()).markPendingContinuationHandled(anyString(), anyInt(), any());
            verify(publisher, never()).publish(any(), any());
        }

        @Test
        @DisplayName("with the recovery sweep switched off, a failed write retires the decision first, then ends the job and says so")
        void storeFailureWithRecoveryOff() throws Exception {
            var publisher = mock(UserEventPublisher.class);
            var memoryStore = mock(IConversationMemoryStore.class);
            var withStore = new ConversationContinuations(scheduleStore, memoryStore, meters, Clock.fixed(NOW, ZoneOffset.UTC));
            withStore.userEventPublisher = publisher;
            withStore.recoveryEnabled = false;
            var memory = memoryWith(new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            withStore.decide(memory, Environment.production);
            String decision = (String) stepValue(memory, ConversationContinuations.STEP_DECISION);
            doThrow(new IResourceStore.ResourceStoreException("down")).when(scheduleStore).createScheduleIfAbsent(any());

            withStore.armIfDecided(CONVERSATION_ID, memory, Environment.production);

            var event = ArgumentCaptor.forClass(UserEvent.class);
            var order = inOrder(memoryStore, publisher);
            // Retired before the owner is told the job ended: a sweep switched on later
            // must not arm a job its owner heard had finished.
            order.verify(memoryStore).withdrawContinuation(CONVERSATION_ID, 1, decision,
                    ConversationContinuations.scheduleId(CONVERSATION_ID, 1, decision));
            order.verify(publisher).publish(event.capture(), any());
            assertEquals(ConversationContinuations.REASON_SCHEDULE_FAILED, event.getValue().state());
        }

        @Test
        @DisplayName("with the sweep off, a write that committed before it reported a failure is neither retired nor announced")
        void storeFailureWithALandedRowIsNotAnnounced() throws Exception {
            var publisher = mock(UserEventPublisher.class);
            var memoryStore = mock(IConversationMemoryStore.class);
            var withStore = new ConversationContinuations(scheduleStore, memoryStore, meters, Clock.fixed(NOW, ZoneOffset.UTC));
            withStore.userEventPublisher = publisher;
            withStore.recoveryEnabled = false;
            var memory = memoryWith(new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            withStore.decide(memory, Environment.production);
            String id = ConversationContinuations.scheduleId(CONVERSATION_ID, 1, (String) stepValue(memory, ConversationContinuations.STEP_DECISION));
            doThrow(new IResourceStore.ResourceStoreException("down")).when(scheduleStore).createScheduleIfAbsent(any());
            var landed = new ScheduleConfiguration();
            landed.setId(id);
            landed.setEnabled(true);
            doReturn(landed).when(scheduleStore).readScheduleFromPrimary(id);

            assertFalse(withStore.armIfDecided(CONVERSATION_ID, memory, Environment.production));

            verify(memoryStore, never()).withdrawContinuation(anyString(), anyInt(), any(), any());
            verify(publisher, never()).publish(any(), any());
            assertEquals(1.0, refused(ConversationContinuations.REASON_SCHEDULE_FAILED));
        }

        @Test
        @DisplayName("with the sweep off, a failed write whose row cannot be read back is neither retired nor announced")
        void storeFailureWithAnUnreadableRowIsNotAnnounced() throws Exception {
            var publisher = mock(UserEventPublisher.class);
            var memoryStore = mock(IConversationMemoryStore.class);
            var withStore = new ConversationContinuations(scheduleStore, memoryStore, meters, Clock.fixed(NOW, ZoneOffset.UTC));
            withStore.userEventPublisher = publisher;
            withStore.recoveryEnabled = false;
            var memory = memoryWith(new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            withStore.decide(memory, Environment.production);
            doThrow(new IResourceStore.ResourceStoreException("down")).when(scheduleStore).createScheduleIfAbsent(any());
            doThrow(new IResourceStore.ResourceStoreException("down")).when(scheduleStore).readScheduleFromPrimary(anyString());

            assertFalse(withStore.armIfDecided(CONVERSATION_ID, memory, Environment.production));

            verify(memoryStore, never()).withdrawContinuation(anyString(), anyInt(), any(), any());
            verify(publisher, never()).publish(any(), any());
        }

        @Test
        @DisplayName("with the sweep off, a decision that can neither be armed nor retired is not announced as ended")
        void storeFailureWithRecoveryOffAndAFailedRetire() throws Exception {
            var publisher = mock(UserEventPublisher.class);
            var memoryStore = mock(IConversationMemoryStore.class);
            var withStore = new ConversationContinuations(scheduleStore, memoryStore, meters, Clock.fixed(NOW, ZoneOffset.UTC));
            withStore.userEventPublisher = publisher;
            withStore.recoveryEnabled = false;
            var memory = memoryWith(new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            withStore.decide(memory, Environment.production);
            doThrow(new IResourceStore.ResourceStoreException("down")).when(scheduleStore).createScheduleIfAbsent(any());
            doThrow(new IResourceStore.ResourceStoreException("down")).when(memoryStore).withdrawContinuation(anyString(), anyInt(), any(), any());

            assertFalse(withStore.armIfDecided(CONVERSATION_ID, memory, Environment.production));

            // Every retire attempt failed, so the decision is still armable by a sweep
            // switched on later: the owner must not hear that the job finished.
            verify(memoryStore, times(ConversationContinuations.ARM_ATTEMPTS)).withdrawContinuation(anyString(), anyInt(), any(), any());
            verify(publisher, never()).publish(any(), any());
        }

        @Test
        @DisplayName("a write that fails for a moment is retried, and the continuation is armed")
        void transientStoreFailure() throws Exception {
            var memory = memoryWith(new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            continuations.decide(memory);
            doThrow(new IResourceStore.ResourceStoreException("blip")).doReturn(true).when(scheduleStore).createScheduleIfAbsent(any());

            assertTrue(continuations.armIfDecided(CONVERSATION_ID, memory, Environment.production));
            assertEquals(0.0, refused(ConversationContinuations.REASON_SCHEDULE_FAILED));
            verify(scheduleStore, times(2)).createScheduleIfAbsent(any());
        }

        @Test
        @DisplayName("an interrupted retry pause gives up, keeps the interrupt and still reports schedule_failed")
        void interruptedBackoff() throws Exception {
            var memory = memoryWith(new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            continuations.decide(memory);
            doThrow(new IResourceStore.ResourceStoreException("down")).when(scheduleStore).createScheduleIfAbsent(any());

            Thread.currentThread().interrupt();
            try {
                assertFalse(continuations.armIfDecided(CONVERSATION_ID, memory, Environment.production));
                assertTrue(Thread.currentThread().isInterrupted(), "the interrupt survives the retry pause");
            } finally {
                Thread.interrupted();
            }
            assertEquals(1.0, refused(ConversationContinuations.REASON_SCHEDULE_FAILED));
            verify(scheduleStore, times(1)).createScheduleIfAbsent(any());
        }

        @Test
        @DisplayName("a turn cancelled before arming queues no successor")
        void cancelledBeforeArming() throws Exception {
            var memory = memoryWith(new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            continuations.decide(memory);
            memory.setCancelled(true);

            assertFalse(continuations.armIfDecided(CONVERSATION_ID, memory, Environment.production));
            verify(scheduleStore, never()).createScheduleIfAbsent(any());
            assertEquals(1.0, refused(ConversationContinuations.REASON_INTERRUPTED));
        }

        @Test
        @DisplayName("a cancel (or a lost lease) that lands while the schedule is written withdraws that decision's row, and only it")
        void cancelledWhileArming() throws Exception {
            var memory = memoryWith(new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            continuations.decide(memory);
            String rowId = ConversationContinuations.scheduleId(CONVERSATION_ID, 1,
                    (String) stepValue(memory, ConversationContinuations.STEP_DECISION));
            var created = new AtomicInteger();
            doAnswer(inv -> {
                // The arm's own insert raises the flag; the withdrawal's fence finds the row.
                if (created.getAndIncrement() == 0) {
                    memory.setCancelled(true);
                    return true;
                }
                return false;
            }).when(scheduleStore).createScheduleIfAbsent(any());

            assertFalse(continuations.armIfDecided(CONVERSATION_ID, memory, Environment.production));
            verify(scheduleStore).deleteSchedule(rowId);
            // Never by conversation: a newer holder's decision and schedule stay.
            verify(scheduleStore, never()).deleteSchedulesByName(anyString());
            assertEquals(1.0, refused(ConversationContinuations.REASON_INTERRUPTED));
        }

        @Test
        @DisplayName("disarm withdraws every pending continuation of the conversation, by name, and never throws")
        void disarm() throws Exception {
            doReturn(1).when(scheduleStore).countPendingSchedulesByName(ConversationContinuations.scheduleName(CONVERSATION_ID));
            doReturn(1).when(scheduleStore).deleteSchedulesByName(ConversationContinuations.scheduleName(CONVERSATION_ID));
            assertEquals(1, continuations.disarm(CONVERSATION_ID));

            // The delete fails while the count found a row that can still fire: the cancel
            // must not answer "nothing to cancel".
            doThrow(new IResourceStore.ResourceStoreException("down")).when(scheduleStore).deleteSchedulesByName(anyString());
            assertEquals(ConversationContinuations.WITHDRAWAL_FAILED, continuations.disarm(CONVERSATION_ID));
        }

        @Test
        @DisplayName("a failed delete is a failed withdrawal unless a count confirmed nothing could fire")
        void disarmWithAFailedDelete() throws Exception {
            String name = ConversationContinuations.scheduleName(CONVERSATION_ID);
            doThrow(new IResourceStore.ResourceStoreException("down")).when(scheduleStore).deleteSchedulesByName(name);

            doReturn(0).when(scheduleStore).countPendingSchedulesByName(name);
            assertEquals(0, continuations.disarm(CONVERSATION_ID), "nothing could fire: still nothing to cancel");

            doThrow(new IResourceStore.ResourceStoreException("count down")).when(scheduleStore).countPendingSchedulesByName(name);
            assertEquals(ConversationContinuations.WITHDRAWAL_FAILED, continuations.disarm(CONVERSATION_ID),
                    "a live row could not be ruled out");
        }

        @Test
        @DisplayName("disarm deletes the spent continuations of a finished job but reports nothing withdrawn (found by ConversationContinuationIT)")
        void disarmOfAFinishedJobWithdrawsNothing() throws Exception {
            // A fired one-shot is disabled, not deleted: a job that ran three
            // continuations leaves three disabled rows and nothing pending. Counting the
            // deleted rows made a cancel of the finished job answer CANCELLED, not 409.
            String name = ConversationContinuations.scheduleName(CONVERSATION_ID);
            doReturn(0).when(scheduleStore).countPendingSchedulesByName(name);
            doReturn(3).when(scheduleStore).deleteSchedulesByName(name);

            assertEquals(0, continuations.disarm(CONVERSATION_ID));
            verify(scheduleStore).deleteSchedulesByName(name);
        }

        @Test
        @DisplayName("disarm still deletes when the pending count fails, and reports nothing withdrawn")
        void disarmDeletesWhenTheCountFails() throws Exception {
            String name = ConversationContinuations.scheduleName(CONVERSATION_ID);
            doThrow(new IResourceStore.ResourceStoreException("count down")).when(scheduleStore).countPendingSchedulesByName(name);
            doReturn(2).when(scheduleStore).deleteSchedulesByName(name);

            assertEquals(0, continuations.disarm(CONVERSATION_ID));
            verify(scheduleStore).deleteSchedulesByName(name);
        }
    }

    @Nested
    @DisplayName("the once-only marker, through the persistence boundary")
    class Marker {

        @Test
        @DisplayName("a continuation turn's marker survives the conversion to the stored document and is found there")
        void markerRoundTrips() {
            var memory = new ConversationMemory(CONVERSATION_ID, "agent-1", 1, "user-1");
            var input = new InputData("", new HashMap<>());
            input.setContinuationNumber(7);
            ConversationContinuations.recordContinuationTurn(memory.getCurrentStep(), input);

            ConversationMemorySnapshot stored = ConversationMemoryUtilities.convertConversationMemory(memory);
            assertTrue(ConversationContinuations.ranIn(stored, 7));
            assertFalse(ConversationContinuations.ranIn(stored, 8));

            // ...and is counted again once loaded back.
            IConversationMemory loaded = ConversationMemoryUtilities.convertConversationMemorySnapshot(stored);
            assertEquals(1, ConversationContinuations.usedContinuations(loaded));
        }

        @Test
        @DisplayName("an ordinary turn is never marked, whatever its client sent")
        void ordinaryTurnNotMarked() {
            var memory = new ConversationMemory(CONVERSATION_ID, "agent-1", 1, "user-1");
            ConversationContinuations.recordContinuationTurn(memory.getCurrentStep(), new InputData("hi", new HashMap<>()));

            assertEquals(0, ConversationContinuations.usedContinuations(memory));
            assertFalse(ConversationContinuations.ranIn(ConversationMemoryUtilities.convertConversationMemory(memory), 1));
        }

        @Test
        @DisplayName("the schedule marker is recognised only by its own type")
        void scheduleMarker() {
            assertTrue(ConversationContinuations.isContinuationSchedule(ConversationContinuations.metadata(CONVERSATION_ID, 1, 2)));
            assertFalse(ConversationContinuations.isContinuationSchedule(null));
            var other = new HashMap<String, Object>();
            other.put(ConversationContinuations.METADATA_TYPE_KEY, "something_else");
            assertFalse(ConversationContinuations.isContinuationSchedule(other));
        }
    }

    @Nested
    @DisplayName("outbox — the decision is stored with the turn (#1180)")
    class Outbox {

        @Test
        @DisplayName("an approved continuation leaves its outbox record on the memory: number, cap, input, environment, time")
        void decideRecordsThePendingContinuation() {
            var memory = memoryWith(new ContinuationPolicy(4, "next phase"), IConversation.CONTINUE_CONVERSATION);

            assertEquals(1, continuations.decide(memory, Environment.production));

            String decision = (String) stepValue(memory, ConversationContinuations.STEP_DECISION);
            assertNotNull(decision, "the step carries the id of its decision");
            var expected = new PendingContinuation(1, 4, "next phase", "production", NOW.toEpochMilli(), decision,
                    PendingContinuation.BOOKING_PERSON);
            expected.setEpoch(0L);
            assertEquals(expected, memory.getPendingContinuation());
        }

        @Test
        @DisplayName("a refused or absent request records no outbox record, and clears one an earlier step left on the memory")
        void refusedRecordsNothing() {
            var memory = memoryWith(ContinuationPolicy.OFF, IConversation.CONTINUE_CONVERSATION);
            memory.setPendingContinuation(new PendingContinuation(7, 9, "", null, 1L));

            assertNull(continuations.decide(memory, Environment.production));
            assertNull(memory.getPendingContinuation());
        }

        @Test
        @DisplayName("a turn cancelled after its pipeline finished is refused before the store, so no record reaches the sweep")
        void cancelledBeforeTheStore() {
            var memory = memoryWith(new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            memory.setCancelled(true);

            assertNull(continuations.decide(memory, Environment.production));
            assertEquals(ConversationContinuations.REASON_INTERRUPTED, stepValue(memory, ConversationContinuations.STEP_REFUSED));
            assertNull(memory.getPendingContinuation());
            assertNull(ConversationMemoryUtilities.convertConversationMemory(memory).getPendingContinuation());
        }

        @Test
        @DisplayName("the record round-trips through the snapshot, and the next committed step that does not continue drops it")
        void recordFollowsTheCurrentStep() {
            var memory = memoryWith(new ContinuationPolicy(4, "go"), IConversation.CONTINUE_CONVERSATION);
            continuations.decide(memory, Environment.test);

            ConversationMemorySnapshot stored = ConversationMemoryUtilities.convertConversationMemory(memory);
            var expected = new PendingContinuation(1, 4, "go", "test", NOW.toEpochMilli(),
                    (String) stepValue(memory, ConversationContinuations.STEP_DECISION), PendingContinuation.BOOKING_PERSON);
            expected.setEpoch(0L);
            assertEquals(expected, stored.getPendingContinuation());

            IConversationMemory loaded = ConversationMemoryUtilities.convertConversationMemorySnapshot(stored);
            assertEquals(stored.getPendingContinuation(), loaded.getPendingContinuation(), "a load keeps the record");
            assertEquals(stored.getPendingContinuation(), ConversationMemoryUtilities.convertConversationMemory(loaded).getPendingContinuation(),
                    "a re-store of the same step keeps it");

            ((ConversationMemory) loaded).startNextStep();
            assertNull(ConversationMemoryUtilities.convertConversationMemory(loaded).getPendingContinuation(),
                    "a later step that did not decide clears it by being written");
        }

        @Test
        @DisplayName("a record that was removed (cancel, end) stays removed when the same step is stored again, policy or not")
        void removedRecordIsNotRebuilt() {
            var memory = memoryWith(new ContinuationPolicy(4, "go"), IConversation.CONTINUE_CONVERSATION);
            continuations.decide(memory, Environment.production);
            memory.setPendingContinuation(null);

            assertNull(ConversationContinuations.pendingOf(memory), "a stopped job must not be handed back to the sweep");
            assertNull(ConversationMemoryUtilities.convertConversationMemory(memory).getPendingContinuation());
        }

        @Test
        @DisplayName("a record that names another number than the step's decision is not carried, nor replaced by one built from the step")
        void staleRecordIsNotCarried() {
            var memory = memoryWith(new ContinuationPolicy(4, "go"), IConversation.CONTINUE_CONVERSATION);
            continuations.decide(memory, Environment.production);
            memory.setPendingContinuation(new PendingContinuation(3, 4, "old", null, 5L));

            assertNull(ConversationContinuations.pendingOf(memory));
        }

        @Test
        @DisplayName("a record of another decision of the same number (an undo back to an earlier step) is not carried")
        void recordOfAnotherDecisionIsNotCarried() {
            var memory = memoryWith(new ContinuationPolicy(4, "go"), IConversation.CONTINUE_CONVERSATION);
            continuations.decide(memory, Environment.production);
            PendingContinuation own = memory.getPendingContinuation();
            memory.setPendingContinuation(new PendingContinuation(1, 4, "go", "production", NOW.toEpochMilli(), "the-undone-turns-decision"));

            assertNull(ConversationContinuations.pendingOf(memory), "the undone turn's decision must not ride along with this step");
            memory.setPendingContinuation(own);
            assertEquals(own, ConversationContinuations.pendingOf(memory), "the step's own decision is carried");
        }

        @Test
        @DisplayName("the original arm writes under the derived id, with the decision in its metadata")
        void armUsesTheDerivedId() throws Exception {
            var memory = memoryWith(new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            continuations.decide(memory, Environment.production);
            // An existing row is armExistingRow's business (armCountsAnEnabledRow and the
            // tests around it, which have a memory store); here the insert succeeds.
            doReturn(true).when(scheduleStore).createScheduleIfAbsent(any());

            assertTrue(continuations.armIfDecided(CONVERSATION_ID, memory, Environment.production));

            var captor = ArgumentCaptor.forClass(ScheduleConfiguration.class);
            verify(scheduleStore).createScheduleIfAbsent(captor.capture());
            String decision = (String) stepValue(memory, ConversationContinuations.STEP_DECISION);
            assertEquals(ConversationContinuations.scheduleId(CONVERSATION_ID, 1, decision), captor.getValue().getId());
            assertEquals(decision, captor.getValue().getMetadata().get(ConversationContinuations.METADATA_DECISION_KEY));
            verify(scheduleStore, never()).createSchedule(any());
            verify(scheduleStore, never()).readScheduleFromPrimary(anyString());
        }

        @Test
        @DisplayName("a second decision of the same number writes a row of its own, never taking an earlier one's row for it")
        void reDecisionGetsItsOwnRow() throws Exception {
            var first = memoryWith(new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            continuations.decide(first, Environment.production);
            var second = memoryWith(new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            continuations.decide(second, Environment.production);
            doReturn(true).when(scheduleStore).createScheduleIfAbsent(any());

            assertTrue(continuations.armIfDecided(CONVERSATION_ID, first, Environment.production));
            assertTrue(continuations.armIfDecided(CONVERSATION_ID, second, Environment.production));

            var captor = ArgumentCaptor.forClass(ScheduleConfiguration.class);
            verify(scheduleStore, times(2)).createScheduleIfAbsent(captor.capture());
            assertNotEquals(captor.getAllValues().get(0).getId(), captor.getAllValues().get(1).getId(),
                    "a paused fire of the first decision must not count as the second one's schedule");
            verify(scheduleStore, never()).deleteSchedule(anyString());
        }

        @Test
        @DisplayName("the derived id is stable per continuation and differs between continuations and conversations")
        void derivedIds() {
            assertEquals(ConversationContinuations.scheduleId(CONVERSATION_ID, 2, "d"),
                    ConversationContinuations.scheduleId(CONVERSATION_ID, 2, "d"));
            assertNotEquals(ConversationContinuations.scheduleId(CONVERSATION_ID, 2, "d"),
                    ConversationContinuations.scheduleId(CONVERSATION_ID, 3, "d"));
            assertNotEquals(ConversationContinuations.scheduleId(CONVERSATION_ID, 2, "d"), ConversationContinuations.scheduleId("other", 2, "d"));
            assertNotEquals(ConversationContinuations.scheduleId(CONVERSATION_ID, 2, "d"),
                    ConversationContinuations.scheduleId(CONVERSATION_ID, 2, "e"),
                    "two decisions of one number are two schedules");
            assertDoesNotThrow(() -> UUID.fromString(ConversationContinuations.scheduleId(CONVERSATION_ID, 2, "d")));
        }

        @Test
        @DisplayName("a turn cancelled before arming removes its stored record, so the sweep cannot revive the job")
        void cancelledBeforeArmingClearsTheRecord() throws Exception {
            var memoryStore = mock(IConversationMemoryStore.class);
            var withStore = new ConversationContinuations(scheduleStore, memoryStore, meters, Clock.fixed(NOW, ZoneOffset.UTC));
            var memory = memoryWith(new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            withStore.decide(memory, Environment.production);
            memory.setCancelled(true);

            assertFalse(withStore.armIfDecided(CONVERSATION_ID, memory, Environment.production));
            verify(memoryStore).withdrawContinuation(eq(CONVERSATION_ID), eq(1),
                    eq((String) stepValue(memory, ConversationContinuations.STEP_DECISION)), anyString());
        }

        @Test
        @DisplayName("disarmDecision withdraws one decision only: its row fenced, its record removed only while it names it, its row deleted by id")
        void disarmDecisionTouchesOnlyItsOwnDecision() throws Exception {
            var memoryStore = mock(IConversationMemoryStore.class);
            var withStore = new ConversationContinuations(scheduleStore, memoryStore, meters, Clock.fixed(NOW, ZoneOffset.UTC));
            var decision = new PendingContinuation(3, 5, "go on", "production", NOW.toEpochMilli(), "mine");
            String rowId = ConversationContinuations.scheduleId(CONVERSATION_ID, 3, "mine");
            doReturn(true).when(scheduleStore).createScheduleIfAbsent(any());
            doReturn(true).when(memoryStore).withdrawContinuation(CONVERSATION_ID, 3, "mine",
                    ConversationContinuations.scheduleId(CONVERSATION_ID, 3, "mine"));

            assertEquals(1, withStore.disarmDecision(CONVERSATION_ID, "agent-1", "user-1", decision));

            var order = inOrder(memoryStore, scheduleStore);
            order.verify(scheduleStore).createScheduleIfAbsent(argThat(row -> rowId.equals(row.getId()) && !row.isEnabled()
                    && ConversationContinuations.DISABLED_WITHDRAWN.equals(row.getDisabledReason())));
            order.verify(memoryStore).withdrawContinuation(CONVERSATION_ID, 3, "mine",
                    ConversationContinuations.scheduleId(CONVERSATION_ID, 3, "mine"));
            order.verify(scheduleStore).deleteSchedule(rowId);
            // Nothing by conversation: a newer decision another node stored stays.
            verify(memoryStore, never()).withdrawContinuations(eq(CONVERSATION_ID), anyLong(), any());
            verify(scheduleStore, never()).deleteSchedulesByName(anyString());
            verify(scheduleStore, never()).readSchedulesByName(anyString(), anyInt());
        }

        @Test
        @DisplayName("disarmDecision whose record a newer decision replaced removes neither that record nor its row")
        void disarmDecisionLeavesANewerDecision() throws Exception {
            var memoryStore = mock(IConversationMemoryStore.class);
            var withStore = new ConversationContinuations(scheduleStore, memoryStore, meters, Clock.fixed(NOW, ZoneOffset.UTC));
            var decision = new PendingContinuation(3, 5, "go on", "production", NOW.toEpochMilli(), "mine");
            doReturn(false).when(scheduleStore).createScheduleIfAbsent(any());
            doReturn(false).when(memoryStore).withdrawContinuation(CONVERSATION_ID, 3, "mine",
                    ConversationContinuations.scheduleId(CONVERSATION_ID, 3, "mine"));

            assertEquals(0, withStore.disarmDecision(CONVERSATION_ID, "agent-1", "user-1", decision));

            verify(scheduleStore).transitionDisabledSchedule(ConversationContinuations.scheduleId(CONVERSATION_ID, 3, "mine"),
                    ConversationContinuations.DISABLED_ARMING, ConversationContinuations.DISABLED_WITHDRAWN);
            verify(scheduleStore, never()).deleteSchedulesByName(anyString());
            verify(scheduleStore, never()).readSchedulesByName(anyString(), anyInt());
            verify(scheduleStore, never()).deleteSchedule(ConversationContinuations.scheduleId(CONVERSATION_ID, 4, "theirs"));
        }

        @Test
        @DisplayName("disarmDecision without a decision withdraws nothing; one whose delete failed is not confirmed")
        void disarmDecisionWithoutADecisionOrWithAFailedDelete() throws Exception {
            var memoryStore = mock(IConversationMemoryStore.class);
            var withStore = new ConversationContinuations(scheduleStore, memoryStore, meters, Clock.fixed(NOW, ZoneOffset.UTC));
            assertEquals(0, withStore.disarmDecision(CONVERSATION_ID, "agent-1", "user-1", null));
            verifyNoInteractions(memoryStore);

            var decision = new PendingContinuation(3, 5, "go on", "production", NOW.toEpochMilli(), "mine");
            doReturn(true).when(scheduleStore).createScheduleIfAbsent(any());
            doThrow(new IResourceStore.ResourceStoreException("down")).when(scheduleStore)
                    .deleteSchedule(ConversationContinuations.scheduleId(CONVERSATION_ID, 3, "mine"));
            assertEquals(ConversationContinuations.WITHDRAWAL_FAILED, withStore.disarmDecision(CONVERSATION_ID, "agent-1", "user-1", decision));
        }

        @Test
        @DisplayName("disarm removes the record before it deletes the rows, and a lost arm's record counts as one withdrawn")
        void disarmClearsTheRecordFirst() throws Exception {
            var memoryStore = mock(IConversationMemoryStore.class);
            var withStore = new ConversationContinuations(scheduleStore, memoryStore, meters, Clock.fixed(NOW, ZoneOffset.UTC));
            doReturn(true).when(memoryStore).withdrawContinuations(eq(CONVERSATION_ID), anyLong(), any());
            listing(row("spent", false));

            assertEquals(1, withStore.disarm(CONVERSATION_ID), "the crashed job's continuation was pending all the same");

            var order = inOrder(memoryStore, scheduleStore);
            order.verify(memoryStore).withdrawContinuations(eq(CONVERSATION_ID), anyLong(), any());
            order.verify(scheduleStore).deleteSchedule("spent");
        }

        @Test
        @DisplayName("disarm of a conversation with neither a record nor a pending row withdraws nothing")
        void disarmWithNothingPending() throws Exception {
            var memoryStore = mock(IConversationMemoryStore.class);
            var withStore = new ConversationContinuations(scheduleStore, memoryStore, meters, Clock.fixed(NOW, ZoneOffset.UTC));
            doReturn(false).when(memoryStore).withdrawContinuations(eq(CONVERSATION_ID), anyLong(), any());

            assertEquals(0, withStore.disarm(CONVERSATION_ID));
        }

        @Test
        @DisplayName("a record that cannot be removed does not stop disarm from deleting the rows, but it reports the withdrawal failed")
        void disarmSurvivesARecordFailure() throws Exception {
            var memoryStore = mock(IConversationMemoryStore.class);
            var withStore = new ConversationContinuations(scheduleStore, memoryStore, meters, Clock.fixed(NOW, ZoneOffset.UTC));
            doThrow(new IResourceStore.ResourceStoreException("down")).when(memoryStore).withdrawContinuations(eq(CONVERSATION_ID), anyLong(), any());
            listing(row("armed", true));

            assertEquals(ConversationContinuations.WITHDRAWAL_FAILED, withStore.disarm(CONVERSATION_ID),
                    "the stored decision is still there: a cancel must not be confirmed");
            verify(scheduleStore).deleteSchedule("armed");
        }

        @Test
        @DisplayName("a record that cannot be removed still reports the withdrawal failed when the row delete fails too")
        void disarmReportsFailureWhenBothFail() throws Exception {
            var memoryStore = mock(IConversationMemoryStore.class);
            var withStore = new ConversationContinuations(scheduleStore, memoryStore, meters, Clock.fixed(NOW, ZoneOffset.UTC));
            doThrow(new IResourceStore.ResourceStoreException("down")).when(memoryStore).withdrawContinuations(eq(CONVERSATION_ID), anyLong(), any());
            listing(row("armed", true));
            doThrow(new IResourceStore.ResourceStoreException("down")).when(scheduleStore).deleteSchedule("armed");

            assertEquals(ConversationContinuations.WITHDRAWAL_FAILED, withStore.disarm(CONVERSATION_ID),
                    "the stored decision is still armable: not NOTHING_TO_CANCEL");
        }

        @Test
        @DisplayName("a record removal that fails once is retried, so a cancel between two turns still takes the lost arm's record")
        void disarmRetriesTheRecordRemoval() throws Exception {
            var memoryStore = mock(IConversationMemoryStore.class);
            var withStore = new ConversationContinuations(scheduleStore, memoryStore, meters, Clock.fixed(NOW, ZoneOffset.UTC));
            doThrow(new IResourceStore.ResourceStoreException("blip")).doReturn(true).when(memoryStore).withdrawContinuations(eq(CONVERSATION_ID),
                    anyLong(), any());

            assertEquals(1, withStore.disarm(CONVERSATION_ID), "the retry removed the unhandled record");
            verify(memoryStore, times(2)).withdrawContinuations(eq(CONVERSATION_ID), anyLong(), any());
        }

        private static ScheduleConfiguration row(String id, boolean enabled) {
            var row = new ScheduleConfiguration();
            row.setId(id);
            row.setEnabled(enabled);
            return row;
        }

        /** What the conversation's rows read as. */
        private void listing(ScheduleConfiguration... rows) throws Exception {
            doReturn(List.of(rows)).when(scheduleStore).readSchedulesByName(ConversationContinuations.scheduleName(CONVERSATION_ID),
                    ConversationContinuations.FENCE_SCAN_LIMIT);
        }

        @Test
        @DisplayName("a cancel deletes the rows listed before the withdrawal and the ones it covers, not one of a newer epoch")
        void disarmLeavesARowTheWithdrawalDoesNotCover() throws Exception {
            var memoryStore = mock(IConversationMemoryStore.class);
            var withStore = new ConversationContinuations(scheduleStore, memoryStore, meters, Clock.fixed(NOW, ZoneOffset.UTC));
            doReturn(new ContinuationWithdrawal(100, 100, List.of())).when(memoryStore).readContinuationWithdrawal(CONVERSATION_ID);
            doReturn(true).when(memoryStore).withdrawContinuations(eq(CONVERSATION_ID), anyLong(), any());
            var late = row("late-old-arm", true);
            late.setMetadata(Map.of(ConversationContinuations.METADATA_EPOCH_KEY, 99L));
            var successor = row("successor", true);
            successor.setMetadata(Map.of(ConversationContinuations.METADATA_EPOCH_KEY, 100L));
            var name = ConversationContinuations.scheduleName(CONVERSATION_ID);
            // The fence's scan sees one row; the two others are written after it.
            doReturn(List.of(row("before", true))).doReturn(List.of(row("before", true), late, successor)).when(scheduleStore)
                    .readSchedulesByName(name, ConversationContinuations.FENCE_SCAN_LIMIT);

            assertEquals(2, withStore.disarm(CONVERSATION_ID));

            verify(scheduleStore).deleteSchedule("before");
            verify(scheduleStore).deleteSchedule("late-old-arm");
            verify(scheduleStore, never()).deleteSchedule("successor");
            verify(scheduleStore, never()).deleteSchedulesByName(anyString());
        }

        @Test
        @DisplayName("the end of a conversation deletes its schedules by name")
        void disarmEndedDeletesByName() throws Exception {
            var memoryStore = mock(IConversationMemoryStore.class);
            var withStore = new ConversationContinuations(scheduleStore, memoryStore, meters, Clock.fixed(NOW, ZoneOffset.UTC));

            withStore.disarmEnded(CONVERSATION_ID);

            verify(scheduleStore).deleteSchedulesByName(ConversationContinuations.scheduleName(CONVERSATION_ID));
        }

        private PendingContinuationCandidate storedDecision() {
            return new PendingContinuationCandidate(CONVERSATION_ID, "agent-1", "user-1", ConversationState.READY,
                    new PendingContinuation(2, 5, "go on", "production", NOW.toEpochMilli(), "decision-2"));
        }

        @Test
        @DisplayName("disarm takes the stored decision's row, disabled as withdrawn, before it removes the record")
        void disarmFencesTheDecisionBeforeTheRecordGoes() throws Exception {
            var memoryStore = mock(IConversationMemoryStore.class);
            var withStore = new ConversationContinuations(scheduleStore, memoryStore, meters, Clock.fixed(NOW, ZoneOffset.UTC));
            doReturn(storedDecision()).when(memoryStore).readPendingContinuation(CONVERSATION_ID);
            doReturn(true).when(memoryStore).withdrawContinuations(eq(CONVERSATION_ID), anyLong(), any());

            var written = new ArrayList<ScheduleConfiguration>();
            doAnswer(inv -> written.add(inv.getArgument(0))).when(scheduleStore).createScheduleIfAbsent(any());
            doAnswer(inv -> written).when(scheduleStore).readSchedulesByName(ConversationContinuations.scheduleName(CONVERSATION_ID),
                    ConversationContinuations.FENCE_SCAN_LIMIT);

            assertEquals(1, withStore.disarm(CONVERSATION_ID));

            var captor = ArgumentCaptor.forClass(ScheduleConfiguration.class);
            var order = inOrder(memoryStore, scheduleStore);
            order.verify(scheduleStore).createScheduleIfAbsent(captor.capture());
            order.verify(memoryStore).withdrawContinuations(eq(CONVERSATION_ID), anyLong(), any());
            order.verify(scheduleStore).deleteSchedule(ConversationContinuations.scheduleId(CONVERSATION_ID, 2, "decision-2"));
            ScheduleConfiguration marker = captor.getValue();
            assertEquals(ConversationContinuations.scheduleId(CONVERSATION_ID, 2, "decision-2"), marker.getId());
            assertFalse(marker.isEnabled());
            assertNull(marker.getNextFire());
            assertEquals(ConversationContinuations.DISABLED_WITHDRAWN, marker.getDisabledReason());
            assertEquals("user-1", marker.getUserId(), "erasure by user finds it");
        }

        @Test
        @DisplayName("when a recovery's row exists already, disarm moves it from arming to withdrawn")
        void disarmFencesARecoveringRow() throws Exception {
            var memoryStore = mock(IConversationMemoryStore.class);
            var withStore = new ConversationContinuations(scheduleStore, memoryStore, meters, Clock.fixed(NOW, ZoneOffset.UTC));
            doReturn(storedDecision()).when(memoryStore).readPendingContinuation(CONVERSATION_ID);
            doReturn(false).when(scheduleStore).createScheduleIfAbsent(any());
            String id = ConversationContinuations.scheduleId(CONVERSATION_ID, 2, "decision-2");

            withStore.disarm(CONVERSATION_ID);

            var order = inOrder(memoryStore, scheduleStore);
            order.verify(scheduleStore).transitionDisabledSchedule(id, ConversationContinuations.DISABLED_ARMING,
                    ConversationContinuations.DISABLED_WITHDRAWN);
            order.verify(memoryStore).withdrawContinuations(eq(CONVERSATION_ID), anyLong(), any());
        }

        @Test
        @DisplayName("disarm also fences a recovery of an older decision a newer turn replaced, and leaves other rows alone")
        void disarmFencesEveryRecoveryInFlight() throws Exception {
            var memoryStore = mock(IConversationMemoryStore.class);
            var withStore = new ConversationContinuations(scheduleStore, memoryStore, meters, Clock.fixed(NOW, ZoneOffset.UTC));
            doReturn(storedDecision()).when(memoryStore).readPendingContinuation(CONVERSATION_ID);
            var olderRecovery = new ScheduleConfiguration();
            olderRecovery.setId("older-recovery");
            olderRecovery.setEnabled(false);
            olderRecovery.setDisabledReason(ConversationContinuations.DISABLED_ARMING);
            var armed = new ScheduleConfiguration();
            armed.setId("armed");
            armed.setEnabled(true);
            var spent = new ScheduleConfiguration();
            spent.setId("spent");
            spent.setEnabled(false);
            doReturn(List.of(olderRecovery, armed, spent)).when(scheduleStore)
                    .readSchedulesByName(ConversationContinuations.scheduleName(CONVERSATION_ID), ConversationContinuations.FENCE_SCAN_LIMIT);

            withStore.disarm(CONVERSATION_ID);

            var order = inOrder(memoryStore, scheduleStore);
            order.verify(scheduleStore).transitionDisabledSchedule("older-recovery", ConversationContinuations.DISABLED_ARMING,
                    ConversationContinuations.DISABLED_WITHDRAWN);
            order.verify(memoryStore).withdrawContinuations(eq(CONVERSATION_ID), anyLong(), any());
            verify(scheduleStore, never()).transitionDisabledSchedule(eq("armed"), any(), any());
            verify(scheduleStore, never()).transitionDisabledSchedule(eq("spent"), any(), any());
        }

        @Test
        @DisplayName("a fence the store keeps refusing is reported as a failed withdrawal, but the record and rows still go")
        void disarmReportsAFailedFence() throws Exception {
            var memoryStore = mock(IConversationMemoryStore.class);
            var withStore = new ConversationContinuations(scheduleStore, memoryStore, meters, Clock.fixed(NOW, ZoneOffset.UTC));
            doThrow(new IResourceStore.ResourceStoreException("down")).when(memoryStore).readPendingContinuation(CONVERSATION_ID);
            doReturn(true).when(memoryStore).withdrawContinuations(eq(CONVERSATION_ID), anyLong(), any());

            listing(row("armed", true));

            assertEquals(ConversationContinuations.WITHDRAWAL_FAILED, withStore.disarm(CONVERSATION_ID));
            verify(memoryStore, times(ConversationContinuations.ARM_ATTEMPTS)).readPendingContinuation(CONVERSATION_ID);
            verify(memoryStore).withdrawContinuations(eq(CONVERSATION_ID), anyLong(), any());
            verify(scheduleStore).deleteSchedule("armed");
        }

        @Test
        @DisplayName("a decided record the fence read counts as withdrawn even when a recovery removed it before the cancel's clear")
        void disarmCountsTheFencedDecisionAfterARecoveryClearedIt() throws Exception {
            var memoryStore = mock(IConversationMemoryStore.class);
            var withStore = new ConversationContinuations(scheduleStore, memoryStore, meters, Clock.fixed(NOW, ZoneOffset.UTC));
            // The fence read the unhandled record and wrote the withdrawn row; a recovery,
            // finding that row fenced, removed the record before this cancel's own clear.
            doReturn(storedDecision()).when(memoryStore).readPendingContinuation(CONVERSATION_ID);
            doReturn(false).when(memoryStore).withdrawContinuations(eq(CONVERSATION_ID), anyLong(), any());
            listing(row("spent", false));

            assertEquals(1, withStore.disarm(CONVERSATION_ID), "a decided continuation was withdrawn");
        }

        @Test
        @DisplayName("a failed delete with no row left that can fire still counts a lost arm's withdrawn decision")
        void disarmWithAFailedDeleteCountsTheLostArm() throws Exception {
            var memoryStore = mock(IConversationMemoryStore.class);
            var withStore = new ConversationContinuations(scheduleStore, memoryStore, meters, Clock.fixed(NOW, ZoneOffset.UTC));
            String name = ConversationContinuations.scheduleName(CONVERSATION_ID);
            doReturn(true).when(memoryStore).withdrawContinuations(eq(CONVERSATION_ID), anyLong(), any());
            listing(row("spent", false));
            doThrow(new IResourceStore.ResourceStoreException("down")).when(scheduleStore).deleteSchedule("spent");

            assertEquals(1, withStore.disarm(CONVERSATION_ID), "the record is gone and nothing can fire: the decision was withdrawn");
        }

        @Test
        @DisplayName("a record the fence read as handled, already cleared, with no pending row, withdraws nothing")
        void disarmDoesNotCountAHandledRecord() throws Exception {
            var memoryStore = mock(IConversationMemoryStore.class);
            var withStore = new ConversationContinuations(scheduleStore, memoryStore, meters, Clock.fixed(NOW, ZoneOffset.UTC));
            doReturn(new PendingContinuationCandidate(CONVERSATION_ID, "agent-1", "user-1", ConversationState.READY,
                    new PendingContinuation(2, 5, "go on", "production", null, "decision-2"))).when(memoryStore)
                    .readPendingContinuation(CONVERSATION_ID);
            doReturn(false).when(memoryStore).clearPendingContinuation(CONVERSATION_ID, null, null);

            assertEquals(0, withStore.disarm(CONVERSATION_ID), "a finished job's cancel still finds nothing to cancel");
        }

        /**
         * The arm of {@code memory}'s decision, with an outbox store, finding its row
         * there already.
         */
        private String existingRowOf(IConversationMemory memory, IConversationMemoryStore memoryStore, boolean recordNamesIt)
                throws Exception {
            String decision = (String) stepValue(memory, ConversationContinuations.STEP_DECISION);
            doReturn(false).when(scheduleStore).createScheduleIfAbsent(any());
            doReturn(new PendingContinuationCandidate(CONVERSATION_ID, "agent-1", "user-1", ConversationState.READY,
                    new PendingContinuation(1, 4, "", "production", NOW.toEpochMilli(), recordNamesIt ? decision : "newer-decision")))
                    .when(memoryStore).readPendingContinuation(CONVERSATION_ID);
            return ConversationContinuations.scheduleId(CONVERSATION_ID, 1, decision);
        }

        private ScheduleConfiguration rowWith(String id, boolean enabled, String disabledReason) {
            var row = new ScheduleConfiguration();
            row.setId(id);
            row.setEnabled(enabled);
            row.setDisabledReason(disabledReason);
            return row;
        }

        @Test
        @DisplayName("a recovery's disabled row the arm finds is enabled by the arm, from arming only, while the record names it")
        void armEnablesARecoveryRow() throws Exception {
            var memoryStore = mock(IConversationMemoryStore.class);
            var withStore = new ConversationContinuations(scheduleStore, memoryStore, meters, Clock.fixed(NOW, ZoneOffset.UTC));
            var memory = memoryWith(new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            withStore.decide(memory, Environment.production);
            String id = existingRowOf(memory, memoryStore, true);
            doReturn(rowWith(id, false, ConversationContinuations.DISABLED_ARMING)).when(scheduleStore).readScheduleFromPrimary(id);
            doReturn(true).when(scheduleStore).transitionDisabledSchedule(id, ConversationContinuations.DISABLED_ARMING, null);

            assertTrue(withStore.armIfDecided(CONVERSATION_ID, memory, Environment.production));

            var order = inOrder(memoryStore, scheduleStore);
            order.verify(scheduleStore).readScheduleFromPrimary(id);
            order.verify(memoryStore).readPendingContinuation(CONVERSATION_ID);
            order.verify(scheduleStore).transitionDisabledSchedule(id, ConversationContinuations.DISABLED_ARMING, null);
            verify(scheduleStore, never()).updateSchedule(anyString(), any());
            assertEquals(1.0, meters.counter(ConversationContinuations.METRIC_SCHEDULED).count());
        }

        @Test
        @DisplayName("a row a cancel fenced is never armed by the arm, and the arm reports nothing scheduled")
        void armNeverEnablesAWithdrawnRow() throws Exception {
            var memoryStore = mock(IConversationMemoryStore.class);
            var withStore = new ConversationContinuations(scheduleStore, memoryStore, meters, Clock.fixed(NOW, ZoneOffset.UTC));
            var memory = memoryWith(new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            withStore.decide(memory, Environment.production);
            String id = existingRowOf(memory, memoryStore, true);
            doReturn(false).when(scheduleStore).transitionDisabledSchedule(id, ConversationContinuations.DISABLED_ARMING, null);
            doReturn(rowWith(id, false, ConversationContinuations.DISABLED_WITHDRAWN)).when(scheduleStore).readScheduleFromPrimary(id);

            assertFalse(withStore.armIfDecided(CONVERSATION_ID, memory, Environment.production));
            assertEquals(0.0, meters.counter(ConversationContinuations.METRIC_SCHEDULED).count());
            assertEquals(1.0, refused(ConversationContinuations.REASON_INTERRUPTED));
        }

        @Test
        @DisplayName("a recovery's row is not enabled by the arm once the record names another decision")
        void armLeavesARecoveryRowWhoseRecordMovedOn() throws Exception {
            var memoryStore = mock(IConversationMemoryStore.class);
            var withStore = new ConversationContinuations(scheduleStore, memoryStore, meters, Clock.fixed(NOW, ZoneOffset.UTC));
            var memory = memoryWith(new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            withStore.decide(memory, Environment.production);
            String id = existingRowOf(memory, memoryStore, false);
            doReturn(rowWith(id, false, ConversationContinuations.DISABLED_ARMING)).when(scheduleStore).readScheduleFromPrimary(id);

            assertFalse(withStore.armIfDecided(CONVERSATION_ID, memory, Environment.production));
            verify(scheduleStore, never()).transitionDisabledSchedule(anyString(), any(), any());
            assertEquals(0.0, meters.counter(ConversationContinuations.METRIC_SCHEDULED).count());
        }

        @Test
        @DisplayName("a row already enabled (the sweep or an earlier attempt armed it) counts as armed")
        void armCountsAnEnabledRow() throws Exception {
            var memoryStore = mock(IConversationMemoryStore.class);
            var withStore = new ConversationContinuations(scheduleStore, memoryStore, meters, Clock.fixed(NOW, ZoneOffset.UTC));
            var memory = memoryWith(new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            withStore.decide(memory, Environment.production);
            String id = existingRowOf(memory, memoryStore, true);
            doReturn(false).when(scheduleStore).transitionDisabledSchedule(id, ConversationContinuations.DISABLED_ARMING, null);
            doReturn(rowWith(id, true, null)).when(scheduleStore).readScheduleFromPrimary(id);

            assertTrue(withStore.armIfDecided(CONVERSATION_ID, memory, Environment.production));
        }

        @Test
        @DisplayName("sweep off: a write that landed but reported a failure is armed, even when the outbox cannot be read")
        void landedWriteCountsWithoutTheOutboxRead() throws Exception {
            var publisher = mock(UserEventPublisher.class);
            var memoryStore = mock(IConversationMemoryStore.class);
            var withStore = new ConversationContinuations(scheduleStore, memoryStore, meters, Clock.fixed(NOW, ZoneOffset.UTC));
            withStore.userEventPublisher = publisher;
            withStore.recoveryEnabled = false;
            var memory = memoryWith(new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            withStore.decide(memory, Environment.production);
            String id = ConversationContinuations.scheduleId(CONVERSATION_ID, 1,
                    (String) stepValue(memory, ConversationContinuations.STEP_DECISION));
            // The first insert committed and then reported an error; the retry finds the
            // row.
            doThrow(new IResourceStore.ResourceStoreException("lost reply")).doReturn(false).when(scheduleStore).createScheduleIfAbsent(any());
            doReturn(rowWith(id, true, null)).when(scheduleStore).readScheduleFromPrimary(id);
            doThrow(new IResourceStore.ResourceStoreException("outbox down")).when(memoryStore).readPendingContinuation(CONVERSATION_ID);

            assertTrue(withStore.armIfDecided(CONVERSATION_ID, memory, Environment.production));

            verify(memoryStore, never()).clearPendingContinuation(anyString(), any(), any());
            verify(publisher, never()).publish(any(), any());
            assertEquals(0.0, refused(ConversationContinuations.REASON_SCHEDULE_FAILED));
        }

        @Test
        @DisplayName("sweep off: an existing row whose state cannot be read is not reported as the end of the job")
        void existingRowOfUnknownStateIsNotAnnounced() throws Exception {
            var publisher = mock(UserEventPublisher.class);
            var memoryStore = mock(IConversationMemoryStore.class);
            var withStore = new ConversationContinuations(scheduleStore, memoryStore, meters, Clock.fixed(NOW, ZoneOffset.UTC));
            withStore.userEventPublisher = publisher;
            withStore.recoveryEnabled = false;
            var memory = memoryWith(new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            withStore.decide(memory, Environment.production);
            String id = ConversationContinuations.scheduleId(CONVERSATION_ID, 1,
                    (String) stepValue(memory, ConversationContinuations.STEP_DECISION));
            doThrow(new IResourceStore.ResourceStoreException("lost reply")).doReturn(false).when(scheduleStore).createScheduleIfAbsent(any());
            doThrow(new IResourceStore.ResourceStoreException("schedules down")).when(scheduleStore).readScheduleFromPrimary(id);

            assertFalse(withStore.armIfDecided(CONVERSATION_ID, memory, Environment.production));

            // The row may well fire: the decision is neither retired nor announced as
            // ended.
            verify(memoryStore, never()).clearPendingContinuation(anyString(), any(), any());
            verify(publisher, never()).publish(any(), any());
        }
    }

    @Nested
    @DisplayName("recover — arming a decided continuation the crash left unarmed (#1180)")
    class Recover {

        private static final String DECISION = "decision-2";
        private IConversationMemoryStore memoryStore;
        private ConversationContinuations recovering;

        @BeforeEach
        void setUpRecovery() {
            memoryStore = mock(IConversationMemoryStore.class);
            recovering = new ConversationContinuations(scheduleStore, memoryStore, meters, Clock.fixed(NOW, ZoneOffset.UTC));
        }

        private PendingContinuationCandidate candidate(ConversationState state) {
            return new PendingContinuationCandidate(CONVERSATION_ID, "agent-1", "user-1", state,
                    new PendingContinuation(2, 5, "go on", "production", NOW.minusSeconds(600).toEpochMilli(), DECISION));
        }

        private double recovered() {
            var counter = meters.find(ConversationContinuations.METRIC_RECOVERED).counter();
            return counter == null ? 0 : counter.count();
        }

        private final String rowId = ConversationContinuations.scheduleId(CONVERSATION_ID, 2, DECISION);

        /** The stored record still names the candidate's decision. */
        private void recordStillThere() throws Exception {
            doReturn(candidate(ConversationState.READY)).when(memoryStore).readPendingContinuation(CONVERSATION_ID);
        }

        /** The row as {@code readSchedule} returns it. */
        private void row(boolean enabled, String disabledReason) throws Exception {
            var row = new ScheduleConfiguration();
            row.setId(rowId);
            row.setEnabled(enabled);
            row.setDisabledReason(disabledReason);
            doReturn(row).when(scheduleStore).readScheduleFromPrimary(rowId);
        }

        @Test
        @DisplayName("a missing schedule is written once under the derived id, for the owner, with the stored input and cap")
        void armsTheMissingSchedule() throws Exception {
            doReturn(true).when(scheduleStore).createScheduleIfAbsent(any());
            recordStillThere();
            doReturn(true).when(scheduleStore).transitionDisabledSchedule(rowId, ConversationContinuations.DISABLED_ARMING, null);
            doReturn(true).when(memoryStore).markPendingContinuationHandled(CONVERSATION_ID, 2, DECISION);

            assertEquals(ConversationContinuations.Recovery.RECOVERED, recovering.recover(candidate(ConversationState.READY)));

            var captor = ArgumentCaptor.forClass(ScheduleConfiguration.class);
            verify(scheduleStore).createScheduleIfAbsent(captor.capture());
            ScheduleConfiguration schedule = captor.getValue();
            assertFalse(schedule.isEnabled(), "written disabled: nothing fires it before the record is checked");
            assertEquals(ConversationContinuations.DISABLED_ARMING, schedule.getDisabledReason());
            var order = inOrder(scheduleStore, memoryStore);
            order.verify(scheduleStore).createScheduleIfAbsent(any());
            order.verify(memoryStore).readPendingContinuation(CONVERSATION_ID);
            order.verify(scheduleStore).transitionDisabledSchedule(rowId, ConversationContinuations.DISABLED_ARMING, null);
            order.verify(memoryStore).markPendingContinuationHandled(CONVERSATION_ID, 2, DECISION);
            assertEquals(ConversationContinuations.scheduleId(CONVERSATION_ID, 2, DECISION), schedule.getId());
            assertEquals(ConversationContinuations.scheduleName(CONVERSATION_ID), schedule.getName());
            assertEquals("user-1", schedule.getUserId(), "the fire runs only for the conversation's owner");
            assertEquals("agent-1", schedule.getAgentId());
            assertEquals("production", schedule.getEnvironment());
            assertEquals("go on", schedule.getMessage());
            assertEquals(NOW, schedule.getNextFire());
            assertEquals(2, schedule.getMetadata().get(ConversationContinuations.METADATA_NUMBER_KEY));
            assertEquals(5, schedule.getMetadata().get(ConversationContinuations.METADATA_MAX_KEY));
            assertEquals(DECISION, schedule.getMetadata().get(ConversationContinuations.METADATA_DECISION_KEY));
            assertTrue(ConversationContinuations.isContinuationSchedule(schedule.getMetadata()));
            verify(scheduleStore, never()).deleteSchedule(anyString());
            assertEquals(1.0, recovered());
        }

        @Test
        @DisplayName("an armed continuation is left alone: nothing written, nothing deleted, the record marked handled")
        void alreadyArmed() throws Exception {
            doReturn(false).when(scheduleStore).createScheduleIfAbsent(any());
            recordStillThere();
            row(true, null);
            doReturn(true).when(memoryStore).markPendingContinuationHandled(CONVERSATION_ID, 2, DECISION);

            assertEquals(ConversationContinuations.Recovery.ALREADY_ARMED, recovering.recover(candidate(ConversationState.READY)));

            verify(memoryStore).markPendingContinuationHandled(CONVERSATION_ID, 2, DECISION);
            verify(scheduleStore, never()).deleteSchedule(anyString());
            verify(scheduleStore, never()).deleteSchedulesByName(anyString());
            assertEquals(0.0, recovered());
        }

        @Test
        @DisplayName("a conversation without a descriptor yet (its start may still write it) arms nothing and keeps its record")
        void noDescriptorYet() throws Exception {
            var descriptors = mock(IConversationDescriptorStore.class);
            recovering.conversationDescriptorStore = descriptors;
            doThrow(new IResourceStore.ResourceNotFoundException("none")).when(descriptors).readDescriptorFromPrimary(CONVERSATION_ID, 0);
            doThrow(new IResourceStore.ResourceNotFoundException("none")).when(descriptors).readDescriptorWithHistory(CONVERSATION_ID, 0);

            assertEquals(ConversationContinuations.Recovery.AWAITING_DESCRIPTOR, recovering.recover(candidate(ConversationState.READY)));

            verify(scheduleStore, never()).createScheduleIfAbsent(any());
            verify(scheduleStore, never()).transitionDisabledSchedule(anyString(), any(), any());
            verify(memoryStore, never()).clearPendingContinuation(anyString(), any(), any());
            verify(memoryStore, never()).markPendingContinuationHandled(anyString(), anyInt(), any());
            assertEquals(0.0, recovered());
        }

        @Test
        @DisplayName("a start that stalled before its descriptor and stopped after it, before its arm: the next pass recovers the job")
        void startStalledBeforeItsDescriptorAndStoppedBeforeItsArm() throws Exception {
            var descriptors = mock(IConversationDescriptorStore.class);
            recovering.conversationDescriptorStore = descriptors;
            // First pass: the start has stored the memory and its decision, not the
            // descriptor yet.
            doThrow(new IResourceStore.ResourceNotFoundException("none")).when(descriptors).readDescriptorFromPrimary(CONVERSATION_ID, 0);
            doThrow(new IResourceStore.ResourceNotFoundException("none")).when(descriptors).readDescriptorWithHistory(CONVERSATION_ID, 0);
            assertEquals(ConversationContinuations.Recovery.AWAITING_DESCRIPTOR, recovering.recover(candidate(ConversationState.READY)));

            // The start then wrote the descriptor, and its node stopped before the arm:
            // the record it left is all there is of the job.
            doReturn(new ConversationDescriptor()).when(descriptors).readDescriptorFromPrimary(CONVERSATION_ID, 0);
            doReturn(true).when(scheduleStore).createScheduleIfAbsent(any());
            recordStillThere();
            doReturn(true).when(scheduleStore).transitionDisabledSchedule(rowId, ConversationContinuations.DISABLED_ARMING, null);
            doReturn(true).when(memoryStore).markPendingContinuationHandled(CONVERSATION_ID, 2, DECISION);

            assertEquals(ConversationContinuations.Recovery.RECOVERED, recovering.recover(candidate(ConversationState.READY)));
            verify(memoryStore, never()).clearPendingContinuation(anyString(), any(), any());
            assertEquals(1.0, recovered());
        }

        @Test
        @DisplayName("a decision still without a descriptor a day on is dropped: its start stopped, and nothing can arm it")
        void descriptorThatNeverAppearsIsDroppedAfterTheLimit() throws Exception {
            var descriptors = mock(IConversationDescriptorStore.class);
            recovering.conversationDescriptorStore = descriptors;
            doThrow(new IResourceStore.ResourceNotFoundException("none")).when(descriptors).readDescriptorFromPrimary(CONVERSATION_ID, 0);
            doThrow(new IResourceStore.ResourceNotFoundException("none")).when(descriptors).readDescriptorWithHistory(CONVERSATION_ID, 0);
            long decidedAt = NOW.minus(ConversationContinuations.DESCRIPTOR_WAIT_LIMIT).minusSeconds(1).toEpochMilli();
            var old = new PendingContinuationCandidate(CONVERSATION_ID, "agent-1", "user-1", ConversationState.READY,
                    new PendingContinuation(2, 5, "go on", "production", decidedAt, DECISION));

            assertEquals(ConversationContinuations.Recovery.NO_DESCRIPTOR, recovering.recover(old));

            verify(memoryStore).clearPendingContinuation(CONVERSATION_ID, 2, DECISION);
            verify(scheduleStore, never()).createScheduleIfAbsent(any());
        }

        @Test
        @DisplayName("a start may write its descriptor only within half the sweep's wait limit of its decision")
        void descriptorPublishWindowIsHalfTheWaitLimit() {
            assertEquals(ConversationContinuations.DESCRIPTOR_WAIT_LIMIT.dividedBy(2), ConversationContinuations.DESCRIPTOR_PUBLISH_LIMIT);
            var memory = mock(IConversationMemory.class);
            long decidedAt = NOW.toEpochMilli();
            doReturn(new PendingContinuation(1, 5, "go on", "production", decidedAt, DECISION)).when(memory).getPendingContinuation();

            assertFalse(ConversationContinuations.descriptorWindowClosed(memory,
                    decidedAt + ConversationContinuations.DESCRIPTOR_PUBLISH_LIMIT.toMillis()));
            assertTrue(ConversationContinuations.descriptorWindowClosed(memory,
                    decidedAt + ConversationContinuations.DESCRIPTOR_PUBLISH_LIMIT.toMillis() + 1));

            // On the component's own clock, the one that stamps decidedAt.
            doReturn(new PendingContinuation(1, 5, "go on", "production",
                    NOW.minus(ConversationContinuations.DESCRIPTOR_PUBLISH_LIMIT).minusSeconds(1).toEpochMilli(), DECISION)).when(memory)
                    .getPendingContinuation();
            assertTrue(recovering.descriptorWindowClosed(memory));
            doReturn(new PendingContinuation(1, 5, "go on", "production", NOW.toEpochMilli(), DECISION)).when(memory).getPendingContinuation();
            assertFalse(recovering.descriptorWindowClosed(memory));

            doReturn(null).when(memory).getPendingContinuation();
            assertFalse(ConversationContinuations.descriptorWindowClosed(memory, Long.MAX_VALUE), "a start that decided nothing");
            assertFalse(ConversationContinuations.descriptorWindowClosed(null, Long.MAX_VALUE));
        }

        @Test
        @DisplayName("a conversation whose descriptor was deleted arms nothing, and its record is removed")
        void deletedDescriptor() throws Exception {
            var descriptors = mock(IConversationDescriptorStore.class);
            recovering.conversationDescriptorStore = descriptors;
            doThrow(new IResourceStore.ResourceNotFoundException("none")).when(descriptors).readDescriptorFromPrimary(CONVERSATION_ID, 0);
            // A soft delete archived it.
            doReturn(new ConversationDescriptor()).when(descriptors).readDescriptorWithHistory(CONVERSATION_ID, 0);

            assertEquals(ConversationContinuations.Recovery.NO_DESCRIPTOR, recovering.recover(candidate(ConversationState.READY)));

            verify(descriptors, times(2)).readDescriptorFromPrimary(CONVERSATION_ID, 0);
            verify(scheduleStore, never()).createScheduleIfAbsent(any());
            verify(memoryStore).clearPendingContinuation(CONVERSATION_ID, 2, DECISION);
            assertEquals(0.0, recovered());
        }

        @Test
        @DisplayName("a descriptor written between the primary read and the history read is live, not deleted: the job is recovered")
        void descriptorWrittenBetweenTheReads() throws Exception {
            var descriptors = mock(IConversationDescriptorStore.class);
            recovering.conversationDescriptorStore = descriptors;
            doThrow(new IResourceStore.ResourceNotFoundException("not yet")).doReturn(new ConversationDescriptor()).when(descriptors)
                    .readDescriptorFromPrimary(CONVERSATION_ID, 0);
            doReturn(new ConversationDescriptor()).when(descriptors).readDescriptorWithHistory(CONVERSATION_ID, 0);
            doReturn(true).when(scheduleStore).createScheduleIfAbsent(any());
            recordStillThere();
            doReturn(true).when(scheduleStore).transitionDisabledSchedule(rowId, ConversationContinuations.DISABLED_ARMING, null);
            doReturn(true).when(memoryStore).markPendingContinuationHandled(CONVERSATION_ID, 2, DECISION);

            assertEquals(ConversationContinuations.Recovery.RECOVERED, recovering.recover(candidate(ConversationState.READY)));
            verify(memoryStore, never()).clearPendingContinuation(anyString(), any(), any());
        }

        @Test
        @DisplayName("a descriptor store that fails is no answer: nothing armed, the record stays for the next sweep")
        void descriptorStoreFailure() throws Exception {
            var descriptors = mock(IConversationDescriptorStore.class);
            recovering.conversationDescriptorStore = descriptors;
            doThrow(new IResourceStore.ResourceStoreException("down")).when(descriptors).readDescriptorFromPrimary(CONVERSATION_ID, 0);

            assertThrows(IResourceStore.ResourceStoreException.class, () -> recovering.recover(candidate(ConversationState.READY)));

            verify(scheduleStore, never()).createScheduleIfAbsent(any());
            verify(memoryStore, never()).clearPendingContinuation(anyString(), any(), any());
        }

        @Test
        @DisplayName("a descriptor a lagging replica has not applied yet is read from the primary: the decision is recovered, not dropped")
        void descriptorReadFromThePrimary() throws Exception {
            var descriptors = mock(IConversationDescriptorStore.class);
            recovering.conversationDescriptorStore = descriptors;
            lenient().doThrow(new IResourceStore.ResourceNotFoundException("not on this replica yet")).when(descriptors)
                    .readDescriptor(CONVERSATION_ID, 0);
            doReturn(new ConversationDescriptor()).when(descriptors).readDescriptorFromPrimary(CONVERSATION_ID, 0);
            doReturn(true).when(scheduleStore).createScheduleIfAbsent(any());
            recordStillThere();
            doReturn(true).when(scheduleStore).transitionDisabledSchedule(rowId, ConversationContinuations.DISABLED_ARMING, null);
            doReturn(true).when(memoryStore).markPendingContinuationHandled(CONVERSATION_ID, 2, DECISION);

            assertEquals(ConversationContinuations.Recovery.RECOVERED, recovering.recover(candidate(ConversationState.READY)));
            verify(memoryStore, never()).clearPendingContinuation(anyString(), any(), any());
        }

        @Test
        @DisplayName("a conversation with its descriptor is recovered as before")
        void withDescriptor() throws Exception {
            var descriptors = mock(IConversationDescriptorStore.class);
            recovering.conversationDescriptorStore = descriptors;
            doReturn(new ConversationDescriptor()).when(descriptors).readDescriptorFromPrimary(CONVERSATION_ID, 0);
            doReturn(true).when(scheduleStore).createScheduleIfAbsent(any());
            recordStillThere();
            doReturn(true).when(scheduleStore).transitionDisabledSchedule(rowId, ConversationContinuations.DISABLED_ARMING, null);
            doReturn(true).when(memoryStore).markPendingContinuationHandled(CONVERSATION_ID, 2, DECISION);

            assertEquals(ConversationContinuations.Recovery.RECOVERED, recovering.recover(candidate(ConversationState.READY)));
        }

        @Test
        @DisplayName("an ended or paused conversation is not revived: no schedule, and its record is removed")
        void notReady() throws Exception {
            for (ConversationState state : List.of(ConversationState.ENDED, ConversationState.AWAITING_HUMAN,
                    ConversationState.EXECUTION_INTERRUPTED)) {
                assertEquals(ConversationContinuations.Recovery.NOT_READY, recovering.recover(candidate(state)), state.name());
            }
            verify(scheduleStore, never()).createScheduleIfAbsent(any());
            verify(memoryStore, times(3)).clearPendingContinuation(CONVERSATION_ID, 2, DECISION);
        }

        @Test
        @DisplayName("a record withdrawn or replaced before the check (cancel, end, newer turn) never enables the sweep's row")
        void superseded() throws Exception {
            doReturn(true).when(scheduleStore).createScheduleIfAbsent(any());
            doReturn(null).when(memoryStore).readPendingContinuation(CONVERSATION_ID);
            doReturn(true).when(scheduleStore).transitionDisabledSchedule(rowId, ConversationContinuations.DISABLED_ARMING,
                    ConversationContinuations.DISABLED_ABANDONED);

            assertEquals(ConversationContinuations.Recovery.SUPERSEDED, recovering.recover(candidate(ConversationState.READY)));

            verify(scheduleStore, never()).transitionDisabledSchedule(anyString(), any(), isNull());
            var order = inOrder(scheduleStore);
            order.verify(scheduleStore).transitionDisabledSchedule(rowId, ConversationContinuations.DISABLED_ARMING,
                    ConversationContinuations.DISABLED_ABANDONED);
            order.verify(scheduleStore).deleteSchedule(rowId);
            verify(memoryStore, never()).markPendingContinuationHandled(anyString(), anyInt(), any());
            assertEquals(0.0, recovered());
        }

        @Test
        @DisplayName("a delete of the never-enabled row that fails leaves a row that cannot fire, and is not an error")
        void supersededDeleteFailureIsHarmless() throws Exception {
            doReturn(true).when(scheduleStore).createScheduleIfAbsent(any());
            doReturn(null).when(memoryStore).readPendingContinuation(CONVERSATION_ID);
            doReturn(true).when(scheduleStore).transitionDisabledSchedule(rowId, ConversationContinuations.DISABLED_ARMING,
                    ConversationContinuations.DISABLED_ABANDONED);
            doThrow(new IResourceStore.ResourceStoreException("down")).when(scheduleStore).deleteSchedule(rowId);

            assertEquals(ConversationContinuations.Recovery.SUPERSEDED, recovering.recover(candidate(ConversationState.READY)));
            verify(scheduleStore, never()).transitionDisabledSchedule(anyString(), any(), isNull());
        }

        @Test
        @DisplayName("a record replaced by another decision of the same number does not let this decision's row fire")
        void replacedByAnotherDecision() throws Exception {
            doReturn(true).when(scheduleStore).createScheduleIfAbsent(any());
            doReturn(new PendingContinuationCandidate(CONVERSATION_ID, "agent-1", "user-1", ConversationState.READY,
                    new PendingContinuation(2, 5, "go on", "production", NOW.toEpochMilli(), "decision-3"))).when(memoryStore)
                    .readPendingContinuation(CONVERSATION_ID);

            assertEquals(ConversationContinuations.Recovery.SUPERSEDED, recovering.recover(candidate(ConversationState.READY)));
            verify(scheduleStore, never()).transitionDisabledSchedule(anyString(), any(), isNull());
        }

        @Test
        @DisplayName("a cancel that fenced the row between the check and the enable wins: the row stays withdrawn and the record goes")
        void fencedBetweenCheckAndEnable() throws Exception {
            doReturn(false).when(scheduleStore).createScheduleIfAbsent(any());
            recordStillThere();
            doReturn(false).when(scheduleStore).transitionDisabledSchedule(rowId, ConversationContinuations.DISABLED_ARMING, null);
            row(false, ConversationContinuations.DISABLED_WITHDRAWN);

            assertEquals(ConversationContinuations.Recovery.SUPERSEDED, recovering.recover(candidate(ConversationState.READY)));
            verify(memoryStore).clearPendingContinuation(CONVERSATION_ID, 2, DECISION);
            verify(memoryStore, never()).markPendingContinuationHandled(anyString(), anyInt(), any());
            assertEquals(0.0, recovered());
        }

        @Test
        @DisplayName("a row a cancel deleted between the check and the enable is not armed again")
        void deletedBetweenCheckAndEnable() throws Exception {
            doReturn(true).when(scheduleStore).createScheduleIfAbsent(any());
            recordStillThere();
            doReturn(false).when(scheduleStore).transitionDisabledSchedule(rowId, ConversationContinuations.DISABLED_ARMING, null);
            doThrow(new IResourceStore.ResourceNotFoundException("gone")).when(scheduleStore).readScheduleFromPrimary(rowId);

            assertEquals(ConversationContinuations.Recovery.SUPERSEDED, recovering.recover(candidate(ConversationState.READY)));
            verify(memoryStore).clearPendingContinuation(CONVERSATION_ID, 2, DECISION);
        }

        @Test
        @DisplayName("a disabled row an interrupted recovery left behind is enabled by the next sweep")
        void finishesAnInterruptedRecovery() throws Exception {
            doReturn(false).when(scheduleStore).createScheduleIfAbsent(any());
            recordStillThere();
            doReturn(true).when(scheduleStore).transitionDisabledSchedule(rowId, ConversationContinuations.DISABLED_ARMING, null);
            doReturn(true).when(memoryStore).markPendingContinuationHandled(CONVERSATION_ID, 2, DECISION);

            assertEquals(ConversationContinuations.Recovery.RECOVERED, recovering.recover(candidate(ConversationState.READY)));
            assertEquals(1.0, recovered());
        }

        @Test
        @DisplayName("a row enabled before a turn took the record stays armed: a claimed row keeps its retry, its fire decides")
        void enabledThenRecordTakenStaysArmed() throws Exception {
            doReturn(true).when(scheduleStore).createScheduleIfAbsent(any());
            recordStillThere();
            doReturn(true).when(scheduleStore).transitionDisabledSchedule(rowId, ConversationContinuations.DISABLED_ARMING, null);
            // The poller claimed the row and its turn committed (or an ordinary turn, or a
            // cancel, took the record) between the enable and the mark.
            doReturn(false).when(memoryStore).markPendingContinuationHandled(CONVERSATION_ID, 2, DECISION);

            assertEquals(ConversationContinuations.Recovery.RECOVERED, recovering.recover(candidate(ConversationState.READY)));
            verify(scheduleStore, never()).deleteSchedule(anyString());
            verify(scheduleStore, never()).transitionDisabledSchedule(anyString(), any(), anyString());
        }

        @Test
        @DisplayName("a row another recovery took back between the check and the enable is not armed, and is not reported armed")
        void abandonedByAnotherRecoveryBetweenCheckAndEnable() throws Exception {
            doReturn(false).when(scheduleStore).createScheduleIfAbsent(any());
            recordStillThere();
            doReturn(false).when(scheduleStore).transitionDisabledSchedule(rowId, ConversationContinuations.DISABLED_ARMING, null);
            row(false, ConversationContinuations.DISABLED_ABANDONED);

            assertEquals(ConversationContinuations.Recovery.SUPERSEDED, recovering.recover(candidate(ConversationState.READY)));
            verify(memoryStore, never()).markPendingContinuationHandled(anyString(), anyInt(), any());
            assertEquals(0.0, recovered());
        }

        @Test
        @DisplayName("two recoveries: one confirms the row, a turn then takes the record, the other's missed mark keeps the row")
        void aConfirmedRowSurvivesTheOtherRecoverysMissedMark() throws Exception {
            var other = new ConversationContinuations(scheduleStore, memoryStore, meters, Clock.fixed(NOW, ZoneOffset.UTC));
            // X writes and enables the row; Y finds it there and enabled.
            doReturn(true).doReturn(false).when(scheduleStore).createScheduleIfAbsent(any());
            recordStillThere();
            doReturn(true).doReturn(false).when(scheduleStore).transitionDisabledSchedule(rowId, ConversationContinuations.DISABLED_ARMING,
                    null);
            row(true, null);
            var outcomeOfY = new AtomicReference<ConversationContinuations.Recovery>();
            var marks = new AtomicInteger();
            doAnswer(inv -> {
                if (marks.incrementAndGet() == 1) {
                    // X paused between its enable and its mark: Y runs, confirms the row
                    // (its mark matches, so the older decision may retire on it), and then an
                    // ordinary turn takes the record — X's own mark misses.
                    outcomeOfY.set(other.recover(candidate(ConversationState.READY)));
                    return false;
                }
                return true;
            }).when(memoryStore).markPendingContinuationHandled(CONVERSATION_ID, 2, DECISION);

            assertEquals(ConversationContinuations.Recovery.RECOVERED, recovering.recover(candidate(ConversationState.READY)));

            assertEquals(ConversationContinuations.Recovery.ALREADY_ARMED, outcomeOfY.get());
            verify(scheduleStore, never()).deleteSchedule(anyString());
        }

        @Test
        @DisplayName("a row the original arm wrote is never withdrawn by the sweep, even when the record is gone")
        void neverWithdrawsARowItDidNotWrite() throws Exception {
            doReturn(false).when(scheduleStore).createScheduleIfAbsent(any());
            doReturn(null).when(memoryStore).readPendingContinuation(CONVERSATION_ID);
            // The original arm's row is enabled: the withdrawal from the arming reason
            // misses it.
            doReturn(false).when(scheduleStore).transitionDisabledSchedule(rowId, ConversationContinuations.DISABLED_ARMING,
                    ConversationContinuations.DISABLED_ABANDONED);

            assertEquals(ConversationContinuations.Recovery.SUPERSEDED, recovering.recover(candidate(ConversationState.READY)));
            verify(scheduleStore, never()).deleteSchedule(anyString());
            verify(scheduleStore, never()).transitionDisabledSchedule(anyString(), any(), isNull());
        }

        @Test
        @DisplayName("a row this sweep wrote and the turn's own arm then enabled is kept when a later turn takes the record")
        void rowTheTurnArmedMeanwhileIsKept() throws Exception {
            // The sweep inserted the row disabled; the turn's arm found it and enabled it
            // while the record still named the decision; an ordinary turn then took the
            // record before this sweep read it again.
            doReturn(true).when(scheduleStore).createScheduleIfAbsent(any());
            doReturn(null).when(memoryStore).readPendingContinuation(CONVERSATION_ID);
            doReturn(false).when(scheduleStore).transitionDisabledSchedule(rowId, ConversationContinuations.DISABLED_ARMING,
                    ConversationContinuations.DISABLED_ABANDONED);

            assertEquals(ConversationContinuations.Recovery.SUPERSEDED, recovering.recover(candidate(ConversationState.READY)));
            verify(scheduleStore, never()).deleteSchedule(anyString());
        }

        @Test
        @DisplayName("a conversation that left READY between the sweep's read and its check is not revived")
        void leftReadyBeforeTheEnable() throws Exception {
            doReturn(true).when(scheduleStore).createScheduleIfAbsent(any());
            doReturn(candidate(ConversationState.EXECUTION_INTERRUPTED)).when(memoryStore).readPendingContinuation(CONVERSATION_ID);
            doReturn(true).when(scheduleStore).transitionDisabledSchedule(rowId, ConversationContinuations.DISABLED_ARMING,
                    ConversationContinuations.DISABLED_ABANDONED);

            assertEquals(ConversationContinuations.Recovery.NOT_READY, recovering.recover(candidate(ConversationState.READY)));
            verify(scheduleStore, never()).transitionDisabledSchedule(anyString(), any(), isNull());
            verify(scheduleStore).deleteSchedule(rowId);
            verify(memoryStore).clearPendingContinuation(CONVERSATION_ID, 2, DECISION);
            verify(memoryStore, never()).markPendingContinuationHandled(anyString(), anyInt(), any());
            assertEquals(0.0, recovered());
        }

        @Test
        @DisplayName("two sweeps at once write one row between them and both keep it")
        void concurrentSweeps() throws Exception {
            // A schedule store whose insert-if-absent is atomic, as both real stores are,
            // and a memory store whose mark only ever marks — a record nobody withdrew.
            var rows = new ConcurrentHashMap<String, ScheduleConfiguration>();
            var deleted = new AtomicInteger();
            var start = new CyclicBarrier(2);
            doAnswer(inv -> {
                ScheduleConfiguration schedule = inv.getArgument(0);
                start.await(5, TimeUnit.SECONDS);
                return rows.putIfAbsent(schedule.getId(), schedule) == null;
            }).when(scheduleStore).createScheduleIfAbsent(any());
            doAnswer(inv -> {
                deleted.incrementAndGet();
                rows.remove((String) inv.getArgument(0));
                return null;
            }).when(scheduleStore).deleteSchedule(anyString());
            doReturn(true).when(memoryStore).markPendingContinuationHandled(CONVERSATION_ID, 2, DECISION);
            recordStillThere();
            // Enabling is conditional on the arming reason, so only one of the two does it.
            var enabled = ConcurrentHashMap.<String>newKeySet();
            doAnswer(inv -> rows.containsKey((String) inv.getArgument(0)) && enabled.add(inv.getArgument(0))).when(scheduleStore)
                    .transitionDisabledSchedule(anyString(), eq(ConversationContinuations.DISABLED_ARMING), isNull());
            row(true, null);

            var pool = Executors.newFixedThreadPool(2);
            try {
                var first = pool.submit(() -> recovering.recover(candidate(ConversationState.READY)));
                var second = pool.submit(() -> recovering.recover(candidate(ConversationState.READY)));
                var outcomes = EnumSet.of(first.get(10, TimeUnit.SECONDS),
                        second.get(10, TimeUnit.SECONDS));

                assertEquals(EnumSet.of(ConversationContinuations.Recovery.RECOVERED, ConversationContinuations.Recovery.ALREADY_ARMED),
                        outcomes);
            } finally {
                pool.shutdownNow();
            }
            assertEquals(1, rows.size(), "one row for the continuation");
            assertEquals(0, deleted.get(), "neither sweep took the row back");
            assertEquals(1.0, recovered());
        }

        @Test
        @DisplayName("the mark and the removal name the decision, so a later decision of the same number is not touched")
        void matchesTheDecision() throws Exception {
            doReturn(false).when(scheduleStore).createScheduleIfAbsent(any());
            recordStillThere();
            row(true, null);
            doReturn(true).when(memoryStore).markPendingContinuationHandled(anyString(), anyInt(), any());

            recovering.recover(candidate(ConversationState.READY));
            recovering.recover(candidate(ConversationState.ENDED));

            verify(memoryStore).markPendingContinuationHandled(CONVERSATION_ID, 2, DECISION);
            verify(memoryStore).clearPendingContinuation(CONVERSATION_ID, 2, DECISION);
            verify(scheduleStore).transitionDisabledSchedule(rowId, ConversationContinuations.DISABLED_ARMING, null);
        }

        @Test
        @DisplayName("a schedule store failure propagates, so the record stays for the next sweep")
        void storeFailureKeepsTheRecord() throws Exception {
            doThrow(new IResourceStore.ResourceStoreException("down")).when(scheduleStore).createScheduleIfAbsent(any());

            assertThrows(IResourceStore.ResourceStoreException.class, () -> recovering.recover(candidate(ConversationState.READY)));
            verify(memoryStore, never()).markPendingContinuationHandled(anyString(), anyInt(), any());
            verify(memoryStore, never()).clearPendingContinuation(anyString(), any(), any());
        }
    }

    @Nested
    @DisplayName("the booking survives a recovery — a recovered chain keeps the owner's USE re-check")
    class RecoveredBooking {

        private IConversationMemoryStore memoryStore;
        private ConversationContinuations recovering;

        @BeforeEach
        void setUpRecovery() {
            memoryStore = mock(IConversationMemoryStore.class);
            recovering = new ConversationContinuations(scheduleStore, memoryStore, meters, Clock.fixed(NOW, ZoneOffset.UTC));
        }

        /** The booking {@code decide} stored in the outbox record. */
        private String decidedBooking(ConversationMemory memory) {
            assertNotNull(continuations.decide(memory, Environment.production));
            return memory.getPendingContinuation().getBooking();
        }

        /**
         * The {@code bookedByAdmin} metadata of the schedule a recovery of this record
         * writes, {@code "absent"} when it carries none.
         */
        private Object recoveredMarker(String owner, PendingContinuation pending) throws Exception {
            var candidate = new PendingContinuationCandidate(CONVERSATION_ID, "agent-1", owner, ConversationState.READY, pending);
            doReturn(candidate).when(memoryStore).readPendingContinuation(CONVERSATION_ID);
            doReturn(true).when(scheduleStore).createScheduleIfAbsent(any());
            doReturn(true).when(scheduleStore).transitionDisabledSchedule(anyString(), eq(ConversationContinuations.DISABLED_ARMING), isNull());
            doReturn(true).when(memoryStore).markPendingContinuationHandled(anyString(), anyInt(), any());

            assertEquals(ConversationContinuations.Recovery.RECOVERED, recovering.recover(candidate));

            var captor = ArgumentCaptor.forClass(ScheduleConfiguration.class);
            verify(scheduleStore, atLeastOnce()).createScheduleIfAbsent(captor.capture());
            return captor.getValue().getMetadata().getOrDefault(ConversationContinuations.METADATA_BOOKED_BY_ADMIN_KEY, "absent");
        }

        private static PendingContinuation record(String booking) {
            return new PendingContinuation(2, 5, "go on", "production", NOW.minusSeconds(600).toEpochMilli(), "decision-2", booking);
        }

        @Test
        @DisplayName("decide records who booked the chain in the outbox record")
        void decideRecordsTheBooking() {
            var admin = memoryWith(new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            ConversationContinuations.recordBookingCaller(admin, new CallerIdentity(null, "user-1", null, Map.of(), true));
            assertEquals(PendingContinuation.BOOKING_ADMIN, decidedBooking(admin));

            var person = memoryWith(new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            ConversationContinuations.recordBookingCaller(person, new CallerIdentity(null, "user-1", null, Map.of(), false));
            assertEquals(PendingContinuation.BOOKING_PERSON, decidedBooking(person));

            var channel = memoryOf("slack:T1:U2", new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            ConversationContinuations.recordBookingCaller(channel, null, false);
            assertEquals(PendingContinuation.BOOKING_CHANNEL, decidedBooking(channel));
        }

        @Test
        @DisplayName("the turn of a schedule an administrator created records an administrator's booking, so a recovery keeps it")
        void adminScheduleTurnRecordsAnAdministratorsBooking() {
            var scheduled = memoryOf("system:scheduler", new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            ConversationContinuations.recordBookingCaller(scheduled, null, false, true);
            assertEquals(PendingContinuation.BOOKING_ADMIN, decidedBooking(scheduled));

            // A rerun reuses the step: the no-person marker an earlier run left in a
            // channel user's conversation does not make the booking a channel's.
            var rerun = memoryOf("slack:T1:U2", new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            ConversationContinuations.recordBookingCaller(rerun, null, false, false);
            ConversationContinuations.recordBookingCaller(rerun, null, false, true);
            assertEquals(PendingContinuation.BOOKING_ADMIN, decidedBooking(rerun));
        }

        @Test
        @DisplayName("a link of a chain booked before the marker existed is recorded as a person's, not exempt — unless a channel owns it")
        void unmarkedContinuationTurnIsRecordedAsAPersons() {
            var legacy = memoryWith(new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            var input = new InputData("", Map.of());
            input.setContinuationNumber(1);
            ConversationContinuations.recordContinuationTurn(legacy.getCurrentStep(), input);
            assertEquals(PendingContinuation.BOOKING_PERSON, decidedBooking(legacy));

            // A channel chain's later links carry no marker either: the owner tells them
            // apart.
            var channelLink = memoryOf("email:int-1:a@b.c", new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
            ConversationContinuations.recordContinuationTurn(channelLink.getCurrentStep(), input);
            assertEquals(PendingContinuation.BOOKING_CHANNEL, decidedBooking(channelLink));
        }

        @Test
        @DisplayName("a person's booking is recovered with bookedByAdmin=false: the owner is re-checked at fire")
        void personsBookingIsReChecked() throws Exception {
            assertEquals(Boolean.FALSE, recoveredMarker("user-1", record(PendingContinuation.BOOKING_PERSON)));
        }

        @Test
        @DisplayName("an administrator's booking is recovered as one")
        void adminBookingIsKept() throws Exception {
            assertEquals(Boolean.TRUE, recoveredMarker("user-1", record(PendingContinuation.BOOKING_ADMIN)));
        }

        @Test
        @DisplayName("a record written before the booking existed is re-checked, never exempted")
        void recordWithoutBookingIsReChecked() throws Exception {
            assertEquals(Boolean.FALSE, recoveredMarker("user-1", record(null)));
        }

        @Test
        @DisplayName("a booking this version does not know is re-checked")
        void unknownBookingIsReChecked() throws Exception {
            assertEquals(Boolean.FALSE, recoveredMarker("user-1", record("something-new")));
        }

        @Test
        @DisplayName("a channel chain stays exempt; a record claiming a channel booking in a person's conversation does not")
        void channelExemptionNeedsAChannelOwner() throws Exception {
            assertEquals("absent", recoveredMarker("slack:T1:U2", record(PendingContinuation.BOOKING_CHANNEL)));
            reset(scheduleStore);
            assertEquals(Boolean.FALSE, recoveredMarker("user-1", record(PendingContinuation.BOOKING_CHANNEL)));
            reset(scheduleStore);
            assertEquals(Boolean.FALSE, recoveredMarker("slack:T1:U2", record(null)),
                    "a channel conversation whose record predates the booking is re-checked too");
        }

        @Test
        @DisplayName("the turn's own arm and a recovery of the same decision write the same marker")
        void armAndRecoveryAgree() throws Exception {
            for (String owner : List.of("user-1", "slack:T1:U2")) {
                for (Boolean admin : new Boolean[]{Boolean.TRUE, Boolean.FALSE, null}) {
                    if (admin == null && !owner.startsWith("slack:")) {
                        continue;
                    }
                    reset(scheduleStore);
                    // A new row: the store answers that it wrote it.
                    doReturn(true).when(scheduleStore).createScheduleIfAbsent(any());
                    var memory = memoryOf(owner, new ContinuationPolicy(4, ""), IConversation.CONTINUE_CONVERSATION);
                    ConversationContinuations.recordBookingCaller(memory,
                            admin == null ? null : new CallerIdentity(null, owner, null, Map.of(), admin), false);
                    assertNotNull(recovering.decide(memory, Environment.production));
                    PendingContinuation pending = memory.getPendingContinuation();
                    assertTrue(recovering.armIfDecided(CONVERSATION_ID, memory, Environment.production));
                    var armed = ArgumentCaptor.forClass(ScheduleConfiguration.class);
                    verify(scheduleStore).createScheduleIfAbsent(armed.capture());
                    Object armedMarker = armed.getValue().getMetadata().getOrDefault(ConversationContinuations.METADATA_BOOKED_BY_ADMIN_KEY,
                            "absent");

                    reset(scheduleStore);
                    assertEquals(armedMarker, recoveredMarker(owner, pending), owner + " / " + admin);
                }
            }
        }
    }
}
