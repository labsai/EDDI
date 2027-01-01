/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.caching.ICache;
import ai.labs.eddi.engine.caching.ICacheFactory;
import ai.labs.eddi.engine.gdpr.GdprComplianceService;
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
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.runtime.IConversationCoordinator;
import ai.labs.eddi.engine.runtime.IConversationSetup;
import ai.labs.eddi.engine.runtime.IRuntime;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import ai.labs.eddi.modules.llm.impl.StandaloneDynamicAgents;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * How {@link ConversationService} treats a conversation that has ended: turns
 * on it are refused as ended before anything else is looked up, and ending one
 * can record why.
 */
class ConversationServiceEndedConversationTest {

    private static final Environment ENV = Environment.production;
    private static final String AGENT_ID = "agent-123";
    private static final String CONVERSATION_ID = "conv-456";
    private static final String USER_ID = "user-789";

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

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        doReturn(conversationStateCache).when(cacheFactory).getCache("conversationState", ConversationService.CONVERSATION_STATE_CACHE_TTL);
        conversationService = new ConversationService(
                agentFactory, conversationMemoryStore, conversationDescriptorStore,
                userMemoryStore, conversationCoordinator, conversationSetup,
                cacheFactory, runtime, contextLogger, auditLedgerService,
                gdprComplianceService, tenantQuotaService, scheduleStore, agentStore,
                jsonSerialization,
                new SimpleMeterRegistry(), ConversationServiceTestFixtures.hitlResumeEvent(),
                new CallerIdentityContext(null, null), 30);
    }

    private void storedConversationIn(ConversationState state) throws Exception {
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setAgentId(AGENT_ID);
        snapshot.setAgentVersion(1);
        snapshot.setUserId(USER_ID);
        snapshot.setConversationId(CONVERSATION_ID);
        snapshot.setConversationState(state);
        snapshot.setEnvironment(ENV);
        var step = new ConversationStepSnapshot();
        var workflowRun = new WorkflowRunSnapshot();
        workflowRun.getLifecycleTasks().add(new ResultSnapshot("input:initial", "hello", null, new Date(), null, true));
        step.getWorkflows().add(workflowRun);
        snapshot.getConversationSteps().add(step);
        var output = new ConversationOutput();
        output.put("input", "hello");
        snapshot.getConversationOutputs().add(output);
        doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
    }

    private static InputData input() {
        return new InputData("hello", new LinkedHashMap<>());
    }

    @Nested
    @DisplayName("a turn on an ended conversation")
    class TurnOnEndedConversation {

        /**
         * The agent version is not deployed here (the factory mock answers null), which
         * is the normal state after an undeploy with endAllActiveConversations. Before
         * the fix the agent lookup came first and the turn failed as "agent not ready",
         * which no client recovers from.
         */
        @Test
        @DisplayName("say is refused as ended, before the agent is looked up or quota is taken")
        void sayRefusedAsEnded() throws Exception {
            storedConversationIn(ConversationState.ENDED);

            assertThrows(IConversationService.ConversationEndedException.class,
                    () -> conversationService.say(ENV, AGENT_ID, CONVERSATION_ID, false, true, null, input(), false, s -> {
                    }));

            verify(agentFactory, never()).getAgent(any(), anyString(), anyInt());
            verifyNoInteractions(tenantQuotaService);
        }

        @Test
        @DisplayName("sayStreaming is refused as ended, before the agent is looked up or quota is taken")
        void sayStreamingRefusedAsEnded() throws Exception {
            storedConversationIn(ConversationState.ENDED);

            assertThrows(IConversationService.ConversationEndedException.class,
                    () -> conversationService.sayStreaming(ENV, AGENT_ID, CONVERSATION_ID, false, true, null, input(),
                            mock(IConversationService.StreamingResponseHandler.class)));

            verify(agentFactory, never()).getAgent(any(), anyString(), anyInt());
            verifyNoInteractions(tenantQuotaService);
        }

        @Test
        @DisplayName("a conversation that has not ended still reaches the agent lookup")
        void liveConversationStillResolvesAgent() throws Exception {
            storedConversationIn(ConversationState.READY);

            assertThrows(IConversationService.AgentNotReadyException.class,
                    () -> conversationService.say(ENV, AGENT_ID, CONVERSATION_ID, false, true, null, input(), false, s -> {
                    }));

            verify(agentFactory, atLeastOnce()).getAgent(ENV, AGENT_ID, 1);
        }
    }

    @Nested
    @DisplayName("ending a conversation with a reason")
    class EndWithReason {

        @Test
        @DisplayName("the reason is recorded after the state is set")
        void reasonRecordedAfterState() {
            conversationService.endConversation(CONVERSATION_ID, "user:alice",
                    IConversationService.END_REASON_AGENT_VERSION_RETIRED);

            InOrder order = inOrder(conversationMemoryStore);
            order.verify(conversationMemoryStore).swapConversationState(CONVERSATION_ID, ConversationState.ENDED);
            order.verify(conversationMemoryStore).setConversationEndReason(CONVERSATION_ID,
                    IConversationService.END_REASON_AGENT_VERSION_RETIRED);
        }

        @Test
        @DisplayName("the end reads the state it replaces in its own write: one conversation-store call, no separate read")
        void endReadsThePreviousStateInItsWrite() throws Exception {
            doReturn(ConversationState.READY).when(conversationMemoryStore).swapConversationState(CONVERSATION_ID, ConversationState.ENDED);

            conversationService.endConversation(CONVERSATION_ID, "user:alice");

            verify(conversationMemoryStore, times(1)).swapConversationState(CONVERSATION_ID, ConversationState.ENDED);
            verify(conversationMemoryStore, never()).getConversationState(anyString());
            verify(conversationMemoryStore, never()).setConversationState(anyString(), any());
            // A READY conversation has no approval to terminate.
            verify(conversationMemoryStore, never()).clearHitlBookmark(anyString());
            assertEquals(1, mockingDetails(conversationMemoryStore).getInvocations().size(),
                    "conversation-store calls when ending a plain conversation: " + mockingDetails(conversationMemoryStore).getInvocations());
        }

        @Test
        @DisplayName("ending without a reason records none")
        void noReasonRecordsNothing() {
            conversationService.endConversation(CONVERSATION_ID, "user:alice");

            verify(conversationMemoryStore).swapConversationState(CONVERSATION_ID, ConversationState.ENDED);
            verify(conversationMemoryStore, never()).setConversationEndReason(anyString(), anyString());
        }

        @Test
        @DisplayName("a reason that cannot be stored does not undo or fail the end")
        void reasonFailureIsSwallowed() {
            doThrow(new RuntimeException("store down")).when(conversationMemoryStore)
                    .setConversationEndReason(CONVERSATION_ID, IConversationService.END_REASON_AGENT_VERSION_RETIRED);

            assertDoesNotThrow(() -> conversationService.endConversation(CONVERSATION_ID, "user:alice",
                    IConversationService.END_REASON_AGENT_VERSION_RETIRED));

            verify(conversationMemoryStore).swapConversationState(CONVERSATION_ID, ConversationState.ENDED);
            verify(conversationMemoryStore, never()).setConversationState(CONVERSATION_ID, ConversationState.READY);
        }

        @Test
        @DisplayName("the conversation is marked as ending from before the cancel until after ENDED is stored")
        void endingMarkCoversTheWindowBeforeEndedIsStored() {
            AtomicBoolean markedWhileStoring = new AtomicBoolean();
            doAnswer(invocation -> {
                markedWhileStoring.set(conversationService.isEnding(CONVERSATION_ID));
                return null;
            }).when(conversationMemoryStore).swapConversationState(CONVERSATION_ID, ConversationState.ENDED);

            conversationService.endConversation(CONVERSATION_ID, "user:alice");

            assertTrue(markedWhileStoring.get(), "a turn settling before ENDED is stored must see the mark");
            assertFalse(conversationService.isEnding(CONVERSATION_ID), "the mark is cleared once the end is done");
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
        @DisplayName("a cancelled turn that settles before ENDED is stored hands its memory over; it is torn down once ENDED is stored")
        void handedOverTurnIsTornDownAfterEndedIsStored() {
            StandaloneDynamicAgents standalone = standalone();
            IConversationMemory turn = mock(IConversationMemory.class);
            AtomicBoolean handedOver = new AtomicBoolean();
            // The turn settles while the end writes ENDED, before the end records it as
            // stored.
            doAnswer(invocation -> {
                handedOver.set(conversationService.handOverToEnd(CONVERSATION_ID, turn));
                return ConversationState.READY;
            }).when(conversationMemoryStore).swapConversationState(CONVERSATION_ID, ConversationState.ENDED);

            conversationService.endConversation(CONVERSATION_ID, "user:alice");

            assertTrue(handedOver.get(), "an end under way takes the memory");
            InOrder order = inOrder(conversationMemoryStore, standalone);
            order.verify(conversationMemoryStore).swapConversationState(CONVERSATION_ID, ConversationState.ENDED);
            order.verify(standalone).cleanup(CONVERSATION_ID, turn);
            assertFalse(conversationService.handOverToEnd(CONVERSATION_ID, turn), "once the end is over, nothing is taken");
        }

        @Test
        @DisplayName("an end that fails before it stores ENDED tears down nothing, not even what a cancelled turn handed over")
        void failedEndTearsNothingDown() {
            StandaloneDynamicAgents standalone = standalone();
            IConversationMemory turn = mock(IConversationMemory.class);
            doAnswer(invocation -> {
                conversationService.handOverToEnd(CONVERSATION_ID, turn);
                throw new IllegalStateException("store down");
            }).when(conversationMemoryStore).swapConversationState(CONVERSATION_ID, ConversationState.ENDED);

            assertThrows(IllegalStateException.class, () -> conversationService.endConversation(CONVERSATION_ID, "user:alice"));

            verify(standalone, never()).cleanup(anyString(), any(IConversationMemory.class));
            verify(standalone, never()).cleanup(anyString());
            assertFalse(conversationService.isEnding(CONVERSATION_ID));
        }

        @Test
        @DisplayName("a committed end's teardown runs without a pending interrupt, and the interrupt is restored afterwards")
        void committedEndTeardownIgnoresAPendingInterrupt() {
            StandaloneDynamicAgents standalone = standalone();
            IConversationMemory turn = mock(IConversationMemory.class);
            AtomicBoolean interruptedDuringTeardown = new AtomicBoolean();
            doAnswer(invocation -> {
                interruptedDuringTeardown.set(Thread.currentThread().isInterrupted());
                return null;
            }).when(standalone).cleanup(CONVERSATION_ID, turn);

            Thread.currentThread().interrupt();
            try {
                conversationService.tearDownSubAgentsOfCommittedEnd(CONVERSATION_ID, turn);
                assertFalse(interruptedDuringTeardown.get(), "a lease wait under a set flag gives up at once");
                assertTrue(Thread.currentThread().isInterrupted(), "the watchdog's interrupt is not swallowed");
            } finally {
                Thread.interrupted();
            }
            verify(standalone, times(1)).cleanup(CONVERSATION_ID);
        }

        @Test
        @DisplayName("an interrupt that lands during a committed end's teardown costs one more pass by origin, not the remaining agents")
        void interruptDuringCommittedEndTeardownIsMadeUp() {
            StandaloneDynamicAgents standalone = standalone();
            IConversationMemory turn = mock(IConversationMemory.class);
            // The watchdog's deadline passes while the first pass waits for a lease.
            doAnswer(invocation -> {
                Thread.currentThread().interrupt();
                return null;
            }).when(standalone).cleanup(CONVERSATION_ID, turn);
            List<Boolean> interruptedPerOriginPass = new ArrayList<>();
            doAnswer(invocation -> {
                interruptedPerOriginPass.add(Thread.currentThread().isInterrupted());
                return null;
            }).when(standalone).cleanup(CONVERSATION_ID);

            try {
                conversationService.tearDownSubAgentsOfCommittedEnd(CONVERSATION_ID, turn);
                assertTrue(Thread.currentThread().isInterrupted(), "the interrupt is restored once the teardown is done");
            } finally {
                Thread.interrupted();
            }
            // The first origin pass ran under the interrupt; the second, without it.
            assertEquals(List.of(true, false), interruptedPerOriginPass);
        }
    }
}
