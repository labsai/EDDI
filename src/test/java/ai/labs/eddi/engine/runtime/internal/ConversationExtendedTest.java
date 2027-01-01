/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime.internal;

import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.properties.model.Property;
import ai.labs.eddi.configs.properties.model.Property.Scope;
import ai.labs.eddi.configs.properties.model.Property.Visibility;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.lifecycle.IConversation;
import ai.labs.eddi.engine.lifecycle.ILifecycleManager;
import ai.labs.eddi.engine.lifecycle.exceptions.ConversationStopException;
import ai.labs.eddi.engine.lifecycle.exceptions.LifecycleException;
import ai.labs.eddi.engine.memory.*;
import ai.labs.eddi.engine.memory.IConversationMemory.IConversationProperties;
import ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.runtime.IExecutableWorkflow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Extended unit tests for {@link Conversation} covering additional branches: -
 * entryToProperty type dispatching (Map, List, Integer, Float, Boolean,
 * fallback) - extractGroupIds context parsing - isSecretInputFlagged variants -
 * storePropertiesPermanently with visibility logic -
 * checkActionsForConversationEnd - say/rerun lifecycle state transitions
 * (including error, interrupt, stop) - removeOldInvalidProperties -
 * loadUserProperties with config-aware recall settings
 */
@DisplayName("Conversation Extended Tests")
class ConversationExtendedTest {

    private ConversationMemory memory;
    private IPropertiesHandler propertiesHandler;
    private IConversation.IConversationOutputRenderer outputRenderer;
    private IExecutableWorkflow workflow;
    private ILifecycleManager lifecycleManager;
    private IWritableConversationStep currentStep;
    private IConversationProperties conversationProperties;

    @BeforeEach
    void setUp() {
        memory = mock(ConversationMemory.class);
        propertiesHandler = mock(IPropertiesHandler.class);
        outputRenderer = mock(IConversation.IConversationOutputRenderer.class);
        workflow = mock(IExecutableWorkflow.class);
        lifecycleManager = mock(ILifecycleManager.class);
        currentStep = mock(IWritableConversationStep.class);
        conversationProperties = mock(IConversationProperties.class);

        when(memory.getCurrentStep()).thenReturn(currentStep);
        when(memory.getConversationProperties()).thenReturn(conversationProperties);
        when(workflow.getLifecycleManager()).thenReturn(lifecycleManager);
        when(workflow.getWorkflowId()).thenReturn("wf-test");
    }

    private Conversation createConversation() {
        return new Conversation(List.of(workflow), memory, propertiesHandler, outputRenderer);
    }

    // ==================== say lifecycle ====================

    @Nested
    @DisplayName("say — lifecycle state transitions")
    class SayLifecycleTests {

        @Test
        @DisplayName("say succeeds when state is READY and sets state back to READY after")
        void saySucceeds() throws Exception {
            // Mirror real memory: return whatever was last set. Stubbing consecutive
            // returns would couple this test to how many times runStep reads the
            // state, and the EXECUTION_INTERRUPTED auto-recovery adds a read before
            // the in-progress guard.
            var state = new AtomicReference<>(ConversationState.READY);
            when(memory.getConversationState()).thenAnswer(invocation -> state.get());
            doAnswer(invocation -> {
                state.set(invocation.getArgument(0));
                return null;
            }).when(memory).setConversationState(any(ConversationState.class));

            when(propertiesHandler.getUserMemoryStore()).thenReturn(null);

            var conv = createConversation();
            conv.say("hello", Map.of());

            // Verify state transitions: set IN_PROGRESS then back to READY
            verify(memory, atLeastOnce()).setConversationState(ConversationState.IN_PROGRESS);
            verify(memory, atLeastOnce()).setConversationState(ConversationState.READY);
        }

        @Test
        @DisplayName("say succeeds when state is ENDED (only IN_PROGRESS blocks)")
        void sayWhenEnded() {
            when(memory.getConversationState()).thenReturn(ConversationState.ENDED);

            var conv = createConversation();

            assertDoesNotThrow(() -> conv.say("hello", Map.of()));
        }

        @Test
        @DisplayName("say sets ERROR state on unexpected exception")
        void sayOnError() throws Exception {
            when(memory.getConversationState()).thenReturn(ConversationState.READY);
            when(propertiesHandler.getUserMemoryStore()).thenReturn(null);

            doThrow(new RuntimeException("boom"))
                    .when(lifecycleManager).executeLifecycle(any(), any());

            var conv = createConversation();
            assertThrows(LifecycleException.class, () -> conv.say("test", Map.of()));
            verify(memory).setConversationState(ConversationState.ERROR);
        }

        @Test
        @DisplayName("say sets EXECUTION_INTERRUPTED on LifecycleInterruptedException")
        void sayOnInterrupt() throws Exception {
            when(memory.getConversationState()).thenReturn(ConversationState.READY);
            when(propertiesHandler.getUserMemoryStore()).thenReturn(null);

            doThrow(new LifecycleException.LifecycleInterruptedException("interrupted"))
                    .when(lifecycleManager).executeLifecycle(any(), any());

            var conv = createConversation();
            assertThrows(LifecycleException.LifecycleInterruptedException.class,
                    () -> conv.say("test", Map.of()));
            verify(memory).setConversationState(ConversationState.EXECUTION_INTERRUPTED);
        }

        @Test
        @DisplayName("say with ConversationStopException ends the conversation")
        void sayStopsConversation() throws Exception {
            when(memory.getConversationState()).thenReturn(ConversationState.READY);
            when(propertiesHandler.getUserMemoryStore()).thenReturn(null);

            doThrow(new ConversationStopException())
                    .when(lifecycleManager).executeLifecycle(any(), any());

            var conv = createConversation();
            conv.say("stop", Map.of());

            verify(memory).setConversationState(ConversationState.ENDED);
        }

        @Test
        @DisplayName("say calls outputProvider.renderOutput in finally block")
        void sayRendersOutput() throws Exception {
            when(memory.getConversationState()).thenReturn(ConversationState.READY);
            when(propertiesHandler.getUserMemoryStore()).thenReturn(null);

            var conv = createConversation();
            conv.say("hello", Map.of());

            verify(outputRenderer).renderOutput(memory);
        }

        @Test
        @DisplayName("say with null outputProvider does not throw")
        void sayNullOutputProvider() throws Exception {
            when(memory.getConversationState()).thenReturn(ConversationState.READY);
            when(propertiesHandler.getUserMemoryStore()).thenReturn(null);

            var conv = new Conversation(List.of(workflow), memory, propertiesHandler, null);
            assertDoesNotThrow(() -> conv.say("hello", Map.of()));
        }
    }

    // ==================== rerun ====================

    @Nested
    @DisplayName("rerun — lifecycle")
    class RerunTests {

        @Test
        @DisplayName("rerun succeeds when state is READY")
        void rerunSucceeds() throws Exception {
            when(memory.getConversationState()).thenReturn(ConversationState.READY);
            when(propertiesHandler.getUserMemoryStore()).thenReturn(null);

            var conv = createConversation();
            assertDoesNotThrow(() -> conv.rerun(Map.of()));
        }

        @Test
        @DisplayName("rerun removes output and quickReplies from previous runs")
        void rerunRemovesPreviousData() throws Exception {
            when(memory.getConversationState()).thenReturn(ConversationState.READY);
            when(propertiesHandler.getUserMemoryStore()).thenReturn(null);

            var conv = createConversation();
            conv.rerun(Map.of());

            verify(currentStep).removeData("output");
            verify(currentStep).removeData("quickReplies");
            verify(currentStep).resetConversationOutput("output");
            verify(currentStep).resetConversationOutput("quickReplies");
            verify(currentStep).removeConversationOutput("hitl:narration");
        }

        /**
         * A rerun must not clear a result it will not regenerate. The answer lives
         * under {@code output} but is written by the {@code langchain} task, which runs
         * before the output task — so restarting at {@code output} wiped the reply and
         * never re-ran the model. The turn returned 200 with an empty output array,
         * which is destruction, not a retry.
         */
        @Test
        @DisplayName("rerun restarts the pipeline at the langchain task, not at output")
        void rerunRestartsAtTheTaskThatProducesTheOutput() throws Exception {
            when(memory.getConversationState()).thenReturn(ConversationState.READY);
            when(propertiesHandler.getUserMemoryStore()).thenReturn(null);

            var conv = createConversation();
            conv.rerun(Map.of());

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> types = ArgumentCaptor.forClass(List.class);
            verify(lifecycleManager).executeLifecycle(eq(memory), types.capture());

            assertTrue(types.getValue().contains("langchain"),
                    "without langchain the model never re-runs and the cleared answer is gone for good");
            assertTrue(types.getValue().contains("output"),
                    "a rule-based agent has no langchain task and must still restart at output");
        }

        @Test
        @DisplayName("rerun does not reset a langchain output key it never wrote")
        void rerunDoesNotClearLangchainOutput() throws Exception {
            when(memory.getConversationState()).thenReturn(ConversationState.READY);
            when(propertiesHandler.getUserMemoryStore()).thenReturn(null);

            var conv = createConversation();
            conv.rerun(Map.of());

            // resetConversationOutput(key) creates the key as an empty list, so
            // clearing "langchain" would add a spurious entry to every rerun's output.
            verify(currentStep, never()).resetConversationOutput("langchain");
            verify(currentStep, never()).removeData("langchain");
        }

        @Test
        @DisplayName("rerun of a turn whose httpcall failed restarts at that task and drops the failure record")
        void rerunOfAFailedTurnRestartsAtTheFailedTask() throws Exception {
            when(memory.getConversationState()).thenReturn(ConversationState.ERROR);
            when(propertiesHandler.getUserMemoryStore()).thenReturn(null);
            var output = new ConversationOutput();
            output.put("taskErrors", new ArrayList<>(List.of(Map.of("type", "errorDigest", "taskId", "HTTP_CALLS", "taskType",
                    "ai.labs.httpcalls", "workflowId", "wf-test", "taskIndex", 3L, "text", "Task 'HTTP_CALLS' failed"))));
            when(currentStep.getConversationOutput()).thenReturn(output);
            IData<List<String>> actions = new Data<>("actions", List.of("fetch_weather", "task_failed_HTTP_CALLS"));
            when(currentStep.getLatestData(MemoryKeys.ACTIONS)).thenReturn(actions);

            var conv = createConversation();
            conv.rerun(Map.of());

            // The position, not the type: a type would also restart at an earlier task
            // of the same type. Read as any number (a store may decode it as a long).
            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> types = ArgumentCaptor.forClass(List.class);
            verify(lifecycleManager).rerunFromFailedTask(eq(memory), eq(3), eq("ai.labs.httpcalls"), types.capture());
            verify(lifecycleManager, never()).executeLifecycle(any(), any());
            assertFalse(types.getValue().contains("ai.labs.httpcalls"), "the type must not pick the restart point: " + types.getValue());
            assertFalse(output.containsKey("taskErrors"), "the failure record must be gone, not left as an empty list");
            @SuppressWarnings({"unchecked", "rawtypes"})
            ArgumentCaptor<IData> stored = ArgumentCaptor.forClass(IData.class);
            verify(currentStep, atLeastOnce()).storeData(stored.capture());
            assertTrue(stored.getAllValues().stream().anyMatch(d -> "actions".equals(d.getKey())
                    && List.of("fetch_weather").equals(d.getResult())), "the failure action must be gone");
        }

        @Test
        @DisplayName("rerun of a failure recorded without a position restarts where every rerun does and keeps the record")
        void rerunOfAFailureWithoutPositionKeepsTheOrdinaryRestart() throws Exception {
            when(memory.getConversationState()).thenReturn(ConversationState.ERROR);
            when(propertiesHandler.getUserMemoryStore()).thenReturn(null);
            var output = new ConversationOutput();
            output.put("taskErrors", new ArrayList<>(List.of(Map.of("type", "errorDigest", "taskId", "HTTP_CALLS", "taskType",
                    "ai.labs.httpcalls", "text", "Task 'HTTP_CALLS' failed"))));
            when(currentStep.getConversationOutput()).thenReturn(output);

            var conv = createConversation();
            conv.rerun(Map.of());

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> types = ArgumentCaptor.forClass(List.class);
            verify(lifecycleManager).executeLifecycle(eq(memory), types.capture());
            verify(lifecycleManager, never()).rerunFromFailedTask(any(), anyInt(), any(), any());
            assertFalse(types.getValue().contains("ai.labs.httpcalls"), types.getValue().toString());
            assertTrue(output.containsKey("taskErrors"), "nothing reran the failed task, so its failure stays recorded");
        }

        @Test
        @DisplayName("rerun restarts at the recorded position even when the digest policy left no taskErrors entry")
        void rerunUsesTheRecordedPositionWithoutADigest() throws Exception {
            when(memory.getConversationState()).thenReturn(ConversationState.ERROR);
            when(propertiesHandler.getUserMemoryStore()).thenReturn(null);
            when(currentStep.getConversationOutput()).thenReturn(new ConversationOutput());
            IData<List<Map<String, Object>>> recorded = new Data<>(MemoryKeys.RERUN_FAILED_TASKS.key(),
                    List.of(Map.of("workflowId", "wf-test", "taskIndex", 2, "taskType", "ai.labs.httpcalls")));
            when(currentStep.getLatestData(MemoryKeys.RERUN_FAILED_TASKS)).thenReturn(recorded);

            createConversation().rerun(Map.of());

            verify(lifecycleManager).rerunFromFailedTask(eq(memory), eq(2), eq("ai.labs.httpcalls"), any());
            verify(lifecycleManager, never()).executeLifecycle(any(), any());
            verify(currentStep).removeData(MemoryKeys.RERUN_FAILED_TASKS.key());
        }

        @Test
        @DisplayName("rerun also removes the handled failure action from the conversation output")
        void rerunRemovesTheFailureActionFromTheOutput() throws Exception {
            when(memory.getConversationState()).thenReturn(ConversationState.ERROR);
            when(propertiesHandler.getUserMemoryStore()).thenReturn(null);
            var output = new ConversationOutput();
            output.put("taskErrors", new ArrayList<>(List.of(Map.of("taskType", "ai.labs.httpcalls", "workflowId", "wf-test", "taskIndex", 1))));
            output.put("actions", new ArrayList<>(List.of("fetch_weather", "task_failed_HTTP_CALLS")));
            when(currentStep.getConversationOutput()).thenReturn(output);

            createConversation().rerun(Map.of());

            assertEquals(List.of("fetch_weather"), output.get("actions"), "unrelated actions stay, the handled failure goes");
        }

        @Test
        @DisplayName("rerun runs a workflow the failure never reached in full, and still restarts the failed one at its task")
        void rerunRunsNeverReachedWorkflowsInFull() throws Exception {
            when(memory.getConversationState()).thenReturn(ConversationState.ERROR);
            when(propertiesHandler.getUserMemoryStore()).thenReturn(null);
            var output = new ConversationOutput();
            output.put("taskErrors", new ArrayList<>(List.of(Map.of("taskType", "ai.labs.httpcalls", "workflowId", "wf-test", "taskIndex", 1))));
            when(currentStep.getConversationOutput()).thenReturn(output);
            IExecutableWorkflow later = mock(IExecutableWorkflow.class);
            ILifecycleManager laterManager = mock(ILifecycleManager.class);
            when(later.getLifecycleManager()).thenReturn(laterManager);
            when(later.getWorkflowId()).thenReturn("wf-later");

            new Conversation(List.of(workflow, later), memory, propertiesHandler, outputRenderer).rerun(Map.of());

            verify(lifecycleManager).rerunFromFailedTask(eq(memory), eq(1), eq("ai.labs.httpcalls"), any());
            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<String>> types = ArgumentCaptor.forClass(List.class);
            verify(laterManager).executeLifecycle(eq(memory), types.capture());
            assertTrue(types.getValue().isEmpty(), "no restart filter: a workflow that never started runs all its tasks");
        }

        @Test
        @DisplayName("a failure the pipeline continued past is not where the turn stopped: the rerun restarts at the recorded stop")
        void rerunRestartsAtTheStopNotAtAContinuedFailure() throws Exception {
            when(memory.getConversationState()).thenReturn(ConversationState.ERROR);
            when(propertiesHandler.getUserMemoryStore()).thenReturn(null);
            var output = new ConversationOutput();
            // workflow A failed and continued (continueOnFailure): only its digest says so
            output.put("taskErrors", new ArrayList<>(List.of(Map.of("taskType", "ai.labs.httpcalls", "workflowId", "wf-test", "taskIndex", 1))));
            when(currentStep.getConversationOutput()).thenReturn(output);
            IData<List<Map<String, Object>>> recorded = new Data<>(MemoryKeys.RERUN_FAILED_TASKS.key(),
                    List.of(Map.of("workflowId", "wf-stop", "taskIndex", 2, "taskType", "ai.labs.httpcalls")));
            when(currentStep.getLatestData(MemoryKeys.RERUN_FAILED_TASKS)).thenReturn(recorded);
            IExecutableWorkflow between = mock(IExecutableWorkflow.class);
            ILifecycleManager betweenManager = mock(ILifecycleManager.class);
            when(between.getLifecycleManager()).thenReturn(betweenManager);
            when(between.getWorkflowId()).thenReturn("wf-between");
            IExecutableWorkflow stopping = mock(IExecutableWorkflow.class);
            ILifecycleManager stoppingManager = mock(ILifecycleManager.class);
            when(stopping.getLifecycleManager()).thenReturn(stoppingManager);
            when(stopping.getWorkflowId()).thenReturn("wf-stop");

            new Conversation(List.of(workflow, between, stopping), memory, propertiesHandler, outputRenderer).rerun(Map.of());

            verify(stoppingManager).rerunFromFailedTask(eq(memory), eq(2), eq("ai.labs.httpcalls"), any());
            verify(lifecycleManager, never()).rerunFromFailedTask(any(), anyInt(), any(), any());
            verify(lifecycleManager, never()).executeLifecycle(any(), any());
            verify(betweenManager, never()).executeLifecycle(any(), any());
        }

        @Test
        @DisplayName("a turn stopped at a recorded task keeps its step-scoped properties for the rerun; any other turn drops them")
        void stoppedTurnKeepsStepPropertiesForTheRerun() throws Exception {
            when(memory.getConversationState()).thenReturn(ConversationState.READY);
            when(propertiesHandler.getUserMemoryStore()).thenReturn(null);
            Set<Map.Entry<String, Property>> entries = new HashSet<>(Map.of("tmp", new Property("tmp", "v", Scope.step)).entrySet());
            when(conversationProperties.entrySet()).thenReturn(entries);
            when(currentStep.getData(MemoryKeys.RERUN_FAILED_TASKS.key())).thenReturn(new Data<>(MemoryKeys.RERUN_FAILED_TASKS.key(), List.of()));

            createConversation().rerun(Map.of());

            assertEquals(1, entries.size(), "the failed turn's step-scoped property is still there for the task that reruns");

            when(currentStep.getData(MemoryKeys.RERUN_FAILED_TASKS.key())).thenReturn(null);
            createConversation().rerun(Map.of());

            assertTrue(entries.isEmpty(), "a turn that did not stop at a recorded task drops them at its end, as before");
        }

        @Test
        @DisplayName("rerun after an interrupted turn is refused: that turn stored nothing, the current step is the turn before")
        void rerunAfterInterruptionIsRefused() throws Exception {
            when(memory.getConversationState()).thenReturn(ConversationState.EXECUTION_INTERRUPTED);

            var conv = createConversation();
            assertThrows(IConversation.ConversationNotReadyException.class, () -> conv.rerun(Map.of()));

            verify(lifecycleManager, never()).executeLifecycle(any(), any());
        }

        @Test
        @DisplayName("a new message after an interrupted turn is still accepted")
        void sayAfterInterruptionStillRecovers() throws Exception {
            when(memory.getConversationState()).thenReturn(ConversationState.EXECUTION_INTERRUPTED);
            when(propertiesHandler.getUserMemoryStore()).thenReturn(null);

            var conv = createConversation();
            assertDoesNotThrow(() -> conv.say("hello again", Map.of()));
        }
    }

    // ==================== init — loadUserProperties ====================

    @Nested
    @DisplayName("init — user property loading")
    class InitPropertyTests {

        @Test
        @DisplayName("init loads userInfo map entry as conversation-scoped property")
        void initLoadsUserInfoMap() throws Exception {
            var store = mock(IUserMemoryStore.class);
            when(propertiesHandler.getUserMemoryStore()).thenReturn(store);
            when(memory.getUserId()).thenReturn("u1");
            when(memory.getAgentId()).thenReturn("a1");

            Map<String, Object> userInfo = Map.of("email", "test@example.com");
            var entry = new UserMemoryEntry(null, "u1", "userInfo", userInfo,
                    "map", Visibility.self, "a1", List.of(), "conv1",
                    false, 0, Instant.now(), Instant.now());
            when(store.getVisibleEntries(eq("u1"), eq("a1"), anyList(), anyString(), anyInt()))
                    .thenReturn(List.of(entry));

            var conv = createConversation();
            conv.init(new HashMap<>());

            // userInfo should be stored as conversation-scoped (not longTerm)
            verify(conversationProperties).put(eq("userInfo"), argThat(prop -> prop.getScope() == Scope.conversation));
        }

        @Test
        @DisplayName("init loads entry with custom UserMemoryConfig recall settings")
        void initUsesConfigRecallSettings() throws Exception {
            var store = mock(IUserMemoryStore.class);
            when(propertiesHandler.getUserMemoryStore()).thenReturn(store);
            when(memory.getUserId()).thenReturn("u1");
            when(memory.getAgentId()).thenReturn("a1");

            var config = new AgentConfiguration.UserMemoryConfig();
            config.setRecallOrder("oldest_first");
            config.setMaxRecallEntries(50);
            when(memory.getUserMemoryConfig()).thenReturn(config);

            when(store.getVisibleEntries("u1", "a1", List.of(), "oldest_first", 50))
                    .thenReturn(List.of());

            var conv = createConversation();
            conv.init(new HashMap<>());

            verify(store).getVisibleEntries("u1", "a1", List.of(), "oldest_first", 50);
        }

        /**
         * No config and an empty config must recall the same number of entries.
         * <p>
         * They did not. {@code Conversation} held its own
         * {@code DEFAULT_MAX_RECALL_ENTRIES = 1000} for the absent-config case while
         * {@code UserMemoryConfig.maxRecallEntries} defaults to 50, so adding a
         * {@code userMemoryConfig} block for an unrelated reason — to set
         * {@code defaultVisibility}, say — cut recall twentyfold in a diff that never
         * mentions {@code maxRecallEntries}. Nothing above DEBUG said so, and templates
         * for the dropped keys render empty rather than failing. This test used to pin
         * the 1000 side of that divergence; it now pins the agreement.
         */
        @Test
        @DisplayName("init recalls the same depth with no UserMemoryConfig as with an empty one")
        void initUsesDefaultRecallSettings() throws Exception {
            var store = mock(IUserMemoryStore.class);
            when(propertiesHandler.getUserMemoryStore()).thenReturn(store);
            when(memory.getUserId()).thenReturn("u1");
            when(memory.getAgentId()).thenReturn("a1");
            when(memory.getUserMemoryConfig()).thenReturn(null);

            var defaults = new AgentConfiguration.UserMemoryConfig();
            when(store.getVisibleEntries("u1", "a1", List.of(), defaults.getRecallOrder(), defaults.getMaxRecallEntries()))
                    .thenReturn(List.of());

            var conv = createConversation();
            conv.init(new HashMap<>());

            // Asserted against the config's own defaults rather than a literal, so the
            // two cannot drift apart again without this failing.
            verify(store).getVisibleEntries("u1", "a1", List.of(), defaults.getRecallOrder(), defaults.getMaxRecallEntries());
        }

        @Test
        @DisplayName("init wraps ResourceStoreException in LifecycleException")
        void initWrapsStoreException() throws Exception {
            var store = mock(IUserMemoryStore.class);
            when(propertiesHandler.getUserMemoryStore()).thenReturn(store);
            when(memory.getUserId()).thenReturn("u1");
            when(memory.getAgentId()).thenReturn("a1");

            when(store.getVisibleEntries(anyString(), anyString(), anyList(), anyString(), anyInt()))
                    .thenThrow(new IResourceStore.ResourceStoreException("DB error"));

            var conv = createConversation();
            assertThrows(LifecycleException.class, () -> conv.init(new HashMap<>()));
        }

        /**
         * A member that requires peer verification is shown no agent text that no
         * signature covers. A group- or global-visible memory another agent wrote is
         * such text, so its properties come from the store's view for such a reader,
         * which leaves those out before the recall limit (another agent's entries must
         * not take the places of its own and the user's).
         */
        @Test
        @DisplayName("init loads the verifying reader's view of the user's memories for an agent that requires peer verification")
        void initLoadsTheVerifyingViewForAVerifyingAgent() throws Exception {
            var store = mock(IUserMemoryStore.class);
            when(propertiesHandler.getUserMemoryStore()).thenReturn(store);
            when(memory.getUserId()).thenReturn("u1");
            when(memory.getAgentId()).thenReturn("a1");
            var byItself = new UserMemoryEntry(null, "u1", "own_note", "checked", "fact", Visibility.group, "a1", List.of("group123"), "conv1",
                    false, 0, Instant.now(), Instant.now());
            var lesson = new UserMemoryEntry(null, "group:group123", "retro:abc", "Ask for acceptance criteria first", "fact",
                    Visibility.group, "retro", List.of("group123"), null, false, 0, Instant.now(), Instant.now());
            var defaults = new AgentConfiguration.UserMemoryConfig();
            when(store.getVisibleEntriesForVerifyingReader("u1", "a1", List.of(), defaults.getRecallOrder(), defaults.getMaxRecallEntries()))
                    .thenReturn(List.of(byItself, lesson));
            when(memory.isPeerVerificationRequired()).thenReturn(true);

            createConversation().init(new HashMap<>());

            verify(store, never()).getVisibleEntries(any(), any(), any(), any(), anyInt());
            verify(conversationProperties).put(eq("own_note"), any());
            verify(conversationProperties).put(eq("retro:abc"), any());
        }

        @Test
        @DisplayName("init loads another agent's group memory for an agent that does not verify")
        void initLoadsOtherAgentsMemoriesForANonVerifyingAgent() throws Exception {
            var store = mock(IUserMemoryStore.class);
            when(propertiesHandler.getUserMemoryStore()).thenReturn(store);
            when(memory.getUserId()).thenReturn("u1");
            when(memory.getAgentId()).thenReturn("a1");
            var byOther = new UserMemoryEntry(null, "u1", "team_decision", "ship on Friday", "fact", Visibility.group, "a2", List.of("group123"),
                    "conv2", false, 0, Instant.now(), Instant.now());
            when(store.getVisibleEntries(anyString(), anyString(), anyList(), anyString(), anyInt())).thenReturn(List.of(byOther));

            createConversation().init(new HashMap<>());

            verify(conversationProperties).put(eq("team_decision"), any());
        }

        @Test
        @DisplayName("init extracts groupId from context")
        void initExtractsGroupId() throws Exception {
            var store = mock(IUserMemoryStore.class);
            when(propertiesHandler.getUserMemoryStore()).thenReturn(store);
            when(memory.getUserId()).thenReturn("u1");
            when(memory.getAgentId()).thenReturn("a1");

            Map<String, Context> context = new HashMap<>();
            context.put("groupId", new Context(Context.ContextType.string, "group123"));

            when(store.getVisibleEntries(eq("u1"), eq("a1"), eq(List.of("group123")),
                    anyString(), anyInt())).thenReturn(List.of());

            var conv = createConversation();
            conv.init(context);

            verify(store).getVisibleEntries(eq("u1"), eq("a1"), eq(List.of("group123")),
                    anyString(), anyInt());
        }

        @Test
        @DisplayName("init with empty context does not throw")
        void initHandlesNullContext() throws Exception {
            when(propertiesHandler.getUserMemoryStore()).thenReturn(null);

            var conv = createConversation();
            // createContextData iterates context.keySet() — passing null throws NPE
            // Passing empty map is the safe path
            assertDoesNotThrow(() -> conv.init(new HashMap<>()));
        }

        @Test
        @DisplayName("init sets UserMemoryConfig on memory when available")
        void initSetsMemoryConfig() throws Exception {
            when(propertiesHandler.getUserMemoryStore()).thenReturn(null);

            var config = new AgentConfiguration.UserMemoryConfig();
            when(propertiesHandler.getUserMemoryConfig()).thenReturn(config);

            var conv = createConversation();
            conv.init(new HashMap<>());

            verify(memory).setUserMemoryConfig(config);
        }

        @Test
        @DisplayName("init skips UserMemoryConfig on memory when null")
        void initSkipsNullConfig() throws Exception {
            when(propertiesHandler.getUserMemoryStore()).thenReturn(null);
            when(propertiesHandler.getUserMemoryConfig()).thenReturn(null);

            var conv = createConversation();
            conv.init(new HashMap<>());

            verify(memory, never()).setUserMemoryConfig(any());
        }
    }

    // ==================== entryToProperty type dispatch ====================

    @Nested
    @DisplayName("Property type conversion from UserMemoryEntry")
    class EntryToPropertyTests {

        @Test
        @DisplayName("loads String value as String property")
        void convertsStringEntry() throws Exception {
            var store = mock(IUserMemoryStore.class);
            when(propertiesHandler.getUserMemoryStore()).thenReturn(store);
            when(memory.getUserId()).thenReturn("u1");
            when(memory.getAgentId()).thenReturn("a1");

            var entry = createEntry("name", "John", "string");
            when(store.getVisibleEntries(anyString(), anyString(), anyList(), anyString(), anyInt()))
                    .thenReturn(List.of(entry));

            var conv = createConversation();
            conv.init(new HashMap<>());

            verify(conversationProperties).put(eq("name"), argThat(prop -> "John".equals(prop.getValueString())));
        }

        @Test
        @DisplayName("loads Integer value as Integer property")
        void convertsIntegerEntry() throws Exception {
            var store = mock(IUserMemoryStore.class);
            when(propertiesHandler.getUserMemoryStore()).thenReturn(store);
            when(memory.getUserId()).thenReturn("u1");
            when(memory.getAgentId()).thenReturn("a1");

            var entry = createEntry("age", 25, "integer");
            when(store.getVisibleEntries(anyString(), anyString(), anyList(), anyString(), anyInt()))
                    .thenReturn(List.of(entry));

            var conv = createConversation();
            conv.init(new HashMap<>());

            verify(conversationProperties).put(eq("age"), argThat(prop -> Integer.valueOf(25).equals(prop.getValueInt())));
        }

        @Test
        @DisplayName("loads Float value as Float property")
        void convertsFloatEntry() throws Exception {
            var store = mock(IUserMemoryStore.class);
            when(propertiesHandler.getUserMemoryStore()).thenReturn(store);
            when(memory.getUserId()).thenReturn("u1");
            when(memory.getAgentId()).thenReturn("a1");

            var entry = createEntry("score", 3.14f, "float");
            when(store.getVisibleEntries(anyString(), anyString(), anyList(), anyString(), anyInt()))
                    .thenReturn(List.of(entry));

            var conv = createConversation();
            conv.init(new HashMap<>());

            verify(conversationProperties).put(eq("score"), argThat(prop -> Float.valueOf(3.14f).equals(prop.getValueFloat())));
        }

        @Test
        @DisplayName("loads Boolean value as Boolean property")
        void convertsBooleanEntry() throws Exception {
            var store = mock(IUserMemoryStore.class);
            when(propertiesHandler.getUserMemoryStore()).thenReturn(store);
            when(memory.getUserId()).thenReturn("u1");
            when(memory.getAgentId()).thenReturn("a1");

            var entry = createEntry("active", true, "boolean");
            when(store.getVisibleEntries(anyString(), anyString(), anyList(), anyString(), anyInt()))
                    .thenReturn(List.of(entry));

            var conv = createConversation();
            conv.init(new HashMap<>());

            verify(conversationProperties).put(eq("active"), argThat(prop -> Boolean.TRUE.equals(prop.getValueBoolean())));
        }

        @Test
        @DisplayName("loads List value as List property")
        void convertsListEntry() throws Exception {
            var store = mock(IUserMemoryStore.class);
            when(propertiesHandler.getUserMemoryStore()).thenReturn(store);
            when(memory.getUserId()).thenReturn("u1");
            when(memory.getAgentId()).thenReturn("a1");

            var entry = createEntry("tags", List.of("a", "b"), "list");
            when(store.getVisibleEntries(anyString(), anyString(), anyList(), anyString(), anyInt()))
                    .thenReturn(List.of(entry));

            var conv = createConversation();
            conv.init(new HashMap<>());

            verify(conversationProperties).put(eq("tags"), argThat(prop -> prop.getValueList() != null));
        }

        @Test
        @DisplayName("loads Map value as Map property")
        void convertsMapEntry() throws Exception {
            var store = mock(IUserMemoryStore.class);
            when(propertiesHandler.getUserMemoryStore()).thenReturn(store);
            when(memory.getUserId()).thenReturn("u1");
            when(memory.getAgentId()).thenReturn("a1");

            Map<String, Object> mapVal = Map.of("city", "Vienna");
            var entry = createEntry("address", mapVal, "map");
            when(store.getVisibleEntries(anyString(), anyString(), anyList(), anyString(), anyInt()))
                    .thenReturn(List.of(entry));

            var conv = createConversation();
            conv.init(new HashMap<>());

            verify(conversationProperties).put(eq("address"), argThat(prop -> prop.getValueObject() != null));
        }

        @Test
        @DisplayName("loads a stored Double as a Double (it used to come back as a string)")
        void convertsDoubleEntry() throws Exception {
            var store = mock(IUserMemoryStore.class);
            when(propertiesHandler.getUserMemoryStore()).thenReturn(store);
            when(memory.getUserId()).thenReturn("u1");
            when(memory.getAgentId()).thenReturn("a1");

            // MongoDB decodes every stored decimal as a Double
            var entry = createEntry("data", 99.9d, "double");
            when(store.getVisibleEntries(anyString(), anyString(), anyList(), anyString(), anyInt()))
                    .thenReturn(List.of(entry));

            var conv = createConversation();
            conv.init(new HashMap<>());

            verify(conversationProperties).put(eq("data"),
                    argThat(prop -> Double.valueOf(99.9d).equals(prop.getValueDouble()) && prop.getValueString() == null));
        }

        private UserMemoryEntry createEntry(String key, Object value, String category) {
            return new UserMemoryEntry(null, "u1", key, value,
                    category, Visibility.self, "a1", List.of(), "conv1",
                    false, 0, Instant.now(), Instant.now());
        }
    }

    // ==================== checkActionsForConversationEnd ====================

    @Nested
    @DisplayName("checkActionsForConversationEnd")
    class ConversationEndTests {

        @Test
        @DisplayName("ends conversation when actions contain CONVERSATION_END")
        @SuppressWarnings("unchecked")
        void endsOnActionConversationEnd() throws Exception {
            when(memory.getConversationState()).thenReturn(ConversationState.READY);
            when(propertiesHandler.getUserMemoryStore()).thenReturn(null);

            IData<List<String>> actionData = mock(IData.class);
            when(actionData.getResult()).thenReturn(List.of("CONVERSATION_END"));
            when(currentStep.getLatestData(MemoryKeys.ACTIONS)).thenReturn(actionData);

            var conv = createConversation();
            conv.say("bye", Map.of());

            verify(memory, atLeastOnce()).setConversationState(ConversationState.ENDED);
        }

        @Test
        @DisplayName("does not end when actions are null")
        @SuppressWarnings("unchecked")
        void doesNotEndOnNullActions() throws Exception {
            when(memory.getConversationState()).thenReturn(ConversationState.READY);
            when(propertiesHandler.getUserMemoryStore()).thenReturn(null);

            when(currentStep.getLatestData(MemoryKeys.ACTIONS)).thenReturn(null);

            var conv = createConversation();
            conv.say("hello", Map.of());

            // ENDED should not be set (only READY and IN_PROGRESS)
            verify(memory, never()).setConversationState(ConversationState.ENDED);
        }

        @Test
        @DisplayName("does not end when actions list is empty")
        @SuppressWarnings("unchecked")
        void doesNotEndOnEmptyActions() throws Exception {
            when(memory.getConversationState()).thenReturn(ConversationState.READY);
            when(propertiesHandler.getUserMemoryStore()).thenReturn(null);

            IData<List<String>> actionData = mock(IData.class);
            when(actionData.getResult()).thenReturn(List.of("SOME_ACTION"));
            when(currentStep.getLatestData(MemoryKeys.ACTIONS)).thenReturn(actionData);

            var conv = createConversation();
            conv.say("hello", Map.of());

            verify(memory, never()).setConversationState(ConversationState.ENDED);
        }
    }

    // ==================== secret input ====================

    @Nested
    @DisplayName("isSecretInputFlagged")
    class SecretInputTests {

        @Test
        @DisplayName("say stores placeholder when secretInput=true")
        void secretInputStoresPlaceholder() throws Exception {
            when(memory.getConversationState()).thenReturn(ConversationState.READY);
            when(propertiesHandler.getUserMemoryStore()).thenReturn(null);

            Map<String, Context> contexts = new HashMap<>();
            contexts.put("secretInput", new Context(Context.ContextType.string, "true"));

            var conv = createConversation();
            conv.say("my_password", contexts);

            // Written when the input is stored, and re-asserted when the turn ends
            // (a parser may have overwritten it with the normalized plaintext).
            verify(currentStep, atLeastOnce()).addConversationOutputString(eq("input"), eq("<secret input>"));
            verify(currentStep, never()).addConversationOutputString(eq("input"), eq("my_password"));
        }

        @Test
        @DisplayName("say stores actual input when no secretInput flag")
        void normalInputStoresActual() throws Exception {
            when(memory.getConversationState()).thenReturn(ConversationState.READY);
            when(propertiesHandler.getUserMemoryStore()).thenReturn(null);

            var conv = createConversation();
            conv.say("hello world", Map.of());

            verify(currentStep).addConversationOutputString(eq("input"), eq("hello world"));
        }
    }

    // ==================== say with context ====================

    @Nested
    @DisplayName("say with context data")
    class SayWithContextTests {

        @Test
        @DisplayName("say stores context data in conversation output")
        void sayStoresContextData() throws Exception {
            when(memory.getConversationState()).thenReturn(ConversationState.READY);
            when(propertiesHandler.getUserMemoryStore()).thenReturn(null);

            Map<String, Context> contexts = new HashMap<>();
            contexts.put("lang", new Context(Context.ContextType.string, "en"));

            var conv = createConversation();
            conv.say("hello", contexts);

            verify(currentStep).addConversationOutputMap(eq("context"), any());
        }

        @Test
        @DisplayName("say with empty message does not store input")
        void sayEmptyMessageSkipsInput() throws Exception {
            when(memory.getConversationState()).thenReturn(ConversationState.READY);
            when(propertiesHandler.getUserMemoryStore()).thenReturn(null);

            var conv = createConversation();
            conv.say("   ", Map.of());

            verify(currentStep, never()).addConversationOutputString(eq("input"), anyString());
        }
    }
}
