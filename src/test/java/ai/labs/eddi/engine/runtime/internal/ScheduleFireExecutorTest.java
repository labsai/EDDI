/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime.internal;

import static org.junit.jupiter.api.Assertions.assertFalse;
import ai.labs.eddi.engine.security.ClientContextGuard;
import ai.labs.eddi.engine.security.spaces.directory.UserDirectory;
import ai.labs.eddi.engine.security.spaces.directory.DirectoryUser;
import ai.labs.eddi.engine.agenttests.AgentTestConversations;
import java.util.Set;
import ai.labs.eddi.engine.security.TurnToolCeiling;
import ai.labs.eddi.engine.alerts.AlertMaintenanceService;
import ai.labs.eddi.engine.alerts.AlertSchedules;
import ai.labs.eddi.engine.documents.job.DocumentJobSchedules;
import ai.labs.eddi.engine.documents.job.DocumentJobStoreException;
import ai.labs.eddi.engine.documents.job.DocumentJobSweeper;
import ai.labs.eddi.engine.documents.library.DocumentLibraryReaper;
import ai.labs.eddi.engine.documents.library.DocumentLibrarySchedules;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration.FireStatus;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration.TriggerType;
import ai.labs.eddi.engine.schedule.model.ScheduleFireLog;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.EmailApprovalGate;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.engine.security.TurnOriginTestSupport;
import ai.labs.eddi.engine.userevents.UserEvent;
import ai.labs.eddi.engine.userevents.UserEventAudience;
import ai.labs.eddi.engine.userevents.UserEventPublisher;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.continuation.ContinuationFireHandler;
import ai.labs.eddi.engine.health.HealthRollupService;
import ai.labs.eddi.engine.health.HealthSchedules;
import ai.labs.eddi.engine.continuation.ConversationContinuations;
import ai.labs.eddi.engine.internal.HitlTimeoutHandler;
import ai.labs.eddi.engine.internal.TurnIdempotencyService;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.ConversationMemoryUtilities;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.integrations.email.EmailMailboxPoller;
import ai.labs.eddi.integrations.email.EmailPollSchedules;
import ai.labs.eddi.integrations.watch.WatchPollSchedules;
import ai.labs.eddi.integrations.watch.WatchPoller;
import ai.labs.eddi.configs.properties.model.Property;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.model.TurnError;
import ai.labs.eddi.modules.llm.tools.ToolCostTracker;
import ai.labs.eddi.modules.llm.tools.impl.FollowUpTools;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.ArgumentCaptor;

import java.util.concurrent.CompletableFuture;
import java.time.Duration;
import ai.labs.eddi.modules.ingestion.IngestionPipeline;
import ai.labs.eddi.modules.ingestion.RagIngestionSchedules;
import ai.labs.eddi.modules.ingestion.RagSourceIngestionService;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link ScheduleFireExecutor}.
 */
class ScheduleFireExecutorTest {

    private IConversationService conversationService;
    private IScheduleStore scheduleStore;
    private HitlTimeoutHandler hitlTimeoutHandler;
    private DreamService dreamService;
    private TeamCadenceService teamCadenceService;
    private ToolCostTracker toolCostTracker;
    private IConversationMemoryStore conversationMemoryStore;
    private RagSourceIngestionService ragSourceIngestionService;
    private ScheduleFireExecutor executor;

    @BeforeEach
    void setUp() throws Exception {
        conversationService = mock(IConversationService.class);
        scheduleStore = mock(IScheduleStore.class);
        // A conversationStrategy=new fire records its conversation before it sends the
        // turn; by default the record succeeds.
        when(scheduleStore.recordOccurrenceConversation(any(), any(), any(), any(), any())).thenReturn(true);
        // ...and a persistent fire that starts a conversation records it, fenced to its
        // claim; by default the row still holds that claim.
        when(scheduleStore.recordPersistentConversation(any(), any(), any())).thenReturn(true);
        hitlTimeoutHandler = mock(HitlTimeoutHandler.class);
        dreamService = mock(DreamService.class);
        teamCadenceService = mock(TeamCadenceService.class);
        toolCostTracker = mock(ToolCostTracker.class);

        executor = new ScheduleFireExecutor();
        // Inject mocks via reflection (field injection)
        setField(executor, "conversationService", conversationService);
        setField(executor, "scheduleStore", scheduleStore);
        setField(executor, "hitlTimeoutHandler", hitlTimeoutHandler);
        setField(executor, "dreamService", dreamService);
        setField(executor, "teamCadenceService", teamCadenceService);
        setField(executor, "toolCostTracker", toolCostTracker);
        ragSourceIngestionService = mock(RagSourceIngestionService.class);
        setField(executor, "ragSourceIngestionService", ragSourceIngestionService);
        conversationMemoryStore = mock(IConversationMemoryStore.class);
        setField(executor, "conversationMemoryStore", conversationMemoryStore);
    }

    /**
     * A stored persistent conversation of agent-1 in {@code state} with
     * {@code steps} steps.
     */
    private void storedConversation(String conversationId, ConversationState state, int steps) throws Exception {
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setConversationId(conversationId);
        snapshot.setAgentId("agent-1");
        snapshot.setConversationState(state);
        for (int i = 0; i < steps; i++) {
            snapshot.getConversationSteps().add(new ConversationMemorySnapshot.ConversationStepSnapshot());
        }
        when(conversationMemoryStore.loadConversationMemorySnapshot(conversationId)).thenReturn(snapshot);
    }

    private void sayIsSkipped(String conversationId, ConversationState state) throws Exception {
        doAnswer(inv -> {
            var skipped = new SimpleConversationMemorySnapshot();
            skipped.setConversationState(state);
            ((IConversationService.ConversationResponseHandler) inv.getArgument(8)).onSkipped(skipped);
            return null;
        }).when(conversationService).say(any(), any(), eq(conversationId), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
    }

    private void sayCompletes(String conversationId) throws Exception {
        doAnswer(inv -> {
            ((IConversationService.ConversationResponseHandler) inv.getArgument(8)).onComplete(null);
            return null;
        }).when(conversationService).say(any(), any(), eq(conversationId), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
    }

    /**
     * The outcome of a fire has to come from the SNAPSHOT, not from the latch.
     * <p>
     * The latch is counted down from {@code Conversation.runStep}'s finally block,
     * which also runs on the failure branch, and {@code ConversationService.say}
     * swallows the {@code LifecycleException} — so "the handler was called" only
     * ever meant "the turn was attempted". Reporting COMPLETED there made every
     * in-pipeline failure (LLM outage, tool error, unresolvable workflow config)
     * look like a green fire: failCount never incremented, backoff never applied,
     * nothing was ever dead-lettered, and the deadlettered counter operators are
     * told to alert on stayed flat while a nightly agent errored for a month.
     */
    /**
     * The fire-time check covers every path that stores a schedule (REST, MCP,
     * import): a fire never acts as a reserved agent-test user id.
     */
    @Test
    void aScheduleRunningAsAReservedAgentTestUserIdIsNotFired() {
        var schedule = new ScheduleConfiguration();
        schedule.setId("sched-1");
        schedule.setUserId("Agent-Test:0123456789abcdef01234567:0:1");

        var e = assertThrows(IllegalStateException.class, () -> ScheduleFireExecutor.scheduleUserId(schedule));

        assertTrue(e.getMessage().contains("reserved"), e.getMessage());
        schedule.setUserId("alice");
        assertEquals("alice", ScheduleFireExecutor.scheduleUserId(schedule));
    }

    @Test
    void alertMaintenanceRunsAsASystemJobAndLogsOnlyWhenItDidSomething() throws Exception {
        AlertMaintenanceService maintenance = mock(AlertMaintenanceService.class);
        setField(executor, "alertMaintenanceService", maintenance);
        var schedule = new ScheduleConfiguration();
        schedule.setId("alerts");
        schedule.setName(AlertSchedules.SCHEDULE_NAME);
        schedule.setMetadata(AlertSchedules.maintenanceMetadata());

        when(maintenance.run()).thenReturn(new AlertMaintenanceService.Result(0, 0, 0, 0));
        ScheduleFireLog idle = executor.fire(schedule, "node-1", 1);
        assertEquals(FireStatus.COMPLETED.name(), idle.status());
        verify(scheduleStore, never()).logFire(any());

        when(maintenance.run()).thenReturn(new AlertMaintenanceService.Result(2, 1, 0, 0));
        executor.fire(schedule, "node-1", 1);
        verify(scheduleStore).logFire(any());

        when(maintenance.run()).thenThrow(new IllegalStateException("db down"));
        assertEquals(FireStatus.FAILED.name(), executor.fire(schedule, "node-1", 1).status());
        verify(conversationService, never()).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
    }

    @Test
    void documentJobSweepRunsAsASystemJobBeforeTheCreatorCheckAndLogsOnlyWhenItDidSomething() throws Exception {
        DocumentJobSweeper sweeper = mock(DocumentJobSweeper.class);
        setField(executor, "documentJobSweeper", sweeper);
        var schedule = new ScheduleConfiguration();
        schedule.setId("document-jobs");
        schedule.setName(DocumentJobSchedules.SCHEDULE_NAME);
        schedule.setMetadata(DocumentJobSchedules.sweeperMetadata());

        when(sweeper.sweep()).thenReturn(new DocumentJobSweeper.Result(0, 0, 0, 0, 0, 0, 0));
        ScheduleFireLog idle = executor.fire(schedule, "node-1", 1);
        assertEquals(FireStatus.COMPLETED.name(), idle.status());
        verify(scheduleStore, never()).logFire(any());

        when(sweeper.sweep()).thenReturn(new DocumentJobSweeper.Result(0, 1, 2, 2, 0, 0, 0));
        executor.fire(schedule, "node-1", 1);
        verify(scheduleStore).logFire(any());

        when(sweeper.sweep()).thenThrow(new DocumentJobStoreException("db down"));
        assertEquals(FireStatus.FAILED.name(), executor.fire(schedule, "node-1", 1).status());
        verify(conversationService, never()).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
    }

    @Test
    void documentLibraryReapRunsAsASystemJobBeforeTheCreatorCheckAndLogsOnlyWhenItDidSomething() throws Exception {
        DocumentLibraryReaper reaper = mock(DocumentLibraryReaper.class);
        setField(executor, "documentLibraryReaper", reaper);
        var schedule = new ScheduleConfiguration();
        schedule.setId("document-library");
        schedule.setName(DocumentLibrarySchedules.SCHEDULE_NAME);
        schedule.setMetadata(DocumentLibrarySchedules.reaperMetadata());

        when(reaper.reap()).thenReturn(new DocumentLibraryReaper.Result(0, 0, 0, 0, 0));
        ScheduleFireLog idle = executor.fire(schedule, "node-1", 1);
        assertEquals(FireStatus.COMPLETED.name(), idle.status());
        verify(scheduleStore, never()).logFire(any());

        when(reaper.reap()).thenReturn(new DocumentLibraryReaper.Result(2, 1, 0, 0, 0));
        assertEquals(FireStatus.COMPLETED.name(), executor.fire(schedule, "node-1", 1).status());
        verify(scheduleStore).logFire(any());

        when(reaper.reap()).thenReturn(new DocumentLibraryReaper.Result(1, 0, 0, 0, 1));
        assertEquals(FireStatus.FAILED.name(), executor.fire(schedule, "node-1", 1).status(), "a failed deletion or step");

        when(reaper.reap()).thenThrow(new IllegalStateException("db down"));
        assertEquals(FireStatus.FAILED.name(), executor.fire(schedule, "node-1", 1).status());
        verify(conversationService, never()).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
    }

    /**
     * The startup workflow of a conversation the fire starts runs under the fire's
     * allowance, and the turn gets only what is left of it — one budget, not two.
     */
    @Test
    @SuppressWarnings("unchecked")
    void fire_newConversation_startupAndTurnShareOneMaxCostPerFire() throws Exception {
        var schedule = makeCronSchedule("sched-cap", "new");
        schedule.setMaxCostPerFire(0.5);
        when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-cap", null));
        var done = new SimpleConversationMemorySnapshot();
        done.setConversationState(ConversationState.READY);
        doAnswer(inv -> {
            ((IConversationService.ConversationResponseHandler) inv.getArgument(8)).onComplete(done);
            return null;
        }).when(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
        var spied = spy(executor);
        doReturn(0.2).when(spied).startupSpend("conv-cap");

        spied.fire(schedule, "instance-1", 1);

        ArgumentCaptor<Map<String, Context>> startContext = ArgumentCaptor.forClass(Map.class);
        verify(conversationService).startConversation(any(), eq("agent-1"), eq("system:scheduler"), startContext.capture());
        assertEquals(0.5, startContext.getValue().get(ScheduleConfiguration.CONTEXT_MAX_COST_PER_FIRE).getValue());
        ArgumentCaptor<InputData> input = ArgumentCaptor.forClass(InputData.class);
        verify(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), input.capture(), anyBoolean(), any());
        assertEquals(0.3, (double) input.getValue().getContext().get(ScheduleConfiguration.CONTEXT_MAX_COST_PER_FIRE).getValue(), 1e-9);
    }

    /**
     * A fired check-back's turn is told that its input is the agent's own note, and
     * which check-back in a row it is — on the start turn and the message turn.
     */
    @Test
    @SuppressWarnings("unchecked")
    void fire_checkBack_inputIsFramedAsTheAgentsNoteAndCarriesTheChainDepth() throws Exception {
        var schedule = makeCronSchedule("sched-followup", "new");
        schedule.setMessage("Check the approvals again");
        schedule.setMetadata(new LinkedHashMap<>(Map.of(FollowUpTools.METADATA_TYPE_KEY, FollowUpTools.METADATA_TYPE_VALUE,
                FollowUpTools.METADATA_DEPTH, 2)));
        when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-followup", null));
        var done = new SimpleConversationMemorySnapshot();
        done.setConversationState(ConversationState.READY);
        doAnswer(inv -> {
            ((IConversationService.ConversationResponseHandler) inv.getArgument(8)).onComplete(done);
            return null;
        }).when(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        executor.fire(schedule, "instance-1", 1);

        ArgumentCaptor<InputData> input = ArgumentCaptor.forClass(InputData.class);
        verify(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), input.capture(), anyBoolean(), any());
        assertEquals(FollowUpTools.FIRED_NOTE_HEADING + "\nCheck the approvals again", input.getValue().getInput());
        assertEquals("2", input.getValue().getContext().get(ClientContextGuard.KEY_FOLLOW_UP_DEPTH).getValue());
        ArgumentCaptor<Map<String, Context>> startContext = ArgumentCaptor.forClass(Map.class);
        verify(conversationService).startConversation(any(), eq("agent-1"), eq("system:scheduler"), startContext.capture());
        assertEquals("2", startContext.getValue().get(ClientContextGuard.KEY_FOLLOW_UP_DEPTH).getValue());
    }

    /** A schedule a person wrote is sent as written, with no chain depth. */
    @Test
    void fire_ordinarySchedule_inputIsUnchanged() throws Exception {
        var schedule = makeCronSchedule("sched-plain", "new");
        schedule.setMessage("Good morning");
        when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-plain", null));
        var done = new SimpleConversationMemorySnapshot();
        done.setConversationState(ConversationState.READY);
        doAnswer(inv -> {
            ((IConversationService.ConversationResponseHandler) inv.getArgument(8)).onComplete(done);
            return null;
        }).when(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        executor.fire(schedule, "instance-1", 1);

        ArgumentCaptor<InputData> input = ArgumentCaptor.forClass(InputData.class);
        verify(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), input.capture(), anyBoolean(), any());
        assertEquals("Good morning", input.getValue().getInput());
        assertFalse(input.getValue().getContext().containsKey(ClientContextGuard.KEY_FOLLOW_UP_DEPTH));
    }

    /**
     * Email plan v3 §5.3: a check-back a mail-started turn booked fires into a
     * conversation that is just as tainted, the new one included.
     */
    @Test
    @SuppressWarnings("unchecked")
    void fire_checkBackUnderACeiling_carriesTheCeilingIntoTheStartAndTheTurn() throws Exception {
        // Email plan v3 §9: the ceiling a check-back was booked under holds in the
        // conversation it starts and in the turn it submits.
        var schedule = makeCronSchedule("sched-ceiling", "new");
        schedule.setMetadata(new HashMap<>(Map.of(TurnOrigin.CONTEXT_KEY, TurnOrigin.EMAIL, TurnToolCeiling.CONTEXT_KEY, List.of("kb_search"))));
        when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-ceiling", null));
        var done = new SimpleConversationMemorySnapshot();
        done.setConversationState(ConversationState.READY);
        doAnswer(inv -> {
            ((IConversationService.ConversationResponseHandler) inv.getArgument(8)).onComplete(done);
            return null;
        }).when(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        executor.fire(schedule, "instance-1", 1);

        ArgumentCaptor<Map<String, Context>> startContext = ArgumentCaptor.forClass(Map.class);
        verify(conversationService).startConversation(any(), eq("agent-1"), eq("system:scheduler"), startContext.capture());
        assertEquals(Set.of("kb_search"), TurnToolCeiling.fromContext(startContext.getValue()));
        ArgumentCaptor<InputData> input = ArgumentCaptor.forClass(InputData.class);
        verify(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), input.capture(), anyBoolean(), any());
        assertEquals(Set.of("kb_search"), TurnToolCeiling.fromContext(input.getValue().getContext()));
    }

    @Test
    @SuppressWarnings("unchecked")
    void fire_taintedCheckBack_carriesTheOriginIntoTheStartAndTheTurn() throws Exception {
        var schedule = makeCronSchedule("sched-taint", "new");
        schedule.setMetadata(new HashMap<>(Map.of(TurnOrigin.CONTEXT_KEY, TurnOrigin.EMAIL)));
        when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-taint", null));
        var done = new SimpleConversationMemorySnapshot();
        done.setConversationState(ConversationState.READY);
        doAnswer(inv -> {
            ((IConversationService.ConversationResponseHandler) inv.getArgument(8)).onComplete(done);
            return null;
        }).when(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        executor.fire(schedule, "instance-1", 1);

        ArgumentCaptor<Map<String, Context>> startContext = ArgumentCaptor.forClass(Map.class);
        verify(conversationService).startConversation(any(), eq("agent-1"), eq("system:scheduler"), startContext.capture());
        assertEquals(TurnOrigin.EMAIL, TurnOrigin.fromContext(startContext.getValue()));
        ArgumentCaptor<InputData> input = ArgumentCaptor.forClass(InputData.class);
        verify(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), input.capture(), anyBoolean(), any());
        assertEquals(TurnOrigin.EMAIL, TurnOrigin.fromContext(input.getValue().getContext()));
    }

    @Test
    void fire_checkBackBookedWithheld_startsAndRunsWithheld() throws Exception {
        var seen = new ArrayList<Boolean>();
        when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any())).thenAnswer(inv -> {
            seen.add(CallerIdentityContext.isCredentialsWithheld());
            return new IConversationService.ConversationResult("conv-withheld", null);
        });
        var done = new SimpleConversationMemorySnapshot();
        done.setConversationState(ConversationState.READY);
        doAnswer(inv -> {
            seen.add(CallerIdentityContext.isCredentialsWithheld());
            ((IConversationService.ConversationResponseHandler) inv.getArgument(8)).onComplete(done);
            return null;
        }).when(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
        // As FollowUpTools books it; the second is a schedule of any other kind.
        var booked = makeCronSchedule("sched-withheld", "new");
        booked.setMetadata(new HashMap<>(Map.of(FollowUpTools.METADATA_TYPE_KEY, FollowUpTools.METADATA_TYPE_VALUE, "credentialsWithheld", true)));
        var plain = makeCronSchedule("sched-plain", "new");

        executor.fire(booked, "instance-1", 1);
        executor.fire(plain, "instance-1", 1);

        assertEquals(List.of(true, true, false, false), seen);
        assertFalse(CallerIdentityContext.isCredentialsWithheld());
    }

    private ArgumentCaptor<Map<String, Context>> fireNewConversationWithMetadata(Map<String, Object> metadata) throws Exception {
        var schedule = makeCronSchedule("sched-gate", "new");
        schedule.setMetadata(new HashMap<>(metadata));
        when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-gate", null));
        var done = new SimpleConversationMemorySnapshot();
        done.setConversationState(ConversationState.READY);
        doAnswer(inv -> {
            ((IConversationService.ConversationResponseHandler) inv.getArgument(8)).onComplete(done);
            return null;
        }).when(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        executor.fire(schedule, "instance-1", 1);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Context>> startContext = ArgumentCaptor.forClass(Map.class);
        verify(conversationService).startConversation(any(), eq("agent-1"), eq("system:scheduler"), startContext.capture());
        return startContext;
    }

    /**
     * A check-back a mail-started turn booked starts its new conversation under the
     * gate of that turn - the tool overlay and the rule-call refusal apply from
     * CONVERSATION_START on - without a start-turn pause (the scheduled message is
     * the turn that waits, see ConversationEmailPreRunTest).
     */
    @Test
    void fire_taintedCheckBack_startsTheNewConversationUnderTheCarriedEmailGate() throws Exception {
        var startContext = fireNewConversationWithMetadata(Map.of(TurnOrigin.CONTEXT_KEY, TurnOrigin.EMAIL,
                EmailApprovalGate.SCHEDULE_METADATA_KEY,
                Map.of("policy", "everyTurn", "readOnlyTools", List.of("lookup"), "rejectedReply", "No.")));

        @SuppressWarnings("unchecked")
        Map<String, Object> gate = (Map<String, Object>) startContext.getValue().get(EmailApprovalGate.CONTEXT_KEY).getValue();
        assertEquals("everyTurn", gate.get("policy"));
        assertEquals(List.of("lookup"), gate.get("readOnlyTools"));
        assertEquals("No.", gate.get("rejectedReply"));
        assertEquals(false, gate.get("preRun"), "the start holds nothing a mail wrote: the message turn waits, not the start");
    }

    @Test
    void fire_taintedCheckBackWithAnUnreadableGate_failsClosed() throws Exception {
        var startContext = fireNewConversationWithMetadata(
                Map.of(TurnOrigin.CONTEXT_KEY, TurnOrigin.EMAIL, EmailApprovalGate.SCHEDULE_METADATA_KEY, "garbage"));

        @SuppressWarnings("unchecked")
        Map<String, Object> gate = (Map<String, Object>) startContext.getValue().get(EmailApprovalGate.CONTEXT_KEY).getValue();
        assertEquals("actions", gate.get("policy"));
        assertEquals(List.of(), gate.get("readOnlyTools"));
    }

    @Test
    void fire_taintedCheckBackWithoutAGate_startsWithNone() throws Exception {
        assertFalse(fireNewConversationWithMetadata(Map.of(TurnOrigin.CONTEXT_KEY, TurnOrigin.EMAIL)).getValue()
                .containsKey(EmailApprovalGate.CONTEXT_KEY));
    }

    @Test
    void fire_gateWithoutTheTaint_isNotArmed() throws Exception {
        assertFalse(fireNewConversationWithMetadata(Map.of(EmailApprovalGate.SCHEDULE_METADATA_KEY, Map.of("policy", "everyTurn"))).getValue()
                .containsKey(EmailApprovalGate.CONTEXT_KEY), "the gate is armed only for a tainted turn");
    }

    /**
     * A schedule a mail-tainted request created over the API carries the
     * fail-closed gate; its new conversation starts under exactly that gate.
     */
    @Test
    void fire_apiCreatedTaintedSchedule_startsUnderTheFailClosedGate() throws Exception {
        var startContext = fireNewConversationWithMetadata(
                Map.of(TurnOrigin.CONTEXT_KEY, TurnOrigin.EMAIL, EmailApprovalGate.SCHEDULE_METADATA_KEY, EmailApprovalGate.failClosedCarried()));

        @SuppressWarnings("unchecked")
        Map<String, Object> gate = (Map<String, Object>) startContext.getValue().get(EmailApprovalGate.CONTEXT_KEY).getValue();
        assertEquals("actions", gate.get("policy"));
        assertEquals(List.of(), gate.get("readOnlyTools"));
    }

    /**
     * A persistent schedule whose conversation was started before the schedule
     * carried its gate (an edit by a tainted request gated it later): continuing
     * that conversation would run the scheduled message under the conversation's
     * gate - none. The fire starts a new conversation under the schedule's gate.
     */
    @Test
    void fire_persistentConversationThatDoesNotRecordTheSchedulesGate_isReplacedByOneStartedUnderIt() throws Exception {
        ArgumentCaptor<Map<String, Context>> startContext = firePersistentGated("conv-ungated", null);

        @SuppressWarnings("unchecked")
        Map<String, Object> gate = (Map<String, Object>) startContext.getValue().get(EmailApprovalGate.CONTEXT_KEY).getValue();
        assertEquals("everyTurn", gate.get("policy"));
        assertEquals(List.of("lookup"), gate.get("readOnlyTools"));
        verify(scheduleStore).recordPersistentConversation("sched-pgate", "conv-new", schedule.getFireId());
        verify(conversationService).say(any(), any(), eq("conv-new"), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
    }

    /**
     * A retry may not swap the conversation: an earlier attempt that timed out can
     * still commit in the old one, and the occurrence key is scoped to one
     * conversation, so a new one would run the input a second time.
     */
    @Test
    void fire_retryOfAnOccurrence_neverReplacesTheConversationOnAGateMismatch() throws Exception {
        firePersistentGated("conv-ungated", null, 2);

        verify(conversationService, never()).startConversation(any(), any(), any(), any());
        verify(conversationService, never()).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
    }

    @Test
    void fire_persistentConversationRecordingANoneGate_isReplacedToo() throws Exception {
        firePersistentGated("conv-none", Map.of("policy", "none"));

        verify(conversationService).say(any(), any(), eq("conv-new"), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
    }

    @Test
    void fire_persistentConversationRecordingTheSchedulesGate_isContinued() throws Exception {
        firePersistentGated("conv-gated", Map.of("policy", "everyTurn", "readOnlyTools", List.of("lookup")));

        verify(conversationService, never()).startConversation(any(), any(), any(), any());
        verify(conversationService).say(any(), any(), eq("conv-gated"), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
    }

    @Test
    void recordsScheduleGate_onlyAnArmedGateOfATaintedScheduleThatIsNotABookersCheckBackNeedsRecording() {
        var conversation = new ConversationMemorySnapshot();
        Map<String, Object> gate = Map.of("policy", "actions", "readOnlyTools", List.of());
        var schedule = makeCronSchedule("s", "persistent");

        schedule.setMetadata(Map.of(EmailApprovalGate.SCHEDULE_METADATA_KEY, gate));
        assertTrue(ScheduleFireExecutor.recordsScheduleGate(schedule, conversation), "untainted: the gate is not armed");
        schedule.setMetadata(Map.of(TurnOrigin.CONTEXT_KEY, TurnOrigin.EMAIL, EmailApprovalGate.SCHEDULE_METADATA_KEY, Map.of("policy", "none")));
        assertTrue(ScheduleFireExecutor.recordsScheduleGate(schedule, conversation), "an explicit none arms nothing");
        schedule.setMetadata(Map.of(TurnOrigin.CONTEXT_KEY, TurnOrigin.EMAIL, EmailApprovalGate.SCHEDULE_METADATA_KEY, gate));
        assertFalse(ScheduleFireExecutor.recordsScheduleGate(schedule, conversation));
        schedule.setMetadata(Map.of(TurnOrigin.CONTEXT_KEY, TurnOrigin.EMAIL, EmailApprovalGate.SCHEDULE_METADATA_KEY, "garbage"));
        assertFalse(ScheduleFireExecutor.recordsScheduleGate(schedule, conversation), "an unreadable gate is the fail-closed one");
        conversation.setEmailApprovalGate(new HashMap<>(Map.of("policy", "actions", "readOnlyTools", List.of())));
        assertTrue(ScheduleFireExecutor.recordsScheduleGate(schedule, conversation));

        // A check-back continuing its booker's conversation: that conversation's own
        // (latest mail's) gate governs, by design.
        var checkBack = makeCronSchedule("cb", "persistent");
        checkBack.setPersistentConversationId("conv-booker");
        checkBack.setMetadata(Map.of(TurnOrigin.CONTEXT_KEY, TurnOrigin.EMAIL, EmailApprovalGate.SCHEDULE_METADATA_KEY, gate,
                FollowUpTools.METADATA_TYPE_KEY, FollowUpTools.METADATA_TYPE_VALUE, "conversationId", "conv-booker"));
        assertTrue(ScheduleFireExecutor.recordsScheduleGate(checkBack, new ConversationMemorySnapshot()));
    }

    private ScheduleConfiguration schedule;

    private ArgumentCaptor<Map<String, Context>> firePersistentGated(String conversationId, Map<String, Object> recorded) throws Exception {
        return firePersistentGated(conversationId, recorded, 1);
    }

    private ArgumentCaptor<Map<String, Context>> firePersistentGated(String conversationId, Map<String, Object> recorded, int attempt)
            throws Exception {
        schedule = makeCronSchedule("sched-pgate", "persistent");
        schedule.setPersistentConversationId(conversationId);
        schedule.setMetadata(new HashMap<>(Map.of(TurnOrigin.CONTEXT_KEY, TurnOrigin.EMAIL, EmailApprovalGate.SCHEDULE_METADATA_KEY,
                Map.of("policy", "everyTurn", "readOnlyTools", List.of("lookup")))));
        var existing = new ConversationMemorySnapshot();
        existing.setConversationId(conversationId);
        existing.setAgentId("agent-1");
        existing.setConversationState(ConversationState.READY);
        existing.getConversationSteps().add(new ConversationMemorySnapshot.ConversationStepSnapshot());
        existing.setEmailApprovalGate(recorded == null ? null : new HashMap<>(recorded));
        when(conversationMemoryStore.loadConversationMemorySnapshot(conversationId)).thenReturn(existing);
        when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-new", null));
        var done = new SimpleConversationMemorySnapshot();
        done.setConversationState(ConversationState.READY);
        doAnswer(inv -> {
            ((IConversationService.ConversationResponseHandler) inv.getArgument(8)).onComplete(done);
            return null;
        }).when(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        executor.fire(schedule, "instance-1", attempt);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Context>> startContext = ArgumentCaptor.forClass(Map.class);
        verify(conversationService, atMost(1)).startConversation(any(), eq("agent-1"), eq("system:scheduler"), startContext.capture());
        return startContext;
    }

    @Test
    void startupSpend_unreadableAccountingCountsAsEverythingSpent_notAsNothing() throws Exception {
        when(conversationMemoryStore.loadConversationMemorySnapshot("conv-x")).thenThrow(new IllegalStateException("store down"));

        double spent = executor.startupSpend("conv-x");

        // Counting it as nothing would hand the turn the full allowance on top of
        // whatever startup spent.
        assertEquals(Double.POSITIVE_INFINITY, spent);
        assertEquals(Double.MIN_VALUE, ScheduleFireExecutor.remainingAllowance(0.5, spent), "the turn is left with no usable allowance");
    }

    @Test
    void remainingAllowance_neverTurnsAnExhaustedCapIntoUnlimited() {
        assertEquals(0.3, ScheduleFireExecutor.remainingAllowance(0.5, 0.2), 1e-9);
        assertEquals(Double.MIN_VALUE, ScheduleFireExecutor.remainingAllowance(0.5, 0.7));
        assertEquals(0.0, ScheduleFireExecutor.remainingAllowance(0.0, 0.7), "zero means unlimited and stays so");
    }

    @Test
    void fire_conversationEndedInError_isRecordedFailedNotCompleted() throws Exception {
        var schedule = makeCronSchedule("sched-err", "new");
        when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-err", null));

        var errored = new SimpleConversationMemorySnapshot();
        errored.setConversationState(ConversationState.ERROR);
        doAnswer(inv -> {
            ((IConversationService.ConversationResponseHandler) inv.getArgument(8)).onComplete(errored);
            return null;
        }).when(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 1);

        assertEquals(FireStatus.FAILED.name(), result.status());
        assertNotNull(result.errorMessage(), "a failed fire must record why, or the fire log says nothing went wrong");

        ArgumentCaptor<ScheduleFireLog> logged = ArgumentCaptor.forClass(ScheduleFireLog.class);
        verify(scheduleStore).logFire(logged.capture());
        assertEquals(FireStatus.FAILED.name(), logged.getValue().status());
    }

    /**
     * A SKIPPED turn is not a successful fire.
     * <p>
     * {@code ConversationResponseHandler.onSkipped} defaults to {@code onComplete},
     * so a single-method handler cannot tell them apart — and {@code onSkipped}
     * means the coordinator DROPPED the input without consuming it, because the
     * conversation was already IN_PROGRESS or AWAITING_HUMAN when the queued turn
     * ran. That is the ordinary case for {@code conversationStrategy=persistent}
     * (the default for every HEARTBEAT) while a previous fire is still executing,
     * or while a human is chatting in the same conversation. Recorded COMPLETED,
     * the poller re-armed the schedule and cleared failCount: the message the
     * schedule existed to send was lost, with a green fire log and a null
     * errorMessage.
     * <p>
     * It is not a FAILED fire either — that was the over-correction. A skip is its
     * own outcome: visible in the fire log with a reason, but never fed to the
     * retry/dead-letter machine, because a persistent heartbeat is skipped on every
     * fire for as long as its conversation is paused and a HITL approval left open
     * for ~21 minutes would otherwise dead-letter it. See
     * {@code SchedulePollerService.onFireSkipped}.
     */
    @Test
    void fire_turnSkippedBecauseTheConversationWasBusy_isRecordedSkipped() throws Exception {
        // persistent: a conversation shared with people, where busy is someone else's
        // turn. (In a conversation of its own occurrence busy means an earlier attempt
        // — see fire_newStrategy_busyWithAnEarlierAttempt_isFailedAndRetried.)
        var schedule = makeCronSchedule("sched-skip", "persistent");
        when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-skip", null));

        var busy = new SimpleConversationMemorySnapshot();
        busy.setConversationState(ConversationState.IN_PROGRESS);
        doAnswer(inv -> {
            ((IConversationService.ConversationResponseHandler) inv.getArgument(8)).onSkipped(busy);
            return null;
        }).when(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 1);

        assertEquals(FireStatus.SKIPPED.name(), result.status(), "a dropped turn is neither a success nor a failure");
        assertNotEquals(FireStatus.COMPLETED.name(), result.status(), "a dropped turn must not re-arm the schedule as a success");
        assertNotEquals(FireStatus.FAILED.name(), result.status(), "a dropped turn must not enter the retry/dead-letter machine");
        assertNotNull(result.errorMessage(), "a skipped fire must say why, or nothing distinguishes it from a green one");
        assertTrue(result.errorMessage().contains("skipped"), "the reason must name the skip: " + result.errorMessage());
    }

    /**
     * A refusal because the tool-ceiling refresh failed ran nothing and consumed
     * nothing, and is safe to retry: FAILED retries the occurrence, SKIPPED would
     * move a persistent schedule on and lose it.
     */
    @Test
    void fire_turnRefusedBecauseTheCeilingRefreshFailed_isFailedAndRetried() throws Exception {
        var schedule = makeCronSchedule("sched-ceiling", "persistent");
        when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-ceiling", null));

        var refused = new SimpleConversationMemorySnapshot();
        refused.setConversationState(ConversationState.READY);
        refused.setError(new TurnError(TurnError.CEILING_REFRESH_FAILED, true, null, "not run"));
        doAnswer(inv -> {
            ((IConversationService.ConversationResponseHandler) inv.getArgument(8)).onSkipped(refused);
            return null;
        }).when(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 1);

        assertEquals(FireStatus.FAILED.name(), result.status(), "the unconsumed input must be retried, not dropped");
    }

    /** The same, for a conversation already paused on a human approval. */
    @Test
    void fire_turnSkippedBecauseTheConversationAwaitsAHuman_isRecordedSkipped() throws Exception {
        var schedule = makeCronSchedule("sched-paused", "new");
        when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-paused", null));

        var paused = new SimpleConversationMemorySnapshot();
        paused.setConversationState(ConversationState.AWAITING_HUMAN);
        doAnswer(inv -> {
            ((IConversationService.ConversationResponseHandler) inv.getArgument(8)).onSkipped(paused);
            return null;
        }).when(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        assertEquals(FireStatus.SKIPPED.name(), executor.fire(schedule, "instance-1", 1).status());
    }

    /**
     * The case the handler-based skip detection above cannot see.
     * <p>
     * {@code ConversationService.say} fast-fails a conversation that is ALREADY
     * persisted {@code AWAITING_HUMAN} by throwing
     * {@code ConversationAwaitingApprovalException} BEFORE the response handler is
     * wired, so {@code onSkipped} is never called on this road. The handler branch
     * only covers the race where the pause commits after this say loaded the
     * memory; for a {@code conversationStrategy=persistent} heartbeat sitting on an
     * open approval, the throw is the STEADY state and every single fire takes it.
     * <p>
     * Caught by the broad {@code catch (Exception e)} it was recorded FAILED, which
     * incremented failCount, applied backoff and dead-lettered the schedule — the
     * exact regression SKIPPED exists to prevent, and the opposite of what
     * {@code docs/scheduling.md} promises operators.
     */
    /**
     * The reuse path returns the stored conversation without starting one, so it
     * never reached the guard in scheduleUserId: a legacy row with a reserved id
     * would have fired into a test conversation and joined its mock session.
     */
    @Test
    void fire_persistentReuseWithAReservedAgentTestUserId_isRefusedAndSaysNothing() throws Exception {
        var schedule = makeCronSchedule("sched-reserved-reuse", "persistent");
        schedule.setUserId("agent-test:0123456789abcdef01234567:0:1");
        schedule.setPersistentConversationId("conv-test");
        storedConversation("conv-test", ConversationState.READY, 1);

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 1);

        assertEquals(FireStatus.FAILED.name(), result.status());
        assertTrue(result.errorMessage().contains("reserved"), result.errorMessage());
        verify(conversationService, never()).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
        verify(conversationService, never()).startConversation(any(), any(), any(), any());
    }

    @Test
    void fire_dreamWithAReservedAgentTestUserId_isRefusedBeforeDreamRuns() throws Exception {
        var schedule = makeCronSchedule("sched-reserved-dream", "new");
        schedule.setUserId("agent-test:0123456789abcdef01234567:0:1");
        schedule.setMetadata(Map.of(DreamService.METADATA_TYPE_KEY, DreamService.METADATA_TYPE_CONSOLIDATION));
        assertTrue(DreamService.isDreamSchedule(schedule.getMetadata()), "fixture must take the Dream path");

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 1);

        assertEquals(FireStatus.FAILED.name(), result.status());
        assertTrue(result.errorMessage().contains("reserved"), result.errorMessage());
        verifyNoInteractions(dreamService);
    }

    @Test
    void fire_sayRejectsThePausedConversation_isRecordedSkippedNotFailed() throws Exception {
        var schedule = makeCronSchedule("sched-paused-throw", "persistent");
        schedule.setPersistentConversationId("conv-paused");
        storedConversation("conv-paused", ConversationState.AWAITING_HUMAN, 1);

        doThrow(new IConversationService.ConversationAwaitingApprovalException(
                "Conversation is awaiting human approval")).when(conversationService)
                .say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 1);

        assertEquals(FireStatus.SKIPPED.name(), result.status(),
                "a conversation paused on an approval rejected the input — nothing ran, but nothing broke");
        assertNotEquals(FireStatus.FAILED.name(), result.status(),
                "recorded FAILED it enters the retry/backoff machine and dead-letters the heartbeat");
        assertNotNull(result.errorMessage(), "a skipped fire must say why");
        assertTrue(result.errorMessage().contains("skipped"), "the reason must name the skip: " + result.errorMessage());

        ArgumentCaptor<ScheduleFireLog> logged = ArgumentCaptor.forClass(ScheduleFireLog.class);
        verify(scheduleStore).logFire(logged.capture());
        assertEquals(FireStatus.SKIPPED.name(), logged.getValue().status());
    }

    /**
     * A turn cut short mid-pipeline did not do the schedule's work either, so it
     * belongs with ERROR rather than with success. Only ERROR used to be rejected.
     */
    @Test
    void fire_conversationExecutionInterrupted_isRecordedFailed() throws Exception {
        var schedule = makeCronSchedule("sched-interrupted", "new");
        when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-interrupted", null));

        var interrupted = new SimpleConversationMemorySnapshot();
        interrupted.setConversationState(ConversationState.EXECUTION_INTERRUPTED);
        doAnswer(inv -> {
            ((IConversationService.ConversationResponseHandler) inv.getArgument(8)).onComplete(interrupted);
            return null;
        }).when(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        assertEquals(FireStatus.FAILED.name(), executor.fire(schedule, "instance-1", 1).status());
    }

    /**
     * A turn that paused for a human approval of its OWN accord still ran: the
     * input was consumed and the pipeline executed, so it stays COMPLETED. That
     * distinction is exactly what {@code onSkipped} carries, and it is why the
     * handler has to implement both methods rather than inspect the state alone.
     */
    @Test
    void fire_turnThatPausedItselfForApproval_isStillCompleted() throws Exception {
        var schedule = makeCronSchedule("sched-hitl", "new");
        when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-hitl", null));

        var awaiting = new SimpleConversationMemorySnapshot();
        awaiting.setConversationState(ConversationState.AWAITING_HUMAN);
        doAnswer(inv -> {
            ((IConversationService.ConversationResponseHandler) inv.getArgument(8)).onComplete(awaiting);
            return null;
        }).when(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        assertEquals(FireStatus.COMPLETED.name(), executor.fire(schedule, "instance-1", 1).status());
    }

    @Test
    void fire_conversationEndedReady_isStillCompleted() throws Exception {
        var schedule = makeCronSchedule("sched-ok", "new");
        when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-ok", null));

        var ready = new SimpleConversationMemorySnapshot();
        ready.setConversationState(ConversationState.READY);
        doAnswer(inv -> {
            ((IConversationService.ConversationResponseHandler) inv.getArgument(8)).onComplete(ready);
            return null;
        }).when(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        assertEquals(FireStatus.COMPLETED.name(), executor.fire(schedule, "instance-1", 1).status());
    }

    /**
     * The persistent strategy must record its conversation with a single-field
     * write. Calling {@code updateSchedule} here persisted the PRE-claim copy of
     * the schedule — fireStatus still PENDING, claim columns empty, nextFire still
     * the past due time — which un-claimed the row in the middle of its own fire.
     * The next poll then claimed it again and pushed a second concurrent turn into
     * this very same persistent conversation.
     */
    /**
     * A new persistent conversation the row does not name could not be found by a
     * retry, which would start yet another one and run the message again there: a
     * failed write fails the attempt before its turn is sent.
     */
    @Test
    void fire_persistentStrategy_aConversationIdThatCannotBeRecorded_sendsNothing() throws Exception {
        var schedule = makeCronSchedule("sched-persist-fail", "persistent");
        schedule.setPersistentConversationId(null);
        when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-unrecorded", null));
        when(scheduleStore.recordPersistentConversation(any(), any(), any())).thenThrow(new IResourceStore.ResourceStoreException("store down"));
        sayCompletes("conv-unrecorded");

        assertEquals(FireStatus.FAILED.name(), executor.fire(schedule, "instance-1", 1).status());

        verify(conversationService, never()).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
    }

    @Test
    void fire_persistentStrategy_recordsConversationWithoutRewritingTheWholeSchedule() throws Exception {
        var schedule = makeCronSchedule("sched-persist", "persistent");
        schedule.setPersistentConversationId(null);
        when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-new", null));
        doAnswer(inv -> {
            ((IConversationService.ConversationResponseHandler) inv.getArgument(8)).onComplete(null);
            return null;
        }).when(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        executor.fire(schedule, "instance-1", 1);

        verify(scheduleStore).recordPersistentConversation(eq("sched-persist"), eq("conv-new"), any());
        verify(scheduleStore, never()).updateSchedule(anyString(), any());
    }

    /**
     * The fire log's cost was hard-wired to 0.0 on the conversation path, so the
     * number shown to operators (and read by Dream) meant nothing. It is a DELTA: a
     * persistent schedule reuses one conversation across every fire, so the running
     * total would otherwise attribute the whole history to a single fire.
     */
    @Test
    void fire_recordsTheCostThisFireAdded_notTheConversationTotal() throws Exception {
        var schedule = makeCronSchedule("sched-cost", "new");
        when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-cost", null));

        var before = new ToolCostTracker.ConversationCostMetrics("conv-cost");
        before.addToolCost("websearch", 2.0);
        var after = new ToolCostTracker.ConversationCostMetrics("conv-cost");
        after.addToolCost("websearch", 2.0);
        after.addToolCost("websearch", 0.5);
        when(toolCostTracker.getConversationCosts("conv-cost")).thenReturn(before, after);

        doAnswer(inv -> {
            ((IConversationService.ConversationResponseHandler) inv.getArgument(8)).onComplete(null);
            return null;
        }).when(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        assertEquals(0.5, executor.fire(schedule, "instance-1", 1).cost(), 1e-9);
    }

    /**
     * The wait was a hard-coded five minutes while {@code lease-timeout} — the
     * window after which another instance may reclaim the schedule — was already
     * configurable, so a deployment that raised the lease still had its fires
     * abandoned at five minutes with no way to change it. The bound now comes from
     * {@code eddi.schedule.fire-timeout}.
     * <p>
     * The {@code @Timeout} is load-bearing: against the hard-coded constant this
     * test does not fail with a wrong value, it blocks for five minutes.
     */
    @Test
    @Timeout(30)
    void fire_waitIsBoundedByTheConfiguredFireTimeout_notAHardCodedFiveMinutes() throws Exception {
        var schedule = makeCronSchedule("sched-timeout", "new");
        setField(executor, "fireTimeout", Duration.ofMillis(50));
        when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-timeout", null));
        // The response handler is never invoked: the turn is still running when the
        // configured bound elapses.
        doNothing().when(conversationService)
                .say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 1);

        assertEquals(FireStatus.FAILED.name(), result.status());
        assertNotNull(result.errorMessage());
        assertTrue(result.errorMessage().contains("PT0.05S"),
                "the configured bound must be the one enforced, and the message must name it: " + result.errorMessage());
    }

    /**
     * A turn that outlives the fire timeout is recorded FAILED and retried after 15
     * s while it still runs. The fire now cancels it through the conversation
     * layer, and every turn of one due fire carries the same Idempotency-Key, so a
     * retry queued behind a first turn that committed anyway is not run again.
     */
    @Test
    @Timeout(30)
    void fire_timeout_cancelsTheRunningTurn_andRetriesCarryTheSameIdempotencyKey() throws Exception {
        var schedule = makeCronSchedule("sched-slow", "new");
        setField(executor, "fireTimeout", Duration.ofMillis(50));
        when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-slow", null));
        var keys = new ArrayList<String>();
        doAnswer(inv -> {
            keys.add(((InputData) inv.getArgument(6)).getIdempotencyKey());
            return null; // the handler is never called: the turn outlives the timeout
        }).when(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        assertEquals(FireStatus.FAILED.name(), executor.fire(schedule, "instance-1", 1).status());
        assertEquals(FireStatus.FAILED.name(), executor.fire(schedule, "instance-1", 2).status());

        // Only this fire's turn is signalled, on the new strategy too: a
        // conversation-wide
        // cancel could turn a pause that committed just before the timeout into
        // EXECUTION_INTERRUPTED.
        verify(conversationService, times(2)).cancelInFlightTurn(eq("conv-slow"), eq(ScheduleConfiguration.CONTEXT_FIRE_ID), anyString());
        verify(conversationService, never()).cancelConversation(any(), any(), any());
        assertEquals(2, keys.size());
        assertNotNull(keys.get(0));
        assertTrue(keys.get(0).startsWith("schedule:sched-slow@"), keys.get(0));
        assertEquals(keys.get(0), keys.get(1), "the retries of one due fire must share one key");
    }

    /**
     * A persistent conversation is shared with humans, other channels and
     * continuations: the cancel names only the turn carrying this fire's run id,
     * and never runs the conversation-wide cancel (AWAITING_HUMAN CAS, continuation
     * disarm, approval audit).
     */
    @Test
    @Timeout(30)
    void fire_timeout_persistent_signalsOnlyThisFiresTurn_neverTheConversationWideCancel() throws Exception {
        var schedule = makeCronSchedule("sched-p", "persistent");
        setField(executor, "fireTimeout", Duration.ofMillis(50));
        when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-p", null));
        var sent = new ArrayList<InputData>();
        doAnswer(inv -> {
            sent.add(inv.getArgument(6));
            return null;
        }).when(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        long before = System.currentTimeMillis();
        assertEquals(FireStatus.FAILED.name(), executor.fire(schedule, "instance-1", 1).status());

        String runId = ScheduleFireExecutor.runIdOf(schedule);
        verify(conversationService).cancelInFlightTurn("conv-p", ScheduleConfiguration.CONTEXT_FIRE_ID, runId);
        verify(conversationService, never()).cancelConversation(any(), any(), any());
        verify(conversationService, never()).cancelPausedConversation(any(), any());
        // the turn is stamped with the run id the cancel looks for, and, if it is still
        // queued behind another turn, with a give-up time that drops it
        assertEquals(runId, sent.get(0).getContext().get(ScheduleConfiguration.CONTEXT_FIRE_ID).getValue());
        assertNotNull(sent.get(0).getCallerGivesUpAtEpochMs());
        assertTrue(sent.get(0).getCallerGivesUpAtEpochMs() >= before, "a queued fire turn must be droppable once the fire gave up");
    }

    /**
     * The poller's watchdog interrupt is a give-up too; a shutdown drain is not.
     */
    @Test
    @Timeout(30)
    void fire_interruptedAfterDispatch_cancelsItsTurn_butNotDuringShutdownDrain() throws Exception {
        for (boolean draining : new boolean[]{false, true}) {
            reset(conversationService);
            var schedule = makeCronSchedule("sched-i" + draining, "persistent");
            when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any()))
                    .thenReturn(new IConversationService.ConversationResult("conv-i", null));
            var dispatched = new CountDownLatch(1);
            doAnswer(_ -> {
                dispatched.countDown();
                return null;
            }).when(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
            if (draining) {
                executor.beginShutdown();
            }
            var result = new AtomicReference<ScheduleFireLog>();
            var thread = new Thread(() -> result.set(executor.fire(schedule, "instance-1", 1)));
            thread.start();
            assertTrue(dispatched.await(10, TimeUnit.SECONDS));
            thread.interrupt();
            thread.join(10_000);

            assertEquals(FireStatus.FAILED.name(), result.get().status());
            verify(conversationService, draining ? never() : times(1)).cancelInFlightTurn(eq("conv-i"), any(), any());
        }
    }

    /**
     * An occurrence whose first attempt timed out but committed late: the retry is
     * answered "skipped" by the idempotency check, and that finishes the
     * occurrence. The next regular occurrence has a different key and runs.
     */
    @Test
    @Timeout(30)
    void fire_skippedBecauseTheTurnAlreadyCommitted_completesTheOccurrence_andTheNextOneRuns() throws Exception {
        var idempotency = mock(TurnIdempotencyService.class);
        setField(executor, "turnIdempotency", idempotency);
        var schedule = makeCronSchedule("sched-late", "persistent");
        schedule.setPersistentConversationId("conv-late");
        storedConversation("conv-late", ConversationState.READY, 3);
        // nothing stored when the retry resolves its conversation; the first attempt's
        // turn commits while the retry is queued, and the skip then finds it
        when(idempotency.isRecordedAtAnyTime(any(), anyString())).thenReturn(false, true);
        var keys = new ArrayList<String>();
        doAnswer(inv -> {
            keys.add(((InputData) inv.getArgument(6)).getIdempotencyKey());
            var snapshot = new SimpleConversationMemorySnapshot();
            snapshot.setConversationState(ConversationState.READY);
            ((IConversationService.ConversationResponseHandler) inv.getArgument(8)).onSkipped(snapshot);
            return null;
        }).when(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        assertEquals(FireStatus.COMPLETED.name(), executor.fire(schedule, "instance-1", 2).status(),
                "the message was delivered by the first attempt: the retry's skip completes the occurrence");

        // the poller advanced nextFire (markCompleted): the next regular fire is a new
        // occurrence
        schedule.setNextFire(schedule.getNextFire().plusSeconds(86_400));
        when(idempotency.isRecordedAtAnyTime(any(), anyString())).thenReturn(false);
        assertEquals(FireStatus.SKIPPED.name(), executor.fire(schedule, "instance-1", 1).status(),
                "a genuine skip (busy conversation) stays SKIPPED");
        assertEquals(2, keys.size());
        assertNotEquals(keys.get(0), keys.get(1), "two consecutive occurrences must not share a key");
    }

    @Test
    void runId_isStableAcrossRetriesOfOneOccurrence_differsPerOccurrence_andPerManualFire() {
        var s = makeCronSchedule("sched-r", "new");
        s.setNextFire(Instant.ofEpochMilli(5_000));
        s.setFireId("sched-r_1");
        String firstAttempt = ScheduleFireExecutor.runIdOf(s);
        s.setFireId("sched-r_2"); // a retry claims again, nextFire unchanged
        assertEquals(firstAttempt, ScheduleFireExecutor.runIdOf(s));
        s.setNextFire(Instant.ofEpochMilli(9_000)); // completed or skipped: re-armed
        assertNotEquals(firstAttempt, ScheduleFireExecutor.runIdOf(s));

        s.setManualFire(true);
        s.setFireId("sched-r_10");
        String click1 = ScheduleFireExecutor.runIdOf(s);
        s.setFireId("sched-r_11");
        assertNotEquals(click1, ScheduleFireExecutor.runIdOf(s));
    }

    /**
     * A polled retry of a failed manual fire is that click's run: it keeps the run
     * id the manual attempt recorded, so it finds that attempt's key. A takeover of
     * the manual fire's expired claim does too. A fresh occurrence does not, even
     * at the same due time, and neither does a record of another due time.
     */
    @Test
    void runId_ofAPolledRetryOfAManualFire_isTheManualRun() {
        var s = makeCronSchedule("sched-m", "persistent");
        s.setNextFire(Instant.ofEpochMilli(5_000));
        s.setManualFire(true);
        s.setFireId("sched-m_manual");
        String manualRun = ScheduleFireExecutor.runIdOf(s);
        String ordinary = "sched-m@5000";
        assertNotEquals(ordinary, manualRun);

        // the row as the poller reads it for the retry: FAILED, with the manual record
        var retry = makeCronSchedule("sched-m", "persistent");
        retry.setNextFire(Instant.ofEpochMilli(5_000));
        retry.setFireId("sched-m_retry");
        retry.setOccurrenceRunId(manualRun);
        retry.setFireStatus(FireStatus.FAILED);
        assertEquals(manualRun, ScheduleFireExecutor.runIdOf(retry));
        retry.setFireStatus(FireStatus.CLAIMED); // its expired claim taken over
        assertEquals(manualRun, ScheduleFireExecutor.runIdOf(retry));

        retry.setFireStatus(FireStatus.PENDING); // a new occurrence at the same due time
        assertEquals(ordinary, ScheduleFireExecutor.runIdOf(retry));
        retry.setFireStatus(FireStatus.FAILED);
        retry.setNextFire(Instant.ofEpochMilli(9_000)); // another occurrence
        assertEquals("sched-m@9000", ScheduleFireExecutor.runIdOf(retry));
        retry.setNextFire(Instant.ofEpochMilli(5_000));
        retry.setOccurrenceRunId(ordinary); // an ordinary retry stays ordinary
        assertEquals(ordinary, ScheduleFireExecutor.runIdOf(retry));
    }

    /**
     * A manual fire records its run on the row, fenced to its claim, before its
     * turn is sent — also on a persistent conversation, which has no occurrence
     * record of its own. A record that cannot be written sends nothing.
     */
    @Test
    void fire_manualFire_recordsItsRunBeforeSendingTheTurn() throws Exception {
        var schedule = makeCronSchedule("sched-mrec", "persistent");
        schedule.setPersistentConversationId("conv-m");
        storedConversation("conv-m", ConversationState.READY, 1);
        schedule.setManualFire(true);
        schedule.setFireId("sched-mrec_click");
        String runId = ScheduleFireExecutor.runIdOf(schedule);
        sayCompletes("conv-m");

        assertEquals(FireStatus.COMPLETED.name(), executor.fire(schedule, "instance-1", 1).status());
        var order = inOrder(scheduleStore, conversationService);
        order.verify(scheduleStore).recordOccurrenceConversation("sched-mrec", runId, "conv-m", null, "sched-mrec_click");
        order.verify(conversationService).say(any(), any(), eq("conv-m"), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        reset(conversationService);
        when(scheduleStore.recordOccurrenceConversation(any(), any(), any(), any(), any())).thenReturn(false);
        when(scheduleStore.readSchedule("sched-mrec")).thenReturn(makeCronSchedule("sched-mrec", "persistent"));
        assertEquals(FireStatus.FAILED.name(), executor.fire(schedule, "instance-1", 1).status());
        verify(conversationService, never()).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
    }

    /**
     * The occurrence's key expires from admission after
     * eddi.turns.idempotency.ttl-seconds, and a retry can come later than that. A
     * turn of the occurrence that is stored in its conversation still completes the
     * retry, without sending the input again.
     */
    @Test
    void fire_retryAfterTheIdempotencyTtl_doesNotRunAStoredTurnAgain() throws Exception {
        setField(executor, "turnIdempotency", new TurnIdempotencyService(600, 60, null));
        var schedule = makeCronSchedule("sched-ttl", "persistent");
        schedule.setPersistentConversationId("conv-ttl");
        String key = ScheduleFireExecutor.idempotencyKeyOf(ScheduleFireExecutor.runIdOf(schedule));
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setConversationId("conv-ttl");
        snapshot.setAgentId("agent-1");
        snapshot.setConversationState(ConversationState.READY);
        var step = new ConversationMemorySnapshot.ConversationStepSnapshot();
        var workflow = new ConversationMemorySnapshot.WorkflowRunSnapshot();
        // committed an hour ago: long past the 600 s TTL
        workflow.getLifecycleTasks().add(new ConversationMemorySnapshot.ResultSnapshot(TurnIdempotencyService.STEP_KEY, key, null,
                new Date(System.currentTimeMillis() - 3_600_000L), null, false));
        step.getWorkflows().add(workflow);
        snapshot.getConversationSteps().add(step);
        when(conversationMemoryStore.loadConversationMemorySnapshot("conv-ttl")).thenReturn(snapshot);
        sayCompletes("conv-ttl");

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 2);

        assertEquals(FireStatus.COMPLETED.name(), result.status());
        assertEquals("conv-ttl", result.conversationId());
        verify(conversationService, never()).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
    }

    /**
     * A stored turn that paused on an approval: the retry sends nothing and, as for
     * the paused turn itself, announces no completed run.
     */
    @Test
    void fire_retryWhoseStoredTurnIsAwaitingApproval_announcesNothing() throws Exception {
        var idempotency = mock(TurnIdempotencyService.class);
        setField(executor, "turnIdempotency", idempotency);
        var publisher = mock(UserEventPublisher.class);
        setField(executor, "userEventPublisher", publisher);
        when(publisher.conversationOwner(any())).thenReturn(new UserEventPublisher.ConversationOwner("owner-1", "agent-1"));
        var schedule = makeCronSchedule("sched-paused-ran", "persistent");
        schedule.setPersistentConversationId("conv-paused-ran");
        storedConversation("conv-paused-ran", ConversationState.AWAITING_HUMAN, 2);
        when(idempotency.isRecordedAtAnyTime(any(), anyString())).thenReturn(true);

        assertEquals(FireStatus.COMPLETED.name(), executor.fire(schedule, "instance-1", 2).status());

        verify(conversationService, never()).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
        verify(publisher, never()).publish(any(), any());
    }

    /**
     * A retry continues the conversation an earlier attempt recorded without ever
     * starting one, so the reserved-user check that guards a new conversation is
     * not on its path: it is refused before the record is even looked at.
     */
    @Test
    void fire_newStrategy_aReservedUserIdIsRefusedBeforeTheRecordedConversationIsReused() throws Exception {
        var schedule = makeCronSchedule("sched-reserved", "new");
        schedule.setUserId(AgentTestConversations.USER_ID_PREFIX + "run-1");
        String runId = ScheduleFireExecutor.runIdOf(schedule);
        schedule.setOccurrenceRunId(runId);
        schedule.setOccurrenceConversationId("conv-recorded");
        storedConversation("conv-recorded", ConversationState.READY, 1);
        sayCompletes("conv-recorded");

        assertEquals(FireStatus.FAILED.name(), executor.fire(schedule, "instance-1", 2).status());

        verify(conversationService, never()).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
        verify(conversationService, never()).startConversation(any(), any(), any(), any());
        verify(conversationMemoryStore, never()).loadConversationMemorySnapshot("conv-recorded");
    }

    // ---- conversationStrategy=new: one conversation per occurrence, across
    // retries ----

    /**
     * Each retry used to start ANOTHER conversation, and the occurrence's
     * idempotency key is scoped to one conversation — so a first turn that
     * committed late (its cancel came too late) could not be found and the message
     * ran twice. The first attempt now records its conversation before sending the
     * turn, and the retry of the same occurrence continues it, with the same key,
     * even though a new start would have returned a different conversation.
     */
    @Test
    @Timeout(30)
    void fire_newStrategy_retryContinuesTheConversationTheFirstAttemptRecorded() throws Exception {
        var schedule = makeCronSchedule("sched-occ", "new");
        setField(executor, "fireTimeout", Duration.ofMillis(50));
        when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-first", null),
                        new IConversationService.ConversationResult("conv-second", null));
        var sentTo = new ArrayList<String>();
        var keys = new ArrayList<String>();
        doAnswer(inv -> {
            sentTo.add(inv.getArgument(2));
            keys.add(((InputData) inv.getArgument(6)).getIdempotencyKey());
            return null; // attempt 1: the turn outlives the fire
        }).doAnswer(inv -> {
            sentTo.add(inv.getArgument(2));
            keys.add(((InputData) inv.getArgument(6)).getIdempotencyKey());
            var done = new SimpleConversationMemorySnapshot();
            done.setConversationState(ConversationState.READY);
            ((IConversationService.ConversationResponseHandler) inv.getArgument(8)).onComplete(done);
            return null;
        }).when(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        assertEquals(FireStatus.FAILED.name(), executor.fire(schedule, "instance-1", 1).status());
        String runId = ScheduleFireExecutor.runIdOf(schedule);
        verify(scheduleStore).recordOccurrenceConversation("sched-occ", runId, "conv-first", null, null);

        // The retry reads the row again: it carries the record of attempt 1.
        schedule.setOccurrenceRunId(runId);
        schedule.setOccurrenceConversationId("conv-first");
        storedConversation("conv-first", ConversationState.EXECUTION_INTERRUPTED, 1);
        setField(executor, "fireTimeout", Duration.ofSeconds(5));
        assertEquals(FireStatus.COMPLETED.name(), executor.fire(schedule, "instance-1", 2).status());

        verify(conversationService, times(1)).startConversation(any(), any(), any(), any());
        assertEquals(List.of("conv-first", "conv-first"), sentTo, "both attempts of one occurrence go to one conversation");
        assertEquals(keys.get(0), keys.get(1));
    }

    /** A record of an EARLIER occurrence is not this one's: a new conversation. */
    @Test
    void fire_newStrategy_aRecordOfAnotherOccurrenceIsNotContinued() throws Exception {
        var schedule = makeCronSchedule("sched-next", "new");
        schedule.setOccurrenceRunId("sched-next@1000");
        schedule.setOccurrenceConversationId("conv-yesterday");
        when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-today", null));
        sayCompletes("conv-today");

        assertEquals(FireStatus.COMPLETED.name(), executor.fire(schedule, "instance-1", 1).status());

        verify(scheduleStore).recordOccurrenceConversation("sched-next", ScheduleFireExecutor.runIdOf(schedule), "conv-today", null, null);
        verify(conversationMemoryStore, never()).loadConversationMemorySnapshot("conv-yesterday");
    }

    /**
     * The recorded conversation ended without storing this occurrence's turn (or is
     * gone): it cannot take the turn, so a new one replaces it in the record.
     */
    @Test
    void fire_newStrategy_aRecordedConversationThatEndedWithoutTheTurn_isReplaced() throws Exception {
        var idempotency = mock(TurnIdempotencyService.class);
        setField(executor, "turnIdempotency", idempotency);
        var schedule = makeCronSchedule("sched-ended", "new");
        String runId = ScheduleFireExecutor.runIdOf(schedule);
        schedule.setOccurrenceRunId(runId);
        schedule.setOccurrenceConversationId("conv-ended");
        storedConversation("conv-ended", ConversationState.ENDED, 1);
        when(idempotency.isRecordedAtAnyTime(any(), anyString())).thenReturn(false);
        when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-fresh", null));
        sayCompletes("conv-fresh");

        assertEquals(FireStatus.COMPLETED.name(), executor.fire(schedule, "instance-1", 2).status());

        verify(scheduleStore).recordOccurrenceConversation("sched-ended", runId, "conv-fresh", "conv-ended", null);
    }

    /**
     * Ended AFTER storing the turn (the agent ended the conversation in that very
     * turn): the occurrence ran, so the retry completes it without sending the turn
     * again.
     */
    @Test
    void fire_newStrategy_aRecordedConversationThatEndedAfterStoringTheTurn_isContinued() throws Exception {
        var idempotency = mock(TurnIdempotencyService.class);
        setField(executor, "turnIdempotency", idempotency);
        var schedule = makeCronSchedule("sched-ended2", "new");
        String runId = ScheduleFireExecutor.runIdOf(schedule);
        schedule.setOccurrenceRunId(runId);
        schedule.setOccurrenceConversationId("conv-done");
        storedConversation("conv-done", ConversationState.ENDED, 2);
        when(idempotency.isRecordedAtAnyTime(any(), eq(ScheduleFireExecutor.idempotencyKeyOf(runId)))).thenReturn(true);
        sayCompletes("conv-done");

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 2);

        assertEquals(FireStatus.COMPLETED.name(), result.status());
        assertEquals("conv-done", result.conversationId());
        verify(conversationService, never()).startConversation(any(), any(), any(), any());
        verify(scheduleStore, never()).recordOccurrenceConversation(any(), any(), any(), any(), any());
        verify(conversationService, never()).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
    }

    /**
     * Two attempts of one occurrence racing (a stolen lease): the one whose record
     * lost adopts the winner's conversation instead of running the turn in its own.
     */
    @Test
    void fire_newStrategy_losingTheRecordRace_adoptsTheWinnersConversation() throws Exception {
        var schedule = makeCronSchedule("sched-race", "new");
        String runId = ScheduleFireExecutor.runIdOf(schedule);
        when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-loser", null));
        when(scheduleStore.recordOccurrenceConversation("sched-race", runId, "conv-loser", null, null)).thenReturn(false);
        var stored = makeCronSchedule("sched-race", "new");
        stored.setOccurrenceRunId(runId);
        stored.setOccurrenceConversationId("conv-winner");
        when(scheduleStore.readSchedule("sched-race")).thenReturn(stored);
        sayCompletes("conv-winner");

        assertEquals(FireStatus.COMPLETED.name(), executor.fire(schedule, "instance-1", 1).status());

        verify(conversationService, never()).say(any(), any(), eq("conv-loser"), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
    }

    /**
     * The record is fenced to the attempt's claim. An attempt whose claim was taken
     * over, and whose row now records another run, fails without sending its turn.
     */
    @Test
    void fire_newStrategy_aRecordRefusedBecauseTheClaimMovedOn_sendsNothing() throws Exception {
        var schedule = makeCronSchedule("sched-fenced", "new");
        schedule.setFireId("sched-fenced_stale");
        String runId = ScheduleFireExecutor.runIdOf(schedule);
        when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-stale", null));
        when(scheduleStore.recordOccurrenceConversation("sched-fenced", runId, "conv-stale", null, "sched-fenced_stale")).thenReturn(false);
        var stored = makeCronSchedule("sched-fenced", "new");
        stored.setOccurrenceRunId("sched-fenced@999999");
        stored.setOccurrenceConversationId("conv-later");
        when(scheduleStore.readSchedule("sched-fenced")).thenReturn(stored);

        assertEquals(FireStatus.FAILED.name(), executor.fire(schedule, "instance-1", 1).status());

        verify(scheduleStore).recordOccurrenceConversation("sched-fenced", runId, "conv-stale", null, "sched-fenced_stale");
        verify(conversationService, never()).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
    }

    /**
     * A conversation a retry could not find again must not receive the turn: when
     * the record cannot be written, the attempt fails before sending anything.
     */
    @Test
    void fire_newStrategy_aRecordThatCannotBeWritten_sendsNothing() throws Exception {
        var schedule = makeCronSchedule("sched-norecord", "new");
        when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-x", null));
        when(scheduleStore.recordOccurrenceConversation(any(), any(), any(), any(), any()))
                .thenThrow(new IResourceStore.ResourceStoreException("store down"));

        assertEquals(FireStatus.FAILED.name(), executor.fire(schedule, "instance-1", 1).status());

        verify(conversationService, never()).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
    }

    /**
     * Busy in a conversation of its own occurrence means an earlier attempt's turn
     * is still running there. SKIPPED would re-arm the next cadence and lose this
     * occurrence if that turn then failed; it is FAILED, so it is retried.
     */
    @Test
    void fire_newStrategy_busyWithAnEarlierAttempt_isFailedAndRetried() throws Exception {
        var schedule = makeCronSchedule("sched-busy-own", "new");
        when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-own", null));
        sayIsSkipped("conv-own", ConversationState.IN_PROGRESS);

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 2);

        assertEquals(FireStatus.FAILED.name(), result.status());
        assertTrue(result.errorMessage().contains("conv-own"), result.errorMessage());
    }

    // ---- the give-up time counts from the poller's dispatch ----

    /**
     * The watchdog interrupts at dispatch + fire timeout + grace. The turn's
     * give-up time counted from a later origin (after startup) could fall after the
     * interrupt, and a turn still queued then ran after its fire had been recorded
     * FAILED. It is counted from the dispatch now.
     */
    @Test
    void fire_givesUpAtDispatchPlusFireTimeout_notAtStartupPlusFireTimeout() throws Exception {
        var schedule = makeCronSchedule("sched-origin", "persistent");
        setField(executor, "fireTimeout", Duration.ofMinutes(5));
        Instant dispatchedAt = Instant.now().minusSeconds(120); // startup took two minutes
        schedule.setDispatchedAt(dispatchedAt);
        when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-origin", null));
        var sent = new AtomicReference<InputData>();
        doAnswer(inv -> {
            sent.set(inv.getArgument(6));
            ((IConversationService.ConversationResponseHandler) inv.getArgument(8)).onComplete(null);
            return null;
        }).when(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        executor.fire(schedule, "instance-1", 1);

        assertEquals(dispatchedAt.toEpochMilli() + Duration.ofMinutes(5).toMillis(), sent.get().getCallerGivesUpAtEpochMs());
    }

    /**
     * The fire stops waiting at that same moment: a fire whose budget the startup
     * already spent gives up at once instead of waiting a full fire timeout more.
     */
    @Test
    @Timeout(30)
    void fire_whoseBudgetStartupAlreadySpent_givesUpAtOnce() throws Exception {
        var schedule = makeCronSchedule("sched-spent", "persistent");
        setField(executor, "fireTimeout", Duration.ofMinutes(5));
        schedule.setDispatchedAt(Instant.now().minus(Duration.ofMinutes(6)));
        when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-spent", null));
        doNothing().when(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        assertEquals(FireStatus.FAILED.name(), executor.fire(schedule, "instance-1", 1).status());
        verify(conversationService).cancelInFlightTurn(eq("conv-spent"), any(), any());
    }

    @Test
    void giveUpOrigin_isTheDispatch_orTheStartWhenNoneWasStamped() {
        var schedule = makeCronSchedule("sched-o", "new");
        Instant started = Instant.parse("2026-11-18T10:00:30Z");
        assertEquals(started, ScheduleFireExecutor.giveUpOrigin(schedule, started));
        schedule.setDispatchedAt(Instant.parse("2026-11-18T10:00:00Z"));
        assertEquals(Instant.parse("2026-11-18T10:00:00Z"), ScheduleFireExecutor.giveUpOrigin(schedule, started));
    }

    @Test
    void fire_timeout_aFailingCancelDoesNotChangeTheOutcome() throws Exception {
        var schedule = makeCronSchedule("sched-slow2", "new");
        setField(executor, "fireTimeout", Duration.ofMillis(20));
        when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-slow2", null));
        when(conversationService.cancelInFlightTurn(any(), any(), any())).thenThrow(new IllegalStateException("store down"));

        assertEquals(FireStatus.FAILED.name(), executor.fire(schedule, "instance-1", 1).status());
        // The throwing cancel did run: the outcome is FAILED despite it, not because
        // the
        // cancel was never attempted.
        verify(conversationService).cancelInFlightTurn("conv-slow2", ScheduleConfiguration.CONTEXT_FIRE_ID, ScheduleFireExecutor.runIdOf(schedule));
    }

    /**
     * A shutdown drain leaves a timed-out fire's turn alone on the latch-timeout
     * path as well as on the interrupt path: which of the two timeouts comes first
     * must not decide whether the turn is cancelled.
     */
    @Test
    @Timeout(30)
    void fire_latchTimeoutDuringShutdownDrain_cancelsNothing() throws Exception {
        var schedule = makeCronSchedule("sched-drain", "new");
        setField(executor, "fireTimeout", Duration.ofMillis(20));
        when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-drain", null));
        executor.beginShutdown();

        assertEquals(FireStatus.FAILED.name(), executor.fire(schedule, "instance-1", 1).status());
        verify(conversationService).say(any(), any(), eq("conv-drain"), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
        verify(conversationService, never()).cancelInFlightTurn(any(), any(), any());
        verify(conversationService, never()).cancelConversation(any(), any(), any());
    }

    /**
     * The conversation layer refuses a scheduled turn whose occurrence key a stored
     * step already holds (checked when it builds the turn, whatever the idempotency
     * TTL): the earlier attempt's turn ran, so the occurrence is completed, not
     * failed and retried.
     */
    @Test
    void fire_aTurnRefusedAsAlreadyRecorded_completesTheOccurrence() throws Exception {
        var schedule = makeCronSchedule("sched-dup", "new");
        when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-dup", null));
        var sent = new AtomicReference<InputData>();
        doAnswer(inv -> {
            sent.set(inv.getArgument(6));
            throw new TurnIdempotencyService.TurnAlreadyRecordedException("conv-dup");
        }).when(conversationService).say(any(), any(), eq("conv-dup"), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        assertEquals(FireStatus.COMPLETED.name(), executor.fire(schedule, "instance-1", 2).status());
        assertTrue(sent.get().isIdempotencyKeyPermanent(), "the occurrence key must be checked without the admission TTL");
    }

    /**
     * The persistent pointer is written fenced to the attempt's claim; a write that
     * matches no row (the schedule was deleted while the conversation started, or
     * the lease was taken over) sends nothing.
     */
    @Test
    void fire_persistentStrategy_aPointerWriteThatMatchesNoClaim_sendsNothing() throws Exception {
        var schedule = makeCronSchedule("sched-gone", "persistent");
        schedule.setPersistentConversationId(null);
        schedule.setFireId("sched-gone_claim");
        when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-orphan", null));
        when(scheduleStore.recordPersistentConversation("sched-gone", "conv-orphan", "sched-gone_claim")).thenReturn(false);
        sayCompletes("conv-orphan");

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 1);

        assertEquals(FireStatus.FAILED.name(), result.status());
        verify(scheduleStore).recordPersistentConversation("sched-gone", "conv-orphan", "sched-gone_claim");
        verify(conversationService, never()).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
    }

    // ---- a retry keeps the startup deduction of its occurrence's conversation
    // ----

    /**
     * A first step that ran the startup of an attempt of {@code fireId} and cost
     * {@code spent}.
     */
    private static ConversationMemorySnapshot.ConversationStepSnapshot startupStep(String fireId, double spent) {
        var workflow = new ConversationMemorySnapshot.WorkflowRunSnapshot();
        workflow.getLifecycleTasks().add(new ConversationMemorySnapshot.ResultSnapshot("context:" + ScheduleConfiguration.CONTEXT_FIRE_ID,
                new Context(Context.ContextType.string, fireId), null, null, null, false));
        workflow.getLifecycleTasks().add(new ConversationMemorySnapshot.ResultSnapshot(MemoryKeys.AUDIT_COST, spent, null, null, null, false));
        var step = new ConversationMemorySnapshot.ConversationStepSnapshot();
        step.getWorkflows().add(workflow);
        return step;
    }

    private void storedConversationStartedBy(String conversationId, ConversationState state, String fireId, double spent) throws Exception {
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setConversationId(conversationId);
        snapshot.setAgentId("agent-1");
        snapshot.setConversationState(state);
        snapshot.getConversationSteps().add(startupStep(fireId, spent));
        when(conversationMemoryStore.loadConversationMemorySnapshot(conversationId)).thenReturn(snapshot);
    }

    private double allowanceSentTo(String conversationId) throws Exception {
        ArgumentCaptor<InputData> input = ArgumentCaptor.forClass(InputData.class);
        verify(conversationService).say(any(), any(), eq(conversationId), anyBoolean(), anyBoolean(), any(), input.capture(), anyBoolean(),
                any());
        return ((Number) input.getValue().getContext().get(ScheduleConfiguration.CONTEXT_MAX_COST_PER_FIRE).getValue()).doubleValue();
    }

    /**
     * The startup step as the engine stores it: a context datum and the step's cost
     * on a real memory step, converted to the stored snapshot shape.
     */
    @Test
    void occurrenceStartupSpend_readsTheStartupStepAsTheEngineStoresIt() {
        var memory = new ConversationMemory("conv-rt", "agent-1", 1, "user-1");
        memory.getCurrentStep().storeData(new Data<>("context:" + ScheduleConfiguration.CONTEXT_FIRE_ID,
                new Context(Context.ContextType.string, "sched-rt@1000")));
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.AUDIT_COST, 0.4));
        var snapshot = ConversationMemoryUtilities.convertConversationMemory(memory);

        assertEquals(0.4, ScheduleFireExecutor.occurrenceStartupSpend(snapshot, "sched-rt@1000"), 1e-9);
        assertEquals(0.0, ScheduleFireExecutor.occurrenceStartupSpend(snapshot, "sched-rt@2000"), 1e-9);
    }

    /**
     * A plain say keeps IN_PROGRESS in memory only: the stored state of a
     * conversation whose timed-out attempt is still running reads READY. The live
     * turn must still refuse the reset, and stop refusing it once it has stopped.
     */
    @Test
    void occurrenceMayStillLandIn_aLiveTurnTheStoreDoesNotShow() throws Exception {
        var idempotency = mock(TurnIdempotencyService.class);
        setField(executor, "turnIdempotency", idempotency);
        var schedule = makeCronSchedule("sched-live", "persistent");
        schedule.setFireStatus(FireStatus.FAILED);
        schedule.setPersistentConversationId("conv-live");
        storedConversation("conv-live", ConversationState.READY, 1);

        when(conversationService.mayHaveLiveTurn("conv-live")).thenReturn(true);
        assertTrue(executor.occurrenceMayStillLandIn(schedule), "a turn running on some node may still commit");

        when(conversationService.mayHaveLiveTurn("conv-live")).thenReturn(false);
        assertFalse(executor.occurrenceMayStillLandIn(schedule), "stopped, and left no record of the occurrence");
    }

    /**
     * The end is decided between the conversation's turns, not by a check here
     * followed by a CAS (which a turn admitted in between could slip past, and
     * which could only be undone at the risk of reverting an explicit end). The
     * executor hands it to the conversation layer and reports its outcome.
     */
    @Test
    void endPersistentConversation_endsInTheConversationsTurnOrder() throws Exception {
        var schedule = makeCronSchedule("sched-end", "persistent");
        schedule.setPersistentConversationId("conv-end");
        storedConversation("conv-end", ConversationState.READY, 1);

        when(conversationService.endInTurnOrder(eq("conv-end"), any())).thenReturn(CompletableFuture.completedFuture(true));
        assertTrue(executor.endPersistentConversation(schedule));
        when(conversationService.endInTurnOrder(eq("conv-end"), any())).thenReturn(CompletableFuture.completedFuture(false));
        assertFalse(executor.endPersistentConversation(schedule), "not idle when its turn came");

        verify(conversationService, times(2)).endInTurnOrder(eq("conv-end"),
                argThat(states -> states.contains(ConversationState.READY) && !states.contains(ConversationState.AWAITING_HUMAN)
                        && !states.contains(ConversationState.IN_PROGRESS)));
        verify(conversationService, never()).resetConversationState(any(), any(), any());
    }

    /**
     * A queued turn dropped because its fire had already given up (still queued at
     * the give-up time) never ran: a retryable failure like the latch timeout, not
     * a skip that moves a recurring schedule on to its next occurrence.
     */
    @Test
    void fire_turnDroppedBecauseTheFireGaveUp_isFailedAndRetried_notSkipped() throws Exception {
        setField(executor, "turnIdempotency", new TurnIdempotencyService(600, 60, null));
        var schedule = makeCronSchedule("sched-gone", "persistent");
        schedule.setPersistentConversationId("conv-gone");
        storedConversation("conv-gone", ConversationState.READY, 1);
        doAnswer(inv -> {
            var ready = new SimpleConversationMemorySnapshot();
            ready.setConversationState(ConversationState.READY);
            ((IConversationService.ConversationResponseHandler) inv.getArgument(8)).onCallerGone(ready);
            return null;
        }).when(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 1);

        assertEquals(FireStatus.FAILED.name(), result.status(), "the occurrence must be retried, not dropped");
        verify(conversationService, never()).cancelInFlightTurn(any(), any(), any());
    }

    /**
     * The same drop, when the earlier attempt's committed turn paused on an
     * approval: done for the schedule, but no completed run is announced while the
     * approval is pending.
     */
    @Test
    void fire_turnDroppedBecauseTheFireGaveUp_afterAnEarlierAttemptPaused_announcesNothing() throws Exception {
        var idempotency = mock(TurnIdempotencyService.class);
        setField(executor, "turnIdempotency", idempotency);
        var publisher = mock(UserEventPublisher.class);
        setField(executor, "userEventPublisher", publisher);
        when(publisher.conversationOwner(any())).thenReturn(new UserEventPublisher.ConversationOwner("owner-1", "agent-1"));
        var schedule = makeCronSchedule("sched-gone3", "persistent");
        schedule.setPersistentConversationId("conv-gone3");
        storedConversation("conv-gone3", ConversationState.READY, 1);
        when(conversationMemoryStore.getConversationState("conv-gone3")).thenReturn(ConversationState.AWAITING_HUMAN);
        when(idempotency.isRecordedAtAnyTime(any(), anyString())).thenReturn(false, true);
        doAnswer(inv -> {
            var ready = new SimpleConversationMemorySnapshot();
            ready.setConversationState(ConversationState.READY);
            ((IConversationService.ConversationResponseHandler) inv.getArgument(8)).onCallerGone(ready);
            return null;
        }).when(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        assertEquals(FireStatus.COMPLETED.name(), executor.fire(schedule, "instance-1", 2).status());
        verify(publisher, never()).publish(any(), any());
    }

    /**
     * The same drop, when an earlier attempt's turn of the occurrence did commit.
     */
    @Test
    void fire_turnDroppedBecauseTheFireGaveUp_afterAnEarlierAttemptCommitted_isCompleted() throws Exception {
        var idempotency = mock(TurnIdempotencyService.class);
        setField(executor, "turnIdempotency", idempotency);
        var schedule = makeCronSchedule("sched-gone2", "persistent");
        schedule.setPersistentConversationId("conv-gone2");
        storedConversation("conv-gone2", ConversationState.READY, 1);
        // Not there when the attempt starts; there once its own turn was dropped.
        when(idempotency.isRecordedAtAnyTime(any(), anyString())).thenReturn(false, true);
        doAnswer(inv -> {
            var ready = new SimpleConversationMemorySnapshot();
            ready.setConversationState(ConversationState.READY);
            ((IConversationService.ConversationResponseHandler) inv.getArgument(8)).onCallerGone(ready);
            return null;
        }).when(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        assertEquals(FireStatus.COMPLETED.name(), executor.fire(schedule, "instance-1", 2).status());
        verify(conversationService).say(any(), any(), eq("conv-gone2"), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
    }

    @Test
    void occurrenceMayStillLandIn_aBusyConversationOrOneHoldingTheTurn() throws Exception {
        var idempotency = mock(TurnIdempotencyService.class);
        setField(executor, "turnIdempotency", idempotency);
        var schedule = makeCronSchedule("sched-land", "persistent");
        schedule.setFireStatus(FireStatus.FAILED);
        schedule.setPersistentConversationId("conv-land");

        storedConversation("conv-land", ConversationState.IN_PROGRESS, 1);
        assertTrue(executor.occurrenceMayStillLandIn(schedule), "a running turn may still commit");

        storedConversation("conv-land", ConversationState.READY, 1);
        when(idempotency.isRecordedAtAnyTime(any(), eq(ScheduleFireExecutor.idempotencyKeyOf(ScheduleFireExecutor.runIdOf(schedule)))))
                .thenReturn(true);
        assertTrue(executor.occurrenceMayStillLandIn(schedule), "the run's turn is stored there");

        when(idempotency.isRecordedAtAnyTime(any(), anyString())).thenReturn(false);
        assertFalse(executor.occurrenceMayStillLandIn(schedule), "an idle conversation without the run's turn");

        when(conversationMemoryStore.loadConversationMemorySnapshot("conv-land")).thenThrow(new IResourceStore.ResourceStoreException("down"));
        assertTrue(executor.occurrenceMayStillLandIn(schedule), "unreadable: refuse the reset rather than risk the retry");
    }

    /**
     * A dead-lettered row whose last attempt was a manual fire: that attempt
     * recorded its own run id ({@code <run>#<fireId>}) on the row and committed its
     * turn under that key after it timed out. The reset must find it there: runIdOf
     * reads the record only for FAILED and CLAIMED rows (the fire path never sees a
     * DEAD_LETTERED one), so a lookup under the plain key let the reset detach the
     * check-back and a requeue run the input again in a new conversation.
     */
    @Test
    void occurrenceMayStillLandIn_aDeadLetteredRowWhoseManualTurnCommitted() throws Exception {
        var idempotency = mock(TurnIdempotencyService.class);
        setField(executor, "turnIdempotency", idempotency);
        var schedule = makeCronSchedule("sched-dlm", "persistent");
        schedule.setNextFire(Instant.ofEpochMilli(5_000));
        schedule.setPersistentConversationId("conv-dlm");
        schedule.setFireStatus(FireStatus.DEAD_LETTERED);
        schedule.setOccurrenceRunId("sched-dlm@5000#sched-dlm_manual");
        storedConversation("conv-dlm", ConversationState.READY, 1);
        when(conversationService.mayHaveLiveTurn("conv-dlm")).thenReturn(false);

        when(idempotency.isRecordedAtAnyTime(any(), anyString())).thenReturn(false);
        when(idempotency.isRecordedAtAnyTime(any(), eq(ScheduleFireExecutor.idempotencyKeyOf("sched-dlm@5000#sched-dlm_manual"))))
                .thenReturn(true);
        assertTrue(executor.occurrenceMayStillLandIn(schedule), "the manual attempt's turn is stored under the click's key");

        when(idempotency.isRecordedAtAnyTime(any(), anyString())).thenReturn(false);
        when(idempotency.isRecordedAtAnyTime(any(), eq(ScheduleFireExecutor.idempotencyKeyOf("sched-dlm@5000")))).thenReturn(true);
        assertTrue(executor.occurrenceMayStillLandIn(schedule), "an earlier polled attempt's turn under the plain key counts too");

        when(idempotency.isRecordedAtAnyTime(any(), anyString())).thenReturn(false);
        assertFalse(executor.occurrenceMayStillLandIn(schedule), "no turn of the run under either key: the reset may detach");
    }

    /**
     * The keys a reset looks under: the due time's plain run id always, and the
     * manual run id recorded for that due time while the row is still on that run.
     */
    @Test
    void storedRunIdsOf_addsTheRecordedManualRunOnlyForAnUnresolvedRunOfThatDueTime() {
        var s = makeCronSchedule("sched-k", "persistent");
        s.setNextFire(Instant.ofEpochMilli(5_000));
        s.setOccurrenceRunId("sched-k@5000#sched-k_manual");
        for (FireStatus unresolved : List.of(FireStatus.CLAIMED, FireStatus.FAILED, FireStatus.DEAD_LETTERED)) {
            s.setFireStatus(unresolved);
            assertEquals(List.of("sched-k@5000", "sched-k@5000#sched-k_manual"), ScheduleFireExecutor.storedRunIdsOf(s),
                    unresolved.name());
        }
        s.setFireStatus(FireStatus.PENDING); // a new occurrence at the same due time
        assertEquals(List.of("sched-k@5000"), ScheduleFireExecutor.storedRunIdsOf(s));
        s.setFireStatus(FireStatus.DEAD_LETTERED);
        s.setOccurrenceRunId("sched-k@9000#sched-k_other"); // another due time's record
        assertEquals(List.of("sched-k@5000"), ScheduleFireExecutor.storedRunIdsOf(s));
        s.setOccurrenceRunId("sched-k@5000"); // an ordinary (strategy=new) record
        assertEquals(List.of("sched-k@5000"), ScheduleFireExecutor.storedRunIdsOf(s));
    }

    /**
     * $0.50 per fire, $0.40 spent by the startup of the conversation the first
     * attempt started: the retry that continues that conversation gets $0.10, not
     * the full $0.50 again.
     */
    @Test
    void fire_newStrategy_retryInItsOccurrencesConversation_keepsTheStartupDeduction() throws Exception {
        var schedule = makeCronSchedule("sched-cost-retry", "new");
        schedule.setMaxCostPerFire(0.5);
        String runId = ScheduleFireExecutor.runIdOf(schedule);
        schedule.setOccurrenceRunId(runId);
        schedule.setOccurrenceConversationId("conv-cost");
        storedConversationStartedBy("conv-cost", ConversationState.READY, runId, 0.4);
        sayCompletes("conv-cost");

        executor.fire(schedule, "instance-1", 2);

        verify(conversationService, never()).startConversation(any(), any(), any(), any());
        assertEquals(0.1, allowanceSentTo("conv-cost"), 1e-9);
    }

    /**
     * The same on the persistent strategy, when the first attempt of this
     * occurrence started the persistent conversation.
     */
    @Test
    void fire_persistentStrategy_retryInTheConversationItsOccurrenceStarted_keepsTheStartupDeduction() throws Exception {
        var schedule = makeCronSchedule("sched-cost-pretry", "persistent");
        schedule.setMaxCostPerFire(0.5);
        schedule.setPersistentConversationId("conv-pcost");
        storedConversationStartedBy("conv-pcost", ConversationState.READY, ScheduleFireExecutor.runIdOf(schedule), 0.4);
        sayCompletes("conv-pcost");

        executor.fire(schedule, "instance-1", 2);

        assertEquals(0.1, allowanceSentTo("conv-pcost"), 1e-9);
    }

    /**
     * A persistent conversation an EARLIER occurrence started is shared history:
     * its startup is not deducted from this occurrence's allowance.
     */
    @Test
    void fire_persistentStrategy_conversationOfAnEarlierOccurrence_deductsNothing() throws Exception {
        var schedule = makeCronSchedule("sched-cost-old", "persistent");
        schedule.setMaxCostPerFire(0.5);
        schedule.setPersistentConversationId("conv-old");
        storedConversationStartedBy("conv-old", ConversationState.READY, "sched-cost-old@1", 0.4);
        sayCompletes("conv-old");

        executor.fire(schedule, "instance-1", 1);

        assertEquals(0.5, allowanceSentTo("conv-old"), 1e-9);
    }

    @Test
    void idempotencyKeyOf_staysWithinTheKeyLimit() {
        assertEquals("schedule:abc@first", ScheduleFireExecutor.idempotencyKeyOf("abc@first"));
        String key = ScheduleFireExecutor.idempotencyKeyOf("x".repeat(300));
        assertTrue(key.length() <= TurnIdempotencyService.MAX_KEY_LENGTH, key);
        assertEquals(key, ScheduleFireExecutor.idempotencyKeyOf("x".repeat(300)), "the hashed key must be deterministic");
    }

    /**
     * An absent or unconvertible {@code eddi.schedule.fire-timeout} must fall back
     * to the same five minutes the constant used, not NPE the fire. A fire that
     * dies on its own configuration lookup is recorded FAILED and retried, so one
     * typo in a properties file would take every scheduled agent in the deployment
     * down without saying why.
     */
    @Test
    void fire_nullFireTimeout_fallsBackToTheDefaultInsteadOfFailingTheFire() throws Exception {
        var schedule = makeCronSchedule("sched-null-timeout", "new");
        setField(executor, "fireTimeout", null);
        when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-null-timeout", null));
        doAnswer(inv -> {
            ((IConversationService.ConversationResponseHandler) inv.getArgument(8)).onComplete(null);
            return null;
        }).when(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        ScheduleFireLog result = executor.fire(schedule, "instance-null-timeout", 1);

        assertEquals(FireStatus.COMPLETED.name(), result.status(),
                "a null timeout must resolve to the default, not throw inside the fire");
        assertNull(result.errorMessage());
    }

    @Test
    void fire_cron_newStrategy_createsConversation() throws Exception {
        var schedule = makeCronSchedule("sched-1", "new");
        when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-1", null));

        // say() calls the response handler immediately
        doAnswer(inv -> {
            ((IConversationService.ConversationResponseHandler) inv.getArgument(8)).onComplete(null);
            return null;
        }).when(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 1);

        assertNotNull(result);
        assertEquals(FireStatus.COMPLETED.name(), result.status());
        assertEquals("conv-1", result.conversationId());
        assertEquals(1, result.attemptNumber());
        verify(scheduleStore).logFire(any());
    }

    @Test
    void fire_cron_persistentStrategy_reusesConversation() throws Exception {
        var schedule = makeCronSchedule("sched-2", "persistent");
        schedule.setPersistentConversationId("existing-conv");

        storedConversation("existing-conv", ConversationState.READY, 1);

        doAnswer(inv -> {
            ((IConversationService.ConversationResponseHandler) inv.getArgument(8)).onComplete(null);
            return null;
        }).when(conversationService).say(any(), any(), eq("existing-conv"), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 1);

        assertEquals(FireStatus.COMPLETED.name(), result.status());
        assertEquals("existing-conv", result.conversationId());
        // Should NOT create a new conversation
        verify(conversationService, never()).startConversation(any(), any(), any(), any());
    }

    /**
     * A persistent heartbeat appends a step on every fire to one document. Without
     * a bound it reaches MongoDB's 16 MB limit and every fire after that is lost —
     * so an operator can opt into a rollover, which must keep the conversation's
     * own state (its conversation-scoped properties).
     */
    @Test
    void fire_persistentStrategy_rollsOverAnIdleConversationAtTheLimitAndCarriesItsProperties() throws Exception {
        var schedule = makeHeartbeatSchedule("hb-roll", "persistent");
        schedule.setPersistentConversationId("full-conv");
        setField(executor, "persistentConversationMaxSteps", 3);

        var full = new ConversationMemorySnapshot();
        full.setConversationId("full-conv");
        full.setAgentId("agent-1");
        full.setUserId("system:scheduler");
        full.setConversationState(ConversationState.READY);
        for (int i = 0; i < 3; i++) {
            full.getConversationSteps().add(new ConversationMemorySnapshot.ConversationStepSnapshot());
        }
        full.getConversationProperties().put("counter", new Property("counter", "41", Property.Scope.conversation));
        full.getConversationProperties().put("scratch", new Property("scratch", "x", Property.Scope.step));
        full.getConversationProperties().put("started", new Property("started", "old", Property.Scope.conversation));
        when(conversationMemoryStore.loadConversationMemorySnapshot("full-conv")).thenReturn(full);

        var fresh = new ConversationMemorySnapshot();
        fresh.setConversationId("fresh-conv");
        fresh.setAgentId("agent-1");
        fresh.setConversationState(ConversationState.READY);
        fresh.getConversationProperties().put("started", new Property("started", "new", Property.Scope.conversation));
        when(conversationMemoryStore.loadConversationMemorySnapshot("fresh-conv")).thenReturn(fresh);

        when(conversationService.startConversation(any(), any(), any(), any()))
                .thenReturn(new IConversationService.ConversationResult("fresh-conv", null));
        sayCompletes("fresh-conv");

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 1);

        assertEquals("fresh-conv", result.conversationId());
        verify(conversationService).endConversation("full-conv", "system:scheduler");
        verify(scheduleStore).recordPersistentConversation(eq("hb-roll"), eq("fresh-conv"), any());
        ArgumentCaptor<ConversationMemorySnapshot> stored = ArgumentCaptor.forClass(ConversationMemorySnapshot.class);
        verify(conversationMemoryStore).storeConversationMemorySnapshot(stored.capture());
        var properties = stored.getValue().getConversationProperties();
        assertEquals("41", properties.get("counter").getValueString(), "conversation-scoped state must survive the rollover");
        assertFalse(properties.containsKey("scratch"), "step-scoped properties are not carried");
        assertEquals("new", properties.get("started").getValueString(), "what the new start turn set wins");
    }

    @Test
    void fire_persistentStrategy_doesNotCarryAnotherUsersPropertiesAcrossTheRollover() throws Exception {
        var schedule = makeHeartbeatSchedule("hb-owner", "persistent");
        schedule.setPersistentConversationId("old-owner-conv");
        setField(executor, "persistentConversationMaxSteps", 3);
        var full = new ConversationMemorySnapshot();
        full.setConversationId("old-owner-conv");
        full.setAgentId("agent-1");
        full.setUserId("someone-else");
        full.setConversationState(ConversationState.READY);
        for (int i = 0; i < 3; i++) {
            full.getConversationSteps().add(new ConversationMemorySnapshot.ConversationStepSnapshot());
        }
        full.getConversationProperties().put("counter", new Property("counter", "41", Property.Scope.conversation));
        when(conversationMemoryStore.loadConversationMemorySnapshot("old-owner-conv")).thenReturn(full);
        when(conversationService.startConversation(any(), any(), any(), any()))
                .thenReturn(new IConversationService.ConversationResult("owner-fresh", null));
        sayCompletes("owner-fresh");

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 1);

        assertEquals("owner-fresh", result.conversationId());
        verify(conversationMemoryStore, never()).storeConversationMemorySnapshot(any());
    }

    @Test
    void fire_persistentStrategy_refusesAConversationOwnedByAnotherUser() throws Exception {
        // Main's ownership guard (8d24ae335), carried onto the raw-load resolver: the
        // fire runs with server identity, so the interactive ownership check never
        // engages — a persistentConversationId naming someone else's conversation must
        // not be reused, even below the step limit.
        var schedule = makeHeartbeatSchedule("hb-foreign", "persistent");
        schedule.setPersistentConversationId("foreign-conv");
        var foreign = new ConversationMemorySnapshot();
        foreign.setConversationId("foreign-conv");
        foreign.setAgentId("agent-1");
        foreign.setUserId("someone-else");
        foreign.setConversationState(ConversationState.READY);
        foreign.getConversationProperties().put("counter", new Property("counter", "41", Property.Scope.conversation));
        when(conversationMemoryStore.loadConversationMemorySnapshot("foreign-conv")).thenReturn(foreign);
        when(conversationService.startConversation(any(), any(), any(), any()))
                .thenReturn(new IConversationService.ConversationResult("own-conv", null));
        sayCompletes("own-conv");
        // A regression would say into the unstubbed foreign conversation: fail fast.
        executor.fireTimeout = Duration.ofSeconds(2);

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 1);

        assertEquals("own-conv", result.conversationId());
        verify(conversationService, never()).say(any(), any(), eq("foreign-conv"), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(),
                any());
        verify(conversationService, never()).endConversation(any(), any());
        verify(conversationMemoryStore, never()).storeConversationMemorySnapshot(any());
        verify(scheduleStore).recordPersistentConversation(eq("hb-foreign"), eq("own-conv"), any());
    }

    @Test
    void fire_persistentStrategy_reusesAnUnownedConversation() throws Exception {
        // Only a provable mismatch counts: a legacy conversation without an owner is
        // still this schedule's.
        var schedule = makeHeartbeatSchedule("hb-legacy", "persistent");
        schedule.setPersistentConversationId("legacy-conv");
        storedConversation("legacy-conv", ConversationState.READY, 1);
        sayCompletes("legacy-conv");

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 1);

        assertEquals("legacy-conv", result.conversationId());
        verify(conversationService, never()).startConversation(any(), any(), any(), any());
    }

    @Test
    void fire_persistentStrategy_keepsTheConversationWhenEndingItForRolloverFails() throws Exception {
        var schedule = makeHeartbeatSchedule("hb-endfail", "persistent");
        schedule.setPersistentConversationId("endfail-conv");
        setField(executor, "persistentConversationMaxSteps", 3);
        storedConversation("endfail-conv", ConversationState.READY, 5);
        doThrow(new RuntimeException("store down")).when(conversationService).endConversation("endfail-conv", "system:scheduler");
        sayCompletes("endfail-conv");

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 1);

        assertEquals("endfail-conv", result.conversationId());
        verify(conversationService, never()).startConversation(any(), any(), any(), any());
        verify(scheduleStore, never()).recordPersistentConversation(any(), any(), any());
    }

    @Test
    void fire_persistentStrategy_failsTheFireInsteadOfReplacingTheConversationOnAStoreError() throws Exception {
        var schedule = makeHeartbeatSchedule("hb-outage", "persistent");
        schedule.setPersistentConversationId("outage-conv");
        when(conversationMemoryStore.loadConversationMemorySnapshot("outage-conv"))
                .thenThrow(new RuntimeException("connection refused"));

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 1);

        assertEquals(FireStatus.FAILED.name(), result.status());
        verify(conversationService, never()).startConversation(any(), any(), any(), any());
        verify(scheduleStore, never()).recordPersistentConversation(any(), any(), any());
    }

    @Test
    void fire_persistentStrategy_replacesAConversationTheStoreReportsMissing() throws Exception {
        var schedule = makeHeartbeatSchedule("hb-gone", "persistent");
        schedule.setPersistentConversationId("gone-conv");
        when(conversationMemoryStore.loadConversationMemorySnapshot("gone-conv"))
                .thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
        when(conversationService.startConversation(any(), any(), any(), any()))
                .thenReturn(new IConversationService.ConversationResult("gone-fresh", null));
        sayCompletes("gone-fresh");

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 1);

        assertEquals("gone-fresh", result.conversationId());
        verify(scheduleStore).recordPersistentConversation(eq("hb-gone"), eq("gone-fresh"), any());
    }

    @Test
    void fire_persistentStrategy_neverRollsOverAPausedConversation() throws Exception {
        var schedule = makeHeartbeatSchedule("hb-paused", "persistent");
        schedule.setPersistentConversationId("paused-conv");
        setField(executor, "persistentConversationMaxSteps", 3);
        storedConversation("paused-conv", ConversationState.AWAITING_HUMAN, 5);
        sayIsSkipped("paused-conv", ConversationState.AWAITING_HUMAN);

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 1);

        // Ending it would terminate the pending approval — audited as a scheduler
        // decision and announced to Slack. The fire keeps the conversation instead.
        assertEquals("paused-conv", result.conversationId());
        verify(conversationService, never()).endConversation(any(), any());
        verify(conversationService, never()).startConversation(any(), any(), any(), any());
    }

    @Test
    void fire_persistentStrategy_neverRollsOverABusyConversation() throws Exception {
        var schedule = makeHeartbeatSchedule("hb-busy", "persistent");
        schedule.setPersistentConversationId("busy-conv");
        setField(executor, "persistentConversationMaxSteps", 3);
        storedConversation("busy-conv", ConversationState.IN_PROGRESS, 5);
        sayIsSkipped("busy-conv", ConversationState.IN_PROGRESS);

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 1);

        // A resume or a human's turn is running: ending it would abort the resume or
        // have that turn's persist refused against ENDED.
        assertEquals("busy-conv", result.conversationId());
        verify(conversationService, never()).endConversation(any(), any());
        verify(conversationService, never()).startConversation(any(), any(), any(), any());
    }

    @Test
    void fire_persistentStrategy_doesNotRollOverByDefault() throws Exception {
        var schedule = makeHeartbeatSchedule("hb-default", "persistent");
        schedule.setPersistentConversationId("big-conv");
        storedConversation("big-conv", ConversationState.READY, ScheduleFireExecutor.PERSISTENT_CONVERSATION_WARN_STEPS + 5);
        sayCompletes("big-conv");

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 1);

        assertEquals("big-conv", result.conversationId(), "the rollover is opt-in");
        verify(conversationService, never()).endConversation(any(), any());
    }

    @Test
    void fire_persistentStrategy_replacesAnEndedConversation() throws Exception {
        var schedule = makeHeartbeatSchedule("hb-ended", "persistent");
        schedule.setPersistentConversationId("ended-conv");
        storedConversation("ended-conv", ConversationState.ENDED, 2);
        when(conversationService.startConversation(any(), any(), any(), any()))
                .thenReturn(new IConversationService.ConversationResult("fresh-conv", null));
        sayCompletes("fresh-conv");

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 1);

        assertEquals("fresh-conv", result.conversationId(), "every fire into an ended conversation was refused, forever");
        verify(conversationService, never()).endConversation(any(), any());
        verify(conversationMemoryStore, never()).storeConversationMemorySnapshot(any());
    }

    /**
     * A timed-out attempt committed its keyed turn and that turn ended the
     * conversation: the retry stays in it (admission answers with the stored turn)
     * rather than running the input again in a new one.
     */
    @Test
    void fire_persistentStrategy_keepsAnEndedConversationThatHoldsTheOccurrencesTurn() throws Exception {
        var idempotency = mock(TurnIdempotencyService.class);
        setField(executor, "turnIdempotency", idempotency);
        var schedule = makeHeartbeatSchedule("hb-ended-keyed", "persistent");
        schedule.setPersistentConversationId("ended-keyed");
        storedConversation("ended-keyed", ConversationState.ENDED, 2);
        when(idempotency.isRecordedAtAnyTime(any(), anyString())).thenReturn(true);
        sayCompletes("ended-keyed");

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 2);

        assertEquals("ended-keyed", result.conversationId());
        assertEquals(FireStatus.COMPLETED.name(), result.status());
        verify(conversationService, never()).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
        verify(conversationService, never()).startConversation(any(), any(), any(), any());
    }

    /**
     * The same when the committed turn took the conversation to the rollover limit.
     */
    @Test
    void fire_persistentStrategy_doesNotRollOverForARetryWhoseTurnIsStored() throws Exception {
        var idempotency = mock(TurnIdempotencyService.class);
        setField(executor, "turnIdempotency", idempotency);
        var schedule = makeHeartbeatSchedule("hb-full-keyed", "persistent");
        schedule.setPersistentConversationId("full-keyed");
        setField(executor, "persistentConversationMaxSteps", 3);
        storedConversation("full-keyed", ConversationState.READY, 5);
        when(idempotency.isRecordedAtAnyTime(any(), anyString())).thenReturn(true);
        sayCompletes("full-keyed");

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 2);

        assertEquals("full-keyed", result.conversationId());
        assertEquals(FireStatus.COMPLETED.name(), result.status());
        verify(conversationService, never()).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
        verify(conversationService, never()).endConversation(any(), any());
        verify(conversationService, never()).startConversation(any(), any(), any(), any());
    }

    @Test
    void fire_persistentStrategy_keepsAConversationBelowTheStepLimit() throws Exception {
        var schedule = makeHeartbeatSchedule("hb-keep", "persistent");
        schedule.setPersistentConversationId("live-conv");
        setField(executor, "persistentConversationMaxSteps", 3);
        storedConversation("live-conv", ConversationState.READY, 1);
        sayCompletes("live-conv");

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 1);

        assertEquals("live-conv", result.conversationId());
        verify(conversationService, never()).startConversation(any(), any(), any(), any());
        verify(conversationService, never()).endConversation(any(), any());
    }

    @Test
    void fire_heartbeat_defaultsPersistentStrategy() throws Exception {
        var schedule = makeHeartbeatSchedule("hb-1", null); // null strategy → defaults to persistent
        schedule.setPersistentConversationId("hb-conv");

        storedConversation("hb-conv", ConversationState.READY, 1);
        doAnswer(inv -> {
            ((IConversationService.ConversationResponseHandler) inv.getArgument(8)).onComplete(null);
            return null;
        }).when(conversationService).say(any(), any(), eq("hb-conv"), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 1);

        assertEquals("hb-conv", result.conversationId());
    }

    @Test
    void fire_heartbeat_defaultsMessageToHeartbeat() throws Exception {
        var schedule = makeHeartbeatSchedule("hb-2", "persistent");
        schedule.setMessage(null); // no message set
        schedule.setPersistentConversationId("hb-conv");

        storedConversation("hb-conv", ConversationState.READY, 1);

        var inputCaptor = ArgumentCaptor.forClass(InputData.class);
        doAnswer(inv -> {
            ((IConversationService.ConversationResponseHandler) inv.getArgument(8)).onComplete(null);
            return null;
        }).when(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), inputCaptor.capture(), anyBoolean(), any());

        executor.fire(schedule, "instance-1", 1);

        assertEquals("heartbeat", inputCaptor.getValue().getInput());
    }

    @Test
    void fire_injectsScheduleContext() throws Exception {
        var schedule = makeCronSchedule("sched-3", "new");
        when(conversationService.startConversation(any(), any(), any(), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-3", null));

        var inputCaptor = ArgumentCaptor.forClass(InputData.class);
        doAnswer(inv -> {
            ((IConversationService.ConversationResponseHandler) inv.getArgument(8)).onComplete(null);
            return null;
        }).when(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), inputCaptor.capture(), anyBoolean(), any());

        executor.fire(schedule, "instance-1", 1);

        var ctx = inputCaptor.getValue().getContext();
        assertNotNull(ctx.get("schedule"));
        assertNotNull(ctx.get("userId"));
    }

    @Test
    void fire_heartbeat_injectsHeartbeatTriggerContext() throws Exception {
        var schedule = makeHeartbeatSchedule("hb-3", "new");
        when(conversationService.startConversation(any(), any(), any(), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-hb", null));

        var inputCaptor = ArgumentCaptor.forClass(InputData.class);
        doAnswer(inv -> {
            ((IConversationService.ConversationResponseHandler) inv.getArgument(8)).onComplete(null);
            return null;
        }).when(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), inputCaptor.capture(), anyBoolean(), any());

        executor.fire(schedule, "instance-1", 1);

        var ctx = inputCaptor.getValue().getContext();
        var scheduleCtx = ctx.get("schedule");
        assertNotNull(scheduleCtx);
        var data = (Map<?, ?>) scheduleCtx.getValue();
        assertEquals("heartbeat", data.get("trigger"));
        assertEquals("HEARTBEAT", data.get("triggerType"));
    }

    @Test
    void fire_exceptionResultsInFailedStatus() throws Exception {
        var schedule = makeCronSchedule("sched-err", "new");
        when(conversationService.startConversation(any(), any(), any(), any())).thenThrow(new RuntimeException("Agent not deployed"));

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 3);

        assertEquals(FireStatus.FAILED.name(), result.status());
        assertNotNull(result.errorMessage());
        assertTrue(result.errorMessage().contains("Agent not deployed"));
        assertEquals(3, result.attemptNumber());
    }

    /**
     * Finding B2 — {@code fire()} waits on a
     * {@link java.util.concurrent.CountDownLatch} inside a broad
     * {@code catch (Exception)}. {@code latch.await} CLEARS the thread's interrupt
     * status before it throws, so without an explicit restore the poller thread's
     * shutdown signal is swallowed and it keeps firing further schedules while the
     * executor is shutting down.
     */
    @Test
    @Timeout(10)
    void fire_interruptedWhileWaiting_restoresInterruptFlagAndLogsFailed() throws Exception {
        var schedule = makeCronSchedule("sched-interrupt", "new");
        when(conversationService.startConversation(any(), any(), any(), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-int", null));

        // Never completes the response handler; interrupts the caller instead, so the
        // latch.await() below throws InterruptedException immediately (and clears the
        // flag) rather than blocking for its 5-minute budget.
        doAnswer(inv -> {
            Thread.currentThread().interrupt();
            return null;
        }).when(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        assertFalse(Thread.currentThread().isInterrupted(), "precondition: flag starts clear");
        try {
            ScheduleFireLog result = executor.fire(schedule, "instance-1", 1);

            assertTrue(Thread.currentThread().isInterrupted(),
                    "fire() must re-assert the interrupt flag that latch.await consumed, otherwise the "
                            + "poller keeps firing schedules through shutdown");
            // The attempt still has to be recorded — restoring the flag must not
            // short-circuit the fire log.
            assertEquals(FireStatus.FAILED.name(), result.status());
            assertTrue(result.errorMessage().startsWith("Interrupted: the fire exceeded eddi.schedule.fire-timeout"),
                    "expected the interrupt to be recorded as a fire-timeout cancellation, got: " + result.errorMessage());
            verify(scheduleStore).logFire(argThat(log -> log.status().equals(FireStatus.FAILED.name())));
        } finally {
            // Never let the flag leak into the next test on this thread.
            Thread.interrupted();
        }
    }

    /**
     * B2, ordering half. Restoring the interrupt flag is only safe AFTER the fire
     * log has been written. The synchronous MongoDB driver checks out a connection
     * with {@code lockInterruptibly()} and aborts with
     * {@code MongoInterruptedException} when the calling thread's flag is already
     * set, so a restore placed inside the catch block makes {@code logFire} throw
     * on exactly the interrupt it exists to record — the FAILED attempt then
     * vanishes (the local catch swallows the store failure) and the poller can
     * never see it. A plain Mockito mock is interrupt-insensitive by construction,
     * so this stub reproduces that sensitivity explicitly.
     */
    @Test
    @Timeout(10)
    void fire_interrupted_writesFireLogBeforeRestoringTheFlag() throws Exception {
        var schedule = makeCronSchedule("sched-interrupt-order", "new");
        when(conversationService.startConversation(any(), any(), any(), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-int", null));
        doAnswer(inv -> {
            Thread.currentThread().interrupt();
            return null;
        }).when(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        List<ScheduleFireLog> persisted = interruptSensitiveFireLogStore();

        assertFalse(Thread.currentThread().isInterrupted(), "precondition: flag starts clear");
        try {
            ScheduleFireLog result = executor.fire(schedule, "instance-1", 4);

            assertEquals(1, persisted.size(),
                    "the FAILED attempt must reach an interrupt-sensitive store — restoring the flag before "
                            + "logFire() aborts the very write the interrupt path exists to perform");
            assertEquals(FireStatus.FAILED.name(), persisted.get(0).status());
            assertEquals(4, persisted.get(0).attemptNumber());
            assertEquals(FireStatus.FAILED.name(), result.status());
            // ...and the cancellation signal still reaches the caller afterwards.
            assertTrue(Thread.currentThread().isInterrupted(),
                    "fire() must still re-assert the interrupt flag that latch.await consumed");
        } finally {
            Thread.interrupted();
        }
    }

    /** Same ordering guarantee on the Dream fast-path's sibling catch. */
    @Test
    @Timeout(10)
    void fire_dreamScheduleInterrupted_writesFireLogBeforeRestoringTheFlag() throws Exception {
        var schedule = makeDreamSchedule("sched-dream-interrupt-order", "user-9");
        schedule.setAgentVersion(1);
        when(dreamService.processScheduledFire(any(), any(), any())).thenAnswer(inv -> {
            Thread.interrupted();
            throw new InterruptedException("consolidation interrupted");
        });

        List<ScheduleFireLog> persisted = interruptSensitiveFireLogStore();

        assertFalse(Thread.currentThread().isInterrupted(), "precondition: flag starts clear");
        try {
            ScheduleFireLog result = executor.fire(schedule, "instance-1", 2);

            assertEquals(1, persisted.size(),
                    "the Dream fast-path must log the FAILED attempt before re-asserting the interrupt flag");
            assertEquals(FireStatus.FAILED.name(), persisted.get(0).status());
            assertEquals(2, persisted.get(0).attemptNumber());
            assertEquals(FireStatus.FAILED.name(), result.status());
            assertTrue(Thread.currentThread().isInterrupted(),
                    "the Dream fast-path must still re-assert the interrupt flag its catch consumed");
        } finally {
            Thread.interrupted();
        }
    }

    /**
     * The health rollup throws with the interrupt flag still set when its outcome
     * wait is interrupted; the FAILED fire log must be written first.
     */
    @Test
    @Timeout(10)
    void fire_healthRollupInterrupted_writesFireLogBeforeRestoringTheFlag() throws Exception {
        var rollup = mock(HealthRollupService.class);
        setField(executor, "healthRollupService", rollup);
        var schedule = new ScheduleConfiguration();
        schedule.setId("health");
        schedule.setName(HealthSchedules.SCHEDULE_NAME);
        schedule.setMetadata(HealthSchedules.rollupMetadata());
        when(rollup.run()).thenAnswer(inv -> {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted");
        });

        List<ScheduleFireLog> persisted = interruptSensitiveFireLogStore();

        assertFalse(Thread.currentThread().isInterrupted(), "precondition: flag starts clear");
        try {
            ScheduleFireLog result = executor.fire(schedule, "instance-1", 3);

            assertEquals(1, persisted.size(), "the FAILED pass must be logged before the flag is re-asserted");
            assertEquals(FireStatus.FAILED.name(), persisted.get(0).status());
            assertEquals(FireStatus.FAILED.name(), result.status());
            assertTrue(Thread.currentThread().isInterrupted(), "the interrupt must still reach the caller");
        } finally {
            Thread.interrupted();
        }
    }

    /**
     * Stubs {@code logFire} the way the synchronous MongoDB driver behaves: a write
     * attempted while the calling thread's interrupt flag is set aborts instead of
     * persisting.
     *
     * @return the live list of fire logs that actually made it to the store
     */
    private List<ScheduleFireLog> interruptSensitiveFireLogStore() throws Exception {
        List<ScheduleFireLog> persisted = new ArrayList<>();
        doAnswer(inv -> {
            if (Thread.currentThread().isInterrupted()) {
                throw new RuntimeException("MongoInterruptedException: interrupted on connection checkout");
            }
            persisted.add(inv.getArgument(0));
            return null;
        }).when(scheduleStore).logFire(any());
        return persisted;
    }

    @Test
    void fire_logsFireAttemptEvenOnFailure() throws Exception {
        var schedule = makeCronSchedule("sched-err2", "new");
        when(conversationService.startConversation(any(), any(), any(), any())).thenThrow(new RuntimeException("fail"));

        executor.fire(schedule, "instance-1", 1);

        verify(scheduleStore).logFire(argThat(log -> log.status().equals(FireStatus.FAILED.name())));
    }

    @Test
    void fire_invalidEnvironment_defaultsToProduction() throws Exception {
        var schedule = makeCronSchedule("sched-env", "new");
        schedule.setEnvironment("nonsense");
        when(conversationService.startConversation(eq(Environment.production), any(), any(), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-env", null));
        doAnswer(inv -> {
            ((IConversationService.ConversationResponseHandler) inv.getArgument(8)).onComplete(null);
            return null;
        }).when(conversationService).say(eq(Environment.production), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 1);

        assertEquals(FireStatus.COMPLETED.name(), result.status());
    }

    // --- HITL timeout fast-path (finding 22: the finite-timeout leg glue) ---

    @Test
    void fire_hitlTimeout_delegatesToHandlerAndLogsCompleted() throws Exception {
        var schedule = makeHitlTimeoutSchedule("sched-hitl", "conv-paused", "AUTO_REJECT");

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 1);

        // The metadata key ('hitlType') and value ('hitl_timeout') route into the
        // handler — a rename on either side would break this and the timeout would
        // silently never fire.
        var mdCaptor = ArgumentCaptor.forClass(Map.class);
        verify(hitlTimeoutHandler).handleTimeout(mdCaptor.capture());
        assertEquals("hitl_timeout", mdCaptor.getValue().get("hitlType"));
        assertEquals("conv-paused", mdCaptor.getValue().get("conversationId"));

        // The normal say()-based path is NOT taken for a HITL timeout fire.
        verify(conversationService, never()).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
        verify(conversationService, never()).startConversation(any(), any(), any(), any());

        // A fire log is written for observability parity with the normal path.
        assertNotNull(result);
        assertEquals(FireStatus.COMPLETED.name(), result.status());
        assertEquals("conv-paused", result.conversationId());
        assertEquals(1, result.attemptNumber());
        assertNull(result.errorMessage());
        verify(scheduleStore).logFire(argThat(log -> log.status().equals(FireStatus.COMPLETED.name())));
    }

    @Test
    void fire_hitlTimeout_handlerThrows_logsFailedWithoutPropagating() throws Exception {
        var schedule = makeHitlTimeoutSchedule("sched-hitl-err", "conv-boom", "ABORT");
        doThrow(new RuntimeException("handler blew up")).when(hitlTimeoutHandler).handleTimeout(any());

        // Exception isolation: a throwing handler must not propagate out of fire()
        // (the poller would otherwise treat the whole batch as failed).
        ScheduleFireLog result = executor.fire(schedule, "instance-9", 2);

        assertEquals(FireStatus.FAILED.name(), result.status());
        assertNotNull(result.errorMessage());
        assertTrue(result.errorMessage().contains("handler blew up"),
                "error must carry the handler failure, got: " + result.errorMessage());
        assertEquals(2, result.attemptNumber());
        verify(scheduleStore).logFire(argThat(log -> log.status().equals(FireStatus.FAILED.name())));
    }

    @Test
    void fire_hitlTimeout_fireLogFailure_isSwallowed() throws Exception {
        var schedule = makeHitlTimeoutSchedule("sched-hitl-log", "conv-log", "AUTO_APPROVE");
        doThrow(new RuntimeException("log store down")).when(scheduleStore).logFire(any());

        // Even a fire-log write failure must not escape fire() — the timeout was
        // already handled; losing the log entry is not fatal.
        assertDoesNotThrow(() -> executor.fire(schedule, "instance-1", 1));
        verify(hitlTimeoutHandler).handleTimeout(any());
    }

    // --- USE re-check at fire time (workspaces) ---

    @Test
    void fire_creatorLostAccess_isRefusedAndDisabled_withoutTalkingToTheAgent() throws Exception {
        var guard = mock(ResourceAccessGuard.class);
        setField(executor, "resourceAccessGuard", guard);
        var schedule = new ScheduleConfiguration();
        schedule.setId("sched-revoked");
        schedule.setName("nightly");
        schedule.setAgentId("agent-1");
        schedule.setCreatedBy("alice");
        schedule.setCreatorTeams(List.of("team:support"));
        when(guard.checkPrincipalUse("agent-1", "alice", List.of("team:support"), false)).thenReturn(ResourceAccessGuard.UseCheck.DENIED);

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 1);

        assertEquals(FireStatus.FAILED.name(), result.status());
        assertTrue(result.errorMessage().contains("can no longer use agent agent-1"), result.errorMessage());
        verify(scheduleStore).setScheduleEnabled("sched-revoked", false, null, ScheduleConfiguration.DISABLED_ACCESS_REVOKED);
        verify(conversationService, never()).startConversation(any(), any(), any(), any());
        verify(conversationService, never()).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
    }

    @Test
    void fire_creatorAccessCheck_passesTheTeamSnapshot_soTeamSharedAgentsKeepFiring() {
        var guard = mock(ResourceAccessGuard.class);
        setField(executor, "resourceAccessGuard", guard);
        var schedule = new ScheduleConfiguration();
        schedule.setAgentId("agent-1");
        schedule.setCreatedBy("alice");
        schedule.setCreatorTeams(List.of("team:support"));
        when(guard.checkPrincipalUse("agent-1", "alice", List.of("team:support"), false)).thenReturn(ResourceAccessGuard.UseCheck.ALLOWED);

        assertEquals(ResourceAccessGuard.UseCheck.ALLOWED, executor.creatorUseCheck(schedule));

        // No recorded creator → nobody to re-check (older rows, internal schedules).
        schedule.setCreatedBy(null);
        assertNull(executor.creatorUseCheck(schedule));
        verify(guard).checkPrincipalUse("agent-1", "alice", List.of("team:support"), false);
    }

    @Test
    void fire_teamCadence_isCheckedAgainstItsGroup_andDisabledOnceTheCreatorLostIt() throws Exception {
        var guard = mock(ResourceAccessGuard.class);
        setField(executor, "resourceAccessGuard", guard);
        var schedule = makeTeamCadenceSchedule("sched-cadence-revoked");
        schedule.setCreatedBy("alice");
        schedule.setCreatorTeams(List.of("team:support"));
        when(guard.checkPrincipalUse("group-1", "alice", List.of("team:support"), false)).thenReturn(ResourceAccessGuard.UseCheck.DENIED);

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 1);

        assertEquals(FireStatus.FAILED.name(), result.status());
        assertTrue(result.errorMessage().contains("can no longer use group group-1"), result.errorMessage());
        verify(scheduleStore).setScheduleEnabled("sched-cadence-revoked", false, null, ScheduleConfiguration.DISABLED_ACCESS_REVOKED);
        verify(teamCadenceService, never()).processScheduledFire(any(), any(), any());
    }

    @Test
    void adminCreatedSchedule_booksItsChainAsAnAdministrators_onlyWhereTheCreatorCheckApplies() {
        var guard = mock(ResourceAccessGuard.class);
        setField(executor, "resourceAccessGuard", guard);
        var schedule = new ScheduleConfiguration();
        schedule.setAgentId("agent-1");
        schedule.setCreatedBy("alice");
        schedule.setCreatorTeams(List.of());
        schedule.setCreatorAdmin(true);

        assertTrue(executor.startedByAdminSchedule(schedule));

        // A schedule anybody else created gains nothing, system:scheduler's included.
        schedule.setCreatorAdmin(false);
        assertFalse(executor.startedByAdminSchedule(schedule));
        // Nor does a row the creator check does not judge: no access snapshot, no
        // recorded creator.
        schedule.setCreatorAdmin(true);
        schedule.setCreatorTeams(null);
        assertFalse(executor.startedByAdminSchedule(schedule));
        schedule.setCreatorTeams(List.of());
        schedule.setCreatedBy(null);
        assertFalse(executor.startedByAdminSchedule(schedule));
        verifyNoInteractions(guard);
    }

    @Test
    void fire_ofAnAdministratorsSchedule_tellsTheTurnSo_andNoOtherFireDoes() throws Exception {
        var guard = mock(ResourceAccessGuard.class);
        setField(executor, "resourceAccessGuard", guard);
        when(guard.checkPrincipalUse(any(), any(), any(), anyBoolean())).thenReturn(ResourceAccessGuard.UseCheck.ALLOWED);
        when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-admin", null));
        when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any(), anyBoolean()))
                .thenReturn(new IConversationService.ConversationResult("conv-admin", null));
        var done = new SimpleConversationMemorySnapshot();
        done.setConversationState(ConversationState.READY);
        doAnswer(inv -> {
            ((IConversationService.ConversationResponseHandler) inv.getArgument(8)).onComplete(done);
            return null;
        }).when(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        var admins = makeCronSchedule("sched-admin", "new");
        admins.setCreatedBy("alice");
        admins.setCreatorTeams(List.of());
        admins.setCreatorAdmin(true);
        executor.fire(admins, "instance-1", 1);
        var editors = makeCronSchedule("sched-editor", "new");
        editors.setCreatedBy("bob");
        editors.setCreatorTeams(List.of());
        executor.fire(editors, "instance-1", 1);

        ArgumentCaptor<InputData> input = ArgumentCaptor.forClass(InputData.class);
        verify(conversationService, times(2)).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), input.capture(), anyBoolean(), any());
        // the startup turn is told too, or a continuation it arms stays an ordinary
        // booking
        verify(conversationService).startConversation(any(), eq("agent-1"), eq("system:scheduler"), any(), eq(true));
        verify(conversationService, times(1)).startConversation(any(), eq("agent-1"), eq("system:scheduler"), any());
        assertTrue(input.getAllValues().get(0).isStartedByAdminSchedule(), "the administrator's schedule");
        assertFalse(input.getAllValues().get(1).isStartedByAdminSchedule(), "anybody else's");
    }

    @Test
    void fire_creatorAccessCheck_skipsRowsWithoutAnAccessSnapshot_butChecksAnEmptyOne() {
        var guard = mock(ResourceAccessGuard.class);
        setField(executor, "resourceAccessGuard", guard);
        var schedule = new ScheduleConfiguration();
        schedule.setAgentId("agent-1");
        schedule.setCreatedBy("alice");
        // Created before the snapshot existed: null, not "no teams". Re-checking it
        // with an empty team set would disable every team-shared / admin schedule.
        schedule.setCreatorTeams(null);
        when(guard.checkPrincipalUse(any(), any(), any(), anyBoolean())).thenReturn(ResourceAccessGuard.UseCheck.DENIED);

        assertNull(executor.creatorUseCheck(schedule));
        verifyNoInteractions(guard);

        schedule.setCreatorTeams(List.of());
        assertEquals(ResourceAccessGuard.UseCheck.DENIED, executor.creatorUseCheck(schedule));
    }

    @Test
    void fire_accessStoreUnavailable_failsTheFireButDoesNotDisableTheSchedule() throws Exception {
        // A transient descriptor-store error is not a revocation: no access-revoked
        // disable (which no redeploy undoes), just a FAILED fire that is retried.
        var guard = mock(ResourceAccessGuard.class);
        setField(executor, "resourceAccessGuard", guard);
        var schedule = new ScheduleConfiguration();
        schedule.setId("sched-unknown");
        schedule.setName("nightly");
        schedule.setAgentId("agent-1");
        schedule.setCreatedBy("alice");
        schedule.setCreatorTeams(List.of());
        when(guard.checkPrincipalUse("agent-1", "alice", List.of(), false)).thenReturn(ResourceAccessGuard.UseCheck.UNKNOWN);

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 1);

        assertEquals(FireStatus.FAILED.name(), result.status());
        assertTrue(result.errorMessage().contains("Could not verify"), result.errorMessage());
        verify(scheduleStore, never()).setScheduleEnabled(anyString(), anyBoolean(), any(), any());
        verify(scheduleStore, never()).setScheduleEnabled(anyString(), anyBoolean(), any());
        verify(conversationService, never()).startConversation(any(), any(), any(), any());
    }

    // --- Dream consolidation dispatch (finding I1) ---

    /**
     * The conversation path blocks on a 5-minute {@code CountDownLatch}; if the
     * Dream fast-path ever stops short-circuiting, these tests would hang rather
     * than fail, hence the timeouts.
     */
    @Test
    @Timeout(10)
    void fire_dreamSchedule_dispatchesToDreamServiceInsteadOfSayingAnything() throws Exception {
        var schedule = makeDreamSchedule("sched-dream-1", "user-42");
        schedule.setAgentVersion(3);
        when(dreamService.processScheduledFire("agent-1", 3, "user-42"))
                .thenReturn(new DreamService.DreamResult("user-42", 4, 1, 2, 120L, 0.0125, null));

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 1);

        assertEquals(FireStatus.COMPLETED.name(), result.status());
        assertNull(result.errorMessage());
        assertEquals(0.0125, result.cost(), 1e-9);
        assertNull(result.conversationId());
        verify(dreamService).processScheduledFire("agent-1", 3, "user-42");
        // A dream cycle is maintenance, not a conversation turn
        verifyNoInteractions(conversationService);
        verify(scheduleStore).logFire(argThat(log -> log.status().equals(FireStatus.COMPLETED.name())));
    }

    @Test
    @Timeout(10)
    void fire_dreamSchedule_passesUserIdThroughUndefaulted() throws Exception {
        // No userId on the schedule: it must reach DreamService as-is so the
        // rejection is loud, rather than being defaulted to "system:scheduler".
        var schedule = makeDreamSchedule("sched-dream-2", null);
        when(dreamService.processScheduledFire(any(), any(), any()))
                .thenReturn(new DreamService.DreamResult(null, 0, 0, 0, 1L, 0.0, "no userId"));

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 1);

        assertEquals(FireStatus.FAILED.name(), result.status());
        assertEquals("no userId", result.errorMessage());
        verify(dreamService).processScheduledFire("agent-1", 0, null);
    }

    @Test
    @Timeout(10)
    void fire_dreamSchedule_failedCycle_marksFireFailedSoItRetries() throws Exception {
        var schedule = makeDreamSchedule("sched-dream-3", "user-7");
        when(dreamService.processScheduledFire(any(), any(), any()))
                .thenReturn(new DreamService.DreamResult("user-7", 0, 0, 0, 5L, 0.0,
                        "Memory consolidation LLM call failed (anthropic/claude): 401 Unauthorized"));

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 2);

        assertEquals(FireStatus.FAILED.name(), result.status());
        assertTrue(result.errorMessage().contains("401 Unauthorized"),
                "the cause must reach the fire log, got: " + result.errorMessage());
        assertEquals(2, result.attemptNumber());
        verify(scheduleStore).logFire(argThat(log -> log.status().equals(FireStatus.FAILED.name())));
    }

    @Test
    @Timeout(10)
    void fire_dreamSchedule_serviceThrows_logsFailedWithoutPropagating() throws Exception {
        var schedule = makeDreamSchedule("sched-dream-4", "user-7");
        when(dreamService.processScheduledFire(any(), any(), any()))
                .thenThrow(new RuntimeException("store exploded"));

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 1);

        assertEquals(FireStatus.FAILED.name(), result.status());
        assertTrue(result.errorMessage().contains("store exploded"),
                "error must carry the cause, got: " + result.errorMessage());
        verify(scheduleStore).logFire(any());
    }

    @Test
    @Timeout(10)
    void fire_nonDreamSchedule_doesNotReachDreamService() throws Exception {
        var schedule = makeCronSchedule("sched-plain", "new");
        when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-1", null));
        doAnswer(inv -> {
            ((IConversationService.ConversationResponseHandler) inv.getArgument(8)).onComplete(null);
            return null;
        }).when(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        executor.fire(schedule, "instance-1", 1);

        verifyNoInteractions(dreamService);
    }

    // --- Helpers ---

    /**
     * B2 again, on the OTHER broad catch. {@code fire()} restores the interrupt
     * flag with an explicit comment; the Dream fast-path added by this PR has an
     * equally broad {@code catch (Exception)} and did not. A blocking call inside
     * consolidation that throws InterruptedException CLEARS the flag, so swallowing
     * it leaves the poller thread firing further schedules through a shutdown — the
     * exact failure B2 was raised for, reachable by the second of two sibling
     * catches in the same class.
     */
    @Test
    @Timeout(10)
    void fire_dreamScheduleInterrupted_restoresInterruptFlagAndLogsFailed() throws Exception {
        var schedule = makeDreamSchedule("sched-dream-interrupt", "user-9");
        schedule.setAgentVersion(1);

        // Mimic a blocking call inside consolidation being interrupted: the flag is
        // consumed by the throw, exactly as latch.await() does on the conversation
        // path.
        when(dreamService.processScheduledFire(any(), any(), any())).thenAnswer(inv -> {
            Thread.interrupted();
            throw new InterruptedException("consolidation interrupted");
        });

        assertFalse(Thread.currentThread().isInterrupted(), "precondition: flag starts clear");
        try {
            ScheduleFireLog result = executor.fire(schedule, "instance-1", 1);

            assertTrue(Thread.currentThread().isInterrupted(),
                    "the Dream fast-path must re-assert the interrupt flag its catch consumed, or the poller "
                            + "keeps firing schedules through shutdown");
            assertEquals(FireStatus.FAILED.name(), result.status());
            assertTrue(result.errorMessage().startsWith("Interrupted: the fire exceeded eddi.schedule.fire-timeout"),
                    "expected the interrupt to be recorded as a fire-timeout cancellation, got: " + result.errorMessage());
            verify(scheduleStore).logFire(argThat(log -> log.status().equals(FireStatus.FAILED.name())));
        } finally {
            Thread.interrupted();
        }
    }

    private static ScheduleConfiguration makeTeamCadenceSchedule(String id) {
        var s = new ScheduleConfiguration();
        s.setId(id);
        s.setName("team-cadence-group-1");
        s.setTriggerType(TriggerType.CRON);
        s.setCronExpression("0 9 * * 1");
        s.setEnvironment("production");
        s.setTimeZone("UTC");
        s.setFireStatus(FireStatus.CLAIMED);
        s.setNextFire(Instant.now().minusSeconds(1));
        s.setMetadata(Map.of(
                TeamCadenceService.METADATA_TYPE_KEY, TeamCadenceService.METADATA_TYPE_CADENCE,
                TeamCadenceService.METADATA_GROUP_ID_KEY, "group-1",
                TeamCadenceService.METADATA_CADENCE_ID_KEY, "cadence-1"));
        return s;
    }

    /**
     * Email plan v3 §5.3: a cadence a mail-started turn added (its schedule carries
     * the taint) starts its discussion with the taint bound, so
     * createGroupConversation stores it and every member inherits it — the cadence
     * path used to start the discussion untainted.
     */
    @Test
    @Timeout(10)
    void fire_taintedTeamCadence_startsTheDiscussionTainted() throws Exception {
        var schedule = makeTeamCadenceSchedule("sched-cadence-taint");
        var metadata = new HashMap<>(schedule.getMetadata());
        metadata.put(TurnOrigin.CONTEXT_KEY, TurnOrigin.EMAIL);
        schedule.setMetadata(metadata);
        var duringFire = new AtomicReference<String>("not fired");
        when(teamCadenceService.processScheduledFire(any(), any(), any())).thenAnswer(inv -> {
            duringFire.set(TurnOrigin.current());
            return new TeamCadenceService.CadenceResult("group-1", "cadence-1", "gc-1", 3, null, null);
        });

        executor.fire(schedule, "instance-1", 1);

        assertEquals(TurnOrigin.EMAIL, duringFire.get());
        assertNull(TurnOrigin.current(), "the binding ends with the fire");
    }

    /**
     * The schedule route end to end, past the REST layer: a schedule a tainted turn
     * created fires, and the conversation it starts cannot call
     * {@code update_email_senders} in its first turn.
     */
    @Test
    @Timeout(10)
    void fire_taintedSchedule_startedConversationCannotEditSenders() throws Exception {
        var schedule = makeCronSchedule("sched-taint-e2e", "new");
        schedule.setMetadata(new HashMap<>(Map.of(TurnOrigin.CONTEXT_KEY, TurnOrigin.EMAIL)));
        var tools = TurnOriginTestSupport.toolExecutionService();
        var resultInStart = new AtomicReference<String>();
        var executed = new AtomicBoolean();
        when(conversationService.startConversation(any(), eq("agent-1"), any(), any())).thenAnswer(inv -> {
            resultInStart.set(tools.executeToolWrapped("update_email_senders", "{}", null, "conv-taint", () -> {
                executed.set(true);
                return "updated";
            }, false, false, false, 60));
            return new IConversationService.ConversationResult("conv-taint", null);
        });
        var done = new SimpleConversationMemorySnapshot();
        done.setConversationState(ConversationState.READY);
        doAnswer(inv -> {
            ((IConversationService.ConversationResponseHandler) inv.getArgument(8)).onComplete(done);
            return null;
        }).when(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        executor.fire(schedule, "instance-1", 1);

        assertFalse(executed.get(), "the guarded tool must never run in the scheduled conversation");
        assertTrue(resultInStart.get().contains("started by an email"), resultInStart.get());
    }

    @Test
    @Timeout(10)
    void fire_teamCadenceSchedule_dispatchesToTheCadenceService() throws Exception {
        var schedule = makeTeamCadenceSchedule("sched-cadence-1");
        when(teamCadenceService.processScheduledFire(any(), any(), any()))
                .thenReturn(new TeamCadenceService.CadenceResult("group-1", "cadence-1", "gc-1", 3, null, null));

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 1);

        assertEquals(FireStatus.COMPLETED.name(), result.status());
        assertEquals("gc-1", result.conversationId(), "the fire log records WHICH discussion the cadence started");
        verify(teamCadenceService).processScheduledFire(schedule.getId(), schedule.getMetadata(), new TeamCadenceService.Creator(null, false));
        // A cadence pull is orchestration, not a conversation turn.
        verifyNoInteractions(conversationService);
    }

    /**
     * The creator's teams decide whether the run may read its team's document
     * library, so each fire hands them over as they are known then.
     */
    @Test
    @Timeout(10)
    void fire_teamCadenceSchedule_handsOverTheCreatorAsKnownNow() throws Exception {
        var schedule = makeTeamCadenceSchedule("sched-cadence-creator");
        schedule.setCreatedBy("alice");
        schedule.setCreatedAt(Instant.now().minusSeconds(3600));
        schedule.setCreatorTeams(List.of("team:engineering", "team:sales"));
        schedule.setCreatorAdmin(true);
        var directory = mock(UserDirectory.class);
        when(directory.isActive()).thenReturn(true);
        when(directory.findForAccessCheck("alice")).thenReturn(Optional.of(new DirectoryUser("alice", "sub", "alice", null, false, "Alice",
                List.of("team:sales", "team:later"), Instant.now(), Instant.now())));
        setField(executor, "userDirectory", directory);
        when(teamCadenceService.processScheduledFire(any(), any(), any()))
                .thenReturn(new TeamCadenceService.CadenceResult("group-1", "cadence-1", "gc-1", 3, null, null));

        executor.fire(schedule, "instance-1", 1);

        verify(teamCadenceService).processScheduledFire(schedule.getId(), schedule.getMetadata(),
                new TeamCadenceService.Creator(List.of("team:sales"), true));
    }

    /**
     * The creator can read what the run opens, so an unreadable directory must not
     * bring back a team they may have left since.
     */
    @Test
    @Timeout(10)
    void fire_teamCadenceSchedule_unreadableDirectory_confirmsNoTeams() throws Exception {
        var schedule = makeTeamCadenceSchedule("sched-cadence-outage");
        schedule.setCreatedBy("alice");
        schedule.setCreatedAt(Instant.now().minusSeconds(3600));
        schedule.setCreatorTeams(List.of("team:engineering"));
        var directory = mock(UserDirectory.class);
        when(directory.isActive()).thenReturn(true);
        when(directory.findForAccessCheck(any())).thenThrow(new IllegalStateException("db down"));
        setField(executor, "userDirectory", directory);
        when(teamCadenceService.processScheduledFire(any(), any(), any()))
                .thenReturn(new TeamCadenceService.CadenceResult("group-1", "cadence-1", "gc-1", 3, null, null));

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 1);

        assertEquals(FireStatus.COMPLETED.name(), result.status(), "the run itself goes on");
        verify(teamCadenceService).processScheduledFire(schedule.getId(), schedule.getMetadata(), TeamCadenceService.Creator.unconfirmed(false));
    }

    @Test
    @Timeout(10)
    void fire_teamCadenceSchedule_skipIsCompleted_failureRetries() throws Exception {
        var skipped = makeTeamCadenceSchedule("sched-cadence-2");
        when(teamCadenceService.processScheduledFire(any(), any(), any()))
                .thenReturn(new TeamCadenceService.CadenceResult("group-1", "cadence-1", null, 0,
                        "No executable backlog tasks", null));
        ScheduleFireLog skip = executor.fire(skipped, "instance-1", 1);
        assertEquals(FireStatus.COMPLETED.name(), skip.status(), "a deliberate skip is a successful fire, not a retryable failure");
        assertEquals("No executable backlog tasks", skip.errorMessage(),
                "the fire history says why the team did nothing, as it does for a skipped conversation fire");

        var failing = makeTeamCadenceSchedule("sched-cadence-3");
        when(teamCadenceService.processScheduledFire(any(), any(), any()))
                .thenReturn(new TeamCadenceService.CadenceResult("group-1", "cadence-1", null, 0, null,
                        "No workspace exists for group group-1"));
        ScheduleFireLog failed = executor.fire(failing, "instance-1", 2);
        assertEquals(FireStatus.FAILED.name(), failed.status(), "a real failure must retry and dead-letter");
        assertTrue(failed.errorMessage().contains("No workspace"), failed.errorMessage());
    }

    /**
     * The fire log is a record of what happened, not a precondition for it. A store
     * that cannot write it must not turn a cadence pull that already ran into a
     * FAILED fire — the poller would then re-fire it, pulling the same backlog
     * tasks into a second discussion. The outcome the caller sees is still the
     * cadence's own.
     */
    @Test
    @Timeout(10)
    void fire_teamCadence_fireLogFailure_doesNotChangeTheOutcome() throws Exception {
        var schedule = makeTeamCadenceSchedule("sched-cadence-4");
        when(teamCadenceService.processScheduledFire(any(), any(), any()))
                .thenReturn(new TeamCadenceService.CadenceResult("group-1", "cadence-1", "gc-9", 2, null, null));
        doThrow(new RuntimeException("db down")).when(scheduleStore).logFire(any());

        ScheduleFireLog result = assertDoesNotThrow(() -> executor.fire(schedule, "instance-1", 1));

        assertEquals(FireStatus.COMPLETED.name(), result.status());
        assertEquals("gc-9", result.conversationId());
        verify(scheduleStore).logFire(any());
    }

    private static ScheduleConfiguration makeDreamSchedule(String id, String userId) {
        var s = new ScheduleConfiguration();
        s.setId(id);
        s.setName("dream-agent-1");
        s.setTriggerType(TriggerType.CRON);
        s.setAgentId("agent-1");
        s.setCronExpression("0 3 * * *");
        s.setEnvironment("production");
        s.setTimeZone("UTC");
        s.setUserId(userId);
        s.setFireStatus(FireStatus.CLAIMED);
        s.setNextFire(Instant.now().minusSeconds(1));
        s.setMetadata(Map.of(
                DreamService.METADATA_TYPE_KEY, DreamService.METADATA_TYPE_CONSOLIDATION));
        return s;
    }

    private static ScheduleConfiguration makeHitlTimeoutSchedule(String id, String conversationId, String policy) {
        var s = new ScheduleConfiguration();
        s.setId(id);
        s.setName("hitl-timeout-" + conversationId);
        s.setAgentId("agent-1");
        s.setEnvironment("production");
        s.setFireStatus(FireStatus.CLAIMED);
        s.setNextFire(Instant.now().minusSeconds(1));
        // The producer (ConversationService.scheduleHitlTimeout) sets exactly these
        // keys.
        s.setMetadata(Map.of(
                "hitlType", "hitl_timeout",
                "policy", policy,
                "surface", "regular",
                "conversationId", conversationId));
        return s;
    }

    // ==================== Self-continuation fires ====================

    @Test
    void fire_continuation_routesToTheHandlerWithTheDesignerInputAndLogsTheFire() throws Exception {
        var handler = mock(ContinuationFireHandler.class);
        setField(executor, "continuationFireHandler", handler);
        var schedule = new ScheduleConfiguration();
        schedule.setId("cont-1");
        schedule.setName(ConversationContinuations.scheduleName("conv-9"));
        schedule.setAgentId("agent-1");
        schedule.setMessage("next phase");
        schedule.setFireStatus(FireStatus.CLAIMED);
        schedule.setNextFire(Instant.now().minusSeconds(1));
        schedule.setMetadata(ConversationContinuations.metadata("conv-9", 4, 10));
        when(handler.fire(any(), any(), any(), eq("next phase"), any()))
                .thenReturn(new ContinuationFireHandler.Result(FireStatus.FAILED.name(), "busy"));

        var log = executor.fire(schedule, "instance-1", 2);

        assertEquals(FireStatus.FAILED.name(), log.status(), "a failed continuation is retried by the poller like any fire");
        assertEquals("conv-9", log.conversationId());
        assertEquals("busy", log.errorMessage());
        verify(scheduleStore).logFire(log);
        // Never the strategy path: no say() from the executor itself.
        verify(conversationService, never()).say(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any());
    }

    @Test
    void fire_continuation_failed_tellsTheConversationOwnerOnTheirEventStream() throws Exception {
        var handler = mock(ContinuationFireHandler.class);
        setField(executor, "continuationFireHandler", handler);
        var publisher = mock(UserEventPublisher.class);
        setField(executor, "userEventPublisher", publisher);
        // The owner comes from the conversation, never from the schedule.
        when(publisher.conversationOwner("conv-9")).thenReturn(new UserEventPublisher.ConversationOwner("owner-1", "agent-1"));
        var schedule = new ScheduleConfiguration();
        schedule.setId("cont-3");
        schedule.setUserId("somebody-else");
        schedule.setName(ConversationContinuations.scheduleName("conv-9"));
        schedule.setMetadata(ConversationContinuations.metadata("conv-9", 2, 10));
        when(handler.fire(any(), any(), any(), any(), any())).thenReturn(new ContinuationFireHandler.Result(FireStatus.FAILED.name(), "busy"));

        executor.fire(schedule, "instance-1", 1);

        var event = ArgumentCaptor.forClass(UserEvent.class);
        var audience = ArgumentCaptor.forClass(UserEventAudience.class);
        verify(publisher).publish(event.capture(), audience.capture());
        assertEquals(UserEvent.KIND_JOB_FAILED, event.getValue().kind());
        assertEquals(UserEvent.JOB_CONTINUATION, event.getValue().jobKind());
        assertEquals("conv-9", event.getValue().conversationId());
        assertEquals("cont-3", event.getValue().scheduleId());
        assertEquals(UserEventAudience.principal("owner-1"), audience.getValue());
    }

    @Test
    void fire_continuation_completed_announcesNothingHere() throws Exception {
        var handler = mock(ContinuationFireHandler.class);
        setField(executor, "continuationFireHandler", handler);
        var publisher = mock(UserEventPublisher.class);
        setField(executor, "userEventPublisher", publisher);
        var schedule = new ScheduleConfiguration();
        schedule.setId("cont-4");
        schedule.setName(ConversationContinuations.scheduleName("conv-9"));
        schedule.setMetadata(ConversationContinuations.metadata("conv-9", 2, 10));
        when(handler.fire(any(), any(), any(), any(), any())).thenReturn(new ContinuationFireHandler.Result(FireStatus.COMPLETED.name(), null));

        executor.fire(schedule, "instance-1", 1);

        // Whether the job goes on is decided when the turn commits (job.finished).
        verify(publisher, never()).publish(any(), any());
    }

    @Test
    void fire_scheduledRun_announcesRunCompleted_butNotWhenTheTurnPausedForAHuman() throws Exception {
        var publisher = mock(UserEventPublisher.class);
        setField(executor, "userEventPublisher", publisher);
        when(publisher.conversationOwner(any())).thenReturn(new UserEventPublisher.ConversationOwner("owner-1", "agent-1"));
        when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-run", null));
        var snapshot = new SimpleConversationMemorySnapshot();
        doAnswer(inv -> {
            ((IConversationService.ConversationResponseHandler) inv.getArgument(8)).onComplete(snapshot);
            return null;
        }).when(conversationService).say(any(), any(), any(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        snapshot.setConversationState(ConversationState.AWAITING_HUMAN);
        assertEquals(FireStatus.COMPLETED.name(), executor.fire(makeCronSchedule("sched-hitl", "new"), "instance-1", 1).status());
        // The run is not over; its approval.pending says so.
        verify(publisher, never()).publish(any(), any());

        snapshot.setConversationState(ConversationState.READY);
        executor.fire(makeCronSchedule("sched-done", "new"), "instance-1", 1);
        var event = ArgumentCaptor.forClass(UserEvent.class);
        verify(publisher).publish(event.capture(), any());
        assertEquals(UserEvent.KIND_JOB_RUN_COMPLETED, event.getValue().kind());
    }

    @Test
    void fire_continuation_parksAnInterruptAcrossTheFireLogWriteAndRestoresIt() throws Exception {
        var handler = mock(ContinuationFireHandler.class);
        setField(executor, "continuationFireHandler", handler);
        var schedule = new ScheduleConfiguration();
        schedule.setId("cont-2");
        schedule.setName(ConversationContinuations.scheduleName("conv-9"));
        schedule.setAgentId("agent-1");
        schedule.setMessage("next phase");
        schedule.setFireStatus(FireStatus.CLAIMED);
        schedule.setNextFire(Instant.now().minusSeconds(1));
        schedule.setMetadata(ConversationContinuations.metadata("conv-9", 1, 10));
        // The handler caught an InterruptedException and re-asserted the flag.
        when(handler.fire(any(), any(), any(), any(), any())).thenAnswer(inv -> {
            Thread.currentThread().interrupt();
            return new ContinuationFireHandler.Result(FireStatus.FAILED.name(), "interrupted");
        });
        var flagDuringLog = new AtomicBoolean(true);
        doAnswer(inv -> {
            flagDuringLog.set(Thread.currentThread().isInterrupted());
            return null;
        }).when(scheduleStore).logFire(any());

        try {
            executor.fire(schedule, "instance-1", 1);

            assertFalse(flagDuringLog.get(), "the fire log is written with the interrupt parked");
            assertTrue(Thread.currentThread().isInterrupted(), "and the interrupt is restored afterwards");
        } finally {
            Thread.interrupted();
        }
    }

    // ==================== RAG ingestion fires ====================

    @Test
    void fire_ragIngestion_runsTheSourceAndRecordsTheRun() throws Exception {
        var schedule = makeIngestionSchedule("rag-1", "kb-1", 2, "src-1");
        when(ragSourceIngestionService.processScheduledFire(eq("kb-1"), eq(2), eq("src-1"), any()))
                .thenReturn(new IngestionPipeline.IngestionReport(null, "src-1",
                        IngestionPipeline.IngestionReport.Outcome.COMPLETED, 3, 2, 1, 0, 0, 5, 5, 0.0,
                        false, false, null, Duration.ZERO, null));

        var log = executor.fire(schedule, "instance-1", 1);

        assertEquals(FireStatus.COMPLETED.name(), log.status());
        verify(ragSourceIngestionService).processScheduledFire(eq("kb-1"), eq(2), eq("src-1"), any());
    }

    @Test
    void fire_ragIngestionContinuation_drainsInsteadOfListing() throws Exception {
        var schedule = makeIngestionSchedule("rag-cont", "kb-1", 1, "src-1");
        schedule.setName(RagIngestionSchedules.continuationName("kb-1", "src-1"));
        schedule.setMetadata(RagIngestionSchedules.continuationMetadata("kb-1", "src-1"));
        when(ragSourceIngestionService.processContinuationFire(eq("kb-1"), eq("src-1"), any()))
                .thenReturn(new IngestionPipeline.IngestionReport("run-9", "src-1",
                        IngestionPipeline.IngestionReport.Outcome.STARTED, 0, 0, 0, 0, 0, 0, 0, 0.0,
                        false, false, null, Duration.ZERO, "Run run-9 started"));

        var log = executor.fire(schedule, "instance-1", 1);

        assertEquals(FireStatus.COMPLETED.name(), log.status());
        verify(ragSourceIngestionService).processContinuationFire(eq("kb-1"), eq("src-1"), any());
        verify(ragSourceIngestionService, never()).processScheduledFire(any(), any(), any(), any());
    }

    @Test
    void fire_ragIngestionContinuation_underTheCronsNameIsRefused() throws Exception {
        // Continuation metadata on a row named like the cron: not written by the
        // pipeline, so it is refused rather than drained.
        var schedule = makeIngestionSchedule("rag-forged", "kb-1", 1, "src-1");
        schedule.setMetadata(RagIngestionSchedules.continuationMetadata("kb-1", "src-1"));

        var log = executor.fire(schedule, "instance-1", 1);

        assertEquals(FireStatus.FAILED.name(), log.status());
        verify(ragSourceIngestionService, never()).processContinuationFire(any(), any(), any());
    }

    @Test
    void fire_ragIngestion_aStartedRunIsACompletedFire() throws Exception {
        // The fire starts the run on its own worker and returns, so the lease can
        // never cancel a crawl. What the run then does is in the source's run history.
        var schedule = makeIngestionSchedule("rag-4", "kb-1", 1, "src-1");
        when(ragSourceIngestionService.processScheduledFire(any(), any(), any(), any()))
                .thenReturn(new IngestionPipeline.IngestionReport("run-7", "src-1",
                        IngestionPipeline.IngestionReport.Outcome.STARTED, 0, 0, 0, 0, 0, 0, 0, 0.0,
                        false, false, null, Duration.ZERO, "Run run-7 started"));

        var log = executor.fire(schedule, "instance-1", 1);

        assertEquals(FireStatus.COMPLETED.name(), log.status());
        assertNull(log.errorMessage());
        verify(scheduleStore).logFire(any());
    }

    @Test
    void fire_ragIngestion_aRunThatFailsLaterIsLoggedAsAFailedFire() throws Exception {
        // The fire returns once the run has started, so a crawl that failed every
        // night read as a COMPLETED fire with nothing in the fire log to say so.
        var schedule = makeIngestionSchedule("rag-5", "kb-1", 1, "src-1");
        when(ragSourceIngestionService.processScheduledFire(any(), any(), any(), any())).thenAnswer(invocation -> {
            Consumer<IngestionPipeline.IngestionReport> onFinished = invocation.getArgument(3);
            onFinished.accept(new IngestionPipeline.IngestionReport("run-8", "src-1",
                    IngestionPipeline.IngestionReport.Outcome.FAILED, 0, 0, 0, 0, 0, 0, 0, 0.0,
                    false, false, null, Duration.ZERO, "site unreachable"));
            return new IngestionPipeline.IngestionReport("run-8", "src-1",
                    IngestionPipeline.IngestionReport.Outcome.STARTED, 0, 0, 0, 0, 0, 0, 0, 0.0,
                    false, false, null, Duration.ZERO, "Run run-8 started");
        });

        executor.fire(schedule, "instance-1", 1);

        var logged = ArgumentCaptor.forClass(ScheduleFireLog.class);
        verify(scheduleStore, times(2)).logFire(logged.capture());
        var failed = logged.getAllValues().stream()
                .filter(log -> FireStatus.FAILED.name().equals(log.status())).findFirst().orElseThrow();
        assertTrue(failed.errorMessage().contains("site unreachable"), failed.errorMessage());
    }

    @Test
    void fire_ragIngestion_aThrottledRunIsNotLoggedAsAFailedFire() throws Exception {
        // The provider's quota stopped the run; nothing about the schedule failed.
        var schedule = makeIngestionSchedule("rag-6", "kb-1", 1, "src-1");
        when(ragSourceIngestionService.processScheduledFire(any(), any(), any(), any())).thenAnswer(invocation -> {
            Consumer<IngestionPipeline.IngestionReport> onFinished = invocation.getArgument(3);
            onFinished.accept(new IngestionPipeline.IngestionReport("run-9", "src-1",
                    IngestionPipeline.IngestionReport.Outcome.THROTTLED, 3, 2, 0, 0, 0, 0, 8, 0.0,
                    false, true, null, Duration.ZERO, null));
            return new IngestionPipeline.IngestionReport("run-9", "src-1",
                    IngestionPipeline.IngestionReport.Outcome.STARTED, 0, 0, 0, 0, 0, 0, 0, 0.0,
                    false, false, null, Duration.ZERO, "Run run-9 started");
        });

        executor.fire(schedule, "instance-1", 1);

        var logged = ArgumentCaptor.forClass(ScheduleFireLog.class);
        verify(scheduleStore, times(1)).logFire(logged.capture());
        assertEquals(FireStatus.COMPLETED.name(), logged.getValue().status());
    }

    @Test
    void fire_ragIngestion_heldBackByTheThrottleGateIsACompletedFireThatSaysWhy() throws Exception {
        // No run started: the last one was throttled and the provider is not taking
        // calls yet. Not a failure, but the fire log has to say why nothing ran.
        var schedule = makeIngestionSchedule("rag-7", "kb-1", 1, "src-1");
        var until = Instant.parse("2026-11-22T08:00:00Z");
        when(ragSourceIngestionService.processScheduledFire(any(), any(), any(), any()))
                .thenReturn(IngestionPipeline.IngestionReport.heldBackByThrottle("src-1", until));

        executor.fire(schedule, "instance-1", 1);

        var logged = ArgumentCaptor.forClass(ScheduleFireLog.class);
        verify(scheduleStore, times(1)).logFire(logged.capture());
        assertEquals(FireStatus.COMPLETED.name(), logged.getValue().status());
        assertTrue(logged.getValue().errorMessage().contains("2026-11-22T08:00:00Z"),
                logged.getValue().errorMessage());
    }

    @Test
    void fire_ragIngestion_alreadyRunningIsNotAFailure() throws Exception {
        // A run can outlast the interval between fires, so the next fire legitimately
        // finds it still going. Calling that FAILED increments failCount on every fire
        // and dead-letters the schedule in days.
        var schedule = makeIngestionSchedule("rag-2", "kb-1", 1, "src-1");
        when(ragSourceIngestionService.processScheduledFire(any(), any(), any(), any()))
                .thenReturn(new IngestionPipeline.IngestionReport(null, "src-1",
                        IngestionPipeline.IngestionReport.Outcome.ALREADY_RUNNING, 0, 0, 0, 0, 0, 0, 0, 0.0,
                        false, false, null, Duration.ZERO, "A run is already in flight for this source"));

        var log = executor.fire(schedule, "instance-1", 1);

        assertEquals(FireStatus.COMPLETED.name(), log.status());
    }

    @Test
    void fire_ragIngestion_refusesAScheduleWhoseNameDoesNotMatchItsMetadata() throws Exception {
        // A schedule naming one knowledge base under a name minted for another was
        // never written by syncSchedules. The fire runs with no caller and no access
        // check of its own, so crawling on the strength of client-supplied metadata
        // is how the EDIT gate on the REST route gets bypassed.
        var schedule = makeIngestionSchedule("rag-3", "victim-kb", 1, "src-1");
        schedule.setName(RagIngestionSchedules.scheduleName("my-own-kb", "src-1"));

        var log = executor.fire(schedule, "instance-1", 1);

        assertEquals(FireStatus.FAILED.name(), log.status());
        assertNotNull(log.errorMessage());
        verify(ragSourceIngestionService, never()).processScheduledFire(any(), any(), any(), any());
    }

    @Nested
    class EmailPoll {

        private EmailMailboxPoller poller;

        @BeforeEach
        void wirePoller() {
            poller = mock(EmailMailboxPoller.class);
            setField(executor, "emailMailboxPoller", poller);
        }

        private ScheduleConfiguration pollSchedule(String name, String integrationId) {
            var schedule = new ScheduleConfiguration();
            schedule.setId("poll-1");
            schedule.setName(name);
            schedule.setTriggerType(TriggerType.HEARTBEAT);
            schedule.setHeartbeatIntervalSeconds(60L);
            schedule.setMetadata(EmailPollSchedules.metadata(integrationId));
            return schedule;
        }

        @Test
        void pollsTheMailboxAndNeverRunsAConversation() throws Exception {
            when(poller.poll("int-1")).thenReturn(new EmailMailboxPoller.PollReport(false, "1 processed"));

            var log = executor.fire(pollSchedule("email-poll:int-1", "int-1"), "node-1", 1);

            assertEquals(ScheduleConfiguration.FireStatus.COMPLETED.name(), log.status());
            verify(poller).poll("int-1");
            verify(conversationService, never()).startConversation(any(), any(), any(), any());
        }

        @Test
        void aMailServerOutageIsRecordedButNotAFailedFire() {
            when(poller.poll("int-1")).thenReturn(new EmailMailboxPoller.PollReport(true, "CONNECTION: refused"));

            var log = executor.fire(pollSchedule("email-poll:int-1", "int-1"), "node-1", 1);

            assertEquals(ScheduleConfiguration.FireStatus.COMPLETED.name(), log.status(), "the poller backs off itself; no dead-lettering");
            assertEquals("CONNECTION: refused", log.errorMessage());
        }

        @Test
        void aRowWhoseNameDoesNotMatchItsIntegrationIsRefused() {
            var log = executor.fire(pollSchedule("email-poll:my-integration", "victim-integration"), "node-1", 1);

            assertEquals(ScheduleConfiguration.FireStatus.FAILED.name(), log.status());
            verify(poller, never()).poll(anyString());
        }
    }

    @Nested
    class WatchPoll {

        private WatchPoller poller;

        @BeforeEach
        void wirePoller() {
            poller = mock(WatchPoller.class);
            setField(executor, "watchPoller", poller);
        }

        private ScheduleConfiguration pollSchedule(String name, String integrationId) {
            var schedule = new ScheduleConfiguration();
            schedule.setId("watch-1");
            schedule.setName(name);
            schedule.setTriggerType(TriggerType.HEARTBEAT);
            schedule.setHeartbeatIntervalSeconds(900L);
            schedule.setMetadata(WatchPollSchedules.metadata(integrationId));
            return schedule;
        }

        @Test
        void aSourceOutageIsRecordedButNotAFailedFire() throws Exception {
            when(poller.poll("int-1")).thenReturn(new WatchPoller.PollReport(true, "1 source(s) polled, 1 failed"));

            var log = executor.fire(pollSchedule("watch-poll:int-1", "int-1"), "node-1", 1);

            assertEquals(ScheduleConfiguration.FireStatus.COMPLETED.name(), log.status());
            assertEquals("1 source(s) polled, 1 failed", log.errorMessage());
            verify(conversationService, never()).startConversation(any(), any(), any(), any());
        }

        @Test
        void aRowWhoseNameDoesNotMatchItsIntegrationIsRefused() {
            var log = executor.fire(pollSchedule("watch-poll:my-watch", "victim-watch"), "node-1", 1);

            assertEquals(ScheduleConfiguration.FireStatus.FAILED.name(), log.status());
            verify(poller, never()).poll(anyString());
        }
    }

    private static ScheduleConfiguration makeIngestionSchedule(String id, String ragConfigId, int version,
                                                               String sourceId) {
        var s = new ScheduleConfiguration();
        s.setId(id);
        s.setName(RagIngestionSchedules.scheduleName(ragConfigId, sourceId));
        s.setTriggerType(TriggerType.CRON);
        s.setCronExpression("0 2 * * *");
        s.setEnvironment("production");
        s.setTimeZone("UTC");
        s.setUserId("system:scheduler");
        s.setFireStatus(FireStatus.CLAIMED);
        s.setNextFire(Instant.now().minusSeconds(60));
        s.setMetadata(RagIngestionSchedules.metadata(ragConfigId, version, sourceId));
        return s;
    }

    /** Shaped like the schedule FollowUpTools writes for target 'conversation'. */
    private static ScheduleConfiguration makeCheckBack(String id, String bookedConversationId) {
        var s = makeCronSchedule(id, "persistent");
        s.setUserId("user-1");
        s.setPersistentConversationId(bookedConversationId);
        s.setMetadata(new LinkedHashMap<>(Map.of("followupType", "agent_followup", "bookedByAgentId", "agent-1", "conversationId",
                bookedConversationId)));
        return s;
    }

    @Test
    void endPersistentConversation_neverEndsTheConversationACheckBackWasBookedInto() throws Exception {
        storedConversation("user-chat", ConversationState.READY, 3);
        when(conversationService.endInTurnOrder(any(), any())).thenReturn(CompletableFuture.completedFuture(true));

        assertFalse(executor.endPersistentConversation(makeCheckBack("cb-1", "user-chat")));

        verify(conversationService, never()).endInTurnOrder(any(), any());
        verify(conversationService, never()).endConversation(any(), any());
    }

    @Test
    void endPersistentConversation_checkBackMarkerWithoutBookedConversation_endsTheScheduleOwnConversation() throws Exception {
        // No booked conversation recorded: nothing proves the conversation is
        // borrowed, so it is the one the schedule's own fire created, and it ends.
        // (The marker alone used to count as proof; a schedule writer could supply it.)
        storedConversation("fire-created", ConversationState.READY, 3);
        when(conversationService.endInTurnOrder(eq("fire-created"), any())).thenReturn(CompletableFuture.completedFuture(true));
        var checkBack = makeCheckBack("cb-2", "fire-created");
        checkBack.getMetadata().remove("conversationId");

        assertTrue(executor.endPersistentConversation(checkBack));
    }

    @Test
    void endPersistentConversation_endsAConversationTheCheckBacksFirePathCreated() throws Exception {
        // A rollover moved the check-back to a conversation the fire path created.
        storedConversation("fire-created", ConversationState.READY, 3);
        when(conversationService.endInTurnOrder(eq("fire-created"), any())).thenReturn(CompletableFuture.completedFuture(true));
        var checkBack = makeCheckBack("cb-3", "user-chat");
        checkBack.setPersistentConversationId("fire-created");

        assertTrue(executor.endPersistentConversation(checkBack));
    }

    @Test
    void endPersistentConversation_endsTheConversationOfAnAgentTargetCheckBackSwitchedToPersistent() throws Exception {
        // Booked with target 'agent': no booked conversation, so the one it points at
        // was created by its own fire after an edit switched it to persistent.
        storedConversation("fire-created", ConversationState.READY, 3);
        when(conversationService.endInTurnOrder(eq("fire-created"), any())).thenReturn(CompletableFuture.completedFuture(true));
        var checkBack = makeCheckBack("cb-4", "fire-created");
        checkBack.getMetadata().remove("conversationId");
        checkBack.getMetadata().put("followupTarget", "agent");

        assertTrue(executor.endPersistentConversation(checkBack));
    }

    @Test
    void endPersistentConversation_checkBackRelabelledAsAgentTarget_stillSparesItsBookedConversation() throws Exception {
        // An agent-target label next to a recorded booked conversation is not a
        // genuine agent booking: the conversation it points at is the user's.
        storedConversation("user-chat", ConversationState.READY, 3);
        when(conversationService.endInTurnOrder(any(), any())).thenReturn(CompletableFuture.completedFuture(true));
        var checkBack = makeCheckBack("cb-5", "user-chat");
        checkBack.getMetadata().put("followupTarget", "agent");

        assertFalse(executor.endPersistentConversation(checkBack));

        verify(conversationService, never()).endInTurnOrder(any(), any());
    }

    private static ScheduleConfiguration makeCronSchedule(String id, String strategy) {
        var s = new ScheduleConfiguration();
        s.setId(id);
        s.setName("Test Schedule");
        s.setTriggerType(TriggerType.CRON);
        s.setAgentId("agent-1");
        s.setCronExpression("0 9 * * *");
        s.setMessage("Good morning");
        s.setEnvironment("production");
        s.setTimeZone("UTC");
        s.setUserId("system:scheduler");
        s.setConversationStrategy(strategy);
        s.setFireStatus(FireStatus.CLAIMED);
        s.setNextFire(Instant.now().minusSeconds(60));
        return s;
    }

    private static ScheduleConfiguration makeHeartbeatSchedule(String id, String strategy) {
        var s = new ScheduleConfiguration();
        s.setId(id);
        s.setName("Test Heartbeat");
        s.setTriggerType(TriggerType.HEARTBEAT);
        s.setAgentId("agent-1");
        s.setHeartbeatIntervalSeconds(300L);
        s.setMessage("check");
        s.setEnvironment("production");
        s.setTimeZone("UTC");
        s.setUserId("system:scheduler");
        s.setConversationStrategy(strategy);
        s.setFireStatus(FireStatus.CLAIMED);
        s.setNextFire(Instant.now().minusSeconds(60));
        return s;
    }

    /**
     * maxCostPerFire was accepted, stored and shown, but never reached the turn, so
     * it capped nothing. The fire now hands its turn the allowance, which the LLM
     * spend gate and the tool loop enforce (see LlmSpendGateTest).
     */
    @Test
    void fire_maxCostPerFire_reachesTheTurn() throws Exception {
        var schedule = makeCronSchedule("sched-cap", "new");
        schedule.setMaxCostPerFire(0.5);
        when(conversationService.startConversation(any(), eq("agent-1"), eq("system:scheduler"), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-cap", null));
        sayCompletes("conv-cap");

        executor.fire(schedule, "instance-1", 1);

        ArgumentCaptor<InputData> input = ArgumentCaptor.forClass(InputData.class);
        verify(conversationService).say(any(), any(), eq("conv-cap"), anyBoolean(), anyBoolean(), any(), input.capture(), anyBoolean(),
                any());
        var allowance = input.getValue().getContext().get(ScheduleConfiguration.CONTEXT_MAX_COST_PER_FIRE);
        assertNotNull(allowance, "the per-fire ceiling must travel with the scheduled input");
        assertEquals(0.5, ((Number) allowance.getValue()).doubleValue(), 1e-9);
    }

    private static void setField(Object target, String fieldName, Object value) {
        try {
            var field = target.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            field.set(target, value);
        } catch (Exception e) {
            throw new RuntimeException("Cannot set field " + fieldName, e);
        }
    }

    private static ScheduleConfiguration makeLessonConsolidationSchedule(String id) {
        var s = makeTeamCadenceSchedule(id);
        s.setName("lesson-consolidation-group-1");
        s.setMetadata(Map.of(
                LessonConsolidationService.METADATA_TYPE_KEY, LessonConsolidationService.METADATA_TYPE_CONSOLIDATION,
                LessonConsolidationService.METADATA_GROUP_ID_KEY, "group-1"));
        return s;
    }

    private static LessonConsolidationService.Result lessonResult(LessonConsolidationService.Status status, String message) {
        return new LessonConsolidationService.Result("group-1", "run-1", status, message, false, 8, 2, 0.01, List.of());
    }

    @Test
    @Timeout(10)
    void fire_lessonConsolidationSchedule_dispatchesToTheConsolidationService() throws Exception {
        var consolidation = mock(LessonConsolidationService.class);
        setField(executor, "lessonConsolidationService", consolidation);
        var schedule = makeLessonConsolidationSchedule("sched-lessons-1");
        when(consolidation.processScheduledFire(any())).thenReturn(lessonResult(LessonConsolidationService.Status.COMPLETED, "Applied 1 of 1"));

        ScheduleFireLog result = executor.fire(schedule, "instance-1", 1);

        assertEquals(FireStatus.COMPLETED.name(), result.status());
        verify(consolidation).processScheduledFire(schedule.getMetadata());
        // A maintenance job over a team's lessons is not a conversation turn.
        verifyNoInteractions(conversationService);
        verifyNoInteractions(teamCadenceService);
    }

    @Test
    @Timeout(10)
    void fire_lessonConsolidationSchedule_skipIsCompleted_failureRetries() throws Exception {
        var consolidation = mock(LessonConsolidationService.class);
        setField(executor, "lessonConsolidationService", consolidation);
        when(consolidation.processScheduledFire(any())).thenReturn(lessonResult(LessonConsolidationService.Status.SKIPPED, "too few lessons"));
        assertEquals(FireStatus.COMPLETED.name(), executor.fire(makeLessonConsolidationSchedule("sched-lessons-2"), "instance-1", 1).status(),
                "a deliberate skip is a successful fire, not a retryable failure");

        when(consolidation.processScheduledFire(any())).thenReturn(lessonResult(LessonConsolidationService.Status.FAILED, "no model configured"));
        ScheduleFireLog failed = executor.fire(makeLessonConsolidationSchedule("sched-lessons-3"), "instance-1", 2);
        assertEquals(FireStatus.FAILED.name(), failed.status(), "a real failure must retry and dead-letter");
        assertTrue(failed.errorMessage().contains("no model configured"), failed.errorMessage());
    }

}
