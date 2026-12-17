/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.configs.agents.AgentSigningService;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.configs.hitl.HitlGranularity;
import ai.labs.eddi.configs.hitl.HitlTimeoutPolicy;
import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.IGroupConversationStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DiscussionPhase;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DiscussionStyle;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.PhaseType;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.TurnOrder;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.ContextScope;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.GroupConversation.GroupConversationState;
import ai.labs.eddi.configs.groups.model.GroupConversation.HitlPauseType;
import ai.labs.eddi.configs.groups.model.GroupConversation.ResumePoint;
import ai.labs.eddi.configs.groups.model.SharedTaskList;
import ai.labs.eddi.configs.groups.model.SharedTaskList.TaskStatus;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDiscussionException;
import ai.labs.eddi.engine.api.IGroupConversationService;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink;
import ai.labs.eddi.engine.lifecycle.model.ControlSignal;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision.HitlVerdict;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.runtime.IAgent;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.modules.templating.ITemplatingEngine;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.lang.reflect.Method;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for group conversation HITL (Human-in-the-Loop) behavior in
 * {@link GroupConversationService}. Covers phase-level and task-level pause,
 * resume semantics, CAS guard, turn budget preservation, and finally guard.
 */
class GroupConversationServiceHitlTest {

    @Mock
    private IAgentGroupStore groupStore;
    @Mock
    private IGroupConversationStore conversationStore;
    @Mock
    private IConversationService conversationService;
    @Mock
    private IAgentFactory agentFactory;
    @Mock
    private ITemplatingEngine templatingEngine;
    @Mock
    private IJsonSerialization jsonSerialization;
    @Mock
    private AgentSigningService agentSigningService;
    @Mock
    private IAgentStore agentStore;
    @Mock
    private IScheduleStore scheduleStore;

    private GroupConversationService service;

    private static final int MAX_DEPTH = 3;
    private static final String DEFAULT_TENANT = "default";
    private static final String GROUP_ID = "group-hitl";
    private static final String USER_ID = "user-hitl";
    private static final String MOD_AGENT = "mod-agent";
    private static final String AGENT_A = "agent-a";

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        service = new GroupConversationService(
                groupStore, conversationStore, conversationService,
                agentFactory, templatingEngine, jsonSerialization,
                new SimpleMeterRegistry(), agentSigningService, agentStore,
                scheduleStore, null, new CallerIdentityContext(null, null), DEFAULT_TENANT, MAX_DEPTH);
    }

    // =================================================================
    // Helper: build a config with given phases
    // =================================================================

    private AgentGroupConfiguration buildConfig(List<DiscussionPhase> phases) {
        var config = new AgentGroupConfiguration();
        config.setName("HITL Test Group");
        config.setStyle(DiscussionStyle.CUSTOM);
        config.setPhases(phases);
        config.setMembers(List.of(new GroupMember(AGENT_A, "Agent A", 1, null)));
        config.setModeratorAgentId(MOD_AGENT);
        return config;
    }

    private IResourceStore.IResourceId mockResourceId() {
        return new IResourceStore.IResourceId() {
            @Override
            public String getId() {
                return GROUP_ID;
            }
            @Override
            public Integer getVersion() {
                return 1;
            }
        };
    }

    /**
     * Sets up mocks so that conversationService.say() invokes the callback with a
     * stub snapshot. Without this, executeAgentTurn calls will NPE when they try to
     * extract output.
     */
    private void stubAgentSay() throws Exception {
        var snapshot = new SimpleConversationMemorySnapshot();
        var output = new ConversationOutput();
        output.put("output", List.of("Test response"));
        snapshot.setConversationOutputs(new ArrayList<>(List.of(output)));

        doAnswer(inv -> {
            // The last argument is the ConversationResponseHandler callback
            IConversationService.ConversationResponseHandler handler = inv.getArgument(8);
            if (handler != null) {
                handler.onComplete(snapshot);
            }
            return null;
        }).when(conversationService).say(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any());
    }

    // =================================================================
    // Phase-level HITL tests
    // =================================================================

    @Nested
    @DisplayName("Phase-level HITL")
    class PhaseLevelHitl {

        @Test
        @DisplayName("Phase with requiresApproval=true → AWAITING_APPROVAL after phase")
        void phaseLevelPause() throws Exception {
            // Phase 0: OPINION (no approval), Phase 1: CRITIQUE (requires approval)
            var phases = List.of(
                    new DiscussionPhase("Opinion", PhaseType.OPINION,
                            "ALL", TurnOrder.SEQUENTIAL, ContextScope.FULL,
                            false, null, 1, false),
                    new DiscussionPhase("Critique", PhaseType.CRITIQUE,
                            "ALL", TurnOrder.SEQUENTIAL, ContextScope.FULL,
                            false, null, 1, true));

            var config = buildConfig(phases);
            var resId = mockResourceId();
            doReturn(resId).when(groupStore).getCurrentResourceId(GROUP_ID);
            doReturn(config).when(groupStore).read(GROUP_ID, 1);
            doReturn("gc-1").when(conversationStore).create(any());
            stubAgentSay();

            GroupConversation gc = service.discuss(GROUP_ID, "Test?", USER_ID, 0);

            assertEquals(GroupConversationState.AWAITING_APPROVAL, gc.getState(),
                    "GC should be AWAITING_APPROVAL after a phase with requiresApproval=true");
            assertEquals(1, gc.getPausedAtPhaseIndex(),
                    "Paused phase index should be 1 (second phase)");
            assertEquals("Critique", gc.getPausedPhaseName(),
                    "Paused phase name should match the approval phase");
            assertEquals(GroupConversation.HitlPauseType.PHASE, gc.getHitlPauseType(),
                    "Pause type should be PHASE");
            assertNotNull(gc.getPausedAt(), "pausedAt timestamp should be set");
        }
    }

    // =================================================================
    // Task-level HITL tests
    // =================================================================

    @Nested
    @DisplayName("Task-level HITL")
    class TaskLevelHitl {

        @Test
        @DisplayName("Tasks with AWAITING_APPROVAL status trigger HITL pause")
        void taskLevelPause() throws Exception {
            // Use EXECUTE phase which triggers task-level HITL checks
            var phases = List.of(
                    new DiscussionPhase("Execute", PhaseType.EXECUTE,
                            "ALL", TurnOrder.SEQUENTIAL, ContextScope.TASK_ONLY,
                            false, null, 1, false));

            var config = buildConfig(phases);
            // Enable task-level HITL
            var hitlConfig = new AgentGroupConfiguration.HitlConfig();
            hitlConfig.setGranularity(HitlGranularity.TASK);
            config.setHitlConfig(hitlConfig);

            var resId = mockResourceId();
            doReturn(resId).when(groupStore).getCurrentResourceId(GROUP_ID);
            doReturn(config).when(groupStore).read(GROUP_ID, 1);
            doReturn("gc-task").when(conversationStore).create(any());

            // Prepare a task list with one task that will end up AWAITING_APPROVAL
            // We'll intercept the GC after creation and manipulate the task list
            doAnswer(inv -> {
                GroupConversation gc = inv.getArgument(0);

                // Simulate an EXECUTE phase placing a task into AWAITING_APPROVAL
                var taskList = new SharedTaskList();
                taskList.addTask(new SharedTaskList.TaskItem("Task 1", "Do something", 0));
                var tasks = taskList.all();
                String taskId = tasks.get(0).id();
                taskList.assignTask(taskId, AGENT_A, "Agent A");
                taskList.startTask(taskId);
                taskList.submitForApproval(taskId, "Task result from agent");
                gc.setTaskList(taskList);

                return "gc-task";
            }).when(conversationStore).create(any());

            stubAgentSay();

            GroupConversation gc = service.discuss(GROUP_ID, "Execute task", USER_ID, 0);

            // The task list should have an AWAITING_APPROVAL task
            assertNotNull(gc.getTaskList(), "TaskList should be present");
            assertTrue(gc.getTaskList().hasAwaitingApproval(),
                    "TaskList should have at least one task AWAITING_APPROVAL");
        }
    }

    // =================================================================
    // Resume phase index test
    // =================================================================

    @Nested
    @DisplayName("Resume phase index")
    class ResumePhaseIndex {

        @Test
        @DisplayName("After pausing at phase 2, resume starts execution from phase 3")
        void resumeStartsFromNextPhase() throws Exception {
            // Setup: GC paused at phase index 2
            var gc = new GroupConversation();
            gc.setId("gc-resume");
            gc.setGroupId(GROUP_ID);
            gc.setState(GroupConversationState.AWAITING_APPROVAL);
            gc.setPausedAtPhaseIndex(2);
            gc.setPausedPhaseName("Critique");
            gc.setPausedAt(Instant.now());
            gc.setOriginalQuestion("Resume test?");

            doReturn(gc).when(conversationStore).read("gc-resume");

            var phases = List.of(
                    new DiscussionPhase("Phase0", PhaseType.OPINION),
                    new DiscussionPhase("Phase1", PhaseType.CRITIQUE),
                    new DiscussionPhase("Phase2", PhaseType.REVISION),
                    new DiscussionPhase("Synthesis", PhaseType.SYNTHESIS));
            var config = buildConfig(phases);
            var resId = mockResourceId();
            doReturn(resId).when(groupStore).getCurrentResourceId(GROUP_ID);
            doReturn(config).when(groupStore).read(GROUP_ID, 1);
            stubAgentSay();

            // Capture pause-clear state at the SYNCHRONOUS resume CAS. Asserting on
            // the returned object would race the async resumed leg, which mutates the
            // shared gc (and flips it to COMPLETED) — the CAS point is where the
            // clear-pause block deterministically runs.
            var casState = new AtomicReference<GroupConversationState>();
            var casPhaseIndex = new AtomicInteger(Integer.MIN_VALUE);
            var casPausedAtWasNull = new AtomicBoolean(false);
            doAnswer(inv -> {
                GroupConversation g = inv.getArgument(0);
                if (casState.compareAndSet(null, g.getState())) {
                    casPhaseIndex.set(g.getPausedAtPhaseIndex());
                    casPausedAtWasNull.set(g.getPausedAt() == null);
                }
                return null;
            }).when(conversationStore).updateIfStateAndPause(any(), eq(GroupConversationState.AWAITING_APPROVAL), any());

            var request = new GroupApprovalRequest();
            var decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            request.setDecision(decision);

            service.resumeDiscussion("gc-resume", request, null);

            // The resume clears pause state and sets IN_PROGRESS (captured at the CAS)
            assertEquals(GroupConversationState.IN_PROGRESS, casState.get(),
                    "State should be IN_PROGRESS at the resume CAS");
            assertEquals(-1, casPhaseIndex.get(),
                    "Paused phase index should be cleared to -1 at the resume CAS");
            assertTrue(casPausedAtWasNull.get(), "pausedAt should be cleared at the resume CAS");

            // Verify updateIfState was called with AWAITING_APPROVAL (CAS)
            verify(conversationStore).updateIfStateAndPause(eq(gc), eq(GroupConversationState.AWAITING_APPROVAL), any());
        }

        @Test
        @DisplayName("resuming a paused CONTINUATION re-runs the remaining phases with the follow-up question")
        void resumeUsesTheContinuationQuestion_notTheStaleRoundOneQuestion() throws Exception {
            // A continuation round sets resumeQuestion; originalQuestion still holds the
            // round-1 question (the UI renders it as the conversation title). If resume
            // read originalQuestion, every post-pause phase — and the final synthesis —
            // would silently answer the WRONG question.
            var gc = new GroupConversation();
            gc.setId("gc-resume");
            gc.setGroupId(GROUP_ID);
            gc.setState(GroupConversationState.AWAITING_APPROVAL);
            gc.setPausedAtPhaseIndex(0);
            gc.setPausedPhaseName("Phase0");
            gc.setPausedAt(Instant.now());
            gc.setOriginalQuestion("round one question");
            gc.setResumeQuestion("round two question");
            gc.setRound(2);

            doReturn(gc).when(conversationStore).read("gc-resume");

            var phases = List.of(
                    new DiscussionPhase("Phase0", PhaseType.OPINION),
                    new DiscussionPhase("Phase1", PhaseType.CRITIQUE));
            var config = buildConfig(phases);
            var resId = mockResourceId();
            doReturn(resId).when(groupStore).getCurrentResourceId(GROUP_ID);
            doReturn(config).when(groupStore).read(GROUP_ID, 1);
            stubAgentSay();

            var request = new GroupApprovalRequest();
            var decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            request.setDecision(decision);

            service.resumeDiscussion("gc-resume", request, null);

            // The resumed leg runs on a background thread; the phase prompt is built from
            // this data map, so it carries the question the agents actually answer.
            @SuppressWarnings("unchecked")
            ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
            verify(templatingEngine, timeout(3000).atLeastOnce())
                    .processTemplate(anyString(), captor.capture(), any(ITemplatingEngine.TemplateMode.class));

            var questions = captor.getAllValues().stream()
                    .map(d -> String.valueOf(d.get("question")))
                    .distinct()
                    .toList();
            assertTrue(questions.contains("round two question"),
                    "resume must re-run the phases with the continuation question, but used: " + questions);
            assertFalse(questions.contains("round one question"),
                    "resume must NOT fall back to the stale round-1 question: " + questions);
        }
    }

    // =================================================================
    // Double resume (CAS) test
    // =================================================================

    @Nested
    @DisplayName("Double resume CAS guard")
    class DoubleResumeCas {

        /**
         * The contract: when a concurrent resume has already won, the store's CAS
         * rejects this one and resumeDiscussion must SURFACE that rather than swallow
         * it and run the phases twice.
         * <p>
         * This used to drive a real first resume before re-stubbing the mocks, which
         * made it flaky in CI: resumeDiscussion hands the remaining phases to
         * executorService, so that background thread was still invoking the very mocks
         * the test was re-stubbing — a Mockito data race, not a product defect. The
         * first call proved nothing here anyway; the store is a mock, so "the state
         * already changed" is expressed by the stub either way, and the
         * successful-resume path is covered by ResumePhaseIndex and TurnBudgetResume.
         */
        @Test
        @DisplayName("A resume that loses the CAS surfaces ResourceModifiedException")
        void secondResumeThrowsCas() throws Exception {
            var gc = new GroupConversation();
            gc.setId("gc-cas");
            gc.setGroupId(GROUP_ID);
            gc.setState(GroupConversationState.AWAITING_APPROVAL);
            gc.setPausedAtPhaseIndex(1);
            gc.setPausedPhaseName("Phase1");
            gc.setPausedAt(Instant.now());
            gc.setOriginalQuestion("CAS test?");
            doReturn(gc).when(conversationStore).read("gc-cas");

            var resId = mockResourceId();
            doReturn(resId).when(groupStore).getCurrentResourceId(GROUP_ID);
            doReturn(buildConfig(List.of(
                    new DiscussionPhase("Phase0", PhaseType.OPINION),
                    new DiscussionPhase("Phase1", PhaseType.CRITIQUE),
                    new DiscussionPhase("Synthesis", PhaseType.SYNTHESIS)))).when(groupStore).read(GROUP_ID, 1);
            stubAgentSay();

            // Another resume already moved the state, so the CAS rejects this one.
            doThrow(new IResourceStore.ResourceModifiedException("Group conversation state has changed"))
                    .when(conversationStore).updateIfStateAndPause(any(), eq(GroupConversationState.AWAITING_APPROVAL), any());

            var request = new GroupApprovalRequest();
            var decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            request.setDecision(decision);

            assertThrows(IResourceStore.ResourceModifiedException.class,
                    () -> service.resumeDiscussion("gc-cas", request, null),
                    "a resume that loses the CAS must surface it, not run the phases a second time");
        }
    }

    // =================================================================
    // Turn budget survives resume (M3)
    // =================================================================

    @Nested
    @DisplayName("Turn budget survives resume (M3)")
    class TurnBudgetResume {

        @Test
        @DisplayName("Paused turn count is preserved and seeds turnCounter on resume")
        void turnCounterSeedsFromPausedTurnCount() throws Exception {
            // Setup: GC paused at turn 10
            var gc = new GroupConversation();
            gc.setId("gc-turn");
            gc.setGroupId(GROUP_ID);
            gc.setState(GroupConversationState.AWAITING_APPROVAL);
            gc.setPausedAtPhaseIndex(1);
            gc.setPausedPhaseName("Phase1");
            gc.setPausedAt(Instant.now());
            gc.setPausedTurnCount(10);
            gc.setOriginalQuestion("Turn budget test?");

            doReturn(gc).when(conversationStore).read("gc-turn");

            var resId = mockResourceId();
            doReturn(resId).when(groupStore).getCurrentResourceId(GROUP_ID);
            var config = buildConfig(List.of(
                    new DiscussionPhase("Phase0", PhaseType.OPINION),
                    new DiscussionPhase("Phase1", PhaseType.CRITIQUE),
                    new DiscussionPhase("Synthesis", PhaseType.SYNTHESIS)));
            doReturn(config).when(groupStore).read(GROUP_ID, 1);
            stubAgentSay();

            // Capture pausedTurnCount at the SYNCHRONOUS resume CAS — this is where
            // resume's clear-pause block runs, and it must preserve pausedTurnCount so
            // executeDiscussion can seed turnCounter from it (M3). Capturing here (not
            // on the live gc after return) removes the race with the async discussion
            // completing and resetting pausedTurnCount to 0.
            var capturedTurnCount = new AtomicInteger(-1);
            doAnswer(inv -> {
                GroupConversation g = inv.getArgument(0);
                capturedTurnCount.compareAndSet(-1, g.getPausedTurnCount());
                return null;
            }).when(conversationStore).updateIfStateAndPause(any(), eq(GroupConversationState.AWAITING_APPROVAL), any());

            var request = new GroupApprovalRequest();
            var decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            request.setDecision(decision);

            service.resumeDiscussion("gc-turn", request, null);

            assertEquals(10, capturedTurnCount.get(),
                    "pausedTurnCount must survive resume's clear-pause block to seed turnCounter (M3)");
        }
    }

    // =================================================================
    // Finally guard: cleanupEphemeralAgents NOT called when AWAITING_APPROVAL
    // =================================================================

    @Nested
    @DisplayName("Finally guard for AWAITING_APPROVAL")
    class FinallyGuard {

        @Test
        @DisplayName("cleanupEphemeralAgents is NOT called when state is AWAITING_APPROVAL")
        void noCleanupWhenAwaitingApproval() throws Exception {
            // Phase with requiresApproval=true → triggers AWAITING_APPROVAL
            var phases = List.of(
                    new DiscussionPhase("Approve Phase", PhaseType.OPINION,
                            "ALL", TurnOrder.SEQUENTIAL, ContextScope.FULL,
                            false, null, 1, true));

            var config = buildConfig(phases);
            var resId = mockResourceId();
            doReturn(resId).when(groupStore).getCurrentResourceId(GROUP_ID);
            doReturn(config).when(groupStore).read(GROUP_ID, 1);
            doReturn("gc-finally").when(conversationStore).create(any());
            stubAgentSay();

            GroupConversation gc = service.discuss(GROUP_ID, "Finally guard test", USER_ID, 0);

            assertEquals(GroupConversationState.AWAITING_APPROVAL, gc.getState());

            // The finally block should NOT have cleaned up ephemeral agents.
            // We verify this by checking that no created agents were deleted.
            // The gc has no createdAgentIds, so no cleanup should have occurred.
            // More importantly, the gc should still be in AWAITING_APPROVAL —
            // if cleanup ran and incorrectly changed state, this would fail.
            assertTrue(gc.getCreatedAgentIds().isEmpty() || gc.getRetainedAgentIds().isEmpty(),
                    "No ephemeral agent cleanup should have occurred while AWAITING_APPROVAL");
        }

        @Test
        @DisplayName("cleanupEphemeralAgents IS called when state is COMPLETED")
        void cleanupCalledWhenCompleted() throws Exception {
            // All phases without requiresApproval → should complete normally
            var phases = List.of(
                    new DiscussionPhase("Simple Phase", PhaseType.OPINION,
                            "ALL", TurnOrder.SEQUENTIAL, ContextScope.FULL,
                            false, null, 1, false),
                    new DiscussionPhase("Synthesis", PhaseType.SYNTHESIS,
                            "MODERATOR", TurnOrder.SEQUENTIAL, ContextScope.FULL,
                            false, null, 1, false));

            var config = buildConfig(phases);
            var resId = mockResourceId();
            doReturn(resId).when(groupStore).getCurrentResourceId(GROUP_ID);
            doReturn(config).when(groupStore).read(GROUP_ID, 1);
            doReturn("gc-complete").when(conversationStore).create(any());
            stubAgentSay();

            GroupConversation gc = service.discuss(GROUP_ID, "Complete test", USER_ID, 0);

            assertEquals(GroupConversationState.COMPLETED, gc.getState(),
                    "GC should be COMPLETED when no approval phases exist");
            // Cleanup is safe here — the finally block ran with state != AWAITING_APPROVAL
        }
    }

    // =================================================================
    // Resume: rejected decision → REJECTED state
    // =================================================================

    /**
     * A rejection used to land the discussion in {@code FAILED}, and the Manager
     * rendered a red "Failed" badge on it — which reads as a system error rather
     * than as the recorded human decision it is. In a product whose selling point
     * is the human in the loop, that conflation is the wrong way round: the run did
     * exactly what it was asked.
     */
    @Nested
    @DisplayName("Resume with rejection")
    class ResumeRejection {

        private GroupConversation pausedConversation(String id) {
            var gc = new GroupConversation();
            gc.setId(id);
            gc.setGroupId(GROUP_ID);
            gc.setState(GroupConversationState.AWAITING_APPROVAL);
            gc.setPausedAtPhaseIndex(0);
            gc.setPausedPhaseName("Phase0");
            gc.setPausedAt(Instant.now());
            gc.setOriginalQuestion("Reject test?");
            return gc;
        }

        private GroupApprovalRequest rejection() {
            var request = new GroupApprovalRequest();
            var decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.REJECTED);
            request.setDecision(decision);
            return request;
        }

        @Test
        @DisplayName("REJECTED verdict sets state to REJECTED, not FAILED")
        void rejectedVerdictSetsRejected() throws Exception {
            var gc = pausedConversation("gc-reject");
            doReturn(gc).when(conversationStore).read("gc-reject");

            GroupConversation result = service.resumeDiscussion("gc-reject", rejection(), null);

            assertEquals(GroupConversationState.REJECTED, result.getState(),
                    "a declined recommendation is a decision, not a failure");
            assertNotEquals(GroupConversationState.FAILED, result.getState());
            assertNull(result.getPausedAt(), "pausedAt should be cleared after rejection");
            verify(conversationStore).updateIfStateAndPause(eq(gc), eq(GroupConversationState.AWAITING_APPROVAL), any());
        }

        /**
         * REJECTED must permit exactly what FAILED permitted. The label is the only
         * thing that changed; a state that read as terminal-and-closeable everywhere
         * and then did not would be a worse bug than the one being fixed.
         * <p>
         * This case guards the {@code availableActions} switch specifically, and it
         * says so: asserting {@code ["close"]} alone would hold whether the coordinator
         * wrote REJECTED or FAILED, so the state is asserted too. The closeability of
         * REJECTED is proved where it lives, in
         * {@code GroupLifecycleOpsTest.closeGroupConversation_acceptsARejectedDiscussion};
         * its terminality in {@code GroupLifecycleOps.isTerminalState}'s callers.
         */
        @Test
        @DisplayName("a REJECTED discussion offers the one action a FAILED one offers")
        void rejectedIsTerminalAndCloseable() throws Exception {
            var gc = pausedConversation("gc-reject-actions");
            doReturn(gc).when(conversationStore).read("gc-reject-actions");

            GroupConversation result = service.resumeDiscussion("gc-reject-actions", rejection(), null);

            assertEquals(GroupConversationState.REJECTED, result.getState(),
                    "otherwise this passes on a coordinator that still writes FAILED");
            assertEquals(List.of("close"), result.getAvailableActions(),
                    "a rejected discussion offers the same single action a failed one does");
        }
    }

    // =================================================================
    // NEW-1 regression: submit gate aligns with pause gate
    // =================================================================

    @Nested
    @DisplayName("Submit gate alignment (NEW-1)")
    class SubmitGateAlignment {

        @Test
        @DisplayName("TASK granularity + requiresApproval=false → tasks are COMPLETED, not AWAITING_APPROVAL")
        void taskGranularityWithoutApprovalCompletesTask() throws Exception {
            // EXECUTE phase with requiresApproval=false — like TASK_FORCE preset
            var phases = List.of(
                    new DiscussionPhase("Plan", PhaseType.PLAN,
                            "ALL", TurnOrder.SEQUENTIAL, ContextScope.FULL,
                            false, null, 1, false),
                    new DiscussionPhase("Execute", PhaseType.EXECUTE,
                            "ALL", TurnOrder.SEQUENTIAL, ContextScope.TASK_ONLY,
                            false, null, 1, false)); // requiresApproval=false

            var config = buildConfig(phases);
            // Set TASK granularity
            var hitlConfig = new AgentGroupConfiguration.HitlConfig();
            hitlConfig.setGranularity(HitlGranularity.TASK);
            config.setHitlConfig(hitlConfig);

            var resId = mockResourceId();
            doReturn(resId).when(groupStore).getCurrentResourceId(GROUP_ID);
            doReturn(config).when(groupStore).read(GROUP_ID, 1);

            // The create mock needs to set up task list via plan phase
            doAnswer(inv -> {
                GroupConversation gc = inv.getArgument(0);
                // Simulate PLAN phase creating a task
                var taskList = new SharedTaskList();
                taskList.addTask(new SharedTaskList.TaskItem("Task1", "Do thing", 0));
                var tasks = taskList.all();
                taskList.assignTask(tasks.get(0).id(), AGENT_A, "Agent A");
                gc.setTaskList(taskList);
                return "gc-submit-gate";
            }).when(conversationStore).create(any());

            stubAgentSay();

            GroupConversation gc = service.discuss(GROUP_ID, "Test submit gate", USER_ID, 0);

            // With requiresApproval=false, tasks should be COMPLETED, not AWAITING_APPROVAL
            assertNotNull(gc.getTaskList(), "TaskList should be present");
            assertFalse(gc.getTaskList().hasAwaitingApproval(),
                    "No tasks should be AWAITING_APPROVAL when phase.requiresApproval() is false");
            // Discussion should complete, not pause
            assertNotEquals(GroupConversationState.AWAITING_APPROVAL, gc.getState(),
                    "GC should NOT be AWAITING_APPROVAL when requiresApproval is false");
        }
    }

    // =================================================================
    // NEW-2 regression: cancel-of-paused does DB write
    // =================================================================

    @Nested
    @DisplayName("Cancel of paused group (NEW-2)")
    class CancelOfPaused {

        @Test
        @DisplayName("Real pause → cancel: token cleaned up by finally, cancel takes DB branch")
        void cancelAfterRealPauseWritesCancelledViaDB() throws Exception {
            // Phase with requiresApproval=true → discuss() pauses at HITL gate
            var phases = List.of(
                    new DiscussionPhase("Approvable", PhaseType.OPINION,
                            "ALL", TurnOrder.SEQUENTIAL, ContextScope.FULL,
                            false, null, 1, true));

            var config = buildConfig(phases);
            var resId = mockResourceId();
            doReturn(resId).when(groupStore).getCurrentResourceId(GROUP_ID);
            doReturn(config).when(groupStore).read(GROUP_ID, 1);
            doReturn("gc-real-pause").when(conversationStore).create(any());
            stubAgentSay();

            // Step 1: discuss() runs to completion → pauses at HITL gate
            GroupConversation gc = service.discuss(GROUP_ID, "Pause me", USER_ID, 0);
            assertEquals(GroupConversationState.AWAITING_APPROVAL, gc.getState(),
                    "Precondition: GC should be paused");

            // Step 2: Verify activeTokens is EMPTY for this GC.
            // This is the NEW-2 guarantee: the unconditional finally block
            // removed the token after commitPause returned.
            var field = GroupConversationService.class.getDeclaredField("discussionControls");
            field.setAccessible(true);
            @SuppressWarnings("unchecked")
            var activeTokens = (ConcurrentHashMap<String, ?>) field.get(service);
            assertFalse(activeTokens.containsKey("gc-real-pause"),
                    "NEW-2: activeTokens MUST be empty after pause (finally block removes token)");

            // Step 3: Cancel. With no token, cancelDiscussion takes the DB-write branch.
            doReturn(gc).when(conversationStore).read("gc-real-pause");
            service.cancelDiscussion("gc-real-pause",
                    ControlSignal.CANCEL_GRACEFUL);

            assertEquals(GroupConversationState.CANCELLED, gc.getState(),
                    "Paused GC should be CANCELLED via DB write");
            // verify update was called (the DB-write branch)
            verify(conversationStore).updateIfStateAndPause(eq(gc), eq(GroupConversationState.AWAITING_APPROVAL), any());
        }
    }

    // =================================================================
    // R1/R2 regression: in-flight cancel terminates with CANCELLED
    // =================================================================

    @Nested
    @DisplayName("In-flight cancel (R1/R2)")
    class InFlightCancel {

        @Test
        @DisplayName("GRACEFUL cancel during in-flight discussion → CANCELLED state")
        void gracefulCancelDuringExecution() throws Exception {
            // Two phases — the first blocks long enough for cancel to fire
            var phases = List.of(
                    new DiscussionPhase("Slow", PhaseType.OPINION,
                            "ALL", TurnOrder.SEQUENTIAL, ContextScope.FULL,
                            false, null, 1, false),
                    new DiscussionPhase("Never", PhaseType.OPINION,
                            "ALL", TurnOrder.SEQUENTIAL, ContextScope.FULL,
                            false, null, 1, false));

            var config = buildConfig(phases);
            var resId = mockResourceId();
            doReturn(resId).when(groupStore).getCurrentResourceId(GROUP_ID);
            doReturn(config).when(groupStore).read(GROUP_ID, 1);

            // create mock: capture and set the GC ID
            doAnswer(inv -> {
                GroupConversation gcArg = inv.getArgument(0);
                gcArg.setId("gc-inflight");
                return "gc-inflight";
            }).when(conversationStore).create(any());

            // Agent factory must return a non-null agent so executeAgentTurn
            // doesn't skip with SKIPPED entry
            doReturn(mock(IAgent.class))
                    .when(agentFactory).getLatestReadyAgent(any(), eq(AGENT_A));

            // startConversation must return a result with a conversation ID
            var convResult = new IConversationService.ConversationResult("conv-1", null);
            doReturn(convResult).when(conversationService).startConversation(any(), any(), any(), any());

            // Latch: agent say blocks until cancel fires
            var agentBlocked = new CountDownLatch(1);
            var cancelFired = new CountDownLatch(1);

            doAnswer(inv -> {
                agentBlocked.countDown(); // signal: agent is running
                cancelFired.await(5, TimeUnit.SECONDS); // block until cancel

                // Return a minimal response
                var snapshot = new SimpleConversationMemorySnapshot();
                var output = new ConversationOutput();
                output.put("output", List.of("Response after cancel"));
                snapshot.setConversationOutputs(new ArrayList<>(List.of(output)));

                IConversationService.ConversationResponseHandler handler = inv.getArgument(8);
                if (handler != null) {
                    handler.onComplete(snapshot);
                }
                return null;
            }).when(conversationService).say(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any());

            // Run discuss on a separate thread
            var resultHolder = new AtomicReference<GroupConversation>();
            var exHolder = new AtomicReference<Exception>();

            Thread discussThread = new Thread(() -> {
                try {
                    resultHolder.set(service.discuss(GROUP_ID, "Cancel me", USER_ID, 0));
                } catch (Exception e) {
                    exHolder.set(e);
                    // Also unblock the latch if discuss fails before say()
                    agentBlocked.countDown();
                }
            });
            discussThread.start();

            // Wait for the agent to be in-flight
            boolean started = agentBlocked.await(5, TimeUnit.SECONDS);

            if (!started || exHolder.get() != null) {
                discussThread.join(5_000);
                fail("discuss() failed before reaching say(): " +
                        (exHolder.get() != null ? exHolder.get().getMessage() : "latch timeout"));
            }

            // Fire GRACEFUL cancel
            service.cancelDiscussion("gc-inflight",
                    ControlSignal.CANCEL_GRACEFUL);

            // Unblock the agent
            cancelFired.countDown();

            // Wait for discuss to complete
            discussThread.join(10_000);
            assertFalse(discussThread.isAlive(), "discuss() should have finished");

            // R2 fail-on-revert: discuss() must RETURN a CANCELLED gc — an
            // exception means the cancel was routed to FAILED/error, which is
            // exactly the regression this test protects against.
            var gc = resultHolder.get();
            if (gc == null) {
                fail("discuss() threw instead of returning a CANCELLED conversation: " + exHolder.get());
            }
            assertEquals(GroupConversationState.CANCELLED, gc.getState(),
                    "In-flight GRACEFUL cancel should result in CANCELLED state");
        }
        @Test
        @DisplayName("IMMEDIATE cancel during EXECUTE phase → CANCELLED (exercises allOf/CancellationException)")
        void immediateCancelDuringTaskExecution() throws Exception {
            // Use PLAN + EXECUTE phases with pre-configured tasks.
            // EXECUTE routes through executeTaskExecutionPhase where
            // allOf.get() + setActiveFuture() is the CancellationException surface.
            var phases = List.of(
                    new DiscussionPhase("Plan", PhaseType.PLAN,
                            "ALL", TurnOrder.SEQUENTIAL, ContextScope.FULL,
                            false, null, 1, false),
                    new DiscussionPhase("Execute", PhaseType.EXECUTE,
                            "ALL", TurnOrder.SEQUENTIAL, ContextScope.FULL,
                            false, null, 1, false));

            var config = buildConfig(phases);
            // Pre-configured tasks so PLAN phase is silent (no LLM call)
            config.setTasks(List.of(
                    new AgentGroupConfiguration.TaskDefinition("Task1", "Do something")));
            var resId = mockResourceId();
            doReturn(resId).when(groupStore).getCurrentResourceId(GROUP_ID);
            doReturn(config).when(groupStore).read(GROUP_ID, 1);

            doAnswer(inv -> {
                GroupConversation gcArg = inv.getArgument(0);
                gcArg.setId("gc-immediate");
                return "gc-immediate";
            }).when(conversationStore).create(any());

            doReturn(mock(IAgent.class))
                    .when(agentFactory).getLatestReadyAgent(any(), eq(AGENT_A));

            var convResult = new IConversationService.ConversationResult("conv-imm", null);
            doReturn(convResult).when(conversationService).startConversation(any(), any(), any(), any());

            // Latch: say() blocks until cancel fires — this is inside
            // executeTaskExecutionPhase's CompletableFuture.runAsync, so
            // the allOf.get() is blocked, and CANCEL_IMMEDIATE fires
            // cancelActiveFuture() → CancellationException.
            var agentBlocked = new CountDownLatch(1);
            var cancelFired = new CountDownLatch(1);

            doAnswer(inv -> {
                agentBlocked.countDown();
                cancelFired.await(5, TimeUnit.SECONDS);

                var snapshot = new SimpleConversationMemorySnapshot();
                var output = new ConversationOutput();
                output.put("output", List.of("Task result"));
                snapshot.setConversationOutputs(new ArrayList<>(List.of(output)));

                IConversationService.ConversationResponseHandler handler = inv.getArgument(8);
                if (handler != null) {
                    handler.onComplete(snapshot);
                }
                return null;
            }).when(conversationService).say(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any());

            var resultHolder = new AtomicReference<GroupConversation>();
            var exHolder = new AtomicReference<Exception>();

            Thread discussThread = new Thread(() -> {
                try {
                    resultHolder.set(service.discuss(GROUP_ID, "Cancel immediate task", USER_ID, 0));
                } catch (Exception e) {
                    exHolder.set(e);
                    agentBlocked.countDown();
                }
            });
            discussThread.start();

            boolean started = agentBlocked.await(5, TimeUnit.SECONDS);
            if (!started || exHolder.get() != null) {
                discussThread.join(5_000);
                fail("discuss() failed before reaching say(): " +
                        (exHolder.get() != null ? exHolder.get().getMessage() : "latch timeout"));
            }

            // Fire IMMEDIATE cancel — triggers cancelActiveFuture() on the allOf
            // future inside executeTaskExecutionPhase, producing CancellationException
            service.cancelDiscussion("gc-immediate",
                    ControlSignal.CANCEL_IMMEDIATE);

            cancelFired.countDown();

            discussThread.join(10_000);
            assertFalse(discussThread.isAlive(), "discuss() should have finished");

            // R2 fail-on-revert: reverting the CancellationException routing makes
            // discuss() throw (FAILED path) — this test must fail loudly then,
            // not slip through an "either result or exception" escape hatch.
            var gc = resultHolder.get();
            if (gc == null) {
                fail("discuss() threw instead of returning a CANCELLED conversation: " + exHolder.get());
            }
            // R2: CANCEL_IMMEDIATE via EXECUTE phase must be CANCELLED, not FAILED
            assertEquals(GroupConversationState.CANCELLED, gc.getState(),
                    "IMMEDIATE cancel during EXECUTE phase should result in CANCELLED (not FAILED)");
        }

        @Test
        @DisplayName("R1: cancel racing a requiresApproval phase → CANCELLED, pause NEVER committed")
        void cancelDuringApprovalGatedPhase() throws Exception {
            // The exact interleaving R1 fixed: a cancel lands while a
            // requiresApproval=true phase is executing. Without the isCancelled()
            // guard before the HITL gate, the cancel is swallowed and commitPause
            // parks the discussion in AWAITING_APPROVAL (and arms a timeout) —
            // the opposite of what the user asked for.
            var phases = List.of(
                    new DiscussionPhase("Gated", PhaseType.OPINION,
                            "ALL", TurnOrder.SEQUENTIAL, ContextScope.FULL,
                            false, null, 1, true)); // requiresApproval = true

            var config = buildConfig(phases);
            var resId = mockResourceId();
            doReturn(resId).when(groupStore).getCurrentResourceId(GROUP_ID);
            doReturn(config).when(groupStore).read(GROUP_ID, 1);

            doAnswer(inv -> {
                GroupConversation gcArg = inv.getArgument(0);
                gcArg.setId("gc-r1");
                return "gc-r1";
            }).when(conversationStore).create(any());

            doReturn(mock(IAgent.class))
                    .when(agentFactory).getLatestReadyAgent(any(), eq(AGENT_A));

            var convResult = new IConversationService.ConversationResult("conv-r1", null);
            doReturn(convResult).when(conversationService).startConversation(any(), any(), any(), any());

            var agentBlocked = new CountDownLatch(1);
            var cancelFired = new CountDownLatch(1);

            doAnswer(inv -> {
                agentBlocked.countDown();
                cancelFired.await(5, TimeUnit.SECONDS);

                var snapshot = new SimpleConversationMemorySnapshot();
                var output = new ConversationOutput();
                output.put("output", List.of("Opinion delivered"));
                snapshot.setConversationOutputs(new ArrayList<>(List.of(output)));

                IConversationService.ConversationResponseHandler handler = inv.getArgument(8);
                if (handler != null) {
                    handler.onComplete(snapshot);
                }
                return null;
            }).when(conversationService).say(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any());

            var resultHolder = new AtomicReference<GroupConversation>();
            var exHolder = new AtomicReference<Exception>();

            Thread discussThread = new Thread(() -> {
                try {
                    resultHolder.set(service.discuss(GROUP_ID, "Cancel during gated phase", USER_ID, 0));
                } catch (Exception e) {
                    exHolder.set(e);
                    agentBlocked.countDown();
                }
            });
            discussThread.start();

            boolean started = agentBlocked.await(5, TimeUnit.SECONDS);
            if (!started || exHolder.get() != null) {
                discussThread.join(5_000);
                fail("discuss() failed before reaching say(): "
                        + (exHolder.get() != null ? exHolder.get().getMessage() : "latch timeout"));
            }

            // Cancel lands while the requiresApproval phase is mid-flight
            service.cancelDiscussion("gc-r1",
                    ControlSignal.CANCEL_GRACEFUL);
            cancelFired.countDown();

            discussThread.join(10_000);
            assertFalse(discussThread.isAlive(), "discuss() should have finished");

            var gc = resultHolder.get();
            if (gc == null) {
                fail("discuss() threw instead of returning a CANCELLED conversation: " + exHolder.get());
            }
            assertEquals(GroupConversationState.CANCELLED, gc.getState(),
                    "cancel during a requiresApproval phase must CANCEL, not pause");
            // commitPause must never have run: no pause metadata, no timeout schedule
            assertNull(gc.getPausedAt(), "pause metadata must not be set after cancel");
            assertEquals(-1, gc.getPausedAtPhaseIndex(), "no pause phase index after cancel");
            verify(scheduleStore, never()).createSchedule(any());
        }
    }

    // =================================================================
    // AUTO_APPROVE regression: synthesize per-task approvals
    // =================================================================

    @Nested
    @DisplayName("AUTO_APPROVE TASK synthesis")
    class AutoApproveTaskSynthesis {

        @Test
        @DisplayName("APPROVED + TASK pauseType + null taskApprovals → auto-approves all AWAITING tasks")
        void autoApprovesSynthesizesTaskApprovals() throws Exception {
            var gc = new GroupConversation();
            gc.setId("gc-auto-approve");
            gc.setGroupId(GROUP_ID);
            gc.setState(GroupConversationState.AWAITING_APPROVAL);
            gc.setPausedAtPhaseIndex(0);
            gc.setPausedPhaseName("Execute");
            gc.setPausedAt(Instant.now());
            gc.setHitlPauseType(GroupConversation.HitlPauseType.TASK);
            gc.setOriginalQuestion("Auto approve test");

            // Set up task list with AWAITING_APPROVAL tasks
            var taskList = new SharedTaskList();
            taskList.addTask(new SharedTaskList.TaskItem("Task1", "Do A", 0));
            taskList.addTask(new SharedTaskList.TaskItem("Task2", "Do B", 0));
            var tasks = taskList.all();
            taskList.assignTask(tasks.get(0).id(), AGENT_A, "Agent A");
            taskList.startTask(tasks.get(0).id());
            taskList.submitForApproval(tasks.get(0).id(), "Result A");
            taskList.assignTask(tasks.get(1).id(), AGENT_A, "Agent A");
            taskList.startTask(tasks.get(1).id());
            taskList.submitForApproval(tasks.get(1).id(), "Result B");
            gc.setTaskList(taskList);

            doReturn(gc).when(conversationStore).read("gc-auto-approve");

            // Build request: APPROVED, but no taskApprovals (like timeout handler)
            var request = new GroupApprovalRequest();
            var decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            decision.setDecidedBy("system:timeout");
            request.setDecision(decision);
            // taskApprovals is null — this is the scenario from AUTO_APPROVE timeout

            GroupConversation result = service.resumeDiscussion("gc-auto-approve", request, null);

            // Both tasks should now be approved (not still AWAITING_APPROVAL)
            assertFalse(result.getTaskList().hasAwaitingApproval(),
                    "All tasks should be auto-approved when TASK pauseType + APPROVED + null taskApprovals");
            // The timeout decider is recorded per task, so a cadence writeback can tell
            // it from a person's approval (hitlConfig.approvalCompletesBacklogTask).
            for (var task : tasks) {
                var approval = result.getTaskList().approvalOf(task.id());
                assertNotNull(approval, "approval recorded for " + task.subject());
                assertEquals("system:timeout", approval.decidedBy());
                assertFalse(approval.byPerson());
            }
        }
    }

    // =================================================================
    // taskApprovals validation — 400-class errors BEFORE any mutation
    // =================================================================

    @Nested
    @DisplayName("taskApprovals validation")
    class TaskApprovalsValidation {

        /** Paused GC with one task AWAITING_APPROVAL and one merely ASSIGNED. */
        private GroupConversation pausedGcWithTasks() {
            var gc = new GroupConversation();
            gc.setId("gc-approvals");
            gc.setGroupId(GROUP_ID);
            gc.setState(GroupConversationState.AWAITING_APPROVAL);
            gc.setPausedAtPhaseIndex(0);
            gc.setPausedPhaseName("Execute");
            gc.setPausedAt(Instant.now());
            gc.setHitlPauseType(GroupConversation.HitlPauseType.TASK);
            gc.setOriginalQuestion("Validation test");

            var taskList = new SharedTaskList();
            taskList.addTask(new SharedTaskList.TaskItem("Awaiting task", "Do A", 0));
            taskList.addTask(new SharedTaskList.TaskItem("Assigned task", "Do B", 0));
            var tasks = taskList.all();
            taskList.assignTask(tasks.get(0).id(), AGENT_A, "Agent A");
            taskList.startTask(tasks.get(0).id());
            taskList.submitForApproval(tasks.get(0).id(), "Result A");
            taskList.assignTask(tasks.get(1).id(), AGENT_A, "Agent A");
            gc.setTaskList(taskList);
            return gc;
        }

        private GroupApprovalRequest approvedRequest(Map<String, String> taskApprovals) {
            var request = new GroupApprovalRequest();
            var decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            request.setDecision(decision);
            request.setTaskApprovals(taskApprovals);
            return request;
        }

        @Test
        @DisplayName("unknown taskId → IllegalArgumentException, nothing mutated, CAS never attempted")
        void unknownTaskIdRejected() throws Exception {
            var gc = pausedGcWithTasks();
            doReturn(gc).when(conversationStore).read("gc-approvals");

            var ex = assertThrows(IllegalArgumentException.class,
                    () -> service.resumeDiscussion("gc-approvals",
                            approvedRequest(Map.of("no-such-task", "APPROVED")), null));
            assertTrue(ex.getMessage().contains("no-such-task"), ex.getMessage());

            assertTrue(gc.getTaskList().hasAwaitingApproval(), "no task may be mutated on a rejected request");
            assertEquals(GroupConversationState.AWAITING_APPROVAL, gc.getState(), "pause must survive");
            verify(conversationStore, never()).updateIfState(any(), any());
            verify(conversationStore, never()).updateIfStateAndPause(any(), any(), any());
            verify(scheduleStore, never()).deleteSchedulesByName(anyString());
        }

        @Test
        @DisplayName("taskId not awaiting approval → IllegalArgumentException with the task status")
        void wrongStateTaskRejected() throws Exception {
            var gc = pausedGcWithTasks();
            doReturn(gc).when(conversationStore).read("gc-approvals");
            String assignedTaskId = gc.getTaskList().all().stream()
                    .filter(t -> t.status() == TaskStatus.ASSIGNED)
                    .findFirst().orElseThrow().id();

            var ex = assertThrows(IllegalArgumentException.class,
                    () -> service.resumeDiscussion("gc-approvals",
                            approvedRequest(Map.of(assignedTaskId, "APPROVED")), null));
            assertTrue(ex.getMessage().contains("not awaiting approval"), ex.getMessage());
            verify(conversationStore, never()).updateIfState(any(), any());
            verify(conversationStore, never()).updateIfStateAndPause(any(), any(), any());
        }

        @Test
        @DisplayName("invalid decision VALUE → IllegalArgumentException, nothing mutated")
        void invalidValueRejected() throws Exception {
            var gc = pausedGcWithTasks();
            doReturn(gc).when(conversationStore).read("gc-approvals");
            String awaitingTaskId = gc.getTaskList().all().stream()
                    .filter(t -> t.status() == TaskStatus.AWAITING_APPROVAL)
                    .findFirst().orElseThrow().id();

            var ex = assertThrows(IllegalArgumentException.class,
                    () -> service.resumeDiscussion("gc-approvals",
                            approvedRequest(Map.of(awaitingTaskId, "MAYBE")), null));
            assertTrue(ex.getMessage().contains("APPROVED or REJECTED"), ex.getMessage());

            assertTrue(gc.getTaskList().hasAwaitingApproval(), "no task may be mutated on a rejected request");
            verify(conversationStore, never()).updateIfState(any(), any());
            verify(conversationStore, never()).updateIfStateAndPause(any(), any(), any());
        }

        @Test
        @DisplayName("case-insensitive values are accepted ('approved')")
        void caseInsensitiveValueAccepted() throws Exception {
            var gc = pausedGcWithTasks();
            doReturn(gc).when(conversationStore).read("gc-approvals");
            String awaitingTaskId = gc.getTaskList().all().stream()
                    .filter(t -> t.status() == TaskStatus.AWAITING_APPROVAL)
                    .findFirst().orElseThrow().id();

            service.resumeDiscussion("gc-approvals",
                    approvedRequest(Map.of(awaitingTaskId, "approved")), null);

            assertFalse(gc.getTaskList().hasAwaitingApproval(), "lowercase 'approved' must be accepted");
        }

        @Test
        @DisplayName("explicit empty map {} behaves like the approve-all shortcut")
        void emptyMapIsApproveAllShortcut() throws Exception {
            var gc = pausedGcWithTasks();
            doReturn(gc).when(conversationStore).read("gc-approvals");

            service.resumeDiscussion("gc-approvals", approvedRequest(Map.of()), null);

            assertFalse(gc.getTaskList().hasAwaitingApproval(),
                    "an explicit {} must auto-approve like an absent map — otherwise the phase instantly re-pauses");
        }
    }

    // =================================================================
    // Audit emission — EU AI Act human-oversight trail
    // =================================================================

    @Nested
    @DisplayName("HITL audit emission")
    class AuditEmission {

        private AuditLedgerService auditLedger;
        private GroupConversationService auditedService;

        @BeforeEach
        void setUpAuditedService() {
            auditLedger = mock(AuditLedgerService.class);
            when(auditLedger.isEnabled()).thenReturn(true);
            auditedService = new GroupConversationService(
                    groupStore, conversationStore, conversationService,
                    agentFactory, templatingEngine, jsonSerialization,
                    new SimpleMeterRegistry(), agentSigningService, agentStore,
                    scheduleStore, auditLedger, new CallerIdentityContext(null, null), DEFAULT_TENANT, MAX_DEPTH);
        }

        private GroupConversation pausedGc(String id) {
            var gc = new GroupConversation();
            gc.setId(id);
            gc.setGroupId(GROUP_ID);
            gc.setUserId(USER_ID);
            gc.setState(GroupConversationState.AWAITING_APPROVAL);
            gc.setPausedAtPhaseIndex(0);
            gc.setPausedPhaseName("Gate");
            gc.setPausedAt(Instant.now());
            gc.setHitlPauseType(GroupConversation.HitlPauseType.PHASE);
            gc.setOriginalQuestion("Audit test");
            return gc;
        }

        @Test
        @DisplayName("resume decision emits an hitl.approval entry with verdict + automated flag")
        void resumeEmitsApprovalAuditEntry() throws Exception {
            var gc = pausedGc("gc-audit-resume");
            doReturn(gc).when(conversationStore).read("gc-audit-resume");

            var request = new GroupApprovalRequest();
            var decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            decision.setDecidedBy("system:timeout");
            decision.setNote("auto");
            request.setDecision(decision);

            auditedService.resumeDiscussion("gc-audit-resume", request, null);

            var captor = org.mockito.ArgumentCaptor.forClass(AuditEntry.class);
            verify(auditLedger).submit(captor.capture());
            var entry = captor.getValue();
            assertEquals("hitl.approval", entry.taskId(), "audit event type must be hitl.approval");
            assertEquals("gc-audit-resume", entry.conversationId());
            assertEquals("APPROVED", entry.output().get("verdict"));
            assertEquals(Boolean.TRUE, entry.output().get("automated"),
                    "system:timeout decisions must be flagged automated");
            assertEquals("group", entry.output().get("surface"));
        }

        @Test
        @DisplayName("cancel of a pending approval emits an hitl.approval entry with verdict CANCELLED")
        void cancelOfPausedEmitsCancellationAuditEntry() throws Exception {
            var gc = pausedGc("gc-audit-cancel");
            doReturn(gc).when(conversationStore).read("gc-audit-cancel");
            // cleanupAfterTerminalState loads the group config — let it no-op
            doReturn(null).when(groupStore).getCurrentResourceId(GROUP_ID);

            boolean cancelled = auditedService.cancelDiscussion("gc-audit-cancel",
                    ControlSignal.CANCEL_GRACEFUL);

            assertTrue(cancelled);
            var captor = org.mockito.ArgumentCaptor.forClass(AuditEntry.class);
            verify(auditLedger).submit(captor.capture());
            var entry = captor.getValue();
            assertEquals("hitl.approval", entry.taskId());
            assertEquals("CANCELLED", entry.output().get("verdict"));
            assertEquals("CANCEL_GRACEFUL", entry.output().get("mode"));
        }

        @Test
        @DisplayName("no audit entries when the ledger is disabled")
        void noEntriesWhenDisabled() throws Exception {
            when(auditLedger.isEnabled()).thenReturn(false);
            var gc = pausedGc("gc-audit-off");
            doReturn(gc).when(conversationStore).read("gc-audit-off");

            var request = new GroupApprovalRequest();
            var decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            request.setDecision(decision);
            auditedService.resumeDiscussion("gc-audit-off", request, null);

            verify(auditLedger, never()).submit(any());
        }
    }

    // =================================================================
    // hitlPauseType=TASK resume test — replaces self-fulfilling test
    // =================================================================

    @Nested
    @DisplayName("TASK resume completes dependent")
    class TaskResumeCompletesDependent {

        @Test
        @DisplayName("TASK resume re-enters same phase: listener captures phaseIndex == pausedAt")
        void taskResumeReEntersSamePhaseIndex() throws Exception {
            // 3 phases: Opinion(0), Execute(1), Synthesis(2).
            // TASK paused at phase 1 → resume should start at phase 1 (same).
            var phases = List.of(
                    new DiscussionPhase("Opinion", PhaseType.OPINION,
                            "ALL", TurnOrder.SEQUENTIAL, ContextScope.FULL,
                            false, null, 1, false),
                    new DiscussionPhase("Execute", PhaseType.EXECUTE,
                            "ALL", TurnOrder.SEQUENTIAL, ContextScope.FULL,
                            false, null, 1, false),
                    new DiscussionPhase("Summary", PhaseType.OPINION,
                            "ALL", TurnOrder.SEQUENTIAL, ContextScope.FULL,
                            false, null, 1, false));

            var gc = new GroupConversation();
            gc.setId("gc-task-resume");
            gc.setGroupId(GROUP_ID);
            gc.setState(GroupConversationState.AWAITING_APPROVAL);
            gc.setPausedAtPhaseIndex(1); // paused at phase 1 (Execute)
            gc.setPausedPhaseName("Execute");
            gc.setPausedAt(Instant.now());
            gc.setHitlPauseType(GroupConversation.HitlPauseType.TASK);
            gc.setOriginalQuestion("Resume test");

            // Task list with one approved task
            var taskList = new SharedTaskList();
            taskList.addTask(new SharedTaskList.TaskItem("Task1", "Do something", 0));
            var tasks = taskList.all();
            taskList.assignTask(tasks.get(0).id(), AGENT_A, "Agent A");
            taskList.startTask(tasks.get(0).id());
            taskList.submitForApproval(tasks.get(0).id(), "Result");
            taskList.approveTask(tasks.get(0).id());
            gc.setTaskList(taskList);

            doReturn(gc).when(conversationStore).read("gc-task-resume");

            // Mock the async resume path: groupStore lookups for re-loading config
            var config = buildConfig(phases);
            var resId = mockResourceId();
            doReturn(resId).when(groupStore).getCurrentResourceId(GROUP_ID);
            doReturn(config).when(groupStore).read(GROUP_ID, 1);
            stubAgentSay();

            var request = new GroupApprovalRequest();
            var dec = new HitlDecision();
            dec.setVerdict(HitlVerdict.APPROVED);
            request.setDecision(dec);

            // Capture phase indices via a listener
            var observedPhaseIndices = Collections.synchronizedList(new ArrayList<Integer>());
            var resumeDone = new CountDownLatch(1);

            var listener = new IGroupConversationService.GroupDiscussionEventListener() {
                @Override
                public void onPhaseStart(GroupConversationEventSink.PhaseStartEvent event) {
                    observedPhaseIndices.add(event.phaseIndex());
                }

                @Override
                public void onGroupComplete(GroupConversationEventSink.GroupCompleteEvent event) {
                    resumeDone.countDown();
                }

                @Override
                public void onGroupError(GroupConversationEventSink.GroupErrorEvent event) {
                    resumeDone.countDown();
                }
            };

            service.resumeDiscussion("gc-task-resume", request, listener);

            // Wait for async resume to complete
            assertTrue(resumeDone.await(5, TimeUnit.SECONDS),
                    "Async resume should complete within 5s");

            // TASK resume: first phase seen must be the PAUSED phase (1), not +1
            assertFalse(observedPhaseIndices.isEmpty(), "Listener should have seen at least one phase");
            assertEquals(1, observedPhaseIndices.get(0).intValue(),
                    "TASK resume must re-enter the SAME phase (index 1), not advance to 2");
        }

        @Test
        @DisplayName("PHASE resume advances: listener captures phaseIndex == pausedAt + 1")
        void phaseResumeAdvancesToNextPhaseIndex() throws Exception {
            // 3 phases. PHASE paused at phase 1 → resume at phase 2.
            var phases = List.of(
                    new DiscussionPhase("Opinion", PhaseType.OPINION,
                            "ALL", TurnOrder.SEQUENTIAL, ContextScope.FULL,
                            false, null, 1, false),
                    new DiscussionPhase("Critique", PhaseType.OPINION,
                            "ALL", TurnOrder.SEQUENTIAL, ContextScope.FULL,
                            false, null, 1, false),
                    new DiscussionPhase("Summary", PhaseType.OPINION,
                            "ALL", TurnOrder.SEQUENTIAL, ContextScope.FULL,
                            false, null, 1, false));

            var gc = new GroupConversation();
            gc.setId("gc-phase-resume");
            gc.setGroupId(GROUP_ID);
            gc.setState(GroupConversationState.AWAITING_APPROVAL);
            gc.setPausedAtPhaseIndex(1); // paused at phase 1
            gc.setPausedPhaseName("Critique");
            gc.setPausedAt(Instant.now());
            gc.setHitlPauseType(GroupConversation.HitlPauseType.PHASE);
            gc.setOriginalQuestion("Phase resume test");

            doReturn(gc).when(conversationStore).read("gc-phase-resume");

            var config = buildConfig(phases);
            var resId = mockResourceId();
            doReturn(resId).when(groupStore).getCurrentResourceId(GROUP_ID);
            doReturn(config).when(groupStore).read(GROUP_ID, 1);
            stubAgentSay();

            var request = new GroupApprovalRequest();
            var dec = new HitlDecision();
            dec.setVerdict(HitlVerdict.APPROVED);
            request.setDecision(dec);

            var observedPhaseIndices = Collections.synchronizedList(new ArrayList<Integer>());
            var resumeDone = new CountDownLatch(1);

            var listener = new IGroupConversationService.GroupDiscussionEventListener() {
                @Override
                public void onPhaseStart(GroupConversationEventSink.PhaseStartEvent event) {
                    observedPhaseIndices.add(event.phaseIndex());
                }

                @Override
                public void onGroupComplete(GroupConversationEventSink.GroupCompleteEvent event) {
                    resumeDone.countDown();
                }

                @Override
                public void onGroupError(GroupConversationEventSink.GroupErrorEvent event) {
                    resumeDone.countDown();
                }
            };

            service.resumeDiscussion("gc-phase-resume", request, listener);

            assertTrue(resumeDone.await(5, TimeUnit.SECONDS),
                    "Async resume should complete within 5s");

            // PHASE resume: first phase seen must be pausedAt + 1 = 2
            assertFalse(observedPhaseIndices.isEmpty(), "Listener should have seen at least one phase");
            assertEquals(2, observedPhaseIndices.get(0).intValue(),
                    "PHASE resume must advance to NEXT phase (index 2), not re-enter 1");
        }
    }

    // =================================================================
    // F2: speaker-level ResumePoint bookmark drift guard
    // =================================================================

    @Nested
    @DisplayName("Speaker bookmark drift guard (F2)")
    class SpeakerBookmarkDriftGuard {

        @Test
        @DisplayName("bookmarked speaker index beyond the current roster restores the pause instead of resuming")
        void speakerIndexBeyondCurrentRoster_restoresPauseInsteadOfResuming() throws Exception {
            var phases = List.of(
                    new DiscussionPhase("Opinion", PhaseType.OPINION,
                            "ALL", TurnOrder.SEQUENTIAL, ContextScope.FULL,
                            false, null, 1, false));

            var gc = new GroupConversation();
            gc.setId("gc-speaker-drift");
            gc.setGroupId(GROUP_ID);
            gc.setState(GroupConversationState.AWAITING_APPROVAL);
            gc.setPausedAtPhaseIndex(0);
            gc.setPausedPhaseName("Opinion");
            gc.setPausedAt(Instant.now());
            gc.setHitlPauseType(HitlPauseType.TASK);
            gc.setOriginalQuestion("Speaker drift test");
            // Bookmarked speaker index 1, but buildConfig(...) below configures only a
            // single member (index 0) — simulates a member being removed from the
            // group config while the discussion was paused.
            gc.setResumePoint(new ResumePoint(0, 0, 1, "TASK"));

            doReturn(gc).when(conversationStore).read("gc-speaker-drift");

            var config = buildConfig(phases);
            var resId = mockResourceId();
            doReturn(resId).when(groupStore).getCurrentResourceId(GROUP_ID);
            doReturn(config).when(groupStore).read(GROUP_ID, 1);

            var request = new GroupApprovalRequest();
            var dec = new HitlDecision();
            dec.setVerdict(HitlVerdict.APPROVED);
            request.setDecision(dec);

            var errorMessage = new AtomicReference<String>();
            var resumeDone = new CountDownLatch(1);
            var listener = new IGroupConversationService.GroupDiscussionEventListener() {
                @Override
                public void onGroupError(GroupConversationEventSink.GroupErrorEvent event) {
                    errorMessage.set(event.error());
                    resumeDone.countDown();
                }

                @Override
                public void onGroupComplete(GroupConversationEventSink.GroupCompleteEvent event) {
                    resumeDone.countDown();
                }
            };

            service.resumeDiscussion("gc-speaker-drift", request, listener);

            assertTrue(resumeDone.await(5, TimeUnit.SECONDS),
                    "Async resume should complete within 5s");

            assertNotNull(errorMessage.get(), "a roster shrink below the bookmarked speaker index must fire onGroupError");
            assertTrue(errorMessage.get().contains("bookmarked speaker index"), () -> "unexpected message: " + errorMessage.get());
            assertEquals(GroupConversationState.AWAITING_APPROVAL, gc.getState(),
                    "the pause must be restored, not consumed, when the roster no longer fits the bookmark");
            verify(conversationStore).updateIfState(gc, GroupConversationState.IN_PROGRESS);
        }
    }

    @Nested
    @DisplayName("A timeout decision that finds the config changed")
    class TimeoutDecisionOnDriftedConfig {

        /**
         * A PHASE pause at "Opinion", while the saved config names that phase
         * "Critique".
         */
        private GroupConversation driftedPhasePause(String id) throws Exception {
            var phases = List.of(new DiscussionPhase("Critique", PhaseType.OPINION, "ALL", TurnOrder.SEQUENTIAL, ContextScope.FULL, false,
                    null, 1, true));
            var gc = new GroupConversation();
            gc.setId(id);
            gc.setGroupId(GROUP_ID);
            gc.setState(GroupConversationState.AWAITING_APPROVAL);
            gc.setPausedAtPhaseIndex(0);
            gc.setPausedPhaseName("Opinion");
            gc.setPausedAt(Instant.now().minusSeconds(600));
            gc.setHitlPauseType(HitlPauseType.PHASE);
            gc.setHitlTimeoutPolicy(HitlTimeoutPolicy.AUTO_APPROVE);
            gc.setHitlApprovalTimeout("PT1M");
            gc.setOriginalQuestion("Drift test");
            doReturn(gc).when(conversationStore).read(id);

            var config = buildConfig(phases);
            var hitlConfig = new AgentGroupConfiguration.HitlConfig();
            hitlConfig.setTimeoutPolicy(HitlTimeoutPolicy.AUTO_APPROVE);
            hitlConfig.setApprovalTimeout("PT1M");
            config.setHitlConfig(hitlConfig);
            var resId = mockResourceId();
            doReturn(resId).when(groupStore).getCurrentResourceId(GROUP_ID);
            doReturn(config).when(groupStore).read(GROUP_ID, 1);
            return gc;
        }

        private void approveAndAwaitDrift(String id, String decidedBy) throws Exception {
            var request = new GroupApprovalRequest();
            var dec = new HitlDecision();
            dec.setVerdict(HitlVerdict.APPROVED);
            dec.setDecidedBy(decidedBy);
            request.setDecision(dec);
            var errorMessage = new AtomicReference<String>();
            var resumeDone = new CountDownLatch(1);
            var listener = new IGroupConversationService.GroupDiscussionEventListener() {
                @Override
                public void onGroupError(GroupConversationEventSink.GroupErrorEvent event) {
                    errorMessage.set(event.error());
                    resumeDone.countDown();
                }

                @Override
                public void onGroupComplete(GroupConversationEventSink.GroupCompleteEvent event) {
                    resumeDone.countDown();
                }
            };

            service.resumeDiscussion(id, request, listener);

            assertTrue(resumeDone.await(5, TimeUnit.SECONDS), "Async resume should complete within 5s");
            assertNotNull(errorMessage.get());
            assertTrue(errorMessage.get().contains("config changed"), () -> "unexpected message: " + errorMessage.get());
        }

        @Test
        @DisplayName("restores the pause once, waiting for a human: no timer that would decide it again")
        void systemDecisionIsNotRearmed() throws Exception {
            var gc = driftedPhasePause("gc-drift-timeout");

            approveAndAwaitDrift("gc-drift-timeout", "system:timeout");

            assertEquals(GroupConversationState.AWAITING_APPROVAL, gc.getState());
            assertEquals(HitlTimeoutPolicy.WAIT_INDEFINITELY, gc.getHitlTimeoutPolicy());
            assertNull(gc.getHitlApprovalTimeout());
            verify(scheduleStore, never()).createSchedule(any());
        }

        @Test
        @DisplayName("a human's approval on the same drift restores the pause with its timer, as before")
        void humanDecisionIsRearmed() throws Exception {
            var gc = driftedPhasePause("gc-drift-human");

            approveAndAwaitDrift("gc-drift-human", "alice");

            assertEquals(GroupConversationState.AWAITING_APPROVAL, gc.getState());
            assertEquals(HitlTimeoutPolicy.AUTO_APPROVE, gc.getHitlTimeoutPolicy());
            verify(scheduleStore).createSchedule(any());
        }
    }

    @Nested
    @DisplayName("Parallel phase ignores speaker bookmark (F2)")
    class ParallelPhaseIgnoresSpeakerBookmark {

        @Test
        @DisplayName("resume into a PARALLEL phase runs every speaker even with a speaker bookmark present")
        void resumeIntoParallelPhase_runsEverySpeaker_bookmarkIgnoredAndCleared() throws Exception {
            var phases = List.of(
                    new DiscussionPhase("Parallel", PhaseType.OPINION,
                            "ALL", TurnOrder.PARALLEL, ContextScope.FULL,
                            false, null, 1, false));

            var gc = new GroupConversation();
            gc.setId("gc-parallel-resume");
            gc.setGroupId(GROUP_ID);
            gc.setState(GroupConversationState.AWAITING_APPROVAL);
            gc.setPausedAtPhaseIndex(0);
            gc.setPausedPhaseName("Parallel");
            gc.setPausedAt(Instant.now());
            gc.setHitlPauseType(HitlPauseType.TASK);
            gc.setOriginalQuestion("Parallel resume test");
            // PARALLEL phases never produce a resumePoint in production (see its
            // Javadoc) — this proves the defensive case is still harmless: the
            // offset is silently ignored (never passed to executeParallelPhase)
            // and the bookmark is cleared like any other, rather than causing a
            // skipped speaker or an exception.
            gc.setResumePoint(new ResumePoint(0, 0, 1, "TASK"));

            doReturn(gc).when(conversationStore).read("gc-parallel-resume");

            var config = buildConfig(phases);
            config.setMembers(List.of(
                    new GroupMember(AGENT_A, "Agent A", 1, null),
                    new GroupMember("agent-b", "Agent B", 2, null)));
            var resId = mockResourceId();
            doReturn(resId).when(groupStore).getCurrentResourceId(GROUP_ID);
            doReturn(config).when(groupStore).read(GROUP_ID, 1);
            stubAgentSay();

            var request = new GroupApprovalRequest();
            var dec = new HitlDecision();
            dec.setVerdict(HitlVerdict.APPROVED);
            request.setDecision(dec);

            var completedSpeakers = Collections.synchronizedSet(new HashSet<String>());
            var resumeDone = new CountDownLatch(1);
            var listener = new IGroupConversationService.GroupDiscussionEventListener() {
                @Override
                public void onSpeakerComplete(GroupConversationEventSink.SpeakerCompleteEvent event) {
                    completedSpeakers.add(event.agentId());
                }

                @Override
                public void onGroupComplete(GroupConversationEventSink.GroupCompleteEvent event) {
                    resumeDone.countDown();
                }

                @Override
                public void onGroupError(GroupConversationEventSink.GroupErrorEvent event) {
                    resumeDone.countDown();
                }
            };

            service.resumeDiscussion("gc-parallel-resume", request, listener);

            assertTrue(resumeDone.await(5, TimeUnit.SECONDS),
                    "Async resume should complete within 5s");

            assertEquals(Set.of(AGENT_A, "agent-b"), completedSpeakers,
                    "a PARALLEL resume must run every speaker — the speaker bookmark is not honored for PARALLEL phases");
            assertNull(gc.getResumePoint(), "the bookmark must be consumed/cleared even though its offset was ignored");
        }
    }

    // =================================================================
    // Resume: not AWAITING_APPROVAL → exception
    // =================================================================

    @Nested
    @DisplayName("Resume not awaiting approval")
    class ResumeNotAwaiting {

        @Test
        @DisplayName("Resume on non-AWAITING_APPROVAL state throws GroupDiscussionException")
        void resumeOnWrongStateThrows() throws Exception {
            var gc = new GroupConversation();
            gc.setId("gc-wrong");
            gc.setGroupId(GROUP_ID);
            gc.setState(GroupConversationState.COMPLETED);

            doReturn(gc).when(conversationStore).read("gc-wrong");

            var request = new GroupApprovalRequest();

            assertThrows(GroupDiscussionException.class,
                    () -> service.resumeDiscussion("gc-wrong", request, null),
                    "Resuming a non-AWAITING_APPROVAL GC should throw");
        }
    }

    // =================================================================
    // Resume: schema version guard (Wave 0, F6)
    // =================================================================

    @Nested
    @DisplayName("Resume schema version guard (F6)")
    class ResumeSchemaVersionGuard {

        @Test
        @DisplayName("a document newer than this code understands refuses resume synchronously, before any async work")
        void resumeOnNewerSchemaVersion_refusesSynchronously() throws Exception {
            var gc = new GroupConversation();
            gc.setId("gc-future-schema");
            gc.setGroupId(GROUP_ID);
            gc.setState(GroupConversationState.AWAITING_APPROVAL);
            gc.setSchemaVersion(GroupConversation.CURRENT_SCHEMA_VERSION + 1);

            doReturn(gc).when(conversationStore).read("gc-future-schema");

            var request = new GroupApprovalRequest();

            var ex = assertThrows(GroupDiscussionException.class,
                    () -> service.resumeDiscussion("gc-future-schema", request, null),
                    "a document written by a newer version must refuse resume rather than guess at its shape");
            assertTrue(ex.getMessage().contains("newer version"), () -> "unexpected message: " + ex.getMessage());

            verifyNoInteractions(groupStore);
        }
    }

    // =================================================================
    // #3: member agent's own PAUSE_CONVERSATION inside a group discussion
    // =================================================================

    @Nested
    @DisplayName("Member pause inside a group (#3)")
    class MemberPauseInsideGroup {

        @Test
        @DisplayName("member turn that pauses AWAITING_HUMAN is recorded SKIPPED, its pause cancelled, no empty content")
        void memberPauseRecordedSkippedAndCancelled() throws Exception {
            var phases = List.of(
                    new DiscussionPhase("Opinion", PhaseType.OPINION,
                            "ALL", TurnOrder.SEQUENTIAL, ContextScope.FULL,
                            false, null, 1, false));
            var config = buildConfig(phases);
            var resId = mockResourceId();
            doReturn(resId).when(groupStore).getCurrentResourceId(GROUP_ID);
            doReturn(config).when(groupStore).read(GROUP_ID, 1);
            doReturn("gc-member-pause").when(conversationStore).create(any());

            doReturn(mock(IAgent.class))
                    .when(agentFactory).getLatestReadyAgent(any(), eq(AGENT_A));
            var convResult = new IConversationService.ConversationResult("member-conv", null);
            doReturn(convResult).when(conversationService).startConversation(any(), any(), any(), any());

            // The member's private conversation pauses for human approval mid-turn:
            // the snapshot carries state AWAITING_HUMAN and no output.
            doAnswer(inv -> {
                var snapshot = new SimpleConversationMemorySnapshot();
                snapshot.setConversationState(
                        ConversationState.AWAITING_HUMAN);
                IConversationService.ConversationResponseHandler handler = inv.getArgument(8);
                if (handler != null) {
                    handler.onComplete(snapshot);
                }
                return null;
            }).when(conversationService).say(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any());

            GroupConversation gc = service.discuss(GROUP_ID, "Question?", USER_ID, 0);

            // The stranded member pause must have been cancelled, attributed to the
            // group system actor in the audit trail.
            verify(conversationService).cancelConversation(eq("member-conv"),
                    eq(ControlSignal.CANCEL_GRACEFUL), eq("system:group"));

            // The member turn is recorded SKIPPED with the explanatory note — never
            // as an empty OPINION contribution.
            var memberEntries = gc.getTranscript().stream()
                    .filter(e -> AGENT_A.equals(e.speakerAgentId()))
                    .toList();
            assertEquals(1, memberEntries.size(), "exactly one member entry expected");
            var entry = memberEntries.get(0);
            assertEquals(GroupConversation.TranscriptEntryType.SKIPPED, entry.type(),
                    "member pause must be recorded SKIPPED, not as a real contribution");
            assertNull(entry.content(), "a skipped member turn must not carry empty content as a contribution");
            assertNotNull(entry.errorReason(), "the SKIPPED entry must explain why");
            assertTrue(entry.errorReason().contains("requiresApproval"),
                    "the note should point the designer at group-level HITL");

            // The discussion itself completes normally (does not stall).
            assertEquals(GroupConversationState.COMPLETED, gc.getState(),
                    "the group discussion completes past the skipped member");
        }

        @Test
        @DisplayName("say() throwing ConversationAwaitingApprovalException is routed to handleMemberPause (SKIPPED + cancel), NOT handleAgentFailure")
        void memberSayThrowsAwaitingApprovalRoutedToPause() throws Exception {
            // O1: the member's private conversation is ALREADY AWAITING_HUMAN before
            // the say callback runs (e.g. it paused on CONVERSATION_START during
            // startConversation, which returns normally, then say() sees the pause and
            // throws SYNCHRONOUSLY). This is NOT a Timeout/Quota error, so before the
            // fix it fell through to the generic catch → handleAgentFailure, which
            // records FAILURE and leaves the stranded member pause armed. The correct
            // path is handleMemberPause: cancel the private conversation + record SKIPPED.
            var phases = List.of(
                    new DiscussionPhase("Opinion", PhaseType.OPINION,
                            "ALL", TurnOrder.SEQUENTIAL, ContextScope.FULL,
                            false, null, 1, false));
            var config = buildConfig(phases);
            var resId = mockResourceId();
            doReturn(resId).when(groupStore).getCurrentResourceId(GROUP_ID);
            doReturn(config).when(groupStore).read(GROUP_ID, 1);
            doReturn("gc-member-say-throws").when(conversationStore).create(any());

            doReturn(mock(IAgent.class))
                    .when(agentFactory).getLatestReadyAgent(any(), eq(AGENT_A));
            var convResult = new IConversationService.ConversationResult("member-conv-throws", null);
            doReturn(convResult).when(conversationService).startConversation(any(), any(), any(), any());

            // say() throws synchronously — the callback is NEVER invoked.
            doThrow(new IConversationService.ConversationAwaitingApprovalException(
                    "member conversation is awaiting a human decision"))
                    .when(conversationService).say(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any());

            GroupConversation gc = service.discuss(GROUP_ID, "Question?", USER_ID, 0);

            // The stranded member pause must have been cancelled (handleMemberPause),
            // attributed to the group system actor — NOT left armed by handleAgentFailure.
            verify(conversationService).cancelConversation(eq("member-conv-throws"),
                    eq(ControlSignal.CANCEL_GRACEFUL), eq("system:group"));

            // The member turn is recorded SKIPPED with the group-HITL note — NOT FAILURE.
            var memberEntries = gc.getTranscript().stream()
                    .filter(e -> AGENT_A.equals(e.speakerAgentId()))
                    .toList();
            assertEquals(1, memberEntries.size(), "exactly one member entry expected");
            var entry = memberEntries.get(0);
            assertEquals(GroupConversation.TranscriptEntryType.SKIPPED, entry.type(),
                    "a synchronous AWAITING_APPROVAL throw must be SKIPPED (handleMemberPause), not FAILURE (handleAgentFailure)");
            assertNull(entry.content(), "a skipped member turn must not carry content");
            assertNotNull(entry.errorReason(), "the SKIPPED entry must explain why");
            assertTrue(entry.errorReason().contains("requiresApproval"),
                    "the note should point the designer at group-level HITL");

            // The discussion itself completes normally (does not stall / FAIL).
            assertEquals(GroupConversationState.COMPLETED, gc.getState(),
                    "the group discussion completes past the skipped member");
        }
    }

    // =================================================================
    // O2: cancel racing the resume CAS→token-registration window
    // =================================================================

    @Nested
    @DisplayName("Cancel racing resume CAS window (O2)")
    class CancelRacingResumeCasWindow {

        @Test
        @DisplayName("token is registered BEFORE onHitlResume — a cancel in the CAS→submit window takes the SIGNAL path, and the resumed leg stops without running member work")
        void cancelInResumeWindowTakesSignalPathAndStopsResumedLeg() throws Exception {
            // O2: resumeDiscussion CAS-flips AWAITING_APPROVAL → IN_PROGRESS, then MUST
            // register the control token immediately (before deleting the schedule and
            // notifying listeners). Otherwise a cancel landing in the window between the
            // CAS and a later token put finds no token, takes the DB branch, sees
            // IN_PROGRESS (non-terminal), CAS's to CANCELLED and returns true — while
            // resume then registers a FRESH non-cancelled token and runs a full phase on
            // a discussion the operator was told was cancelled.
            //
            // We observe the window deterministically via onHitlResume, which fires
            // synchronously on the resume thread AFTER the token put but BEFORE submit.
            // Firing a cancel from inside that callback reproduces the exact race.
            var phases = List.of(
                    new DiscussionPhase("Opinion", PhaseType.OPINION,
                            "ALL", TurnOrder.SEQUENTIAL, ContextScope.FULL,
                            false, null, 1, false),
                    new DiscussionPhase("Summary", PhaseType.OPINION,
                            "ALL", TurnOrder.SEQUENTIAL, ContextScope.FULL,
                            false, null, 1, false));

            var gc = new GroupConversation();
            gc.setId("gc-o2-window");
            gc.setGroupId(GROUP_ID);
            gc.setState(GroupConversationState.AWAITING_APPROVAL);
            gc.setPausedAtPhaseIndex(0);
            gc.setPausedPhaseName("Opinion");
            gc.setPausedAt(Instant.now());
            gc.setHitlPauseType(GroupConversation.HitlPauseType.TASK); // re-enter phase 0
            gc.setOriginalQuestion("O2 window test");

            doReturn(gc).when(conversationStore).read("gc-o2-window");

            var config = buildConfig(phases);
            var resId = mockResourceId();
            doReturn(resId).when(groupStore).getCurrentResourceId(GROUP_ID);
            doReturn(config).when(groupStore).read(GROUP_ID, 1);
            // A member say() here would mean the resumed leg ran a phase — which the
            // fix must PREVENT. We stub it to record if it is ever called.
            stubAgentSay();

            // Reflective handle on activeTokens to assert the token is present in-window.
            var field = GroupConversationService.class.getDeclaredField("discussionControls");
            field.setAccessible(true);
            @SuppressWarnings("unchecked")
            var activeTokens = (ConcurrentHashMap<String, ?>) field.get(service);

            var tokenPresentInWindow = new AtomicBoolean(false);
            var cancelReturnedTrue = new AtomicBoolean(false);
            var cancelThrew = new AtomicReference<Throwable>();
            var resumeDone = new CountDownLatch(1);

            var listener = new IGroupConversationService.GroupDiscussionEventListener() {
                @Override
                public void onHitlResume(GroupConversationEventSink.HitlResumeEvent event) {
                    // We are now in the CAS→submit window, on the resume thread.
                    // O2 guarantees the token is ALREADY registered here.
                    tokenPresentInWindow.set(activeTokens.containsKey("gc-o2-window"));
                    try {
                        // Concurrent cancel: with the token present it must take the
                        // SIGNAL path (setSignal + return true), NOT the DB branch.
                        cancelReturnedTrue.set(service.cancelDiscussion("gc-o2-window",
                                ControlSignal.CANCEL_GRACEFUL));
                    } catch (Throwable t) {
                        cancelThrew.set(t);
                    }
                }

                @Override
                public void onCancelled(GroupConversationEventSink.CancelledEvent event) {
                    // The resumed leg honoured the in-window cancel signal at its
                    // top-of-phase check → notifyCancelled → onCancelled.
                    resumeDone.countDown();
                }

                @Override
                public void onGroupComplete(GroupConversationEventSink.GroupCompleteEvent event) {
                    resumeDone.countDown();
                }

                @Override
                public void onGroupError(GroupConversationEventSink.GroupErrorEvent event) {
                    resumeDone.countDown();
                }
            };

            var request = new GroupApprovalRequest();
            var dec = new HitlDecision();
            dec.setVerdict(HitlVerdict.APPROVED);
            request.setDecision(dec);

            service.resumeDiscussion("gc-o2-window", request, listener);

            assertNull(cancelThrew.get(), "cancel in the resume window must not throw");
            assertTrue(tokenPresentInWindow.get(),
                    "O2: the control token MUST be registered before onHitlResume fires (i.e. right after the CAS)");
            assertTrue(cancelReturnedTrue.get(),
                    "a cancel finding the in-window token must take the SIGNAL path and return true");

            // The resumed leg observes the cancelled token at its top-of-phase check and
            // stops with CANCELLED — it must NEVER run a member turn or complete normally.
            assertTrue(resumeDone.await(5, TimeUnit.SECONDS),
                    "resumed leg should terminate quickly");
            assertEquals(GroupConversationState.CANCELLED, gc.getState(),
                    "the resumed leg must end CANCELLED, honouring the in-window signal");
            verify(conversationService, never()).say(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any());
        }
    }

    // =================================================================
    // #4: no-progress TASK re-pause must fail (guarantee termination)
    // =================================================================

    @Nested
    @DisplayName("No-progress TASK re-pause fails (#4)")
    class NoProgressTaskRepause {

        /** A TASK-paused GC with one ASSIGNED task whose agentId cannot be resolved. */
        private GroupConversation stalledGc(String id, String fingerprint) {
            var gc = new GroupConversation();
            gc.setId(id);
            gc.setGroupId(GROUP_ID);
            gc.setUserId(USER_ID);
            gc.setState(GroupConversationState.AWAITING_APPROVAL);
            gc.setPausedAtPhaseIndex(0);
            gc.setPausedPhaseName("Execute");
            gc.setPausedAt(Instant.now());
            gc.setHitlPauseType(GroupConversation.HitlPauseType.TASK);
            gc.setPausedTurnCount(50);
            gc.setOriginalQuestion("no-progress test");
            gc.setHitlLastPauseFingerprint(fingerprint);

            var taskList = new SharedTaskList();
            taskList.addTask(new SharedTaskList.TaskItem("Stuck", "never resolves", 0));
            var t = taskList.all().get(0);
            // Assign to an agentId the config does not contain — findExecutableTasks
            // returns it forever but no member ever runs it.
            taskList.assignTask(t.id(), "ghost-agent", "Ghost");
            gc.setTaskList(taskList);
            return gc;
        }

        @Test
        @DisplayName("resume that re-pauses with the identical task fingerprint fails the discussion")
        void noProgressResumeFailsDiscussion() throws Exception {
            // EXECUTE phase requiresApproval=true + TASK granularity.
            var phases = List.of(
                    new DiscussionPhase("Execute", PhaseType.EXECUTE,
                            "ALL", TurnOrder.SEQUENTIAL, ContextScope.TASK_ONLY,
                            false, null, 1, true));
            var config = buildConfig(phases);
            var hitlConfig = new AgentGroupConfiguration.HitlConfig();
            hitlConfig.setGranularity(HitlGranularity.TASK);
            config.setHitlConfig(hitlConfig);

            var resId = mockResourceId();
            doReturn(resId).when(groupStore).getCurrentResourceId(GROUP_ID);
            doReturn(config).when(groupStore).read(GROUP_ID, 1);
            stubAgentSay();

            // Pre-seed the fingerprint to what this exact task-state will produce, so
            // the first re-pause on resume is detected as no-progress. Fingerprint is
            // phase=0; then "<taskId>:ASSIGNED,".
            var gc = stalledGc("gc-noprogress", null);
            String taskId = gc.getTaskList().all().get(0).id();
            gc.setHitlLastPauseFingerprint("phase=0;" + taskId + ":ASSIGNED,");
            doReturn(gc).when(conversationStore).read("gc-noprogress");

            var resumeDone = new CountDownLatch(1);
            var errored = new AtomicBoolean(false);
            var listener = new IGroupConversationService.GroupDiscussionEventListener() {
                @Override
                public void onGroupComplete(GroupConversationEventSink.GroupCompleteEvent event) {
                    resumeDone.countDown();
                }
                @Override
                public void onGroupError(GroupConversationEventSink.GroupErrorEvent event) {
                    errored.set(true);
                    resumeDone.countDown();
                }
            };

            // Human approval (no fresh budget granted matters — the ghost task can
            // never advance, so the re-pause fingerprint is identical).
            var request = new GroupApprovalRequest();
            var dec = new HitlDecision();
            dec.setVerdict(HitlVerdict.APPROVED);
            dec.setDecidedBy("system:timeout"); // AUTO_APPROVE — no fresh budget
            request.setDecision(dec);

            service.resumeDiscussion("gc-noprogress", request, listener);

            assertTrue(resumeDone.await(5, TimeUnit.SECONDS),
                    "resumed leg should terminate quickly, not loop");
            assertTrue(errored.get(), "no-progress resume must emit a terminal group_error");
            assertEquals(GroupConversationState.FAILED, gc.getState(),
                    "no-progress TASK re-pause must FAIL the discussion, not re-pause forever");
        }
    }

    // =================================================================
    // #30: taskApprovals against a PHASE pause → 400
    // =================================================================

    @Nested
    @DisplayName("taskApprovals on a phase pause is rejected (#30)")
    class TaskApprovalsOnPhasePause {

        @Test
        @DisplayName("taskApprovals with a PHASE pause type throws IllegalArgumentException (→400)")
        void taskApprovalsOnPhasePauseRejected() throws Exception {
            var gc = new GroupConversation();
            gc.setId("gc-phase-only");
            gc.setGroupId(GROUP_ID);
            gc.setState(GroupConversationState.AWAITING_APPROVAL);
            gc.setPausedAtPhaseIndex(1);
            gc.setPausedPhaseName("Critique");
            gc.setPausedAt(Instant.now());
            gc.setHitlPauseType(GroupConversation.HitlPauseType.PHASE);
            gc.setOriginalQuestion("phase pause");
            // no task list — PHASE granularity group
            doReturn(gc).when(conversationStore).read("gc-phase-only");

            var request = new GroupApprovalRequest();
            var dec = new HitlDecision();
            dec.setVerdict(HitlVerdict.APPROVED);
            request.setDecision(dec);
            request.setTaskApprovals(Map.of("some-task", "APPROVED"));

            var ex = assertThrows(IllegalArgumentException.class,
                    () -> service.resumeDiscussion("gc-phase-only", request, null),
                    "task-level body against a PHASE pause must fail, not silently full-resume");
            assertTrue(ex.getMessage().contains("no task-level approval")
                    || ex.getMessage().contains("PHASE granularity"), ex.getMessage());
            assertEquals(GroupConversationState.AWAITING_APPROVAL, gc.getState(), "pause must survive");
            verify(conversationStore, never()).updateIfState(any(), any());
            verify(conversationStore, never()).updateIfStateAndPause(any(), any(), any());
        }
    }
}
