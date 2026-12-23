/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.groups.IGroupConversationStore;
import ai.labs.eddi.configs.hitl.HitlTimeoutPolicy;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.datastore.IResourceStore.ResourceStoreException;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.api.IGroupConversationService;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.caching.ICache;
import ai.labs.eddi.engine.caching.ICacheFactory;
import ai.labs.eddi.engine.gdpr.GdprComplianceService;
import ai.labs.eddi.engine.hitl.HitlCrashRecoveryObserver;
import ai.labs.eddi.engine.api.IConversationService.CancelOutcome;
import ai.labs.eddi.engine.api.IConversationService.ConversationResponseHandler;
import ai.labs.eddi.engine.api.IConversationService.StreamingResponseHandler;
import ai.labs.eddi.engine.cluster.lease.LeaseHandle;
import ai.labs.eddi.engine.cluster.lease.IConversationLeaseManager;
import ai.labs.eddi.engine.hitl.HitlSchedules;
import ai.labs.eddi.engine.hitl.tools.IHitlToolJournalStore.JournalFailedException;
import ai.labs.eddi.engine.lifecycle.IConversation;
import ai.labs.eddi.engine.lifecycle.exceptions.LifecycleException;
import ai.labs.eddi.engine.lifecycle.model.ControlSignal;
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
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.engine.org.OrgCollisionException;
import ai.labs.eddi.engine.runtime.IAgent;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.runtime.IConversationCoordinator;
import ai.labs.eddi.engine.runtime.IConversationSetup;
import ai.labs.eddi.engine.runtime.IDiscardableTask;
import ai.labs.eddi.engine.runtime.ILeaseAwareTask;
import ai.labs.eddi.engine.runtime.IRuntime;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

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

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final Duration replyDelay = ConversationHitlService.unstoredReplyDelay;
    private ConversationService conversationService;
    private HitlCrashRecoveryObserver recovery;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        MockitoAnnotations.openMocks(this);
        doReturn(conversationStateCache).when(cacheFactory).getCache("conversationState", ConversationService.CONVERSATION_STATE_CACHE_TTL);
        conversationService = new ConversationService(agentFactory, conversationMemoryStore, conversationDescriptorStore, userMemoryStore,
                conversationCoordinator, conversationSetup, cacheFactory, runtime, contextLogger, auditLedgerService, gdprComplianceService,
                tenantQuotaService, scheduleStore, agentStore, jsonSerialization, meters,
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
            Object result;
            try {
                result = callable.call();
            } catch (Exception e) {
                listener.onFailure(e);
                return CompletableFuture.failedFuture(e);
            }
            try {
                listener.onComplete(result);
                return CompletableFuture.completedFuture(result);
            } catch (RuntimeException e) {
                // As BaseRuntime: a failing completion never reaches onFailure.
                return CompletableFuture.failedFuture(e);
            }
        });
        lenient().when(conversationMemoryStore.storeConversationMemorySnapshotIfState(any(), any())).thenReturn(true);
    }

    @AfterEach
    void restoreReplyDelay() {
        ConversationHitlService.unstoredReplyDelay = replyDelay;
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

    // ─── the execution journal failed under the resume ───

    @Test
    @DisplayName("a journal outage under a resume restores the pause with its timeout, stores nothing and tells the caller it was not applied")
    void journalOutageRestoresThePause() throws Exception {
        var handler = mock(ConversationResponseHandler.class);
        doReturn(true).when(conversationMemoryStore).compareAndSetState(CONVERSATION_ID, ConversationState.IN_PROGRESS,
                ConversationState.AWAITING_HUMAN);

        resumeThatFails(new JournalFailedException("outage", new RuntimeException("Failed to claim HITL tool execution")), handler);

        verify(conversationMemoryStore).compareAndSetState(CONVERSATION_ID, ConversationState.IN_PROGRESS, ConversationState.AWAITING_HUMAN);
        verify(conversationMemoryStore, never()).storeConversationMemorySnapshotIfState(any(), any());
        ArgumentCaptor<ScheduleConfiguration> schedule = ArgumentCaptor.forClass(ScheduleConfiguration.class);
        verify(scheduleStore).createSchedule(schedule.capture());
        assertEquals("AUTO_REJECT", schedule.getValue().getMetadata().get("policy"));
        assertEquals(HitlDecision.pauseIdOf(PAUSED_AT), schedule.getValue().getMetadata().get("pauseId"));
        assertTrue(schedule.getValue().getNextFire().isAfter(Instant.now()), "an overdue timeout fires after the grace, not at once");
        verify(handler).onSkipped(any());
        verify(handler, never()).onComplete(any());
        assertFalse(conversationService.mayHaveLiveTurn(CONVERSATION_ID));
    }

    @Test
    @DisplayName("a key another org's entry holds cannot be claimed later either: the resume ends in ERROR and the pause is not reopened")
    void journalCollisionEndsInError() throws Exception {
        var handler = mock(ConversationResponseHandler.class);

        resumeThatFails(new JournalFailedException("collision", OrgCollisionException.refused("fixture key")), handler);

        verify(conversationMemoryStore, never()).compareAndSetState(CONVERSATION_ID, ConversationState.IN_PROGRESS,
                ConversationState.AWAITING_HUMAN);
        assertStoredAndAnsweredAsError(handler);
    }

    @Test
    @DisplayName("any other failure of a resume still ends in ERROR, answered once")
    void anotherFailureStillEndsInError() throws Exception {
        var handler = mock(ConversationResponseHandler.class);

        resumeThatFails(new IllegalStateException("model down"), handler);

        verify(conversationMemoryStore, never()).compareAndSetState(CONVERSATION_ID, ConversationState.IN_PROGRESS,
                ConversationState.AWAITING_HUMAN);
        assertStoredAndAnsweredAsError(handler);
    }

    @Test
    @DisplayName("in a cluster the pause is restored under the resume's fence, so it never reopens one another node has taken over")
    void journalOutageRestoresThePauseUnderTheFence() throws Exception {
        var handler = mock(ConversationResponseHandler.class);
        LeaseHandle lease = mock(LeaseHandle.class);
        when(lease.fence()).thenReturn(7L);
        when(lease.fenceEstablished()).thenReturn(true);
        doReturn(7L).when(conversationMemoryStore).raiseFence(CONVERSATION_ID, 7L);
        doReturn(true).when(conversationMemoryStore).compareAndSetStateFenced(CONVERSATION_ID, ConversationState.IN_PROGRESS,
                ConversationState.AWAITING_HUMAN, 7L);

        submitResumeThatFails(new JournalFailedException("outage", new RuntimeException("down")), handler);
        ArgumentCaptor<Callable<Void>> task = ArgumentCaptor.captor();
        verify(conversationCoordinator).submitInOrder(eq(CONVERSATION_ID), task.capture());
        ((ILeaseAwareTask) task.getValue()).bindLease(lease);
        task.getValue().call();

        verify(conversationMemoryStore).compareAndSetStateFenced(CONVERSATION_ID, ConversationState.IN_PROGRESS,
                ConversationState.AWAITING_HUMAN, 7L);
        verify(conversationMemoryStore, never()).compareAndSetState(CONVERSATION_ID, ConversationState.IN_PROGRESS,
                ConversationState.AWAITING_HUMAN);
        verify(scheduleStore).createSchedule(any());
        verify(handler).onSkipped(any());
    }

    @Test
    @DisplayName("a streamed resume that fails is answered with the rendered ERROR turn, a journal outage with a skip")
    void streamedResumesAreAnsweredOnce() throws Exception {
        var failed = mock(StreamingResponseHandler.class);
        stubResumeThatFails(new IllegalStateException("model down"));
        conversationService.resumeConversationStreaming(CONVERSATION_ID, timeoutDecision(), failed, false, true, List.of());
        runSubmittedResume();

        verify(failed, times(1)).onComplete(argThat(snapshot -> snapshot.getConversationState() == ConversationState.ERROR));
        verify(failed, never()).onError(any());

        clearInvocations(conversationCoordinator);
        var outage = mock(StreamingResponseHandler.class);
        stubResumeThatFails(new JournalFailedException("outage", new RuntimeException("down")));
        conversationService.resumeConversationStreaming(CONVERSATION_ID, timeoutDecision(), outage, false, true, List.of());
        runSubmittedResume();

        verify(outage, times(1)).onSkipped(any());
        verify(outage, never()).onComplete(any());
        verify(outage, never()).onError(any());
    }

    // ─── the database is gone, not only the journal ───

    private static final RuntimeException OUTAGE = new RuntimeException("Timed out while waiting for a server");

    /** The conversation's stored state, moved by the store's compare-and-sets. */
    private final AtomicReference<ConversationState> stored = new AtomicReference<>(ConversationState.AWAITING_HUMAN);
    /** The store answers nothing while this is set. */
    private final AtomicBoolean storeDown = new AtomicBoolean();
    /** Runs inside a compare-and-set that took effect, with its target. */
    private final AtomicReference<Consumer<ConversationState>> afterCas = new AtomicReference<>(state -> {
    });
    private final List<ConversationState> history = new ArrayList<>();
    private final List<Runnable> deferred = new ArrayList<>();

    private <T> T ifUp(Callable<T> answer) throws Exception {
        if (storeDown.get()) {
            throw OUTAGE;
        }
        return answer.call();
    }

    private boolean cas(ConversationState expected, ConversationState target) {
        if (!stored.compareAndSet(expected, target)) {
            return false;
        }
        history.add(target);
        afterCas.get().accept(target);
        return true;
    }

    private void statefulStore() throws Exception {
        doAnswer(inv -> ifUp(stored::get)).when(conversationMemoryStore).getConversationState(CONVERSATION_ID);
        doAnswer(inv -> ifUp(() -> pausedSnapshot(stored.get(), PAUSED_AT))).when(conversationMemoryStore)
                .loadConversationMemorySnapshot(CONVERSATION_ID);
        doAnswer(inv -> ifUp(() -> cas(inv.getArgument(1), inv.getArgument(2)))).when(conversationMemoryStore)
                .compareAndSetState(eq(CONVERSATION_ID), any(), any());
        doAnswer(inv -> ifUp(() -> cas(inv.getArgument(1), inv.getArgument(2)))).when(conversationMemoryStore)
                .compareAndSetStateFenced(eq(CONVERSATION_ID), any(), any(), anyLong());
        doAnswer(inv -> ifUp(() -> {
            ConversationMemorySnapshot snapshot = inv.getArgument(0);
            return cas(inv.getArgument(1), snapshot.getConversationState());
        })).when(conversationMemoryStore).storeConversationMemorySnapshotIfState(any(), any());
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        when(runtime.getScheduledExecutorService()).thenReturn(scheduler);
        when(scheduler.schedule(any(Runnable.class), anyLong(), any())).thenAnswer(inv -> {
            deferred.add(inv.getArgument(0));
            return null;
        });
    }

    /** Runs the retries that are due now, not those they schedule in turn. */
    private void runDeferred() {
        var due = List.copyOf(deferred);
        deferred.clear();
        due.forEach(Runnable::run);
    }

    /**
     * The resumed step wrote output, then the journal and the whole store failed.
     */
    private void stubOutage(Pipeline beforeTheFailure) throws Exception {
        stubPipeline((memory, renderer) -> {
            memory.getCurrentStep().addConversationOutputString("output", "of a discarded resume");
            beforeTheFailure.run(memory, renderer);
            storeDown.set(true);
            memory.setConversationState(ConversationState.ERROR);
            renderer.renderOutput(memory);
            throw new LifecycleException("Error while executing lifecycle!", new JournalFailedException("outage", OUTAGE));
        });
    }

    private Callable<Void> submittedResume() {
        ArgumentCaptor<Callable<Void>> task = ArgumentCaptor.captor();
        verify(conversationCoordinator).submitInOrder(eq(CONVERSATION_ID), task.capture());
        return task.getValue();
    }

    private Callable<Void> fencedResume() throws Exception {
        LeaseHandle lease = mock(LeaseHandle.class);
        when(lease.fence()).thenReturn(7L);
        when(lease.fenceEstablished()).thenReturn(true);
        doReturn(7L).when(conversationMemoryStore).raiseFence(CONVERSATION_ID, 7L);
        Callable<Void> task = submittedResume();
        ((ILeaseAwareTask) task).bindLease(lease);
        return task;
    }

    private static SimpleConversationMemorySnapshot skipped(ConversationResponseHandler handler) {
        ArgumentCaptor<SimpleConversationMemorySnapshot> answer = ArgumentCaptor.captor();
        verify(handler, timeout(5_000).times(1)).onSkipped(answer.capture());
        verify(handler, never()).onComplete(any());
        return answer.getValue();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("outage: neither the restore nor the read of the conversation works, and the client is still told to decide again")
    void anOutageIsAnsweredFromMemory(boolean streamed) throws Exception {
        statefulStore();
        stubOutage((memory, renderer) -> {
        });
        var handler = mock(ConversationResponseHandler.class);
        if (streamed) {
            var streaming = mock(StreamingResponseHandler.class);
            doAnswer(inv -> {
                handler.onSkipped(inv.getArgument(0));
                return null;
            }).when(streaming).onSkipped(any());
            doAnswer(inv -> {
                handler.onComplete(inv.getArgument(0));
                return null;
            }).when(streaming).onComplete(any());
            conversationService.resumeConversationStreaming(CONVERSATION_ID, timeoutDecision(), streaming, false, false, List.of());
        } else {
            conversationService.resumeConversation(CONVERSATION_ID, timeoutDecision(), handler);
        }

        submittedResume().call();

        var answer = skipped(handler);
        assertEquals(ConversationState.AWAITING_HUMAN, answer.getConversationState());
        assertEquals(CONVERSATION_ID, answer.getConversationId());
        assertEquals(AGENT_ID, answer.getAgentId());
        assertEquals(AGENT_VERSION, answer.getAgentVersion());
        assertEquals(ENV, answer.getEnvironment());
        assertTrue(answer.getConversationOutputs() == null || answer.getConversationOutputs().isEmpty(), "output of the discarded resume");
        assertTrue(answer.getConversationSteps() == null || answer.getConversationSteps().isEmpty(), "steps of the discarded resume");

        assertEquals(ConversationState.IN_PROGRESS, stored.get());
        storeDown.set(false);
        runDeferred();
        assertEquals(ConversationState.AWAITING_HUMAN, stored.get(), "the deferred retry puts the pause back");
        verify(scheduleStore).createSchedule(any());
        verify(handler, times(1)).onSkipped(any());
    }

    @Test
    @DisplayName("outage: a conversation the store no longer returns is answered from memory as well")
    void aMissingConversationIsAnsweredFromMemory() throws Exception {
        statefulStore();
        stubOutage((memory, renderer) -> doReturn(null).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID));
        var handler = mock(ConversationResponseHandler.class);
        conversationService.resumeConversation(CONVERSATION_ID, timeoutDecision(), handler);

        submittedResume().call();

        assertEquals(ConversationState.AWAITING_HUMAN, skipped(handler).getConversationState());
    }

    @Test
    @DisplayName("outage: the client does not wait for a store that hangs until its driver gives up")
    void aHangingStoreDoesNotDelayTheAnswer() throws Exception {
        ConversationHitlService.unstoredReplyDelay = Duration.ofMillis(50);
        statefulStore();
        var answered = new CountDownLatch(1);
        var answeredWhileRestoring = new AtomicBoolean();
        stubPipeline((memory, renderer) -> {
            doAnswer(inv -> {
                answeredWhileRestoring.set(answered.await(10, TimeUnit.SECONDS));
                throw OUTAGE;
            }).when(conversationMemoryStore).compareAndSetState(CONVERSATION_ID, ConversationState.IN_PROGRESS, ConversationState.AWAITING_HUMAN);
            throw new LifecycleException("Error while executing lifecycle!", new JournalFailedException("outage", OUTAGE));
        });
        var handler = mock(ConversationResponseHandler.class);
        doAnswer(inv -> {
            answered.countDown();
            return null;
        }).when(handler).onSkipped(any());
        conversationService.resumeConversation(CONVERSATION_ID, timeoutDecision(), handler);

        submittedResume().call();

        assertTrue(answeredWhileRestoring.get(), "the answer must not wait for the restoring write");
        assertEquals(ConversationState.AWAITING_HUMAN, skipped(handler).getConversationState());
    }

    @Test
    @DisplayName("outage before the resume runs: its state cannot be read, so nothing runs, the pause is put back and the client told")
    void anOutageBeforeTheResumeRuns() throws Exception {
        statefulStore();
        IConversation conversation = stubPipeline((memory, renderer) -> fail("must not run"));
        var handler = mock(ConversationResponseHandler.class);
        conversationService.resumeConversation(CONVERSATION_ID, timeoutDecision(), handler);
        storeDown.set(true);

        submittedResume().call();

        verify(conversation, never()).resume(any());
        assertEquals(ConversationState.AWAITING_HUMAN, skipped(handler).getConversationState());
        storeDown.set(false);
        runDeferred();
        assertEquals(ConversationState.AWAITING_HUMAN, stored.get());
    }

    @Test
    @DisplayName("a resume dropped before it ran is answered although the store is down")
    void aDroppedResumeIsAnsweredInAnOutage() throws Exception {
        statefulStore();
        stubPipeline((memory, renderer) -> fail("must not run"));
        var handler = mock(ConversationResponseHandler.class);
        conversationService.resumeConversation(CONVERSATION_ID, timeoutDecision(), handler);
        storeDown.set(true);

        ((IDiscardableTask) submittedResume()).onDiscarded(new RuntimeException("dropped"));

        assertEquals(ConversationState.AWAITING_HUMAN, skipped(handler).getConversationState());
    }

    @Test
    @DisplayName("a resume whose conversation ended before it ran is answered while the read of the conversation hangs")
    void aHangingReadDoesNotDelayTheAnswer() throws Exception {
        ConversationHitlService.unstoredReplyDelay = Duration.ofMillis(50);
        statefulStore();
        stubPipeline((memory, renderer) -> fail("must not run"));
        var answered = new CountDownLatch(1);
        var answeredWhileReading = new AtomicBoolean();
        var handler = mock(ConversationResponseHandler.class);
        doAnswer(inv -> {
            answered.countDown();
            return null;
        }).when(handler).onSkipped(any());
        conversationService.resumeConversation(CONVERSATION_ID, timeoutDecision(), handler);
        stored.set(ConversationState.ENDED);
        doAnswer(inv -> {
            answeredWhileReading.set(answered.await(10, TimeUnit.SECONDS));
            throw OUTAGE;
        }).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

        submittedResume().call();

        assertTrue(answeredWhileReading.get(), "the answer must not wait for the read");
        assertEquals(ConversationState.ENDED, skipped(handler).getConversationState());
    }

    @Test
    @DisplayName("cluster: a resume that lost its lease in an outage is answered, and still dead-lettered")
    void aLostLeaseIsAnsweredInAnOutage() throws Exception {
        statefulStore();
        var lease = new AtomicReference<Runnable>();
        stubPipeline((memory, renderer) -> {
            lease.get().run();
            storeDown.set(true);
            memory.setConversationState(ConversationState.READY);
            renderer.renderOutput(memory);
        });
        var handler = mock(ConversationResponseHandler.class);
        conversationService.resumeConversation(CONVERSATION_ID, timeoutDecision(), handler);
        LeaseHandle held = mock(LeaseHandle.class);
        when(held.fence()).thenReturn(7L);
        when(held.fenceEstablished()).thenReturn(true);
        doAnswer(inv -> {
            lease.set(inv.getArgument(0));
            return null;
        }).when(held).onLost(any());
        doReturn(7L).when(conversationMemoryStore).raiseFence(CONVERSATION_ID, 7L);
        Callable<Void> task = submittedResume();
        ((ILeaseAwareTask) task).bindLease(held);

        assertThrows(RuntimeException.class, task::call);

        assertEquals(ConversationState.AWAITING_HUMAN, skipped(handler).getConversationState(), "a lost lease is no cancel");
        storeDown.set(false);
        runDeferred();
        assertEquals(ConversationState.AWAITING_HUMAN, stored.get());
    }

    // ─── a cancel while the journal fails ───

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("cancelled while the pipeline ran into the outage: settled as interrupted once the store is back, never paused again")
    void aCancelBeforeTheOutcomeIsSettled(boolean fenced) throws Exception {
        statefulStore();
        stubOutage((memory, renderer) -> memory.setCancelled(true));
        var handler = mock(ConversationResponseHandler.class);
        conversationService.resumeConversation(CONVERSATION_ID, timeoutDecision(), handler);

        (fenced ? fencedResume() : submittedResume()).call();

        assertEquals(ConversationState.EXECUTION_INTERRUPTED, skipped(handler).getConversationState());
        // The timeout handler, or the recovery, must not reopen or decide it meanwhile.
        assertTrue(conversationService.mayHaveLiveTurn(CONVERSATION_ID));
        storeDown.set(false);
        recovery.runClusterRecovery(id -> true);
        assertEquals(ConversationState.IN_PROGRESS, stored.get());
        stored.set(ConversationState.AWAITING_HUMAN);
        assertThrows(IllegalStateException.class, () -> conversationService.resumeConversation(CONVERSATION_ID, timeoutDecision(), null));
        stored.set(ConversationState.IN_PROGRESS);

        storeDown.set(true);
        runDeferred();
        storeDown.set(false);
        runDeferred();

        assertEquals(ConversationState.EXECUTION_INTERRUPTED, stored.get());
        assertFalse(history.contains(ConversationState.AWAITING_HUMAN), history.toString());
        assertTrue(deferred.isEmpty());
        assertFalse(conversationService.mayHaveLiveTurn(CONVERSATION_ID));
        verify(scheduleStore, never()).createSchedule(any());
        assertEquals(0, notApplied("store_failed"), "the cancel is the outcome, not a decision to give again");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("cancelled while the pause was being put back: the pause that was just restored is cancelled again")
    void aCancelDuringTheRestoreWins(boolean fenced) throws Exception {
        statefulStore();
        var live = new AtomicReference<IConversationMemory>();
        stubPipeline((memory, renderer) -> {
            live.set(memory);
            throw new LifecycleException("Error while executing lifecycle!", new JournalFailedException("outage", OUTAGE));
        });
        afterCas.set(target -> {
            if (target == ConversationState.AWAITING_HUMAN) {
                live.get().setCancelled(true);
            }
        });
        conversationService.resumeConversation(CONVERSATION_ID, timeoutDecision(), mock(ConversationResponseHandler.class));

        (fenced ? fencedResume() : submittedResume()).call();

        assertEquals(ConversationState.EXECUTION_INTERRUPTED, stored.get());
        assertEquals(List.of(ConversationState.IN_PROGRESS, ConversationState.AWAITING_HUMAN, ConversationState.EXECUTION_INTERRUPTED), history);
        verify(scheduleStore, atLeast(2)).deleteSchedulesByName("hitl-timeout-" + CONVERSATION_ID);
    }

    @ParameterizedTest
    @ValueSource(strings = {"write fails", "read fails", "turn"})
    @DisplayName("cancelled between the failed restore and its retry: the retry records the cancel instead of the pause")
    void aCancelBeforeTheDeferredRetryWins(String cancel) throws Exception {
        statefulStore();
        var live = new AtomicReference<IConversationMemory>();
        stubOutage((memory, renderer) -> live.set(memory));
        conversationService.resumeConversation(CONVERSATION_ID, timeoutDecision(), mock(ConversationResponseHandler.class));
        submittedResume().call();
        assertEquals(1, deferred.size());
        if (cancel.equals("read fails")) {
            doThrow(OUTAGE).when(conversationMemoryStore).getConversationState(CONVERSATION_ID);
        } else {
            doAnswer(inv -> stored.get()).when(conversationMemoryStore).getConversationState(CONVERSATION_ID);
        }

        if (cancel.equals("turn")) {
            conversationService.cancelLocalTurn(CONVERSATION_ID, live.get(), "user");
        } else {
            // The outage meets the cancel's own write, or already its read of the state.
            assertThrows(RuntimeException.class,
                    () -> conversationService.cancelConversation(CONVERSATION_ID, ControlSignal.CANCEL_GRACEFUL, "user"));
        }
        storeDown.set(false);
        runDeferred();

        assertEquals(ConversationState.EXECUTION_INTERRUPTED, stored.get());
        assertFalse(history.contains(ConversationState.AWAITING_HUMAN), history.toString());
        verify(scheduleStore, never()).createSchedule(any());
    }

    @Test
    @DisplayName("cancelled while the resume runs and the state cannot be read: the pause does not come back")
    void aCancelOfARunningResumeThatCannotReadTheStateWins() throws Exception {
        statefulStore();
        stubOutage((memory, renderer) -> {
            doThrow(OUTAGE).when(conversationMemoryStore).getConversationState(CONVERSATION_ID);
            assertThrows(RuntimeException.class,
                    () -> conversationService.cancelConversation(CONVERSATION_ID, ControlSignal.CANCEL_GRACEFUL, "user"));
        });
        conversationService.resumeConversation(CONVERSATION_ID, timeoutDecision(), mock(ConversationResponseHandler.class));
        submittedResume().call();
        storeDown.set(false);

        runDeferred();

        assertEquals(ConversationState.EXECUTION_INTERRUPTED, stored.get());
        assertFalse(history.contains(ConversationState.AWAITING_HUMAN), history.toString());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("an approver's cancel that cannot read the state, and a cancel refused for its org, do not touch the running resume")
    void aFailedPausedOnlyOrRefusedCancelStopsNothing(boolean refused) throws Exception {
        statefulStore();
        var live = new AtomicReference<IConversationMemory>();
        stubPipeline((memory, renderer) -> {
            live.set(memory);
            doThrow(refused ? OrgCollisionException.refused("fixture") : OUTAGE).when(conversationMemoryStore).getConversationState(CONVERSATION_ID);
            assertThrows(RuntimeException.class, () -> {
                if (refused) {
                    conversationService.cancelConversation(CONVERSATION_ID, ControlSignal.CANCEL_GRACEFUL, "user");
                } else {
                    conversationService.cancelPausedConversation(CONVERSATION_ID, "approver");
                }
            });
        });
        conversationService.resumeConversation(CONVERSATION_ID, timeoutDecision(), mock(ConversationResponseHandler.class));

        submittedResume().call();

        assertFalse(live.get().isCancelRequested());
    }

    @Test
    @DisplayName("cancelled while a deferred retry puts the pause back: the pause is taken back again")
    void aCancelDuringTheDeferredRetryWins() throws Exception {
        statefulStore();
        var live = new AtomicReference<IConversationMemory>();
        stubOutage((memory, renderer) -> live.set(memory));
        conversationService.resumeConversation(CONVERSATION_ID, timeoutDecision(), mock(ConversationResponseHandler.class));
        submittedResume().call();
        storeDown.set(false);
        afterCas.set(target -> {
            if (target == ConversationState.AWAITING_HUMAN) {
                assertEquals(CancelOutcome.CANCELLED,
                        assertDoesNotThrow(() -> conversationService.cancelLocalTurn(CONVERSATION_ID, live.get(), "user")));
            }
        });

        runDeferred();

        assertEquals(ConversationState.EXECUTION_INTERRUPTED, stored.get());
    }

    @Test
    @DisplayName("cluster: a restore is left to the sweep, a cancel is retried here until no other node holds the conversation")
    void aCancelIsRetriedInACluster() throws Exception {
        statefulStore();
        conversationService.leaseManager = mock(IConversationLeaseManager.class);
        when(conversationService.leaseManager.isClustered()).thenReturn(true);
        when(conversationService.leaseManager.peek(CONVERSATION_ID)).thenReturn(Optional.empty());
        stubOutage((memory, renderer) -> memory.setCancelled(true));
        conversationService.resumeConversation(CONVERSATION_ID, timeoutDecision(), mock(ConversationResponseHandler.class));
        fencedResume().call();
        assertEquals(1, deferred.size());

        storeDown.set(false);
        runDeferred();

        assertEquals(ConversationState.EXECUTION_INTERRUPTED, stored.get());
    }

    @Test
    @DisplayName("cluster: nothing is retried here for a resume nobody cancelled")
    void anOutageInAClusterIsLeftToTheSweep() throws Exception {
        statefulStore();
        conversationService.leaseManager = mock(IConversationLeaseManager.class);
        when(conversationService.leaseManager.isClustered()).thenReturn(true);
        stubOutage((memory, renderer) -> {
        });
        conversationService.resumeConversation(CONVERSATION_ID, timeoutDecision(), mock(ConversationResponseHandler.class));

        fencedResume().call();

        assertTrue(deferred.isEmpty());
        assertFalse(conversationService.mayHaveLiveTurn(CONVERSATION_ID), "visible to the sweep");
    }

    // ─── the store fails under the resume's final write ───

    /** The resumed turn finished and rendered its answer; the store is gone. */
    private void stubFinishedTurn(ConversationState outcome, Pipeline atTheEnd) throws Exception {
        stubPipeline((memory, renderer) -> {
            memory.setConversationState(outcome);
            if (outcome == ConversationState.AWAITING_HUMAN) {
                memory.setHitlPausedAt(PAUSED_AT.plusSeconds(30));
            }
            storeDown.set(true);
            atTheEnd.run(memory, renderer);
            renderer.renderOutput(memory);
        });
    }

    private void theFinalWriteThrows(Throwable failure) throws Exception {
        doThrow(failure).when(conversationMemoryStore).storeConversationMemorySnapshotIfState(any(), any());
    }

    @ParameterizedTest
    @CsvSource({"false, false, READY", "false, true, READY", "true, false, READY", "true, true, READY", "false, false, AWAITING_HUMAN",
            "false, false, ENDED", "false, false, ERROR"})
    @DisplayName("an outage at the final write that also loses the ERROR: the pause comes back with its timeout, on a cluster under the fence")
    void anOutageAtTheFinalWriteRestoresThePause(boolean fenced, boolean checked, ConversationState outcome) throws Exception {
        statefulStore();
        if (checked) {
            theFinalWriteThrows(new ResourceStoreException("down", OUTAGE));
        }
        stubFinishedTurn(outcome, (memory, renderer) -> {
        });
        var handler = mock(ConversationResponseHandler.class);
        conversationService.resumeConversation(CONVERSATION_ID, timeoutDecision(), handler);

        (fenced ? fencedResume() : submittedResume()).call();

        assertEquals(ConversationState.IN_PROGRESS, stored.get());
        assertEquals(1, notApplied("store_failed"));
        verify(handler, never()).onSkipped(any());
        verify(scheduleStore, never()).createSchedule(any());
        storeDown.set(false);
        runDeferred();

        assertEquals(List.of(ConversationState.IN_PROGRESS, ConversationState.AWAITING_HUMAN), history);
        assertTrue(deferred.isEmpty());
        ArgumentCaptor<ScheduleConfiguration> armed = ArgumentCaptor.captor();
        verify(scheduleStore).createSchedule(armed.capture());
        assertEquals("AUTO_REJECT", armed.getValue().getMetadata().get("policy"));
        assertEquals(HitlDecision.pauseIdOf(PAUSED_AT), armed.getValue().getMetadata().get("pauseId"));
        assertEquals(1, armed.getValue().getMetadata().get(ConversationHitlService.METADATA_UNAPPLIED_KEY));
        if (fenced) {
            verify(conversationMemoryStore, atLeastOnce()).compareAndSetStateFenced(CONVERSATION_ID, ConversationState.IN_PROGRESS,
                    ConversationState.AWAITING_HUMAN, 7L);
            verify(conversationMemoryStore, never()).compareAndSetState(CONVERSATION_ID, ConversationState.IN_PROGRESS,
                    ConversationState.AWAITING_HUMAN);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("an ERROR that could be recorded after the failed write stays ERROR, and the decision is not counted as not applied")
    void aRecordedErrorIsKept(boolean checked) throws Exception {
        statefulStore();
        theFinalWriteThrows(checked ? new ResourceStoreException("too large") : OUTAGE);
        stubFinishedTurn(ConversationState.READY, (memory, renderer) -> storeDown.set(false));
        conversationService.resumeConversation(CONVERSATION_ID, timeoutDecision(), mock(ConversationResponseHandler.class));

        submittedResume().call();

        assertEquals(List.of(ConversationState.IN_PROGRESS, ConversationState.ERROR), history);
        assertTrue(deferred.isEmpty());
        assertEquals(0, notApplied("store_failed"));
        verify(scheduleStore, never()).createSchedule(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"READY", "AWAITING_HUMAN", "ENDED"})
    @DisplayName("the write landed although it threw, or an end won: the retry leaves the stored state alone")
    void aWriteThatLandedStands(ConversationState landed) throws Exception {
        statefulStore();
        doAnswer(inv -> {
            stored.set(landed);
            throw OUTAGE;
        }).when(conversationMemoryStore).storeConversationMemorySnapshotIfState(any(), any());
        stubFinishedTurn(landed, (memory, renderer) -> {
        });
        conversationService.resumeConversation(CONVERSATION_ID, timeoutDecision(), mock(ConversationResponseHandler.class));
        submittedResume().call();
        storeDown.set(false);

        runDeferred();

        assertEquals(landed, stored.get());
        assertTrue(deferred.isEmpty());
        verify(scheduleStore, never()).createSchedule(any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("a cancel wins over the pause owed after a failed final write, during the write and before the retry")
    void aCancelWinsAfterAFailedFinalWrite(boolean duringTheWrite) throws Exception {
        statefulStore();
        var live = new AtomicReference<IConversationMemory>();
        stubFinishedTurn(ConversationState.READY, (memory, renderer) -> live.set(memory));
        if (duringTheWrite) {
            doAnswer(inv -> {
                live.get().setCancelled(true);
                throw OUTAGE;
            }).when(conversationMemoryStore).storeConversationMemorySnapshotIfState(any(), any());
        }
        conversationService.resumeConversation(CONVERSATION_ID, timeoutDecision(), mock(ConversationResponseHandler.class));
        submittedResume().call();
        if (!duringTheWrite) {
            assertEquals(CancelOutcome.CANCELLED, conversationService.cancelLocalTurn(CONVERSATION_ID, live.get(), "user"));
        }
        storeDown.set(false);

        runDeferred();

        assertEquals(List.of(ConversationState.IN_PROGRESS, ConversationState.EXECUTION_INTERRUPTED), history);
        verify(scheduleStore, never()).createSchedule(any());
    }

    @Test
    @DisplayName("the time limit runs out during the final write: the pause is put back once that write has failed")
    void theTimeLimitDuringTheFinalWrite() throws Exception {
        statefulStore();
        var writing = new CountDownLatch(1);
        doAnswer(inv -> {
            writing.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException e) {
                // The write takes a moment to notice, longer than the waiting task needs to
                // look.
                Thread.sleep(300);
            }
            throw OUTAGE;
        }).when(conversationMemoryStore).storeConversationMemorySnapshotIfState(any(), any());
        stubFinishedTurn(ConversationState.READY, (memory, renderer) -> {
        });
        when(runtime.submitCallable(any(Callable.class), any(IRuntime.IFinishedExecution.class), any())).thenAnswer(inv -> {
            Callable<Object> body = inv.getArgument(0);
            IRuntime.IFinishedExecution<Object> listener = inv.getArgument(1);
            var turn = new FutureTask<>(() -> {
                Object result = body.call();
                listener.onComplete(result);
                return result;
            });
            Thread.ofPlatform().daemon().start(turn);
            return new FutureTask<Object>(() -> null) {
                @Override
                public Object get(long timeout, TimeUnit unit) throws InterruptedException, TimeoutException {
                    assertTrue(writing.await(10, TimeUnit.SECONDS));
                    throw new TimeoutException();
                }

                @Override
                public boolean cancel(boolean mayInterruptIfRunning) {
                    return turn.cancel(mayInterruptIfRunning);
                }
            };
        });
        conversationService.resumeConversation(CONVERSATION_ID, timeoutDecision(), mock(ConversationResponseHandler.class));

        submittedResume().call();
        storeDown.set(false);
        runDeferred();

        assertEquals(List.of(ConversationState.IN_PROGRESS, ConversationState.AWAITING_HUMAN), history);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("a second cancel that is stored settles the first: a decision on the next pause is accepted before the retry is due")
    void aConfirmedCancelSettlesTheOwedOne(boolean pausedOnly) throws Exception {
        statefulStore();
        stubOutage((memory, renderer) -> memory.setCancelled(true));
        conversationService.resumeConversation(CONVERSATION_ID, timeoutDecision(), mock(ConversationResponseHandler.class));
        submittedResume().call();
        assertEquals(1, deferred.size());
        storeDown.set(false);
        if (pausedOnly) {
            // A recovery pass of another node reopened the pause.
            stored.set(ConversationState.AWAITING_HUMAN);
            assertEquals(CancelOutcome.CANCELLED, conversationService.cancelPausedConversation(CONVERSATION_ID, "approver"));
        } else {
            assertEquals(CancelOutcome.CANCELLED,
                    conversationService.cancelConversation(CONVERSATION_ID, ControlSignal.CANCEL_GRACEFUL, "user"));
        }
        assertEquals(ConversationState.EXECUTION_INTERRUPTED, stored.get());
        assertFalse(conversationService.mayHaveLiveTurn(CONVERSATION_ID));

        stored.set(ConversationState.AWAITING_HUMAN);
        conversationService.resumeConversation(CONVERSATION_ID, timeoutDecision(), null);
        assertEquals(ConversationState.IN_PROGRESS, stored.get());
        runDeferred();

        assertEquals(ConversationState.IN_PROGRESS, stored.get(), "the old retry leaves the new resume alone");
    }

    @Test
    @DisplayName("a cancel stored while a retry is under way settles it as well, though the failing retry had put its entry back")
    void aConfirmedCancelDuringTheRetrySettlesIt() throws Exception {
        statefulStore();
        stubOutage((memory, renderer) -> memory.setCancelled(true));
        conversationService.resumeConversation(CONVERSATION_ID, timeoutDecision(), mock(ConversationResponseHandler.class));
        submittedResume().call();
        storeDown.set(false);
        var retrying = new AtomicBoolean(true);
        doAnswer(inv -> {
            if (retrying.compareAndSet(true, false)) {
                conversationService.cancelConversation(CONVERSATION_ID, ControlSignal.CANCEL_GRACEFUL, "user");
                throw OUTAGE;
            }
            return cas(inv.getArgument(1), inv.getArgument(2));
        }).when(conversationMemoryStore).compareAndSetState(CONVERSATION_ID, ConversationState.IN_PROGRESS, ConversationState.EXECUTION_INTERRUPTED);

        runDeferred();

        assertEquals(ConversationState.EXECUTION_INTERRUPTED, stored.get());
        assertFalse(conversationService.mayHaveLiveTurn(CONVERSATION_ID));
        stored.set(ConversationState.AWAITING_HUMAN);
        conversationService.resumeConversation(CONVERSATION_ID, timeoutDecision(), null);
        runDeferred();
        assertEquals(ConversationState.IN_PROGRESS, stored.get());
    }

    // ─── automatic decisions that cannot be applied ───

    // ─── a cancel against a claim, and a refused resume against its successor ───

    @Test
    @DisplayName("a cancel cannot land between a resume's check for one and its claim: it is not confirmed and then run over")
    void aCancelCannotSlipBetweenTheCheckAndTheClaim() throws Exception {
        statefulStore();
        var live = new AtomicReference<IConversationMemory>();
        stubOutage((memory, renderer) -> live.set(memory));
        conversationService.resumeConversation(CONVERSATION_ID, timeoutDecision(), mock(ConversationResponseHandler.class));
        submittedResume().call();
        assertEquals(1, deferred.size(), "the pause of the failed resume is still owed");
        // The restore committed although it was reported as failed: the pause is open.
        storeDown.set(false);
        stored.set(ConversationState.AWAITING_HUMAN);

        // The interleaving: the second decision has checked for a cancel and is about
        // to
        // claim; the cancel runs now. It either finishes, or waits for the claim.
        var outcome = new AtomicReference<CancelOutcome>();
        var cancel = new Thread(() -> {
            try {
                outcome.set(conversationService.cancelLocalTurn(CONVERSATION_ID, live.get(), "user"));
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
        doAnswer(inv -> {
            cancel.start();
            long giveUp = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (cancel.isAlive() && cancel.getState() != Thread.State.BLOCKED && System.nanoTime() < giveUp) {
                Thread.onSpinWait();
            }
            return cas(inv.getArgument(1), inv.getArgument(2));
        }).when(conversationMemoryStore).compareAndSetState(CONVERSATION_ID, ConversationState.AWAITING_HUMAN,
                ConversationState.IN_PROGRESS);
        clearInvocations(conversationCoordinator);

        conversationService.resumeConversation(CONVERSATION_ID, timeoutDecision(), mock(ConversationResponseHandler.class));
        cancel.join(10_000);

        verify(conversationCoordinator).submitInOrder(eq(CONVERSATION_ID), any());
        assertEquals(CancelOutcome.NOTHING_TO_CANCEL, outcome.get(), "the decision runs, so the cancel must not be confirmed");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("cluster: a resume refused because another node holds the conversation leaves that node's IN_PROGRESS alone")
    void aRefusedResumeDoesNotWriteOverItsSuccessor(boolean cancelled) throws Exception {
        statefulStore();
        stubPipeline((memory, renderer) -> fail("must not run"));
        conversationService.resumeConversation(CONVERSATION_ID, timeoutDecision(), mock(ConversationResponseHandler.class));
        if (cancelled) {
            doThrow(OUTAGE).when(conversationMemoryStore).getConversationState(CONVERSATION_ID);
            assertThrows(RuntimeException.class,
                    () -> conversationService.cancelConversation(CONVERSATION_ID, ControlSignal.CANCEL_GRACEFUL, "user"));
            doAnswer(inv -> stored.get()).when(conversationMemoryStore).getConversationState(CONVERSATION_ID);
        }
        // Another node took the conversation over: its fence is higher, so the store
        // admits no write under this resume's, and IN_PROGRESS is its turn's.
        LeaseHandle lease = mock(LeaseHandle.class);
        when(lease.fence()).thenReturn(7L);
        when(lease.fenceEstablished()).thenReturn(true);
        doReturn(9L).when(conversationMemoryStore).raiseFence(CONVERSATION_ID, 7L);
        doReturn(false).when(conversationMemoryStore).compareAndSetStateFenced(eq(CONVERSATION_ID), any(), any(), anyLong());
        Callable<Void> task = submittedResume();
        ((ILeaseAwareTask) task).bindLease(lease);

        task.call();

        assertEquals(ConversationState.IN_PROGRESS, stored.get(), history.toString());
        verify(conversationMemoryStore, never()).compareAndSetState(eq(CONVERSATION_ID), eq(ConversationState.IN_PROGRESS), any());
        verify(conversationMemoryStore).compareAndSetStateFenced(CONVERSATION_ID, ConversationState.IN_PROGRESS,
                cancelled ? ConversationState.EXECUTION_INTERRUPTED : ConversationState.AWAITING_HUMAN, 7L);
    }

    private double notApplied(String reason) {
        return meters.find("eddi_hitl_decision_not_applied").tag("reason", reason).counters().stream().mapToDouble(c -> c.count()).sum();
    }

    private ScheduleConfiguration rowAfterAFailedDecision(int earlier, String decidedBy) throws Exception {
        var row = row(true);
        if (earlier > 0) {
            row.getMetadata().put(ConversationHitlService.METADATA_UNAPPLIED_KEY, earlier);
        }
        when(scheduleStore.readSchedulesByName(eq("hitl-timeout-" + CONVERSATION_ID), anyInt())).thenReturn(List.of(row));
        doReturn(true).when(conversationMemoryStore).compareAndSetState(CONVERSATION_ID, ConversationState.IN_PROGRESS,
                ConversationState.AWAITING_HUMAN);
        stubResumeThatFails(new JournalFailedException("outage", new RuntimeException("permission denied for table hitl_tool_execution_journal")));
        var decision = timeoutDecision();
        decision.setDecidedBy(decidedBy);
        conversationService.resumeConversation(CONVERSATION_ID, decision, null);
        runSubmittedResume();
        ArgumentCaptor<ScheduleConfiguration> armed = ArgumentCaptor.captor();
        verify(scheduleStore).createSchedule(armed.capture());
        return armed.getValue();
    }

    @ParameterizedTest
    @CsvSource({"0, 1, 2", "1, 2, 4", "3, 4, 16", "5, 6, 60", "6, 7, 60"})
    @DisplayName("each automatic decision that could not be applied waits longer before the next one")
    void automaticDecisionsBackOff(int earlier, int count, long minutes) throws Exception {
        Instant before = Instant.now();

        var armed = rowAfterAFailedDecision(earlier, "system:timeout");

        assertTrue(armed.isEnabled());
        assertEquals(count, armed.getMetadata().get(ConversationHitlService.METADATA_UNAPPLIED_KEY));
        assertFalse(armed.getNextFire().isBefore(before.plus(minutes, ChronoUnit.MINUTES)), "due " + armed.getNextFire());
        assertTrue(armed.getNextFire().isBefore(before.plus(minutes + 1, ChronoUnit.MINUTES)), "due " + armed.getNextFire());
        assertEquals(1, notApplied("store_failed"));
    }

    @Test
    @DisplayName("after the last one the timeout stays switched off, which the recovery respects, and the pause waits for a person")
    void automaticDecisionsStop() throws Exception {
        when(auditLedgerService.isEnabled()).thenReturn(true);

        var armed = rowAfterAFailedDecision(ConversationHitlService.MAX_UNAPPLIED_TIMEOUT_DECISIONS - 1, "system:timeout");

        assertFalse(armed.isEnabled());
        assertNotNull(armed.getNextFire(), "a row without one would count as completed, and be re-armed");
        verify(conversationMemoryStore).compareAndSetState(CONVERSATION_ID, ConversationState.IN_PROGRESS, ConversationState.AWAITING_HUMAN);
        ArgumentCaptor<AuditEntry> entries = ArgumentCaptor.captor();
        verify(auditLedgerService, atLeastOnce()).submit(entries.capture());
        var entry = entries.getAllValues().stream().filter(e -> "hitl.decision.not_applied".equals(e.taskId())).toList();
        assertEquals(1, entry.size());
        assertEquals("store_failed", entry.getFirst().output().get("reason"));
        assertEquals("system:timeout", entry.getFirst().output().get("decidedBy"));
        assertEquals(true, entry.getFirst().output().get("automaticDecisionsStopped"));

        // What the recovery makes of that row: nothing.
        clearInvocations(scheduleStore);
        when(scheduleStore.readSchedulesByName(eq("hitl-timeout-" + CONVERSATION_ID), anyInt())).thenReturn(List.of(armed));
        recovery.runClusterRecovery(id -> true);
        verify(scheduleStore, never()).createSchedule(any());
    }

    @Test
    @DisplayName("a person's failed decision counts as none of the automatic ones and does not reset them either")
    void aPersonsDecisionKeepsTheCount() throws Exception {
        var armed = rowAfterAFailedDecision(3, "reviewer-1");

        assertEquals(3, armed.getMetadata().get(ConversationHitlService.METADATA_UNAPPLIED_KEY));
        assertTrue(armed.isEnabled());
    }

    // ─── what the client hears while the resume is not over ───

    @Test
    @DisplayName("a step that ends the conversation and then fails on the journal is not reported as ended")
    void anEndThatIsNotStoredIsNotReported() throws Exception {
        statefulStore();
        stubPipeline((memory, renderer) -> {
            memory.setConversationState(ConversationState.ENDED);
            renderer.renderOutput(memory);
            throw new LifecycleException("Error while executing lifecycle!", new JournalFailedException("outage", OUTAGE));
        });
        var handler = mock(ConversationResponseHandler.class);
        conversationService.resumeConversation(CONVERSATION_ID, timeoutDecision(), handler);

        submittedResume().call();

        assertEquals(ConversationState.AWAITING_HUMAN, skipped(handler).getConversationState());
        assertEquals(ConversationState.AWAITING_HUMAN, stored.get());
        verify(conversationStateCache, never()).put(CONVERSATION_ID, ConversationState.ENDED);
    }

    @ParameterizedTest
    @CsvSource({"READY", "ENDED"})
    @DisplayName("a resume that finishes is answered as soon as the pipeline has returned, before it is stored")
    void aFinishedResumeIsAnsweredAtOnce(ConversationState outcome) throws Exception {
        statefulStore();
        var handler = mock(ConversationResponseHandler.class);
        stubPipeline((memory, renderer) -> {
            memory.setConversationState(outcome);
            renderer.renderOutput(memory);
            verify(handler, never()).onComplete(any());
        });
        doAnswer(inv -> {
            assertEquals(ConversationState.IN_PROGRESS, stored.get());
            return null;
        }).when(handler).onComplete(any());
        conversationService.resumeConversation(CONVERSATION_ID, timeoutDecision(), handler);

        submittedResume().call();

        verify(handler, times(1)).onComplete(argThat(snapshot -> snapshot.getConversationState() == outcome));
        verify(handler, never()).onSkipped(any());
        assertEquals(outcome, stored.get());
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("an Error under a resume: the client hears ERROR, once, after it was stored, and never the READY that was rendered")
    void anErrorIsAnsweredAfterItIsStored() throws Exception {
        statefulStore();
        doAnswer(inv -> {
            stored.set(inv.getArgument(1));
            return null;
        }).when(conversationMemoryStore).setConversationState(eq(CONVERSATION_ID), any());
        when(runtime.submitCallable(any(Callable.class), any(IRuntime.IFinishedExecution.class), any())).thenAnswer(invocation -> {
            IRuntime.IFinishedExecution<Object> listener = invocation.getArgument(1);
            try {
                ((Callable<Object>) invocation.getArgument(0)).call();
                return fail("the Error must reach the runtime");
            } catch (StackOverflowError e) {
                listener.onFailure(e);
                return CompletableFuture.failedFuture(e);
            }
        });
        stubPipeline((memory, renderer) -> {
            memory.setConversationState(ConversationState.READY);
            renderer.renderOutput(memory);
            throw new StackOverflowError("fixture");
        });
        var handler = mock(ConversationResponseHandler.class);
        var storedWhenAnswered = new AtomicReference<ConversationState>();
        doAnswer(inv -> {
            storedWhenAnswered.set(stored.get());
            return null;
        }).when(handler).onComplete(any());
        conversationService.resumeConversation(CONVERSATION_ID, timeoutDecision(), handler);

        submittedResume().call();

        verify(handler, times(1)).onComplete(argThat(snapshot -> snapshot.getConversationState() == ConversationState.ERROR));
        verify(handler, never()).onSkipped(any());
        assertEquals(ConversationState.ERROR, storedWhenAnswered.get());
        assertEquals(ConversationState.ERROR, stored.get());
    }

    private void assertStoredAndAnsweredAsError(ConversationResponseHandler handler) throws Exception {
        ArgumentCaptor<ConversationMemorySnapshot> stored = ArgumentCaptor.forClass(ConversationMemorySnapshot.class);
        verify(conversationMemoryStore).storeConversationMemorySnapshotIfState(stored.capture(), eq(ConversationState.IN_PROGRESS));
        assertEquals(ConversationState.ERROR, stored.getValue().getConversationState());
        verify(handler, times(1)).onComplete(argThat(snapshot -> snapshot.getConversationState() == ConversationState.ERROR));
        verify(handler, never()).onSkipped(any());
        verify(scheduleStore, never()).createSchedule(any());
    }

    /**
     * The resumed pipeline as {@code Conversation.resume} leaves it after a
     * failure: the bookmark cleared, the state ERROR, the output rendered, the
     * cause thrown.
     */
    private void resumeThatFails(RuntimeException failure, ConversationResponseHandler handler) throws Exception {
        submitResumeThatFails(failure, handler);
        runSubmittedResume();
    }

    private void submitResumeThatFails(RuntimeException failure, ConversationResponseHandler handler) throws Exception {
        stubResumeThatFails(failure);
        conversationService.resumeConversation(CONVERSATION_ID, timeoutDecision(), handler);
    }

    private void stubResumeThatFails(RuntimeException failure) throws Exception {
        doReturn(true).when(conversationMemoryStore).compareAndSetState(CONVERSATION_ID, ConversationState.AWAITING_HUMAN,
                ConversationState.IN_PROGRESS);
        doAnswer(inv -> pausedSnapshot(ConversationState.AWAITING_HUMAN, PAUSED_AT)).when(conversationMemoryStore)
                .loadConversationMemorySnapshot(CONVERSATION_ID);
        stubPipeline((memory, renderer) -> {
            memory.setConversationState(ConversationState.ERROR);
            renderer.renderOutput(memory);
            throw new LifecycleException("Error while executing lifecycle!", failure);
        });
    }

    /** What {@code Conversation.resume} does once it has cleared the bookmark. */
    private interface Pipeline {
        void run(IConversationMemory memory, IConversation.IConversationOutputRenderer renderer) throws Exception;
    }

    private IConversation stubPipeline(Pipeline pipeline) throws Exception {
        IAgent agent = mock(IAgent.class);
        IConversation conversation = mock(IConversation.class);
        doReturn(agent).when(agentFactory).getAgent(ENV, AGENT_ID, AGENT_VERSION);
        var memoryRef = new AtomicReference<IConversationMemory>();
        var renderer = new AtomicReference<IConversation.IConversationOutputRenderer>();
        doAnswer(inv -> {
            memoryRef.set(inv.getArgument(0));
            renderer.set(inv.getArgument(2));
            return conversation;
        }).when(agent).continueConversation(any(IConversationMemory.class), any(), any());
        doAnswer(inv -> {
            var memory = memoryRef.get();
            memory.setHitlTimeoutPolicy(null);
            memory.setHitlApprovalTimeout(null);
            memory.setHitlPausedAt(null);
            pipeline.run(memory, renderer.get());
            return null;
        }).when(conversation).resume(any(HitlDecision.class));
        return conversation;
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
