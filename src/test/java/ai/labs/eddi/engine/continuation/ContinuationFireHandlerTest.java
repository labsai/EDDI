/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.continuation;

import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IConversationService.ConversationResponseHandler;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryEnvironment;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryEnvironment.Readers;
import ai.labs.eddi.engine.gdpr.ProcessingRestrictedException;
import ai.labs.eddi.engine.internal.TurnIdempotencyService;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ConversationStepSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ResultSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.WorkflowRunSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.PendingContinuation;
import ai.labs.eddi.engine.memory.model.PendingContinuationCandidate;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration.FireStatus;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.WorkspaceSettings;
import ai.labs.eddi.engine.security.spaces.directory.DirectoryUser;
import ai.labs.eddi.engine.security.spaces.directory.UserDirectory;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ContinuationFireHandlerTest {

    private static final String CONVERSATION_ID = "0123456789abcdef89abcdef";
    private static final String SCHEDULE_ID = "schedule-1";
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private IConversationService conversationService;
    private IConversationMemoryStore memoryStore;
    private SimpleMeterRegistry meters;
    private ContinuationFireHandler handler;

    @BeforeEach
    void setUp() throws Exception {
        conversationService = mock(IConversationService.class);
        memoryStore = mock(IConversationMemoryStore.class);
        meters = new SimpleMeterRegistry();
        handler = new ContinuationFireHandler(conversationService, memoryStore,
                new ConversationContinuations(mock(IScheduleStore.class), meters));
        // The primary's record is the one the stored snapshot carries, unless a test
        // models a lagging replica by stubbing it on its own.
        doAnswer(inv -> {
            String id = inv.getArgument(0);
            ConversationMemorySnapshot snapshot = memoryStore.loadConversationMemorySnapshot(id);
            PendingContinuation pending = snapshot != null ? snapshot.getPendingContinuation() : null;
            return pending != null
                    ? new PendingContinuationCandidate(id, null, snapshot.getUserId(), snapshot.getConversationState(), pending)
                    : null;
        }).when(memoryStore).readPendingContinuation(anyString());
    }

    private static Map<String, Object> metadata(int number) {
        return ConversationContinuations.metadata(CONVERSATION_ID, number, 5);
    }

    private static ConversationMemorySnapshot stored(ConversationState state, Integer... ranNumbers) {
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setConversationId(CONVERSATION_ID);
        snapshot.setConversationState(state);
        for (Integer n : ranNumbers) {
            var step = new ConversationStepSnapshot();
            var workflow = new WorkflowRunSnapshot();
            // As stored: the number may come back as any Number type.
            workflow.getLifecycleTasks().add(new ResultSnapshot(ConversationContinuations.STEP_NUMBER, n.longValue(), null, new Date(), null,
                    false));
            step.getWorkflows().add(workflow);
            snapshot.getConversationSteps().add(step);
        }
        return snapshot;
    }

    /**
     * The turn answers with this state (or as skipped). A completed turn is also
     * stored, as the real step runner does after the reply: the stored conversation
     * then carries the continuation's marker.
     */
    private void turnSettles(ConversationState state, boolean skipped) throws Exception {
        turnSettles(state, skipped, true);
    }

    private void turnSettles(ConversationState state, boolean skipped, boolean storedAfterwards) throws Exception {
        doAnswer(inv -> {
            ConversationResponseHandler responseHandler = inv.getArgument(6);
            InputData input = inv.getArgument(4);
            var answer = new SimpleConversationMemorySnapshot();
            answer.setConversationState(state);
            if (skipped) {
                responseHandler.onSkipped(answer);
            } else {
                if (storedAfterwards) {
                    doReturn(stored(state, numberOf(input))).when(memoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
                }
                responseHandler.onComplete(answer);
            }
            return null;
        }).when(conversationService).say(eq(CONVERSATION_ID), any(), any(), any(), any(InputData.class), anyBoolean(), any());
    }

    /** The continuation number the fire put on the turn's input. */
    private static Integer numberOf(InputData input) {
        return input.getContinuationNumber() != null ? input.getContinuationNumber() : 1;
    }

    private double refused(String reason) {
        var counter = meters.find(ConversationContinuations.METRIC_REFUSED).tag("reason", reason).counter();
        return counter == null ? 0 : counter.count();
    }

    private double run() {
        var counter = meters.find(ConversationContinuations.METRIC_RUN).counter();
        return counter == null ? 0 : counter.count();
    }

    @Nested
    @DisplayName("runs the turn")
    class Runs {

        @Test
        @DisplayName("as an engine-marked continuation: designer input, reserved context, engine-only number, automatic key")
        void inputOfTheTurn() throws Exception {
            doReturn(stored(ConversationState.READY)).when(memoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            turnSettles(ConversationState.READY, false);

            var result = handler.fire(metadata(3), SCHEDULE_ID, null, "carry on", TIMEOUT);

            assertEquals(FireStatus.COMPLETED.name(), result.status());
            var input = ArgumentCaptor.forClass(InputData.class);
            verify(conversationService).say(eq(CONVERSATION_ID), eq(false), eq(true), any(), input.capture(), eq(false), any());
            assertEquals("carry on", input.getValue().getInput());
            assertEquals(3, input.getValue().getContinuationNumber());
            assertEquals(ContinuationFireHandler.IDEMPOTENCY_KEY_PREFIX + "3", input.getValue().getIdempotencyKey());
            var context = input.getValue().getContext().get(ConversationContinuations.CONTEXT_KEY);
            assertEquals(Map.of("number", 3, "max", 5), context.getValue());
            assertEquals(1.0, run());
        }

        @Test
        @DisplayName("a turn that answered but was not stored fails, so the schedule retries")
        void answeredButNotStored() throws Exception {
            doReturn(stored(ConversationState.READY)).when(memoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            turnSettles(ConversationState.READY, false, false);

            var result = handler.fire(metadata(1), SCHEDULE_ID, null, "", TIMEOUT);

            assertEquals(FireStatus.FAILED.name(), result.status());
            assertEquals(0.0, run(), "not counted as a run");
        }

        @Test
        @DisplayName("an unset input is an empty one")
        void emptyInput() throws Exception {
            doReturn(stored(ConversationState.READY)).when(memoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            turnSettles(ConversationState.READY, false);

            handler.fire(metadata(1), SCHEDULE_ID, null, null, TIMEOUT);

            var input = ArgumentCaptor.forClass(InputData.class);
            verify(conversationService).say(any(), any(), any(), any(), input.capture(), anyBoolean(), any());
            assertEquals("", input.getValue().getInput());
        }

        @Test
        @DisplayName("a continuation turn that FAILED is retried (schedule backoff, then dead letter)")
        void failedTurnIsRetried() throws Exception {
            doReturn(stored(ConversationState.READY)).when(memoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            turnSettles(ConversationState.ERROR, false);

            assertEquals(FireStatus.FAILED.name(), handler.fire(metadata(1), SCHEDULE_ID, null, "", TIMEOUT).status());
            assertEquals(0.0, run());
        }

        @Test
        @DisplayName("an interrupted continuation turn (cancel, watchdog) stops the chain instead of being retried")
        void interruptedStopsTheChain() throws Exception {
            doReturn(stored(ConversationState.READY)).when(memoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            turnSettles(ConversationState.EXECUTION_INTERRUPTED, false);

            assertEquals(FireStatus.COMPLETED.name(), handler.fire(metadata(1), SCHEDULE_ID, null, "", TIMEOUT).status());
            assertEquals(1.0, refused(ConversationContinuations.REASON_INTERRUPTED));
        }

        @Test
        @DisplayName("a turn that does not finish in time is a failed fire: the retry either finds it recorded or runs it")
        void timeout() throws Exception {
            doReturn(stored(ConversationState.READY)).when(memoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            // say() accepts the turn but never answers.
            var result = handler.fire(metadata(1), SCHEDULE_ID, null, "", Duration.ofMillis(50));
            assertEquals(FireStatus.FAILED.name(), result.status());
        }
    }

    @Nested
    @DisplayName("once only")
    class OnceOnly {

        @Test
        @DisplayName("fire twice: the second finds the first's marker in the stored conversation and runs nothing")
        void fireTwice() throws Exception {
            doReturn(stored(ConversationState.READY)).doReturn(stored(ConversationState.READY, 1)).when(memoryStore)
                    .loadConversationMemorySnapshot(CONVERSATION_ID);
            turnSettles(ConversationState.READY, false);

            assertEquals(FireStatus.COMPLETED.name(), handler.fire(metadata(1), SCHEDULE_ID, null, "", TIMEOUT).status());
            assertEquals(FireStatus.COMPLETED.name(), handler.fire(metadata(1), SCHEDULE_ID, null, "", TIMEOUT).status());

            verify(conversationService, times(1)).say(any(), any(), any(), any(), any(), anyBoolean(), any());
            assertEquals(1.0, run());
            assertEquals(1.0, refused(ConversationContinuations.REASON_DUPLICATE));
        }

        @Test
        @DisplayName("the turn refuses a number the conversation it loaded already ran: completed as a duplicate, not retried")
        void refusedOnItsFirstBuildIsADuplicate() throws Exception {
            // This fire's own check read the conversation before the other delivery's
            // commit; the turn loaded it after, and refused on its first build.
            doReturn(stored(ConversationState.READY)).when(memoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            doThrow(new TurnIdempotencyService.TurnAlreadyRecordedException(CONVERSATION_ID)).when(conversationService).say(eq(CONVERSATION_ID),
                    any(), any(), any(), any(InputData.class), anyBoolean(), any());

            assertEquals(FireStatus.COMPLETED.name(), handler.fire(metadata(1), SCHEDULE_ID, null, "", TIMEOUT).status());
            assertEquals(1.0, refused(ConversationContinuations.REASON_DUPLICATE));
            assertEquals(0.0, run());
        }

        @Test
        @DisplayName("a skipped duplicate (the other fire's turn committed first) completes once the marker is there")
        void skippedDuplicate() throws Exception {
            doReturn(stored(ConversationState.READY)).doReturn(stored(ConversationState.READY, 2)).when(memoryStore)
                    .loadConversationMemorySnapshot(CONVERSATION_ID);
            turnSettles(ConversationState.READY, true);

            assertEquals(FireStatus.COMPLETED.name(), handler.fire(metadata(2), SCHEDULE_ID, null, "", TIMEOUT).status());
            assertEquals(1.0, refused(ConversationContinuations.REASON_DUPLICATE));
            assertEquals(0.0, run());
        }

        @Test
        @DisplayName("a turn skipped because another turn was running is retried, not lost")
        void skippedWhileBusy() throws Exception {
            doReturn(stored(ConversationState.READY)).when(memoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            turnSettles(ConversationState.IN_PROGRESS, true);

            assertEquals(FireStatus.FAILED.name(), handler.fire(metadata(1), SCHEDULE_ID, null, "", TIMEOUT).status());
        }

        @Test
        @DisplayName("a marker of another continuation does not stop this one")
        void otherNumberRuns() throws Exception {
            doReturn(stored(ConversationState.READY, 1)).when(memoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            turnSettles(ConversationState.READY, false);

            assertEquals(FireStatus.COMPLETED.name(), handler.fire(metadata(2), SCHEDULE_ID, null, "", TIMEOUT).status());
            verify(conversationService, times(1)).say(any(), any(), any(), any(), any(), anyBoolean(), any());
        }
    }

    @Nested
    @DisplayName("never fires for a conversation that cannot take it")
    class Lifecycle {

        @Test
        @DisplayName("a schedule whose user does not own the conversation runs nothing")
        void ownerMismatch() throws Exception {
            var stored = stored(ConversationState.READY);
            stored.setUserId("victim");
            doReturn(stored).when(memoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            assertEquals(FireStatus.COMPLETED.name(), handler.fire(metadata(1), SCHEDULE_ID, "attacker", "", TIMEOUT).status());
            assertEquals(FireStatus.COMPLETED.name(), handler.fire(metadata(1), SCHEDULE_ID, null, "", TIMEOUT).status());
            verifyNoInteractions(conversationService);
            assertEquals(2.0, refused(ConversationContinuations.REASON_OWNER_MISMATCH));
        }

        /** The stored step a continuation {@code next} was booked by. */
        private void bookedBy(ConversationMemorySnapshot snapshot, int next, String decisionId, String discussionId) {
            var step = new ConversationStepSnapshot();
            var workflow = new WorkflowRunSnapshot();
            workflow.getLifecycleTasks().add(new ResultSnapshot(ConversationContinuations.STEP_NEXT, next, null, new Date(), null, false));
            workflow.getLifecycleTasks().add(new ResultSnapshot(ConversationContinuations.STEP_DECISION, decisionId, null, new Date(), null, false));
            if (discussionId != null) {
                // As a store may give a context value back: a map.
                workflow.getLifecycleTasks().add(new ResultSnapshot("context:originGroupConversationId",
                        Map.of("type", "string", "value", discussionId), null, new Date(), null, true));
            }
            step.getWorkflows().add(workflow);
            snapshot.getConversationSteps().add(step);
        }

        private void readersOf(String discussionId, boolean shared) {
            readersOf(discussionId, shared ? Readers.OTHERS : Readers.STARTER_ONLY);
        }

        private void readersOf(String discussionId, Readers first, Readers... later) {
            var roster = mock(TeamLibraryEnvironment.class);
            when(roster.readersOf(discussionId)).thenReturn(first, later);
            @SuppressWarnings("unchecked")
            Instance<TeamLibraryEnvironment> instance = mock(Instance.class);
            when(instance.isResolvable()).thenReturn(true);
            when(instance.get()).thenReturn(roster);
            var continuations = new ConversationContinuations(mock(IScheduleStore.class), meters);
            continuations.teamLibraryEnvironment = instance;
            handler = new ContinuationFireHandler(conversationService, memoryStore, continuations);
        }

        private Map<String, Object> bookedAs(int number, String decisionId) {
            return ConversationContinuations.metadata(CONVERSATION_ID, number, 5, decisionId);
        }

        @Test
        @DisplayName("somebody joined the discussion after the booking: the job stops, also when it is several turns on")
        void theDiscussionBecameShared() throws Exception {
            var stored = stored(ConversationState.READY);
            bookedBy(stored, 1, "decision-1", "gc-1");
            doReturn(stored).when(memoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            readersOf("gc-1", true);

            var result = handler.fire(bookedAs(1, "decision-1"), SCHEDULE_ID, null, "", TIMEOUT);

            assertEquals(FireStatus.COMPLETED.name(), result.status());
            assertEquals(1.0, refused(ConversationContinuations.REASON_SHARED_DISCUSSION));

            // Continuation 1 ran and booked 2; its own step names no discussion.
            bookedBy(stored, 2, "decision-2", null);
            stored.getConversationSteps().getLast().getWorkflows().getFirst().getLifecycleTasks()
                    .add(new ResultSnapshot(ConversationContinuations.STEP_NUMBER, 1L, null, new Date(), null, false));
            handler.fire(bookedAs(2, "decision-2"), SCHEDULE_ID, null, "", TIMEOUT);

            assertEquals(2.0, refused(ConversationContinuations.REASON_SHARED_DISCUSSION));
            verifyNoInteractions(conversationService);
        }

        @Test
        @DisplayName("a discussion that could not be read fails the fire; the retry runs the turn, and a further one does not run it again")
        void aFailedReadIsRetried() throws Exception {
            var stored = stored(ConversationState.READY);
            bookedBy(stored, 1, "decision-1", "gc-1");
            doReturn(stored).when(memoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            turnSettles(ConversationState.READY, false);
            readersOf("gc-1", Readers.UNKNOWN, Readers.STARTER_ONLY);

            var failed = handler.fire(bookedAs(1, "decision-1"), SCHEDULE_ID, null, "", TIMEOUT);
            assertEquals(FireStatus.FAILED.name(), failed.status());
            assertEquals(0.0, refused(ConversationContinuations.REASON_SHARED_DISCUSSION));
            verifyNoInteractions(conversationService);

            assertEquals(FireStatus.COMPLETED.name(), handler.fire(bookedAs(1, "decision-1"), SCHEDULE_ID, null, "", TIMEOUT).status());
            assertEquals(1.0, run());

            assertEquals(FireStatus.COMPLETED.name(), handler.fire(bookedAs(1, "decision-1"), SCHEDULE_ID, null, "", TIMEOUT).status());
            assertEquals(1.0, refused(ConversationContinuations.REASON_DUPLICATE));
            verify(conversationService, times(1)).say(any(), any(), any(), any(), any(), anyBoolean(), any());
        }

        @Test
        @DisplayName("a job of the starter's own discussion runs, and so does the user's own job beside one")
        void theStartersOwnJobRuns() throws Exception {
            var stored = stored(ConversationState.READY);
            bookedBy(stored, 1, "decision-1", "gc-1");
            doReturn(stored).when(memoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            turnSettles(ConversationState.READY, false);
            readersOf("gc-1", false);
            assertEquals(FireStatus.COMPLETED.name(), handler.fire(bookedAs(1, "decision-1"), SCHEDULE_ID, null, "", TIMEOUT).status());
            assertEquals(1.0, run());

            // The user's own turn decided the same number again: its decision is the job's.
            bookedBy(stored, 1, "decision-own", null);
            doReturn(stored).when(memoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            readersOf("gc-1", true);
            assertEquals(FireStatus.COMPLETED.name(), handler.fire(bookedAs(1, "decision-own"), SCHEDULE_ID, null, "", TIMEOUT).status());
            assertEquals(2.0, run());
        }

        @Test
        @DisplayName("the owner's own schedule runs")
        void ownerMatches() throws Exception {
            var stored = stored(ConversationState.READY);
            stored.setUserId("owner");
            doReturn(stored).when(memoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            turnSettles(ConversationState.READY, false);

            assertEquals(FireStatus.COMPLETED.name(), handler.fire(metadata(1), SCHEDULE_ID, "owner", "", TIMEOUT).status());
            assertEquals(1.0, run());
        }

        private ConversationMemorySnapshot ownedOnAgent() throws Exception {
            var stored = stored(ConversationState.READY);
            stored.setUserId("owner");
            stored.setAgentId("agent-1");
            doReturn(stored).when(memoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            return stored;
        }

        private ResourceAccessGuard enforcingGuard(ResourceAccessGuard.UseCheck answer) {
            var guard = mock(ResourceAccessGuard.class);
            var settings = mock(WorkspaceSettings.class);
            when(settings.isEnforcing()).thenReturn(true);
            when(guard.settings()).thenReturn(settings);
            when(guard.checkPrincipalUse(eq("agent-1"), eq("owner"), any(), eq(false))).thenReturn(answer);
            var directory = mock(UserDirectory.class);
            when(directory.isActive()).thenReturn(true);
            when(directory.findForAccessCheck("owner")).thenReturn(Optional.of(
                    new DirectoryUser("owner", "sub", "owner", null, false, null, List.of("team:ops"), null, null)));
            handler.resourceAccessGuard = guard;
            handler.userDirectory = directory;
            return guard;
        }

        private Map<String, Object> booked(int number, Boolean byAdmin) {
            var md = new LinkedHashMap<>(metadata(number));
            md.put(ConversationContinuations.METADATA_BOOKED_BY_ADMIN_KEY, byAdmin);
            return md;
        }

        @Test
        @DisplayName("directory switched off: the owner's own access is still re-checked, and a revoked one stops the chain")
        void inactiveDirectoryStillChecksTheOwner() throws Exception {
            ownedOnAgent();
            var guard = enforcingGuard(ResourceAccessGuard.UseCheck.DENIED);
            when(handler.userDirectory.isActive()).thenReturn(false);
            when(guard.someTeamMayUse("agent-1")).thenReturn(false);

            var result = handler.fire(booked(2, false), SCHEDULE_ID, "owner", "", TIMEOUT);

            assertEquals(FireStatus.COMPLETED.name(), result.status());
            assertTrue(result.error().contains("may no longer use its agent"), result.error());
            verify(guard).checkPrincipalUse("agent-1", "owner", List.of(), false);
            verifyNoInteractions(conversationService);
        }

        @Test
        @DisplayName("no directory record of the owner: checked without teams; a team-shared agent is left alone rather than stopped")
        void missingRecordWithTeamShareIsLeftAlone() throws Exception {
            ownedOnAgent();
            var guard = enforcingGuard(ResourceAccessGuard.UseCheck.DENIED);
            when(handler.userDirectory.findForAccessCheck("owner")).thenReturn(Optional.empty());
            when(guard.someTeamMayUse("agent-1")).thenReturn(true);
            turnSettles(ConversationState.READY, false);

            assertEquals(FireStatus.COMPLETED.name(), handler.fire(booked(1, false), SCHEDULE_ID, "owner", "", TIMEOUT).status());
            verify(guard).checkPrincipalUse("agent-1", "owner", List.of(), false);
            assertEquals(1.0, run(), "a team could admit the owner: not decidable without their teams, so it runs as before");
        }

        @Test
        @DisplayName("enforced workspaces: an owner whose USE on the agent was revoked gets no further continuation")
        void revokedOwnerStopsTheChain() throws Exception {
            ownedOnAgent();
            enforcingGuard(ResourceAccessGuard.UseCheck.DENIED);

            var result = handler.fire(booked(2, false), SCHEDULE_ID, "owner", "", TIMEOUT);

            assertEquals(FireStatus.COMPLETED.name(), result.status(), "the chain stops, it is not retried");
            assertTrue(result.error().contains("may no longer use its agent"), result.error());
            verifyNoInteractions(conversationService);
            assertEquals(1.0, refused(ConversationContinuations.REASON_ACCESS_REVOKED));
        }

        @Test
        @DisplayName("the re-check counts the owner's teams from their last sign-in, and an allowed owner runs")
        void allowedOwnerRunsWithTeamShares() throws Exception {
            ownedOnAgent();
            var guard = enforcingGuard(ResourceAccessGuard.UseCheck.ALLOWED);
            turnSettles(ConversationState.READY, false);

            assertEquals(FireStatus.COMPLETED.name(), handler.fire(booked(1, false), SCHEDULE_ID, "owner", "", TIMEOUT).status());
            verify(guard).checkPrincipalUse("agent-1", "owner", List.of("team:ops"), false);
            assertEquals(1.0, run());
        }

        @Test
        @DisplayName("a descriptor store that cannot answer fails the fire for a retry instead of running unchecked")
        void unverifiableAccessIsRetried() throws Exception {
            ownedOnAgent();
            enforcingGuard(ResourceAccessGuard.UseCheck.UNKNOWN);

            assertEquals(FireStatus.FAILED.name(), handler.fire(booked(1, false), SCHEDULE_ID, "owner", "", TIMEOUT).status());
            verifyNoInteractions(conversationService);
        }

        @Test
        @DisplayName("a directory that cannot answer fails the fire for a retry instead of skipping the owner's USE check")
        void directoryOutageFailsClosed() throws Exception {
            ownedOnAgent();
            enforcingGuard(ResourceAccessGuard.UseCheck.DENIED);
            when(handler.userDirectory.findForAccessCheck("owner")).thenThrow(new IllegalStateException("directory down"));

            assertEquals(FireStatus.FAILED.name(), handler.fire(booked(1, false), SCHEDULE_ID, "owner", "", TIMEOUT).status());
            verifyNoInteractions(conversationService);
        }

        @Test
        @DisplayName("an administrator's chain continues on an agent nobody shared with them, and hands the marker on")
        void adminOwnedChainContinues() throws Exception {
            ownedOnAgent();
            var guard = enforcingGuard(ResourceAccessGuard.UseCheck.DENIED);
            turnSettles(ConversationState.READY, false);

            assertEquals(FireStatus.COMPLETED.name(), handler.fire(booked(1, true), SCHEDULE_ID, "owner", "", TIMEOUT).status());
            verify(guard, never()).checkPrincipalUse(any(), any(), any(), anyBoolean());
            ArgumentCaptor<InputData> input = ArgumentCaptor.forClass(InputData.class);
            verify(conversationService).say(any(), any(), any(), any(), input.capture(), anyBoolean(), any());
            assertEquals(Boolean.TRUE, input.getValue().getContinuationBookedByAdmin());
        }

        @Test
        @DisplayName("a directory outage does not fail an administrator's chain: the exemption applies before the directory is read")
        void adminOwnedChainSurvivesADirectoryOutage() throws Exception {
            ownedOnAgent();
            enforcingGuard(ResourceAccessGuard.UseCheck.DENIED);
            when(handler.userDirectory.findForAccessCheck("owner")).thenThrow(new IllegalStateException("directory down"));
            turnSettles(ConversationState.READY, false);

            assertEquals(FireStatus.COMPLETED.name(), handler.fire(booked(1, true), SCHEDULE_ID, "owner", "", TIMEOUT).status());
            verify(handler.userDirectory, never()).findForAccessCheck(any());
            assertEquals(1.0, run());
        }

        @Test
        @DisplayName("a chain booked before the marker existed is not re-checked, so it keeps running")
        void legacyChainWithoutMarkerContinues() throws Exception {
            ownedOnAgent();
            var guard = enforcingGuard(ResourceAccessGuard.UseCheck.DENIED);
            turnSettles(ConversationState.READY, false);

            assertEquals(FireStatus.COMPLETED.name(), handler.fire(metadata(1), SCHEDULE_ID, "owner", "", TIMEOUT).status());
            verify(guard, never()).checkPrincipalUse(any(), any(), any(), anyBoolean());
            assertEquals(1.0, run());
        }

        /**
         * The metadata of the schedule the recovery sweep writes for this stored record
         * — through the real {@code recover}, so the fire sees exactly what a recovered
         * chain carries.
         */
        private Map<String, Object> recoveredSchedule(String booking) throws Exception {
            var scheduleStore = mock(IScheduleStore.class);
            var recordStore = mock(IConversationMemoryStore.class);
            var pending = new PendingContinuation(1, 5, "", "production", 1L, "decision-1", booking);
            var candidate = new PendingContinuationCandidate(CONVERSATION_ID, "agent-1", "owner", ConversationState.READY, pending);
            doReturn(true).when(scheduleStore).createScheduleIfAbsent(any());
            doReturn(true).when(scheduleStore).transitionDisabledSchedule(anyString(), any(), isNull());
            doReturn(candidate).when(recordStore).readPendingContinuation(CONVERSATION_ID);
            doReturn(true).when(recordStore).markPendingContinuationHandled(CONVERSATION_ID, 1, "decision-1");
            var recovering = new ConversationContinuations(scheduleStore, recordStore, meters, Clock.systemUTC());

            assertEquals(ConversationContinuations.Recovery.RECOVERED, recovering.recover(candidate));

            ArgumentCaptor<ScheduleConfiguration> written = ArgumentCaptor.forClass(ScheduleConfiguration.class);
            verify(scheduleStore).createScheduleIfAbsent(written.capture());
            assertEquals("owner", written.getValue().getUserId());
            return written.getValue().getMetadata();
        }

        @Test
        @DisplayName("a recovered chain of an owner whose USE was revoked is refused at fire")
        void recoveredChainOfARevokedOwnerStops() throws Exception {
            ownedOnAgent();
            var guard = enforcingGuard(ResourceAccessGuard.UseCheck.DENIED);

            var result = handler.fire(recoveredSchedule(PendingContinuation.BOOKING_PERSON), SCHEDULE_ID, "owner", "", TIMEOUT);

            assertEquals(FireStatus.COMPLETED.name(), result.status());
            assertTrue(result.error().contains("may no longer use its agent"), result.error());
            verify(guard).checkPrincipalUse(eq("agent-1"), eq("owner"), any(), eq(false));
            verifyNoInteractions(conversationService);
            assertEquals(1.0, refused(ConversationContinuations.REASON_ACCESS_REVOKED));
        }

        @Test
        @DisplayName("a recovered record written before the booking existed is re-checked, not run as a legacy chain")
        void recoveredLegacyRecordIsReChecked() throws Exception {
            ownedOnAgent();
            var guard = enforcingGuard(ResourceAccessGuard.UseCheck.DENIED);

            var result = handler.fire(recoveredSchedule(null), SCHEDULE_ID, "owner", "", TIMEOUT);

            assertEquals(FireStatus.COMPLETED.name(), result.status());
            assertTrue(result.error().contains("may no longer use its agent"), result.error());
            verify(guard).checkPrincipalUse(eq("agent-1"), eq("owner"), any(), eq(false));
            verifyNoInteractions(conversationService);
        }

        @Test
        @DisplayName("a recovered administrator's chain keeps its booking: admitted, and the marker is handed on")
        void recoveredAdminChainKeepsItsBooking() throws Exception {
            ownedOnAgent();
            var guard = enforcingGuard(ResourceAccessGuard.UseCheck.DENIED);
            turnSettles(ConversationState.READY, false);

            assertEquals(FireStatus.COMPLETED.name(),
                    handler.fire(recoveredSchedule(PendingContinuation.BOOKING_ADMIN), SCHEDULE_ID, "owner", "", TIMEOUT).status());
            verify(guard, never()).checkPrincipalUse(any(), any(), any(), anyBoolean());
            ArgumentCaptor<InputData> input = ArgumentCaptor.forClass(InputData.class);
            verify(conversationService).say(any(), any(), any(), any(), input.capture(), anyBoolean(), any());
            assertEquals(Boolean.TRUE, input.getValue().getContinuationBookedByAdmin());
            assertEquals(1.0, run());
        }

        @Test
        @DisplayName("ENDED: no turn, schedule completes")
        void ended() throws Exception {
            doReturn(stored(ConversationState.ENDED)).when(memoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            assertEquals(FireStatus.COMPLETED.name(), handler.fire(metadata(1), SCHEDULE_ID, null, "", TIMEOUT).status());
            verifyNoInteractions(conversationService);
            assertEquals(1.0, refused(ConversationContinuations.REASON_ENDED));
        }

        @Test
        @DisplayName("AWAITING_HUMAN (HITL pause): no turn, schedule completes")
        void paused() throws Exception {
            doReturn(stored(ConversationState.AWAITING_HUMAN)).when(memoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            assertEquals(FireStatus.COMPLETED.name(), handler.fire(metadata(1), SCHEDULE_ID, null, "", TIMEOUT).status());
            verifyNoInteractions(conversationService);
            assertEquals(1.0, refused(ConversationContinuations.REASON_AWAITING_HUMAN));
        }

        @Test
        @DisplayName("a pause that commits after the check is refused by say() and still not run")
        void pausedInBetween() throws Exception {
            doReturn(stored(ConversationState.READY)).when(memoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            doThrow(new IConversationService.ConversationAwaitingApprovalException("paused")).when(conversationService)
                    .say(any(), any(), any(), any(), any(), anyBoolean(), any());

            assertEquals(FireStatus.COMPLETED.name(), handler.fire(metadata(1), SCHEDULE_ID, null, "", TIMEOUT).status());
            assertEquals(1.0, refused(ConversationContinuations.REASON_AWAITING_HUMAN));
        }

        @Test
        @DisplayName("deleted or erased (GDPR): no turn, schedule completes")
        void gone() throws Exception {
            doThrow(new IResourceStore.ResourceNotFoundException("gone")).when(memoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            assertEquals(FireStatus.COMPLETED.name(), handler.fire(metadata(1), SCHEDULE_ID, null, "", TIMEOUT).status());
            verifyNoInteractions(conversationService);
            assertEquals(1.0, refused(ConversationContinuations.REASON_GONE));
        }

        @Test
        @DisplayName("ended between check and turn: say() refuses, nothing is retried")
        void endedInBetween() throws Exception {
            doReturn(stored(ConversationState.READY)).when(memoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            doThrow(new IConversationService.ConversationEndedException("ended")).when(conversationService)
                    .say(any(), any(), any(), any(), any(), anyBoolean(), any());

            assertEquals(FireStatus.COMPLETED.name(), handler.fire(metadata(1), SCHEDULE_ID, null, "", TIMEOUT).status());
        }

        @Test
        @DisplayName("GDPR Art. 18 restriction: not run, not retried")
        void restricted() throws Exception {
            doReturn(stored(ConversationState.READY)).when(memoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            doThrow(new ProcessingRestrictedException("restricted")).when(conversationService)
                    .say(any(), any(), any(), any(), any(), anyBoolean(), any());

            assertEquals(FireStatus.COMPLETED.name(), handler.fire(metadata(1), SCHEDULE_ID, null, "", TIMEOUT).status());
            assertEquals(1.0, refused(ConversationContinuations.REASON_RESTRICTED));
        }

        @Test
        @DisplayName("undeployed agent: never run on it; retried so a redeploy resumes the job, then dead-lettered")
        void undeployed() throws Exception {
            doReturn(stored(ConversationState.READY)).when(memoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            doThrow(new IConversationService.AgentNotReadyException("not deployed")).when(conversationService)
                    .say(any(), any(), any(), any(), any(), anyBoolean(), any());

            assertEquals(FireStatus.FAILED.name(), handler.fire(metadata(1), SCHEDULE_ID, null, "", TIMEOUT).status());
            assertEquals(1.0, refused(ConversationContinuations.REASON_UNDEPLOYED));
            assertEquals(0.0, run());
        }

        @Test
        @DisplayName("a store failure is a failed fire (retried)")
        void storeFailure() throws Exception {
            doThrow(new IResourceStore.ResourceStoreException("down")).when(memoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            assertEquals(FireStatus.FAILED.name(), handler.fire(metadata(1), SCHEDULE_ID, null, "", TIMEOUT).status());
            verifyNoInteractions(conversationService);
        }

        @Test
        @DisplayName("a schedule without a conversation or number completes without doing anything")
        void malformed() {
            assertEquals(FireStatus.COMPLETED.name(), handler.fire(Map.of(), SCHEDULE_ID, null, "", TIMEOUT).status());
            assertEquals(FireStatus.COMPLETED.name(), handler.fire(null, SCHEDULE_ID, null, "", TIMEOUT).status());
            verifyNoInteractions(conversationService, memoryStore);
        }
    }

    @Nested
    @DisplayName("never runs a decision a newer turn replaced")
    class Superseded {

        private Map<String, Object> armedFor(int number, String decisionId) {
            return ConversationContinuations.metadata(CONVERSATION_ID, number, 5, decisionId);
        }

        private ConversationMemorySnapshot storedWithDecision(Integer pendingNumber, String pendingDecisionId, Integer... ranNumbers) {
            var snapshot = stored(ConversationState.READY, ranNumbers);
            snapshot.setPendingContinuation(new PendingContinuation(pendingNumber, 5, "", "production", null, pendingDecisionId));
            return snapshot;
        }

        @Test
        @DisplayName("a schedule whose decision was replaced by a newer one of the same number runs no turn")
        void replacedBySameNumber() throws Exception {
            // The recovery sweep enabled decision A's row after a newer turn had stored
            // decision B; a poller claimed A's row before the sweep could delete it.
            doReturn(storedWithDecision(2, "decision-B")).when(memoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            var result = handler.fire(armedFor(2, "decision-A"), SCHEDULE_ID, null, "", TIMEOUT);

            assertEquals(FireStatus.COMPLETED.name(), result.status());
            assertNotNull(result.error());
            verifyNoInteractions(conversationService);
            assertEquals(1.0, refused(ConversationContinuations.REASON_SUPERSEDED));
            assertEquals(0.0, run());
        }

        @Test
        @DisplayName("a record naming another number is a newer decision too")
        void replacedByOtherNumber() throws Exception {
            doReturn(storedWithDecision(3, "decision-B")).when(memoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            assertEquals(FireStatus.COMPLETED.name(), handler.fire(armedFor(2, "decision-A"), SCHEDULE_ID, null, "", TIMEOUT).status());
            verifyNoInteractions(conversationService);
            assertEquals(1.0, refused(ConversationContinuations.REASON_SUPERSEDED));
        }

        @Test
        @DisplayName("the decision the schedule was armed for runs, handled by a sweep or not")
        void matchingDecisionRuns() throws Exception {
            doReturn(storedWithDecision(2, "decision-A")).when(memoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            turnSettles(ConversationState.READY, false);

            assertEquals(FireStatus.COMPLETED.name(), handler.fire(armedFor(2, "decision-A"), SCHEDULE_ID, null, "", TIMEOUT).status());
            assertEquals(1.0, run());
            assertEquals(0.0, refused(ConversationContinuations.REASON_SUPERSEDED));
        }

        @Test
        @DisplayName("a record removed by a turn that decided nothing leaves the armed continuation to run")
        void removedRecordRuns() throws Exception {
            doReturn(stored(ConversationState.READY)).when(memoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            turnSettles(ConversationState.READY, false);

            assertEquals(FireStatus.COMPLETED.name(), handler.fire(armedFor(2, "decision-A"), SCHEDULE_ID, null, "", TIMEOUT).status());
            assertEquals(1.0, run());
        }

        @Test
        @DisplayName("a schedule or a record without a decision id is not fenced")
        void withoutDecisionIdRuns() throws Exception {
            doReturn(storedWithDecision(2, "decision-B")).when(memoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            turnSettles(ConversationState.READY, false);
            assertEquals(FireStatus.COMPLETED.name(), handler.fire(metadata(2), SCHEDULE_ID, null, "", TIMEOUT).status());

            doReturn(storedWithDecision(2, null)).when(memoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            assertEquals(FireStatus.COMPLETED.name(), handler.fire(armedFor(2, "decision-A"), SCHEDULE_ID, null, "", TIMEOUT).status());

            assertEquals(2.0, run());
            assertEquals(0.0, refused(ConversationContinuations.REASON_SUPERSEDED));
        }

        private PendingContinuationCandidate onThePrimary(Integer pendingNumber, String pendingDecisionId) {
            return new PendingContinuationCandidate(CONVERSATION_ID, null, null, ConversationState.READY,
                    new PendingContinuation(pendingNumber, 5, "", "production", null, pendingDecisionId));
        }

        @Test
        @DisplayName("the newer decision is read from the primary: a lagging snapshot still naming this decision does not let it run")
        void newerDecisionIsReadFromThePrimary() throws Exception {
            // The member the snapshot came from has not applied decision B yet.
            doReturn(storedWithDecision(2, "decision-A")).when(memoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            doReturn(onThePrimary(2, "decision-B")).when(memoryStore).readPendingContinuation(CONVERSATION_ID);

            assertEquals(FireStatus.COMPLETED.name(), handler.fire(armedFor(2, "decision-A"), SCHEDULE_ID, null, "", TIMEOUT).status());
            verifyNoInteractions(conversationService);
            assertEquals(1.0, refused(ConversationContinuations.REASON_SUPERSEDED));
            assertEquals(0.0, run());
        }

        @Test
        @DisplayName("a lagging snapshot still naming the older decision does not retire the current decision's fire")
        void currentDecisionRunsDespiteALaggingSnapshot() throws Exception {
            doReturn(storedWithDecision(2, "decision-A")).when(memoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            doReturn(onThePrimary(2, "decision-B")).when(memoryStore).readPendingContinuation(CONVERSATION_ID);
            turnSettles(ConversationState.READY, false);

            assertEquals(FireStatus.COMPLETED.name(), handler.fire(armedFor(2, "decision-B"), SCHEDULE_ID, null, "", TIMEOUT).status());
            assertEquals(1.0, run());
            assertEquals(0.0, refused(ConversationContinuations.REASON_SUPERSEDED));
        }

        @Test
        @DisplayName("a schedule without a decision id costs no primary read")
        void noPrimaryReadWithoutADecisionId() throws Exception {
            doReturn(stored(ConversationState.READY)).when(memoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            turnSettles(ConversationState.READY, false);

            assertEquals(FireStatus.COMPLETED.name(), handler.fire(metadata(2), SCHEDULE_ID, null, "", TIMEOUT).status());
            verify(memoryStore, never()).readPendingContinuation(anyString());
        }

        @Test
        @DisplayName("a re-delivery after the turn ran is a duplicate, not superseded, though the record names the next decision")
        void ranThenRedeliveredIsDuplicate() throws Exception {
            doReturn(storedWithDecision(3, "decision-C", 2)).when(memoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            assertEquals(FireStatus.COMPLETED.name(), handler.fire(armedFor(2, "decision-A"), SCHEDULE_ID, null, "", TIMEOUT).status());
            verifyNoInteractions(conversationService);
            assertEquals(1.0, refused(ConversationContinuations.REASON_DUPLICATE));
            assertEquals(0.0, refused(ConversationContinuations.REASON_SUPERSEDED));
        }
    }
    /**
     * A fire whose decision a newer, not yet armed decision replaced waits instead
     * of being dropped: if an ordinary turn then retires the newer one unarmed, the
     * older one still carries the job on.
     */
    @Nested
    @DisplayName("defers a decision replaced by a newer one that is not armed yet")
    class Deferred {

        private static final Instant NOW = Instant.parse("2026-12-05T12:00:00Z");
        private IScheduleStore scheduleStore;
        private ConversationContinuations continuations;
        private final String newerRow = ConversationContinuations.scheduleId(CONVERSATION_ID, 2, "decision-B");

        @BeforeEach
        void setUpDeferral() throws Exception {
            scheduleStore = mock(IScheduleStore.class);
            continuations = new ConversationContinuations(scheduleStore, meters, Clock.fixed(NOW, ZoneOffset.UTC));
            continuations.recoveryEnabled = true;
            handler = new ContinuationFireHandler(conversationService, memoryStore, continuations);
            // By default the newer decision's row does not exist: it was never armed.
            doThrow(new IResourceStore.ResourceNotFoundException("none")).when(scheduleStore).readScheduleFromPrimary(newerRow);
        }

        private Map<String, Object> armedFor(int number, String decisionId) {
            return ConversationContinuations.metadata(CONVERSATION_ID, number, 5, decisionId);
        }

        /**
         * The stored record names decision B, decided {@code ageSeconds} ago and not
         * marked handled.
         */
        private void newerDecisionPending(ConversationState state, long ageSeconds) throws Exception {
            var snapshot = stored(state);
            snapshot.setPendingContinuation(
                    new PendingContinuation(2, 5, "", "production", NOW.minusSeconds(ageSeconds).toEpochMilli(), "decision-B"));
            doReturn(snapshot).when(memoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
        }

        private void newerRow(boolean enabled, String disabledReason) throws Exception {
            var row = new ScheduleConfiguration();
            row.setId(newerRow);
            row.setEnabled(enabled);
            row.setDisabledReason(disabledReason);
            doReturn(row).when(scheduleStore).readScheduleFromPrimary(newerRow);
        }

        private double deferred() {
            var counter = meters.find(ConversationContinuations.METRIC_DEFERRED).counter();
            return counter == null ? 0 : counter.count();
        }

        private void assertDeferred(ContinuationFireHandler.Result result) {
            assertEquals(FireStatus.SKIPPED.name(), result.status(), "deferred: the poller fires it again shortly");
            assertNotNull(result.error());
        }

        @Test
        @DisplayName("A armed, B decided and lost, A fires, an ordinary turn retires B: A still runs, once")
        void olderDecisionRunsWhenTheNewerOneIsRetiredUnarmed() throws Exception {
            // 1-3: A fires while B is decided but not armed (its node died).
            newerDecisionPending(ConversationState.READY, 10);
            assertDeferred(handler.fire(armedFor(2, "decision-A"), SCHEDULE_ID, null, "", TIMEOUT));
            verifyNoInteractions(conversationService);
            assertEquals(0.0, refused(ConversationContinuations.REASON_SUPERSEDED), "nothing was dropped");

            // 4: an ordinary turn committed and decided nothing: B's record is gone.
            doReturn(stored(ConversationState.READY)).when(memoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            turnSettles(ConversationState.READY, false);

            assertEquals(FireStatus.COMPLETED.name(), handler.fire(armedFor(2, "decision-A"), SCHEDULE_ID, null, "", TIMEOUT).status());
            assertEquals(1.0, run());
            assertEquals(1.0, deferred());
            verify(conversationService, times(1)).say(eq(CONVERSATION_ID), any(), any(), any(), any(InputData.class), anyBoolean(), any());

            // A re-delivery afterwards finds its turn ran.
            assertEquals(FireStatus.COMPLETED.name(), handler.fire(armedFor(2, "decision-A"), SCHEDULE_ID, null, "", TIMEOUT).status());
            assertEquals(1.0, run());
            assertEquals(1.0, refused(ConversationContinuations.REASON_DUPLICATE));
        }

        @Test
        @DisplayName("an enabled row alone defers (a recovery can still take it back); B marked handled retires A")
        void retiredOnceTheNewerDecisionIsArmed() throws Exception {
            newerRow(true, null);
            newerDecisionPending(ConversationState.READY, 10);
            assertDeferred(handler.fire(armedFor(2, "decision-A"), SCHEDULE_ID, null, "", TIMEOUT));

            // The sweep confirmed B's schedule: it marked the record handled.
            var snapshot = stored(ConversationState.READY);
            snapshot.setPendingContinuation(new PendingContinuation(2, 5, "", "production", null, "decision-B"));
            doReturn(snapshot).when(memoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            var result = handler.fire(armedFor(2, "decision-A"), SCHEDULE_ID, null, "", TIMEOUT);
            assertEquals(FireStatus.COMPLETED.name(), result.status(), "retired: the schedule is done");
            assertEquals(1.0, refused(ConversationContinuations.REASON_SUPERSEDED));
            verifyNoInteractions(conversationService);
        }

        @Test
        @DisplayName("past the bound, an enabled row whose record is not marked does not retire A: it waits for the sweep to "
                + "confirm the row")
        void pastTheBoundAnUnconfirmedRowDefers() throws Exception {
            // A recovery enabled B's row and has not marked B's record yet.
            newerRow(true, null);
            newerDecisionPending(ConversationState.READY, continuations.deferBound().toSeconds() + 1);

            assertDeferred(handler.fire(armedFor(2, "decision-A"), SCHEDULE_ID, null, "", TIMEOUT));
            assertEquals(0.0, refused(ConversationContinuations.REASON_SUPERSEDED), "A is not retired on an unconfirmed row");

            // An ordinary turn took B's record before the sweep confirmed it: A finds no
            // newer decision and runs (B's row stays armed; whichever of the two fires
            // second is a duplicate of the same number).
            doReturn(stored(ConversationState.READY)).when(memoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            turnSettles(ConversationState.READY, false);

            assertEquals(FireStatus.COMPLETED.name(), handler.fire(armedFor(2, "decision-A"), SCHEDULE_ID, null, "", TIMEOUT).status());
            assertEquals(1.0, run());
        }

        @Test
        @DisplayName("past the bound, a newer row the poller dead-lettered retires A rather than keeping it waiting for good")
        void pastTheBoundADeadLetteredNewerRowRetires() throws Exception {
            var row = new ScheduleConfiguration();
            row.setId(newerRow);
            row.setEnabled(true);
            row.setFireStatus(ScheduleConfiguration.FireStatus.DEAD_LETTERED);
            doReturn(row).when(scheduleStore).readScheduleFromPrimary(newerRow);
            newerDecisionPending(ConversationState.READY, continuations.deferBound().toSeconds() + 1);

            assertEquals(FireStatus.COMPLETED.name(), handler.fire(armedFor(2, "decision-A"), SCHEDULE_ID, null, "", TIMEOUT).status());
            assertEquals(1.0, refused(ConversationContinuations.REASON_SUPERSEDED));
            assertEquals(0.0, deferred());
        }

        @Test
        @DisplayName("inside the bound too, a newer row the poller dead-lettered retires A: it will not fire again")
        void insideTheBoundADeadLetteredNewerRowRetires() throws Exception {
            var row = new ScheduleConfiguration();
            row.setId(newerRow);
            row.setEnabled(true);
            row.setFireStatus(ScheduleConfiguration.FireStatus.DEAD_LETTERED);
            doReturn(row).when(scheduleStore).readScheduleFromPrimary(newerRow);
            newerDecisionPending(ConversationState.READY, 1);

            assertEquals(FireStatus.COMPLETED.name(), handler.fire(armedFor(2, "decision-A"), SCHEDULE_ID, null, "", TIMEOUT).status());
            assertEquals(1.0, refused(ConversationContinuations.REASON_SUPERSEDED));
            assertEquals(0.0, deferred());
        }

        @Test
        @DisplayName("past the bound with the sweep off, a newer decision whose row is enabled retires A: nothing takes it back")
        void pastTheBoundAnArmedNewerDecisionRetiresWithTheSweepOff() throws Exception {
            continuations.recoveryEnabled = false;
            newerRow(true, null);
            newerDecisionPending(ConversationState.READY, continuations.deferBound().toSeconds() + 1);

            assertEquals(FireStatus.COMPLETED.name(), handler.fire(armedFor(2, "decision-A"), SCHEDULE_ID, null, "", TIMEOUT).status());
            assertEquals(1.0, refused(ConversationContinuations.REASON_SUPERSEDED));
            assertEquals(0.0, deferred());
            verifyNoInteractions(conversationService);
        }

        @Test
        @DisplayName("past the bound, a newer decision never armed lets A run, as before the fence")
        void pastTheBoundAnUnarmedNewerDecisionRuns() throws Exception {
            newerDecisionPending(ConversationState.READY, continuations.deferBound().toSeconds() + 1);
            turnSettles(ConversationState.READY, false);

            assertEquals(FireStatus.COMPLETED.name(), handler.fire(armedFor(2, "decision-A"), SCHEDULE_ID, null, "", TIMEOUT).status());
            assertEquals(1.0, run());
            assertEquals(0.0, deferred());
            assertEquals(0.0, refused(ConversationContinuations.REASON_SUPERSEDED));
        }

        @Test
        @DisplayName("past the bound, a recovery's unfinished disabled row is not an arm: A runs")
        void pastTheBoundARecoveryRowIsNotAnArm() throws Exception {
            newerRow(false, ConversationContinuations.DISABLED_ARMING);
            newerDecisionPending(ConversationState.READY, continuations.deferBound().toSeconds() + 1);
            turnSettles(ConversationState.READY, false);

            assertEquals(FireStatus.COMPLETED.name(), handler.fire(armedFor(2, "decision-A"), SCHEDULE_ID, null, "", TIMEOUT).status());
            assertEquals(1.0, run());
        }

        @Test
        @DisplayName("a newer row a recovery took back unarmed is no cancel: inside the bound A waits, past it A runs")
        void aRecoveryAbandonedNewerRowIsNoCancel() throws Exception {
            // A recovery found B's record gone (an ordinary turn removed it after A read
            // it) and took B's never-enabled row back; its delete has not landed yet.
            newerRow(false, ConversationContinuations.DISABLED_ABANDONED);
            newerDecisionPending(ConversationState.READY, 10);
            assertDeferred(handler.fire(armedFor(2, "decision-A"), SCHEDULE_ID, null, "", TIMEOUT));
            assertEquals(0.0, refused(ConversationContinuations.REASON_SUPERSEDED), "not retired as if B had been cancelled");

            newerDecisionPending(ConversationState.READY, continuations.deferBound().toSeconds() + 1);
            turnSettles(ConversationState.READY, false);

            assertEquals(FireStatus.COMPLETED.name(), handler.fire(armedFor(2, "decision-A"), SCHEDULE_ID, null, "", TIMEOUT).status());
            assertEquals(1.0, run());
            assertEquals(0.0, refused(ConversationContinuations.REASON_SUPERSEDED));
        }

        @Test
        @DisplayName("just inside the bound it still defers")
        void insideTheBoundDefers() throws Exception {
            newerDecisionPending(ConversationState.READY, continuations.deferBound().toSeconds() - 1);

            assertDeferred(handler.fire(armedFor(2, "decision-A"), SCHEDULE_ID, null, "", TIMEOUT));
            verifyNoInteractions(conversationService);
        }

        @Test
        @DisplayName("the bound is the grace period plus two sweep passes, or the grace period alone with the sweep off")
        void boundFollowsTheSweep() {
            continuations.recoveryGracePeriod = Duration.ofSeconds(30);
            continuations.recoveryInterval = Duration.ofSeconds(20);
            assertEquals(Duration.ofSeconds(70), continuations.deferBound());
            continuations.recoveryEnabled = false;
            assertEquals(Duration.ofSeconds(30), continuations.deferBound());
        }

        @Test
        @DisplayName("a cancel wins while A waits: a fenced newer row retires A at once, inside the bound")
        void cancelledWhileDeferredNeverRuns() throws Exception {
            newerDecisionPending(ConversationState.READY, 10);
            assertDeferred(handler.fire(armedFor(2, "decision-A"), SCHEDULE_ID, null, "", TIMEOUT));

            // The cancel's fence took B's row before it removed the record.
            newerRow(false, ConversationContinuations.DISABLED_WITHDRAWN);

            assertEquals(FireStatus.COMPLETED.name(), handler.fire(armedFor(2, "decision-A"), SCHEDULE_ID, null, "", TIMEOUT).status());
            assertEquals(1.0, refused(ConversationContinuations.REASON_SUPERSEDED));
            verifyNoInteractions(conversationService);
        }

        @Test
        @DisplayName("an ended or paused conversation stops A instead of deferring it")
        void endedOrPausedStopsInsteadOfDeferring() throws Exception {
            newerDecisionPending(ConversationState.ENDED, 10);
            assertEquals(FireStatus.COMPLETED.name(), handler.fire(armedFor(2, "decision-A"), SCHEDULE_ID, null, "", TIMEOUT).status());
            assertEquals(1.0, refused(ConversationContinuations.REASON_ENDED));

            newerDecisionPending(ConversationState.AWAITING_HUMAN, 10);
            assertEquals(FireStatus.COMPLETED.name(), handler.fire(armedFor(2, "decision-A"), SCHEDULE_ID, null, "", TIMEOUT).status());
            assertEquals(1.0, refused(ConversationContinuations.REASON_AWAITING_HUMAN));
            assertEquals(0.0, deferred());
            verifyNoInteractions(conversationService);
        }

        @Test
        @DisplayName("a schedule store that cannot answer fails the fire rather than guessing")
        void unreadableRowFails() throws Exception {
            doThrow(new IResourceStore.ResourceStoreException("down")).when(scheduleStore).readScheduleFromPrimary(newerRow);
            newerDecisionPending(ConversationState.READY, continuations.deferBound().toSeconds() + 1);

            assertEquals(FireStatus.FAILED.name(), handler.fire(armedFor(2, "decision-A"), SCHEDULE_ID, null, "", TIMEOUT).status());
            verifyNoInteractions(conversationService);
        }
    }
}
