/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.hitl.HitlTimeoutPolicy;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.api.IConversationService.ConversationResponseHandler;
import ai.labs.eddi.engine.api.IConversationService.StreamingResponseHandler;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.caching.ICache;
import ai.labs.eddi.engine.caching.ICacheFactory;
import ai.labs.eddi.engine.cluster.lease.LeaseHandle;
import ai.labs.eddi.engine.gdpr.GdprComplianceService;
import ai.labs.eddi.engine.lifecycle.IConversation;
import ai.labs.eddi.engine.lifecycle.IConversation.IConversationOutputRenderer;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision.HitlVerdict;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.ConcurrentConversationModificationException;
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
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.runtime.ExecutionAbandonedException;
import ai.labs.eddi.engine.runtime.IAgent;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.runtime.IConversationCoordinator;
import ai.labs.eddi.engine.runtime.IConversationSetup;
import ai.labs.eddi.engine.runtime.ILeaseAwareTask;
import ai.labs.eddi.engine.runtime.IRuntime;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import ai.labs.eddi.engine.tenancy.model.QuotaCheckResult;
import ai.labs.eddi.modules.llm.impl.StandaloneDynamicAgents;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Pins the ordering contract between a PAUSED turn's persistence and the moment
 * its client is told about it.
 * <p>
 * The bug: the completion callback fired from inside the pipeline, so the sync
 * response / streaming {@code done} reached the client BEFORE the runtime's
 * {@code onComplete} committed the {@code AWAITING_HUMAN} pause. A client that
 * reacted by reading {@code approval-status} found no pause (state READY or
 * IN_PROGRESS, empty pause id, no details) — the Manager rendered an approvable
 * card with nothing in it. The contract: a turn that ends AWAITING_HUMAN is
 * delivered only after the commit outcome is known, with the state the store
 * really holds, and exactly once on every path.
 * <p>
 * Since every say turn is answered only once it is stored (A1, see
 * {@code ConversationService#completeTurn}), the same order holds for turns
 * that do not pause: the write first, then the answer. A turn whose persistence
 * step never ran — the runtime routed it to {@code onFailure} — is not stored,
 * so its caller is told {@code TURN_NOT_STORED} ({@code outcome_unknown}),
 * neither the pause nor a {@code READY} answer. The HITL resume path is not
 * covered by A1 and still answers a settled resume before its write
 * ({@link ResumeRePause#settled_deliveredImmediately}).
 */
class PausedTurnDeliveryOrderTest {

    private static final Environment ENV = Environment.production;
    private static final String AGENT_ID = "agent-order";
    private static final int AGENT_VERSION = 1;
    private static final String CONVERSATION_ID = "conv-order-1";
    private static final String USER_ID = "user-order";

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

    private ConversationService conversationService;
    private SimpleMeterRegistry meterRegistry;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        doReturn(conversationStateCache).when(cacheFactory).getCache("conversationState", ConversationService.CONVERSATION_STATE_CACHE_TTL);
        doReturn(new HashMap<String, String>()).when(contextLogger).createLoggingContext(any(), any(), any(), any());
        meterRegistry = new SimpleMeterRegistry();
        conversationService = new ConversationService(
                agentFactory, conversationMemoryStore, conversationDescriptorStore,
                userMemoryStore, conversationCoordinator, conversationSetup,
                cacheFactory, runtime, contextLogger, auditLedgerService,
                gdprComplianceService, tenantQuotaService, scheduleStore, agentStore,
                jsonSerialization,
                meterRegistry, ConversationServiceTestFixtures.hitlResumeEvent(), new CallerIdentityContext(null, null), 30);
    }

    // =========================================================================
    // say() / sayStreaming()
    // =========================================================================

    /**
     * One say turn wired end to end: the pipeline mock sets the memory state and
     * fires the completion renderer exactly as {@code Conversation.runStep}'s
     * {@code finally} does.
     */
    private final class SayTurn {
        final AtomicReference<IConversationMemory> memory = new AtomicReference<>();
        final AtomicReference<IConversationOutputRenderer> renderer = new AtomicReference<>();
        final IConversation conversation = mock(IConversation.class);
        Callable<Void> queuedTurn;

        SayTurn(ConversationState pipelineEndState) throws Exception {
            doReturn(snapshot(ConversationState.READY, null)).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            doReturn(QuotaCheckResult.OK).when(tenantQuotaService).acquireApiCallSlot();
            doReturn(ConversationState.READY).when(conversationMemoryStore).getConversationState(CONVERSATION_ID);
            IAgent agent = mock(IAgent.class);
            doReturn(agent).when(agentFactory).getAgent(ENV, AGENT_ID, AGENT_VERSION);
            doReturn(false).when(conversation).isEnded();
            doAnswer(inv -> {
                memory.set(inv.getArgument(0));
                renderer.set(inv.getArgument(2));
                return conversation;
            }).when(agent).continueConversation(any(IConversationMemory.class), any(), any());
            doAnswer(inv -> {
                memory.get().setConversationState(pipelineEndState);
                renderer.get().renderOutput(memory.get());
                return null;
            }).when(conversation).say(anyString(), any());
            stubRuntimeInline(null);
        }

        void sayAndRun(ConversationResponseHandler handler) throws Exception {
            conversationService.say(ENV, AGENT_ID, CONVERSATION_ID, false, true, List.of(), new InputData("go", Map.of()), false, handler);
            runQueued();
        }

        void sayStreamingAndRun(StreamingResponseHandler handler) throws Exception {
            conversationService.sayStreaming(ENV, AGENT_ID, CONVERSATION_ID, false, true, List.of(), new InputData("go", Map.of()), handler);
            runQueued();
        }

        private void runQueued() throws Exception {
            @SuppressWarnings("unchecked")
            ArgumentCaptor<Callable<Void>> captor = ArgumentCaptor.forClass(Callable.class);
            verify(conversationCoordinator).submitInOrder(eq(CONVERSATION_ID), captor.capture());
            queuedTurn = captor.getValue();
            queuedTurn.call();
        }
    }

    /**
     * A scheduled occurrence's turn (a permanent key): its caller records the
     * occurrence done on what it is told, and so does a retry that joined the turn
     * through the idempotency service. Told before the write, a write that then
     * failed left the occurrence COMPLETED with no stored turn and no retry.
     */
    /**
     * The turn as {@code mayHaveLiveTurn} sees it, at each point where a reset
     * could read it. A turn is registered in flight only after the runner's guards;
     * until then the stored state reads READY and nothing else told the reset that
     * a turn of the conversation was already committed to running.
     */
    @Nested
    @DisplayName("mayHaveLiveTurn")
    class LiveTurnProbe {

        @Test
        @DisplayName("sees a turn from its admission on: queued, past the guards before it is registered, and not after it ended")
        void seesTheTurnFromAdmissionToEnd() throws Exception {
            var turn = new SayTurn(ConversationState.READY);
            AtomicBoolean running = new AtomicBoolean();
            AtomicBoolean sawTheGuard = new AtomicBoolean();
            AtomicBoolean liveAtTheGuard = new AtomicBoolean(true);
            // The guard's state read: the turn has passed the caller-gone check and is
            // not yet registered in flight.
            doAnswer(inv -> {
                if (running.get() && !inFlight().containsKey(CONVERSATION_ID)) {
                    sawTheGuard.set(true);
                    liveAtTheGuard.compareAndSet(true, conversationService.mayHaveLiveTurn(CONVERSATION_ID));
                }
                return ConversationState.READY;
            }).when(conversationMemoryStore).getConversationState(CONVERSATION_ID);
            ConversationResponseHandler handler = mock(ConversationResponseHandler.class);

            conversationService.say(ENV, AGENT_ID, CONVERSATION_ID, false, true, List.of(), new InputData("go", Map.of()), false, handler);
            assertTrue(conversationService.mayHaveLiveTurn(CONVERSATION_ID), "queued: admitted, not run yet");
            running.set(true);
            turn.runQueued();
            running.set(false);

            assertTrue(sawTheGuard.get(), "the window this closes: the guard reads the store before the turn is registered in flight");
            assertTrue(liveAtTheGuard.get(), "and the turn is already visible as live there");
            assertTrue(!conversationService.mayHaveLiveTurn(CONVERSATION_ID), "the turn ended");
        }

        @Test
        @DisplayName("an abandoned body that keeps running keeps the conversation live until it stops")
        void abandonedBodyKeepsItLive() {
            ConversationService.ProcessingTurn turn = conversationService.admitTurn(CONVERSATION_ID);
            assertTrue(conversationService.mayHaveLiveTurn(CONVERSATION_ID));
            turn.handPermitToBody();
            turn.finish();
            assertTrue(conversationService.mayHaveLiveTurn(CONVERSATION_ID), "the body still runs");
            turn.returnPermit();
            assertTrue(!conversationService.mayHaveLiveTurn(CONVERSATION_ID));
        }

        @SuppressWarnings("unchecked")
        private Map<String, IConversationMemory> inFlight() throws Exception {
            var field = ConversationService.class.getDeclaredField("inFlightConversations");
            field.setAccessible(true);
            return (Map<String, IConversationMemory>) field.get(conversationService);
        }
    }

    /**
     * Ending a conversation (a schedule's reset or delete) is a task of the
     * conversation's own turn queue, ordered against its turns, with no provisional
     * end to take back. Each order of the three actors is driven by running the
     * queued tasks by hand.
     */
    @Nested
    @DisplayName("endInTurnOrder")
    class EndInTurnOrder {

        private final AtomicReference<ConversationState> stored = new AtomicReference<>(ConversationState.READY);

        private List<Callable<Void>> queued(int count) {
            @SuppressWarnings("unchecked")
            ArgumentCaptor<Callable<Void>> captor = ArgumentCaptor.forClass(Callable.class);
            verify(conversationCoordinator, times(count)).submitInOrder(eq(CONVERSATION_ID), captor.capture());
            return captor.getAllValues();
        }

        private void storeFollowsCompareAndSet() throws Exception {
            doAnswer(inv -> stored.get()).when(conversationMemoryStore).getConversationState(CONVERSATION_ID);
            doAnswer(inv -> stored.compareAndSet(inv.getArgument(1), inv.getArgument(2))).when(conversationMemoryStore)
                    .compareAndSetState(eq(CONVERSATION_ID), any(), any());
        }

        @Test
        @DisplayName("an explicit end that lands before the queued end runs is left alone: nothing writes READY back")
        void explicitEndFirst_isNotReverted() throws Exception {
            storeFollowsCompareAndSet();
            var ended = conversationService.endInTurnOrder(CONVERSATION_ID, EnumSet.of(ConversationState.READY));
            // The user ends the conversation while the schedule's end is still queued.
            stored.set(ConversationState.ENDED);

            queued(1).get(0).call();

            assertEquals(false, ended.get());
            assertEquals(ConversationState.ENDED, stored.get());
            verify(conversationMemoryStore, never()).compareAndSetState(eq(CONVERSATION_ID), eq(ConversationState.ENDED), any());
        }

        @SuppressWarnings("unchecked")
        private StandaloneDynamicAgents standalone() {
            StandaloneDynamicAgents standalone = mock(StandaloneDynamicAgents.class);
            Instance<StandaloneDynamicAgents> instance = mock(Instance.class);
            doReturn(true).when(instance).isResolvable();
            doReturn(standalone).when(instance).get();
            conversationService.standaloneDynamicAgents = instance;
            return standalone;
        }

        @Test
        @DisplayName("a scheduled end that writes ENDED tears down the conversation's standalone sub-agents, after answering")
        void endedTearsDownStandaloneSubAgents() throws Exception {
            storeFollowsCompareAndSet();
            StandaloneDynamicAgents standalone = standalone();
            var ended = conversationService.endInTurnOrder(CONVERSATION_ID, EnumSet.of(ConversationState.READY));
            doAnswer(inv -> {
                assertTrue(ended.isDone(), "the end is answered before the teardown runs");
                return null;
            }).when(standalone).cleanup(CONVERSATION_ID);

            queued(1).get(0).call();

            assertEquals(true, ended.get());
            assertEquals(ConversationState.ENDED, stored.get());
            verify(standalone).cleanup(CONVERSATION_ID);
        }

        @Test
        @DisplayName("an end that does not write ENDED tears nothing down; a failing teardown does not undo the end")
        void notEndedTearsNothingDown() throws Exception {
            storeFollowsCompareAndSet();
            StandaloneDynamicAgents standalone = standalone();
            var notEnded = conversationService.endInTurnOrder(CONVERSATION_ID, EnumSet.of(ConversationState.IN_PROGRESS));

            queued(1).get(0).call();

            assertEquals(false, notEnded.get());
            verify(standalone, never()).cleanup(anyString());

            doThrow(new IllegalStateException("agent store down")).when(standalone).cleanup(CONVERSATION_ID);
            var ended = conversationService.endInTurnOrder(CONVERSATION_ID, EnumSet.of(ConversationState.READY));
            queued(2).get(1).call();
            assertEquals(true, ended.get());
        }

        private LeaseHandle lease(long fence, boolean lost) {
            LeaseHandle lease = mock(LeaseHandle.class);
            doReturn(fence).when(lease).fence();
            doReturn(lost).when(lease).isLost();
            doReturn(true).when(lease).fenceEstablished();
            return lease;
        }

        @Test
        @DisplayName("cluster: the end is lease-aware; a lost lease writes nothing")
        void lostLease_writesNothing() throws Exception {
            storeFollowsCompareAndSet();
            var ended = conversationService.endInTurnOrder(CONVERSATION_ID, EnumSet.of(ConversationState.READY));
            Callable<Void> task = queued(1).get(0);
            assertTrue(task instanceof ILeaseAwareTask, "the coordinator binds a lease only to a lease-aware task");
            ((ILeaseAwareTask) task).bindLease(lease(7L, true));

            task.call();

            assertEquals(false, ended.get());
            verify(conversationMemoryStore, never()).compareAndSetState(any(), any(), any());
            verify(conversationMemoryStore, never()).compareAndSetStateFenced(any(), any(), any(), anyLong());
            assertEquals(ConversationState.READY, stored.get());
        }

        @Test
        @DisplayName("cluster: a fence another holder raised above this lease's refuses the end before it reads")
        void fenceRefused_writesNothing() throws Exception {
            storeFollowsCompareAndSet();
            doReturn(9L).when(conversationMemoryStore).raiseFence(CONVERSATION_ID, 7L);
            var ended = conversationService.endInTurnOrder(CONVERSATION_ID, EnumSet.of(ConversationState.READY));
            Callable<Void> task = queued(1).get(0);
            ((ILeaseAwareTask) task).bindLease(lease(7L, false));

            task.call();

            assertEquals(false, ended.get());
            verify(conversationMemoryStore, never()).compareAndSetState(any(), any(), any());
            verify(conversationMemoryStore, never()).compareAndSetStateFenced(any(), any(), any(), anyLong());
            verify(conversationMemoryStore, never()).getConversationState(CONVERSATION_ID);
        }

        @Test
        @DisplayName("cluster: with the lease held, ENDED is written fenced to it, never unfenced")
        void heldLease_writesFenced() throws Exception {
            storeFollowsCompareAndSet();
            doReturn(0L).when(conversationMemoryStore).raiseFence(CONVERSATION_ID, 7L);
            doReturn(true).when(conversationMemoryStore).compareAndSetStateFenced(CONVERSATION_ID, ConversationState.READY,
                    ConversationState.ENDED, 7L);
            var ended = conversationService.endInTurnOrder(CONVERSATION_ID, EnumSet.of(ConversationState.READY));
            Callable<Void> task = queued(1).get(0);
            ((ILeaseAwareTask) task).bindLease(lease(7L, false));

            task.call();

            assertEquals(true, ended.get());
            verify(conversationMemoryStore).compareAndSetStateFenced(CONVERSATION_ID, ConversationState.READY, ConversationState.ENDED, 7L);
            verify(conversationMemoryStore, never()).compareAndSetState(any(), any(), any());
        }

        /**
         * The lease arrives with fence 7 while the document carries 9 from another
         * holder: confirmed, the raise lifts both to 10, and the end must write with 10
         * — the original 7 would be refused, or fence out nothing.
         */
        @Test
        @DisplayName("cluster: a lease below the document's fence is lifted, and the end writes with the lifted fence")
        void leaseBelowTheDocumentsFence_writesWithTheLiftedFence() throws Exception {
            storeFollowsCompareAndSet();
            doReturn(9L).when(conversationMemoryStore).raiseFence(CONVERSATION_ID, 7L);
            doReturn(true).when(conversationMemoryStore).liftFence(CONVERSATION_ID, 9L, 10L);
            doReturn(true).when(conversationMemoryStore).compareAndSetStateFenced(CONVERSATION_ID, ConversationState.READY,
                    ConversationState.ENDED, 10L);
            AtomicReference<Long> fence = new AtomicReference<>(7L);
            LeaseHandle lease = mock(LeaseHandle.class);
            doAnswer(inv -> fence.get()).when(lease).fence();
            doReturn(false).when(lease).isLost();
            doReturn(true).when(lease).confirmHeld();
            doAnswer(inv -> {
                fence.set(inv.getArgument(0));
                return null;
            }).when(lease).liftFence(anyLong());
            var ended = conversationService.endInTurnOrder(CONVERSATION_ID, EnumSet.of(ConversationState.READY));
            Callable<Void> task = queued(1).get(0);
            ((ILeaseAwareTask) task).bindLease(lease);

            task.call();

            assertEquals(true, ended.get());
            verify(conversationMemoryStore).compareAndSetStateFenced(CONVERSATION_ID, ConversationState.READY, ConversationState.ENDED, 10L);
            verify(conversationMemoryStore, never()).compareAndSetStateFenced(any(), any(), any(), eq(7L));
        }

        @Test
        @DisplayName("a turn queued after the end finds the conversation ended and does not run")
        void turnQueuedAfterTheEnd_isSkipped() throws Exception {
            var turn = new SayTurn(ConversationState.READY);
            storeFollowsCompareAndSet();
            var ended = conversationService.endInTurnOrder(CONVERSATION_ID, EnumSet.of(ConversationState.READY));
            ConversationResponseHandler handler = mock(ConversationResponseHandler.class);
            conversationService.say(ENV, AGENT_ID, CONVERSATION_ID, false, true, List.of(), new InputData("go", Map.of()), false, handler);

            List<Callable<Void>> tasks = queued(2);
            tasks.get(0).call();
            tasks.get(1).call();

            assertEquals(true, ended.get());
            verify(turn.conversation, never()).say(anyString(), any());
            verify(conversationMemoryStore, never()).storeConversationMemorySnapshot(any());
        }

        @Test
        @DisplayName("a turn queued before the end runs first; the end then finds it idle and ends it")
        void turnQueuedBeforeTheEnd_runsFirst() throws Exception {
            var turn = new SayTurn(ConversationState.READY);
            storeFollowsCompareAndSet();
            ConversationResponseHandler handler = mock(ConversationResponseHandler.class);
            conversationService.say(ENV, AGENT_ID, CONVERSATION_ID, false, true, List.of(), new InputData("go", Map.of()), false, handler);
            var ended = conversationService.endInTurnOrder(CONVERSATION_ID, EnumSet.of(ConversationState.READY));

            List<Callable<Void>> tasks = queued(2);
            tasks.get(0).call();
            assertTrue(!ended.isDone(), "decided only when its turn comes");
            tasks.get(1).call();

            verify(turn.conversation).say(anyString(), any());
            assertEquals(true, ended.get());
            assertEquals(ConversationState.ENDED, stored.get());
        }
    }

    /**
     * A timed-out fire's stop against a turn ending in a pause, in both orders. The
     * post-commit cancel check turns a committed pause into EXECUTION_INTERRUPTED;
     * a stop that could land after the commit began would withdraw an approval
     * stored with the occurrence's key.
     */
    @Nested
    @DisplayName("scheduled stop vs pause commit")
    class ScheduledStopVersusPause {

        @Test
        @DisplayName("a stop arriving while the pause is being stored is refused: the pause stays, nothing is converted")
        void stopDuringTheCommit_isRefused() throws Exception {
            var turn = new SayTurn(ConversationState.AWAITING_HUMAN);
            AtomicBoolean stopAccepted = new AtomicBoolean(true);
            doAnswer(inv -> {
                // The fire gives up exactly here: the pause write is in progress.
                stopAccepted.set(turn.memory.get().requestScheduledStop());
                return true;
            }).when(conversationMemoryStore).storeConversationMemorySnapshotIfState(any(), eq(ConversationState.READY));
            ConversationResponseHandler handler = mock(ConversationResponseHandler.class);

            turn.sayAndRun(handler);

            assertTrue(!stopAccepted.get(), "the stop must not be accepted once the pause commit began");
            verify(conversationMemoryStore, never()).compareAndSetState(any(), any(), any());
            ArgumentCaptor<SimpleConversationMemorySnapshot> delivered = ArgumentCaptor.forClass(SimpleConversationMemorySnapshot.class);
            verify(handler, times(1)).onComplete(delivered.capture());
            assertEquals(ConversationState.AWAITING_HUMAN, delivered.getValue().getConversationState());
        }

        @Test
        @DisplayName("a stop arriving before the pipeline finished stops the turn: no pause is stored")
        void stopBeforeTheCommit_stopsTheTurn() throws Exception {
            var turn = new SayTurn(ConversationState.AWAITING_HUMAN);
            AtomicBoolean stopAccepted = new AtomicBoolean();
            doAnswer(inv -> {
                stopAccepted.set(turn.memory.get().requestScheduledStop());
                turn.memory.get().setConversationState(ConversationState.AWAITING_HUMAN);
                turn.renderer.get().renderOutput(turn.memory.get());
                return null;
            }).when(turn.conversation).say(anyString(), any());
            ConversationResponseHandler handler = mock(ConversationResponseHandler.class);

            turn.sayAndRun(handler);

            assertTrue(stopAccepted.get());
            verify(conversationMemoryStore, never()).storeConversationMemorySnapshotIfState(any(), any());
        }
    }

    @Nested
    @DisplayName("scheduled occurrence turn")
    class ScheduledOccurrenceTurn {

        private void sayScheduled(SayTurn turn, ConversationResponseHandler handler) throws Exception {
            var idempotency = new TurnIdempotencyService(600, 60, new SimpleMeterRegistry());
            var field = ConversationService.class.getDeclaredField("turnIdempotency");
            field.setAccessible(true);
            field.set(conversationService, idempotency);
            var input = new InputData("go", Map.of());
            input.setIdempotencyKey("schedule:sched-1@1000");
            input.setIdempotencyKeyPermanent(true);
            conversationService.say(ENV, AGENT_ID, CONVERSATION_ID, false, true, List.of(), input, false, handler);
            turn.runQueued();
        }

        @Test
        @DisplayName("is answered only after its write, with the stored state")
        void deliveredAfterTheWrite() throws Exception {
            var turn = new SayTurn(ConversationState.READY);
            ConversationResponseHandler handler = mock(ConversationResponseHandler.class);
            AtomicBoolean answeredBeforeTheWrite = new AtomicBoolean();
            doAnswer(inv -> {
                answeredBeforeTheWrite.set(!mockingDetails(handler).getInvocations().isEmpty());
                return CONVERSATION_ID;
            }).when(conversationMemoryStore).storeConversationMemorySnapshot(any());

            sayScheduled(turn, handler);

            assertTrue(!answeredBeforeTheWrite.get(), "the fire must not hear of the turn before it is stored");
            ArgumentCaptor<SimpleConversationMemorySnapshot> delivered = ArgumentCaptor.forClass(SimpleConversationMemorySnapshot.class);
            verify(handler, times(1)).onComplete(delivered.capture());
            assertEquals(ConversationState.READY, delivered.getValue().getConversationState());
        }

        @Test
        @DisplayName("whose write failed is answered ERROR, once, so the fire is retried")
        void writeFailed_isAnsweredError() throws Exception {
            var turn = new SayTurn(ConversationState.READY);
            doAnswer(inv -> {
                throw new IResourceStore.ResourceStoreException("db down");
            }).when(conversationMemoryStore).storeConversationMemorySnapshot(any());
            ConversationResponseHandler handler = mock(ConversationResponseHandler.class);

            sayScheduled(turn, handler);

            ArgumentCaptor<SimpleConversationMemorySnapshot> delivered = ArgumentCaptor.forClass(SimpleConversationMemorySnapshot.class);
            verify(handler, times(1)).onComplete(delivered.capture());
            assertEquals(ConversationState.ERROR, delivered.getValue().getConversationState());
        }

        @Test
        @DisplayName("whose write lost a revision race is answered ERROR, though the store still holds READY")
        void writeConflicted_isAnsweredError() throws Exception {
            var turn = new SayTurn(ConversationState.READY);
            doAnswer(inv -> {
                throw new ConcurrentConversationModificationException(CONVERSATION_ID, 1L);
            }).when(conversationMemoryStore).storeConversationMemorySnapshot(any());
            ConversationResponseHandler handler = mock(ConversationResponseHandler.class);

            sayScheduled(turn, handler);

            ArgumentCaptor<SimpleConversationMemorySnapshot> delivered = ArgumentCaptor.forClass(SimpleConversationMemorySnapshot.class);
            verify(handler, times(1)).onComplete(delivered.capture());
            assertEquals(ConversationState.ERROR, delivered.getValue().getConversationState());
        }

        @Test
        @SuppressWarnings("unchecked")
        @DisplayName("whose write lost to a writer that ended the conversation (the idle sweep) tears down its sub-agents from its live memory")
        void writeLostToAnEnd_tearsDownFromLiveMemory() throws Exception {
            StandaloneDynamicAgents standalone = mock(StandaloneDynamicAgents.class);
            Instance<StandaloneDynamicAgents> instance = mock(Instance.class);
            doReturn(true).when(instance).isResolvable();
            doReturn(standalone).when(instance).get();
            conversationService.standaloneDynamicAgents = instance;
            var turn = new SayTurn(ConversationState.READY);
            doAnswer(inv -> {
                // The sweep's compare-and-set to ENDED landed while the turn ran.
                doReturn(ConversationState.ENDED).when(conversationMemoryStore).getConversationState(CONVERSATION_ID);
                throw new ConcurrentConversationModificationException(CONVERSATION_ID, 1L);
            }).when(conversationMemoryStore).storeConversationMemorySnapshot(any());

            sayScheduled(turn, mock(ConversationResponseHandler.class));

            verify(standalone).cleanup(eq(CONVERSATION_ID), any(IConversationMemory.class));
        }

        @Test
        @SuppressWarnings("unchecked")
        @DisplayName("whose write lost to a writer that left the conversation open keeps its sub-agents")
        void writeLostToAnOpenWriter_keepsSubAgents() throws Exception {
            StandaloneDynamicAgents standalone = mock(StandaloneDynamicAgents.class);
            Instance<StandaloneDynamicAgents> instance = mock(Instance.class);
            doReturn(true).when(instance).isResolvable();
            doReturn(standalone).when(instance).get();
            conversationService.standaloneDynamicAgents = instance;
            var turn = new SayTurn(ConversationState.READY);
            doReturn(ConversationState.READY).when(conversationMemoryStore).getConversationState(CONVERSATION_ID);
            doAnswer(inv -> {
                throw new ConcurrentConversationModificationException(CONVERSATION_ID, 1L);
            }).when(conversationMemoryStore).storeConversationMemorySnapshot(any());

            sayScheduled(turn, mock(ConversationResponseHandler.class));

            verify(standalone, never()).cleanup(anyString(), any(IConversationMemory.class));
        }
    }

    @Nested
    @DisplayName("sync say()")
    class SyncSay {

        @Test
        @DisplayName("paused turn: the pause is stored BEFORE the response is delivered, and the response says AWAITING_HUMAN")
        void pause_persistedBeforeResponse() throws Exception {
            var turn = new SayTurn(ConversationState.AWAITING_HUMAN);
            doReturn(true).when(conversationMemoryStore).storeConversationMemorySnapshotIfState(any(), eq(ConversationState.READY));
            ConversationResponseHandler handler = mock(ConversationResponseHandler.class);

            turn.sayAndRun(handler);

            InOrder order = inOrder(conversationMemoryStore, handler);
            order.verify(conversationMemoryStore).storeConversationMemorySnapshotIfState(any(), eq(ConversationState.READY));
            ArgumentCaptor<SimpleConversationMemorySnapshot> delivered = ArgumentCaptor.forClass(SimpleConversationMemorySnapshot.class);
            order.verify(handler).onComplete(delivered.capture());
            assertEquals(ConversationState.AWAITING_HUMAN, delivered.getValue().getConversationState());
            verify(conversationStateCache).put(CONVERSATION_ID, ConversationState.AWAITING_HUMAN);
        }

        @Test
        @DisplayName("the pipeline's completion callback alone does NOT answer a paused turn: the handler is untouched when the pipeline body returns")
        @SuppressWarnings("unchecked")
        void pause_callbackAloneDoesNotDeliver() throws Exception {
            var turn = new SayTurn(ConversationState.AWAITING_HUMAN);
            doReturn(true).when(conversationMemoryStore).storeConversationMemorySnapshotIfState(any(), eq(ConversationState.READY));
            ConversationResponseHandler handler = mock(ConversationResponseHandler.class);
            AtomicBoolean untouchedAfterPipeline = new AtomicBoolean();
            doAnswer(invocation -> {
                Callable<Object> callable = invocation.getArgument(0);
                IRuntime.IFinishedExecution<Object> listener = invocation.getArgument(1);
                Object result = callable.call();
                // The pipeline (and its completion callback) is done; persistence has not run.
                untouchedAfterPipeline.set(mockingDetails(handler).getInvocations().isEmpty());
                listener.onComplete(result);
                return CompletableFuture.completedFuture(result);
            }).when(runtime).submitCallable(any(Callable.class), any(IRuntime.IFinishedExecution.class), any());

            turn.sayAndRun(handler);

            assertTrue(untouchedAfterPipeline.get(), "a paused turn must not be delivered from the pipeline callback");
            verify(handler, times(1)).onComplete(any());
        }

        @Test
        @DisplayName("pause commit lost (CAS miss, conversation ended): the caller is told 'not stored (conversation_ended)', never a completed turn or a phantom pause; delivered once")
        void pause_commitLost_reportsStoredState() throws Exception {
            var turn = new SayTurn(ConversationState.AWAITING_HUMAN);
            doReturn(false).when(conversationMemoryStore).storeConversationMemorySnapshotIfState(any(), eq(ConversationState.READY));
            // A concurrent writer ended the conversation; that is what the store holds.
            AtomicBoolean pipelineRan = new AtomicBoolean();
            doAnswer(inv -> pipelineRan.get() ? ConversationState.ENDED : ConversationState.READY)
                    .when(conversationMemoryStore).getConversationState(CONVERSATION_ID);
            doAnswer(inv -> {
                pipelineRan.set(true);
                turn.memory.get().setConversationState(ConversationState.AWAITING_HUMAN);
                turn.renderer.get().renderOutput(turn.memory.get());
                return null;
            }).when(turn.conversation).say(anyString(), any());
            ConversationResponseHandler handler = mock(ConversationResponseHandler.class);

            turn.sayAndRun(handler);

            ArgumentCaptor<SimpleConversationMemorySnapshot> delivered = ArgumentCaptor.forClass(SimpleConversationMemorySnapshot.class);
            verify(handler, times(1)).onComplete(delivered.capture());
            assertTrue(TurnNotStored.isNotStored(delivered.getValue().getError()), "a turn whose pause commit missed is not stored");
            assertEquals(TurnNotStored.Reason.CONVERSATION_ENDED.tag(), delivered.getValue().getError().errorType());
            assertNotEquals(ConversationState.AWAITING_HUMAN, delivered.getValue().getConversationState());
            assertTrue(delivered.getValue().getConversationOutputs().isEmpty(), "a turn that is not stored carries no answer");
            verify(conversationStateCache, atLeastOnce()).put(CONVERSATION_ID, ConversationState.ENDED);
            verify(conversationStateCache, never()).put(CONVERSATION_ID, ConversationState.AWAITING_HUMAN);
        }

        @Test
        @DisplayName("cancel races the pause commit: the response reports EXECUTION_INTERRUPTED, delivered once and after the conversion")
        void pause_cancelRaced_reportsInterrupted() throws Exception {
            var turn = new SayTurn(ConversationState.AWAITING_HUMAN);
            AtomicBoolean converted = new AtomicBoolean();
            doAnswer(inv -> {
                // The cancel lands between the top-of-onComplete check and the store.
                turn.memory.get().setCancelled(true);
                return true;
            }).when(conversationMemoryStore).storeConversationMemorySnapshotIfState(any(), eq(ConversationState.READY));
            doAnswer(inv -> {
                converted.set(true);
                return true;
            }).when(conversationMemoryStore).compareAndSetState(CONVERSATION_ID, ConversationState.AWAITING_HUMAN,
                    ConversationState.EXECUTION_INTERRUPTED);
            doAnswer(inv -> converted.get() ? ConversationState.EXECUTION_INTERRUPTED : ConversationState.READY)
                    .when(conversationMemoryStore).getConversationState(CONVERSATION_ID);
            ConversationResponseHandler handler = mock(ConversationResponseHandler.class);

            turn.sayAndRun(handler);

            ArgumentCaptor<SimpleConversationMemorySnapshot> delivered = ArgumentCaptor.forClass(SimpleConversationMemorySnapshot.class);
            verify(handler, times(1)).onComplete(delivered.capture());
            assertEquals(ConversationState.EXECUTION_INTERRUPTED, delivered.getValue().getConversationState());
            verify(conversationMemoryStore).compareAndSetState(CONVERSATION_ID, ConversationState.AWAITING_HUMAN,
                    ConversationState.EXECUTION_INTERRUPTED);
        }

        @Test
        @DisplayName("a cancelled turn whose state update did not land is told 'not stored', never answered as a finished READY turn")
        void cancelled_unwrittenTurn_isNotAnsweredAsDone() throws Exception {
            var turn = new SayTurn(ConversationState.READY);
            doAnswer(_ -> {
                turn.memory.get().setCancelled(true);
                turn.renderer.get().renderOutput(turn.memory.get());
                return null;
            }).when(turn.conversation).say(anyString(), any());
            // The interrupt state never lands (compareAndSetState misses): the store still
            // says READY.
            doReturn(ConversationState.READY).when(conversationMemoryStore).getConversationState(CONVERSATION_ID);
            ConversationResponseHandler handler = mock(ConversationResponseHandler.class);

            turn.sayAndRun(handler);

            ArgumentCaptor<SimpleConversationMemorySnapshot> delivered = ArgumentCaptor.forClass(SimpleConversationMemorySnapshot.class);
            verify(handler, times(1)).onComplete(delivered.capture());
            assertTrue(TurnNotStored.isNotStored(delivered.getValue().getError()));
            assertEquals(TurnNotStored.Reason.OUTCOME_UNKNOWN.tag(), delivered.getValue().getError().errorType());
        }

        @Test
        @DisplayName("store failure while persisting the pause: the handler still terminates exactly once, not as AWAITING_HUMAN")
        void pause_storeFails_stillTerminatesOnce() throws Exception {
            var turn = new SayTurn(ConversationState.AWAITING_HUMAN);
            doAnswer(inv -> {
                throw new IResourceStore.ResourceStoreException("db down");
            }).when(conversationMemoryStore).storeConversationMemorySnapshotIfState(any(), eq(ConversationState.READY));
            ConversationResponseHandler handler = mock(ConversationResponseHandler.class);

            turn.sayAndRun(handler);

            ArgumentCaptor<SimpleConversationMemorySnapshot> delivered = ArgumentCaptor.forClass(SimpleConversationMemorySnapshot.class);
            verify(handler, times(1)).onComplete(delivered.capture());
            assertNotEquals(ConversationState.AWAITING_HUMAN, delivered.getValue().getConversationState());
        }

        /**
         * The runtime routes a finished turn to {@code onFailure} instead of
         * {@code onComplete} (BaseRuntime's one-shot gate: never both), so the
         * persistence step that would have committed the pause never runs. Nothing of
         * the turn is written: the store still holds the pre-turn {@code READY}, with
         * no pause. The backstop flush answers the caller once, as not stored — the
         * pause it never committed must not be announced, and the turn must not be
         * answered as done either. It cannot name a more precise reason than
         * {@code outcome_unknown}: for a turn the watchdog abandoned, this flush races
         * the task's own, which runs while the write may still be in flight.
         */
        @Test
        @DisplayName("runtime routes the finished paused turn to onFailure: no pause stored, the caller is told once 'not stored (outcome_unknown)' — never AWAITING_HUMAN, never READY as done")
        void pause_runtimeFailure_reportsNotStoredOnce() throws Exception {
            var turn = new SayTurn(ConversationState.AWAITING_HUMAN);
            stubRuntimeInline(new ExecutionAbandonedException("abandoned"));
            ConversationResponseHandler handler = mock(ConversationResponseHandler.class);

            turn.sayAndRun(handler);

            ArgumentCaptor<SimpleConversationMemorySnapshot> delivered = ArgumentCaptor.forClass(SimpleConversationMemorySnapshot.class);
            verify(handler, times(1)).onComplete(delivered.capture());
            SimpleConversationMemorySnapshot answer = delivered.getValue();
            assertEquals(ConversationState.ERROR, answer.getConversationState(),
                    "the turn's outcome is a failure: neither the uncommitted pause nor READY-as-done");
            assertTrue(TurnNotStored.isNotStored(answer.getError()), "the caller is told the turn was not stored");
            assertEquals(TurnNotStored.Reason.OUTCOME_UNKNOWN.tag(), answer.getError().errorType());
            assertTrue(answer.getConversationOutputs().isEmpty(), "a turn that is not stored carries no answer");
            // Nothing of the turn reached the store: no pause, no step, no state change.
            verify(conversationMemoryStore, never()).storeConversationMemorySnapshotIfState(any(), any());
            verify(conversationMemoryStore, never()).storeConversationMemorySnapshot(any());
            verify(conversationMemoryStore, never()).compareAndSetState(anyString(), any(), any());
            verify(conversationStateCache, never()).put(CONVERSATION_ID, ConversationState.AWAITING_HUMAN);
            assertEquals(1.0, meterRegistry.counter("eddi.turn.not_stored", "reason", "outcome_unknown").count(),
                    "counted once, by the one delivery that claimed the answer");
        }

        @Test
        @DisplayName("non-pause turn: answered only after its write succeeded, as READY with no error; delivered once")
        void nonPause_deliveredAfterPersist() throws Exception {
            var turn = new SayTurn(ConversationState.READY);
            ConversationResponseHandler handler = mock(ConversationResponseHandler.class);

            turn.sayAndRun(handler);

            InOrder order = inOrder(conversationMemoryStore, handler);
            order.verify(conversationMemoryStore).storeConversationMemorySnapshot(any());
            ArgumentCaptor<SimpleConversationMemorySnapshot> delivered = ArgumentCaptor.forClass(SimpleConversationMemorySnapshot.class);
            order.verify(handler).onComplete(delivered.capture());
            verify(handler, times(1)).onComplete(any());
            assertEquals(ConversationState.READY, delivered.getValue().getConversationState());
            assertNull(delivered.getValue().getError(), "a stored turn is answered as done");
            verify(conversationStateCache).put(CONVERSATION_ID, ConversationState.READY);
        }
    }

    @Nested
    @DisplayName("sayStreaming()")
    class Streaming {

        @Test
        @DisplayName("paused turn: the pause is stored BEFORE the stream's done event, which says AWAITING_HUMAN; one terminal event")
        void pause_persistedBeforeDone() throws Exception {
            var turn = new SayTurn(ConversationState.AWAITING_HUMAN);
            doReturn(true).when(conversationMemoryStore).storeConversationMemorySnapshotIfState(any(), eq(ConversationState.READY));
            StreamingResponseHandler handler = mock(StreamingResponseHandler.class);

            turn.sayStreamingAndRun(handler);

            InOrder order = inOrder(conversationMemoryStore, handler);
            order.verify(conversationMemoryStore).storeConversationMemorySnapshotIfState(any(), eq(ConversationState.READY));
            ArgumentCaptor<SimpleConversationMemorySnapshot> delivered = ArgumentCaptor.forClass(SimpleConversationMemorySnapshot.class);
            order.verify(handler).onComplete(delivered.capture());
            assertEquals(ConversationState.AWAITING_HUMAN, delivered.getValue().getConversationState());
            verify(handler, times(1)).onComplete(any());
            verify(handler, never()).onError(any());
        }

        @Test
        @DisplayName("pause commit lost: the stream ends with one turn_not_stored error (conversation_ended), no done, no phantom pause")
        void pause_commitLost_doneReportsStoredState() throws Exception {
            var turn = new SayTurn(ConversationState.AWAITING_HUMAN);
            doReturn(false).when(conversationMemoryStore).storeConversationMemorySnapshotIfState(any(), eq(ConversationState.READY));
            AtomicBoolean pipelineRan = new AtomicBoolean();
            doAnswer(inv -> pipelineRan.get() ? ConversationState.ENDED : ConversationState.READY)
                    .when(conversationMemoryStore).getConversationState(CONVERSATION_ID);
            doAnswer(inv -> {
                pipelineRan.set(true);
                turn.memory.get().setConversationState(ConversationState.AWAITING_HUMAN);
                turn.renderer.get().renderOutput(turn.memory.get());
                return null;
            }).when(turn.conversation).say(anyString(), any());
            StreamingResponseHandler handler = mock(StreamingResponseHandler.class);

            turn.sayStreamingAndRun(handler);

            ArgumentCaptor<Throwable> error = ArgumentCaptor.forClass(Throwable.class);
            verify(handler, times(1)).onError(error.capture());
            verify(handler, never()).onComplete(any());
            TurnNotStored.TurnNotStoredException notStored = assertInstanceOf(TurnNotStored.TurnNotStoredException.class, error.getValue());
            assertEquals(TurnNotStored.Reason.CONVERSATION_ENDED.tag(), notStored.getError().errorType());
        }

        @Test
        @DisplayName("pause commit lost to another writer (state not ended): reported as not stored (conflict)")
        void pause_commitLost_otherWriterReportsConflict() throws Exception {
            var turn = new SayTurn(ConversationState.AWAITING_HUMAN);
            doReturn(false).when(conversationMemoryStore).storeConversationMemorySnapshotIfState(any(), eq(ConversationState.READY));
            doReturn(ConversationState.READY).when(conversationMemoryStore).getConversationState(CONVERSATION_ID);
            doAnswer(_ -> {
                turn.memory.get().setConversationState(ConversationState.AWAITING_HUMAN);
                turn.renderer.get().renderOutput(turn.memory.get());
                return null;
            }).when(turn.conversation).say(anyString(), any());
            StreamingResponseHandler handler = mock(StreamingResponseHandler.class);

            turn.sayStreamingAndRun(handler);

            ArgumentCaptor<Throwable> error = ArgumentCaptor.forClass(Throwable.class);
            verify(handler, times(1)).onError(error.capture());
            verify(handler, never()).onComplete(any());
            TurnNotStored.TurnNotStoredException notStored = assertInstanceOf(TurnNotStored.TurnNotStoredException.class, error.getValue());
            assertEquals(TurnNotStored.Reason.CONFLICT.tag(), notStored.getError().errorType());
        }

        @Test
        @DisplayName("non-pause turn: done is sent only after the write succeeded, as READY; one terminal event")
        void nonPause_doneAfterPersist() throws Exception {
            var turn = new SayTurn(ConversationState.READY);
            StreamingResponseHandler handler = mock(StreamingResponseHandler.class);

            turn.sayStreamingAndRun(handler);

            InOrder order = inOrder(conversationMemoryStore, handler);
            order.verify(conversationMemoryStore).storeConversationMemorySnapshot(any());
            ArgumentCaptor<SimpleConversationMemorySnapshot> delivered = ArgumentCaptor.forClass(SimpleConversationMemorySnapshot.class);
            order.verify(handler).onComplete(delivered.capture());
            assertEquals(ConversationState.READY, delivered.getValue().getConversationState());
            verify(handler, times(1)).onComplete(any());
            verify(handler, never()).onError(any());
        }

        /**
         * A paused turn whose body threw after the pipeline ran (not an abandonment):
         * the persistence step never runs, the failure path records {@code ERROR}
         * against the stored {@code READY}, and the stream ends with one
         * {@code turn_not_stored} error event — no {@code done}, so no
         * {@code AWAITING_HUMAN} is announced for a pause that does not exist.
         */
        @Test
        @DisplayName("paused turn failed in the runtime: one error event (turn_not_stored, outcome_unknown), no done, no pause stored, ERROR recorded")
        void pause_runtimeFailure_errorEventOnce() throws Exception {
            var turn = new SayTurn(ConversationState.AWAITING_HUMAN);
            stubRuntimeInline(new IllegalStateException("failed after the pipeline"));
            StreamingResponseHandler handler = mock(StreamingResponseHandler.class);

            turn.sayStreamingAndRun(handler);

            ArgumentCaptor<Throwable> error = ArgumentCaptor.forClass(Throwable.class);
            verify(handler, times(1)).onError(error.capture());
            verify(handler, never()).onComplete(any());
            TurnNotStored.TurnNotStoredException notStored = assertInstanceOf(TurnNotStored.TurnNotStoredException.class, error.getValue());
            assertEquals(TurnNotStored.Reason.OUTCOME_UNKNOWN.tag(), notStored.getError().errorType());
            verify(conversationMemoryStore, never()).storeConversationMemorySnapshotIfState(any(), any());
            verify(conversationMemoryStore, never()).storeConversationMemorySnapshot(any());
            verify(conversationMemoryStore).compareAndSetState(CONVERSATION_ID, ConversationState.READY, ConversationState.ERROR);
            verify(conversationStateCache, never()).put(CONVERSATION_ID, ConversationState.AWAITING_HUMAN);
        }
    }

    // =========================================================================
    // resume() that re-pauses
    // =========================================================================

    @Nested
    @DisplayName("resumeConversation() that re-pauses")
    class ResumeRePause {

        private final AtomicReference<IConversationMemory> memory = new AtomicReference<>();
        private final AtomicReference<IConversationOutputRenderer> renderer = new AtomicReference<>();
        private Callable<Void> resumeTurn;

        private void prepareResume(ConversationState resumeEndState) throws Exception {
            doReturn(ConversationState.AWAITING_HUMAN).when(conversationMemoryStore).getConversationState(CONVERSATION_ID);
            doReturn(true).when(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.AWAITING_HUMAN, ConversationState.IN_PROGRESS);
            doReturn(snapshot(ConversationState.IN_PROGRESS, Instant.now())).when(conversationMemoryStore)
                    .loadConversationMemorySnapshot(CONVERSATION_ID);
            IAgent agent = mock(IAgent.class);
            IConversation conversation = mock(IConversation.class);
            doReturn(agent).when(agentFactory).getAgent(ENV, AGENT_ID, AGENT_VERSION);
            doAnswer(inv -> {
                memory.set(inv.getArgument(0));
                renderer.set(inv.getArgument(2));
                return conversation;
            }).when(agent).continueConversation(any(IConversationMemory.class), any(), any());
            doAnswer(inv -> {
                memory.get().setConversationState(resumeEndState);
                renderer.get().renderOutput(memory.get());
                return null;
            }).when(conversation).resume(any());
            stubRuntimeInline(null);
        }

        private void resumeAndRun(ConversationResponseHandler handler) throws Exception {
            HitlDecision decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            decision.setDecidedBy("reviewer-1");
            conversationService.resumeConversation(CONVERSATION_ID, decision, handler);
            @SuppressWarnings("unchecked")
            ArgumentCaptor<Callable<Void>> captor = ArgumentCaptor.forClass(Callable.class);
            verify(conversationCoordinator).submitInOrder(eq(CONVERSATION_ID), captor.capture());
            resumeTurn = captor.getValue();
            resumeTurn.call();
        }

        @Test
        @DisplayName("re-pause is stored BEFORE the resume response is delivered, and the response says AWAITING_HUMAN")
        void rePause_persistedBeforeResponse() throws Exception {
            prepareResume(ConversationState.AWAITING_HUMAN);
            doReturn(true).when(conversationMemoryStore).storeConversationMemorySnapshotIfState(any(), eq(ConversationState.IN_PROGRESS));
            ConversationResponseHandler handler = mock(ConversationResponseHandler.class);

            resumeAndRun(handler);

            InOrder order = inOrder(conversationMemoryStore, handler);
            order.verify(conversationMemoryStore).storeConversationMemorySnapshotIfState(any(), eq(ConversationState.IN_PROGRESS));
            ArgumentCaptor<SimpleConversationMemorySnapshot> delivered = ArgumentCaptor.forClass(SimpleConversationMemorySnapshot.class);
            order.verify(handler).onComplete(delivered.capture());
            assertEquals(ConversationState.AWAITING_HUMAN, delivered.getValue().getConversationState());
            verify(handler, times(1)).onComplete(any());
        }

        @Test
        @DisplayName("re-pause commit lost: the response reports the stored state, never a phantom AWAITING_HUMAN; delivered once")
        void rePause_commitLost_reportsStoredState() throws Exception {
            prepareResume(ConversationState.AWAITING_HUMAN);
            doReturn(false).when(conversationMemoryStore).storeConversationMemorySnapshotIfState(any(), eq(ConversationState.IN_PROGRESS));
            // The resume's own queued-turn check passes; once the callable has run, a
            // concurrent writer has moved the conversation to READY.
            AtomicBoolean pipelineRan = new AtomicBoolean();
            doAnswer(inv -> pipelineRan.get() ? ConversationState.READY : ConversationState.AWAITING_HUMAN)
                    .when(conversationMemoryStore).getConversationState(CONVERSATION_ID);
            ConversationResponseHandler handler = mock(ConversationResponseHandler.class);

            HitlDecision decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            conversationService.resumeConversation(CONVERSATION_ID, decision, handler);
            @SuppressWarnings("unchecked")
            ArgumentCaptor<Callable<Void>> captor = ArgumentCaptor.forClass(Callable.class);
            verify(conversationCoordinator).submitInOrder(eq(CONVERSATION_ID), captor.capture());
            pipelineRan.set(true);
            captor.getValue().call();

            ArgumentCaptor<SimpleConversationMemorySnapshot> delivered = ArgumentCaptor.forClass(SimpleConversationMemorySnapshot.class);
            verify(handler, times(1)).onComplete(delivered.capture());
            assertEquals(ConversationState.READY, delivered.getValue().getConversationState());
            verify(conversationStateCache, never()).put(CONVERSATION_ID, ConversationState.AWAITING_HUMAN);
        }

        @Test
        @DisplayName("resume that settles (no re-pause) is delivered immediately, as before")
        void settled_deliveredImmediately() throws Exception {
            prepareResume(ConversationState.READY);
            doReturn(true).when(conversationMemoryStore).storeConversationMemorySnapshotIfState(any(), eq(ConversationState.IN_PROGRESS));
            ConversationResponseHandler handler = mock(ConversationResponseHandler.class);

            resumeAndRun(handler);

            InOrder order = inOrder(handler, conversationMemoryStore);
            order.verify(handler).onComplete(any());
            order.verify(conversationMemoryStore).storeConversationMemorySnapshotIfState(any(), eq(ConversationState.IN_PROGRESS));
        }
    }

    // =========================================================================
    // Direct contract of the one-shot holder
    // =========================================================================

    @Nested
    @DisplayName("DeferredDelivery")
    class Holder {

        @Test
        @DisplayName("delivers at most once; a throwing delivery never escapes")
        void oneShotAndNeverThrows() {
            var delivery = new DeferredDelivery();
            List<ConversationState> seen = new ArrayList<>();
            Consumer<ConversationState> boom = state -> {
                seen.add(state);
                throw new IllegalStateException("handler blew up");
            };
            delivery.defer(boom);
            delivery.deliver(ConversationState.AWAITING_HUMAN);
            delivery.deliver(ConversationState.READY);
            assertEquals(List.of(ConversationState.AWAITING_HUMAN), seen);
            assertEquals(false, delivery.isPending());
        }
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    /**
     * Runs the pipeline callable inline, then reports completion — or, when
     * {@code failure} is set, routes the finished turn to {@code onFailure} the way
     * BaseRuntime does for an abandoned one.
     */
    @SuppressWarnings("unchecked")
    private void stubRuntimeInline(Throwable failure) {
        doAnswer(invocation -> {
            Callable<Object> callable = invocation.getArgument(0);
            IRuntime.IFinishedExecution<Object> listener = invocation.getArgument(1);
            try {
                Object result = callable.call();
                if (failure != null) {
                    listener.onFailure(failure);
                } else {
                    listener.onComplete(result);
                }
                return CompletableFuture.completedFuture(result);
            } catch (Exception e) {
                listener.onFailure(e);
                return CompletableFuture.failedFuture(e);
            }
        }).when(runtime).submitCallable(any(Callable.class), any(IRuntime.IFinishedExecution.class), any());
    }

    private ConversationMemorySnapshot snapshot(ConversationState state, Instant pausedAt) {
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setConversationId(CONVERSATION_ID);
        snapshot.setAgentId(AGENT_ID);
        snapshot.setAgentVersion(AGENT_VERSION);
        snapshot.setUserId(USER_ID);
        snapshot.setConversationState(state);
        snapshot.setEnvironment(ENV);
        if (pausedAt != null) {
            snapshot.setHitlPausedWorkflowId("workflow-1");
            snapshot.setHitlPausedAbsoluteTaskIndex(2);
            snapshot.setHitlPausedAt(pausedAt);
            snapshot.setHitlPauseReason("high-risk action");
            snapshot.setHitlTimeoutPolicy(HitlTimeoutPolicy.AUTO_REJECT);
        }
        var stepSnapshot = new ConversationStepSnapshot();
        var workflowRun = new WorkflowRunSnapshot();
        workflowRun.getLifecycleTasks().add(new ResultSnapshot("input:initial", "hello", null, new Date(), null, true));
        stepSnapshot.getWorkflows().add(workflowRun);
        snapshot.getConversationSteps().add(stepSnapshot);
        var output = new ConversationOutput();
        output.put("input", "hello");
        snapshot.getConversationOutputs().add(output);
        return snapshot;
    }
}
