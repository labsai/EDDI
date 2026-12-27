/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import java.util.Set;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryEnvironment;
import jakarta.enterprise.inject.Instance;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.connections.model.AuthType;
import ai.labs.eddi.configs.connections.model.Binding;
import ai.labs.eddi.configs.connections.model.ConnectionConfiguration;
import ai.labs.eddi.configs.connections.model.OAuthConfig;
import ai.labs.eddi.configs.connections.model.StaticAuth;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.connections.AccessTokenSupplier;
import ai.labs.eddi.connections.ConnectionException;
import ai.labs.eddi.connections.ConnectionRegistry;
import ai.labs.eddi.connections.ConnectionResolver;
import ai.labs.eddi.connections.CredentialReferenceResolver;
import ai.labs.eddi.connections.model.ConnectionReference;
import ai.labs.eddi.datastore.IResourceStore.ResourceStoreException;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.api.IConversationService.ConversationResponseHandler;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.caching.ICache;
import ai.labs.eddi.engine.caching.ICacheFactory;
import ai.labs.eddi.engine.continuation.ContinuationFireHandler;
import ai.labs.eddi.engine.continuation.ContinuationPolicy;
import ai.labs.eddi.engine.continuation.ConversationContinuations;
import ai.labs.eddi.engine.gdpr.GdprComplianceService;
import ai.labs.eddi.engine.gdpr.ProcessingRestrictionUnavailableException;
import ai.labs.eddi.engine.lifecycle.IConversation;
import ai.labs.eddi.engine.lifecycle.IConversation.IConversationOutputRenderer;
import ai.labs.eddi.engine.lifecycle.exceptions.LifecycleException;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.lifecycle.model.ControlSignal;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.IConversationMemoryStore.StateAndRevision;
import ai.labs.eddi.engine.memory.IPropertiesHandler;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.OwedMemoryWriter;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.memory.model.ContinuationArm;
import ai.labs.eddi.engine.memory.model.ContinuationWithdrawal;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ConversationStepSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ResultSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.WorkflowRunSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.memory.model.PendingContinuation;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.model.TurnError;
import ai.labs.eddi.engine.runtime.IAgent;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.runtime.IConversationCoordinator;
import ai.labs.eddi.engine.runtime.IConversationSetup;
import ai.labs.eddi.engine.runtime.IDescribedTask;
import ai.labs.eddi.engine.runtime.IRuntime;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration.FireStatus;
import ai.labs.eddi.engine.security.CallerIdentity;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.CallerTokenAuthorPolicy;
import ai.labs.eddi.engine.security.CallerTokenChainPolicy;
import ai.labs.eddi.engine.security.ExecutingChain;
import ai.labs.eddi.engine.security.ResolutionPrincipal;
import ai.labs.eddi.engine.security.ResolutionPrincipalContext;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import ai.labs.eddi.engine.tenancy.model.QuotaCheckResult;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.secrets.SecretResolver;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.quarkus.security.identity.SecurityIdentity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.stubbing.Answer;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.lang.reflect.Field;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Self-continuation through the real {@code say(conversationId, …)} path: when
 * the next turn is armed (only after the commit), what the committed step says,
 * and that a re-delivered continuation runs once — through the stored document,
 * not through in-memory state.
 */
class ConversationServiceContinuationTest {

    private static final Environment ENV = Environment.production;
    private static final String AGENT_ID = "0123456789abcdef01234567";
    private static final int AGENT_VERSION = 1;
    private static final String CONVERSATION_ID = "0123456789abcdef89abcdef";
    private static final String USER_ID = "user-job";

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
    private IAgent agent;
    @Mock
    private IConversation conversation;

    private final AtomicLong now = new AtomicLong(System.currentTimeMillis());
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private ConversationService conversationService;
    private final List<IConversationMemory> builtOver = new ArrayList<>();
    private final List<IConversationOutputRenderer> renderers = new ArrayList<>();

    /** What the agent's deployed version sets. */
    private ContinuationPolicy policy = new ContinuationPolicy(3, "go on");
    /** What the next pipeline run emits and how it settles. */
    private List<String> actions = List.of("work", IConversation.CONTINUE_CONVERSATION);
    private ConversationState outcomeState = ConversationState.READY;

    @BeforeEach
    void setUp() throws Exception {
        MockitoAnnotations.openMocks(this);
        doReturn(conversationStateCache).when(cacheFactory).getCache("conversationState", ConversationService.CONVERSATION_STATE_CACHE_TTL);
        doReturn(new HashMap<String, String>()).when(contextLogger).createLoggingContext(any(), any(), any(), any());
        doReturn(QuotaCheckResult.OK).when(tenantQuotaService).acquireApiCallSlot();
        doReturn(agent).when(agentFactory).getAgent(ENV, AGENT_ID, AGENT_VERSION);
        doReturn(ConversationState.READY).when(conversationMemoryStore).getConversationState(CONVERSATION_ID);
        doReturn(1L).when(conversationMemoryStore).getRevision(CONVERSATION_ID);
        doReturn(snapshot(1)).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
        doReturn(false).when(conversation).isEnded();
        doReturn(60_000L).when(agent).getTurnDeadlineMs();
        doAnswer(inv -> {
            IConversationMemory memory = inv.getArgument(0);
            // What Agent.continueConversation does: the deployed version's settings.
            memory.setContinuationPolicy(policy);
            builtOver.add(memory);
            renderers.add(inv.getArgument(2));
            return conversation;
        }).when(agent).continueConversation(any(IConversationMemory.class), any(), any());
        // The "pipeline": emits the actions, settles, renders.
        doAnswer(inv -> {
            IConversationMemory memory = builtOver.getLast();
            // As Conversation.say does: the turn gets a step of its own.
            ((ConversationMemory) memory).startNextStep();
            memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ACTIONS.key(), new ArrayList<>(actions)));
            memory.setConversationState(outcomeState);
            renderers.getLast().renderOutput(memory);
            return null;
        }).when(conversation).say(anyString(), any());
        stubRuntimeInline();

        conversationService = new ConversationService(agentFactory, conversationMemoryStore, conversationDescriptorStore, userMemoryStore,
                conversationCoordinator, conversationSetup, cacheFactory, runtime, contextLogger, auditLedgerService, gdprComplianceService,
                tenantQuotaService, scheduleStore, agentStore, jsonSerialization, meters,
                ConversationServiceTestFixtures.hitlResumeEvent(), new CallerIdentityContext(null, null), 30);
        conversationService.turnIdempotency = new TurnIdempotencyService(600, 30, new SimpleMeterRegistry(), now::get);
        conversationService.conversationContinuations = new ConversationContinuations(scheduleStore, meters);
    }

    @Nested
    @DisplayName("arming")
    class Arming {

        @Test
        @DisplayName("the next turn is armed only after the turn that asked for it was committed")
        void armedAfterTheCommit() throws Exception {
            when(scheduleStore.createScheduleIfAbsent(any())).thenReturn(true);
            say(new InputData("start the job", new HashMap<>()));
            runQueuedTurns(1);

            InOrder order = inOrder(conversationMemoryStore, scheduleStore);
            order.verify(conversationMemoryStore).storeConversationMemorySnapshot(any());
            order.verify(scheduleStore).createScheduleIfAbsent(any());
            ConversationMemorySnapshot committed = persistedSnapshot();
            assertEquals(1, ((Number) stepValue(committed, ConversationContinuations.STEP_NEXT)).intValue(),
                    "the committed step says which continuation it scheduled");

            ScheduleConfiguration armed = armedSchedule();
            assertEquals("go on", armed.getMessage());
            assertEquals(1, armed.getMetadata().get(ConversationContinuations.METADATA_NUMBER_KEY));
            assertEquals(USER_ID, armed.getUserId());

            // The outbox record went into the same write as the step: what a crash
            // right after the commit leaves for the recovery sweep.
            PendingContinuation pending = committed.getPendingContinuation();
            assertNotNull(pending, "the committed turn carries its outbox record");
            assertEquals(1, pending.getNumber());
            assertEquals("go on", pending.getInput());
            assertEquals(ENV.toString(), pending.getEnvironment(), "recorded with the turn's environment");
            // A null id on both sides would pass the comparisons below (legacy rows
            // have none), so the record must carry the committed step's decision.
            assertNotNull(pending.getDecisionId(), "the outbox record names its decision");
            assertEquals(pending.getDecisionId(), stepValue(committed, ConversationContinuations.STEP_DECISION),
                    "the record names the committed step's decision");
            assertEquals(pending.getDecisionId(), armed.getMetadata().get(ConversationContinuations.METADATA_DECISION_KEY));
            assertEquals(ConversationContinuations.scheduleId(CONVERSATION_ID, 1, pending.getDecisionId()), armed.getId());
        }

        @Test
        @DisplayName("a turn queued while an earlier one was cancelled decides after that cancel: its continuation is stored and armed")
        void queuedBehindACancel() throws Exception {
            when(scheduleStore.createScheduleIfAbsent(any())).thenReturn(true);
            say(new InputData("start another job", new HashMap<>()));
            // The cancel moves no revision, so the turn is not reloaded.
            var withdrawal = new ContinuationWithdrawal(7, 7, List.of());
            doReturn(new StateAndRevision(ConversationState.READY, 1L, null, withdrawal)).when(conversationMemoryStore)
                    .getStateAndRevision(CONVERSATION_ID);
            runQueuedTurns(1);

            verify(conversationMemoryStore, times(1)).loadConversationMemorySnapshot(CONVERSATION_ID);
            ConversationMemorySnapshot committed = persistedSnapshot();
            assertEquals(7L, committed.getPendingContinuation().getEpoch());
            assertFalse(withdrawal.covers(committed.getPendingContinuation()));
            assertEquals(7L, armedSchedule().getMetadata().get(ConversationContinuations.METADATA_EPOCH_KEY), "and the fire will not refuse it");
        }

        @Test
        @DisplayName("a cancel landing while the turn runs still outdates its decision")
        void cancelWhileTheTurnRuns() throws Exception {
            doReturn(new StateAndRevision(ConversationState.READY, 1L, null, new ContinuationWithdrawal(7, 7, List.of())))
                    .when(conversationMemoryStore).getStateAndRevision(CONVERSATION_ID);
            say(new InputData("start another job", new HashMap<>()));
            var landed = new ContinuationWithdrawal(8, 8, List.of());
            doAnswer(inv -> {
                doReturn(new StateAndRevision(ConversationState.READY, 1L, null, landed)).when(conversationMemoryStore)
                        .getStateAndRevision(CONVERSATION_ID);
                IConversationMemory memory = builtOver.getLast();
                ((ConversationMemory) memory).startNextStep();
                memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ACTIONS.key(), new ArrayList<>(actions)));
                memory.setConversationState(ConversationState.READY);
                renderers.getLast().renderOutput(memory);
                return null;
            }).when(conversation).say(anyString(), any());
            runQueuedTurns(1);

            assertTrue(landed.covers(persistedSnapshot().getPendingContinuation()));
        }

        @Test
        @DisplayName("the turn holds its continuation commit lock while its decision is written, and not while it arms")
        void commitLockHeldThroughTheWrite() throws Exception {
            // What a cancel waits on before it withdraws: held through the write that
            // stores the decision, released before the arm (and its long-term writes).
            var heldDuringWrite = new AtomicReference<Boolean>();
            var heldDuringArm = new AtomicReference<Boolean>();
            doAnswer(inv -> {
                heldDuringWrite.set(builtOver.getLast().continuationCommitLock().isHeldByCurrentThread());
                return CONVERSATION_ID;
            }).when(conversationMemoryStore).storeConversationMemorySnapshot(any());
            doAnswer(inv -> {
                heldDuringArm.set(builtOver.getLast().continuationCommitLock().isHeldByCurrentThread());
                return true;
            }).when(scheduleStore).createScheduleIfAbsent(any());

            say(new InputData("start the job", new HashMap<>()));
            runQueuedTurns(1);

            assertEquals(Boolean.TRUE, heldDuringWrite.get(), "held while the decision is written");
            assertEquals(Boolean.FALSE, heldDuringArm.get(), "released before the arm");
            assertFalse(builtOver.getLast().continuationCommitLock().isLocked(), "released when the turn is done");
            assertNotNull(persistedSnapshot().getPendingContinuation());
        }

        @Test
        @DisplayName("a commit that fails releases the continuation commit lock, so a cancel does not wait on it")
        void commitLockReleasedWhenTheWriteFails() throws Exception {
            doThrow(new ResourceStoreException("down")).when(conversationMemoryStore).storeConversationMemorySnapshot(any());

            say(new InputData("start the job", new HashMap<>()));
            runQueuedTurns(1);

            assertFalse(builtOver.getLast().continuationCommitLock().isLocked());
            verify(scheduleStore, never()).createScheduleIfAbsent(any());
        }

        @Test
        @DisplayName("an administrator in their own conversation: bookedByAdmin is recorded although the arm runs after the binding ended")
        void adminBookingSurvivesTheCompletionCallback() throws Exception {
            var callers = new CallerIdentityContext(null, null);
            // The request thread's caller: captured by say(), bound around the pipeline
            // run,
            // and gone again by the time the completion callback arms the continuation.
            callers.bind(new CallerIdentity(null, USER_ID, null, Map.of(), true));
            try {
                say(new InputData("start the job", new HashMap<>()));
            } finally {
                callers.clear();
            }
            runQueuedTurns(1);

            assertEquals(Boolean.TRUE, armedSchedule().getMetadata().get(ConversationContinuations.METADATA_BOOKED_BY_ADMIN_KEY));
        }

        @Test
        @DisplayName("an ordinary booking records bookedByAdmin false")
        void ordinaryBookingRecordsFalse() throws Exception {
            var callers = new CallerIdentityContext(null, null);
            callers.bind(new CallerIdentity(null, USER_ID, null, Map.of(), false));
            try {
                say(new InputData("start the job", new HashMap<>()));
            } finally {
                callers.clear();
            }
            runQueuedTurns(1);

            assertEquals(Boolean.FALSE, armedSchedule().getMetadata().get(ConversationContinuations.METADATA_BOOKED_BY_ADMIN_KEY));
        }

        @Test
        @DisplayName("a turn with no caller in a person's conversation (e.g. a schedule fire) books an ordinary, re-checked chain")
        void noCallerInAPersonsConversationRecordsFalse() throws Exception {
            say(new InputData("start the job", new HashMap<>()));
            runQueuedTurns(1);

            assertEquals(Boolean.FALSE, armedSchedule().getMetadata().get(ConversationContinuations.METADATA_BOOKED_BY_ADMIN_KEY));
            assertNull(stepValue(persistedSnapshot(), ConversationContinuations.STEP_STARTED_BY_NO_PERSON));
        }

        @Test
        @DisplayName("a turn no person drove in a channel user's conversation books a chain without the marker")
        void noPersonBookingRecordsNoMarker() throws Exception {
            var channelOwned = snapshot(1);
            channelOwned.setUserId("slack:T1:U2");
            doReturn(channelOwned).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            say(new InputData("start the job", new HashMap<>()));
            runQueuedTurns(1);

            assertFalse(armedSchedule().getMetadata().containsKey(ConversationContinuations.METADATA_BOOKED_BY_ADMIN_KEY));
            // Persisted with the turn, so a turn that pauses keeps it across the resume.
            assertEquals(Boolean.TRUE, stepValue(persistedSnapshot(), ConversationContinuations.STEP_STARTED_BY_NO_PERSON));
        }

        @Test
        @DisplayName("default off: nothing is armed and the committed step records why")
        void defaultOff() throws Exception {
            policy = ContinuationPolicy.OFF;

            say(new InputData("start the job", new HashMap<>()));
            runQueuedTurns(1);

            verify(scheduleStore, never()).createScheduleIfAbsent(any());
            assertEquals(ConversationContinuations.REASON_DISABLED, stepValue(persistedSnapshot(), ConversationContinuations.STEP_REFUSED));
        }

        @Test
        @DisplayName("a turn that pauses for a human arms nothing, whatever it emitted")
        void pausedTurn() throws Exception {
            outcomeState = ConversationState.AWAITING_HUMAN;
            doReturn(true).when(conversationMemoryStore).storeConversationMemorySnapshotIfState(any(), any());

            say(new InputData("start the job", new HashMap<>()));
            runQueuedTurns(1);

            verify(scheduleStore, never()).createScheduleIfAbsent(any());
        }

        @Test
        @DisplayName("a turn whose commit failed arms nothing")
        void commitFailed() throws Exception {
            doThrow(new ResourceStoreException("down")).when(conversationMemoryStore).storeConversationMemorySnapshot(any());

            say(new InputData("start the job", new HashMap<>()));
            runQueuedTurns(1);

            verify(scheduleStore, never()).createScheduleIfAbsent(any());
        }

        @Test
        @DisplayName("a turn that failed arms nothing")
        void failedTurn() throws Exception {
            outcomeState = ConversationState.ERROR;

            say(new InputData("start the job", new HashMap<>()));
            runQueuedTurns(1);

            verify(scheduleStore, never()).createScheduleIfAbsent(any());
        }

        @Test
        @DisplayName("ending the conversation withdraws its pending continuation")
        void endWithdraws() throws Exception {
            conversationService.endConversation(CONVERSATION_ID);

            verify(scheduleStore).deleteSchedulesByName(ConversationContinuations.scheduleName(CONVERSATION_ID));
        }
    }

    @Nested
    @DisplayName("the continuation turn")
    class ContinuationTurn {

        @Test
        @DisplayName("is marked with its number on the committed step, runs under the agent's turn deadline, and arms the next")
        void markedAndChained() throws Exception {
            say(continuationInput(1));
            runQueuedTurns(1);

            ConversationMemorySnapshot persisted = persistedSnapshot();
            assertTrue(ConversationContinuations.ranIn(persisted, 1));
            assertNotNull(builtOver.getLast().getTurnDeadline(), "every continuation is a turn with the agent's deadline");
            assertEquals(2, ((Number) stepValue(persisted, ConversationContinuations.STEP_NEXT)).intValue());
        }

        @Test
        @DisplayName("the last allowed continuation runs but arms no further one")
        void lastOneArmsNothing() throws Exception {
            doReturn(snapshotWithContinuations(2)).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            say(continuationInput(3));
            runQueuedTurns(1);

            assertTrue(ConversationContinuations.ranIn(persistedSnapshot(), 3));
            verify(scheduleStore, never()).createScheduleIfAbsent(any());
            assertEquals(ConversationContinuations.REASON_LIMIT, stepValue(persistedSnapshot(), ConversationContinuations.STEP_REFUSED));
        }

        @Test
        @DisplayName("withdrawn while it was queued — on another node, which moves no revision — it does not run and stores nothing")
        void withdrawnWhileQueued() throws Exception {
            var input = continuationInput(1);
            input.setContinuationArm(new ContinuationArm(5L, "schedule-1", "decision-1"));
            say(input);
            doReturn(new ContinuationWithdrawal(6, 1, List.of())).when(conversationMemoryStore).readContinuationWithdrawal(CONVERSATION_ID);
            runQueuedTurns(1);

            verify(conversation, never()).say(anyString(), any());
            verify(conversationMemoryStore, never()).storeConversationMemorySnapshot(any());
        }

        @Test
        @DisplayName("the withdrawal is asked for only once the turn is registered, where a cancel looks again")
        void askedOnceRegistered() throws Exception {
            var input = continuationInput(1);
            input.setContinuationArm(new ContinuationArm(5L, "schedule-1", "decision-1"));
            say(input);
            var cancelled = new AtomicReference<IConversationService.CancelOutcome>();
            doAnswer(inv -> {
                // The cancel reaches the conversation in the very moment of the check.
                if (cancelled.get() == null) {
                    cancelled.set(conversationService.cancelConversation(CONVERSATION_ID, ControlSignal.CANCEL_GRACEFUL, "owner"));
                }
                return null;
            }).when(conversationMemoryStore).readContinuationWithdrawal(CONVERSATION_ID);
            runQueuedTurns(1);

            assertEquals(IConversationService.CancelOutcome.CANCELLED, cancelled.get(), "the cancel finds the turn");
            assertTrue(builtOver.getLast().isCancelled());
        }

        @Test
        @DisplayName("a withdrawal of an earlier decision does not stop it")
        void earlierWithdrawalDoesNotStopIt() throws Exception {
            var input = continuationInput(1);
            input.setContinuationArm(new ContinuationArm(6L, "schedule-1", "decision-1"));
            doReturn(new ContinuationWithdrawal(6, 1, List.of("decision-0"))).when(conversationMemoryStore)
                    .readContinuationWithdrawal(CONVERSATION_ID);
            say(input);
            runQueuedTurns(1);

            verify(conversation).say(anyString(), any());
        }

        @Test
        @DisplayName("a failed continuation turn is not marked: its retry runs it again")
        void failedNotMarked() throws Exception {
            outcomeState = ConversationState.ERROR;

            say(continuationInput(1));
            runQueuedTurns(1);

            assertFalse(ConversationContinuations.ranIn(persistedSnapshot(), 1));
        }
    }

    /**
     * A turn without a caller, started from another agent's pipeline, with the real
     * chain policy and the real connection resolver: the turn is handed to a pool
     * thread, where its agent, which an administrator approved, asks for the
     * person's own account and for a service connection.
     */
    @Nested
    @DisplayName("the person's own account in a turn without a caller")
    class PersonalAccounts {

        private static final String CALLING_AGENT = "0000000000000000000000a1";
        private static final String CALLING_WORKFLOW = "0000000000000000000000f1";
        private static final String WORKFLOW = "0000000000000000000000f2";
        private static final URI TARGET = URI.create("https://api.example.com/mail");

        private final IWorkflowStore workflowStore = mock(IWorkflowStore.class);
        private final AccessTokenSupplier tokens = mock(AccessTokenSupplier.class);
        private final List<String> personal = new ArrayList<>();
        private final List<String> service = new ArrayList<>();
        private final List<Boolean> onAnotherThread = new ArrayList<>();
        private final List<Boolean> callerWithheld = new ArrayList<>();
        private boolean failing;
        private ExecutorService pool;

        @BeforeEach
        void setUp() throws Exception {
            pool = Executors.newSingleThreadExecutor();
            saved(CALLING_AGENT, 3, CALLING_WORKFLOW, 2, false);
            saved(AGENT_ID, AGENT_VERSION, WORKFLOW, 1, true);
            var authorPolicy = new CallerTokenAuthorPolicy(mock(SecurityIdentity.class), jsonSerialization, true, List.of("eddi-admin"));
            var chainPolicy = new CallerTokenChainPolicy(authorPolicy, () -> mock(IResourceClientLibrary.class), () -> workflowStore,
                    () -> agentStore);
            var principals = new ResolutionPrincipalContext();
            conversationService.callerTokenChainPolicy = chainPolicy;
            conversationService.resolutionPrincipalContext = principals;
            var resolver = resolver(chainPolicy, principals);

            var stored = snapshot(1);
            stored.setResolutionProvenance(ResolutionPrincipal.Provenance.VERIFIED);
            doReturn(stored).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            doReturn("own-token").when(tokens).accessToken(any(), eq(USER_ID));
            doCallRealMethod().when(tokens).boundAccessToken(any(), any());
            runOnThePool();
            Thread testThread = Thread.currentThread();
            Answer<Void> pipeline = inv -> {
                boolean rerun = inv.getMethod().getName().equals("rerun");
                onAnotherThread.add(Thread.currentThread() != testThread);
                CallerIdentity caller = new CallerIdentityContext(null, null).current();
                callerWithheld.add(caller == null ? null : caller.credentialsWithheld());
                CallerIdentityContext.bindExecutingChain(new ExecutingChain(AGENT_ID, AGENT_VERSION, WORKFLOW, 1));
                try {
                    personal.add(resolve(resolver, "personal-mail"));
                    service.add(resolve(resolver, "service-mail"));
                } finally {
                    CallerIdentityContext.bindExecutingChain(null);
                }
                IConversationMemory memory = builtOver.getLast();
                if (!rerun) {
                    ((ConversationMemory) memory).startNextStep();
                }
                memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ACTIONS.key(), new ArrayList<>(actions)));
                memory.setConversationState(failing ? ConversationState.ERROR : outcomeState);
                renderers.getLast().renderOutput(memory);
                if (failing) {
                    throw new LifecycleException("the model did not answer");
                }
                return null;
            };
            doAnswer(pipeline).when(conversation).say(anyString(), any());
            doAnswer(pipeline).when(conversation).rerun(any());
        }

        @AfterEach
        void tearDown() {
            CallerIdentityContext.bindExecutingChain(null);
            pool.shutdownNow();
        }

        @Test
        @DisplayName("is not used when the calling agent is not approved, and neither in the continuation the turn asks for")
        void notUsedBehindAnUnapprovedAgent() throws Exception {
            sayFromInside(new ExecutingChain(CALLING_AGENT, 3, CALLING_WORKFLOW, 2));
            runQueuedTurns(1);

            assertEquals(List.of(true), onAnotherThread);
            assertEquals(List.of("NOT_PERMITTED"), personal);
            assertEquals(List.of("Bearer service-token"), service, "a service connection is nobody's own account");
            verify(tokens, never()).accessToken(any(), any());

            // The continuation fires later, from the poller: no caller and no chain.
            var committed = persistedSnapshot();
            assertEquals(1, ((Number) stepValue(committed, ConversationContinuations.STEP_NEXT)).intValue());
            doReturn(committed).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            clearInvocations(conversationCoordinator);
            say(continuationInput(1));
            runQueuedTurns(1);
            assertEquals(List.of("NOT_PERMITTED", "NOT_PERMITTED"), personal);
            verify(tokens, never()).accessToken(any(), any());

            // And the one that one asks for.
            doReturn(persistedSnapshot()).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            clearInvocations(conversationCoordinator);
            say(continuationInput(2));
            runQueuedTurns(1);
            assertEquals(3, personal.size());
            verify(tokens, never()).accessToken(any(), any());
        }

        @Test
        @DisplayName("is used behind an approved agent, in the person's own turn, and in the continuation of either")
        void usedOtherwise() throws Exception {
            saved(CALLING_AGENT, 3, CALLING_WORKFLOW, 2, true);
            sayFromInside(new ExecutingChain(CALLING_AGENT, 3, CALLING_WORKFLOW, 2));
            runQueuedTurns(1);
            assertEquals(List.of("Bearer own-token"), personal);
            assertNull(stepValue(persistedSnapshot(), CallerTokenChainPolicy.STEP_CREDENTIALS_WITHHELD));

            doReturn(persistedSnapshot()).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            clearInvocations(conversationCoordinator);
            say(continuationInput(1));
            runQueuedTurns(1);
            assertEquals(List.of("Bearer own-token", "Bearer own-token"), personal);

            clearInvocations(conversationCoordinator);
            say(new InputData("again", new HashMap<>()));
            runQueuedTurns(1);
            assertEquals(3, Collections.frequency(personal, "Bearer own-token"));
        }

        @ParameterizedTest(name = "the first run failed: {0}")
        @ValueSource(booleans = {false, true})
        @DisplayName("is not used when the person has a withheld turn run again, nor in its continuation, but in their next message and its rerun")
        void rerunOfAWithheldTurn(boolean firstRunFailed) throws Exception {
            failing = firstRunFailed;
            sayFromInside(new ExecutingChain(CALLING_AGENT, 3, CALLING_WORKFLOW, 2));
            runQueuedTurns(1);
            failing = false;
            assertEquals(List.of("NOT_PERMITTED"), personal);

            IConversationMemory ran = builtOver.getLast();
            assertEquals(true, conversationService.describeTurn(null, ran, CONVERSATION_ID, null, true, null).get("credentialsWithheld"),
                    "a rerun that ends in the dead letters is replayed that way");
            assertNull(conversationService.describeTurn(null, ran, CONVERSATION_ID, null, false, null).get("credentialsWithheld"));

            next(new InputData("", new HashMap<>()), true);
            assertEquals(List.of("NOT_PERMITTED", "NOT_PERMITTED"), personal);
            assertEquals(Boolean.TRUE, callerWithheld.getLast(), "nor does the person's own sign-in go along");
            assertEquals(true, onAnotherThread.getLast());
            assertEquals(true, stepValue(persistedSnapshot(), CallerTokenChainPolicy.STEP_CREDENTIALS_WITHHELD));

            next(continuationInput(1), false);
            assertEquals(3, Collections.frequency(personal, "NOT_PERMITTED"));
            verify(tokens, never()).accessToken(any(), any());

            next(new InputData("my own question", new HashMap<>()), false);
            next(new InputData("", new HashMap<>()), true);
            assertEquals(List.of("Bearer own-token", "Bearer own-token"), personal.subList(3, 5));
            assertEquals(Boolean.FALSE, callerWithheld.getLast());
            assertNull(stepValue(persistedSnapshot(), CallerTokenChainPolicy.STEP_CREDENTIALS_WITHHELD));
        }

        @Test
        @DisplayName("is not used in a continuation that waited while a withheld turn asked for the same number, and its dead letter says so")
        void decidedAgainOverTheNewerConversation() throws Exception {
            sayFromInside(new ExecutingChain(CALLING_AGENT, 3, CALLING_WORKFLOW, 2));
            runQueuedTurns(1);
            var askedWithheld = persistedSnapshot();
            askedWithheld.setRevision(2L);
            var before = snapshot(1);
            before.setResolutionProvenance(ResolutionPrincipal.Provenance.VERIFIED);
            doReturn(before).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            clearInvocations(conversationCoordinator);
            say(new InputData("my own question", new HashMap<>()));
            runQueuedTurns(1);
            var askedByThePerson = persistedSnapshot();
            askedByThePerson.setRevision(1L);
            assertEquals(List.of("NOT_PERMITTED", "Bearer own-token"), personal);

            doReturn(askedByThePerson).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            clearInvocations(conversationCoordinator);
            say(continuationInput(1));
            @SuppressWarnings("unchecked")
            ArgumentCaptor<Callable<Void>> queued = ArgumentCaptor.forClass(Callable.class);
            verify(conversationCoordinator).submitInOrder(eq(CONVERSATION_ID), queued.capture());
            var described = (IDescribedTask) queued.getValue();
            assertNull(described.describe().get("credentialsWithheld"), "as admitted");

            doReturn(askedWithheld).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            doReturn(2L).when(conversationMemoryStore).getRevision(CONVERSATION_ID);
            queued.getValue().call();

            assertEquals("NOT_PERMITTED", personal.getLast());
            assertEquals(3, personal.size());
            assertEquals(true, stepValue(persistedSnapshot(), CallerTokenChainPolicy.STEP_CREDENTIALS_WITHHELD));
            assertEquals(true, described.describe().get("credentialsWithheld"));
        }

        @Test
        @DisplayName("is decided once for a turn: its caller, its mark and its dead letter agree when the chain is judged differently a moment later")
        void decidedOnce() throws Exception {
            var judged = mock(CallerTokenChainPolicy.class);
            conversationService.callerTokenChainPolicy = judged;
            // The turn's description asks first, then the turn.
            doReturn(false, true, false).when(judged).outerChainWithholds();
            var callers = new CallerIdentityContext(null, null);
            callers.bind(new CallerIdentity("token", USER_ID, null, Map.of(), false));
            try {
                say(new InputData("hello", new HashMap<>()));
            } finally {
                callers.clear();
            }
            @SuppressWarnings("unchecked")
            ArgumentCaptor<Callable<Void>> queued = ArgumentCaptor.forClass(Callable.class);
            verify(conversationCoordinator).submitInOrder(eq(CONVERSATION_ID), queued.capture());
            assertEquals(true, ((IDescribedTask) queued.getValue()).describe().get("credentialsWithheld"));

            queued.getValue().call();

            assertEquals(List.of(true), callerWithheld);
            assertEquals(List.of("NOT_PERMITTED"), personal);
            assertEquals(true, stepValue(persistedSnapshot(), CallerTokenChainPolicy.STEP_CREDENTIALS_WITHHELD));
        }

        /** The person's next request, over what the last turn stored. */
        private void next(InputData input, boolean rerun) throws Exception {
            doReturn(persistedSnapshot()).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            clearInvocations(conversationCoordinator);
            var callers = new CallerIdentityContext(null, null);
            callers.bind(new CallerIdentity(null, USER_ID, null, Map.of(), false));
            try {
                conversationService.say(CONVERSATION_ID, false, true, List.of(), input, rerun, mock(ConversationResponseHandler.class));
            } finally {
                callers.clear();
            }
            runQueuedTurns(1);
        }

        private void sayFromInside(ExecutingChain calling) throws Exception {
            CallerIdentityContext.bindExecutingChain(calling);
            try {
                say(new InputData("start the job", new HashMap<>()));
            } finally {
                CallerIdentityContext.bindExecutingChain(null);
            }
        }

        private String resolve(ConnectionResolver resolver, String connection) {
            try {
                return resolver.resolve("${connection:" + connection + "}", TARGET, null, SecretAccess.outsideAgentGrants("test")).headerValue();
            } catch (ConnectionException refused) {
                return refused.getReason().name();
            }
        }

        private void saved(String agentId, int agentVersion, String workflowId, int workflowVersion, boolean byAnAuthor) throws Exception {
            var agent = new AgentConfiguration();
            agent.setWorkflows(new ArrayList<>(
                    List.of(URI.create("eddi://ai.labs.workflow/workflowstore/workflows/" + workflowId + "?version=" + workflowVersion))));
            agent.setCallerTokenAuthor(byAnAuthor);
            when(agentStore.read(agentId, agentVersion)).thenReturn(agent);
            var workflow = new WorkflowConfiguration();
            workflow.setCallerTokenAuthor(byAnAuthor);
            when(workflowStore.read(workflowId, workflowVersion)).thenReturn(workflow);
        }

        private ConnectionResolver resolver(CallerTokenChainPolicy policy, ResolutionPrincipalContext principals) throws Exception {
            var perUser = new ConnectionConfiguration();
            perUser.setName("personal-mail");
            perUser.setAuthType(AuthType.OAUTH2_AUTHORIZATION_CODE);
            perUser.setBinding(Binding.PER_USER);
            perUser.setBaseUrlAllowlist(List.of("https://api.example.com"));
            var oauth = new OAuthConfig();
            oauth.setTokenUrl("https://auth.example.com/token");
            oauth.setAuthorizationUrl("https://auth.example.com/authorize");
            oauth.setClientId("client");
            oauth.setClientSecret("${vault:client-secret}");
            perUser.setOauth(oauth);
            var shared = new ConnectionConfiguration();
            shared.setName("service-mail");
            shared.setAuthType(AuthType.STATIC);
            shared.setBinding(Binding.SERVICE);
            shared.setBaseUrlAllowlist(List.of("https://api.example.com"));
            var header = new StaticAuth();
            header.setHeaderName("Authorization");
            header.setValueTemplate("Bearer service-token");
            shared.setStaticAuth(header);
            ConnectionRegistry registry = mock(ConnectionRegistry.class);
            when(registry.require(any(ConnectionReference.class)))
                    .thenAnswer(inv -> inv.getArgument(0).toString().contains("personal-mail") ? perUser : shared);
            SecretResolver secrets = mock(SecretResolver.class);
            GlobalVariableResolver variables = mock(GlobalVariableResolver.class);
            when(secrets.resolveValue(anyString(), any())).thenAnswer(inv -> inv.getArgument(0));
            when(variables.resolveValue(anyString())).thenAnswer(inv -> inv.getArgument(0));
            var resolver = new ConnectionResolver(registry, new CredentialReferenceResolver(secrets, variables),
                    new CallerIdentityContext(null, null),
                    new SimpleMeterRegistry(), tokens, true);
            inject(resolver, "resolutionPrincipalContext", principals);
            inject(resolver, "personalAccountPolicy", policy);
            return resolver;
        }

        private static void inject(ConnectionResolver resolver, String name, Object value) throws Exception {
            Field field = ConnectionResolver.class.getDeclaredField(name);
            field.setAccessible(true);
            field.set(resolver, value);
        }

        @SuppressWarnings("unchecked")
        private void runOnThePool() {
            doAnswer(invocation -> {
                Callable<Object> callable = invocation.getArgument(0);
                IRuntime.IFinishedExecution<Object> listener = invocation.getArgument(1);
                Object result = pool.submit(() -> {
                    Object value = callable.call();
                    listener.onComplete(value);
                    return value;
                }).get();
                return CompletableFuture.completedFuture(result);
            }).when(runtime).submitCallable(any(Callable.class), any(IRuntime.IFinishedExecution.class), any());
        }
    }

    @Nested
    @DisplayName("once only, through the store")
    class OnceOnly {

        @Test
        @DisplayName("fire twice (a stolen claim): the second fire reads the committed marker and the pipeline runs once")
        void fireTwiceRunsOnce() throws Exception {
            runCoordinatorInline();
            // A store that reads back what it was last given: the fire confirms the turn
            // committed by finding its marker there.
            var latest = new AtomicReference<>(snapshot(1));
            doAnswer(inv -> latest.get()).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            doAnswer(inv -> {
                latest.set(inv.getArgument(0));
                return CONVERSATION_ID;
            }).when(conversationMemoryStore).storeConversationMemorySnapshot(any());
            var handler = new ContinuationFireHandler(conversationService, conversationMemoryStore,
                    conversationService.conversationContinuations);
            var metadata = ConversationContinuations.metadata(CONVERSATION_ID, 1, 3);

            assertEquals(FireStatus.COMPLETED.name(), handler.fire(metadata, "schedule-1", USER_ID, "go on", Duration.ofSeconds(5)).status());
            // What the store now holds is what the first turn committed.
            doReturn(persistedSnapshot()).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            // A fresh node: nothing in memory to remember the first fire by.
            conversationService.turnIdempotency = new TurnIdempotencyService(600, 30, new SimpleMeterRegistry(), now::get);
            assertEquals(FireStatus.COMPLETED.name(), handler.fire(metadata, "schedule-1", USER_ID, "go on", Duration.ofSeconds(5)).status());

            verify(conversation, times(1)).say(anyString(), any());
        }

        @Test
        @DisplayName("cluster: two deliveries queued before either ran — the lease serializes them and the second does not run")
        void leaseSerializesDuplicates() throws Exception {
            say(continuationInput(1));
            runQueuedTurns(1);
            ConversationMemorySnapshot committed = persistedSnapshot();
            committed.setRevision(2L);

            // The second delivery was admitted on another node from the document BEFORE
            // the first committed.
            conversationService.turnIdempotency = new TurnIdempotencyService(600, 30, new SimpleMeterRegistry(), now::get);
            doReturn(snapshot(1)).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            ConversationResponseHandler duplicate = mock(ConversationResponseHandler.class);
            conversationService.say(CONVERSATION_ID, false, true, List.of(), continuationInput(1), false, duplicate);

            // When it holds the lease the document has moved on to the first's commit.
            doReturn(committed).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            doReturn(2L).when(conversationMemoryStore).getRevision(CONVERSATION_ID);
            @SuppressWarnings("unchecked")
            ArgumentCaptor<Callable<Void>> captor = ArgumentCaptor.forClass(Callable.class);
            verify(conversationCoordinator, times(2)).submitInOrder(eq(CONVERSATION_ID), captor.capture());
            captor.getAllValues().getLast().call();

            verify(conversation, times(1)).say(anyString(), any());
            verify(duplicate, timeout(2000)).onSkipped(any());
        }

        @Test
        @DisplayName("a delivery that loads the conversation after the first one committed is refused on its first build")
        void firstBuildRefusesANumberThatRan() throws Exception {
            conversationService.turnIdempotency = null;
            say(continuationInput(1));
            runQueuedTurns(1);
            ConversationMemorySnapshot committed = persistedSnapshot();

            // The second delivery's fire checked the conversation before that commit, but
            // its turn loads the committed document: no rebuild, so the first build checks.
            doReturn(committed).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            ConversationResponseHandler duplicate = mock(ConversationResponseHandler.class);
            assertThrows(TurnIdempotencyService.TurnAlreadyRecordedException.class,
                    () -> conversationService.say(CONVERSATION_ID, false, true, List.of(), continuationInput(1), false, duplicate));

            verify(conversation, times(1)).say(anyString(), any());
            verify(conversationCoordinator, times(1)).submitInOrder(eq(CONVERSATION_ID), any());
            verify(duplicate, never()).onComplete(any());
        }

        @Test
        @DisplayName("the lease check holds on the continuation marker alone, with the Idempotency-Key feature off")
        void leaseCheckWithoutIdempotencyKeys() throws Exception {
            conversationService.turnIdempotency = null;
            say(continuationInput(1));
            runQueuedTurns(1);
            ConversationMemorySnapshot committed = persistedSnapshot();
            committed.setRevision(2L);

            doReturn(snapshot(1)).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            ConversationResponseHandler duplicate = mock(ConversationResponseHandler.class);
            conversationService.say(CONVERSATION_ID, false, true, List.of(), continuationInput(1), false, duplicate);
            doReturn(committed).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            doReturn(2L).when(conversationMemoryStore).getRevision(CONVERSATION_ID);
            @SuppressWarnings("unchecked")
            ArgumentCaptor<Callable<Void>> captor = ArgumentCaptor.forClass(Callable.class);
            verify(conversationCoordinator, times(2)).submitInOrder(eq(CONVERSATION_ID), captor.capture());
            captor.getAllValues().getLast().call();

            verify(conversation, times(1)).say(anyString(), any());
            verify(duplicate, timeout(2000)).onSkipped(any());
        }
    }

    /**
     * A turn that may run only on a history written for a discussion's audience
     * ({@code InputData#getHistoryAudience}): checked on the document the turn runs
     * on, not on the one its sender looked at.
     */
    @Nested
    @DisplayName("a turn bound to the audience of the history it continues")
    class HistoryAudience {

        private static ConversationMemorySnapshot handedOver(String... discussionPerStep) {
            var snapshot = snapshot(discussionPerStep.length);
            for (int i = 0; i < discussionPerStep.length; i++) {
                if (discussionPerStep[i] != null) {
                    snapshot.getConversationSteps().get(i).getWorkflows().getFirst().getLifecycleTasks()
                            .add(new ResultSnapshot("context:originGroupConversationId",
                                    new Context(Context.ContextType.string, discussionPerStep[i]), null, new Date(), null, true));
                    snapshot.getConversationSteps().get(i).getWorkflows().getFirst().getLifecycleTasks()
                            .add(new ResultSnapshot("discussion:sharedWithOtherHumans", true, null, new Date(), null, false));
                }
            }
            return snapshot;
        }

        private static InputData forAudience(String discussion) {
            var input = new InputData("more", new HashMap<>());
            input.setHistoryAudience(Set.of(discussion));
            return input;
        }

        @Test
        @DisplayName("every stored turn was handed over from the discussion: the turn runs")
        void runsOnAHistoryOfItsAudience() throws Exception {
            doReturn(handedOver("gc-1", "gc-1")).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            say(forAudience("gc-1"));
            runQueuedTurns(1);

            verify(conversation, times(1)).say(anyString(), any());
        }

        @Test
        @DisplayName("a turn its user sent directly is already stored: refused before anything is queued")
        void refusedOnTheFirstBuild() throws Exception {
            doReturn(handedOver("gc-1", null)).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            assertThrows(IConversationService.ConversationHistoryAudienceException.class, () -> say(forAudience("gc-1")));

            verify(conversation, never()).say(anyString(), any());
            verify(conversationCoordinator, never()).submitInOrder(eq(CONVERSATION_ID), any());
        }

        @Test
        @DisplayName("its user writes into the conversation while the turn is queued: the turn finds it when its own turn comes up and runs nothing")
        void refusedWhenAPrivateTurnCommittedMeanwhile() throws Exception {
            // What the sender's check and the request-time load both saw.
            doReturn(handedOver("gc-1")).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            ConversationResponseHandler handler = mock(ConversationResponseHandler.class);
            conversationService.say(CONVERSATION_ID, false, true, List.of(), forAudience("gc-1"), false, handler);

            // The user's own turn commits before the queued one runs.
            ConversationMemorySnapshot withPrivateTurn = handedOver("gc-1", null);
            withPrivateTurn.setRevision(2L);
            doReturn(withPrivateTurn).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            doReturn(2L).when(conversationMemoryStore).getRevision(CONVERSATION_ID);
            runQueuedTurns(1);

            verify(conversation, never()).say(anyString(), any());
            verify(handler, timeout(2000)).onSkipped(any());
            verify(handler, never()).onComplete(any());
        }

        /** Every turn handed over from the discussion, while nobody else read it. */
        private static ConversationMemorySnapshot ranForTheStarter() {
            var snapshot = handedOver("gc-1");
            snapshot.getConversationSteps().getFirst().getWorkflows().getFirst().getLifecycleTasks().removeLast();
            return snapshot;
        }

        /** A turn that names the discussion it answers into, and who reads it. */
        private InputData fromDiscussion(TeamLibraryEnvironment roster) {
            @SuppressWarnings("unchecked")
            Instance<TeamLibraryEnvironment> instance = mock(Instance.class);
            when(instance.isResolvable()).thenReturn(true);
            when(instance.get()).thenReturn(roster);
            conversationService.teamLibraryEnvironment = instance;
            var input = forAudience("gc-1");
            input.getContext().put("originGroupConversationId", new Context(Context.ContextType.string, "gc-1"));
            return input;
        }

        @Test
        @DisplayName("a turn that ran before other people took part refuses the history as well")
        void refusedOnATurnThatDidNotRunAsShared() throws Exception {
            doReturn(ranForTheStarter()).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            var roster = mock(TeamLibraryEnvironment.class);
            when(roster.isShared("gc-1")).thenReturn(true);

            assertThrows(IConversationService.ConversationHistoryAudienceException.class, () -> say(fromDiscussion(roster)));

            verify(conversationCoordinator, never()).submitInOrder(eq(CONVERSATION_ID), any());
        }

        @Test
        @DisplayName("while the starter is the only human any history runs")
        void runsWithOnlyTheStarter() throws Exception {
            doReturn(ranForTheStarter()).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            say(fromDiscussion(mock(TeamLibraryEnvironment.class)));
            runQueuedTurns(1);

            verify(conversation, times(1)).say(anyString(), any());
        }

        @Test
        @DisplayName("a person joins while the turn is queued, with nothing committed in between: seen when the turn starts")
        void refusedWhenSomebodyJoinsWhileQueued() throws Exception {
            doReturn(ranForTheStarter()).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            var roster = mock(TeamLibraryEnvironment.class);
            ConversationResponseHandler handler = mock(ConversationResponseHandler.class);
            conversationService.say(CONVERSATION_ID, false, true, List.of(), fromDiscussion(roster), false, handler);

            when(roster.isShared("gc-1")).thenReturn(true);
            runQueuedTurns(1);

            verify(conversation, never()).say(anyString(), any());
            verify(handler, timeout(2000)).onSkipped(any());
            verify(handler, never()).onComplete(any());
        }

        /**
         * A member's own conversation of the discussion: per turn, whether others read.
         */
        private static ConversationMemorySnapshot membersOwn(boolean... sharedPerStep) {
            var snapshot = snapshot(sharedPerStep.length);
            for (int i = 0; i < sharedPerStep.length; i++) {
                var data = snapshot.getConversationSteps().get(i).getWorkflows().getFirst().getLifecycleTasks();
                data.add(new ResultSnapshot("context:groupConversationId", new Context(Context.ContextType.string, "gc-1"), null, new Date(), null,
                        true));
                data.add(new ResultSnapshot("discussion:sharedWithOtherHumans", sharedPerStep[i], null, new Date(), null, false));
                if (!sharedPerStep[i]) {
                    data.add(new ResultSnapshot("discussion:ranForStarterAlone", true, null, new Date(), null, false));
                }
            }
            return snapshot;
        }

        private InputData membersTurn(TeamLibraryEnvironment roster) {
            var input = fromDiscussion(roster);
            input.getContext().remove("originGroupConversationId");
            input.getContext().put("groupConversationId", new Context(Context.ContextType.string, "gc-1"));
            return input;
        }

        private TeamLibraryEnvironment othersRead() {
            var roster = mock(TeamLibraryEnvironment.class);
            when(roster.isShared("gc-1")).thenReturn(true);
            return roster;
        }

        @Test
        @DisplayName("a member's turn goes on in its conversation while every turn of it was shared")
        void aMembersTurnRunsOnASharedHistory() throws Exception {
            doReturn(membersOwn(true, true)).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            say(membersTurn(othersRead()));
            runQueuedTurns(1);

            verify(conversation, times(1)).say(anyString(), any());
        }

        @Test
        @DisplayName("a member's turn is refused on a conversation that holds a turn made for the starter alone")
        void aMembersTurnIsRefusedOnceSomebodyJoined() throws Exception {
            doReturn(membersOwn(false, true)).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            assertThrows(IConversationService.ConversationHistoryAudienceException.class, () -> say(membersTurn(othersRead())));

            verify(conversationCoordinator, never()).submitInOrder(eq(CONVERSATION_ID), any());
        }

        private void rosterIs(TeamLibraryEnvironment roster) {
            fromDiscussion(roster);
        }

        @Test
        @DisplayName("a paused member's turn is not for others when it, or an earlier one, ran for the starter alone")
        void aPausedMembersTurnIsJudgedByItsStoredTurns() throws Exception {
            rosterIs(othersRead());

            doReturn(membersOwn(false)).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            assertTrue(conversationService.memberHistoryIsNotFor(CONVERSATION_ID, "gc-1"), "the paused turn is the only one");
            doReturn(membersOwn(false, true)).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            assertTrue(conversationService.memberHistoryIsNotFor(CONVERSATION_ID, "gc-1"));
            doReturn(membersOwn(true, true)).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            assertFalse(conversationService.memberHistoryIsNotFor(CONVERSATION_ID, "gc-1"), "every turn was shared");
        }

        @Test
        @DisplayName("a paused member's turn goes on while only the starter reads; unreadable turns do not")
        void aPausedMembersTurnGoesOnForTheStarterAlone() throws Exception {
            rosterIs(mock(TeamLibraryEnvironment.class));
            doReturn(membersOwn(false)).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            assertFalse(conversationService.memberHistoryIsNotFor(CONVERSATION_ID, "gc-1"));

            rosterIs(othersRead());
            doThrow(new IllegalStateException("db")).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            assertTrue(conversationService.memberHistoryIsNotFor(CONVERSATION_ID, "gc-1"));
        }

        private ConversationMemorySnapshot owing(ConversationState state) {
            var snapshot = membersOwn(false);
            snapshot.setEnvironment(ENV);
            snapshot.setConversationState(state);
            snapshot.setPendingLongTermWrites(new HashSet<>(Set.of("diet")));
            return snapshot;
        }

        @Test
        @DisplayName("a conversation without a next turn writes the memories it owes and forgets that it owed them")
        void owedMemoriesAreWrittenWithoutATurn() throws Exception {
            doReturn(owing(ConversationState.AWAITING_HUMAN)).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            doAnswer(inv -> {
                builtOver.getLast().setPendingLongTermWrites(Set.of());
                return true;
            }).when(conversation).storeOwedMemories();

            conversationService.storeOwedMemories(CONVERSATION_ID);

            ArgumentCaptor<ConversationMemorySnapshot> stored = ArgumentCaptor.forClass(ConversationMemorySnapshot.class);
            verify(conversationMemoryStore).storeConversationMemorySnapshotIfState(stored.capture(), eq(ConversationState.AWAITING_HUMAN));
            assertTrue(stored.getValue().getPendingLongTermWrites().isEmpty());
            verify(conversation, never()).say(anyString(), any());
        }

        @Test
        @DisplayName("owed memories are written through the writer that respects an erasure")
        void owedMemoriesGoThroughTheGuardedWriter() throws Exception {
            doReturn(owing(ConversationState.READY)).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            conversationService.owedMemoryWriter = mock(OwedMemoryWriter.class);

            conversationService.storeOwedMemories(CONVERSATION_ID);

            ArgumentCaptor<IPropertiesHandler> handler = ArgumentCaptor.forClass(IPropertiesHandler.class);
            verify(agent).continueConversation(any(IConversationMemory.class), handler.capture(), any());
            assertSame(conversationService.owedMemoryWriter, handler.getValue().getOwedMemoryWriter());
        }

        @Test
        @DisplayName("nothing owed is written while processing is restricted for the user, and that is no failure")
        void owedMemoriesOfARestrictedUserStayOwed() throws Exception {
            doReturn(owing(ConversationState.READY)).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            when(gdprComplianceService.isProcessingRestricted(USER_ID)).thenReturn(true);

            conversationService.storeOwedMemories(CONVERSATION_ID);

            verify(conversation, never()).storeOwedMemories();
            verify(conversationMemoryStore, never()).storeConversationMemorySnapshotIfState(any(), any());
            assertEquals(0.0, meters.counter("eddi.turn.long_term_writes", "outcome", "failed").count());
        }

        @Test
        @DisplayName("nothing owed is written while the restriction cannot be read, and that counts as a failure")
        void owedMemoriesStayOwedWhileTheRestrictionIsUnreadable() throws Exception {
            doReturn(owing(ConversationState.READY)).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            when(gdprComplianceService.isProcessingRestricted(USER_ID))
                    .thenThrow(new ProcessingRestrictionUnavailableException("unreadable", new IllegalStateException("db")));

            assertDoesNotThrow(() -> conversationService.storeOwedMemories(CONVERSATION_ID));

            verify(conversation, never()).storeOwedMemories();
            verify(conversationMemoryStore, never()).storeConversationMemorySnapshotIfState(any(), any());
            assertEquals(1.0, meters.counter("eddi.turn.long_term_writes", "outcome", "failed").count());
        }

        @Test
        @DisplayName("a running turn writes its own memories, and a failed write is no error for the caller")
        void owedMemoriesOfARunningTurnAreLeftAlone() throws Exception {
            doReturn(owing(ConversationState.IN_PROGRESS)).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            conversationService.storeOwedMemories(CONVERSATION_ID);
            verify(conversation, never()).storeOwedMemories();

            doReturn(owing(ConversationState.READY)).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            doThrow(new ResourceStoreException("db")).when(conversation).storeOwedMemories();
            assertDoesNotThrow(() -> conversationService.storeOwedMemories(CONVERSATION_ID));
            verify(conversationMemoryStore, never()).storeConversationMemorySnapshotIfState(any(), any());
            assertEquals(1.0, meters.counter("eddi.turn.long_term_writes", "outcome", "failed").count());
        }

        @Test
        @DisplayName("somebody joins while a member's turn is queued: skipped, and the answer says why")
        void aQueuedMembersTurnSaysWhyItWasSkipped() throws Exception {
            doReturn(membersOwn(false)).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            var roster = mock(TeamLibraryEnvironment.class);
            ConversationResponseHandler handler = mock(ConversationResponseHandler.class);
            conversationService.say(CONVERSATION_ID, false, true, List.of(), membersTurn(roster), false, handler);

            when(roster.isShared("gc-1")).thenReturn(true);
            runQueuedTurns(1);

            ArgumentCaptor<SimpleConversationMemorySnapshot> answer = ArgumentCaptor.forClass(SimpleConversationMemorySnapshot.class);
            verify(handler, timeout(2000)).onSkipped(answer.capture());
            assertEquals(TurnError.HISTORY_NOT_FOR_AUDIENCE, answer.getValue().getError().code());
            verify(conversation, never()).say(anyString(), any());
        }
    }

    // --- helpers
    // ------------------------------------------------------------------

    private static InputData continuationInput(int number) {
        return ContinuationFireHandler.inputData(number, 3, "go on");
    }

    private void say(InputData input) throws Exception {
        conversationService.say(CONVERSATION_ID, false, true, List.of(), input, false, mock(ConversationResponseHandler.class));
    }

    private void runQueuedTurns(int expected) throws Exception {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Callable<Void>> captor = ArgumentCaptor.forClass(Callable.class);
        verify(conversationCoordinator, times(expected)).submitInOrder(eq(CONVERSATION_ID), captor.capture());
        for (Callable<Void> turn : captor.getAllValues()) {
            turn.call();
        }
    }

    private void runCoordinatorInline() throws Exception {
        doAnswer(inv -> {
            Callable<Void> turn = inv.getArgument(1);
            turn.call();
            return null;
        }).when(conversationCoordinator).submitInOrder(eq(CONVERSATION_ID), any());
    }

    private ConversationMemorySnapshot persistedSnapshot() throws Exception {
        ArgumentCaptor<ConversationMemorySnapshot> stored = ArgumentCaptor.forClass(ConversationMemorySnapshot.class);
        verify(conversationMemoryStore, atLeastOnce()).storeConversationMemorySnapshot(stored.capture());
        return stored.getValue();
    }

    private ScheduleConfiguration armedSchedule() throws Exception {
        ArgumentCaptor<ScheduleConfiguration> captor = ArgumentCaptor.forClass(ScheduleConfiguration.class);
        verify(scheduleStore).createScheduleIfAbsent(captor.capture());
        return captor.getValue();
    }

    private static Object stepValue(ConversationMemorySnapshot snapshot, String key) {
        return snapshot.getConversationSteps().getLast().getWorkflows().stream().flatMap(w -> w.getLifecycleTasks().stream())
                .filter(r -> key.equals(r.getKey())).map(ResultSnapshot::getResult).findFirst().orElse(null);
    }

    @SuppressWarnings("unchecked")
    private void stubRuntimeInline() {
        doAnswer(invocation -> {
            Callable<Object> callable = invocation.getArgument(0);
            IRuntime.IFinishedExecution<Object> listener = invocation.getArgument(1);
            Object result = callable.call();
            listener.onComplete(result);
            return CompletableFuture.completedFuture(result);
        }).when(runtime).submitCallable(any(Callable.class), any(IRuntime.IFinishedExecution.class), any());
    }

    private static ConversationMemorySnapshot snapshotWithContinuations(int ran) {
        var snapshot = snapshot(1);
        for (int i = 1; i <= ran; i++) {
            var step = new ConversationStepSnapshot();
            var workflowRun = new WorkflowRunSnapshot();
            workflowRun.getLifecycleTasks().add(new ResultSnapshot(ConversationContinuations.STEP_NUMBER, i, null, new Date(), null, false));
            step.getWorkflows().add(workflowRun);
            snapshot.getConversationSteps().add(step);
            snapshot.getConversationOutputs().add(new ConversationOutput());
        }
        return snapshot;
    }

    private static ConversationMemorySnapshot snapshot(int steps) {
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setConversationId(CONVERSATION_ID);
        snapshot.setAgentId(AGENT_ID);
        snapshot.setAgentVersion(AGENT_VERSION);
        snapshot.setUserId(USER_ID);
        snapshot.setConversationState(ConversationState.READY);
        snapshot.setEnvironment(ENV);
        snapshot.setRevision(1L);
        for (int i = 0; i < steps; i++) {
            var stepSnapshot = new ConversationStepSnapshot();
            var workflowRun = new WorkflowRunSnapshot();
            workflowRun.getLifecycleTasks().add(new ResultSnapshot("input:initial", "message " + i, null, new Date(), null, true));
            stepSnapshot.getWorkflows().add(workflowRun);
            snapshot.getConversationSteps().add(stepSnapshot);
            var output = new ConversationOutput();
            output.put("input", "message " + i);
            snapshot.getConversationOutputs().add(output);
        }
        return snapshot;
    }
}
