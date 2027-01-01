/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.engine.a2a.A2AConversations;
import ai.labs.eddi.engine.continuation.ConversationContinuations;
import ai.labs.eddi.engine.security.CallerIdentity;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.CallerTokenChainPolicy;
import ai.labs.eddi.engine.security.ResolutionPrincipal;
import ai.labs.eddi.engine.security.ResolutionPrincipal.Provenance;
import ai.labs.eddi.engine.security.ResolutionPrincipalContext;
import java.security.Principal;
import jakarta.enterprise.inject.Instance;
import io.quarkus.security.identity.SecurityIdentity;
import ai.labs.eddi.engine.security.OwnershipValidator;
import ai.labs.eddi.engine.security.ConversationAccessGuard;
import ai.labs.eddi.engine.memory.descriptor.ConversationDescriptorMemo;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.datastore.IResourceStore.ResourceNotFoundException;
import ai.labs.eddi.datastore.IResourceStore.ResourceStoreException;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.agenttests.AgentTestConversations;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IConversationService.AgentMismatchException;
import ai.labs.eddi.engine.api.IConversationService.AgentNotReadyException;
import ai.labs.eddi.engine.api.IConversationService.ConversationNotFoundException;
import ai.labs.eddi.engine.api.IConversationService.ConversationResult;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.caching.ICache;
import ai.labs.eddi.engine.caching.ICacheFactory;
import ai.labs.eddi.engine.gdpr.GdprComplianceService;
import ai.labs.eddi.engine.gdpr.ProcessingRestrictedException;
import ai.labs.eddi.engine.lifecycle.IConversation;
import ai.labs.eddi.configs.properties.model.Property;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.ConversationMemoryTail;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.IPropertiesHandler;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.memory.descriptor.model.ConversationDescriptor;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ConversationStepSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.WorkflowRunSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ResultSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.engine.internal.groups.LiveDiscussionRegistry;
import ai.labs.eddi.modules.nlp.expressions.utilities.ExpressionLimits;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.engine.runtime.IAgent;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.runtime.IConversationCoordinator;
import ai.labs.eddi.engine.runtime.IConversationSetup;
import ai.labs.eddi.engine.runtime.IRuntime;
import ai.labs.eddi.engine.tenancy.QuotaExceededException;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import ai.labs.eddi.engine.tenancy.model.QuotaCheckResult;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.events.HitlPauseCommittedEvent;
import ai.labs.eddi.engine.events.HitlResumeCompletedEvent;
import ai.labs.eddi.engine.memory.model.ConversationProperties;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.runtime.service.ServiceException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.time.Instant;
import java.util.*;
import java.util.Stack;
import java.util.concurrent.ConcurrentHashMap;

import jakarta.enterprise.event.Event;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Comprehensive unit tests for {@link ConversationService}.
 */
class ConversationServiceTest {

    private static final Environment ENV = Environment.production;
    private static final String AGENT_ID = "agent-123";
    private static final String CONVERSATION_ID = "conv-456";
    private static final String USER_ID = "user-789";
    private static final int AGENT_TIMEOUT = 30;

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
    // Held reference (not the shared no-op fixture) so HITL event-firing paths
    // (G5) can be verified.
    private Event<HitlResumeCompletedEvent> hitlResumeCompletedEvent;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        MockitoAnnotations.openMocks(this);
        doReturn(conversationStateCache).when(cacheFactory).getCache("conversationState", ConversationService.CONVERSATION_STATE_CACHE_TTL);
        hitlResumeCompletedEvent = mock(Event.class);
        conversationService = new ConversationService(
                agentFactory, conversationMemoryStore, conversationDescriptorStore,
                userMemoryStore, conversationCoordinator, conversationSetup,
                cacheFactory, runtime, contextLogger, auditLedgerService,
                gdprComplianceService, tenantQuotaService, scheduleStore, agentStore,
                jsonSerialization,
                new SimpleMeterRegistry(), hitlResumeCompletedEvent, new CallerIdentityContext(null, null), AGENT_TIMEOUT);
    }

    // =========================================================================
    // input length limit (eddi.conversations.max-input-chars)
    // =========================================================================

    /**
     * A multi-megabyte message used to be accepted and forwarded to the model,
     * which refused it after the round trip. The conversationId entry points now
     * refuse it first.
     */
    @Nested
    @DisplayName("input length limit")
    class InputLengthLimit {

        private InputData inputOf(int length) {
            InputData input = new InputData();
            input.setInput("x".repeat(length));
            return input;
        }

        @Test
        @DisplayName("say refuses input above the limit, naming length and limit")
        void sayRejectsOversizedInput() {
            conversationService.maxInputChars = 10;

            var ex = assertThrows(IConversationService.InputTooLargeException.class,
                    () -> conversationService.say(CONVERSATION_ID, false, true, List.of(), inputOf(11), false,
                            mock(IConversationService.ConversationResponseHandler.class)));

            assertEquals(11, ex.getLength());
            assertEquals(10, ex.getLimit());
            verifyNoInteractions(conversationCoordinator);
        }

        @Test
        @DisplayName("sayStreaming refuses input above the limit")
        void sayStreamingRejectsOversizedInput() {
            conversationService.maxInputChars = 10;

            assertThrows(IConversationService.InputTooLargeException.class,
                    () -> conversationService.sayStreaming(CONVERSATION_ID, false, true, List.of(), inputOf(11),
                            mock(IConversationService.StreamingResponseHandler.class)));
            verifyNoInteractions(conversationCoordinator);
        }

        @Test
        @DisplayName("input exactly at the limit is accepted")
        void inputAtLimitPasses() {
            conversationService.maxInputChars = 10;

            assertDoesNotThrow(() -> conversationService.requireInputWithinLimit(inputOf(10)));
        }

        @Test
        @DisplayName("a limit of zero disables the check")
        void zeroDisablesTheLimit() {
            conversationService.maxInputChars = 0;

            assertDoesNotThrow(() -> conversationService.requireInputWithinLimit(inputOf(5_000_000)));
        }

        @Test
        @DisplayName("null input and null text are not counted")
        void nullInputIsIgnored() {
            conversationService.maxInputChars = 1;

            assertDoesNotThrow(() -> conversationService.requireInputWithinLimit(null));
            assertDoesNotThrow(() -> conversationService.requireInputWithinLimit(new InputData()));
        }

        /**
         * A {@code context} entry of type {@code expressions} is parsed by the
         * property-setter and by every contextmatcher rule, so its length and nesting
         * are bounded here too — with the same refusal.
         */
        @Nested
        @DisplayName("expressions context")
        class ExpressionsContext {

            private InputData withContext(Context.ContextType type, String value) {
                InputData input = new InputData();
                input.setInput("hi");
                input.setContext(new HashMap<>(Map.of("properties", new Context(type, value))));
                return input;
            }

            private String nested(int depth) {
                return "a(".repeat(depth) + ")".repeat(depth);
            }

            @Test
            @DisplayName("nesting past eddi.expressions.max-depth is refused, naming the entry and the bound")
            void tooDeepIsRefused() {
                int tooDeep = ExpressionLimits.DEFAULT_MAX_DEPTH + 1;

                var ex = assertThrows(IConversationService.InputTooLargeException.class,
                        () -> conversationService.requireInputWithinLimit(withContext(Context.ContextType.expressions, nested(tooDeep))));

                assertTrue(ex.getMessage().contains("Context 'properties'"), ex.getMessage());
                assertTrue(ex.getMessage().contains(ExpressionLimits.MAX_DEPTH_PROPERTY), ex.getMessage());
                assertEquals(tooDeep, ex.getLength());
                assertEquals(ExpressionLimits.DEFAULT_MAX_DEPTH, ex.getLimit());
            }

            @Test
            @DisplayName("length past eddi.expressions.max-length is refused even when the input text is within its own limit")
            void tooLongIsRefused() {
                conversationService.maxInputChars = 0;
                String flat = "a,".repeat(ExpressionLimits.DEFAULT_MAX_LENGTH / 2 + 1);

                var ex = assertThrows(IConversationService.InputTooLargeException.class,
                        () -> conversationService.requireInputWithinLimit(withContext(Context.ContextType.expressions, flat)));

                assertTrue(ex.getMessage().contains(ExpressionLimits.MAX_LENGTH_PROPERTY), ex.getMessage());
            }

            @Test
            @DisplayName("the same payload as a string context is not parsed and passes")
            void stringContextIsNotBounded() {
                assertDoesNotThrow(() -> conversationService
                        .requireInputWithinLimit(withContext(Context.ContextType.string, nested(ExpressionLimits.DEFAULT_MAX_DEPTH + 1))));
            }

            @Test
            @DisplayName("expressions within the bounds pass")
            void withinBoundsPasses() {
                assertDoesNotThrow(() -> conversationService
                        .requireInputWithinLimit(withContext(Context.ContextType.expressions, "greeting(hello), property(name(John))")));
            }

            @Test
            @DisplayName("the injected limits are the ones applied")
            void injectedLimitsApply() {
                conversationService.expressionLimits = new ExpressionLimits(0, 1);

                assertThrows(IConversationService.InputTooLargeException.class,
                        () -> conversationService.requireInputWithinLimit(withContext(Context.ContextType.expressions, nested(2))));
            }
        }
    }

    // =========================================================================
    // startConversation
    // =========================================================================

    @Nested
    @DisplayName("startConversation")
    class StartConversation {

        @Test
        @DisplayName("null environment → IllegalArgumentException")
        void nullEnvironment_throwsIllegalArgument() {
            var ex = assertThrows(IllegalArgumentException.class,
                    () -> conversationService.startConversation(null, AGENT_ID, USER_ID, Map.of()));
            assertTrue(ex.getMessage().contains("must not be null"));
        }

        @Test
        @DisplayName("null agentId → IllegalArgumentException")
        void nullAgentId_throwsIllegalArgument() {
            var ex = assertThrows(IllegalArgumentException.class,
                    () -> conversationService.startConversation(ENV, null, USER_ID, Map.of()));
            assertTrue(ex.getMessage().contains("must not be null"));
        }

        @Test
        @DisplayName("null context defaults to LinkedHashMap, proceeds normally")
        void nullContext_defaultsToEmptyMap() throws Exception {
            // Arrange
            IAgent agent = mock(IAgent.class);
            IConversation conversation = mock(IConversation.class);
            IConversationMemory memory = mock(IConversationMemory.class);

            doReturn(USER_ID).when(conversationSetup).computeAnonymousUserIdIfEmpty(eq(USER_ID), isNull());
            doReturn(false).when(gdprComplianceService).isProcessingRestricted(USER_ID);
            doReturn(agent).when(agentFactory).getLatestReadyAgent(ENV, AGENT_ID);
            doReturn(new QuotaCheckResult(true, null)).when(tenantQuotaService).acquireConversationSlot();
            doReturn(conversation).when(agent).startConversation(eq(USER_ID), anyMap(), any(), isNull());
            doReturn(memory).when(conversation).getConversationMemory();
            doReturn(ConversationState.READY).when(memory).getConversationState();
            doReturn(new Stack<>()).when(memory).getRedoCache();
            doReturn(mock(IConversationMemory.IConversationStepStack.class)).when(memory).getAllSteps();
            doReturn(new ConversationProperties(memory)).when(memory).getConversationProperties();
            doReturn(CONVERSATION_ID).when(conversationMemoryStore).storeConversationMemorySnapshot(any());

            // Act — null context should NOT throw
            ConversationResult result = conversationService.startConversation(ENV, AGENT_ID, USER_ID, null);

            // Assert
            assertNotNull(result);
            assertEquals(CONVERSATION_ID, result.conversationId());
        }

        @Test
        @DisplayName("a conversation started from inside an agent nobody approved runs its first turn withheld, with or without a caller")
        void startTurnRunsWithheld() throws Exception {
            var policy = mock(CallerTokenChainPolicy.class);
            conversationService.callerTokenChainPolicy = policy;
            IAgent agent = mock(IAgent.class);
            IConversation conversation = mock(IConversation.class);
            doReturn(USER_ID).when(conversationSetup).computeAnonymousUserIdIfEmpty(eq(USER_ID), isNull());
            doReturn(agent).when(agentFactory).getLatestReadyAgent(ENV, AGENT_ID);
            doReturn(new QuotaCheckResult(true, null)).when(tenantQuotaService).acquireConversationSlot();
            doReturn(CONVERSATION_ID).when(conversationMemoryStore).storeConversationMemorySnapshot(any());
            var seen = new ArrayList<Boolean>();
            doAnswer(inv -> {
                seen.add(CallerIdentityContext.isCredentialsWithheld());
                return conversation;
            }).when(agent).startConversation(eq(USER_ID), anyMap(), any(), isNull());

            for (boolean withholds : new boolean[]{true, false}) {
                var memory = new ConversationMemory(AGENT_ID, 1, USER_ID);
                memory.setConversationState(ConversationState.READY);
                doReturn(memory).when(conversation).getConversationMemory();
                doReturn(withholds).when(policy).outerChainWithholds();

                conversationService.startConversation(ENV, AGENT_ID, USER_ID, null);

                assertEquals(withholds, CallerTokenChainPolicy.ranWithheld(memory), "stored with the step, for what continues it");
            }
            assertEquals(List.of(true, false), seen);
            assertFalse(CallerIdentityContext.isCredentialsWithheld());
        }

        @Test
        @DisplayName("whether the first turn is withheld is asked once: its caller and its mark cannot differ")
        void startDecidesTheWithholdingOnce() throws Exception {
            var policy = mock(CallerTokenChainPolicy.class);
            conversationService.callerTokenChainPolicy = policy;
            IAgent agent = mock(IAgent.class);
            IConversation conversation = mock(IConversation.class);
            doReturn(USER_ID).when(conversationSetup).computeAnonymousUserIdIfEmpty(eq(USER_ID), isNull());
            doReturn(agent).when(agentFactory).getLatestReadyAgent(ENV, AGENT_ID);
            doReturn(new QuotaCheckResult(true, null)).when(tenantQuotaService).acquireConversationSlot();
            doReturn(CONVERSATION_ID).when(conversationMemoryStore).storeConversationMemorySnapshot(any());
            var memory = new ConversationMemory(AGENT_ID, 1, USER_ID);
            memory.setConversationState(ConversationState.READY);
            doReturn(memory).when(conversation).getConversationMemory();
            var callers = new CallerIdentityContext(null, null);
            var seen = new ArrayList<CallerIdentity>();
            doAnswer(inv -> {
                seen.add(callers.current());
                return conversation;
            }).when(agent).startConversation(eq(USER_ID), anyMap(), any(), isNull());
            // The chain is judged differently a moment later.
            doReturn(true, false).when(policy).outerChainWithholds();

            callers.bind(new CallerIdentity("token", USER_ID, null, Map.of(), false));
            try {
                conversationService.startConversation(ENV, AGENT_ID, USER_ID, null);
            } finally {
                callers.clear();
            }

            assertTrue(CallerTokenChainPolicy.ranWithheld(memory));
            assertFalse(seen.getFirst().hasToken());
            assertTrue(seen.getFirst().credentialsWithheld());
            assertEquals(USER_ID, seen.getFirst().userId());
        }

        /**
         * WP-5a.3: the memory has no provenance while {@code init} runs (it is set
         * after {@code startConversation} returns), so the start path must hand the
         * principal's provenance to {@code init} through the properties handler —
         * otherwise a verified user never sees a document card, or a self-asserted one
         * always does.
         */
        @Test
        @DisplayName("the start path tells init whether the user is a library user, from the principal that starts it")
        void startPassesLibraryUser() throws Exception {
            IAgent agent = mock(IAgent.class);
            IConversation conversation = mock(IConversation.class);
            IConversationMemory memory = mock(IConversationMemory.class);
            doReturn(USER_ID).when(conversationSetup).computeAnonymousUserIdIfEmpty(eq(USER_ID), isNull());
            doReturn(false).when(gdprComplianceService).isProcessingRestricted(USER_ID);
            doReturn(agent).when(agentFactory).getLatestReadyAgent(ENV, AGENT_ID);
            doReturn(new QuotaCheckResult(true, null)).when(tenantQuotaService).acquireConversationSlot();
            ArgumentCaptor<IPropertiesHandler> handlers = ArgumentCaptor.forClass(IPropertiesHandler.class);
            doReturn(conversation).when(agent).startConversation(eq(USER_ID), anyMap(), handlers.capture(), isNull());
            doReturn(memory).when(conversation).getConversationMemory();
            doReturn(ConversationState.READY).when(memory).getConversationState();
            doReturn(new Stack<>()).when(memory).getRedoCache();
            doReturn(mock(IConversationMemory.IConversationStepStack.class)).when(memory).getAllSteps();
            doReturn(new ConversationProperties(memory)).when(memory).getConversationProperties();
            doReturn(CONVERSATION_ID).when(conversationMemoryStore).storeConversationMemorySnapshot(any());

            var principals = mock(ResolutionPrincipalContext.class);
            when(principals.current()).thenReturn(new ResolutionPrincipal(USER_ID, Provenance.VERIFIED));
            conversationService.resolutionPrincipalContext = principals;
            conversationService.startConversation(ENV, AGENT_ID, USER_ID, null);
            assertTrue(handlers.getValue().isLibraryUser(), "a verified user");

            // A member of a cadence run that starts after the cadence's creator approved a
            // phase is started as them, and still recalls no card of theirs.
            var registry = new LiveDiscussionRegistry();
            conversationService.liveDiscussionRegistry = registry;
            var running = new GroupConversation();
            running.setId("gc-1");
            registry.register(running);
            Map<String, Context> member = Map.of("groupConversationId", new Context(Context.ContextType.string, "gc-1"));
            conversationService.startConversation(ENV, AGENT_ID, USER_ID, member);
            assertTrue(handlers.getValue().isLibraryUser(), "a member of a discussion a user started");
            running.setRequiresGroupLease(true);
            conversationService.startConversation(ENV, AGENT_ID, USER_ID, member);
            assertFalse(handlers.getValue().isLibraryUser(), "a member of a cadence run");
            running.setRound(2);
            conversationService.startConversation(ENV, AGENT_ID, USER_ID, member);
            assertTrue(handlers.getValue().isLibraryUser(), "a later round is the asking user's");

            conversationService.startConversation(ENV, AGENT_ID, USER_ID,
                    Map.of(A2AConversations.CONTEXT_PEER, new Context(Context.ContextType.string, "true")));
            assertFalse(handlers.getValue().isLibraryUser(), "a verified user's conversation started for an A2A peer");

            when(principals.current()).thenReturn(new ResolutionPrincipal(USER_ID, Provenance.SELF_ASSERTED));
            conversationService.startConversation(ENV, AGENT_ID, USER_ID, null);
            assertFalse(handlers.getValue().isLibraryUser(), "a self-asserted user");
        }

        @Test
        @DisplayName("an administrator schedule's startup turn records an administrator booking; the plain start does not")
        void startOfAnAdminSchedule_recordsTheAdministratorBooking() throws Exception {
            for (boolean adminSchedule : new boolean[]{true, false}) {
                IAgent agent = mock(IAgent.class);
                IConversation conversation = mock(IConversation.class);
                IConversationMemory memory = mock(IConversationMemory.class);
                var step = mock(IConversationMemory.IWritableConversationStep.class);

                doReturn(USER_ID).when(conversationSetup).computeAnonymousUserIdIfEmpty(eq(USER_ID), isNull());
                doReturn(false).when(gdprComplianceService).isProcessingRestricted(USER_ID);
                doReturn(agent).when(agentFactory).getLatestReadyAgent(ENV, AGENT_ID);
                doReturn(new QuotaCheckResult(true, null)).when(tenantQuotaService).acquireConversationSlot();
                doReturn(conversation).when(agent).startConversation(eq(USER_ID), anyMap(), any(), isNull());
                doReturn(memory).when(conversation).getConversationMemory();
                doReturn(step).when(memory).getCurrentStep();
                doReturn(ConversationState.READY).when(memory).getConversationState();
                doReturn(new Stack<>()).when(memory).getRedoCache();
                doReturn(mock(IConversationMemory.IConversationStepStack.class)).when(memory).getAllSteps();
                doReturn(new ConversationProperties(memory)).when(memory).getConversationProperties();
                doReturn(CONVERSATION_ID).when(conversationMemoryStore).storeConversationMemorySnapshot(any());

                conversationService.startConversation(ENV, AGENT_ID, USER_ID, null, adminSchedule);

                var stored = ArgumentCaptor.forClass(IData.class);
                verify(step, atLeastOnce()).storeData(stored.capture());
                var booking = stored.getAllValues().stream().filter(d -> ConversationContinuations.STEP_BOOKED_BY_ADMIN.equals(d.getKey()))
                        .findFirst();
                assertEquals(adminSchedule, booking.isPresent() && Boolean.TRUE.equals(booking.get().getResult()));
            }
        }

        @Test
        @DisplayName("GDPR restricted user → ProcessingRestrictedException")
        void gdprRestricted_throwsProcessingRestrictedException() {
            doReturn(USER_ID).when(conversationSetup).computeAnonymousUserIdIfEmpty(eq(USER_ID), isNull());
            doReturn(true).when(gdprComplianceService).isProcessingRestricted(USER_ID);

            assertThrows(ProcessingRestrictedException.class,
                    () -> conversationService.startConversation(ENV, AGENT_ID, USER_ID, null));
        }

        @Test
        @DisplayName("agent not ready → AgentNotReadyException")
        void agentNotReady_throwsAgentNotReadyException() throws Exception {
            doReturn(USER_ID).when(conversationSetup).computeAnonymousUserIdIfEmpty(eq(USER_ID), isNull());
            doReturn(false).when(gdprComplianceService).isProcessingRestricted(USER_ID);
            doReturn(null).when(agentFactory).getLatestReadyAgent(ENV, AGENT_ID);

            var ex = assertThrows(AgentNotReadyException.class,
                    () -> conversationService.startConversation(ENV, AGENT_ID, USER_ID, null));
            assertTrue(ex.getMessage().contains(AGENT_ID));
        }

        @Test
        @DisplayName("quota exceeded → QuotaExceededException")
        void quotaExceeded_throwsQuotaExceededException() throws Exception {
            IAgent agent = mock(IAgent.class);

            doReturn(USER_ID).when(conversationSetup).computeAnonymousUserIdIfEmpty(eq(USER_ID), isNull());
            doReturn(false).when(gdprComplianceService).isProcessingRestricted(USER_ID);
            doReturn(agent).when(agentFactory).getLatestReadyAgent(ENV, AGENT_ID);
            doReturn(new QuotaCheckResult(false, "limit reached")).when(tenantQuotaService).acquireConversationSlot();

            var ex = assertThrows(QuotaExceededException.class,
                    () -> conversationService.startConversation(ENV, AGENT_ID, USER_ID, null));
            assertTrue(ex.getMessage().contains("limit reached"));
        }

        @Test
        @DisplayName("happy path → returns ConversationResult with id and URI")
        void happyPath_returnsConversationResult() throws Exception {
            IAgent agent = mock(IAgent.class);
            IConversation conversation = mock(IConversation.class);
            IConversationMemory memory = mock(IConversationMemory.class);
            Map<String, Context> context = new LinkedHashMap<>();

            doReturn(USER_ID).when(conversationSetup).computeAnonymousUserIdIfEmpty(eq(USER_ID), isNull());
            doReturn(false).when(gdprComplianceService).isProcessingRestricted(USER_ID);
            doReturn(agent).when(agentFactory).getLatestReadyAgent(ENV, AGENT_ID);
            doReturn(new QuotaCheckResult(true, null)).when(tenantQuotaService).acquireConversationSlot();
            doReturn(conversation).when(agent).startConversation(eq(USER_ID), eq(context), any(), isNull());
            doReturn(memory).when(conversation).getConversationMemory();
            doReturn(ConversationState.READY).when(memory).getConversationState();
            doReturn(new Stack<>()).when(memory).getRedoCache();
            doReturn(mock(IConversationMemory.IConversationStepStack.class)).when(memory).getAllSteps();
            doReturn(new ConversationProperties(memory)).when(memory).getConversationProperties();
            doReturn(CONVERSATION_ID).when(conversationMemoryStore).storeConversationMemorySnapshot(any());

            ConversationResult result = conversationService.startConversation(ENV, AGENT_ID, USER_ID, context);

            assertNotNull(result);
            assertEquals(CONVERSATION_ID, result.conversationId());
            assertNotNull(result.conversationUri());
            assertTrue(result.conversationUri().toString().contains(CONVERSATION_ID));

            verify(conversationStateCache).put(eq(CONVERSATION_ID), eq(ConversationState.READY));
            verify(conversationSetup).createConversationDescriptor(eq(AGENT_ID), eq(agent), eq(USER_ID), eq(CONVERSATION_ID), any(),
                    isNull());
        }

        @Test
        @DisplayName("a member conversation a group discussion starts records its group conversation on the descriptor")
        void memberStart_recordsGroupConversationId() throws Exception {
            IAgent agent = mock(IAgent.class);
            IConversation conversation = mock(IConversation.class);
            IConversationMemory memory = mock(IConversationMemory.class);
            Map<String, Context> context = new LinkedHashMap<>();
            context.put("groupConversationId", new Context(Context.ContextType.string, "gc-1"));

            doReturn(USER_ID).when(conversationSetup).computeAnonymousUserIdIfEmpty(eq(USER_ID), isNull());
            doReturn(false).when(gdprComplianceService).isProcessingRestricted(USER_ID);
            doReturn(agent).when(agentFactory).getLatestReadyAgent(ENV, AGENT_ID);
            doReturn(new QuotaCheckResult(true, null)).when(tenantQuotaService).acquireConversationSlot();
            doReturn(conversation).when(agent).startConversation(eq(USER_ID), eq(context), any(), isNull());
            doReturn(memory).when(conversation).getConversationMemory();
            doReturn(ConversationState.READY).when(memory).getConversationState();
            doReturn(new Stack<>()).when(memory).getRedoCache();
            doReturn(mock(IConversationMemory.IConversationStepStack.class)).when(memory).getAllSteps();
            doReturn(new ConversationProperties(memory)).when(memory).getConversationProperties();
            doReturn(CONVERSATION_ID).when(conversationMemoryStore).storeConversationMemorySnapshot(any());

            conversationService.startConversation(ENV, AGENT_ID, USER_ID, context);

            verify(conversationSetup).createConversationDescriptor(eq(AGENT_ID), eq(agent), eq(USER_ID), eq(CONVERSATION_ID), any(),
                    eq("gc-1"));
        }

        @Test
        @DisplayName("groupConversationIdOf ignores an absent, blank or non-string value")
        void groupConversationIdOf_ignoresNonIds() {
            assertNull(ConversationService.groupConversationIdOf(null));
            assertNull(ConversationService.groupConversationIdOf(Map.of()));
            assertNull(ConversationService.groupConversationIdOf(
                    Map.of("groupConversationId", new Context(Context.ContextType.string, " "))));
            assertNull(ConversationService.groupConversationIdOf(
                    Map.of("groupConversationId", new Context(Context.ContextType.object, Map.of("id", "gc-1")))));
            assertEquals("gc-1", ConversationService.groupConversationIdOf(
                    Map.of("groupConversationId", new Context(Context.ContextType.string, "gc-1"))));
        }

        @Test
        @DisplayName("C1c: a failed descriptor write discards the just-stored memory instead of leaving it ownerless")
        void descriptorFailure_discardsStoredMemory() throws Exception {
            IAgent agent = mock(IAgent.class);
            IConversation conversation = mock(IConversation.class);
            IConversationMemory memory = mock(IConversationMemory.class);
            Map<String, Context> context = new LinkedHashMap<>();

            doReturn(USER_ID).when(conversationSetup).computeAnonymousUserIdIfEmpty(eq(USER_ID), isNull());
            doReturn(false).when(gdprComplianceService).isProcessingRestricted(USER_ID);
            doReturn(agent).when(agentFactory).getLatestReadyAgent(ENV, AGENT_ID);
            doReturn(new QuotaCheckResult(true, null)).when(tenantQuotaService).acquireConversationSlot();
            doReturn(conversation).when(agent).startConversation(eq(USER_ID), eq(context), any(), isNull());
            doReturn(memory).when(conversation).getConversationMemory();
            doReturn(ConversationState.READY).when(memory).getConversationState();
            doReturn(new Stack<>()).when(memory).getRedoCache();
            doReturn(mock(IConversationMemory.IConversationStepStack.class)).when(memory).getAllSteps();
            doReturn(new ConversationProperties(memory)).when(memory).getConversationProperties();
            doReturn(CONVERSATION_ID).when(conversationMemoryStore).storeConversationMemorySnapshot(any());
            doThrow(new ResourceStoreException("descriptor write failed"))
                    .when(conversationSetup).createConversationDescriptor(any(), any(), any(), any(), any(), any());

            assertThrows(ResourceStoreException.class,
                    () -> conversationService.startConversation(ENV, AGENT_ID, USER_ID, context));

            // The descriptor is where the owner is recorded: a snapshot without one
            // belongs to nobody. It must not outlive the failed start.
            verify(conversationMemoryStore).deleteConversationMemorySnapshot(CONVERSATION_ID);
            verify(conversationStateCache).remove(CONVERSATION_ID);
        }

        @Test
        @DisplayName("a start whose continuation decision is past the publish window discards the conversation instead of writing its descriptor")
        void expiredDecision_discardsInsteadOfPublishing() throws Exception {
            IAgent agent = mock(IAgent.class);
            IConversation conversation = mock(IConversation.class);
            IConversationMemory memory = mock(IConversationMemory.class);
            Map<String, Context> context = new LinkedHashMap<>();
            var continuations = mock(ConversationContinuations.class);
            conversationService.conversationContinuations = continuations;
            doReturn(true).when(continuations).descriptorWindowClosed(memory);

            doReturn(USER_ID).when(conversationSetup).computeAnonymousUserIdIfEmpty(eq(USER_ID), isNull());
            doReturn(false).when(gdprComplianceService).isProcessingRestricted(USER_ID);
            doReturn(agent).when(agentFactory).getLatestReadyAgent(ENV, AGENT_ID);
            doReturn(new QuotaCheckResult(true, null)).when(tenantQuotaService).acquireConversationSlot();
            doReturn(conversation).when(agent).startConversation(eq(USER_ID), eq(context), any(), isNull());
            doReturn(memory).when(conversation).getConversationMemory();
            doReturn(ConversationState.READY).when(memory).getConversationState();
            doReturn(new Stack<>()).when(memory).getRedoCache();
            doReturn(mock(IConversationMemory.IConversationStepStack.class)).when(memory).getAllSteps();
            doReturn(new ConversationProperties(memory)).when(memory).getConversationProperties();
            doReturn(CONVERSATION_ID).when(conversationMemoryStore).storeConversationMemorySnapshot(any());

            assertThrows(ResourceStoreException.class,
                    () -> conversationService.startConversation(ENV, AGENT_ID, USER_ID, context));

            // The sweep may already have dropped the decision: a descriptor published now,
            // with the start stopping before its arm, would leave a job nothing recovers.
            verify(conversationSetup, never()).createConversationDescriptor(any(), any(), any(), any(), any(), any());
            verify(conversationMemoryStore).deleteConversationMemorySnapshot(CONVERSATION_ID);
            verify(continuations, never()).armIfDecided(any(), any(), any());
        }

        @SuppressWarnings("unchecked")
        private Event<HitlPauseCommittedEvent> stubPausedStart(boolean descriptorFails) throws Exception {
            Event<HitlPauseCommittedEvent> pauseCommitted = mock(Event.class);
            conversationService.hitlPauseCommittedEvent = pauseCommitted;
            IAgent agent = mock(IAgent.class);
            IConversation conversation = mock(IConversation.class);
            IConversationMemory memory = mock(IConversationMemory.class);

            doReturn(USER_ID).when(conversationSetup).computeAnonymousUserIdIfEmpty(eq(USER_ID), isNull());
            doReturn(false).when(gdprComplianceService).isProcessingRestricted(USER_ID);
            doReturn(agent).when(agentFactory).getLatestReadyAgent(ENV, AGENT_ID);
            doReturn(new QuotaCheckResult(true, null)).when(tenantQuotaService).acquireConversationSlot();
            doReturn(conversation).when(agent).startConversation(eq(USER_ID), any(), any(), isNull());
            doReturn(memory).when(conversation).getConversationMemory();
            doReturn(ConversationState.AWAITING_HUMAN).when(memory).getConversationState();
            doReturn(Instant.parse("2026-10-25T10:00:00Z")).when(memory).getHitlPausedAt();
            doReturn(new Stack<>()).when(memory).getRedoCache();
            doReturn(mock(IConversationMemory.IConversationStepStack.class)).when(memory).getAllSteps();
            doReturn(new ConversationProperties(memory)).when(memory).getConversationProperties();
            doReturn(CONVERSATION_ID).when(conversationMemoryStore).storeConversationMemorySnapshot(any());
            // The second write of a start-turn pause, which stores its id-bound plan hash.
            doReturn(true).when(conversationMemoryStore).storeConversationMemorySnapshotIfState(any(), eq(ConversationState.AWAITING_HUMAN));
            if (descriptorFails) {
                doThrow(new ResourceStoreException("descriptor write failed"))
                        .when(conversationSetup).createConversationDescriptor(any(), any(), any(), any(), any(), any());
            }
            return pauseCommitted;
        }

        @Test
        @DisplayName("a pause on the start turn is announced once the descriptor is written")
        void startPause_isAnnouncedAfterDescriptor() throws Exception {
            Event<HitlPauseCommittedEvent> pauseCommitted = stubPausedStart(false);

            conversationService.startConversation(ENV, AGENT_ID, USER_ID, new LinkedHashMap<>());

            var order = inOrder(conversationSetup, pauseCommitted);
            order.verify(conversationSetup).createConversationDescriptor(any(), any(), any(), any(), any(), any());
            order.verify(pauseCommitted).fireAsync(any());
        }

        @Test
        @DisplayName("a start-turn pause whose conversation is discarded for a failed descriptor is never announced")
        void startPause_isNotAnnouncedWhenDescriptorFails() throws Exception {
            Event<HitlPauseCommittedEvent> pauseCommitted = stubPausedStart(true);

            assertThrows(ResourceStoreException.class,
                    () -> conversationService.startConversation(ENV, AGENT_ID, USER_ID, new LinkedHashMap<>()));

            verify(conversationMemoryStore).deleteConversationMemorySnapshot(CONVERSATION_ID);
            verify(pauseCommitted, never()).fireAsync(any());
        }
    }

    // =========================================================================
    // endConversation
    // =========================================================================

    @Nested
    @DisplayName("endConversation")
    class EndConversation {

        @Test
        @DisplayName("sets state to ENDED and records metrics")
        void setsStateToEnded() {
            conversationService.endConversation(CONVERSATION_ID);

            verify(conversationMemoryStore).swapConversationState(CONVERSATION_ID, ConversationState.ENDED);
            verify(conversationStateCache).put(CONVERSATION_ID, ConversationState.ENDED);
        }

        @Test
        @DisplayName("G4: ending a READY conversation writes no HITL audit, fires no event, clears no bookmark (timeout disarm is unconditional/idempotent)")
        void endingReady_noHitlSideEffects() throws Exception {
            doReturn(ConversationState.READY).when(conversationMemoryStore).getConversationState(CONVERSATION_ID);

            conversationService.endConversation(CONVERSATION_ID, "alice");

            // Pause-terminating side effects must NOT run on a plain READY end.
            verify(auditLedgerService, never()).submit(any());
            verify(hitlResumeCompletedEvent, never()).fireAsync(any());
            verify(conversationMemoryStore, never()).clearHitlBookmark(anyString());
            // F4: the timeout disarm is now UNCONDITIONAL (idempotent) — it also covers
            // the resume-in-flight IN_PROGRESS window — so deleteSchedulesByName IS
            // called even for a READY end (a no-op when no such schedule exists).
            verify(scheduleStore).deleteSchedulesByName("hitl-timeout-" + CONVERSATION_ID);
        }

        @Test
        @DisplayName("G4/G5: ending an AWAITING_HUMAN conversation audits with the actor, disarms the schedule, clears the bookmark, and fires the terminal event")
        void endingPaused_auditsAndFiresEvent() throws Exception {
            doReturn(true).when(auditLedgerService).isEnabled();
            // previousState is AWAITING_HUMAN → the pause-terminating branch runs.
            doReturn(ConversationState.AWAITING_HUMAN).when(conversationMemoryStore).swapConversationState(CONVERSATION_ID, ConversationState.ENDED);
            doReturn(createMinimalSnapshot(AGENT_ID, USER_ID)).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            conversationService.endConversation(CONVERSATION_ID, "alice");

            // The armed timeout schedule is disarmed and the bookmark cleared.
            verify(scheduleStore).deleteSchedulesByName("hitl-timeout-" + CONVERSATION_ID);
            verify(conversationMemoryStore).clearHitlBookmark(CONVERSATION_ID);

            // G4: an hitl.approval cancellation is audited attributed to the actor.
            ArgumentCaptor<AuditEntry> auditCaptor = ArgumentCaptor
                    .forClass(AuditEntry.class);
            verify(auditLedgerService).submit(auditCaptor.capture());
            var detail = auditCaptor.getValue().output(); // hitl.approval detail is carried in the 'output' map
            assertEquals("alice", detail.get("decidedBy"));
            assertEquals("CANCELLED", detail.get("verdict"));

            // G5: the terminal resume-completed event fires with a null verdict and
            // the actor so channel observers (Slack) can render the outcome.
            ArgumentCaptor<HitlResumeCompletedEvent> eventCaptor = ArgumentCaptor
                    .forClass(HitlResumeCompletedEvent.class);
            verify(hitlResumeCompletedEvent).fireAsync(eventCaptor.capture());
            assertNull(eventCaptor.getValue().verdict(), "cancel/end fires a null verdict");
            assertEquals("alice", eventCaptor.getValue().decidedBy());
            assertNotNull(eventCaptor.getValue().snapshot());
        }

        @Test
        @DisplayName("G4: the no-arg overload attributes to system:end")
        void noArgOverload_attributesSystemEnd() throws Exception {
            doReturn(true).when(auditLedgerService).isEnabled();
            doReturn(ConversationState.AWAITING_HUMAN).when(conversationMemoryStore).swapConversationState(CONVERSATION_ID, ConversationState.ENDED);
            doReturn(createMinimalSnapshot(AGENT_ID, USER_ID)).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            conversationService.endConversation(CONVERSATION_ID);

            ArgumentCaptor<AuditEntry> auditCaptor = ArgumentCaptor
                    .forClass(AuditEntry.class);
            verify(auditLedgerService).submit(auditCaptor.capture());
            assertEquals("system:end", auditCaptor.getValue().output().get("decidedBy"));
        }
    }

    // =========================================================================
    // getConversationState(Environment, conversationId)
    // =========================================================================

    @Nested
    @DisplayName("getConversationState(env, convId)")
    class GetConversationStateWithEnv {

        @Test
        @DisplayName("cache hit → returns state directly")
        void cacheHit_returnsDirectly() {
            doReturn(ConversationState.READY).when(conversationStateCache).get(CONVERSATION_ID);

            ConversationState result = conversationService.getConversationState(ENV, CONVERSATION_ID);

            assertEquals(ConversationState.READY, result);
            verify(conversationMemoryStore, never()).getConversationState(any());
        }

        @Test
        @DisplayName("cache miss → loads from store and caches")
        void cacheMiss_loadsFromStore() {
            doReturn(null).when(conversationStateCache).get(CONVERSATION_ID);
            doReturn(ConversationState.IN_PROGRESS).when(conversationMemoryStore).getConversationState(CONVERSATION_ID);

            ConversationState result = conversationService.getConversationState(ENV, CONVERSATION_ID);

            assertEquals(ConversationState.IN_PROGRESS, result);
            verify(conversationStateCache).put(CONVERSATION_ID, ConversationState.IN_PROGRESS);
        }

        @Test
        @DisplayName("not found in cache or store → ConversationNotFoundException")
        void notFound_throwsConversationNotFoundException() {
            doReturn(null).when(conversationStateCache).get(CONVERSATION_ID);
            doReturn(null).when(conversationMemoryStore).getConversationState(CONVERSATION_ID);

            var ex = assertThrows(ConversationNotFoundException.class,
                    () -> conversationService.getConversationState(ENV, CONVERSATION_ID));
            assertTrue(ex.getMessage().contains(CONVERSATION_ID));
        }
    }

    // =========================================================================
    // getConversationState(conversationId) — single-arg overload
    // =========================================================================

    @Nested
    @DisplayName("getConversationState(convId)")
    class GetConversationStateSingleArg {

        @Test
        @DisplayName("cache hit → returns state directly")
        void cacheHit_returnsDirectly() {
            doReturn(ConversationState.ENDED).when(conversationStateCache).get(CONVERSATION_ID);

            ConversationState result = conversationService.getConversationState(CONVERSATION_ID);

            assertEquals(ConversationState.ENDED, result);
        }

        @Test
        @DisplayName("cache miss → loads from store")
        void cacheMiss_loadsFromStore() {
            doReturn(null).when(conversationStateCache).get(CONVERSATION_ID);
            doReturn(ConversationState.READY).when(conversationMemoryStore).getConversationState(CONVERSATION_ID);

            assertEquals(ConversationState.READY, conversationService.getConversationState(CONVERSATION_ID));
        }

        @Test
        @DisplayName("not found → ConversationNotFoundException")
        void notFound_throwsConversationNotFoundException() {
            doReturn(null).when(conversationStateCache).get(CONVERSATION_ID);
            doReturn(null).when(conversationMemoryStore).getConversationState(CONVERSATION_ID);

            assertThrows(ConversationNotFoundException.class,
                    () -> conversationService.getConversationState(CONVERSATION_ID));
        }
    }

    // =========================================================================
    // readConversation(env, agentId, convId, ...)
    // =========================================================================

    @Nested
    @DisplayName("readConversation(env, agentId, convId, ...)")
    class ReadConversationWithEnv {

        @Test
        @DisplayName("agent mismatch → AgentMismatchException")
        void agentMismatch_throwsAgentMismatchException() throws Exception {
            var snapshot = createMinimalSnapshot("different-agent", USER_ID);
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            doReturn(new HashMap<>()).when(contextLogger).createLoggingContext(any(), any(), any(), any());

            assertThrows(AgentMismatchException.class,
                    () -> conversationService.readConversation(ENV, AGENT_ID, CONVERSATION_ID, false, false, null));
        }

        @Test
        @DisplayName("matching agentId → returns SimpleConversationMemorySnapshot")
        void matchingAgent_returnsSnapshot() throws Exception {
            var snapshot = createMinimalSnapshot(AGENT_ID, USER_ID);
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            doReturn(new HashMap<>()).when(contextLogger).createLoggingContext(any(), any(), any(), any());

            SimpleConversationMemorySnapshot result = conversationService.readConversation(ENV, AGENT_ID, CONVERSATION_ID, false, false, null);

            assertNotNull(result);
            assertEquals(AGENT_ID, result.getAgentId());
        }
    }

    // =========================================================================
    // readConversation(conversationId, ...) — single-arg overload
    // =========================================================================

    @Nested
    @DisplayName("readConversation(convId, ...)")
    class ReadConversationSingleArg {

        @Test
        @DisplayName("loads from store and returns snapshot")
        void loadsAndReturnsSnapshot() throws Exception {
            var snapshot = createMinimalSnapshot(AGENT_ID, USER_ID);
            snapshot.setEnvironment(ENV);
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            doReturn(new HashMap<>()).when(contextLogger).createLoggingContext(any(), any(), any(), any());

            SimpleConversationMemorySnapshot result = conversationService.readConversation(CONVERSATION_ID, false, false, null);

            assertNotNull(result);
            assertEquals(AGENT_ID, result.getAgentId());
        }

        @Test
        @DisplayName("current step only → the history-free tail read, never the full document")
        void currentStepOnlyReadsTheTail() throws Exception {
            var snapshot = createMinimalSnapshot(AGENT_ID, USER_ID);
            doReturn(ConversationMemoryTail.ofFullSnapshot(snapshot)).when(conversationMemoryStore).loadConversationMemoryTail(CONVERSATION_ID);
            doReturn(new HashMap<>()).when(contextLogger).createLoggingContext(any(), any(), any(), any());

            SimpleConversationMemorySnapshot result = conversationService.readConversation(CONVERSATION_ID, false, true,
                    List.of("conversationOutputs"));

            assertEquals(AGENT_ID, result.getAgentId());
            assertEquals(1, result.getConversationOutputs().size());
            verify(conversationMemoryStore, never()).loadConversationMemorySnapshot(anyString());
        }

        @Test
        @DisplayName("current step only, env-qualified → tail read, agent still checked")
        void currentStepOnlyEnvQualifiedReadsTheTail() throws Exception {
            var snapshot = createMinimalSnapshot("different-agent", USER_ID);
            doReturn(ConversationMemoryTail.ofFullSnapshot(snapshot)).when(conversationMemoryStore).loadConversationMemoryTail(CONVERSATION_ID);
            doReturn(new HashMap<>()).when(contextLogger).createLoggingContext(any(), any(), any(), any());

            assertThrows(AgentMismatchException.class,
                    () -> conversationService.readConversation(ENV, AGENT_ID, CONVERSATION_ID, false, true, null));
            verify(conversationMemoryStore, never()).loadConversationMemorySnapshot(anyString());
        }

        @Test
        @DisplayName("current step only, unknown conversation → 404 as before")
        void currentStepOnlyUnknownConversation() throws Exception {
            doReturn(null).when(conversationMemoryStore).loadConversationMemoryTail(CONVERSATION_ID);

            assertThrows(ConversationNotFoundException.class, () -> conversationService.readConversation(CONVERSATION_ID, false, true, null));
        }

        @Test
        @DisplayName("whole history (returnCurrentStepOnly=false) → the full read, as before")
        void wholeHistoryReadsTheFullDocument() throws Exception {
            var snapshot = createMinimalSnapshot(AGENT_ID, USER_ID);
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            doReturn(new HashMap<>()).when(contextLogger).createLoggingContext(any(), any(), any(), any());

            conversationService.readConversation(CONVERSATION_ID, false, false, null);

            verify(conversationMemoryStore, never()).loadConversationMemoryTail(anyString());
        }
    }

    // =========================================================================
    // readConversationLog
    // =========================================================================

    @Nested
    @DisplayName("readConversationLog")
    class ReadConversationLog {

        @Test
        @DisplayName("text output type → TEXT_PLAIN media type")
        void textOutput_returnsTextPlain() throws Exception {
            var snapshot = createMinimalSnapshot(AGENT_ID, USER_ID);
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            IConversationService.ConversationLogResult result = conversationService.readConversationLog(CONVERSATION_ID, "text", null);

            assertNotNull(result);
            assertEquals("text/plain", result.mediaType());
        }

        @Test
        @DisplayName("string output type → TEXT_PLAIN media type")
        void stringOutput_returnsTextPlain() throws Exception {
            var snapshot = createMinimalSnapshot(AGENT_ID, USER_ID);
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            IConversationService.ConversationLogResult result = conversationService.readConversationLog(CONVERSATION_ID, "string", null);

            assertNotNull(result);
            assertEquals("text/plain", result.mediaType());
        }

        @Test
        @DisplayName("json output type → APPLICATION_JSON media type")
        void jsonOutput_returnsApplicationJson() throws Exception {
            var snapshot = createMinimalSnapshot(AGENT_ID, USER_ID);
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            IConversationService.ConversationLogResult result = conversationService.readConversationLog(CONVERSATION_ID, "json", null);

            assertNotNull(result);
            assertEquals("application/json", result.mediaType());
        }
    }

    // =========================================================================
    // undo
    // =========================================================================

    @Nested
    @DisplayName("undo")
    class Undo {

        @Test
        @DisplayName("undo available → undoes step, stores memory, returns true")
        void undoAvailable_returnsTrue() throws Exception {
            var snapshot = createSnapshotWithMultipleSteps(AGENT_ID);
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            doReturn(true).when(conversationMemoryStore).storeConversationMemorySnapshotIfState(any(), any());

            boolean result = conversationService.undo(ENV, AGENT_ID, CONVERSATION_ID);

            assertTrue(result);
            verify(conversationMemoryStore).storeConversationMemorySnapshotIfState(any(), any());
        }

        @Test
        @DisplayName("undo not available → returns false")
        void undoNotAvailable_returnsFalse() throws Exception {
            // Single step snapshot — undo not available
            var snapshot = createMinimalSnapshot(AGENT_ID, USER_ID);
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            boolean result = conversationService.undo(ENV, AGENT_ID, CONVERSATION_ID);

            assertFalse(result);
        }
    }

    // =========================================================================
    // redo
    // =========================================================================

    @Nested
    @DisplayName("redo")
    class Redo {

        @Test
        @DisplayName("redo available → redoes step, stores memory, returns true")
        void redoAvailable_returnsTrue() throws Exception {
            var snapshot = createSnapshotWithRedoCache(AGENT_ID);
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            doReturn(true).when(conversationMemoryStore).storeConversationMemorySnapshotIfState(any(), any());

            boolean result = conversationService.redo(ENV, AGENT_ID, CONVERSATION_ID);

            assertTrue(result);
            verify(conversationMemoryStore).storeConversationMemorySnapshotIfState(any(), any());
        }

        @Test
        @DisplayName("redo not available → returns false")
        void redoNotAvailable_returnsFalse() throws Exception {
            var snapshot = createMinimalSnapshot(AGENT_ID, USER_ID);
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            boolean result = conversationService.redo(ENV, AGENT_ID, CONVERSATION_ID);

            assertFalse(result);
        }
    }

    // =========================================================================
    // isUndoAvailable / isRedoAvailable
    // =========================================================================

    @Nested
    @DisplayName("isUndoAvailable / isRedoAvailable")
    class UndoRedoAvailability {

        @Test
        @DisplayName("isUndoAvailable with multiple steps → true")
        void isUndoAvailable_multipleSteps_returnsTrue() throws Exception {
            var snapshot = createSnapshotWithMultipleSteps(AGENT_ID);
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            Boolean result = conversationService.isUndoAvailable(ENV, AGENT_ID, CONVERSATION_ID);

            assertTrue(result);
        }

        @Test
        @DisplayName("isUndoAvailable with single step → false")
        void isUndoAvailable_singleStep_returnsFalse() throws Exception {
            var snapshot = createMinimalSnapshot(AGENT_ID, USER_ID);
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            Boolean result = conversationService.isUndoAvailable(ENV, AGENT_ID, CONVERSATION_ID);

            assertFalse(result);
        }

        @Test
        @DisplayName("isRedoAvailable with redo cache → true")
        void isRedoAvailable_withRedoCache_returnsTrue() throws Exception {
            var snapshot = createSnapshotWithRedoCache(AGENT_ID);
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            Boolean result = conversationService.isRedoAvailable(ENV, AGENT_ID, CONVERSATION_ID);

            assertTrue(result);
        }

        @Test
        @DisplayName("isRedoAvailable with empty redo cache → false")
        void isRedoAvailable_emptyRedoCache_returnsFalse() throws Exception {
            var snapshot = createMinimalSnapshot(AGENT_ID, USER_ID);
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            Boolean result = conversationService.isRedoAvailable(ENV, AGENT_ID, CONVERSATION_ID);

            assertFalse(result);
        }
    }

    // =========================================================================
    // createPropertiesHandler
    // =========================================================================

    @Nested
    @DisplayName("createPropertiesHandler")
    class CreatePropertiesHandler {

        @Test
        @DisplayName("returns handler with correct userId and store")
        void returnsHandlerWithCorrectUserIdAndStore() {
            IPropertiesHandler handler = conversationService.createPropertiesHandler(USER_ID, null);

            assertNotNull(handler);
            assertEquals(USER_ID, handler.getUserId());
            assertSame(userMemoryStore, handler.getUserMemoryStore());
            assertNull(handler.getUserMemoryConfig());
        }

        /**
         * Without a store, Conversation skips both loadUserProperties at init and
         * storePropertiesPermanently at turn end — an agent test neither reads nor
         * writes what real users have stored.
         */
        @Test
        @DisplayName("an agent-test conversation gets no user memory store")
        void agentTestConversationGetsNoUserMemoryStore() {
            IPropertiesHandler handler = conversationService
                    .createPropertiesHandler(AgentTestConversations.userIdFor("0123456789abcdef01234567", 0, 1), null, true);

            assertNull(handler.getUserMemoryStore());
            assertTrue(handler.isMemoryToolsEnabled(), "the tool surface under test stays the same");
        }

        @Test
        @DisplayName("WP-5a.3: only a verified user is a library user, whose first turn may recall document cards")
        void libraryUserFollowsProvenance() {
            assertTrue(conversationService.createPropertiesHandler(USER_ID, null, false, Provenance.VERIFIED).isLibraryUser());
            assertFalse(conversationService.createPropertiesHandler(USER_ID, null, false, Provenance.SELF_ASSERTED).isLibraryUser());
            assertFalse(conversationService.createPropertiesHandler(USER_ID, null, false, null).isLibraryUser());
            assertFalse(conversationService.createPropertiesHandler(USER_ID, null, false).isLibraryUser(), "no provenance, no cards");
            assertFalse(conversationService
                    .createPropertiesHandler(AgentTestConversations.userIdFor("0123456789abcdef01234567", 0, 1), null, false, Provenance.VERIFIED)
                    .isLibraryUser(), "no memory store, no cards");
        }

        @Test
        @DisplayName("undo of an agent-test turn never touches user memory")
        void undoOfAgentTestTurnSkipsUserMemory() {
            var memory = mock(IConversationMemory.class);
            when(memory.getUserId()).thenReturn(AgentTestConversations.userIdFor("0123456789abcdef01234567", 0, 1));

            conversationService.syncLongTermChanges(memory, mock(IConversationMemory.IConversationStep.class), true);

            verifyNoInteractions(userMemoryStore);
        }
    }

    // =========================================================================
    // readConversationLog — additional branches
    // =========================================================================

    @Nested
    @DisplayName("readConversationLog — additional branches")
    class ReadConversationLogBranches {

        @Test
        @DisplayName("logSize non-null → passed to generator")
        void logSizeNonNull_passedToGenerator() throws Exception {
            var snapshot = createMinimalSnapshot(AGENT_ID, USER_ID);
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            IConversationService.ConversationLogResult result = conversationService.readConversationLog(CONVERSATION_ID, "json", 5);

            assertNotNull(result);
            assertEquals("application/json", result.mediaType());
        }

        @Test
        @DisplayName("empty outputType → isNullOrEmpty true branch → TEXT_PLAIN")
        void emptyOutputType_returnsTextPlain() throws Exception {
            var snapshot = createMinimalSnapshot(AGENT_ID, USER_ID);
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            IConversationService.ConversationLogResult result = conversationService.readConversationLog(CONVERSATION_ID, "", null);

            assertNotNull(result);
            assertEquals("text/plain", result.mediaType());
        }
    }

    // =========================================================================
    // Single-arg say / sayStreaming
    // =========================================================================

    @Nested
    @DisplayName("say(conversationId, ...) — single-arg overload")
    class SaySingleArg {

        @Test
        @DisplayName("loads snapshot and delegates to env-based say")
        void delegatesToEnvBasedSay() throws Exception {
            var snapshot = createMinimalSnapshot(AGENT_ID, USER_ID);
            snapshot.setEnvironment(ENV);
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            var inputData = new InputData("hello", new LinkedHashMap<>());

            // The env-based say will fail because no agent is deployed.
            // We just verify the snapshot was loaded by the single-arg overload.
            assertThrows(IConversationService.AgentNotReadyException.class,
                    () -> conversationService.say(CONVERSATION_ID, false, false, null, inputData, false, (s) -> {
                    }));

            verify(conversationMemoryStore, atLeastOnce()).loadConversationMemorySnapshot(CONVERSATION_ID);
        }

        @Test
        @DisplayName("WS3a: the conversation is loaded once per turn, not again when the turn is admitted")
        void loadsTheConversationOnce() throws Exception {
            var snapshot = createMinimalSnapshot(AGENT_ID, USER_ID);
            snapshot.setEnvironment(ENV);
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            assertThrows(IConversationService.AgentNotReadyException.class,
                    () -> conversationService.say(CONVERSATION_ID, false, false, null, new InputData("hello", new LinkedHashMap<>()), false,
                            (s) -> {
                            }));

            verify(conversationMemoryStore, times(1)).loadConversationMemorySnapshot(CONVERSATION_ID);
            // ...and the admission ran against that load: it got as far as asking for the
            // agent.
            verify(agentFactory, atLeastOnce()).getAgent(ENV, AGENT_ID, snapshot.getAgentVersion());
        }

        @Test
        @DisplayName("WS3a: the streaming entry point loads the conversation once too")
        void streamingLoadsTheConversationOnce() throws Exception {
            var snapshot = createMinimalSnapshot(AGENT_ID, USER_ID);
            snapshot.setEnvironment(ENV);
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            assertThrows(IConversationService.AgentNotReadyException.class,
                    () -> conversationService.sayStreaming(CONVERSATION_ID, false, false, null, new InputData("hello", new LinkedHashMap<>()),
                            mock(IConversationService.StreamingResponseHandler.class)));

            verify(conversationMemoryStore, times(1)).loadConversationMemorySnapshot(CONVERSATION_ID);
        }

        private void softDeletedBeforeTheFix() throws Exception {
            var snapshot = createMinimalSnapshot(AGENT_ID, USER_ID);
            snapshot.setEnvironment(ENV);
            snapshot.setConversationState(ConversationState.READY);
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            doThrow(new ResourceNotFoundException("archived")).when(conversationDescriptorStore).readDescriptor(CONVERSATION_ID, 0);
            doReturn(new ConversationDescriptor()).when(conversationDescriptorStore).readDescriptorWithHistory(CONVERSATION_ID, 0);
        }

        @Test
        @DisplayName("#4: a conversation soft-deleted by an earlier release (still READY) is ended and refused, not continued")
        void legacySoftDeleted_endedAndRefused() throws Exception {
            softDeletedBeforeTheFix();
            var inputData = new InputData("hello", new LinkedHashMap<>());

            assertThrows(IConversationService.ConversationEndedException.class,
                    () -> conversationService.say(CONVERSATION_ID, false, false, null, inputData, false, (s) -> {
                    }));

            verify(conversationMemoryStore).swapConversationState(CONVERSATION_ID, ConversationState.ENDED);
            verify(agentFactory, never()).getAgent(any(), anyString(), anyInt());
        }

        @Test
        @DisplayName("#4: the streaming entry point refuses a legacy soft-deleted conversation too")
        void legacySoftDeleted_streamingRefused() throws Exception {
            softDeletedBeforeTheFix();
            var inputData = new InputData("hello", new LinkedHashMap<>());

            assertThrows(IConversationService.ConversationEndedException.class,
                    () -> conversationService.sayStreaming(CONVERSATION_ID, false, false, null, inputData,
                            mock(IConversationService.StreamingResponseHandler.class)));

            verify(conversationMemoryStore).swapConversationState(CONVERSATION_ID, ConversationState.ENDED);
        }

        @Test
        @DisplayName("#4: a conversation with a live descriptor is not treated as soft-deleted")
        void liveDescriptor_notRefused() throws Exception {
            var snapshot = createMinimalSnapshot(AGENT_ID, USER_ID);
            snapshot.setEnvironment(ENV);
            snapshot.setConversationState(ConversationState.READY);
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            doReturn(new ConversationDescriptor()).when(conversationDescriptorStore).readDescriptor(CONVERSATION_ID, 0);
            var inputData = new InputData("hello", new LinkedHashMap<>());

            // Proceeds to the env-based say (which then fails: no agent is deployed).
            assertThrows(IConversationService.AgentNotReadyException.class,
                    () -> conversationService.say(CONVERSATION_ID, false, false, null, inputData, false, (s) -> {
                    }));
            verify(conversationMemoryStore, never()).setConversationState(anyString(), any());
            verify(conversationDescriptorStore, never()).readDescriptorWithHistory(anyString(), anyInt());
        }

        @Test
        @DisplayName("the REST ownership check, say's own check and the soft-delete check share one descriptor read")
        @SuppressWarnings("unchecked")
        void preTurnChecks_readTheDescriptorOnce() throws Exception {
            var snapshot = createMinimalSnapshot(AGENT_ID, USER_ID);
            snapshot.setEnvironment(ENV);
            snapshot.setConversationState(ConversationState.READY);
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            var descriptor = new ConversationDescriptor();
            descriptor.setUserId(USER_ID);
            doReturn(descriptor).when(conversationDescriptorStore).readDescriptor(CONVERSATION_ID, 0);

            Instance<ConversationDescriptorMemo> memo = mock(Instance.class);
            var requestMemo = new ConversationDescriptorMemo();
            when(memo.isResolvable()).thenReturn(true);
            when(memo.get()).thenReturn(requestMemo);
            var identity = mock(SecurityIdentity.class);
            var principal = mock(Principal.class);
            when(principal.getName()).thenReturn(USER_ID);
            when(identity.getPrincipal()).thenReturn(principal);
            var guard = new ConversationAccessGuard(identity, new OwnershipValidator(true), conversationDescriptorStore);
            var guardMemo = ConversationAccessGuard.class.getDeclaredField("descriptorMemoInstance");
            guardMemo.setAccessible(true);
            guardMemo.set(guard, memo);
            conversationService.conversationAccessGuard = guard;
            conversationService.descriptorMemoInstance = memo;

            // RestAgentEngine checks first, then say() checks again and asks whether it was
            // soft-deleted.
            guard.requireConversationOwner(CONVERSATION_ID);
            assertThrows(IConversationService.AgentNotReadyException.class,
                    () -> conversationService.say(CONVERSATION_ID, false, false, null, new InputData("hello", new LinkedHashMap<>()), false,
                            (s) -> {
                            }));

            verify(conversationDescriptorStore, times(1)).readDescriptor(CONVERSATION_ID, 0);
            verify(conversationDescriptorStore, never()).readDescriptorWithHistory(anyString(), anyInt());
        }
    }

    @Nested
    @DisplayName("sayStreaming(conversationId, ...) — single-arg overload")
    class SayStreamingSingleArg {

        @Test
        @DisplayName("loads snapshot and delegates to env-based sayStreaming")
        void delegatesToEnvBasedSayStreaming() throws Exception {
            var snapshot = createMinimalSnapshot(AGENT_ID, USER_ID);
            snapshot.setEnvironment(ENV);
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            var inputData = new InputData("hello", new LinkedHashMap<>());

            assertThrows(IConversationService.AgentNotReadyException.class,
                    () -> conversationService.sayStreaming(CONVERSATION_ID, false, false, null, inputData, null));

            verify(conversationMemoryStore, atLeastOnce()).loadConversationMemorySnapshot(CONVERSATION_ID);
        }
    }

    // =========================================================================
    // Single-arg isUndoAvailable / isRedoAvailable
    // =========================================================================

    @Nested
    @DisplayName("M-E5: undo/redo by conversationId on an unknown conversation is a 404, not a 500")
    class UndoRedoUnknownConversation {

        // The store answers null for an unknown id; the single-arg overloads
        // dereferenced it (NullPointerException -> 500).

        @Test
        void isUndoAvailable_unknown_notFound() {
            assertThrows(ConversationNotFoundException.class, () -> conversationService.isUndoAvailable(CONVERSATION_ID));
        }

        @Test
        void isRedoAvailable_unknown_notFound() {
            assertThrows(ConversationNotFoundException.class, () -> conversationService.isRedoAvailable(CONVERSATION_ID));
        }

        @Test
        void undo_unknown_notFound() {
            assertThrows(ConversationNotFoundException.class, () -> conversationService.undo(CONVERSATION_ID));
        }

        @Test
        void redo_unknown_notFound() {
            assertThrows(ConversationNotFoundException.class, () -> conversationService.redo(CONVERSATION_ID));
        }
    }

    @Nested
    @DisplayName("isUndoAvailable(conversationId) — single-arg overload")
    class IsUndoAvailableSingleArg {

        @Test
        @DisplayName("loads snapshot and delegates — multiple steps → true")
        void multipleSteps_returnsTrue() throws Exception {
            var snapshot = createSnapshotWithMultipleSteps(AGENT_ID);
            snapshot.setEnvironment(ENV);
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            Boolean result = conversationService.isUndoAvailable(CONVERSATION_ID);

            assertTrue(result);
        }

        @Test
        @DisplayName("loads snapshot and delegates — single step → false")
        void singleStep_returnsFalse() throws Exception {
            var snapshot = createMinimalSnapshot(AGENT_ID, USER_ID);
            snapshot.setEnvironment(ENV);
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            Boolean result = conversationService.isUndoAvailable(CONVERSATION_ID);

            assertFalse(result);
        }
    }

    @Nested
    @DisplayName("isRedoAvailable(conversationId) — single-arg overload")
    class IsRedoAvailableSingleArg {

        @Test
        @DisplayName("loads snapshot and delegates — redo cache present → true")
        void redoCachePresent_returnsTrue() throws Exception {
            var snapshot = createSnapshotWithRedoCache(AGENT_ID);
            snapshot.setEnvironment(ENV);
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            Boolean result = conversationService.isRedoAvailable(CONVERSATION_ID);

            assertTrue(result);
        }

        @Test
        @DisplayName("loads snapshot and delegates — empty redo cache → false")
        void emptyRedoCache_returnsFalse() throws Exception {
            var snapshot = createMinimalSnapshot(AGENT_ID, USER_ID);
            snapshot.setEnvironment(ENV);
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            Boolean result = conversationService.isRedoAvailable(CONVERSATION_ID);

            assertFalse(result);
        }
    }

    // =========================================================================
    // Single-arg undo / redo
    // =========================================================================

    @Nested
    @DisplayName("undo(conversationId) — single-arg overload")
    class UndoSingleArg {

        @Test
        @DisplayName("happy path — undo available → returns true")
        void undoAvailable_returnsTrue() throws Exception {
            var snapshot = createSnapshotWithMultipleSteps(AGENT_ID);
            snapshot.setEnvironment(ENV);
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            doReturn(true).when(conversationMemoryStore).storeConversationMemorySnapshotIfState(any(), any());

            boolean result = conversationService.undo(CONVERSATION_ID);

            assertTrue(result);
            verify(conversationMemoryStore).storeConversationMemorySnapshotIfState(any(), any());
        }

        @Test
        @DisplayName("undo not available → returns false")
        void undoNotAvailable_returnsFalse() throws Exception {
            var snapshot = createMinimalSnapshot(AGENT_ID, USER_ID);
            snapshot.setEnvironment(ENV);
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            boolean result = conversationService.undo(CONVERSATION_ID);

            assertFalse(result);
        }
    }

    @Nested
    @DisplayName("redo(conversationId) — single-arg overload")
    class RedoSingleArg {

        @Test
        @DisplayName("happy path — redo available → returns true")
        void redoAvailable_returnsTrue() throws Exception {
            var snapshot = createSnapshotWithRedoCache(AGENT_ID);
            snapshot.setEnvironment(ENV);
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            doReturn(true).when(conversationMemoryStore).storeConversationMemorySnapshotIfState(any(), any());

            boolean result = conversationService.redo(CONVERSATION_ID);

            assertTrue(result);
            verify(conversationMemoryStore).storeConversationMemorySnapshotIfState(any(), any());
        }

        @Test
        @DisplayName("redo not available → returns false")
        void redoNotAvailable_returnsFalse() throws Exception {
            var snapshot = createMinimalSnapshot(AGENT_ID, USER_ID);
            snapshot.setEnvironment(ENV);
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            boolean result = conversationService.redo(CONVERSATION_ID);

            assertFalse(result);
        }
    }

    // =========================================================================
    // startConversation — ServiceException branch
    // =========================================================================

    @Nested
    @DisplayName("startConversation — ServiceException catch block")
    class StartConversationServiceException {

        @Test
        @DisplayName("agentFactory throws ServiceException → wrapped as ResourceStoreException")
        void serviceException_wrappedAsResourceStoreException() throws Exception {
            doReturn(USER_ID).when(conversationSetup).computeAnonymousUserIdIfEmpty(eq(USER_ID), isNull());
            doReturn(false).when(gdprComplianceService).isProcessingRestricted(USER_ID);
            doReturn(new HashMap<>()).when(contextLogger).createLoggingContext(any(), any(), any(), any());
            doThrow(new ServiceException("agent factory boom"))
                    .when(agentFactory).getLatestReadyAgent(ENV, AGENT_ID);

            var ex = assertThrows(ResourceStoreException.class,
                    () -> conversationService.startConversation(ENV, AGENT_ID, USER_ID, null));
            assertTrue(ex.getMessage().contains("agent factory boom"));
        }
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    /**
     * Creates a minimal {@link ConversationMemorySnapshot} with one conversation
     * step and one output.
     */
    private ConversationMemorySnapshot createMinimalSnapshot(String agentId, String userId) {
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setAgentId(agentId);
        snapshot.setAgentVersion(1);
        snapshot.setUserId(userId);
        snapshot.setConversationId(CONVERSATION_ID);
        snapshot.setConversationState(ConversationState.READY);
        snapshot.setEnvironment(ENV);

        // One step with one workflow run
        var stepSnapshot = new ConversationStepSnapshot();
        var workflowRun = new WorkflowRunSnapshot();
        workflowRun.getLifecycleTasks().add(new ResultSnapshot("input:initial", "hello", null, new Date(), null, true));
        stepSnapshot.getWorkflows().add(workflowRun);
        snapshot.getConversationSteps().add(stepSnapshot);

        // One conversation output
        var output = new ConversationOutput();
        output.put("input", "hello");
        snapshot.getConversationOutputs().add(output);

        return snapshot;
    }

    /**
     * Creates a snapshot with multiple steps so that undo is available.
     */
    private ConversationMemorySnapshot createSnapshotWithMultipleSteps(String agentId) {
        var snapshot = createMinimalSnapshot(agentId, USER_ID);

        // Add a second step
        var step2 = new ConversationStepSnapshot();
        var workflowRun2 = new WorkflowRunSnapshot();
        workflowRun2.getLifecycleTasks().add(new ResultSnapshot("input:initial", "world", null, new Date(), null, true));
        step2.getWorkflows().add(workflowRun2);
        snapshot.getConversationSteps().add(step2);

        var output2 = new ConversationOutput();
        output2.put("input", "world");
        snapshot.getConversationOutputs().add(output2);

        return snapshot;
    }

    /**
     * Creates a snapshot with a non-empty redo cache so that redo is available.
     */
    private ConversationMemorySnapshot createSnapshotWithRedoCache(String agentId) {
        var snapshot = createMinimalSnapshot(agentId, USER_ID);

        var redoStep = new ConversationStepSnapshot();
        var workflowRun = new WorkflowRunSnapshot();
        workflowRun.getLifecycleTasks().add(new ResultSnapshot("input:initial", "redo-data", null, new Date(), null, true));
        redoStep.getWorkflows().add(workflowRun);
        snapshot.getRedoCache().push(redoStep);

        return snapshot;
    }

    // =================================================================
    // Undo / redo carry longTerm property changes into the user memory store
    // =================================================================

    /**
     * A memory whose latest turn changed {@code key} from {@code before} to
     * {@code after} (longTerm).
     */
    private ConversationMemory memoryWithLongTermChange(String key, String before, String after) {
        var memory = new ConversationMemory("aabbccddeeff112233445566", "agent-1", 1, "user-1");
        if (before != null) {
            memory.getConversationProperties().put(key, new Property(key, before, Property.Scope.longTerm));
        }
        memory.startNextStep();
        var baseline = memory.serializedProperties();
        if (after != null) {
            memory.getConversationProperties().put(key, new Property(key, after, Property.Scope.longTerm));
        } else {
            memory.getConversationProperties().remove(key);
        }
        memory.recordPropertyChanges(baseline);
        return memory;
    }

    private static final String CONVERSATION = "aabbccddeeff112233445566";

    /** An entry last written by this conversation. */
    private static UserMemoryEntry storedEntry(String key, Object value, String owner) {
        return storedEntry("id-" + key, key, value, Property.Visibility.global, owner, CONVERSATION);
    }

    private static UserMemoryEntry storedEntry(String id, String key, Object value, Property.Visibility visibility, String owner,
                                               String conversationId) {
        return new UserMemoryEntry(id, "user-1", key, value, "fact", visibility, owner, List.of(), conversationId, false, 0, Instant.now(),
                Instant.now());
    }

    private ConversationMemory memoryWithChange(Property before, Property after) {
        var memory = new ConversationMemory(CONVERSATION, "agent-1", 1, "user-1");
        if (before != null) {
            memory.getConversationProperties().put(before.getName(), before);
        }
        memory.startNextStep();
        var baseline = memory.serializedProperties();
        memory.getConversationProperties().put(after.getName(), after);
        memory.recordPropertyChanges(baseline);
        return memory;
    }

    private static Property longTerm(String key, String value, Property.Visibility visibility) {
        var property = new Property(key, value, Property.Scope.longTerm);
        property.setVisibility(visibility);
        return property;
    }

    @Test
    void undo_withAGlobalAndAnAgentRowOfEqualValue_rewritesOnlyTheRowTheTurnWrote() throws Exception {
        var memory = memoryWithChange(longTerm("color", "teal", Property.Visibility.self), longTerm("color", "red", Property.Visibility.self));
        var global = storedEntry("id-global", "color", "red", Property.Visibility.global, "agent-2", CONVERSATION);
        var own = storedEntry("id-own", "color", "red", Property.Visibility.self, "agent-1", CONVERSATION);
        when(userMemoryStore.getAllEntries("user-1")).thenReturn(List.of(global, own));

        conversationService.syncLongTermChanges(memory, memory.getCurrentStep(), true);

        var written = ArgumentCaptor.forClass(UserMemoryEntry.class);
        verify(userMemoryStore).upsert(written.capture());
        assertEquals("id-own", written.getValue().id(), "the self row the turn wrote, not the shared global one");
        assertEquals("teal", written.getValue().value());
    }

    @Test
    void undo_leavesAnEqualValueAnotherConversationWroteAlone() throws Exception {
        var memory = memoryWithLongTermChange("color", "teal", "red");
        when(userMemoryStore.getAllEntries("user-1"))
                .thenReturn(List.of(storedEntry("id-color", "color", "red", Property.Visibility.global, "agent-1", "another-conversation")));

        conversationService.syncLongTermChanges(memory, memory.getCurrentStep(), true);

        verify(userMemoryStore, never()).upsert(any());
        verify(userMemoryStore, never()).deleteEntry(anyString());
    }

    @Test
    void undo_revertsAVisibilityChange_inTheStoreToo() throws Exception {
        // the turn widened self -> group; undo must narrow the stored entry again
        var memory = memoryWithChange(longTerm("diet", "vegan", Property.Visibility.self), longTerm("diet", "vegan", Property.Visibility.group));
        memory.getCurrentStep().storeData(new Data<>("context:groupId", new Context(Context.ContextType.string, "team-1")));
        var stored = new UserMemoryEntry("id-diet", "user-1", "diet", "vegan", "fact", Property.Visibility.group, "agent-1", List.of("team-1"),
                CONVERSATION, false, 0, Instant.now(), Instant.now());
        when(userMemoryStore.getAllEntries("user-1")).thenReturn(List.of(stored));

        conversationService.syncLongTermChanges(memory, memory.getCurrentStep(), true);

        var written = ArgumentCaptor.forClass(UserMemoryEntry.class);
        verify(userMemoryStore).upsert(written.capture());
        assertEquals(Property.Visibility.self, written.getValue().visibility());
        assertEquals(List.of(), written.getValue().groupIds());
    }

    @Test
    void redo_recreatesAGroupPropertyAsGroup_whenTheConversationIsInAGroup() throws Exception {
        var memory = new ConversationMemory(CONVERSATION, "agent-1", 1, "user-1");
        memory.startNextStep();
        memory.getCurrentStep().storeData(new Data<>("context:groupId", new Context(Context.ContextType.string, "team-1")));
        var baseline = memory.serializedProperties();
        memory.getConversationProperties().put("diet", longTerm("diet", "vegan", Property.Visibility.group));
        memory.recordPropertyChanges(baseline);
        when(userMemoryStore.getAllEntries("user-1")).thenReturn(List.of());

        conversationService.syncLongTermChanges(memory, memory.getCurrentStep(), false);

        var written = ArgumentCaptor.forClass(UserMemoryEntry.class);
        verify(userMemoryStore).upsert(written.capture());
        assertEquals(Property.Visibility.group, written.getValue().visibility());
        assertEquals(List.of("team-1"), written.getValue().groupIds());
    }

    @Test
    void undo_revertsALongTermValueTheStoreStillHolds() throws Exception {
        var memory = memoryWithLongTermChange("color", "teal", "red");
        when(userMemoryStore.getAllEntries("user-1")).thenReturn(List.of(storedEntry("color", "red", "agent-1")));

        conversationService.syncLongTermChanges(memory, memory.getCurrentStep(), true);

        var written = ArgumentCaptor.forClass(UserMemoryEntry.class);
        verify(userMemoryStore).upsert(written.capture());
        assertEquals("teal", written.getValue().value());
        assertEquals(Property.Visibility.global, written.getValue().visibility(), "the stored entry's scope is kept");
    }

    @Test
    void undo_leavesAValueChangedSinceAlone() throws Exception {
        var memory = memoryWithLongTermChange("color", "teal", "red");
        // another conversation has written "blue" since this turn
        when(userMemoryStore.getAllEntries("user-1")).thenReturn(List.of(storedEntry("color", "blue", "agent-2")));

        conversationService.syncLongTermChanges(memory, memory.getCurrentStep(), true);

        verify(userMemoryStore, never()).upsert(any());
        verify(userMemoryStore, never()).deleteEntry(anyString());
    }

    @Test
    void undo_deletesALongTermEntryTheUndoneTurnCreated() throws Exception {
        var memory = memoryWithLongTermChange("diet", null, "vegan");
        when(userMemoryStore.getAllEntries("user-1")).thenReturn(List.of(storedEntry("diet", "vegan", "agent-1")));

        conversationService.syncLongTermChanges(memory, memory.getCurrentStep(), true);

        verify(userMemoryStore).deleteEntry("id-diet");
    }

    /**
     * A global row keeps the agent that created it as its owner, but the value an
     * undo or redo puts back is the one this conversation held: written as the
     * owner's, a verifying owner took another agent's unsigned text as its own.
     */
    @Test
    void undoAndRedo_ofAGlobalRowAnotherAgentOwns_recordThisConversationsAgentAsTheWriter() throws Exception {
        var undone = memoryWithLongTermChange("city", "Paris", "Berlin");
        when(userMemoryStore.getAllEntries("user-1")).thenReturn(List.of(storedEntry("city", "Berlin", "agent-2")));
        conversationService.syncLongTermChanges(undone, undone.getCurrentStep(), true);

        var redone = memoryWithLongTermChange("city", "Paris", "Berlin");
        when(userMemoryStore.getAllEntries("user-1")).thenReturn(List.of(storedEntry("city", "Paris", "agent-2")));
        conversationService.syncLongTermChanges(redone, redone.getCurrentStep(), false);

        var written = ArgumentCaptor.forClass(UserMemoryEntry.class);
        verify(userMemoryStore, times(2)).upsert(written.capture());
        assertEquals(List.of("Paris", "Berlin"), written.getAllValues().stream().map(UserMemoryEntry::value).toList());
        for (UserMemoryEntry entry : written.getAllValues()) {
            assertEquals("agent-2", entry.sourceAgentId(), "the owner is kept");
            assertEquals("agent-1", entry.lastWriterAgentId(), "this conversation's agent wrote the value");
        }
    }

    @Test
    void redo_reappliesTheLongTermValue() throws Exception {
        var memory = memoryWithLongTermChange("color", "teal", "red");
        when(userMemoryStore.getAllEntries("user-1")).thenReturn(List.of(storedEntry("color", "teal", "agent-1")));

        conversationService.syncLongTermChanges(memory, memory.getCurrentStep(), false);

        var written = ArgumentCaptor.forClass(UserMemoryEntry.class);
        verify(userMemoryStore).upsert(written.capture());
        assertEquals("red", written.getValue().value());
    }

    /**
     * H9b: a GDPR erasure signals the user's turns running on this node through the
     * cooperative cancel flag, so a turn's teardown does not write the memories the
     * cascade has just deleted back into the store.
     */
    @Test
    @SuppressWarnings("unchecked")
    void stopInFlightWork_cancelsOnlyTheErasedUsersTurns() throws Exception {
        var field = ConversationService.class.getDeclaredField("inFlightConversations");
        field.setAccessible(true);
        var inFlight = (ConcurrentHashMap<String, IConversationMemory>) field.get(conversationService);
        IConversationMemory erased1 = mock(IConversationMemory.class);
        IConversationMemory erased2 = mock(IConversationMemory.class);
        IConversationMemory other = mock(IConversationMemory.class);
        when(erased1.getUserId()).thenReturn("erased-user");
        when(erased2.getUserId()).thenReturn("erased-user");
        when(other.getUserId()).thenReturn("someone-else");
        inFlight.put("c1", erased1);
        inFlight.put("c2", erased2);
        inFlight.put("c3", other);

        assertEquals(2, conversationService.stopInFlightWork("erased-user"));

        verify(erased1).setCancelled(true);
        verify(erased2).setCancelled(true);
        verify(other, never()).setCancelled(anyBoolean());
        assertEquals(0, conversationService.stopInFlightWork(null));
    }

    @Test
    @SuppressWarnings("unchecked")
    void signalLocalTurn_signalsOnlyTheBoundTurn() throws Exception {
        var field = ConversationService.class.getDeclaredField("inFlightConversations");
        field.setAccessible(true);
        var inFlight = (ConcurrentHashMap<String, IConversationMemory>) field.get(conversationService);
        IConversationMemory earlier = mock(IConversationMemory.class);
        IConversationMemory later = mock(IConversationMemory.class);
        inFlight.put("c1", later);

        assertFalse(conversationService.signalLocalTurn("c1", earlier), "a later turn of the conversation is not the bound one");
        assertFalse(conversationService.signalLocalTurn("c1", null));
        verify(later, never()).setCancelled(anyBoolean());

        assertTrue(conversationService.signalLocalTurn("c1", later));
        verify(later).setCancelled(true);
    }
}
