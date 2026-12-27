/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.engine.security.CallerIdentity;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.CallerTokenChainPolicy;
import ai.labs.eddi.engine.security.ResolutionPrincipal;
import ai.labs.eddi.engine.security.ResolutionPrincipalContext;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.hitl.HitlTimeoutPolicy;
import ai.labs.eddi.configs.hitl.model.ToolApprovalsConfig;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.IResourceStore.ResourceNotFoundException;
import ai.labs.eddi.datastore.IResourceStore.ResourceStoreException;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.caching.ICache;
import ai.labs.eddi.engine.caching.ICacheFactory;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryEnvironment;
import ai.labs.eddi.engine.gdpr.GdprComplianceService;
import ai.labs.eddi.engine.lifecycle.IConversation;
import ai.labs.eddi.engine.lifecycle.exceptions.LifecycleException;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision.HitlVerdict;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ConversationStepSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ResultSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.WorkflowRunSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.model.TurnError;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.engine.runtime.IAgent;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.runtime.IConversationCoordinator;
import ai.labs.eddi.engine.runtime.IConversationSetup;
import ai.labs.eddi.engine.runtime.ExecutionAbandonedException;
import ai.labs.eddi.engine.runtime.IDiscardableTask;
import ai.labs.eddi.engine.runtime.IRuntime;
import ai.labs.eddi.engine.runtime.internal.GracefulShutdownService;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import ai.labs.eddi.engine.tenancy.TurnCostMeter;
import ai.labs.eddi.modules.llm.impl.StandaloneDynamicAgents;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.quarkus.security.ForbiddenException;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.time.Instant;
import ai.labs.eddi.configs.groups.IGroupConversationStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.engine.internal.groups.LiveDiscussionRegistry;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Tests for the <strong>regular (non-group) HITL resume flow</strong> in
 * {@link ConversationService}. Covers bug regressions B1, double-resume CAS, M1
 * timeout scheduling, and bookmark mismatch.
 */
class ConversationServiceResumeTest {

    private static final Environment ENV = Environment.production;
    private static final String AGENT_ID = "agent-resume";
    private static final int AGENT_VERSION = 1;
    private static final String CONVERSATION_ID = "conv-resume-1";
    private static final String USER_ID = "user-resume";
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

    /** Shared with the service so a test can bind a caller the way a group does. */
    private final CallerIdentityContext callerIdentityContext = new CallerIdentityContext(null, null);

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        MockitoAnnotations.openMocks(this);
        doReturn(conversationStateCache).when(cacheFactory).getCache("conversationState", ConversationService.CONVERSATION_STATE_CACHE_TTL);
        conversationService = new ConversationService(
                agentFactory, conversationMemoryStore, conversationDescriptorStore,
                userMemoryStore, conversationCoordinator, conversationSetup,
                cacheFactory, runtime, contextLogger, auditLedgerService,
                gdprComplianceService, tenantQuotaService, scheduleStore, agentStore,
                jsonSerialization,
                new SimpleMeterRegistry(), ConversationServiceTestFixtures.hitlResumeEvent(), callerIdentityContext, AGENT_TIMEOUT);

        // The resume path pre-checks existence via getConversationState (404 vs 409)
        doReturn(ConversationState.AWAITING_HUMAN)
                .when(conversationMemoryStore).getConversationState(CONVERSATION_ID);

        // The resume path wraps execution with the say-path watchdog: execute the
        // submitted callable inline and hand back a completed future.
        lenient().when(runtime.submitCallable(any(Callable.class), any(IRuntime.IFinishedExecution.class), any()))
                .thenAnswer(invocation -> {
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

        // Resume onComplete persists via an atomic compare-and-store guarded on
        // IN_PROGRESS (so a concurrent end/cancel cannot be clobbered). Default it to
        // "won the CAS" so the normal resume paths persist and schedule as before; the
        // terminal-writer-wins branch is exercised by stubbing this to false.
        lenient().when(conversationMemoryStore.storeConversationMemorySnapshotIfState(any(), any()))
                .thenReturn(true);
    }

    // =========================================================================
    // B1 regression: APPROVED resume sets memory state to AWAITING_HUMAN
    // =========================================================================

    @Nested
    @DisplayName("resumeConversation — APPROVED verdict (B1 regression)")
    class ApprovedResume {

        @Test
        @DisplayName("B1: memory state set to AWAITING_HUMAN before conversation.resume(), final state not ERROR")
        void approvedResume_setsAwaitingHumanOnMemory() throws Exception {
            // Arrange: CAS from AWAITING_HUMAN → IN_PROGRESS succeeds
            doReturn(true).when(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.AWAITING_HUMAN, ConversationState.IN_PROGRESS);

            // B1 reality: the CAS has ALREADY flipped the stored document to
            // IN_PROGRESS by the time the snapshot is loaded — the service must
            // set the in-memory state back to AWAITING_HUMAN itself, or the real
            // Conversation.resume() guard rejects the resume.
            var snapshot = createResumeSnapshot();
            snapshot.setConversationState(ConversationState.IN_PROGRESS);
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            // Agent is deployed; capture the memory handed to continueConversation
            // and record its state AT CALL TIME (post-B1-fix it must be AWAITING_HUMAN)
            IAgent agent = mock(IAgent.class);
            IConversation conversation = mock(IConversation.class);
            doReturn(agent).when(agentFactory).getAgent(ENV, AGENT_ID, AGENT_VERSION);
            var stateAtContinueTime = new AtomicReference<ConversationState>();
            var callerAtContinueTime = new AtomicReference<CallerIdentity>();
            var resumedMemory = new AtomicReference<IConversationMemory>();
            var msLeftWhileResumed = new AtomicReference<Long>();
            doAnswer(inv -> {
                IConversationMemory memoryArg = inv.getArgument(0);
                resumedMemory.set(memoryArg);
                stateAtContinueTime.set(memoryArg.getConversationState());
                return conversation;
            }).when(agent).continueConversation(any(IConversationMemory.class), any(), any());
            // Hook inside the submitted callable, not continueConversation — that runs
            // on the dispatching thread before submission, where the binding below is
            // still in scope, so it would report the right answer for the wrong reason.
            doAnswer(inv -> {
                callerAtContinueTime.set(callerIdentityContext.current());
                msLeftWhileResumed.set(resumedMemory.get().getTurnAbandonedAtEpochMs().orElse(0) - System.currentTimeMillis());
                return null;
            }).when(conversation).resume(any());

            // An internally driven resume — a group approving on its own thread — has
            // no request to capture from, only the binding the dispatcher left. If the
            // service captured from the request alone it would get null, and a null
            // identity now MASKS rather than inherits, erasing that binding. The
            // dispatcher is the conversation's owner here: only then does the approving
            // identity carry the whole turn (H5 — see the non-owner test below).
            var dispatcher = new CallerIdentity("tok", USER_ID, "https://eddi.example:443");
            callerIdentityContext.bind(dispatcher);

            // Capture the callable submitted to the coordinator so we can execute it
            // synchronously
            @SuppressWarnings("unchecked")
            ArgumentCaptor<Callable<Void>> callableCaptor = ArgumentCaptor.forClass(Callable.class);

            HitlDecision decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            decision.setDecidedBy("reviewer-1");

            // Act
            conversationService.resumeConversation(CONVERSATION_ID, decision, null);

            // Assert: CAS was called
            verify(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.AWAITING_HUMAN, ConversationState.IN_PROGRESS);

            // B1 fail-on-revert: the memory built from the post-CAS (IN_PROGRESS)
            // snapshot must have been reset to AWAITING_HUMAN before the
            // Conversation was built — deleting the fix makes this assertion fail.
            assertEquals(ConversationState.AWAITING_HUMAN, stateAtContinueTime.get(),
                    "memory must be AWAITING_HUMAN when handed to continueConversation, "
                            + "otherwise the real Conversation.resume() guard bricks the conversation");

            // Assert: cache was updated to IN_PROGRESS
            verify(conversationStateCache).put(CONVERSATION_ID, ConversationState.IN_PROGRESS);

            // Assert: submitInOrder was called (the resume callable was submitted)
            verify(conversationCoordinator).submitInOrder(eq(CONVERSATION_ID), callableCaptor.capture());

            // Execute the captured callable synchronously to trigger conversation.resume()
            Callable<Void> resumeCallable = callableCaptor.getValue();
            // Clear first: the callable must carry the identity itself, not rely on the
            // thread that happens to run it still being bound.
            callerIdentityContext.clear();
            resumeCallable.call();

            // Assert: conversation.resume() was invoked with APPROVED decision
            verify(conversation).resume(eq(decision));

            // Fail-on-revert: switching back to capture() makes this null, and every
            // ${caller:...} in the resumed turn fails closed.
            assertEquals(dispatcher, callerAtContinueTime.get(),
                    "the resumed pipeline must run as the caller bound by whoever dispatched the resume");

            // Work on a document in the resumed turn leaves time for the answer only when
            // the turn knows its end.
            assertTrue(msLeftWhileResumed.get() > 0 && msLeftWhileResumed.get() <= AGENT_TIMEOUT * 1000L, msLeftWhileResumed.get() + " ms");

            // Assert: memory was stored after resume — via the state-guarded store so
            // a concurrent terminal end/cancel can never be clobbered.
            verify(conversationMemoryStore).storeConversationMemorySnapshotIfState(any(), eq(ConversationState.IN_PROGRESS));
        }

        @Test
        @DisplayName("H5: a non-owner approver is bound only for the approved calls; the turn itself has no caller")
        void approvedResume_bindsStoredPrincipalAndApproversCaller() throws Exception {
            // The two are different people by design: the approver decided, the
            // conversation's owner owns the PER_USER credentials the approved call may
            // spend. Reading the request identity for the principal ran approved calls
            // against the approver's SaaS account. And binding the approver as the
            // turn's caller handed every later ${caller:token} call — calls nobody
            // previewed — the approver's token (H5).
            var principalContext = new ResolutionPrincipalContext();
            principalContext.clear();
            conversationService.resolutionPrincipalContext = principalContext;
            doReturn(true).when(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.AWAITING_HUMAN, ConversationState.IN_PROGRESS);
            var snapshot = createResumeSnapshot();
            snapshot.setResolutionProvenance(ResolutionPrincipal.Provenance.VERIFIED);
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            IAgent agent = mock(IAgent.class);
            IConversation conversation = mock(IConversation.class);
            doReturn(agent).when(agentFactory).getAgent(ENV, AGENT_ID, AGENT_VERSION);
            doReturn(conversation).when(agent).continueConversation(any(IConversationMemory.class), any(), any());
            var principalDuringResume = new AtomicReference<ResolutionPrincipal>();
            var callerDuringResume = new AtomicReference<CallerIdentity>();
            var approverDuringResume = new AtomicReference<CallerIdentity>();
            var callerOfApprovedCall = new AtomicReference<CallerIdentity>();
            doAnswer(inv -> {
                principalDuringResume.set(principalContext.current());
                callerDuringResume.set(callerIdentityContext.current());
                approverDuringResume.set(callerIdentityContext.approver());
                // What ToolLoopResumer does around each approved call.
                callerOfApprovedCall.set(callerIdentityContext.callAsApprover(callerIdentityContext::current));
                return null;
            }).when(conversation).resume(any());

            var approver = new CallerIdentity("approver-token", "admin-approver", "https://eddi.example:443");
            callerIdentityContext.bind(approver);
            @SuppressWarnings("unchecked")
            ArgumentCaptor<Callable<Void>> callableCaptor = ArgumentCaptor.forClass(Callable.class);
            HitlDecision decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);

            try {
                conversationService.resumeConversation(CONVERSATION_ID, decision, null);
                verify(conversationCoordinator).submitInOrder(eq(CONVERSATION_ID), callableCaptor.capture());
                // Nothing bound on the executing thread: the callable must carry both.
                callerIdentityContext.clear();
                principalContext.clear();
                callableCaptor.getValue().call();
            } finally {
                principalContext.clear();
                callerIdentityContext.clear();
            }

            assertEquals(new ResolutionPrincipal(USER_ID, ResolutionPrincipal.Provenance.VERIFIED), principalDuringResume.get(),
                    "the principal must come from the STORED conversation — its owner and provenance — never from the resuming request");
            assertNull(callerDuringResume.get(),
                    "a non-owner approver must not be the resumed turn's caller — later calls were never previewed");
            assertEquals(approver, approverDuringResume.get(), "the approver is bound for the approved calls");
            assertEquals(approver, callerOfApprovedCall.get(), "an approved call runs as the approver");
            assertNull(principalContext.current(), "the pooled thread must be left with no principal");
            assertNull(callerIdentityContext.approver(), "the pooled thread must be left with no approver");
        }

        @Test
        @DisplayName("a decision made by a tool call somebody else approved resumes the turn with nobody's credentials")
        void decisionMadeFromAnApprovedCall_resumesWithNoCallerAndNoApprover() throws Exception {
            // An approved call of another conversation decides this pause (in process:
            // the approver of that call is bound). The decision counts, but that person
            // saw the one call, not this pause - whoever they are, the owner included.
            doReturn(true).when(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.AWAITING_HUMAN, ConversationState.IN_PROGRESS);
            for (String decider : List.of("admin-approver", USER_ID)) {
                var snapshot = createResumeSnapshot();
                snapshot.setResolutionProvenance(ResolutionPrincipal.Provenance.VERIFIED);
                doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
                IAgent agent = mock(IAgent.class);
                IConversation conversation = mock(IConversation.class);
                doReturn(agent).when(agentFactory).getAgent(ENV, AGENT_ID, AGENT_VERSION);
                doReturn(conversation).when(agent).continueConversation(any(IConversationMemory.class), any(), any());
                var seen = new AtomicReference<CallerIdentity[]>();
                doAnswer(inv -> {
                    seen.set(new CallerIdentity[]{callerIdentityContext.current(), callerIdentityContext.approver(),
                            callerIdentityContext.callAsApprover(callerIdentityContext::current)});
                    return null;
                }).when(conversation).resume(any());
                var outerApprover = new CallerIdentity("approver-token", decider, "https://eddi.example:443");
                @SuppressWarnings("unchecked")
                ArgumentCaptor<Callable<Void>> callableCaptor = ArgumentCaptor.forClass(Callable.class);
                HitlDecision decision = new HitlDecision();
                decision.setVerdict(HitlVerdict.APPROVED);

                try {
                    callerIdentityContext.withIdentity(null, callerIdentityContext.withApprover(outerApprover, () -> {
                        callerIdentityContext.callAsApprover(() -> {
                            try {
                                conversationService.resumeConversation(CONVERSATION_ID, decision, null);
                            } catch (Exception e) {
                                throw new IllegalStateException(e);
                            }
                            return null;
                        });
                        return null;
                    })).call();
                    verify(conversationCoordinator, atLeastOnce()).submitInOrder(eq(CONVERSATION_ID), callableCaptor.capture());
                    callerIdentityContext.clear();
                    callableCaptor.getValue().call();
                } finally {
                    callerIdentityContext.clear();
                }

                assertArrayEquals(new CallerIdentity[]{null, null, null}, seen.get(), "decided by " + decider);
            }
        }

        @Test
        @DisplayName("a decision sent straight to a member's conversation of a withheld group carries no credentials, as owner or as approver")
        void resumeOfWithheldGroupMember_carriesNoCredentials() throws Exception {
            // The group engine resumes a member on its own, withheld thread. A decision
            // sent to the member's conversation itself arrives on a request thread that
            // knows nothing of the group, and the resumed turn is still that member's.
            CallerTokenChainPolicy policy = mock(CallerTokenChainPolicy.class);
            doReturn(true).when(policy).isActive();
            doAnswer(inv -> inv.getArgument(0)).when(policy).forNestedTurn(any());
            doReturn(false).when(policy).groupReleasesCallerTokens(eq("group-1"), anyCollection());
            conversationService.callerTokenChainPolicy = policy;
            // No leg of the discussion runs: it is established from the stored discussion.
            IGroupConversationStore discussions = mock(IGroupConversationStore.class);
            doReturn(storedDiscussion("gc-1", "group-1", GroupConversation.GroupConversationState.COMPLETED)).when(discussions).read("gc-1");
            conversationService.groupConversationStore = discussions;
            readersAreAskedOf(mock(TeamLibraryEnvironment.class));
            doReturn(true).when(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.AWAITING_HUMAN, ConversationState.IN_PROGRESS);

            for (String decider : List.of(USER_ID, "admin-approver")) {
                var snapshot = createResumeSnapshot();
                // As the stores hand it back: typed context entries (finishLoad).
                snapshot.getConversationSteps().getLast().getWorkflows().getLast().getLifecycleTasks().add(new ResultSnapshot("context:groupId",
                        new Context(Context.ContextType.string, "group-1"), null, new Date(), null, true));
                snapshot.getConversationSteps().getLast().getWorkflows().getLast().getLifecycleTasks()
                        .add(new ResultSnapshot("context:groupConversationId", new Context(Context.ContextType.string, "gc-1"), null,
                                new Date(), null, true));
                doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
                IAgent agent = mock(IAgent.class);
                IConversation conversation = mock(IConversation.class);
                doReturn(agent).when(agentFactory).getAgent(ENV, AGENT_ID, AGENT_VERSION);
                doReturn(conversation).when(agent).continueConversation(any(IConversationMemory.class), any(), any());
                var callerDuringResume = new AtomicReference<CallerIdentity>();
                var callerOfApprovedCall = new AtomicReference<CallerIdentity>();
                var dispatchedDuringResume = new AtomicReference<CallerIdentity>();
                var withheldDuringResume = new AtomicReference<Boolean>();
                doAnswer(inv -> {
                    callerDuringResume.set(callerIdentityContext.current());
                    callerOfApprovedCall.set(callerIdentityContext.callAsApprover(callerIdentityContext::current));
                    // What a turn or thread started from the resumed turn would carry.
                    dispatchedDuringResume.set(callerIdentityContext.callAsApprover(callerIdentityContext::captureOrCurrent));
                    withheldDuringResume.set(CallerIdentityContext.isCredentialsWithheld());
                    return null;
                }).when(conversation).resume(any());

                callerIdentityContext.bind(new CallerIdentity("decider-token", decider, "https://eddi.example:443"));
                @SuppressWarnings("unchecked")
                ArgumentCaptor<Callable<Void>> callableCaptor = ArgumentCaptor.forClass(Callable.class);
                HitlDecision decision = new HitlDecision();
                decision.setVerdict(HitlVerdict.APPROVED);
                try {
                    conversationService.resumeConversation(CONVERSATION_ID, decision, null);
                    verify(conversationCoordinator, atLeastOnce()).submitInOrder(eq(CONVERSATION_ID), callableCaptor.capture());
                    callerIdentityContext.clear();
                    callableCaptor.getValue().call();
                } finally {
                    callerIdentityContext.clear();
                }

                assertEquals(Boolean.TRUE, withheldDuringResume.get(), decider + ": the resumed turn runs withheld");
                assertFalse(CallerIdentityContext.isCredentialsWithheld(), "and the pooled thread is left as it was");
                for (CallerIdentity seen : new CallerIdentity[]{callerDuringResume.get(), callerOfApprovedCall.get(),
                        dispatchedDuringResume.get()}) {
                    if (seen != null) {
                        assertFalse(seen.hasToken(), decider + ": no binding of the resumed turn carries the token: " + seen);
                        assertTrue(seen.credentialsWithheld(), decider + ": and it says the credentials were withheld");
                        assertEquals(decider, seen.userId(), "the user id is kept");
                    }
                }
                // The owner is the turn's caller; anyone else only the approver of its calls.
                assertEquals(USER_ID.equals(decider), callerDuringResume.get() != null, decider);
                assertNotNull(callerOfApprovedCall.get(), decider);
            }

            // A group that releases changes nothing: the owner's resume runs as them.
            // It is asked about the stored discussion's roster, runtime joiners included.
            doReturn(true).when(policy).groupReleasesCallerTokens(eq("group-1"), anyCollection());
            assertFalse(conversationService.resumeRunsWithheld(memoryOfGroupMember("group-1", "gc-1")));
            verify(policy, atLeastOnce()).groupReleasesCallerTokens(eq("group-1"),
                    argThat(roster -> roster != null && roster.contains("joined-agent")));
            doReturn(false).when(policy).groupReleasesCallerTokens(eq("group-1"), anyCollection());
            assertTrue(conversationService.resumeRunsWithheld(memoryOfGroupMember("group-1", "gc-1")));
            // A conversation of its own is never judged by a group.
            assertFalse(conversationService.resumeRunsWithheld(new ConversationMemory(CONVERSATION_ID, AGENT_ID, AGENT_VERSION, USER_ID)));
            // And a group that cannot be judged withholds.
            doThrow(new IllegalStateException("store down")).when(policy).groupReleasesCallerTokens(eq("group-1"), anyCollection());
            assertTrue(conversationService.resumeRunsWithheld(memoryOfGroupMember("group-1", "gc-1")));
        }

        /**
         * The group would release whatever roster it is asked about, so every
         * withholding here comes from the discussion not being established: an empty
         * roster must never be assumed for a discussion that is not at hand.
         */
        @Test
        @DisplayName("only the group engine's own decision continues the member's turn of a discussion")
        void resumeCarriesTheDiscussionOnlyForTheGroupEngine() throws Exception {
            doReturn(true).when(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.AWAITING_HUMAN, ConversationState.IN_PROGRESS);
            IConversationService.ConversationResponseHandler engine = new IConversationService.DiscussionTurnHandler("gc-1", true) {
                @Override
                public void onComplete(SimpleConversationMemorySnapshot snapshot) {
                    // not looked at
                }
            };
            var handlers = new ArrayList<IConversationService.ConversationResponseHandler>();
            handlers.add(engine);
            handlers.add(null);
            handlers.add(snapshot -> {
            });
            var carried = new ArrayList<String>();
            for (var handler : handlers) {
                doReturn(createResumeSnapshot()).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
                IAgent agent = mock(IAgent.class);
                doReturn(agent).when(agentFactory).getAgent(ENV, AGENT_ID, AGENT_VERSION);
                doAnswer(inv -> {
                    IConversationMemory resumed = inv.getArgument(0);
                    assertEquals(resumed.getDiscussionTurnOf() != null, resumed.isCadenceTurn());
                    carried.add(resumed.getDiscussionTurnOf());
                    return mock(IConversation.class);
                }).when(agent).continueConversation(any(IConversationMemory.class), any(), any());
                HitlDecision decision = new HitlDecision();
                decision.setVerdict(HitlVerdict.REJECTED);
                decision.setDecidedBy("somebody");
                conversationService.resumeConversation(CONVERSATION_ID, decision, handler);
            }
            assertEquals(Arrays.asList("gc-1", null, null), carried);
        }

        @Test
        @DisplayName("a member's resume is withheld unless its discussion, and so who joined it, can be established")
        void resumeOfGroupMember_withheldUnlessTheDiscussionIsEstablished() throws Exception {
            CallerTokenChainPolicy policy = mock(CallerTokenChainPolicy.class);
            doReturn(true).when(policy).isActive();
            doReturn(true).when(policy).groupReleasesCallerTokens(anyString(), anyCollection());
            doReturn(true).when(policy).discussionReleasesCallerTokens(anyString(), any(), anyCollection());
            conversationService.callerTokenChainPolicy = policy;
            IGroupConversationStore discussions = mock(IGroupConversationStore.class);
            conversationService.groupConversationStore = discussions;
            conversationService.liveDiscussionRegistry = new LiveDiscussionRegistry();

            assertTrue(conversationService.resumeRunsWithheld(memoryOfGroupMember("group-1", null)), "the step names no discussion");
            assertTrue(conversationService.resumeRunsWithheld(memoryOfGroupMember("group-1", "gc-1")), "no such discussion is stored");

            doReturn(storedDiscussion("gc-1", "group-1", GroupConversation.GroupConversationState.COMPLETED)).when(discussions).read("gc-1");
            assertFalse(conversationService.resumeRunsWithheld(memoryOfGroupMember("group-1", "gc-1")), "established: the group decides");
            var startedWithheld = storedDiscussion("gc-1", "group-1", GroupConversation.GroupConversationState.COMPLETED);
            startedWithheld.setCredentialsWithheld(true);
            doReturn(startedWithheld).when(discussions).read("gc-1");
            assertTrue(conversationService.resumeRunsWithheld(memoryOfGroupMember("group-1", "gc-1")), "whatever the group is");

            doReturn(storedDiscussion("gc-1", "group-2", GroupConversation.GroupConversationState.COMPLETED)).when(discussions).read("gc-1");
            assertTrue(conversationService.resumeRunsWithheld(memoryOfGroupMember("group-1", "gc-1")), "a discussion of another group");

            var withoutThisMember = storedDiscussion("gc-1", "group-1", GroupConversation.GroupConversationState.COMPLETED);
            withoutThisMember.getMemberConversationIds().clear();
            doReturn(withoutThisMember).when(discussions).read("gc-1");
            assertTrue(conversationService.resumeRunsWithheld(memoryOfGroupMember("group-1", "gc-1")), "not one of its member conversations");

            doReturn(storedDiscussion("gc-1", "group-1", GroupConversation.GroupConversationState.IN_PROGRESS)).when(discussions).read("gc-1");
            assertTrue(conversationService.resumeRunsWithheld(memoryOfGroupMember("group-1", "gc-1")),
                    "a leg runs on another node: the stored roster may be behind the live one");

            doThrow(new IResourceStore.ResourceStoreException("down")).when(discussions).read("gc-1");
            assertTrue(conversationService.resumeRunsWithheld(memoryOfGroupMember("group-1", "gc-1")), "the discussion cannot be read");

            conversationService.groupConversationStore = null;
            assertTrue(conversationService.resumeRunsWithheld(memoryOfGroupMember("group-1", "gc-1")), "no store to establish it from");

            // The group was asked exactly once: for the one discussion that was
            // established.
            verify(policy, times(1)).groupReleasesCallerTokens(anyString(), anyCollection());
        }

        @Test
        @DisplayName("while a leg runs here, a member's resume is judged by the live discussion and the configuration that leg executes")
        void resumeOfGroupMember_judgedByTheLiveDiscussion() throws Exception {
            CallerTokenChainPolicy policy = mock(CallerTokenChainPolicy.class);
            doReturn(true).when(policy).isActive();
            // The group's current version alone would release.
            doReturn(true).when(policy).groupReleasesCallerTokens(anyString(), anyCollection());
            conversationService.callerTokenChainPolicy = policy;
            var governing = new AgentGroupConfiguration();
            GroupConversation live = storedDiscussion("gc-1", "group-1", GroupConversation.GroupConversationState.IN_PROGRESS);
            live.setGoverningConfig(governing);
            var registry = new LiveDiscussionRegistry();
            registry.register(live);
            conversationService.liveDiscussionRegistry = registry;

            assertTrue(conversationService.resumeRunsWithheld(memoryOfGroupMember("group-1", "gc-1")),
                    "the configuration the leg executes does not release");

            doReturn(true).when(policy).discussionReleasesCallerTokens(eq("group-1"), same(governing),
                    argThat(roster -> roster != null && roster.contains("joined-agent")));
            assertFalse(conversationService.resumeRunsWithheld(memoryOfGroupMember("group-1", "gc-1")));

            live.setGroupId("group-2");
            assertTrue(conversationService.resumeRunsWithheld(memoryOfGroupMember("group-1", "gc-1")), "the live discussion is another group's");
            live.setGroupId("group-1");
            assertFalse(conversationService.resumeRunsWithheld(memoryOfGroupMember("group-1", "gc-1")));
            // Last: the mark cannot be taken back.
            live.setCredentialsWithheld(true);
            assertTrue(conversationService.resumeRunsWithheld(memoryOfGroupMember("group-1", "gc-1")), "the live discussion runs withheld");
            verify(policy, never()).groupReleasesCallerTokens(anyString(), anyCollection());
        }

        /**
         * A resume waits in the conversation's queue before it runs. What the group
         * allows is decided again where the identities are bound, so a change that
         * lands in between still withholds.
         */
        @Test
        @DisplayName("the withholding is decided again where the identities are bound, after the resume was queued")
        void resumeOfGroupMember_decidedAgainWhenBound() throws Exception {
            CallerTokenChainPolicy policy = mock(CallerTokenChainPolicy.class);
            doReturn(true).when(policy).isActive();
            doAnswer(inv -> inv.getArgument(0)).when(policy).forNestedTurn(any());
            // When the resume is queued the group releases.
            doReturn(true).when(policy).groupReleasesCallerTokens(eq("group-1"), anyCollection());
            conversationService.callerTokenChainPolicy = policy;
            IGroupConversationStore discussions = mock(IGroupConversationStore.class);
            doReturn(storedDiscussion("gc-1", "group-1", GroupConversation.GroupConversationState.COMPLETED)).when(discussions).read("gc-1");
            conversationService.groupConversationStore = discussions;
            readersAreAskedOf(mock(TeamLibraryEnvironment.class));
            doReturn(true).when(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.AWAITING_HUMAN, ConversationState.IN_PROGRESS);

            var snapshot = createResumeSnapshot();
            snapshot.getConversationSteps().getLast().getWorkflows().getLast().getLifecycleTasks().add(new ResultSnapshot("context:groupId",
                    new Context(Context.ContextType.string, "group-1"), null, new Date(), null, true));
            snapshot.getConversationSteps().getLast().getWorkflows().getLast().getLifecycleTasks()
                    .add(new ResultSnapshot("context:groupConversationId", new Context(Context.ContextType.string, "gc-1"), null, new Date(),
                            null, true));
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            IAgent agent = mock(IAgent.class);
            IConversation conversation = mock(IConversation.class);
            doReturn(agent).when(agentFactory).getAgent(ENV, AGENT_ID, AGENT_VERSION);
            doReturn(conversation).when(agent).continueConversation(any(IConversationMemory.class), any(), any());
            var callerDuringResume = new AtomicReference<CallerIdentity>();
            var withheldDuringResume = new AtomicReference<Boolean>();
            doAnswer(inv -> {
                callerDuringResume.set(callerIdentityContext.current());
                withheldDuringResume.set(CallerIdentityContext.isCredentialsWithheld());
                return null;
            }).when(conversation).resume(any());

            callerIdentityContext.bind(new CallerIdentity("fixturefixturefixture", USER_ID, "https://eddi.example:443"));
            @SuppressWarnings("unchecked")
            ArgumentCaptor<Callable<Void>> callableCaptor = ArgumentCaptor.forClass(Callable.class);
            HitlDecision decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            try {
                conversationService.resumeConversation(CONVERSATION_ID, decision, null);
                verify(conversationCoordinator, atLeastOnce()).submitInOrder(eq(CONVERSATION_ID), callableCaptor.capture());
                callerIdentityContext.clear();
                // Between the queue and the turn, the group stops releasing.
                doReturn(false).when(policy).groupReleasesCallerTokens(eq("group-1"), anyCollection());
                callableCaptor.getValue().call();
            } finally {
                callerIdentityContext.clear();
            }

            assertEquals(Boolean.TRUE, withheldDuringResume.get(), "the resumed turn runs withheld");
            assertNotNull(callerDuringResume.get(), "the owner is still the turn's caller");
            assertFalse(callerDuringResume.get().hasToken(), "but carries no token: " + callerDuringResume.get());
            assertTrue(callerDuringResume.get().credentialsWithheld());
            assertFalse(CallerIdentityContext.isCredentialsWithheld(), "and the pooled thread is left as it was");
        }

        @Test
        @DisplayName("a turn that ran withheld is resumed withheld, whoever decides, and its step says so for what follows")
        void resumeOfAWithheldTurn_staysWithheld() throws Exception {
            CallerTokenChainPolicy policy = mock(CallerTokenChainPolicy.class);
            doReturn(true).when(policy).isActive();
            conversationService.callerTokenChainPolicy = policy;
            var marked = createResumeSnapshot();
            marked.getConversationSteps().getLast().getWorkflows().getLast().getLifecycleTasks()
                    .add(new ResultSnapshot(CallerTokenChainPolicy.STEP_CREDENTIALS_WITHHELD, true, null, new Date(), null, false));

            assertEquals(List.of(true, true), resumeAndObserve(marked), "nobody approved the agent that started the turn");
            // A record without the mark is judged as any other: this one runs as usual.
            assertEquals(List.of(false, false), resumeAndObserve(createResumeSnapshot()));
            // A resume from inside an agent nobody approved, decided without a caller.
            doReturn(true).when(policy).outerChainWithholds();
            assertEquals(List.of(true, true), resumeAndObserve(createResumeSnapshot()));
        }

        /**
         * Resumes without a caller: whether the turn ran withheld, and whether its step
         * is marked.
         */
        private List<Boolean> resumeAndObserve(ConversationMemorySnapshot paused) throws Exception {
            doReturn(true).when(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.AWAITING_HUMAN, ConversationState.IN_PROGRESS);
            doReturn(paused).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            IAgent agent = mock(IAgent.class);
            IConversation conversation = mock(IConversation.class);
            doReturn(agent).when(agentFactory).getAgent(ENV, AGENT_ID, AGENT_VERSION);
            var seen = new ArrayList<Boolean>();
            var memory = new AtomicReference<IConversationMemory>();
            doAnswer(inv -> {
                memory.set(inv.getArgument(0));
                return conversation;
            }).when(agent).continueConversation(any(IConversationMemory.class), any(), any());
            doAnswer(inv -> {
                seen.add(CallerIdentityContext.isCredentialsWithheld());
                seen.add(CallerTokenChainPolicy.ranWithheld(memory.get()));
                return null;
            }).when(conversation).resume(any());
            HitlDecision decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            decision.setDecidedBy("somebody-else");

            conversationService.resumeConversation(CONVERSATION_ID, decision, null);
            @SuppressWarnings("unchecked")
            ArgumentCaptor<Callable<Void>> queued = ArgumentCaptor.forClass(Callable.class);
            verify(conversationCoordinator, atLeastOnce()).submitInOrder(eq(CONVERSATION_ID), queued.capture());
            queued.getValue().call();
            return seen;
        }

        private IConversationMemory memoryOfGroupMember(String groupId, String discussionId) {
            var memory = new ConversationMemory(CONVERSATION_ID, AGENT_ID, AGENT_VERSION, USER_ID);
            memory.getCurrentStep().storeData(new Data<>("context:groupId", new Context(Context.ContextType.string, groupId)));
            if (discussionId != null) {
                memory.getCurrentStep()
                        .storeData(new Data<>("context:groupConversationId", new Context(Context.ContextType.string, discussionId)));
            }
            return memory;
        }

        /**
         * A discussion this conversation is a member of, joined at runtime by one more
         * agent.
         */
        private GroupConversation storedDiscussion(String id, String groupId, GroupConversation.GroupConversationState state) {
            var discussion = new GroupConversation();
            discussion.setId(id);
            discussion.setGroupId(groupId);
            discussion.setState(state);
            discussion.setMemberConversationIds(new HashMap<>(Map.of(AGENT_ID, CONVERSATION_ID)));
            discussion.setCreatedAgentIds(new ArrayList<>(List.of("joined-agent")));
            return discussion;
        }

        @Test
        @DisplayName("H4b: a decision naming an earlier pause is refused before the CAS")
        void staleDecision_refusedBeforeCas() throws Exception {
            var snapshot = createResumeSnapshot();
            snapshot.setHitlPausedAt(Instant.ofEpochMilli(2_000L));
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            HitlDecision decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            decision.setPauseId(HitlDecision.pauseIdOf(Instant.ofEpochMilli(1_000L)));

            assertThrows(IConversationService.PauseMismatchException.class,
                    () -> conversationService.resumeConversation(CONVERSATION_ID, decision, null));

            verify(conversationMemoryStore, never()).compareAndSetState(any(), any(), any());
            verify(conversationCoordinator, never()).submitInOrder(any(), any());
        }

        @Test
        @DisplayName("H4b: a decision on an already-resolved conversation gets the state conflict, not 'pause changed'")
        void pauseIdOnResolvedConversation_reportsStateConflict() throws Exception {
            // Approved already: state READY, the bookmark cleared. A second approver's
            // card still names the old pause — that is "already resolved", which the
            // CAS reports; comparing it with a pause that no longer exists would call
            // it "superseded" instead.
            var snapshot = createResumeSnapshot();
            snapshot.setConversationState(ConversationState.READY);
            snapshot.setHitlPausedAt(null);
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            doReturn(false).when(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.AWAITING_HUMAN, ConversationState.IN_PROGRESS);
            doReturn(ConversationState.READY).when(conversationMemoryStore).getConversationState(CONVERSATION_ID);
            HitlDecision decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            decision.setPauseId(HitlDecision.pauseIdOf(Instant.ofEpochMilli(1_000L)));

            var e = assertThrows(IllegalStateException.class,
                    () -> conversationService.resumeConversation(CONVERSATION_ID, decision, null));
            assertFalse(e instanceof IConversationService.PauseMismatchException,
                    "an already-resolved conversation must not be reported as a changed pause");
            assertTrue(e.getMessage().contains("READY"), "the conflict names the current state: " + e.getMessage());
            verify(conversationCoordinator, never()).submitInOrder(any(), any());
        }

        @Test
        @DisplayName("H4b: a pause that changes between the pre-check and the CAS is restored, not resumed")
        void pauseChangedAfterPreCheck_restoredNotResumed() throws Exception {
            doReturn(true).when(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.AWAITING_HUMAN, ConversationState.IN_PROGRESS);
            doReturn(true).when(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.IN_PROGRESS, ConversationState.AWAITING_HUMAN);
            var reviewed = createResumeSnapshot();
            reviewed.setHitlPausedAt(Instant.ofEpochMilli(1_000L));
            var repaused = createResumeSnapshot();
            repaused.setHitlPausedAt(Instant.ofEpochMilli(2_000L));
            doReturn(reviewed, repaused).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            HitlDecision decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            decision.setPauseId(HitlDecision.pauseIdOf(Instant.ofEpochMilli(1_000L)));

            assertThrows(IConversationService.PauseMismatchException.class,
                    () -> conversationService.resumeConversation(CONVERSATION_ID, decision, null));

            verify(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.IN_PROGRESS, ConversationState.AWAITING_HUMAN);
            verify(conversationCoordinator, never()).submitInOrder(any(), any());
        }

        @Test
        @DisplayName("H4b: a decision naming the current pause proceeds")
        void matchingPauseId_proceeds() throws Exception {
            doReturn(true).when(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.AWAITING_HUMAN, ConversationState.IN_PROGRESS);
            var snapshot = createResumeSnapshot();
            snapshot.setHitlPausedAt(Instant.ofEpochMilli(1_000L));
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            IAgent agent = mock(IAgent.class);
            doReturn(agent).when(agentFactory).getAgent(ENV, AGENT_ID, AGENT_VERSION);
            doReturn(mock(IConversation.class)).when(agent).continueConversation(any(IConversationMemory.class), any(), any());
            HitlDecision decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            decision.setPauseId(HitlDecision.pauseIdOf(Instant.ofEpochMilli(1_000L)));

            conversationService.resumeConversation(CONVERSATION_ID, decision, null);

            verify(conversationCoordinator).submitInOrder(eq(CONVERSATION_ID), any());
        }

        @Test
        @DisplayName("CAS succeeds and snapshot loaded → agent continues conversation")
        void approvedResume_agentContinuesConversation() throws Exception {
            doReturn(true).when(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.AWAITING_HUMAN, ConversationState.IN_PROGRESS);

            var snapshot = createResumeSnapshot();
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            IAgent agent = mock(IAgent.class);
            IConversation conversation = mock(IConversation.class);
            doReturn(agent).when(agentFactory).getAgent(ENV, AGENT_ID, AGENT_VERSION);
            doReturn(conversation).when(agent).continueConversation(any(IConversationMemory.class), any(), any());

            HitlDecision decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);

            TurnCostMeter turnCostMeter = mock(TurnCostMeter.class);
            conversationService.turnCostMeter = turnCostMeter;

            conversationService.resumeConversation(CONVERSATION_ID, decision, null);

            // Verify agent was retrieved with the correct environment, agentId, and version
            verify(agentFactory).getAgent(ENV, AGENT_ID, AGENT_VERSION);
            // Even without a client handler the resume gets a completion callback: it is
            // the settle point that charges what the resumed turn spent.
            ArgumentCaptor<IConversation.IConversationOutputRenderer> renderer = ArgumentCaptor
                    .forClass(IConversation.IConversationOutputRenderer.class);
            verify(agent).continueConversation(any(IConversationMemory.class), any(), renderer.capture());
            IConversationMemory settled = mock(IConversationMemory.class);
            renderer.getValue().renderOutput(settled);
            verify(turnCostMeter).meterSettledStep(settled);
        }
    }

    // =========================================================================
    // Owner binding: an owner's admission covers only the pause it was checked on
    // =========================================================================

    @Nested
    @DisplayName("resumeConversation — owner-bound decisions")
    class OwnerBoundDecisions {

        private void casSucceedsAndRestores() throws Exception {
            doReturn(true).when(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.AWAITING_HUMAN, ConversationState.IN_PROGRESS);
            doReturn(true).when(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.IN_PROGRESS, ConversationState.AWAITING_HUMAN);
        }

        private ConversationMemorySnapshot toolPause(Instant pausedAt, ToolApprovalsConfig.Deciders deciders) {
            var snapshot = createResumeSnapshot();
            snapshot.setHitlPausedAt(pausedAt);
            snapshot.setHitlPauseType("TOOL_CALL");
            var effective = new ToolApprovalsConfig();
            effective.setDeciders(deciders);
            var batch = new PendingToolCallBatch();
            batch.setEffectiveToolApprovals(effective);
            snapshot.setHitlPendingToolCalls(batch);
            return snapshot;
        }

        private void assertRefusedAndRestored(Class<? extends Exception> refusal, HitlDecision decision) throws Exception {
            assertThrows(refusal, () -> conversationService.resumeConversation(CONVERSATION_ID, decision, null));
            verify(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.IN_PROGRESS, ConversationState.AWAITING_HUMAN);
            verify(agentFactory, never()).getAgent(any(), anyString(), anyInt());
            verify(conversationCoordinator, never()).submitInOrder(any(), any());
        }

        @Test
        @DisplayName("an owner checked on one pause cannot settle a newer one: refused as a changed pause, the pause restored")
        void ownerBound_committedPauseDiffers_refusedAndRestored() throws Exception {
            casSucceedsAndRestores();
            doReturn(toolPause(Instant.ofEpochMilli(2_000L), ToolApprovalsConfig.Deciders.ROLE_ONLY))
                    .when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            HitlDecision decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            decision.bindOwnerCheck(HitlDecision.pauseIdOf(Instant.ofEpochMilli(1_000L)));

            assertRefusedAndRestored(IConversationService.PauseMismatchException.class, decision);
        }

        @Test
        @DisplayName("an owner checked while nothing was paused cannot settle the pause the CAS commits")
        void ownerBound_noPauseChecked_refusedAndRestored() throws Exception {
            casSucceedsAndRestores();
            var snapshot = createResumeSnapshot();
            snapshot.setHitlPausedAt(Instant.ofEpochMilli(2_000L));
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            HitlDecision decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            decision.bindOwnerCheck(HitlDecision.NO_PAUSE_CHECKED);

            assertRefusedAndRestored(IConversationService.PauseMismatchException.class, decision);
        }

        @Test
        @DisplayName("an owner-bound decision on a committed ROLE_ONLY tool pause is refused (403), the pause restored")
        void ownerBound_roleOnlyCommittedPause_forbiddenAndRestored() throws Exception {
            casSucceedsAndRestores();
            var pausedAt = Instant.ofEpochMilli(1_000L);
            doReturn(toolPause(pausedAt, ToolApprovalsConfig.Deciders.ROLE_ONLY))
                    .when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            HitlDecision decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            decision.bindOwnerCheck(HitlDecision.pauseIdOf(pausedAt));

            assertRefusedAndRestored(ForbiddenException.class, decision);
        }

        @Test
        @DisplayName("an owner-bound decision on the pause it was checked on proceeds")
        void ownerBound_samePause_proceeds() throws Exception {
            casSucceedsAndRestores();
            var pausedAt = Instant.ofEpochMilli(1_000L);
            doReturn(toolPause(pausedAt, ToolApprovalsConfig.Deciders.OWNER_OR_ROLE))
                    .when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            IAgent agent = mock(IAgent.class);
            doReturn(agent).when(agentFactory).getAgent(ENV, AGENT_ID, AGENT_VERSION);
            doReturn(mock(IConversation.class)).when(agent).continueConversation(any(IConversationMemory.class), any(), any());
            HitlDecision decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            decision.bindOwnerCheck(HitlDecision.pauseIdOf(pausedAt));

            conversationService.resumeConversation(CONVERSATION_ID, decision, null);

            verify(conversationCoordinator).submitInOrder(eq(CONVERSATION_ID), any());
        }

        @Test
        @DisplayName("an unbound decision (admin, approver, timeout) settles a ROLE_ONLY pause as before")
        void unbound_roleOnlyPause_proceeds() throws Exception {
            casSucceedsAndRestores();
            doReturn(toolPause(Instant.ofEpochMilli(2_000L), ToolApprovalsConfig.Deciders.ROLE_ONLY))
                    .when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            IAgent agent = mock(IAgent.class);
            doReturn(agent).when(agentFactory).getAgent(ENV, AGENT_ID, AGENT_VERSION);
            doReturn(mock(IConversation.class)).when(agent).continueConversation(any(IConversationMemory.class), any(), any());
            HitlDecision decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);

            conversationService.resumeConversation(CONVERSATION_ID, decision, null);

            verify(conversationCoordinator).submitInOrder(eq(CONVERSATION_ID), any());
            verify(conversationMemoryStore, never()).compareAndSetState(
                    CONVERSATION_ID, ConversationState.IN_PROGRESS, ConversationState.AWAITING_HUMAN);
        }
    }

    // =========================================================================
    // REJECTED resume: lifecycle not re-executed, state ends READY
    // =========================================================================

    @Nested
    @DisplayName("resumeConversation — REJECTED verdict")
    class RejectedResume {

        @Test
        @DisplayName("REJECTED verdict → conversation.resume() called with REJECTED, lifecycle not re-executed")
        void rejectedResume_lifecycleNotReExecuted() throws Exception {
            doReturn(true).when(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.AWAITING_HUMAN, ConversationState.IN_PROGRESS);

            var snapshot = createResumeSnapshot();
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            IAgent agent = mock(IAgent.class);
            IConversation conversation = mock(IConversation.class);
            doReturn(agent).when(agentFactory).getAgent(ENV, AGENT_ID, AGENT_VERSION);
            doReturn(conversation).when(agent).continueConversation(any(IConversationMemory.class), any(), any());

            @SuppressWarnings("unchecked")
            ArgumentCaptor<Callable<Void>> callableCaptor = ArgumentCaptor.forClass(Callable.class);

            HitlDecision decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.REJECTED);
            decision.setNote("Too risky");

            // Act
            conversationService.resumeConversation(CONVERSATION_ID, decision, null);
            verify(conversationCoordinator).submitInOrder(eq(CONVERSATION_ID), callableCaptor.capture());
            callableCaptor.getValue().call();

            // Assert: resume was called with REJECTED verdict (Conversation.resume handles
            // the short-circuit)
            verify(conversation).resume(eq(decision));
        }
    }

    // =========================================================================
    // Double resume (CAS failure)
    // =========================================================================

    @Nested
    @DisplayName("resumeConversation — double resume (CAS)")
    class DoubleResume {

        @Test
        @DisplayName("first resume succeeds, second resume throws ResourceStoreException (CAS fails)")
        void doubleResume_secondFails() throws Exception {
            // First call: CAS succeeds
            doReturn(true)
                    .doReturn(false) // Second call: CAS fails
                    .when(conversationMemoryStore).compareAndSetState(
                            CONVERSATION_ID, ConversationState.AWAITING_HUMAN, ConversationState.IN_PROGRESS);

            var snapshot = createResumeSnapshot();
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            IAgent agent = mock(IAgent.class);
            IConversation conversation = mock(IConversation.class);
            doReturn(agent).when(agentFactory).getAgent(ENV, AGENT_ID, AGENT_VERSION);
            doReturn(conversation).when(agent).continueConversation(any(IConversationMemory.class), any(), any());

            HitlDecision decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);

            // First resume succeeds
            assertDoesNotThrow(() -> conversationService.resumeConversation(CONVERSATION_ID, decision, null));

            // Second resume throws because CAS returns false — a wrong-state
            // conflict is IllegalStateException (409), not a store failure (500)
            IllegalStateException exception = assertThrows(IllegalStateException.class,
                    () -> conversationService.resumeConversation(CONVERSATION_ID, decision, null));
            assertTrue(exception.getMessage().contains("not in AWAITING_HUMAN state"),
                    "Exception should mention state mismatch, got: " + exception.getMessage());
        }
    }

    // =========================================================================
    // M1: timeout schedule creation
    // =========================================================================

    @Nested
    @DisplayName("re-pause timeout scheduling (M1) — through the real resume path")
    class TimeoutSchedule {

        /**
         * Drives a full resume where the resumed turn RE-PAUSES, then asserts the
         * schedule behavior. Exercises populateHitlTimeoutBookmark (pinned-version
         * config read) + scheduleHitlTimeout (bookmark-driven) via the onComplete
         * persistence path — no reflection into privates.
         */
        private void resumeWithRePause(AgentConfiguration.HitlConfig hitlConfig) throws Exception {
            doReturn(true).when(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.AWAITING_HUMAN, ConversationState.IN_PROGRESS);

            var snapshot = createResumeSnapshot();
            snapshot.setConversationState(ConversationState.IN_PROGRESS);
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            var agentConfig = new AgentConfiguration();
            agentConfig.setHitlConfig(hitlConfig);
            // pinned-version read: the conversation is pinned to AGENT_VERSION
            doReturn(agentConfig).when(agentStore).read(AGENT_ID, AGENT_VERSION);

            IAgent agent = mock(IAgent.class);
            IConversation conversation = mock(IConversation.class);
            doReturn(agent).when(agentFactory).getAgent(ENV, AGENT_ID, AGENT_VERSION);
            var memoryRef = new AtomicReference<IConversationMemory>();
            doAnswer(inv -> {
                memoryRef.set(inv.getArgument(0));
                return conversation;
            }).when(agent).continueConversation(any(IConversationMemory.class), any(), any());
            // the resumed turn re-pauses: Conversation.resume leaves the memory
            // in AWAITING_HUMAN with a fresh bookmark
            doAnswer(inv -> {
                var memory = memoryRef.get();
                memory.setConversationState(ConversationState.AWAITING_HUMAN);
                memory.setHitlPausedWorkflowId("workflow-1");
                memory.setHitlPausedAbsoluteTaskIndex(4);
                memory.setHitlPausedAt(Instant.now());
                memory.setHitlPauseReason("PAUSE_CONVERSATION action");
                return null;
            }).when(conversation).resume(any(HitlDecision.class));

            HitlDecision decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            conversationService.resumeConversation(CONVERSATION_ID, decision, null);

            @SuppressWarnings("unchecked")
            ArgumentCaptor<Callable<Void>> callableCaptor = ArgumentCaptor.forClass(Callable.class);
            verify(conversationCoordinator).submitInOrder(eq(CONVERSATION_ID), callableCaptor.capture());
            callableCaptor.getValue().call();
        }

        /** A resume whose turn ends the conversation (STOP_CONVERSATION). */
        private StandaloneDynamicAgents resumeThatEnds(boolean writeLands) throws Exception {
            StandaloneDynamicAgents standalone = mock(StandaloneDynamicAgents.class);
            @SuppressWarnings("unchecked")
            Instance<StandaloneDynamicAgents> instance = mock(Instance.class);
            when(instance.isResolvable()).thenReturn(true);
            when(instance.get()).thenReturn(standalone);
            conversationService.standaloneDynamicAgents = instance;
            doReturn(true).when(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.AWAITING_HUMAN, ConversationState.IN_PROGRESS);
            lenient().when(conversationMemoryStore.storeConversationMemorySnapshotIfState(any(), any())).thenReturn(writeLands);
            var snapshot = createResumeSnapshot();
            snapshot.setConversationState(ConversationState.IN_PROGRESS);
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            IAgent agent = mock(IAgent.class);
            IConversation conversation = mock(IConversation.class);
            doReturn(agent).when(agentFactory).getAgent(ENV, AGENT_ID, AGENT_VERSION);
            var memoryRef = new AtomicReference<IConversationMemory>();
            doAnswer(inv -> {
                memoryRef.set(inv.getArgument(0));
                return conversation;
            }).when(agent).continueConversation(any(IConversationMemory.class), any(), any());
            doAnswer(inv -> {
                memoryRef.get().setConversationState(ConversationState.ENDED);
                return null;
            }).when(conversation).resume(any(HitlDecision.class));

            HitlDecision decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            conversationService.resumeConversation(CONVERSATION_ID, decision, null);
            @SuppressWarnings("unchecked")
            ArgumentCaptor<Callable<Void>> callableCaptor = ArgumentCaptor.forClass(Callable.class);
            verify(conversationCoordinator).submitInOrder(eq(CONVERSATION_ID), callableCaptor.capture());
            callableCaptor.getValue().call();
            return standalone;
        }

        @Test
        @DisplayName("a resumed turn that ends the conversation tears down its standalone sub-agents once ENDED is stored")
        void committedEndingResumeTearsDownSubAgents() throws Exception {
            StandaloneDynamicAgents standalone = resumeThatEnds(true);

            verify(standalone).cleanup(eq(CONVERSATION_ID), any(IConversationMemory.class));
            verify(standalone).cleanup(CONVERSATION_ID);
        }

        @Test
        @DisplayName("a resumed end whose write is refused (a concurrent writer won) tears nothing down")
        void refusedEndingResumeTearsNothingDown() throws Exception {
            StandaloneDynamicAgents standalone = resumeThatEnds(false);

            verify(standalone, never()).cleanup(anyString(), any(IConversationMemory.class));
            verify(standalone, never()).cleanup(anyString());
        }

        @Test
        @DisplayName("re-pause with finite policy → schedule created with bookmark-driven metadata")
        void rePauseCreatesScheduleWithMetadata() throws Exception {
            var hitlConfig = new AgentConfiguration.HitlConfig();
            hitlConfig.setApprovalTimeout("PT30S");
            hitlConfig.setTimeoutPolicy(HitlTimeoutPolicy.AUTO_REJECT);

            resumeWithRePause(hitlConfig);

            ArgumentCaptor<ScheduleConfiguration> scheduleCaptor = ArgumentCaptor.forClass(ScheduleConfiguration.class);
            verify(scheduleStore).createSchedule(scheduleCaptor.capture());

            ScheduleConfiguration schedule = scheduleCaptor.getValue();
            assertEquals("hitl-timeout-" + CONVERSATION_ID, schedule.getName());
            assertEquals(AGENT_ID, schedule.getAgentId());
            assertTrue(schedule.isEnabled());
            assertNotNull(schedule.getOneTimeAt());
            assertNotNull(schedule.getNextFire());
            assertNotNull(schedule.getCreatedAt());

            Map<String, Object> metadata = schedule.getMetadata();
            assertNotNull(metadata);
            assertEquals("hitl_timeout", metadata.get("hitlType"));
            assertEquals("AUTO_REJECT", metadata.get("policy"));
            assertEquals("regular", metadata.get("surface"));
            assertEquals(CONVERSATION_ID, metadata.get("conversationId"));

            // and the re-paused memory was persisted with the policy bookmark, via the
            // state-guarded store
            verify(conversationMemoryStore, atLeastOnce()).storeConversationMemorySnapshotIfState(any(), eq(ConversationState.IN_PROGRESS));
        }

        @Test
        @DisplayName("re-pause with WAIT_INDEFINITELY policy → no schedule created")
        void waitIndefinitely_noScheduleCreated() throws Exception {
            var hitlConfig = new AgentConfiguration.HitlConfig();
            hitlConfig.setApprovalTimeout("PT30S");
            hitlConfig.setTimeoutPolicy(HitlTimeoutPolicy.WAIT_INDEFINITELY);

            resumeWithRePause(hitlConfig);

            verify(scheduleStore, never()).createSchedule(any());
        }

        @Test
        @DisplayName("re-pause with finite policy but null approvalTimeout → no schedule created")
        void nullTimeout_noScheduleCreated() throws Exception {
            var hitlConfig = new AgentConfiguration.HitlConfig();
            // approvalTimeout is null by default
            hitlConfig.setTimeoutPolicy(HitlTimeoutPolicy.AUTO_REJECT);

            resumeWithRePause(hitlConfig);

            verify(scheduleStore, never()).createSchedule(any());
        }

        @Test
        @DisplayName("re-pause with no hitlConfig at all → no schedule created")
        void nullHitlConfig_noScheduleCreated() throws Exception {
            resumeWithRePause(null);

            verify(scheduleStore, never()).createSchedule(any());
        }

        @Test
        @DisplayName("resume deletes the pending timeout schedule by name before executing (MAJOR-3)")
        void resumeDeletesTimeoutScheduleByName() throws Exception {
            doReturn(true).when(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.AWAITING_HUMAN, ConversationState.IN_PROGRESS);
            var snapshot = createResumeSnapshot();
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            IAgent agent = mock(IAgent.class);
            IConversation conversation = mock(IConversation.class);
            doReturn(agent).when(agentFactory).getAgent(ENV, AGENT_ID, AGENT_VERSION);
            doReturn(conversation).when(agent).continueConversation(any(IConversationMemory.class), any(), any());

            HitlDecision decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);

            conversationService.resumeConversation(CONVERSATION_ID, decision, null);

            // The stale one-shot fire must be disarmed so it cannot auto-decide a
            // conversation a human already resumed; deleted by the conversation-scoped
            // schedule name.
            verify(scheduleStore).deleteSchedulesByName("hitl-timeout-" + CONVERSATION_ID);
        }
    }

    // =========================================================================
    // Bookmark mismatch: pausedWorkflowId no longer exists
    // =========================================================================

    @Nested
    @DisplayName("resumeConversation — bookmark mismatch")
    class BookmarkMismatch {

        @Test
        @DisplayName("resume when pausedWorkflowId does not exist → LifecycleException via conversation.resume()")
        void bookmarkMismatch_lifecycleException() throws Exception {
            doReturn(true).when(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.AWAITING_HUMAN, ConversationState.IN_PROGRESS);

            // Snapshot with a pausedWorkflowId that will not be found
            var snapshot = createResumeSnapshot();
            snapshot.setHitlPausedWorkflowId("nonexistent-workflow");
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            IAgent agent = mock(IAgent.class);
            IConversation conversation = mock(IConversation.class);
            doReturn(agent).when(agentFactory).getAgent(ENV, AGENT_ID, AGENT_VERSION);
            doReturn(conversation).when(agent).continueConversation(any(IConversationMemory.class), any(), any());

            // Simulate that Conversation.resume() throws LifecycleException when workflow
            // is not found
            doThrow(new LifecycleException("Paused workflow 'nonexistent-workflow' no longer exists (config drift)"))
                    .when(conversation).resume(any(HitlDecision.class));

            @SuppressWarnings("unchecked")
            ArgumentCaptor<Callable<Void>> callableCaptor = ArgumentCaptor.forClass(Callable.class);

            HitlDecision decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);

            // Act
            conversationService.resumeConversation(CONVERSATION_ID, decision, null);
            verify(conversationCoordinator).submitInOrder(eq(CONVERSATION_ID), callableCaptor.capture());

            // Execute the callable — the LifecycleException is caught inside the callable
            // and sets memory state to ERROR
            callableCaptor.getValue().call();

            // Assert: conversation.resume() was attempted
            verify(conversation).resume(eq(decision));

            // Assert: memory was stored (onComplete persists the ERROR outcome via the
            // state-guarded store)
            verify(conversationMemoryStore).storeConversationMemorySnapshotIfState(any(), eq(ConversationState.IN_PROGRESS));
        }
    }

    // =========================================================================
    // Edge cases
    // =========================================================================

    @Nested
    @DisplayName("resumeConversation — edge cases")
    class EdgeCases {

        @Test
        @DisplayName("snapshot not found → ResourceNotFoundException")
        void snapshotNotFound_throwsResourceNotFoundException() throws Exception {
            doReturn(true).when(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.AWAITING_HUMAN, ConversationState.IN_PROGRESS);
            doReturn(null).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            HitlDecision decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);

            assertThrows(ResourceNotFoundException.class,
                    () -> conversationService.resumeConversation(CONVERSATION_ID, decision, null));
        }

        @Test
        @DisplayName("agent not deployed → IllegalStateException (409) and the pause is RESTORED (not ERROR)")
        void agentNotDeployed_throwsResourceStoreException() throws Exception {
            doReturn(true).when(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.AWAITING_HUMAN, ConversationState.IN_PROGRESS);
            doReturn(true).when(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.IN_PROGRESS, ConversationState.AWAITING_HUMAN);

            var snapshot = createResumeSnapshot();
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            // Agent not found
            doReturn(null).when(agentFactory).getAgent(ENV, AGENT_ID, AGENT_VERSION);

            HitlDecision decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);

            IllegalStateException exception = assertThrows(IllegalStateException.class,
                    () -> conversationService.resumeConversation(CONVERSATION_ID, decision, null));
            assertTrue(exception.getMessage().contains("Agent not deployed"),
                    "Exception should mention agent not deployed, got: " + exception.getMessage());

            // #7: the pending approval must survive — pause restored via CAS,
            // never destroyed with ERROR
            verify(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.IN_PROGRESS, ConversationState.AWAITING_HUMAN);
            verify(conversationMemoryStore, never()).setConversationState(CONVERSATION_ID, ConversationState.ERROR);
            // undeployed agent must NOT re-arm the timeout schedule (would loop
            // timeout→restore→re-arm forever against a missing agent)
            verify(scheduleStore, never()).createSchedule(any());
        }

        @Test
        @DisplayName("Task 14/3: agent not deployed with a PENDING TOOL_CALL pause → same 409 + pause "
                + "RESTORED — the undeployed-agent path never inspects pauseType")
        void agentNotDeployed_toolCallPause_restoresPauseIdentically() throws Exception {
            doReturn(true).when(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.AWAITING_HUMAN, ConversationState.IN_PROGRESS);
            doReturn(true).when(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.IN_PROGRESS, ConversationState.AWAITING_HUMAN);

            var snapshot = createResumeSnapshot();
            snapshot.setHitlPauseType("TOOL_CALL");
            var batch = new PendingToolCallBatch();
            batch.setPauseEpoch("epoch-undeploy-1");
            var call = new PendingToolCallBatch.PendingToolCall();
            call.setCallId("call-1");
            call.setToolName("chargeCard");
            call.setSource("mcp");
            call.setArgumentsRaw("{}");
            batch.setCalls(List.of(call));
            snapshot.setHitlPendingToolCalls(batch);
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            // Agent not found — mirrors an undeploy having happened while paused.
            doReturn(null).when(agentFactory).getAgent(ENV, AGENT_ID, AGENT_VERSION);

            HitlDecision decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);

            IllegalStateException exception = assertThrows(IllegalStateException.class,
                    () -> conversationService.resumeConversation(CONVERSATION_ID, decision, null));
            assertTrue(exception.getMessage().contains("Agent not deployed"),
                    "Exception should mention agent not deployed, got: " + exception.getMessage());

            // Same restore-not-destroy guarantee as the RULE-pause variant above: the
            // pending tool-call batch is still in the snapshot (never loaded via a
            // pauseType-specific branch), so a later redeploy + retry can still
            // re-approve the exact same batch.
            verify(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.IN_PROGRESS, ConversationState.AWAITING_HUMAN);
            verify(conversationMemoryStore, never()).setConversationState(CONVERSATION_ID, ConversationState.ERROR);
            verify(conversationMemoryStore, never()).clearHitlBookmark(anyString());
            verify(scheduleStore, never()).createSchedule(any());
        }

        @Test
        @DisplayName("unexpected RuntimeException from continueConversation → pause RESTORED, wrapped as ResourceStoreException (not stuck IN_PROGRESS)")
        void continueConversationThrowsRuntimeException_restoresPause() throws Exception {
            doReturn(true).when(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.AWAITING_HUMAN, ConversationState.IN_PROGRESS);
            doReturn(true).when(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.IN_PROGRESS, ConversationState.AWAITING_HUMAN);

            var snapshot = createResumeSnapshot();
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            IAgent agent = mock(IAgent.class);
            doReturn(agent).when(agentFactory).getAgent(ENV, AGENT_ID, AGENT_VERSION);
            // An unexpected unchecked failure in the window between the CAS and
            // submitInOrder — must not escape raw or leave the conversation stuck.
            doThrow(new RuntimeException("boom from continueConversation"))
                    .when(agent).continueConversation(any(IConversationMemory.class), any(), any());

            HitlDecision decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);

            // Wrapped as a store failure (500), not leaked as a raw RuntimeException.
            assertThrows(ResourceStoreException.class,
                    () -> conversationService.resumeConversation(CONVERSATION_ID, decision, null));

            // The pending approval survives: pause restored via CAS, never ERROR, and
            // the resume was never submitted (the failure happened before submit).
            verify(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.IN_PROGRESS, ConversationState.AWAITING_HUMAN);
            verify(conversationMemoryStore, never()).setConversationState(CONVERSATION_ID, ConversationState.ERROR);
            verify(conversationCoordinator, never()).submitInOrder(eq(CONVERSATION_ID), any());
        }

        @Test
        @DisplayName("concurrent end/cancel wins the CAS-store → resume outcome discarded (no re-arm, no clobber)")
        void concurrentTerminalWrite_resumeOutcomeDiscarded() throws Exception {
            doReturn(true).when(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.AWAITING_HUMAN, ConversationState.IN_PROGRESS);
            var snapshot = createResumeSnapshot();
            snapshot.setConversationState(ConversationState.IN_PROGRESS);
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            var agentConfig = new AgentConfiguration();
            var hitlConfig = new AgentConfiguration.HitlConfig();
            hitlConfig.setApprovalTimeout("PT30S");
            hitlConfig.setTimeoutPolicy(HitlTimeoutPolicy.AUTO_REJECT);
            agentConfig.setHitlConfig(hitlConfig);
            doReturn(agentConfig).when(agentStore).read(AGENT_ID, AGENT_VERSION);

            IAgent agent = mock(IAgent.class);
            IConversation conversation = mock(IConversation.class);
            doReturn(agent).when(agentFactory).getAgent(ENV, AGENT_ID, AGENT_VERSION);
            var memoryRef = new AtomicReference<IConversationMemory>();
            doAnswer(inv -> {
                memoryRef.set(inv.getArgument(0));
                return conversation;
            }).when(agent).continueConversation(any(IConversationMemory.class), any(), any());
            // the resumed turn re-pauses — would normally re-arm a timeout schedule
            doAnswer(inv -> {
                var memory = memoryRef.get();
                memory.setConversationState(ConversationState.AWAITING_HUMAN);
                memory.setHitlPausedWorkflowId("workflow-1");
                memory.setHitlPausedAbsoluteTaskIndex(4);
                memory.setHitlPausedAt(Instant.now());
                memory.setHitlPauseReason("PAUSE_CONVERSATION action");
                return null;
            }).when(conversation).resume(any(HitlDecision.class));

            // A concurrent end/cancel moved the conversation off IN_PROGRESS between
            // the up-front cancelled check and the persist: the atomic CAS-store is
            // rejected, so the resumed outcome must be discarded wholesale.
            doReturn(false).when(conversationMemoryStore)
                    .storeConversationMemorySnapshotIfState(any(), eq(ConversationState.IN_PROGRESS));

            HitlDecision decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            conversationService.resumeConversation(CONVERSATION_ID, decision, null);

            @SuppressWarnings("unchecked")
            ArgumentCaptor<Callable<Void>> callableCaptor = ArgumentCaptor.forClass(Callable.class);
            verify(conversationCoordinator).submitInOrder(eq(CONVERSATION_ID), callableCaptor.capture());
            callableCaptor.getValue().call();

            // No re-arm (that would resurrect a conversation the terminal writer just
            // ended) and the unconditional full store is never used on the resume path.
            verify(scheduleStore, never()).createSchedule(any());
            verify(conversationMemoryStore, never()).storeConversationMemorySnapshot(any());
        }
    }

    /** A mock answers that nobody but the starter reads the discussion. */
    private void readersAreAskedOf(TeamLibraryEnvironment roster) {
        @SuppressWarnings("unchecked")
        Instance<TeamLibraryEnvironment> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(true);
        when(instance.get()).thenReturn(roster);
        conversationService.teamLibraryEnvironment = instance;
    }

    // =========================================================================
    // A paused turn of a discussion member whose readers changed while it waited
    // =========================================================================

    @Nested
    @DisplayName("resumeConversation — a member's paused turn, asked again who reads the discussion")
    class MemberTurnReaders {

        private final IConversation conversation = mock(IConversation.class);
        private final TeamLibraryEnvironment roster = mock(TeamLibraryEnvironment.class);

        @BeforeEach
        void aMembersPausedTurn() throws Exception {
            doReturn(true).when(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.AWAITING_HUMAN, ConversationState.IN_PROGRESS);
            doAnswer(inv -> ranForTheStarter()).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            IAgent agent = mock(IAgent.class);
            doReturn(agent).when(agentFactory).getAgent(ENV, AGENT_ID, AGENT_VERSION);
            doReturn(conversation).when(agent).continueConversation(any(IConversationMemory.class), any(), any());
            readersAreAskedOf(roster);
        }

        private ConversationMemorySnapshot ranForTheStarter() {
            var snapshot = createResumeSnapshot();
            snapshot.setConversationState(ConversationState.IN_PROGRESS);
            var data = snapshot.getConversationSteps().getFirst().getWorkflows().getFirst().getLifecycleTasks();
            data.add(
                    new ResultSnapshot("context:groupConversationId", new Context(Context.ContextType.string, "gc-1"), null, new Date(), null, true));
            data.add(new ResultSnapshot("discussion:sharedWithOtherHumans", false, null, new Date(), null, false));
            data.add(new ResultSnapshot("discussion:ranForStarterAlone", true, null, new Date(), null, false));
            return snapshot;
        }

        private void resumeAndRun(HitlVerdict verdict, String decidedBy, IConversationService.ConversationResponseHandler handler)
                throws Exception {
            HitlDecision decision = new HitlDecision();
            decision.setVerdict(verdict);
            decision.setDecidedBy(decidedBy);
            conversationService.resumeConversation(CONVERSATION_ID, decision, handler);
            @SuppressWarnings("unchecked")
            ArgumentCaptor<Callable<Void>> submitted = ArgumentCaptor.forClass(Callable.class);
            verify(conversationCoordinator).submitInOrder(eq(CONVERSATION_ID), submitted.capture());
            submitted.getValue().call();
        }

        private void assertEndedWithoutRunning() throws Exception {
            verify(conversation, never()).resume(any());
            // The pause has ended, and nothing of the turn is stored.
            verify(conversationMemoryStore).compareAndSetState(CONVERSATION_ID, ConversationState.IN_PROGRESS,
                    ConversationState.EXECUTION_INTERRUPTED);
            verify(conversationMemoryStore, never()).storeConversationMemorySnapshotIfState(any(), any());
        }

        @Test
        @DisplayName("somebody joined, a person decides: the turn does not go on and the answer says why, without the conversation")
        void decidedByAPerson() throws Exception {
            when(roster.isShared("gc-1")).thenReturn(true);
            var handler = mock(IConversationService.ConversationResponseHandler.class);

            resumeAndRun(HitlVerdict.APPROVED, "reviewer-1", handler);

            assertEndedWithoutRunning();
            ArgumentCaptor<SimpleConversationMemorySnapshot> answer = ArgumentCaptor.forClass(SimpleConversationMemorySnapshot.class);
            verify(handler, timeout(2000)).onSkipped(answer.capture());
            assertEquals(TurnError.HISTORY_NOT_FOR_AUDIENCE, answer.getValue().getError().code());
            assertTrue(answer.getValue().getConversationOutputs() == null || answer.getValue().getConversationOutputs().isEmpty());
            verify(handler, never()).onComplete(any());
        }

        @Test
        @DisplayName("somebody joined, the timeout decides (nobody waits for an answer): the turn does not go on either")
        void decidedByTheTimeout() throws Exception {
            when(roster.isShared("gc-1")).thenReturn(true);

            resumeAndRun(HitlVerdict.APPROVED, "system:timeout", null);

            assertEndedWithoutRunning();
        }

        @Test
        @DisplayName("somebody joined between the decision and the start of the resumed turn")
        void joinedWhileTheResumeWasQueued() throws Exception {
            HitlDecision decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            conversationService.resumeConversation(CONVERSATION_ID, decision, null);
            when(roster.isShared("gc-1")).thenReturn(true);
            @SuppressWarnings("unchecked")
            ArgumentCaptor<Callable<Void>> submitted = ArgumentCaptor.forClass(Callable.class);
            verify(conversationCoordinator).submitInOrder(eq(CONVERSATION_ID), submitted.capture());
            submitted.getValue().call();

            assertEndedWithoutRunning();
        }

        /**
         * The stored state as the store keeps it, with a memory the conversation owes
         * its user. The first {@code refusals} attempts to end the resume fail.
         */
        private List<ConversationState> statesWhenMemoriesAreStored(int refusals) throws Exception {
            when(roster.isShared("gc-1")).thenReturn(true);
            var stored = new AtomicReference<>(ConversationState.IN_PROGRESS);
            doAnswer(inv -> {
                var snapshot = ranForTheStarter();
                snapshot.setConversationState(stored.get());
                snapshot.getPendingLongTermWrites().add("diet");
                return snapshot;
            }).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            var failures = new AtomicInteger(refusals);
            doAnswer(inv -> {
                if (failures.getAndDecrement() > 0) {
                    throw new ResourceStoreException("store down");
                }
                return stored.compareAndSet(ConversationState.IN_PROGRESS, ConversationState.EXECUTION_INTERRUPTED);
            }).when(conversationMemoryStore).compareAndSetState(CONVERSATION_ID, ConversationState.IN_PROGRESS,
                    ConversationState.EXECUTION_INTERRUPTED);
            List<ConversationState> states = new ArrayList<>();
            doAnswer(inv -> {
                states.add(stored.get());
                return false;
            }).when(conversation).storeOwedMemories();
            return states;
        }

        @Test
        @DisplayName("the memories the conversation owes are stored once its end is stored")
        void owedMemoriesAreStoredAfterTheEnd() throws Exception {
            var states = statesWhenMemoriesAreStored(0);

            resumeAndRun(HitlVerdict.APPROVED, "reviewer-1", null);

            assertEquals(List.of(ConversationState.EXECUTION_INTERRUPTED), states);
        }

        @Test
        @DisplayName("the end could not be stored: the owed memories are stored by the retry that stores it, once")
        void owedMemoriesAreStoredByTheRetry() throws Exception {
            var states = statesWhenMemoriesAreStored(2);
            var scheduler = mock(ScheduledExecutorService.class);
            doReturn(scheduler).when(runtime).getScheduledExecutorService();

            resumeAndRun(HitlVerdict.APPROVED, "reviewer-1", null);
            for (int retries = 0; retries < 5 && states.isEmpty(); retries++) {
                ArgumentCaptor<Runnable> retry = ArgumentCaptor.forClass(Runnable.class);
                verify(scheduler, atLeastOnce()).schedule(retry.capture(), anyLong(), any());
                retry.getValue().run();
            }

            assertEquals(List.of(ConversationState.EXECUTION_INTERRUPTED), states);
            verify(conversation, never()).resume(any());
        }

        @Test
        @DisplayName("nobody joined: resumed as before")
        void nobodyJoined() throws Exception {
            resumeAndRun(HitlVerdict.APPROVED, "reviewer-1", null);

            verify(conversation).resume(any());
        }
    }

    // =========================================================================
    // B3 shutdown gate + C10 dropped-resume rollback
    // =========================================================================

    @Nested
    @DisplayName("resumeConversation — shutdown gate and dropped submissions")
    class ShutdownAndDroppedSubmissions {

        private AtomicBoolean signalled;

        @BeforeEach
        void closeableGate() {
            IConversationCoordinator gateCoordinator = mock(IConversationCoordinator.class);
            lenient().when(gateCoordinator.getQueueDepths()).thenReturn(Map.of());
            signalled = new AtomicBoolean(false);
            conversationService.gracefulShutdownService = new GracefulShutdownService(gateCoordinator, 1, 0, 1L) {
                @Override
                public boolean isShuttingDown() {
                    return signalled.get();
                }
            };
        }

        private HitlDecision approve() {
            HitlDecision decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            decision.setDecidedBy("reviewer-shutdown");
            return decision;
        }

        /**
         * B3 — a resume enqueues a FULL turn through the very coordinator the shutdown
         * drain is waiting on, so one admitted during the drain both extends the drain
         * and can be SIGKILLed halfway. It must be refused, and refused BEFORE the
         * AWAITING_HUMAN-&gt;IN_PROGRESS CAS so the pause is not consumed and the
         * approval survives for another node.
         */
        @Test
        @DisplayName("B3: a resume is rejected once shutdown has been signalled, without consuming the pause")
        void resumeIsRejectedOnceShutdownHasBeenSignalled() throws Exception {
            signalled.set(true);

            assertThrows(RejectedExecutionException.class,
                    () -> conversationService.resumeConversation(CONVERSATION_ID, approve(), null));

            verify(conversationMemoryStore, never()).compareAndSetState(
                    CONVERSATION_ID, ConversationState.AWAITING_HUMAN, ConversationState.IN_PROGRESS);
            verify(conversationCoordinator, never()).submitInOrder(eq(CONVERSATION_ID), any());
        }

        /**
         * The gate must only bite while shutting down — with it open the resume
         * proceeds past it and reaches the normal CAS.
         */
        @Test
        @DisplayName("with the gate open the resume proceeds to the pause-consuming CAS")
        void resumeProceedsWhileTheGateIsOpen() throws Exception {
            doReturn(true).when(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.AWAITING_HUMAN, ConversationState.IN_PROGRESS);
            doReturn(createResumeSnapshot()).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            IAgent agent = mock(IAgent.class);
            doReturn(agent).when(agentFactory).getAgent(ENV, AGENT_ID, AGENT_VERSION);
            doReturn(mock(IConversation.class)).when(agent).continueConversation(any(IConversationMemory.class), any(), any());

            conversationService.resumeConversation(CONVERSATION_ID, approve(), null);

            verify(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.AWAITING_HUMAN, ConversationState.IN_PROGRESS);
            verify(conversationCoordinator).submitInOrder(eq(CONVERSATION_ID), any());
        }

        /**
         * C10 — the coordinator can DROP a queued resume (it could not hand it to the
         * runtime and, draining from a completion callback, has no caller to propagate
         * to). The pause's STATE was already consumed by the CAS, so without a rollback
         * the conversation is wedged IN_PROGRESS forever with nothing left to move it.
         */
        @Test
        @DisplayName("C10: a resume the coordinator dropped restores the pause instead of wedging it IN_PROGRESS")
        void aDroppedResumeRestoresThePause() throws Exception {
            doReturn(true).when(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.AWAITING_HUMAN, ConversationState.IN_PROGRESS);
            doReturn(createResumeSnapshot()).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            IAgent agent = mock(IAgent.class);
            doReturn(agent).when(agentFactory).getAgent(ENV, AGENT_ID, AGENT_VERSION);
            doReturn(mock(IConversation.class)).when(agent).continueConversation(any(IConversationMemory.class), any(), any());
            // The rollback CAS wins — the conversation goes back to AWAITING_HUMAN.
            doReturn(true).when(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.IN_PROGRESS, ConversationState.AWAITING_HUMAN);

            conversationService.resumeConversation(CONVERSATION_ID, approve(), null);

            @SuppressWarnings("unchecked")
            ArgumentCaptor<Callable<Void>> callableCaptor = ArgumentCaptor.forClass(Callable.class);
            verify(conversationCoordinator).submitInOrder(eq(CONVERSATION_ID), callableCaptor.capture());

            Callable<Void> queuedResume = callableCaptor.getValue();
            assertInstanceOf(IDiscardableTask.class, queuedResume,
                    "the coordinator must be able to tell a queued resume that it was dropped without running");

            ((IDiscardableTask) queuedResume).onDiscarded(new RejectedExecutionException("pool saturated"));

            verify(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.IN_PROGRESS, ConversationState.AWAITING_HUMAN);
            verify(conversationStateCache).put(CONVERSATION_ID, ConversationState.AWAITING_HUMAN);
        }
    }

    // =========================================================================
    // Schema version guard (Wave 0, F6)
    // =========================================================================

    @Nested
    @DisplayName("resumeConversation — schema version guard (F6)")
    class SchemaVersionGuard {

        @Test
        @DisplayName("a document newer than this code understands restores the pause and throws, instead of guessing at its shape")
        void resumeOnNewerSchemaVersion_restoresPauseAndThrows() throws Exception {
            doReturn(true).when(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.AWAITING_HUMAN, ConversationState.IN_PROGRESS);

            var snapshot = createResumeSnapshot();
            snapshot.setSchemaVersion(ConversationMemorySnapshot.CURRENT_SCHEMA_VERSION + 1);
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            HitlDecision decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            decision.setDecidedBy("reviewer-1");

            var ex = assertThrows(ResourceStoreException.class,
                    () -> conversationService.resumeConversation(CONVERSATION_ID, decision, null),
                    "a document written by a newer version must refuse resume rather than guess at its shape");
            assertTrue(ex.getMessage().contains("newer version"), () -> "unexpected message: " + ex.getMessage());

            // The pre-resume CAS already consumed the pause — the schema refusal must
            // roll it back, exactly like any other pre-conversion load failure on
            // this path (mirrors the RejectedExecutionException discard test above).
            verify(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.IN_PROGRESS, ConversationState.AWAITING_HUMAN);
        }
    }

    // =========================================================================
    // Secret context on resume: validated before the CAS
    // =========================================================================

    @Nested
    @DisplayName("resumeConversation — secret context on resume")
    class SecretContextOnResume {

        private static final String PLACEHOLDER = MemoryKeys.SECRET_CONTEXT_PLACEHOLDER;

        private ConversationMemorySnapshot pausedWithContext(String key, String storedValue, Boolean storedSecret)
                throws Exception {
            var snapshot = createResumeSnapshot();
            var stored = new Context(Context.ContextType.string, storedValue);
            stored.setSecret(storedSecret);
            snapshot.getConversationSteps().getFirst().getWorkflows().getFirst().getLifecycleTasks()
                    .add(new ResultSnapshot("context:" + key, stored, null, new Date(), null, false));
            doReturn(snapshot).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            return snapshot;
        }

        private HitlDecision decisionWith(String key, String value, Boolean secret) {
            var supplied = new Context(Context.ContextType.string, value);
            supplied.setSecret(secret);
            var decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            decision.setContext(Map.of(key, supplied));
            return decision;
        }

        private void assertRefusedWithoutConsumingThePause(HitlDecision decision) throws Exception {
            var e = assertThrows(IllegalArgumentException.class,
                    () -> conversationService.resumeConversation(CONVERSATION_ID, decision, null));
            assertFalse(e.getMessage().contains("tok-"), "the message must not echo a value");
            verify(conversationMemoryStore, never()).compareAndSetState(any(), any(), any());
            verify(conversationCoordinator, never()).submitInOrder(any(), any());
        }

        @Test
        @DisplayName("a non-secret entry is a 400 before the CAS")
        void nonSecretEntryRefused() throws Exception {
            pausedWithContext("userToken", PLACEHOLDER, true);
            assertRefusedWithoutConsumingThePause(decisionWith("userToken", "tok-1", null));
            assertRefusedWithoutConsumingThePause(decisionWith("userToken", "tok-1", false));
        }

        @Test
        @DisplayName("a key the paused turn never had is a 400 before the CAS")
        void unknownKeyRefused() throws Exception {
            pausedWithContext("userToken", PLACEHOLDER, true);
            assertRefusedWithoutConsumingThePause(decisionWith("somethingElse", "tok-1", true));
        }

        @Test
        @DisplayName("a key that was not secret in the paused turn is a 400 before the CAS")
        void keyThatWasNotSecretRefused() throws Exception {
            pausedWithContext("language", "en", null);
            assertRefusedWithoutConsumingThePause(decisionWith("language", "tok-1", true));
        }

        @Test
        @DisplayName("a non-secret entry that only carries the placeholder text was never a secret: a 400 before the CAS")
        void placeholderTextWithoutTheSecretFlagRefused() throws Exception {
            pausedWithContext("userToken", PLACEHOLDER, null);
            assertRefusedWithoutConsumingThePause(decisionWith("userToken", "tok-1", true));
            pausedWithContext("userToken", PLACEHOLDER, false);
            assertRefusedWithoutConsumingThePause(decisionWith("userToken", "tok-1", true));
        }

        @Test
        @DisplayName("a secret entry for a key that was secret in the paused turn proceeds")
        void validEntryProceeds() throws Exception {
            doReturn(true).when(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.AWAITING_HUMAN, ConversationState.IN_PROGRESS);
            pausedWithContext("userToken", PLACEHOLDER, true);
            IAgent agent = mock(IAgent.class);
            doReturn(agent).when(agentFactory).getAgent(ENV, AGENT_ID, AGENT_VERSION);
            doReturn(mock(IConversation.class)).when(agent).continueConversation(any(IConversationMemory.class), any(), any());

            conversationService.resumeConversation(CONVERSATION_ID, decisionWith("userToken", "tok-1", true), null);

            verify(conversationCoordinator).submitInOrder(eq(CONVERSATION_ID), any());
        }

        @Test
        @DisplayName("a resume without context is not affected")
        void noContextUnaffected() throws Exception {
            doReturn(true).when(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.AWAITING_HUMAN, ConversationState.IN_PROGRESS);
            doReturn(createResumeSnapshot()).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            IAgent agent = mock(IAgent.class);
            doReturn(agent).when(agentFactory).getAgent(ENV, AGENT_ID, AGENT_VERSION);
            doReturn(mock(IConversation.class)).when(agent).continueConversation(any(IConversationMemory.class), any(), any());
            HitlDecision decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);

            conversationService.resumeConversation(CONVERSATION_ID, decision, null);

            verify(conversationCoordinator).submitInOrder(eq(CONVERSATION_ID), any());
        }
    }

    // =========================================================================
    // Reply flags: the handler's snapshot is built the way say builds it
    // =========================================================================

    // =========================================================================
    // A waiting client is always answered: failure and drop paths
    // =========================================================================

    @Nested
    @DisplayName("resumeConversation — a client waiting for the reply is always answered")
    class ReplyDelivery {

        /** Records what the handler was given, and how. */
        final class Recorder implements IConversationService.ConversationResponseHandler {
            final List<SimpleConversationMemorySnapshot> completed = new ArrayList<>();
            final List<SimpleConversationMemorySnapshot> skipped = new ArrayList<>();

            @Override
            public void onComplete(SimpleConversationMemorySnapshot snapshot) {
                completed.add(snapshot);
            }

            @Override
            public void onSkipped(SimpleConversationMemorySnapshot snapshot) {
                skipped.add(snapshot);
            }
        }

        private final AtomicReference<IConversationMemory> memoryRef = new AtomicReference<>();
        private final AtomicReference<IConversation.IConversationOutputRenderer> rendererRef = new AtomicReference<>();
        private ConversationMemorySnapshot stored;
        private IConversation conversation;

        @BeforeEach
        void paused() throws Exception {
            doReturn(true).when(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.AWAITING_HUMAN, ConversationState.IN_PROGRESS);
            doReturn(true).when(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.IN_PROGRESS, ConversationState.AWAITING_HUMAN);
            stored = createResumeSnapshot();
            doReturn(stored).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            IAgent agent = mock(IAgent.class);
            conversation = mock(IConversation.class);
            doReturn(agent).when(agentFactory).getAgent(ENV, AGENT_ID, AGENT_VERSION);
            doAnswer(inv -> {
                memoryRef.set(inv.getArgument(0));
                rendererRef.set(inv.getArgument(2));
                return conversation;
            }).when(agent).continueConversation(any(IConversationMemory.class), any(), any());
        }

        private HitlDecision approvedDecision() {
            HitlDecision decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            return decision;
        }

        @SuppressWarnings("unchecked")
        private Callable<Void> queuedResume(IConversationService.ConversationResponseHandler handler) throws Exception {
            conversationService.resumeConversation(CONVERSATION_ID, approvedDecision(), handler, false, true, List.of());
            ArgumentCaptor<Callable<Void>> captor = ArgumentCaptor.forClass(Callable.class);
            verify(conversationCoordinator).submitInOrder(eq(CONVERSATION_ID), captor.capture());
            return captor.getValue();
        }

        @Test
        @DisplayName("a resumed turn that ends in ERROR carries its error, so Retry-After reaches the client")
        void erroredTurnCarriesItsError() throws Exception {
            var handler = new Recorder();
            doAnswer(inv -> {
                var memory = memoryRef.get();
                memory.setConversationState(ConversationState.ERROR);
                memory.getCurrentStep().addConversationOutputList(MemoryKeys.TASK_ERRORS, List.of(Map.of(
                        "code", "PROVIDER_RATE_LIMITED", "retryable", true, "retryAfterMs", 12_000L, "text", "slow down")));
                // what Conversation.resume's finally does
                rendererRef.get().renderOutput(memory);
                return null;
            }).when(conversation).resume(any(HitlDecision.class));

            queuedResume(handler).call();

            assertEquals(1, handler.completed.size());
            assertEquals(ConversationState.ERROR, handler.completed.getFirst().getConversationState());
            assertEquals("PROVIDER_RATE_LIMITED", handler.completed.getFirst().getError().code());
            assertEquals(12L, handler.completed.getFirst().getError().retryAfterSeconds());
            assertTrue(handler.skipped.isEmpty());
        }

        @Test
        @DisplayName("an ERROR turn that reported no task error still carries a generic error, as on say")
        void erroredTurnWithoutTaskErrorGetsTheGenericError() throws Exception {
            var handler = new Recorder();
            doAnswer(inv -> {
                memoryRef.get().setConversationState(ConversationState.ERROR);
                rendererRef.get().renderOutput(memoryRef.get());
                return null;
            }).when(conversation).resume(any(HitlDecision.class));

            queuedResume(handler).call();

            assertEquals(1, handler.completed.size());
            assertNotNull(handler.completed.getFirst().getError(), "the reply of a failed resumed turn must say that it failed");
            assertEquals(TurnError.TURN_FAILED, handler.completed.getFirst().getError().code());
        }

        @Test
        @DisplayName("a resume that throws before rendering anything answers with the ERROR snapshot, once")
        void throwingResumeIsAnswered() throws Exception {
            var handler = new Recorder();
            doThrow(new IllegalStateException("boom")).when(conversation).resume(any(HitlDecision.class));

            queuedResume(handler).call();

            assertEquals(1, handler.completed.size(), "the client must be answered, not left to time out");
            assertEquals(ConversationState.ERROR, handler.completed.getFirst().getConversationState());
            assertNotNull(handler.completed.getFirst().getError());
            assertTrue(handler.skipped.isEmpty());
        }

        @Test
        @DisplayName("a resume the runtime routes to onFailure (watchdog abandonment) still answers the waiting client, once")
        void watchdogFailureIsAnswered() throws Exception {
            var handler = new Recorder();
            // The runtime hands the resume straight to onFailure, as the agent-timeout
            // watchdog does for an abandoned execution: the body's own delivery never runs.
            doAnswer(invocation -> {
                IRuntime.IFinishedExecution<Object> listener = invocation.getArgument(1);
                var abandoned = new ExecutionAbandonedException("abandoned by the watchdog");
                listener.onFailure(abandoned);
                return CompletableFuture.failedFuture(abandoned);
            }).when(runtime).submitCallable(any(Callable.class), any(IRuntime.IFinishedExecution.class), any());
            var stored = createResumeSnapshot();
            stored.setConversationState(ConversationState.EXECUTION_INTERRUPTED);
            doReturn(stored).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);

            queuedResume(handler).call();

            assertEquals(1, handler.completed.size(), "the client must be answered, not left to its timeout");
            assertEquals(ConversationState.EXECUTION_INTERRUPTED, handler.completed.getFirst().getConversationState());
            assertTrue(handler.skipped.isEmpty());
        }

        @Test
        @DisplayName("a resume that throws AFTER rendering is not answered twice")
        void throwingAfterRenderIsAnsweredOnce() throws Exception {
            var handler = new Recorder();
            doAnswer(inv -> {
                memoryRef.get().setConversationState(ConversationState.ERROR);
                rendererRef.get().renderOutput(memoryRef.get());
                throw new LifecycleException("failed after rendering");
            }).when(conversation).resume(any(HitlDecision.class));

            queuedResume(handler).call();

            assertEquals(1, handler.completed.size());
        }

        @Test
        @DisplayName("a resume cancelled before it ran is reported as skipped, with the stored state")
        void abortedBeforeExecutionIsSkipped() throws Exception {
            var handler = new Recorder();
            var queued = queuedResume(handler);
            memoryRef.get().setCancelled(true);
            stored.setConversationState(ConversationState.ENDED);

            queued.call();

            assertEquals(1, handler.skipped.size());
            assertEquals(ConversationState.ENDED, handler.skipped.getFirst().getConversationState());
            assertTrue(handler.completed.isEmpty());
            verify(conversation, never()).resume(any(HitlDecision.class));
        }

        @Test
        @DisplayName("a resume the coordinator dropped is reported as skipped, with the restored pause")
        void discardedResumeIsSkipped() throws Exception {
            var handler = new Recorder();
            var queued = queuedResume(handler);
            stored.setConversationState(ConversationState.AWAITING_HUMAN);

            ((IDiscardableTask) queued).onDiscarded(new RejectedExecutionException("pool saturated"));

            assertEquals(1, handler.skipped.size());
            assertEquals(ConversationState.AWAITING_HUMAN, handler.skipped.getFirst().getConversationState());
            assertTrue(handler.completed.isEmpty());
        }

        @Test
        @DisplayName("without a handler none of this reads the store again: the empty-200 path is untouched")
        void noHandlerReadsNothingExtra() throws Exception {
            var queued = queuedResume(null);
            memoryRef.get().setCancelled(true);
            queued.call();
            ((IDiscardableTask) queued).onDiscarded(new RejectedExecutionException("pool saturated"));
            doThrow(new IllegalStateException("boom")).when(conversation).resume(any(HitlDecision.class));
            memoryRef.get().setCancelled(false);
            queued.call();

            // the one load the resume itself does, and nothing for delivery
            verify(conversationMemoryStore, times(1)).loadConversationMemorySnapshot(CONVERSATION_ID);
        }
    }

    @Nested
    @DisplayName("resumeConversation — reply flags")
    class ReplyFlags {

        private static final String PLACEHOLDER = MemoryKeys.SECRET_CONTEXT_PLACEHOLDER;

        /**
         * Resumes with the given flags and settles a two-step memory; returns what the
         * handler got.
         */
        private SimpleConversationMemorySnapshot settleWith(Boolean returnCurrentStepOnly, boolean useThreeArgForm) throws Exception {
            doReturn(true).when(conversationMemoryStore).compareAndSetState(
                    CONVERSATION_ID, ConversationState.AWAITING_HUMAN, ConversationState.IN_PROGRESS);
            doReturn(createResumeSnapshot()).when(conversationMemoryStore).loadConversationMemorySnapshot(CONVERSATION_ID);
            IAgent agent = mock(IAgent.class);
            doReturn(agent).when(agentFactory).getAgent(ENV, AGENT_ID, AGENT_VERSION);
            doReturn(mock(IConversation.class)).when(agent).continueConversation(any(IConversationMemory.class), any(), any());
            HitlDecision decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            var received = new AtomicReference<SimpleConversationMemorySnapshot>();
            IConversationService.ConversationResponseHandler handler = received::set;

            if (useThreeArgForm) {
                conversationService.resumeConversation(CONVERSATION_ID, decision, handler);
            } else {
                conversationService.resumeConversation(CONVERSATION_ID, decision, handler, false, returnCurrentStepOnly, List.of());
            }

            ArgumentCaptor<IConversation.IConversationOutputRenderer> renderer = ArgumentCaptor
                    .forClass(IConversation.IConversationOutputRenderer.class);
            verify(agent).continueConversation(any(IConversationMemory.class), any(), renderer.capture());
            var settled = new ConversationMemory(CONVERSATION_ID, AGENT_ID, AGENT_VERSION, USER_ID);
            settled.setConversationState(ConversationState.READY);
            settled.getConversationOutputs().getLast().put("output", List.of("first turn"));
            settled.startNextStep();
            settled.getConversationOutputs().getLast().put("output", List.of("sent Bearer " + PLACEHOLDER));
            renderer.getValue().renderOutput(settled);
            return received.get();
        }

        @Test
        @DisplayName("returnCurrentStepOnly=true returns the resumed step only, the secret as its placeholder")
        void currentStepOnly() throws Exception {
            var snapshot = settleWith(true, false);

            assertEquals(1, snapshot.getConversationOutputs().size());
            assertTrue(snapshot.getConversationOutputs().getFirst().toString().contains(PLACEHOLDER), snapshot.getConversationOutputs().toString());
        }

        @Test
        @DisplayName("returnCurrentStepOnly=false returns every step, as say does")
        void wholeConversation() throws Exception {
            assertEquals(2, settleWith(false, false).getConversationOutputs().size());
        }

        @Test
        @DisplayName("the three-argument form is the (false, true, []) form it always was")
        void threeArgFormUnchanged() throws Exception {
            assertEquals(1, settleWith(null, true).getConversationOutputs().size());
        }
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    /**
     * Creates a {@link ConversationMemorySnapshot} suitable for resume testing,
     * pre-populated with AWAITING_HUMAN state and HITL bookmark data.
     */
    private ConversationMemorySnapshot createResumeSnapshot() {
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setConversationId(CONVERSATION_ID);
        snapshot.setAgentId(AGENT_ID);
        snapshot.setAgentVersion(AGENT_VERSION);
        snapshot.setUserId(USER_ID);
        snapshot.setConversationState(ConversationState.AWAITING_HUMAN);
        snapshot.setEnvironment(ENV);
        snapshot.setHitlPausedWorkflowId("workflow-1");
        snapshot.setHitlPausedAbsoluteTaskIndex(2);
        snapshot.setHitlPausedAt(Instant.now());
        snapshot.setHitlPauseReason("high-risk action");
        snapshot.setHitlTimeoutPolicy(HitlTimeoutPolicy.AUTO_REJECT);

        // One step with one workflow run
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
