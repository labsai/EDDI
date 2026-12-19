/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.groups.IGroupConversationStore;
import ai.labs.eddi.configs.hitl.HitlTimeoutPolicy;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.api.IGroupConversationService;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.caching.ICache;
import ai.labs.eddi.engine.caching.ICacheFactory;
import ai.labs.eddi.engine.gdpr.GdprComplianceService;
import ai.labs.eddi.engine.hitl.HitlCrashRecoveryObserver;
import ai.labs.eddi.engine.hitl.HitlSchedules;
import ai.labs.eddi.engine.lifecycle.IConversation;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision.HitlVerdict;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ConversationStepSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ResultSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.WorkflowRunSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.engine.runtime.IAgent;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.runtime.IConversationCoordinator;
import ai.labs.eddi.engine.runtime.IConversationSetup;
import ai.labs.eddi.engine.runtime.IRuntime;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * rt681 hitl F1: an approval timeout that fires while the node starts. The
 * schedule poller fires the overdue row concurrently with the startup crash
 * recovery; the timeout's resume claims the pause (AWAITING_HUMAN ->
 * IN_PROGRESS) and then waits for its agent to deploy. The recovery used to
 * take that IN_PROGRESS for a crashed resume and restore the pause from under
 * it; the resume then deleted the pause's only timeout row, lost its
 * compare-and-store, and the pause waited with no timeout until the next
 * restart.
 */
class ConversationHitlResumeRestartRaceTest {

    private static final Environment ENV = Environment.production;
    private static final String AGENT_ID = "agent-race";
    private static final int AGENT_VERSION = 1;
    private static final String CONVERSATION_ID = "conv-race-1";
    private static final Instant PAUSED_AT = Instant.now().minus(1, ChronoUnit.MINUTES);

    @Mock
    private IAgentFactory agentFactory;
    @Mock
    private IConversationMemoryStore conversationMemoryStore;
    @Mock
    private IConversationDescriptorStore conversationDescriptorStore;
    @Mock
    private IUserMemoryStore userMemoryStore;
    @Mock
    private IConversationCoordinator conversationCoordinator;
    @Mock
    private IConversationSetup conversationSetup;
    @Mock
    private ICacheFactory cacheFactory;
    @Mock
    private IRuntime runtime;
    @Mock
    private IContextLogger contextLogger;
    @Mock
    private AuditLedgerService auditLedgerService;
    @Mock
    private GdprComplianceService gdprComplianceService;
    @Mock
    private TenantQuotaService tenantQuotaService;
    @Mock
    private IScheduleStore scheduleStore;
    @Mock
    private IAgentStore agentStore;
    @Mock
    private IJsonSerialization jsonSerialization;
    @Mock
    private ICache<String, ConversationState> conversationStateCache;
    @Mock
    private IGroupConversationStore groupConversationStore;
    @Mock
    private IGroupConversationService groupConversationService;

    private ConversationService conversationService;
    private HitlCrashRecoveryObserver recovery;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        MockitoAnnotations.openMocks(this);
        doReturn(conversationStateCache).when(cacheFactory).getCache("conversationState", ConversationService.CONVERSATION_STATE_CACHE_TTL);
        conversationService = new ConversationService(agentFactory, conversationMemoryStore, conversationDescriptorStore, userMemoryStore,
                conversationCoordinator, conversationSetup, cacheFactory, runtime, contextLogger, auditLedgerService, gdprComplianceService,
                tenantQuotaService, scheduleStore, agentStore, jsonSerialization, new SimpleMeterRegistry(),
                ConversationServiceTestFixtures.hitlResumeEvent(), new CallerIdentityContext(null, null), 30);
        recovery = new HitlCrashRecoveryObserver(conversationMemoryStore, groupConversationStore, scheduleStore, conversationService,
                groupConversationService, true, true, Optional.empty());
        // The discarded-resume re-arm goes through the recovery's own re-arm
        // (rearmSchedule).
        Instance<HitlCrashRecoveryObserver> recoveryInstance = mock(Instance.class);
        when(recoveryInstance.isResolvable()).thenReturn(true);
        when(recoveryInstance.get()).thenReturn(recovery);
        conversationService.hitlCrashRecoveryObserver = recoveryInstance;
        lenient().when(scheduleStore.createSchedule(any())).thenReturn("rearmed-row");

        doReturn(ConversationState.AWAITING_HUMAN).when(conversationMemoryStore).getConversationState(CONVERSATION_ID);
        lenient().when(conversationMemoryStore.findPendingApprovalSummaries(anyInt())).thenReturn(List.of());
        lenient().when(conversationMemoryStore.findConversationIdsByState(ConversationState.IN_PROGRESS)).thenReturn(List.of(CONVERSATION_ID));
        lenient().when(groupConversationStore.findByState(any(), any(), anyInt())).thenReturn(List.of());
        lenient().when(runtime.submitCallable(any(Callable.class), any(IRuntime.IFinishedExecution.class), any())).thenAnswer(invocation -> {
            Callable<Object> callable = invocation.getArgument(0);
            IRuntime.IFinishedExecution<Object> listener = invocation.getArgument(1);
            try {
                Object result = callable.call();
                listener.onComplete(result);
                return CompletableFuture.completedFuture(result);
            } catch (Exception e) {
                listener.onFailure(e);
                return CompletableFuture.failedFuture(e);
            }
        });
        lenient().when(conversationMemoryStore.storeConversationMemorySnapshotIfState(any(), any())).thenReturn(true);
    }

    @Test
    @DisplayName("the startup recovery leaves a timeout's resume alone while it claims the pause and while it waits for its agent")
    void recoveryDuringALiveResumeRestoresNothing() throws Exception {
        // The interleaving of the log: the claim, the recovery pass (during the
        // snapshot load right after the claim, and again while the agent deploys), then
        // the resumed turn. The recovery pass runs on its own thread in production.
        var claimed = new AtomicBoolean();
        var inRecovery = new AtomicBoolean();
        Runnable recoveryPass = () -> {
            // Once the pause is claimed, and not re-entered from the pass's own reads.
            if (claimed.get() && inRecovery.compareAndSet(false, true)) {
                try {
                    recovery.runClusterRecovery(id -> true);
                } finally {
                    inRecovery.set(false);
                }
            }
        };
        doAnswer(inv -> {
            claimed.set(true);
            return true;
        }).when(conversationMemoryStore).compareAndSetState(CONVERSATION_ID, ConversationState.AWAITING_HUMAN, ConversationState.IN_PROGRESS);
        doAnswer(inv -> {
            boolean afterClaim = claimed.get();
            recoveryPass.run();
            return pausedSnapshot(afterClaim ? ConversationState.IN_PROGRESS : ConversationState.AWAITING_HUMAN, PAUSED_AT);
        }).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
        IAgent agent = mock(IAgent.class);
        IConversation conversation = mock(IConversation.class);
        doAnswer(inv -> {
            recoveryPass.run();
            return agent;
        }).when(agentFactory).getAgent(ENV, AGENT_ID, AGENT_VERSION);
        var memoryRef = new AtomicReference<IConversationMemory>();
        doAnswer(inv -> {
            memoryRef.set(inv.getArgument(0));
            return conversation;
        }).when(agent).continueConversation(any(IConversationMemory.class), any(), any());
        doAnswer(inv -> {
            memoryRef.get().setConversationState(ConversationState.READY);
            return null;
        }).when(conversation).resume(any(HitlDecision.class));

        conversationService.resumeConversation(CONVERSATION_ID, timeoutDecision(), null);
        runSubmittedResume();

        verify(conversationMemoryStore, never()).compareAndSetState(eq(CONVERSATION_ID), eq(ConversationState.IN_PROGRESS), any());
        verify(conversationMemoryStore).storeConversationMemorySnapshotIfState(any(), eq(ConversationState.IN_PROGRESS));
        assertFalse(conversationService.mayHaveLiveTurn(CONVERSATION_ID), "the claim mark is gone once the resume has finished");
    }

    @Test
    @DisplayName("a refused claim is never marked: a conversation that really is stuck stays visible to the recovery")
    void refusedClaimLeavesNoMark() throws Exception {
        doAnswer(inv -> {
            assertFalse(conversationService.mayHaveLiveTurn(CONVERSATION_ID), "not marked while the claim is undecided");
            return false;
        }).when(conversationMemoryStore).compareAndSetState(CONVERSATION_ID, ConversationState.AWAITING_HUMAN, ConversationState.IN_PROGRESS);

        assertThrows(IllegalStateException.class, () -> conversationService.resumeConversation(CONVERSATION_ID, timeoutDecision(), null));

        assertFalse(conversationService.mayHaveLiveTurn(CONVERSATION_ID));
    }

    @Test
    @DisplayName("an Error after a successful claim does not leave the mark behind")
    void errorAfterTheClaimLeavesNoMark() throws Exception {
        doReturn(true).when(conversationMemoryStore).compareAndSetState(CONVERSATION_ID, ConversationState.AWAITING_HUMAN,
                ConversationState.IN_PROGRESS);
        doThrow(new StackOverflowError("decoding a deeply nested snapshot")).when(conversationMemoryStore)
                .loadConversationMemorySnapshot(CONVERSATION_ID);
        var decision = new HitlDecision();
        decision.setVerdict(HitlVerdict.REJECTED);
        decision.setDecidedBy("system:timeout");

        assertThrows(StackOverflowError.class, () -> conversationService.resumeConversation(CONVERSATION_ID, decision, null));

        assertFalse(conversationService.mayHaveLiveTurn(CONVERSATION_ID), "a mark left behind would hide the conversation until a restart");
    }

    @Test
    @DisplayName("a discarded resume whose pause was restored meanwhile re-arms that pause's timeout from the stored bookmark")
    void discardedResumeRearmsTheRestoredPause() throws Exception {
        resumeWhoseWriteIsRefused(pausedSnapshot(ConversationState.AWAITING_HUMAN, PAUSED_AT), List.of());

        ArgumentCaptor<ScheduleConfiguration> schedule = ArgumentCaptor.forClass(ScheduleConfiguration.class);
        verify(scheduleStore).createSchedule(schedule.capture());
        assertEquals("hitl-timeout-" + CONVERSATION_ID, schedule.getValue().getName());
        assertEquals(AGENT_ID, schedule.getValue().getAgentId());
        assertEquals("AUTO_REJECT", schedule.getValue().getMetadata().get("policy"));
        assertEquals(HitlDecision.pauseIdOf(PAUSED_AT), schedule.getValue().getMetadata().get("pauseId"));
        // Overdue: the re-armed row is due after the grace, not in the past.
        assertTrue(schedule.getValue().getNextFire().isAfter(Instant.now()));
    }

    @Test
    @DisplayName("a discarded resume re-arms nothing when the pause still has a row that can fire")
    void discardedResumeKeepsAnArmedRow() throws Exception {
        resumeWhoseWriteIsRefused(pausedSnapshot(ConversationState.AWAITING_HUMAN, PAUSED_AT), List.of(row(true)));

        verify(scheduleStore, never()).createSchedule(any());
    }

    @Test
    @DisplayName("a discarded resume gives no enabled twin to a timeout row a person disabled")
    void discardedResumeKeepsAHandDisabledRow() throws Exception {
        resumeWhoseWriteIsRefused(pausedSnapshot(ConversationState.AWAITING_HUMAN, PAUSED_AT), List.of(row(false)));

        verify(scheduleStore, never()).createSchedule(any());
    }

    private static ScheduleConfiguration row(boolean enabled) {
        var row = new ScheduleConfiguration();
        row.setId("row-1");
        row.setName("hitl-timeout-" + CONVERSATION_ID);
        row.setAgentId(AGENT_ID);
        row.setEnabled(enabled);
        row.setNextFire(Instant.now().plusSeconds(60));
        row.setMetadata(HitlSchedules.timeoutMetadata("AUTO_REJECT", HitlSchedules.SURFACE_REGULAR, CONVERSATION_ID,
                HitlDecision.pauseIdOf(PAUSED_AT)));
        return row;
    }

    @Test
    @DisplayName("a discarded resume re-arms nothing after an end won")
    void discardedResumeAfterAnEnd() throws Exception {
        resumeWhoseWriteIsRefused(pausedSnapshot(ConversationState.ENDED, PAUSED_AT), List.of());

        verify(scheduleStore, never()).createSchedule(any());
    }

    @Test
    @DisplayName("a discarded resume re-arms nothing for a newer pause, which armed its own timeout")
    void discardedResumeAfterANewerPause() throws Exception {
        resumeWhoseWriteIsRefused(pausedSnapshot(ConversationState.AWAITING_HUMAN, PAUSED_AT.plusSeconds(30)), List.of());

        verify(scheduleStore, never()).createSchedule(any());
    }

    private void resumeWhoseWriteIsRefused(ConversationMemorySnapshot storedAfterwards, List<ScheduleConfiguration> storedRows) throws Exception {
        doReturn(true).when(conversationMemoryStore).compareAndSetState(CONVERSATION_ID, ConversationState.AWAITING_HUMAN,
                ConversationState.IN_PROGRESS);
        doReturn(pausedSnapshot(ConversationState.AWAITING_HUMAN, PAUSED_AT), pausedSnapshot(ConversationState.IN_PROGRESS, PAUSED_AT),
                storedAfterwards).when(conversationMemoryStore)
                .loadConversationMemorySnapshot(CONVERSATION_ID);
        when(conversationMemoryStore.storeConversationMemorySnapshotIfState(any(), any())).thenReturn(false);
        when(scheduleStore.readSchedulesByName(eq("hitl-timeout-" + CONVERSATION_ID), anyInt())).thenReturn(storedRows);
        IAgent agent = mock(IAgent.class);
        IConversation conversation = mock(IConversation.class);
        doReturn(agent).when(agentFactory).getAgent(ENV, AGENT_ID, AGENT_VERSION);
        var memoryRef = new AtomicReference<IConversationMemory>();
        doAnswer(inv -> {
            memoryRef.set(inv.getArgument(0));
            return conversation;
        }).when(agent).continueConversation(any(IConversationMemory.class), any(), any());
        doAnswer(inv -> {
            memoryRef.get().setConversationState(ConversationState.READY);
            return null;
        }).when(conversation).resume(any(HitlDecision.class));

        conversationService.resumeConversation(CONVERSATION_ID, timeoutDecision(), null);
        verify(scheduleStore).deleteSchedulesByName("hitl-timeout-" + CONVERSATION_ID);
        runSubmittedResume();
    }

    @SuppressWarnings("unchecked")
    private void runSubmittedResume() throws Exception {
        ArgumentCaptor<Callable<Void>> callable = ArgumentCaptor.forClass(Callable.class);
        verify(conversationCoordinator).submitInOrder(eq(CONVERSATION_ID), callable.capture());
        callable.getValue().call();
    }

    private static HitlDecision timeoutDecision() {
        var decision = new HitlDecision();
        decision.setVerdict(HitlVerdict.REJECTED);
        decision.setDecidedBy("system:timeout");
        decision.setPauseId(HitlDecision.pauseIdOf(PAUSED_AT));
        return decision;
    }

    private static ConversationMemorySnapshot pausedSnapshot(ConversationState state, Instant pausedAt) {
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setConversationId(CONVERSATION_ID);
        snapshot.setAgentId(AGENT_ID);
        snapshot.setAgentVersion(AGENT_VERSION);
        snapshot.setUserId("user-race");
        snapshot.setConversationState(state);
        snapshot.setEnvironment(ENV);
        snapshot.setHitlPausedWorkflowId("workflow-1");
        snapshot.setHitlPausedAbsoluteTaskIndex(2);
        snapshot.setHitlPausedAt(pausedAt);
        snapshot.setHitlPauseReason("high-risk action");
        snapshot.setHitlTimeoutPolicy(HitlTimeoutPolicy.AUTO_REJECT);
        snapshot.setHitlApprovalTimeout("PT30S");
        var step = new ConversationStepSnapshot();
        var run = new WorkflowRunSnapshot();
        run.getLifecycleTasks().add(new ResultSnapshot("input:initial", "hello", null, new Date(), null, true));
        step.getWorkflows().add(run);
        snapshot.getConversationSteps().add(step);
        var output = new ConversationOutput();
        output.put("input", "hello");
        snapshot.getConversationOutputs().add(output);
        return snapshot;
    }
}
