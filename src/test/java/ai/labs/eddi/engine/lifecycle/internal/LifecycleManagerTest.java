/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.lifecycle.internal;

import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.lifecycle.IComponentCache;
import ai.labs.eddi.engine.lifecycle.IConversation;
import ai.labs.eddi.engine.lifecycle.TaskId;
import ai.labs.eddi.engine.audit.IAuditEntryCollector;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.lifecycle.ConversationEventSink;
import ai.labs.eddi.engine.lifecycle.ILifecycleTask;
import ai.labs.eddi.engine.lifecycle.exceptions.ConversationStopException;
import ai.labs.eddi.engine.lifecycle.exceptions.LifecycleException;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.ConversationStep;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.Data;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.ArgumentCaptor;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.Map;
import java.util.Set;

import static ai.labs.eddi.engine.memory.MemoryKeys.ACTIONS;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@DisplayName("LifecycleManager Tests")
class LifecycleManagerTest {

    private IComponentCache componentCache;
    private IResourceStore.IResourceId workflowId;
    private LifecycleManager lifecycleManager;

    @BeforeEach
    void setUp() {
        componentCache = mock(IComponentCache.class);
        workflowId = mock(IResourceStore.IResourceId.class);
        when(workflowId.getId()).thenReturn("wf1");
        when(workflowId.getVersion()).thenReturn(1);

        lifecycleManager = new LifecycleManager(componentCache, workflowId);
    }

    @Nested
    @DisplayName("addLifecycleTask")
    class AddLifecycleTaskTests {

        @Test
        @DisplayName("null task throws IllegalArgumentException")
        void addNull() {
            assertThrows(IllegalArgumentException.class, () -> lifecycleManager.addLifecycleTask(null));
        }

        @Test
        @DisplayName("valid task is accepted")
        void addValidTask() {
            var task = mock(ILifecycleTask.class);
            when(task.getId()).thenReturn(new TaskId("task1"));
            assertDoesNotThrow(() -> lifecycleManager.addLifecycleTask(task));
        }
    }

    @Nested
    @DisplayName("executeLifecycle")
    class ExecuteLifecycleTests {

        @Test
        @DisplayName("null memory throws IllegalArgumentException")
        void nullMemory() {
            assertThrows(IllegalArgumentException.class,
                    () -> lifecycleManager.executeLifecycle(null, null));
        }

        @Test
        @DisplayName("empty task list completes without exception")
        void emptyTaskList() {
            var memory = mock(IConversationMemory.class);
            assertDoesNotThrow(() -> lifecycleManager.executeLifecycle(memory, null));
        }

        @Test
        @DisplayName("single task executes successfully")
        void singleTask() throws Exception {
            var task = mock(ILifecycleTask.class);
            when(task.getId()).thenReturn(new TaskId("parser"));
            when(task.getType()).thenReturn("input");

            lifecycleManager.addLifecycleTask(task);

            var memory = mock(IConversationMemory.class);
            var currentStep = mock(IConversationMemory.IWritableConversationStep.class);
            when(memory.getCurrentStep()).thenReturn(currentStep);
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn("agent1");

            when(componentCache.getComponentMap("parser")).thenReturn(new HashMap<>());

            lifecycleManager.executeLifecycle(memory, null);

            verify(task).execute(eq(memory), any());
        }

        @Test
        @DisplayName("multiple tasks execute in order")
        void multipleTasks() throws Exception {
            var task1 = mock(ILifecycleTask.class);
            when(task1.getId()).thenReturn(new TaskId("parser"));
            when(task1.getType()).thenReturn("input");

            var task2 = mock(ILifecycleTask.class);
            when(task2.getId()).thenReturn(new TaskId("behavior"));
            when(task2.getType()).thenReturn("behavior_rules");

            lifecycleManager.addLifecycleTask(task1);
            lifecycleManager.addLifecycleTask(task2);

            var memory = mock(IConversationMemory.class);
            var currentStep = mock(IConversationMemory.IWritableConversationStep.class);
            when(memory.getCurrentStep()).thenReturn(currentStep);
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn("agent1");

            when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());

            lifecycleManager.executeLifecycle(memory, null);

            var inOrder = inOrder(task1, task2);
            inOrder.verify(task1).execute(eq(memory), any());
            inOrder.verify(task2).execute(eq(memory), any());
        }

        @Test
        @DisplayName("STOP_CONVERSATION action throws ConversationStopException")
        void stopConversation() throws Exception {
            var task = mock(ILifecycleTask.class);
            when(task.getId()).thenReturn(new TaskId("behavior"));
            when(task.getType()).thenReturn("behavior_rules");

            lifecycleManager.addLifecycleTask(task);

            var memory = mock(IConversationMemory.class);
            var currentStep = mock(IConversationMemory.IWritableConversationStep.class);
            when(memory.getCurrentStep()).thenReturn(currentStep);
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn("agent1");

            when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());

            // Simulate STOP_CONVERSATION action
            var actionData = mock(IData.class);
            when(currentStep.getLatestData(ACTIONS)).thenReturn(actionData);
            when(actionData.getResult()).thenReturn(List.of(IConversation.STOP_CONVERSATION));

            assertThrows(ConversationStopException.class,
                    () -> lifecycleManager.executeLifecycle(memory, null));
        }

        @Test
        @DisplayName("task failure propagates LifecycleException")
        void taskFailure() throws Exception {
            var task = mock(ILifecycleTask.class);
            when(task.getId()).thenReturn(new TaskId("llm"));
            when(task.getType()).thenReturn("langchain");

            doThrow(new LifecycleException("LLM failed"))
                    .when(task).execute(any(), any());

            lifecycleManager.addLifecycleTask(task);

            var memory = mock(IConversationMemory.class);
            var currentStep = mock(IConversationMemory.IWritableConversationStep.class);
            when(memory.getCurrentStep()).thenReturn(currentStep);
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn("agent1");

            when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());

            assertThrows(LifecycleException.class,
                    () -> lifecycleManager.executeLifecycle(memory, null));
        }

        @Test
        @DisplayName("RuntimeException in task is wrapped in LifecycleException")
        void runtimeException() throws Exception {
            var task = mock(ILifecycleTask.class);
            when(task.getId()).thenReturn(new TaskId("broken"));
            when(task.getType()).thenReturn("custom");

            doThrow(new RuntimeException("NPE"))
                    .when(task).execute(any(), any());

            lifecycleManager.addLifecycleTask(task);

            var memory = mock(IConversationMemory.class);
            var currentStep = mock(IConversationMemory.IWritableConversationStep.class);
            when(memory.getCurrentStep()).thenReturn(currentStep);
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn("agent1");

            when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());

            assertThrows(LifecycleException.class,
                    () -> lifecycleManager.executeLifecycle(memory, null));
        }
    }

    @Nested
    @DisplayName("Selective Execution (lifecycleTaskTypes)")
    class SelectiveExecutionTests {

        @Test
        @DisplayName("filter by type — only matching and subsequent tasks execute")
        void filterByType() throws Exception {
            var parser = mock(ILifecycleTask.class);
            when(parser.getId()).thenReturn(new TaskId("parser"));
            when(parser.getType()).thenReturn("input");

            var behavior = mock(ILifecycleTask.class);
            when(behavior.getId()).thenReturn(new TaskId("behavior"));
            when(behavior.getType()).thenReturn("behavior_rules");

            var output = mock(ILifecycleTask.class);
            when(output.getId()).thenReturn(new TaskId("output"));
            when(output.getType()).thenReturn("output");

            lifecycleManager.addLifecycleTask(parser);
            lifecycleManager.addLifecycleTask(behavior);
            lifecycleManager.addLifecycleTask(output);

            var memory = mock(IConversationMemory.class);
            var currentStep = mock(IConversationMemory.IWritableConversationStep.class);
            when(memory.getCurrentStep()).thenReturn(currentStep);
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn("agent1");

            when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());

            // Execute only from "behavior_rules" onward
            lifecycleManager.executeLifecycle(memory, List.of("behavior_rules"));

            verify(parser, never()).execute(any(), any());
            verify(behavior).execute(eq(memory), any());
            verify(output).execute(eq(memory), any());
        }

        @Test
        @DisplayName("filter with no match — no tasks execute")
        void filterNoMatch() throws Exception {
            var parser = mock(ILifecycleTask.class);
            when(parser.getId()).thenReturn(new TaskId("parser"));
            when(parser.getType()).thenReturn("input");

            lifecycleManager.addLifecycleTask(parser);

            var memory = mock(IConversationMemory.class);
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn("agent1");

            lifecycleManager.executeLifecycle(memory, List.of("nonexistent_type"));

            verify(parser, never()).execute(any(), any());
        }
    }

    @Nested
    @DisplayName("Strict Write Discipline")
    class StrictWriteDisciplineTests {

        @Test
        @DisplayName("task failure with strict write enabled — uncommits data and injects error digest")
        void taskFailureWithStrictWrite() throws Exception {
            var task = mock(ILifecycleTask.class);
            when(task.getId()).thenReturn(new TaskId("llm_task"));
            when(task.getType()).thenReturn("langchain");

            doThrow(new LifecycleException("API timeout"))
                    .when(task).execute(any(), any());

            lifecycleManager.addLifecycleTask(task);

            var memory = mock(IConversationMemory.class);
            var currentStep = mock(ConversationStep.class);
            when(memory.getCurrentStep()).thenReturn(currentStep);
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn("agent1");

            // Enable strict write discipline
            var memoryPolicy = new AgentConfiguration.MemoryPolicy();
            var swd = new AgentConfiguration.StrictWriteDiscipline();
            swd.setEnabled(true);
            swd.setOnFailure("digest");
            memoryPolicy.setStrictWriteDiscipline(swd);
            when(memory.getMemoryPolicy()).thenReturn(memoryPolicy);

            // Pre-execution snapshot
            when(currentStep.snapshotDataIdentities()).thenReturn(new HashMap<>());
            when(currentStep.snapshotOutputKeys()).thenReturn(new HashSet<>());
            when(currentStep.getAllElements()).thenReturn(new LinkedList<>());
            when(currentStep.getConversationOutput()).thenReturn(new ConversationOutput());

            when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());

            assertThrows(LifecycleException.class,
                    () -> lifecycleManager.executeLifecycle(memory, null));

            // Verify error digest was injected
            verify(currentStep).addConversationOutputList(eq("taskErrors"), anyList());
            verify(currentStep).storeData(any(Data.class));
        }

        @Test
        @DisplayName("task failure with strict write exclude_all — no digest, but data uncommitted")
        void taskFailureExcludeAll() throws Exception {
            var task = mock(ILifecycleTask.class);
            when(task.getId()).thenReturn(new TaskId("api_task"));
            when(task.getType()).thenReturn("httpcalls");

            doThrow(new LifecycleException("API error"))
                    .when(task).execute(any(), any());

            lifecycleManager.addLifecycleTask(task);

            var memory = mock(IConversationMemory.class);
            var currentStep = mock(ConversationStep.class);
            when(memory.getCurrentStep()).thenReturn(currentStep);
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn("agent1");

            var memoryPolicy = new AgentConfiguration.MemoryPolicy();
            var swd = new AgentConfiguration.StrictWriteDiscipline();
            swd.setEnabled(true);
            swd.setOnFailure("exclude_all");
            memoryPolicy.setStrictWriteDiscipline(swd);
            when(memory.getMemoryPolicy()).thenReturn(memoryPolicy);

            when(currentStep.snapshotDataIdentities()).thenReturn(new HashMap<>());
            when(currentStep.snapshotOutputKeys()).thenReturn(new HashSet<>());
            when(currentStep.getAllElements()).thenReturn(new LinkedList<>());
            when(currentStep.getConversationOutput()).thenReturn(new ConversationOutput());

            when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());

            assertThrows(LifecycleException.class,
                    () -> lifecycleManager.executeLifecycle(memory, null));

            // Verify failure action was still injected (always happens)
            verify(currentStep, atLeastOnce()).set(eq(ACTIONS), anyList());
        }

        private IConversationMemory memoryWithPolicy(ConversationStep currentStep, String onFailure, boolean continueOnFailure) {
            var memory = mock(IConversationMemory.class);
            when(memory.getCurrentStep()).thenReturn(currentStep);
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn("agent1");
            var memoryPolicy = new AgentConfiguration.MemoryPolicy();
            var swd = new AgentConfiguration.StrictWriteDiscipline();
            swd.setEnabled(true);
            swd.setOnFailure(onFailure);
            swd.setContinueOnFailure(continueOnFailure);
            memoryPolicy.setStrictWriteDiscipline(swd);
            when(memory.getMemoryPolicy()).thenReturn(memoryPolicy);
            when(currentStep.snapshotDataIdentities()).thenReturn(new HashMap<>());
            when(currentStep.snapshotOutputKeys()).thenReturn(new HashSet<>());
            when(currentStep.getAllElements()).thenReturn(new LinkedList<>());
            when(currentStep.getConversationOutput()).thenReturn(new ConversationOutput());
            when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());
            return memory;
        }

        private ILifecycleTask task(String id, String type) {
            var task = mock(ILifecycleTask.class);
            when(task.getId()).thenReturn(new TaskId(id));
            when(task.getType()).thenReturn(type);
            return task;
        }

        /**
         * Live-reproduced: with the LLM task failing, every such turn returned an empty
         * reply in state ERROR, and a fallback rule could only fire on the NEXT turn.
         * With continueOnFailure the remaining tasks run, so the output task can render
         * a fallback keyed on task_failed_<taskId> in the same turn.
         */
        @Test
        @DisplayName("continueOnFailure — the failure is recorded and the remaining tasks still run")
        void continueOnFailureRunsTheRemainingTasks() throws Exception {
            var failing = task("ai.labs.llm", "langchain");
            doThrow(new LifecycleException("model down")).when(failing).execute(any(), any());
            var output = task("ai.labs.output", "output");
            lifecycleManager.addLifecycleTask(failing);
            lifecycleManager.addLifecycleTask(output);
            var currentStep = mock(ConversationStep.class);
            var memory = memoryWithPolicy(currentStep, "digest", true);

            assertDoesNotThrow(() -> lifecycleManager.executeLifecycle(memory, null));

            verify(output).execute(eq(memory), any());
            verify(currentStep).addConversationOutputList(eq("taskErrors"), anyList());
            verify(currentStep, atLeastOnce()).set(eq(ACTIONS), argThat(actions -> actions.contains("task_failed_ai.labs.llm")));
        }

        @Test
        @DisplayName("continueOnFailure off (the default) — the pipeline still stops at the failure")
        void defaultStillStops() throws Exception {
            var failing = task("ai.labs.llm", "langchain");
            doThrow(new LifecycleException("model down")).when(failing).execute(any(), any());
            var output = task("ai.labs.output", "output");
            lifecycleManager.addLifecycleTask(failing);
            lifecycleManager.addLifecycleTask(output);
            var memory = memoryWithPolicy(mock(ConversationStep.class), "digest", false);

            assertThrows(LifecycleException.class, () -> lifecycleManager.executeLifecycle(memory, null));
            verify(output, never()).execute(any(), any());
        }

        /**
         * keep_all rolls nothing back, which is why it is not "effectively enabled" —
         * but the documented task_failed_<taskId> action must still be emitted: it is
         * the only hook a fallback rule has.
         */
        @Test
        @DisplayName("keep_all — no rollback, no digest, but the task_failed action is emitted")
        void keepAllStillEmitsTheFailureAction() throws Exception {
            var failing = task("ai.labs.llm", "langchain");
            doThrow(new LifecycleException("model down")).when(failing).execute(any(), any());
            lifecycleManager.addLifecycleTask(failing);
            var currentStep = mock(ConversationStep.class);
            var memory = memoryWithPolicy(currentStep, "keep_all", false);

            assertThrows(LifecycleException.class, () -> lifecycleManager.executeLifecycle(memory, null));

            verify(currentStep, atLeastOnce()).set(eq(ACTIONS), argThat(actions -> actions.contains("task_failed_ai.labs.llm")));
            verify(currentStep, never()).addConversationOutputList(eq("taskErrors"), anyList());
            verify(currentStep, never()).snapshotDataIdentities();
        }

        @Test
        @DisplayName("the digest keeps a provider's message, drops its exception class names and raw JSON")
        void digestIsConcise() {
            var e = new LifecycleException("Chat model execution failed: dev.langchain4j.exception.ModelNotFoundException: "
                    + "{\"error\":\"model 'does-not-exist:1b' not found\"}");
            var anthropic = new LifecycleException("dev.langchain4j.exception.InvalidRequestException: {\"type\":\"error\",\"error\":"
                    + "{\"type\":\"invalid_request_error\",\"message\":\"temperature is deprecated for this model.\"},\"request_id\":\"req_1\"}");

            assertEquals("Chat model execution failed: model 'does-not-exist:1b' not found", LifecycleManager.summarizeException(e));
            assertEquals("temperature is deprecated for this model.", LifecycleManager.summarizeException(anthropic));
        }
    }

    @Nested
    @DisplayName("A failed task is reported to the caller")
    class CallerFailureReport {

        private ConversationStep failingTurn(Exception failure, AgentConfiguration.MemoryPolicy memoryPolicy) throws Exception {
            var task = mock(ILifecycleTask.class);
            when(task.getId()).thenReturn(new TaskId("ai.labs.llm"));
            when(task.getType()).thenReturn("langchain");
            doThrow(failure).when(task).execute(any(), any());
            lifecycleManager.addLifecycleTask(task);

            var memory = mock(IConversationMemory.class);
            var currentStep = mock(ConversationStep.class);
            when(memory.getCurrentStep()).thenReturn(currentStep);
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn("agent1");
            when(memory.getMemoryPolicy()).thenReturn(memoryPolicy);
            when(currentStep.snapshotDataIdentities()).thenReturn(new HashMap<>());
            when(currentStep.snapshotOutputKeys()).thenReturn(new HashSet<>());
            when(currentStep.getAllElements()).thenReturn(new LinkedList<>());
            when(currentStep.getConversationOutput()).thenReturn(new ConversationOutput());
            when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());

            assertThrows(LifecycleException.class, () -> lifecycleManager.executeLifecycle(memory, null));
            return currentStep;
        }

        /**
         * The default. The turn used to come back as ERROR with an empty output: no
         * reply and no reason, on the plain and the streaming path alike.
         */
        @Test
        @DisplayName("without strict write, the output carries the failure and its actual reason")
        @SuppressWarnings("unchecked")
        void reportedWithoutStrictWrite() throws Exception {
            var providerRejection = new RuntimeException("{\"type\":\"error\",\"error\":{\"type\":\"invalid_request_error\","
                    + "\"message\":\"`temperature` is deprecated for this model.\"},\"request_id\":\"req_1\"}");
            var failure = new LifecycleException("Streaming chat failed", new RuntimeException("wrapped", providerRejection));

            ConversationStep step = failingTurn(failure, null);

            var reported = ArgumentCaptor.forClass(List.class);
            verify(step).addConversationOutputList(eq("taskErrors"), reported.capture());
            var entry = (Map<String, Object>) reported.getValue().getFirst();
            assertEquals("errorDigest", entry.get("type"));
            assertEquals("langchain", entry.get("taskType"));
            assertEquals("Task 'eddi://ai.labs.llm' failed: Streaming chat failed: `temperature` is deprecated for this model.",
                    entry.get("text"));
        }

        @Test
        @DisplayName("without strict write, nothing the model reads is touched — only the output is")
        void reportDoesNotReachTheModel() throws Exception {
            ConversationStep step = failingTurn(new LifecycleException("boom"), null);

            verify(step, never()).storeData(any(Data.class));
            verify(step, never()).set(eq(ACTIONS), anyList());
        }

        @Test
        @DisplayName("strict write with exclude_all still reports nothing")
        void excludeAllStaysSilent() throws Exception {
            var memoryPolicy = new AgentConfiguration.MemoryPolicy();
            var swd = new AgentConfiguration.StrictWriteDiscipline();
            swd.setEnabled(true);
            swd.setOnFailure("exclude_all");
            memoryPolicy.setStrictWriteDiscipline(swd);

            ConversationStep step = failingTurn(new LifecycleException("boom"), memoryPolicy);

            verify(step, never()).addConversationOutputList(eq("taskErrors"), anyList());
        }

        @Test
        @DisplayName("the report is redacted — it leaves the server")
        @SuppressWarnings("unchecked")
        void reportIsRedacted() throws Exception {
            ConversationStep step = failingTurn(
                    new LifecycleException("rejected key sk-abcdefghijklmnopqrstuvwxyz123456 at https://internal.example/v1"), null);

            var reported = ArgumentCaptor.forClass(List.class);
            verify(step).addConversationOutputList(eq("taskErrors"), reported.capture());
            String text = (String) ((Map<String, Object>) reported.getValue().getFirst()).get("text");
            assertFalse(text.contains("sk-abcdefghijklmnopqrstuvwxyz123456"), text);
            assertFalse(text.contains("internal.example"), text);
        }
    }

    @Nested
    @DisplayName("Event Sink Integration")
    class EventSinkTests {

        @Test
        @DisplayName("event sink receives task_start and task_complete events")
        void eventSinkNotified() throws Exception {
            var task = mock(ILifecycleTask.class);
            when(task.getId()).thenReturn(new TaskId("parser"));
            when(task.getType()).thenReturn("input");

            lifecycleManager.addLifecycleTask(task);

            var memory = mock(IConversationMemory.class);
            var currentStep = mock(IConversationMemory.IWritableConversationStep.class);
            when(memory.getCurrentStep()).thenReturn(currentStep);
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn("agent1");

            var eventSink = mock(ConversationEventSink.class);
            when(memory.getEventSink()).thenReturn(eventSink);

            when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());

            lifecycleManager.executeLifecycle(memory, null);

            verify(eventSink).onTaskStart(new TaskId("parser"), "input", 0);
            verify(eventSink).onTaskComplete(eq(new TaskId("parser")), eq("input"), anyLong(), anyMap());
        }
    }

    @Nested
    @DisplayName("Audit Collector Integration")
    class AuditCollectorTests {

        @Test
        @DisplayName("audit collector receives audit entry when set")
        void auditCollectorNotified() throws Exception {
            var task = mock(ILifecycleTask.class);
            when(task.getId()).thenReturn(new TaskId("behavior"));
            when(task.getType()).thenReturn("behavior_rules");

            lifecycleManager.addLifecycleTask(task);

            var memory = mock(IConversationMemory.class);
            var currentStep = mock(IConversationMemory.IWritableConversationStep.class);
            when(memory.getCurrentStep()).thenReturn(currentStep);
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn("agent1");
            when(memory.getAgentVersion()).thenReturn(1);
            when(memory.size()).thenReturn(1);

            var auditCollector = mock(IAuditEntryCollector.class);
            when(memory.getAuditCollector()).thenReturn(auditCollector);

            when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());

            lifecycleManager.executeLifecycle(memory, null);

            verify(auditCollector).collect(any());
        }

        @Test
        @DisplayName("a failing audit collector does not mask the original task exception")
        void auditFailureDoesNotMaskTaskException() throws Exception {
            var task = mock(ILifecycleTask.class);
            when(task.getId()).thenReturn(new TaskId("behavior"));
            when(task.getType()).thenReturn("behavior_rules");
            doThrow(new RuntimeException("task blew up"))
                    .when(task).execute(any(), any());

            lifecycleManager.addLifecycleTask(task);

            var memory = mock(IConversationMemory.class);
            var currentStep = mock(IConversationMemory.IWritableConversationStep.class);
            when(memory.getCurrentStep()).thenReturn(currentStep);
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn("agent1");
            when(memory.getAgentVersion()).thenReturn(1);
            when(memory.size()).thenReturn(1);

            var auditCollector = mock(IAuditEntryCollector.class);
            doThrow(new RuntimeException("audit ledger unavailable"))
                    .when(auditCollector).collect(any());
            when(memory.getAuditCollector()).thenReturn(auditCollector);

            when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());

            var thrown = assertThrows(LifecycleException.class,
                    () -> lifecycleManager.executeLifecycle(memory, null));

            assertEquals("task blew up", thrown.getCause().getMessage(),
                    "the original task failure must be the reported cause, not the audit error");
            assertTrue(Arrays.stream(thrown.getCause().getSuppressed())
                    .anyMatch(s -> "audit ledger unavailable".equals(s.getMessage())),
                    "the audit failure should ride along as suppressed, not be swallowed");
        }
    }

    @Nested
    @DisplayName("Thread Interruption")
    class ThreadInterruptionTests {

        @Test
        @DisplayName("interrupted thread throws LifecycleInterruptedException")
        void interruptedThread() {
            var task = mock(ILifecycleTask.class);
            when(task.getId()).thenReturn(new TaskId("parser"));
            when(task.getType()).thenReturn("input");

            lifecycleManager.addLifecycleTask(task);

            var memory = mock(IConversationMemory.class);
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn("agent1");

            // Interrupt the current thread before execution
            Thread.currentThread().interrupt();

            try {
                assertThrows(LifecycleException.LifecycleInterruptedException.class,
                        () -> lifecycleManager.executeLifecycle(memory, null));
            } finally {
                // Clear interrupt flag so it doesn't affect other tests
                Thread.interrupted();
            }
        }

        /**
         * The in-loop interrupt check only guards the transition INTO a task, so an
         * interrupt that landed while the LAST task ran was never observed: the loop
         * ran out and the turn returned as if it had completed cleanly. That matters
         * because the runtime watchdog abandons a timed-out turn by interrupting the
         * pipeline thread and nothing else — {@code AbandonableFuture#cancel} sets its
         * own {@code abandoned} flag and interrupts, it never sets the memory's cancel
         * flag — and then discards the completion, so the "clean" turn went on to
         * commit long-term property writes for a conversation document that was thrown
         * away.
         */
        @Test
        @Timeout(15)
        @DisplayName("an interrupt that lands WHILE the last task runs stops the turn (watchdog abandonment)")
        void interruptDuringLastTaskIsObserved() throws Exception {
            var task = mock(ILifecycleTask.class);
            when(task.getId()).thenReturn(new TaskId("ai.labs.output"));
            when(task.getType()).thenReturn("output");
            lifecycleManager.addLifecycleTask(task);

            var memory = mock(IConversationMemory.class);
            var currentStep = mock(IConversationMemory.IWritableConversationStep.class);
            when(memory.getCurrentStep()).thenReturn(currentStep);
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn("agent1");
            when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());
            // The abandonment path signals ONLY by interrupt — the cancel flag stays
            // false, which is exactly why re-checking isCancelled() alone is not enough.
            when(memory.isCancelled()).thenReturn(false);

            var pipelineThread = Thread.currentThread();
            var taskEntered = new CountDownLatch(1);

            // The task returns only once the interrupt has actually landed — that is
            // the interleaving under test and it makes the race deterministic without
            // a sleep. It must NOT block interruptibly: an await() would consume the
            // interrupt and clear the flag before the exit check reads it.
            doAnswer(invocation -> {
                taskEntered.countDown();
                long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (!Thread.currentThread().isInterrupted()) {
                    if (System.nanoTime() - deadlineNanos > 0) {
                        fail("watchdog thread never interrupted the pipeline thread");
                    }
                    Thread.onSpinWait();
                }
                return null;
            }).when(task).execute(any(), any());

            var watchdog = new Thread(() -> {
                try {
                    assertTrue(taskEntered.await(10, TimeUnit.SECONDS), "task never started");
                    pipelineThread.interrupt();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }, "watchdog-abandon");
            watchdog.start();

            boolean interruptFlagSurvived;
            try {
                assertThrows(LifecycleException.LifecycleInterruptedException.class,
                        () -> lifecycleManager.executeLifecycle(memory, null));
            } finally {
                // Read (and thereby clear) the flag BEFORE joining: join() is itself
                // interruptible, so on a still-interrupted thread it would throw and
                // clear the flag before it could be asserted on.
                interruptFlagSurvived = Thread.interrupted();
                watchdog.join(10_000);
            }

            // The task ran to completion (an interrupt is not a kill), but the turn
            // must not be reported as clean — and the flag must still be set on exit
            // so the runtime's own abandonment check still sees it.
            verify(task).execute(any(), any());
            assertTrue(interruptFlagSurvived, "the exit check must not swallow the interrupt flag");
        }
    }

    @Nested
    @DisplayName("Strict Write Discipline — Edge Cases")
    class StrictWriteDisciplineEdgeCases {

        @Test
        @DisplayName("keep_all mode — isEffectivelyEnabled() returns false, no SWD applied")
        void keepAllMode() throws Exception {
            var task = mock(ILifecycleTask.class);
            when(task.getId()).thenReturn(new TaskId("llm_task"));
            when(task.getType()).thenReturn("langchain");

            doThrow(new LifecycleException("LLM error"))
                    .when(task).execute(any(), any());

            lifecycleManager.addLifecycleTask(task);

            var memory = mock(IConversationMemory.class);
            var currentStep = mock(IConversationMemory.IWritableConversationStep.class);
            when(memory.getCurrentStep()).thenReturn(currentStep);
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn("agent1");

            // keep_all mode makes isEffectivelyEnabled() return false
            var memoryPolicy = new AgentConfiguration.MemoryPolicy();
            var swd = new AgentConfiguration.StrictWriteDiscipline();
            swd.setEnabled(true);
            swd.setOnFailure("keep_all");
            memoryPolicy.setStrictWriteDiscipline(swd);
            when(memory.getMemoryPolicy()).thenReturn(memoryPolicy);

            when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());

            assertThrows(LifecycleException.class,
                    () -> lifecycleManager.executeLifecycle(memory, null));

            // keep_all → isEffectivelyEnabled() is false → no strict write applied
            verify(currentStep, never()).addConversationOutputList(anyString(), anyList());
        }

        @Test
        @DisplayName("null memoryPolicy — strict write discipline not applied")
        void nullMemoryPolicy() throws Exception {
            var task = mock(ILifecycleTask.class);
            when(task.getId()).thenReturn(new TaskId("failing_task"));
            when(task.getType()).thenReturn("custom");

            doThrow(new LifecycleException("fail"))
                    .when(task).execute(any(), any());

            lifecycleManager.addLifecycleTask(task);

            var memory = mock(IConversationMemory.class);
            var currentStep = mock(IConversationMemory.IWritableConversationStep.class);
            when(memory.getCurrentStep()).thenReturn(currentStep);
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn("agent1");
            when(memory.getMemoryPolicy()).thenReturn(null);

            when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());

            assertThrows(LifecycleException.class,
                    () -> lifecycleManager.executeLifecycle(memory, null));

            // No strict write discipline applied — no uncommit, no digest
            verify(currentStep, never()).addConversationOutputList(anyString(), anyList());
        }

        @Test
        @DisplayName("disabled strict write — no uncommit even on failure")
        void disabledStrictWrite() throws Exception {
            var task = mock(ILifecycleTask.class);
            when(task.getId()).thenReturn(new TaskId("failing_task"));
            when(task.getType()).thenReturn("custom");

            doThrow(new LifecycleException("fail"))
                    .when(task).execute(any(), any());

            lifecycleManager.addLifecycleTask(task);

            var memory = mock(IConversationMemory.class);
            var currentStep = mock(IConversationMemory.IWritableConversationStep.class);
            when(memory.getCurrentStep()).thenReturn(currentStep);
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn("agent1");

            var memoryPolicy = new AgentConfiguration.MemoryPolicy();
            var swd = new AgentConfiguration.StrictWriteDiscipline();
            swd.setEnabled(false);
            memoryPolicy.setStrictWriteDiscipline(swd);
            when(memory.getMemoryPolicy()).thenReturn(memoryPolicy);

            when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());

            assertThrows(LifecycleException.class,
                    () -> lifecycleManager.executeLifecycle(memory, null));

            // Strict write is disabled — no error digest
            verify(currentStep, never()).addConversationOutputList(anyString(), anyList());
        }

        @Test
        @DisplayName("failure after first task — second task does NOT execute")
        void failureStopsPipeline() throws Exception {
            var task1 = mock(ILifecycleTask.class);
            when(task1.getId()).thenReturn(new TaskId("parser"));
            when(task1.getType()).thenReturn("input");

            var task2 = mock(ILifecycleTask.class);
            when(task2.getId()).thenReturn(new TaskId("behavior"));
            when(task2.getType()).thenReturn("behavior_rules");

            doThrow(new LifecycleException("parse error"))
                    .when(task1).execute(any(), any());

            lifecycleManager.addLifecycleTask(task1);
            lifecycleManager.addLifecycleTask(task2);

            var memory = mock(IConversationMemory.class);
            var currentStep = mock(IConversationMemory.IWritableConversationStep.class);
            when(memory.getCurrentStep()).thenReturn(currentStep);
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn("agent1");

            when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());

            assertThrows(LifecycleException.class,
                    () -> lifecycleManager.executeLifecycle(memory, null));

            verify(task1).execute(any(), any());
            verify(task2, never()).execute(any(), any());
        }
    }

    @Nested
    @DisplayName("Selective Execution — Additional")
    class SelectiveExecutionAdditionalTests {

        @Test
        @DisplayName("empty lifecycleTaskTypes — all tasks execute (same as null)")
        void emptyListExecutesAll() throws Exception {
            var task = mock(ILifecycleTask.class);
            when(task.getId()).thenReturn(new TaskId("parser"));
            when(task.getType()).thenReturn("input");

            lifecycleManager.addLifecycleTask(task);

            var memory = mock(IConversationMemory.class);
            var currentStep = mock(IConversationMemory.IWritableConversationStep.class);
            when(memory.getCurrentStep()).thenReturn(currentStep);
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn("agent1");

            when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());

            lifecycleManager.executeLifecycle(memory, List.of());

            verify(task).execute(eq(memory), any());
        }
    }

    @Nested
    @DisplayName("Null TaskId Guard")
    class NullTaskIdTests {

        @Test
        @DisplayName("task with null id throws LifecycleException")
        void nullTaskIdThrows() {
            var task = mock(ILifecycleTask.class);
            when(task.getId()).thenReturn(null);

            lifecycleManager.addLifecycleTask(task);

            var memory = mock(IConversationMemory.class);
            var currentStep = mock(IConversationMemory.IWritableConversationStep.class);
            when(memory.getCurrentStep()).thenReturn(currentStep);
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn("agent1");

            var ex = assertThrows(LifecycleException.class,
                    () -> lifecycleManager.executeLifecycle(memory, null));
            assertTrue(ex.getMessage().contains("null TaskId"));
        }
    }

    @Nested
    @DisplayName("handleTaskFailure — Output Rollback")
    class OutputRollbackTests {

        @Test
        @DisplayName("output keys added by failing task are removed")
        void outputKeysRolledBack() throws Exception {
            var task = mock(ILifecycleTask.class);
            when(task.getId()).thenReturn(new TaskId("llm_task"));
            when(task.getType()).thenReturn("langchain");

            var conversationOutput = new ConversationOutput();
            // Pre-existing key that should survive rollback
            conversationOutput.put("existingKey", "existingValue");

            var currentStep = mock(ConversationStep.class);
            // Snapshot before: only "existingKey"
            when(currentStep.snapshotOutputKeys()).thenReturn(new LinkedHashSet<>(Set.of("existingKey")));
            when(currentStep.snapshotDataIdentities()).thenReturn(new HashMap<>());
            when(currentStep.getAllElements()).thenReturn(new LinkedList<>());
            when(currentStep.getConversationOutput()).thenReturn(conversationOutput);

            // Simulate task adding a new key before throwing
            doAnswer(invocation -> {
                conversationOutput.put("dirtyKey", "dirtyValue");
                throw new LifecycleException("LLM timeout");
            }).when(task).execute(any(), any());

            lifecycleManager.addLifecycleTask(task);

            var memory = mock(IConversationMemory.class);
            when(memory.getCurrentStep()).thenReturn(currentStep);
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn("agent1");

            var memoryPolicy = new AgentConfiguration.MemoryPolicy();
            var swd = new AgentConfiguration.StrictWriteDiscipline();
            swd.setEnabled(true);
            swd.setOnFailure("exclude_all");
            memoryPolicy.setStrictWriteDiscipline(swd);
            when(memory.getMemoryPolicy()).thenReturn(memoryPolicy);

            when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());

            assertThrows(LifecycleException.class,
                    () -> lifecycleManager.executeLifecycle(memory, null));

            // "dirtyKey" should have been removed, "existingKey" preserved
            assertTrue(conversationOutput.containsKey("existingKey"),
                    "Pre-existing output key should survive rollback");
            assertFalse(conversationOutput.containsKey("dirtyKey"),
                    "Output key added by failed task should be removed");
        }
    }

    @Nested
    @DisplayName("handleTaskFailure — Data Uncommit with Overwritten Entries")
    class DataUncommitOverwriteTests {

        @Test
        @DisplayName("overwritten data entries are marked uncommitted")
        void overwrittenEntriesUncommitted() throws Exception {
            var task = mock(ILifecycleTask.class);
            when(task.getId()).thenReturn(new TaskId("llm_task"));
            when(task.getType()).thenReturn("langchain");

            // Create the "before" IData reference
            IData<?> originalData = mock(IData.class);
            when(originalData.getKey()).thenReturn("someKey");

            // Create the "after" IData reference (different object = overwritten)
            IData<?> overwrittenData = mock(IData.class);
            when(overwrittenData.getKey()).thenReturn("someKey");

            // Snapshot before: "someKey" -> originalData
            var beforeSnapshot = new HashMap<String, IData<?>>();
            beforeSnapshot.put("someKey", originalData);

            var currentStep = mock(ConversationStep.class);
            when(currentStep.snapshotDataIdentities()).thenReturn(beforeSnapshot);
            when(currentStep.snapshotOutputKeys()).thenReturn(new LinkedHashSet<>());
            // After failure: step contains the overwritten entry
            when(currentStep.getAllElements()).thenReturn(new LinkedList<>(List.of(overwrittenData)));
            when(currentStep.getConversationOutput()).thenReturn(new ConversationOutput());

            doThrow(new LifecycleException("fail"))
                    .when(task).execute(any(), any());

            lifecycleManager.addLifecycleTask(task);

            var memory = mock(IConversationMemory.class);
            when(memory.getCurrentStep()).thenReturn(currentStep);
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn("agent1");

            var memoryPolicy = new AgentConfiguration.MemoryPolicy();
            var swd = new AgentConfiguration.StrictWriteDiscipline();
            swd.setEnabled(true);
            swd.setOnFailure("digest");
            memoryPolicy.setStrictWriteDiscipline(swd);
            when(memory.getMemoryPolicy()).thenReturn(memoryPolicy);

            when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());

            assertThrows(LifecycleException.class,
                    () -> lifecycleManager.executeLifecycle(memory, null));

            // overwrittenData is a different reference than originalData → uncommitted
            verify(overwrittenData).setCommitted(false);
        }
    }

    @Nested
    @DisplayName("summarizeException — Edge Cases (via digest mode)")
    class SummarizeExceptionEdgeCaseTests {

        @Test
        @DisplayName("null exception message uses class simple name in digest")
        void nullExceptionMessage() throws Exception {
            var task = mock(ILifecycleTask.class);
            when(task.getId()).thenReturn(new TaskId("llm_task"));
            when(task.getType()).thenReturn("langchain");

            doThrow(new LifecycleException(null))
                    .when(task).execute(any(), any());

            lifecycleManager.addLifecycleTask(task);

            var memory = mock(IConversationMemory.class);
            var currentStep = mock(ConversationStep.class);
            when(memory.getCurrentStep()).thenReturn(currentStep);
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn("agent1");

            var memoryPolicy = new AgentConfiguration.MemoryPolicy();
            var swd = new AgentConfiguration.StrictWriteDiscipline();
            swd.setEnabled(true);
            swd.setOnFailure("digest");
            memoryPolicy.setStrictWriteDiscipline(swd);
            when(memory.getMemoryPolicy()).thenReturn(memoryPolicy);

            when(currentStep.snapshotDataIdentities()).thenReturn(new HashMap<>());
            when(currentStep.snapshotOutputKeys()).thenReturn(new LinkedHashSet<>());
            when(currentStep.getAllElements()).thenReturn(new LinkedList<>());
            when(currentStep.getConversationOutput()).thenReturn(new ConversationOutput());

            when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());

            assertThrows(LifecycleException.class,
                    () -> lifecycleManager.executeLifecycle(memory, null));

            // Verify digest was injected (uses class name since message is null)
            verify(currentStep).addConversationOutputList(eq("taskErrors"), anyList());
            verify(currentStep).storeData(argThat(data -> data instanceof Data<?> d && d.getKey().equals("taskError:eddi://llm_task")
                    && d.getResult().toString().contains("LifecycleException")));
        }

        @Test
        @DisplayName("URL in exception message is stripped to [url]")
        void urlStripping() throws Exception {
            var task = mock(ILifecycleTask.class);
            when(task.getId()).thenReturn(new TaskId("api_task"));
            when(task.getType()).thenReturn("httpcalls");

            doThrow(new LifecycleException("Connection to https://api.example.com/v1/chat refused"))
                    .when(task).execute(any(), any());

            lifecycleManager.addLifecycleTask(task);

            var memory = mock(IConversationMemory.class);
            var currentStep = mock(ConversationStep.class);
            when(memory.getCurrentStep()).thenReturn(currentStep);
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn("agent1");

            var memoryPolicy = new AgentConfiguration.MemoryPolicy();
            var swd = new AgentConfiguration.StrictWriteDiscipline();
            swd.setEnabled(true);
            swd.setOnFailure("digest");
            memoryPolicy.setStrictWriteDiscipline(swd);
            when(memory.getMemoryPolicy()).thenReturn(memoryPolicy);

            when(currentStep.snapshotDataIdentities()).thenReturn(new HashMap<>());
            when(currentStep.snapshotOutputKeys()).thenReturn(new LinkedHashSet<>());
            when(currentStep.getAllElements()).thenReturn(new LinkedList<>());
            when(currentStep.getConversationOutput()).thenReturn(new ConversationOutput());

            when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());

            assertThrows(LifecycleException.class,
                    () -> lifecycleManager.executeLifecycle(memory, null));

            // Verify digest was stored with URL replaced by [url]
            verify(currentStep).storeData(argThat(data -> data instanceof Data<?> d && d.getKey().equals("taskError:eddi://api_task")
                    && d.getResult().toString().contains("[url]")
                    && !d.getResult().toString().contains("https://api.example.com")));
        }

        @Test
        @DisplayName("long exception message is truncated to 200 chars + ellipsis")
        void truncation() throws Exception {
            var task = mock(ILifecycleTask.class);
            when(task.getId()).thenReturn(new TaskId("long_error"));
            when(task.getType()).thenReturn("custom");

            String longMessage = "A".repeat(300);
            doThrow(new LifecycleException(longMessage))
                    .when(task).execute(any(), any());

            lifecycleManager.addLifecycleTask(task);

            var memory = mock(IConversationMemory.class);
            var currentStep = mock(ConversationStep.class);
            when(memory.getCurrentStep()).thenReturn(currentStep);
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn("agent1");

            var memoryPolicy = new AgentConfiguration.MemoryPolicy();
            var swd = new AgentConfiguration.StrictWriteDiscipline();
            swd.setEnabled(true);
            swd.setOnFailure("digest");
            memoryPolicy.setStrictWriteDiscipline(swd);
            when(memory.getMemoryPolicy()).thenReturn(memoryPolicy);

            when(currentStep.snapshotDataIdentities()).thenReturn(new HashMap<>());
            when(currentStep.snapshotOutputKeys()).thenReturn(new LinkedHashSet<>());
            when(currentStep.getAllElements()).thenReturn(new LinkedList<>());
            when(currentStep.getConversationOutput()).thenReturn(new ConversationOutput());

            when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());

            assertThrows(LifecycleException.class,
                    () -> lifecycleManager.executeLifecycle(memory, null));

            // Verify digest was stored with truncated message ending in "..."
            verify(currentStep).storeData(argThat(data -> data instanceof Data<?> d && d.getKey().equals("taskError:eddi://long_error")
                    && d.getResult().toString().endsWith("...")
                    && d.getResult().toString().length() < 300));
        }
    }

    @Nested
    @DisplayName("resolveOnFailureMode — Unknown Mode")
    class UnknownOnFailureModeTests {

        @Test
        @DisplayName("unknown onFailure mode defaults to digest behavior")
        void unknownModeDefaultsToDigest() throws Exception {
            var task = mock(ILifecycleTask.class);
            when(task.getId()).thenReturn(new TaskId("llm_task"));
            when(task.getType()).thenReturn("langchain");

            doThrow(new LifecycleException("fail"))
                    .when(task).execute(any(), any());

            lifecycleManager.addLifecycleTask(task);

            var memory = mock(IConversationMemory.class);
            var currentStep = mock(ConversationStep.class);
            when(memory.getCurrentStep()).thenReturn(currentStep);
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn("agent1");

            var memoryPolicy = new AgentConfiguration.MemoryPolicy();
            var swd = new AgentConfiguration.StrictWriteDiscipline();
            swd.setEnabled(true);
            swd.setOnFailure("bogus_mode"); // unknown mode
            memoryPolicy.setStrictWriteDiscipline(swd);
            when(memory.getMemoryPolicy()).thenReturn(memoryPolicy);

            when(currentStep.snapshotDataIdentities()).thenReturn(new HashMap<>());
            when(currentStep.snapshotOutputKeys()).thenReturn(new LinkedHashSet<>());
            when(currentStep.getAllElements()).thenReturn(new LinkedList<>());
            when(currentStep.getConversationOutput()).thenReturn(new ConversationOutput());

            when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());

            assertThrows(LifecycleException.class,
                    () -> lifecycleManager.executeLifecycle(memory, null));

            // Unknown mode defaults to "digest" → error digest IS injected
            verify(currentStep).addConversationOutputList(eq("taskErrors"), anyList());
            verify(currentStep).storeData(any(Data.class));
        }
    }

    @Nested
    @DisplayName("injectFailureAction — Pre-existing Actions")
    class InjectFailureActionTests {

        @Test
        @DisplayName("failure action list includes pre-existing actions + task_failed action")
        void preExistingActionsPlusFailure() throws Exception {
            var task = mock(ILifecycleTask.class);
            when(task.getId()).thenReturn(new TaskId("llm_task"));
            when(task.getType()).thenReturn("langchain");

            doThrow(new LifecycleException("fail"))
                    .when(task).execute(any(), any());

            lifecycleManager.addLifecycleTask(task);

            var memory = mock(IConversationMemory.class);
            var currentStep = mock(ConversationStep.class);
            when(memory.getCurrentStep()).thenReturn(currentStep);
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn("agent1");

            // Set up pre-existing actions before the task runs
            var preActionData = mock(IData.class);
            when(preActionData.getResult()).thenReturn(List.of("greet", "search"));
            when(currentStep.getLatestData(ACTIONS)).thenReturn(preActionData);

            var memoryPolicy = new AgentConfiguration.MemoryPolicy();
            var swd = new AgentConfiguration.StrictWriteDiscipline();
            swd.setEnabled(true);
            swd.setOnFailure("digest");
            memoryPolicy.setStrictWriteDiscipline(swd);
            when(memory.getMemoryPolicy()).thenReturn(memoryPolicy);

            when(currentStep.snapshotDataIdentities()).thenReturn(new HashMap<>());
            when(currentStep.snapshotOutputKeys()).thenReturn(new LinkedHashSet<>());
            when(currentStep.getAllElements()).thenReturn(new LinkedList<>());
            when(currentStep.getConversationOutput()).thenReturn(new ConversationOutput());

            when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());

            assertThrows(LifecycleException.class,
                    () -> lifecycleManager.executeLifecycle(memory, null));

            // Verify the rebuilt action list contains pre-failure actions + failure action
            verify(currentStep).set(eq(ACTIONS), argThat(actions -> actions instanceof List<?> list
                    && list.size() == 3
                    && list.get(0).equals("greet")
                    && list.get(1).equals("search")
                    && list.get(2).equals("task_failed_llm_task")));
        }
    }

    @Nested
    @DisplayName("buildTaskSummary — Actions, ToolTrace, Confidence")
    class BuildTaskSummaryTests {

        @Test
        @DisplayName("task summary includes actions when present")
        void summaryWithActions() throws Exception {
            var task = mock(ILifecycleTask.class);
            when(task.getId()).thenReturn(new TaskId("behavior"));
            when(task.getType()).thenReturn("behavior_rules");

            lifecycleManager.addLifecycleTask(task);

            var memory = mock(IConversationMemory.class);
            var currentStep = mock(IConversationMemory.IWritableConversationStep.class);
            when(memory.getCurrentStep()).thenReturn(currentStep);
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn("agent1");

            var eventSink = mock(ConversationEventSink.class);
            when(memory.getEventSink()).thenReturn(eventSink);

            // Set up actions data
            var actionData = mock(IData.class);
            when(actionData.getResult()).thenReturn(List.of("greet", "search"));
            when(currentStep.getLatestData(ACTIONS)).thenReturn(actionData);

            when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());

            lifecycleManager.executeLifecycle(memory, null);

            verify(eventSink).onTaskComplete(eq(new TaskId("behavior")), eq("behavior_rules"), anyLong(),
                    argThat(summary -> summary.containsKey("actions")));
        }

        /**
         * Runs one lifecycle turn for a single task of the given type over the given
         * step elements, and returns the summary map handed to {@code onTaskComplete}.
         * <p>
         * Deliberately stubs only {@code getAllElements()} — never
         * {@code getLatestData(...)}. The predecessor of these tests hand-stubbed the
         * exact key the reader computed, which made it assert the reader against its
         * own stub instead of against the key LlmTask actually writes.
         */
        private Map<String, Object> runAndCaptureSummary(String taskType, List<IData<?>> stepElements) throws Exception {
            var task = mock(ILifecycleTask.class);
            when(task.getId()).thenReturn(new TaskId("ai.labs.llm"));
            when(task.getType()).thenReturn(taskType);

            lifecycleManager.addLifecycleTask(task);

            var memory = mock(IConversationMemory.class);
            var currentStep = mock(IConversationMemory.IWritableConversationStep.class);
            when(memory.getCurrentStep()).thenReturn(currentStep);
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn("agent1");
            when(currentStep.getAllElements()).thenReturn(stepElements);

            var eventSink = mock(ConversationEventSink.class);
            when(memory.getEventSink()).thenReturn(eventSink);

            when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());

            lifecycleManager.executeLifecycle(memory, null);

            @SuppressWarnings("unchecked")
            ArgumentCaptor<Map<String, Object>> summaryCaptor = ArgumentCaptor.forClass(Map.class);
            verify(eventSink).onTaskComplete(eq(new TaskId("ai.labs.llm")), eq(taskType), anyLong(),
                    summaryCaptor.capture());
            return summaryCaptor.getValue();
        }

        @Test
        @DisplayName("langchain task: trace key written by LlmTask reaches the summary")
        void summaryIncludesToolTraceForLangchainTask() throws Exception {
            // Exactly the key LlmTask writes for a task with type=openai, id=taskA —
            // see LlmTaskCoverageTest.resume_nonEmptyTrace_stored (writer half).
            var call = Map.<String, Object>of("type", "tool_call", "tool", "weather");
            var result = Map.<String, Object>of("type", "tool_result", "tool", "weather");
            var summary = runAndCaptureSummary("langchain",
                    List.<IData<?>>of(new Data<>("langchain:trace:openai:taskA", List.of(call, result))));

            assertEquals(List.of(call, result), summary.get("toolTrace"));
        }

        @Test
        @DisplayName("langchain task: multiple trace keys are aggregated in write order")
        void summaryAggregatesMultipleToolTraceKeys() throws Exception {
            // LlmTask writes ONE trace key per LLM config task, so a reader that takes
            // only the latest match (getLatestData) silently drops all but the last.
            var first = Map.<String, Object>of("type", "tool_call", "tool", "weather");
            var second = Map.<String, Object>of("type", "tool_call", "tool", "calculator");
            var summary = runAndCaptureSummary("langchain", List.<IData<?>>of(
                    new Data<>("langchain:trace:openai:taskA", List.of(first)),
                    new Data<>("langchain:trace:anthropic:taskB", List.of(second))));

            assertEquals(List.of(first, second), summary.get("toolTrace"));
        }

        @Test
        @DisplayName("secrets in tool arguments/results are redacted before reaching the SSE summary")
        void summaryRedactsSecretsInToolTrace() throws Exception {
            // The summary feeds the task_complete SSE frame, which — unlike the audit
            // ledger — has no redaction of its own. Tool arguments/results are LLM- and
            // user-controlled, so a secret in one must not leave the process verbatim.
            var apiKey = "sk-ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
            var bearer = "Bearer abcdefghijklmnopqrstuvwxyz0123456789";
            var call = Map.<String, Object>of("type", "tool_call", "tool", "http",
                    "arguments", "{\"key\":\"" + apiKey + "\"}");
            var result = Map.<String, Object>of("type", "tool_result", "tool", "http",
                    "result", "authorized with " + bearer);
            var summary = runAndCaptureSummary("langchain",
                    List.<IData<?>>of(new Data<>("langchain:trace:openai:taskA", List.of(call, result))));

            @SuppressWarnings("unchecked")
            var trace = (List<Map<String, Object>>) summary.get("toolTrace");
            assertNotNull(trace);
            var serialized = trace.toString();
            assertFalse(serialized.contains(apiKey),
                    "the raw API key must not reach the SSE summary; saw: " + serialized);
            assertFalse(serialized.contains(bearer),
                    "the raw bearer token must not reach the SSE summary; saw: " + serialized);
            // Non-secret structure is preserved so the live display still works.
            assertEquals("tool_call", trace.get(0).get("type"));
            assertEquals("http", trace.get(0).get("tool"));
        }

        @Test
        @DisplayName("non-langchain task: trace lingering in the step is NOT reported")
        void summaryOmitsToolTraceForNonLangchainTask() throws Exception {
            // Step data survives across tasks, so without the task-type gate every task
            // running after the LLM task would report the LLM's trace as its own.
            var summary = runAndCaptureSummary("behavior_rules", List.<IData<?>>of(
                    new Data<>("langchain:trace:openai:taskA",
                            List.of(Map.<String, Object>of("type", "tool_call", "tool", "weather")))));

            assertFalse(summary.containsKey("toolTrace"));
        }

        @Test
        @DisplayName("langchain task: no trace keys → no toolTrace field")
        void summaryOmitsToolTraceWhenNoTraceKeys() throws Exception {
            var summary = runAndCaptureSummary("langchain", List.<IData<?>>of(
                    new Data<>("input", "hello"),
                    new Data<>("actions", List.of("greet"))));

            assertFalse(summary.containsKey("toolTrace"));
        }

        @Test
        @DisplayName("langchain task: langchain:cascade:trace: is not swept into toolTrace")
        void summaryIgnoresCascadeTraceKey() throws Exception {
            var summary = runAndCaptureSummary("langchain", List.<IData<?>>of(
                    new Data<>("langchain:cascade:trace:taskA",
                            List.of(Map.<String, Object>of("step", 0, "model", "gpt-4o-mini")))));

            assertFalse(summary.containsKey("toolTrace"));
        }

        @Test
        @DisplayName("langchain task: non-List trace result is ignored, not cast")
        void summaryIgnoresNonListTraceResult() throws Exception {
            var summary = assertDoesNotThrow(() -> runAndCaptureSummary("langchain",
                    List.<IData<?>>of(new Data<>("langchain:trace:openai:taskA", "not-a-list"))));

            assertFalse(summary.containsKey("toolTrace"));
        }

        @Test
        @DisplayName("task summary includes confidence when present")
        void summaryWithConfidence() throws Exception {
            var task = mock(ILifecycleTask.class);
            when(task.getId()).thenReturn(new TaskId("llm"));
            when(task.getType()).thenReturn("langchain");

            lifecycleManager.addLifecycleTask(task);

            var memory = mock(IConversationMemory.class);
            var currentStep = mock(IConversationMemory.IWritableConversationStep.class);
            when(memory.getCurrentStep()).thenReturn(currentStep);
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn("agent1");

            var eventSink = mock(ConversationEventSink.class);
            when(memory.getEventSink()).thenReturn(eventSink);

            // Set up confidence data
            IData<Double> confidenceData = mock(IData.class);
            when(confidenceData.getResult()).thenReturn(0.95);
            doReturn(confidenceData).when(currentStep).getLatestData("audit:confidence");

            when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());

            lifecycleManager.executeLifecycle(memory, null);

            verify(eventSink).onTaskComplete(eq(new TaskId("llm")), eq("langchain"), anyLong(),
                    argThat(summary -> summary.containsKey("confidence")));
        }
    }

    @Nested
    @DisplayName("buildAuditEntry — Input/Output/LLM Details")
    class BuildAuditEntryDetailTests {

        @Test
        @DisplayName("audit entry populates input and output data")
        void auditEntryWithInputOutput() throws Exception {
            var task = mock(ILifecycleTask.class);
            when(task.getId()).thenReturn(new TaskId("behavior"));
            when(task.getType()).thenReturn("behavior_rules");

            lifecycleManager.addLifecycleTask(task);

            var memory = mock(IConversationMemory.class);
            var currentStep = mock(IConversationMemory.IWritableConversationStep.class);
            when(memory.getCurrentStep()).thenReturn(currentStep);
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn("agent1");
            when(memory.getAgentVersion()).thenReturn(1);
            when(memory.size()).thenReturn(1);

            // Set up input data
            IData<String> inputData = mock(IData.class);
            when(inputData.getResult()).thenReturn("Hello!");
            doReturn(inputData).when(currentStep).getLatestData("input");

            // Set up output data
            IData<List<String>> outputData = mock(IData.class);
            when(outputData.getResult()).thenReturn(List.of("Hi there!"));
            doReturn(outputData).when(currentStep).getLatestData("output");

            var auditCollector = mock(IAuditEntryCollector.class);
            when(memory.getAuditCollector()).thenReturn(auditCollector);

            when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());

            lifecycleManager.executeLifecycle(memory, null);

            verify(auditCollector).collect(argThat(entry -> {
                assertNotNull(entry.input());
                assertNotNull(entry.output());
                return true;
            }));
        }

        @Test
        @DisplayName("audit entry populates LLM details when compiled_prompt present")
        void auditEntryWithLlmDetails() throws Exception {
            var task = mock(ILifecycleTask.class);
            when(task.getId()).thenReturn(new TaskId("llm_task"));
            when(task.getType()).thenReturn("langchain");

            lifecycleManager.addLifecycleTask(task);

            var memory = mock(IConversationMemory.class);
            var currentStep = mock(IConversationMemory.IWritableConversationStep.class);
            when(memory.getCurrentStep()).thenReturn(currentStep);
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn("agent1");
            when(memory.getAgentVersion()).thenReturn(1);
            when(memory.size()).thenReturn(1);

            // Set up LLM detail data
            IData<String> promptData = mock(IData.class);
            when(promptData.getResult()).thenReturn("You are a helpful assistant");
            doReturn(promptData).when(currentStep).getLatestData("audit:compiled_prompt");

            IData<String> responseData = mock(IData.class);
            when(responseData.getResult()).thenReturn("Hello, how can I help?");
            doReturn(responseData).when(currentStep).getLatestData("audit:model_response");

            IData<String> modelData = mock(IData.class);
            when(modelData.getResult()).thenReturn("gpt-4");
            doReturn(modelData).when(currentStep).getLatestData("audit:model_name");

            // Match the AUDIT_TOKEN_USAGE contract exactly — {inputTokens, outputTokens,
            // totalTokens} — since buildAuditEntry copies this map straight into
            // llmDetail.tokenUsage. A {input, output} fixture would test a shape the
            // producer never emits.
            IData<Map<String, Object>> tokenData = mock(IData.class);
            when(tokenData.getResult()).thenReturn(Map.of("inputTokens", 10, "outputTokens", 20, "totalTokens", 30));
            doReturn(tokenData).when(currentStep).getLatestData("audit:token_usage");

            var auditCollector = mock(IAuditEntryCollector.class);
            when(memory.getAuditCollector()).thenReturn(auditCollector);

            when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());

            lifecycleManager.executeLifecycle(memory, null);

            verify(auditCollector).collect(argThat(entry -> {
                assertNotNull(entry.llmDetail());
                assertTrue(entry.llmDetail().containsKey("compiledPrompt"));
                assertTrue(entry.llmDetail().containsKey("modelResponse"));
                assertTrue(entry.llmDetail().containsKey("modelName"));
                // containsKey alone passed while the entry carried null: assert the value.
                assertEquals(Map.of("inputTokens", 10, "outputTokens", 20, "totalTokens", 30),
                        entry.llmDetail().get("tokenUsage"));
                return true;
            }));
        }

        @Test
        @DisplayName("audit entry omits tokenUsage when no LLM call reported any")
        void auditEntryOmitsTokenUsageWhenAbsent() throws Exception {
            var auditCollector = auditRun(currentStep -> {
                IData<String> promptData = mock(IData.class);
                when(promptData.getResult()).thenReturn("You are a helpful assistant");
                doReturn(promptData).when(currentStep).getLatestData("audit:compiled_prompt");
                // Key present but empty-resulted — the loose "data != null" guard would
                // put a null tokenUsage into llmDetail and ship it to the ledger.
                IData<Map<String, Object>> tokenData = mock(IData.class);
                when(tokenData.getResult()).thenReturn(null);
                doReturn(tokenData).when(currentStep).getLatestData("audit:token_usage");
            });

            verify(auditCollector).collect(argThat(entry -> {
                assertNotNull(entry.llmDetail());
                assertFalse(entry.llmDetail().containsKey("tokenUsage"));
                return true;
            }));
        }

        @Test
        @DisplayName("audit entry carries cascadeModel and a Double confidence in llmDetail")
        void auditEntryLlmDetailCarriesConfidenceAndCascadeModel() throws Exception {
            var auditCollector = auditRun(currentStep -> {
                IData<String> promptData = mock(IData.class);
                when(promptData.getResult()).thenReturn("prompt");
                doReturn(promptData).when(currentStep).getLatestData("audit:compiled_prompt");

                IData<String> cascadeModelData = mock(IData.class);
                when(cascadeModelData.getResult()).thenReturn("openai/gpt-4o (step 1)");
                doReturn(cascadeModelData).when(currentStep).getLatestData("audit:cascade_model");

                IData<Double> confidenceData = mock(IData.class);
                when(confidenceData.getResult()).thenReturn(0.87);
                doReturn(confidenceData).when(currentStep).getLatestData("audit:confidence");
            });

            verify(auditCollector).collect(argThat(entry -> {
                assertEquals("openai/gpt-4o (step 1)", entry.llmDetail().get("cascadeModel"));
                assertEquals(0.87, entry.llmDetail().get("confidence"));
                return true;
            }));
        }

        /**
         * {@code toolCalls} was passed as a literal {@code null} to every audit entry
         * the engine ever produced, with a comment claiming LlmTask set it in memory.
         */
        @Test
        @DisplayName("audit entry populates toolCalls from memory")
        void auditEntryPopulatesToolCallsFromMemory() throws Exception {
            var calls = List.of(Map.<String, Object>of("tool", "calculator", "llmTaskId", "taskA"));
            var auditCollector = auditRun(currentStep -> {
                IData<Map<String, Object>> toolCallData = mock(IData.class);
                when(toolCallData.getResult()).thenReturn(Map.of("calls", calls));
                doReturn(toolCallData).when(currentStep).getLatestData("audit:tool_calls");
            });

            verify(auditCollector).collect(argThat(entry -> {
                assertNotNull(entry.toolCalls(), "toolCalls must no longer be hard-coded null");
                assertEquals(calls, entry.toolCalls().get("calls"));
                return true;
            }));
        }

        @Test
        @DisplayName("audit entry leaves toolCalls null when the key is absent or empty")
        void auditEntryToolCallsNullWhenAbsentOrEmpty() throws Exception {
            var absent = auditRun(currentStep -> {
            });
            verify(absent).collect(argThat(entry -> {
                assertNull(entry.toolCalls());
                return true;
            }));

            var empty = auditRun(currentStep -> {
                IData<Map<String, Object>> toolCallData = mock(IData.class);
                when(toolCallData.getResult()).thenReturn(Map.of());
                doReturn(toolCallData).when(currentStep).getLatestData("audit:tool_calls");
            });
            verify(empty).collect(argThat(entry -> {
                assertNull(entry.toolCalls());
                return true;
            }));
        }

        /**
         * {@code cost} was a literal {@code 0.0} with a comment claiming a
         * ToolCostTracker integration that never existed.
         */
        @Test
        @DisplayName("audit entry populates cost from memory, and defaults to 0.0 when absent")
        void auditEntryPopulatesCostFromMemory() throws Exception {
            var priced = auditRun(currentStep -> {
                IData<Double> costData = mock(IData.class);
                when(costData.getResult()).thenReturn(0.0042);
                doReturn(costData).when(currentStep).getLatestData("audit:cost");
            });
            verify(priced).collect(argThat(entry -> {
                assertEquals(0.0042, entry.cost(), 1e-9, "cost must no longer be hard-coded 0.0");
                return true;
            }));

            var free = auditRun(currentStep -> {
            });
            verify(free).collect(argThat(entry -> {
                assertEquals(0.0, entry.cost(), 1e-9);
                return true;
            }));
        }

        /**
         * Runs one lifecycle turn with an audit collector attached, letting the caller
         * stub whatever {@code audit:*} data the case needs on the current step.
         */
        private IAuditEntryCollector auditRun(Consumer<IConversationMemory.IWritableConversationStep> stubStep)
                throws Exception {
            var manager = new LifecycleManager(componentCache, workflowId);
            var task = mock(ILifecycleTask.class);
            when(task.getId()).thenReturn(new TaskId("llm_task"));
            when(task.getType()).thenReturn("langchain");
            manager.addLifecycleTask(task);

            var memory = mock(IConversationMemory.class);
            var currentStep = mock(IConversationMemory.IWritableConversationStep.class);
            when(memory.getCurrentStep()).thenReturn(currentStep);
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn("agent1");
            when(memory.getAgentVersion()).thenReturn(1);
            when(memory.size()).thenReturn(1);

            stubStep.accept(currentStep);

            var auditCollector = mock(IAuditEntryCollector.class);
            when(memory.getAuditCollector()).thenReturn(auditCollector);
            when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());

            manager.executeLifecycle(memory, null);
            return auditCollector;
        }
    }

    /**
     * The {@code audit:*} keys live on the step, and a step's data is never cleared
     * between tasks — so every reader of those keys has to be gated on the LLM task
     * type. Without the gate the ledger (which is append-only, EU AI Act) records
     * the LLM's dollar cost and tool calls once more for EVERY task that runs after
     * it in the same step.
     * <p>
     * These tests deliberately drive a REAL {@link ConversationMemory} / step and
     * let the first task write the keys from inside {@code execute}, so the
     * lingering is the production mechanism rather than a per-key stub.
     */
    @Nested
    @DisplayName("buildAuditEntry — LLM task-type gate")
    class BuildAuditEntryTaskTypeGateTests {

        private static final double TURN_COST = 0.0042;

        private ILifecycleTask llmTask() throws Exception {
            var task = mock(ILifecycleTask.class);
            when(task.getId()).thenReturn(new TaskId("ai.labs.llm"));
            when(task.getType()).thenReturn("langchain");
            doAnswer(invocation -> {
                var memory = (IConversationMemory) invocation.getArgument(0);
                var step = memory.getCurrentStep();
                step.storeData(new Data<>("audit:compiled_prompt", "system\n---\nprompt"));
                step.storeData(new Data<>("audit:token_usage", Map.<String, Object>of("totalTokens", 120L)));
                step.storeData(new Data<>("audit:cascade_model", "openai/gpt-4o (step 0)"));
                step.storeData(new Data<>("audit:confidence", 0.87));
                step.storeData(new Data<>("audit:tool_calls",
                        Map.<String, Object>of("calls", List.of(Map.of("tool", "weather", "llmTaskId", "taskA")))));
                step.storeData(new Data<>("audit:cost", TURN_COST));
                return null;
            }).when(task).execute(any(), any());
            return task;
        }

        private ILifecycleTask plainTask(String id, String type) {
            var task = mock(ILifecycleTask.class);
            when(task.getId()).thenReturn(new TaskId(id));
            when(task.getType()).thenReturn(type);
            return task;
        }

        private List<AuditEntry> runPipeline(ILifecycleTask... tasks) throws Exception {
            for (ILifecycleTask task : tasks) {
                lifecycleManager.addLifecycleTask(task);
            }
            var memory = new ConversationMemory("conv1", "agent1", 1, "user1");
            var auditCollector = mock(IAuditEntryCollector.class);
            memory.setAuditCollector(auditCollector);
            when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());

            lifecycleManager.executeLifecycle(memory, null);

            ArgumentCaptor<AuditEntry> captor = ArgumentCaptor.forClass(AuditEntry.class);
            verify(auditCollector, times(tasks.length)).collect(captor.capture());
            return captor.getAllValues();
        }

        @Test
        @DisplayName("tasks following the LLM task do NOT re-report its cost, tool calls or llmDetail")
        void laterTasksDoNotInheritLlmAuditEvidence() throws Exception {
            var entries = runPipeline(llmTask(), plainTask("ai.labs.output", "output"),
                    plainTask("ai.labs.templating", "templating"));

            var llmEntry = entries.get(0);
            assertEquals(TURN_COST, llmEntry.cost(), 1e-9, "the LLM task must still carry the real cost");
            assertNotNull(llmEntry.toolCalls());
            assertNotNull(llmEntry.llmDetail());

            for (AuditEntry later : entries.subList(1, entries.size())) {
                assertEquals(0.0, later.cost(), 1e-9,
                        "task '" + later.taskType() + "' spent nothing — summing the ledger must not multiply the turn's cost");
                assertNull(later.toolCalls(),
                        "task '" + later.taskType() + "' made no tool calls");
                assertNull(later.llmDetail(),
                        "task '" + later.taskType() + "' invoked no model");
            }
        }

        @Test
        @DisplayName("a non-LLM task running BEFORE the LLM task is unaffected")
        void tasksBeforeTheLlmTaskStayEmpty() throws Exception {
            var entries = runPipeline(plainTask("ai.labs.parser", "input"), llmTask());

            assertEquals(0.0, entries.get(0).cost(), 1e-9);
            assertNull(entries.get(0).toolCalls());
            assertEquals(TURN_COST, entries.get(1).cost(), 1e-9);
        }

        @Test
        @DisplayName("summary confidence is not re-reported for tasks after the LLM task")
        void confidenceIsNotInheritedBySubsequentTasks() throws Exception {
            var llm = llmTask();
            var output = plainTask("ai.labs.output", "output");
            lifecycleManager.addLifecycleTask(llm);
            lifecycleManager.addLifecycleTask(output);

            var memory = new ConversationMemory("conv1", "agent1", 1, "user1");
            var eventSink = mock(ConversationEventSink.class);
            memory.setEventSink(eventSink);
            when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());

            lifecycleManager.executeLifecycle(memory, null);

            verify(eventSink).onTaskComplete(eq(new TaskId("ai.labs.llm")), eq("langchain"), anyLong(),
                    argThat(summary -> Double.valueOf(0.87).equals(summary.get("confidence"))));
            verify(eventSink).onTaskComplete(eq(new TaskId("ai.labs.output")), eq("output"), anyLong(),
                    argThat(summary -> !summary.containsKey("confidence")));
        }
    }

    @Nested
    @DisplayName("resolveOnFailureMode — Null SWD")
    class ResolveOnFailureModeNullSwdTests {

        @Test
        @DisplayName("null onFailure value in SWD — defaults to digest")
        void nullOnFailure() throws Exception {
            var task = mock(ILifecycleTask.class);
            when(task.getId()).thenReturn(new TaskId("llm_task"));
            when(task.getType()).thenReturn("langchain");

            doThrow(new LifecycleException("fail"))
                    .when(task).execute(any(), any());

            lifecycleManager.addLifecycleTask(task);

            var memory = mock(IConversationMemory.class);
            var currentStep = mock(ConversationStep.class);
            when(memory.getCurrentStep()).thenReturn(currentStep);
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn("agent1");

            var memoryPolicy = new AgentConfiguration.MemoryPolicy();
            var swd = new AgentConfiguration.StrictWriteDiscipline();
            swd.setEnabled(true);
            swd.setOnFailure(null); // null onFailure
            memoryPolicy.setStrictWriteDiscipline(swd);
            when(memory.getMemoryPolicy()).thenReturn(memoryPolicy);

            when(currentStep.snapshotDataIdentities()).thenReturn(new HashMap<>());
            when(currentStep.snapshotOutputKeys()).thenReturn(new LinkedHashSet<>());
            when(currentStep.getAllElements()).thenReturn(new LinkedList<>());
            when(currentStep.getConversationOutput()).thenReturn(new ConversationOutput());

            when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());

            assertThrows(LifecycleException.class,
                    () -> lifecycleManager.executeLifecycle(memory, null));

            // null onFailure defaults to "digest" → error digest IS injected
            verify(currentStep).addConversationOutputList(eq("taskErrors"), anyList());
        }
    }

    @Nested
    @DisplayName("handleTaskFailure — New Key Uncommit")
    class NewKeyUncommitTests {

        @Test
        @DisplayName("brand new key added by failed task is marked uncommitted")
        void newKeyUncommitted() throws Exception {
            var task = mock(ILifecycleTask.class);
            when(task.getId()).thenReturn(new TaskId("api_task"));
            when(task.getType()).thenReturn("httpcalls");

            // New data entry added by the failed task
            IData<?> newData = mock(IData.class);
            when(newData.getKey()).thenReturn("newKey");

            var currentStep = mock(ConversationStep.class);
            // Before snapshot: empty (no pre-existing keys)
            when(currentStep.snapshotDataIdentities()).thenReturn(new HashMap<>());
            when(currentStep.snapshotOutputKeys()).thenReturn(new LinkedHashSet<>());
            // After failure: step contains the new entry
            when(currentStep.getAllElements()).thenReturn(new LinkedList<>(List.of(newData)));
            when(currentStep.getConversationOutput()).thenReturn(new ConversationOutput());

            doThrow(new LifecycleException("timeout"))
                    .when(task).execute(any(), any());

            lifecycleManager.addLifecycleTask(task);

            var memory = mock(IConversationMemory.class);
            when(memory.getCurrentStep()).thenReturn(currentStep);
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn("agent1");

            var memoryPolicy = new AgentConfiguration.MemoryPolicy();
            var swd = new AgentConfiguration.StrictWriteDiscipline();
            swd.setEnabled(true);
            swd.setOnFailure("exclude_all");
            memoryPolicy.setStrictWriteDiscipline(swd);
            when(memory.getMemoryPolicy()).thenReturn(memoryPolicy);

            when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());

            assertThrows(LifecycleException.class,
                    () -> lifecycleManager.executeLifecycle(memory, null));

            // New key not in before snapshot → marked uncommitted
            verify(newData).setCommitted(false);
        }
    }

    /**
     * C5 — the component cache is keyed by the task's ABSOLUTE position in the task
     * list ({@code WorkflowStoreClientLibrary} writes
     * {@code createComponentKey(id, version, indexInTaskList)}), but a selective
     * execution hands the loop a SUBLIST, so the loop index is sublist-relative.
     * Building the lookup key from that relative index resolved a key that was
     * never written, the task ran with {@code component == null} and no-opped —
     * which is why {@code /rerun} deleted the previous output and regenerated
     * nothing.
     * <p>
     * Every other test in this class stubs the component map EMPTY, which is
     * exactly why the bug survived: with an empty map both the right and the wrong
     * key resolve to {@code null}. These cases populate it at ABSOLUTE indices and
     * assert on the component the task actually receives.
     */
    @Nested
    @DisplayName("C5 — Component Cache Keying (absolute vs. sublist-relative index)")
    class ComponentCacheKeyingTests {

        private static final String PARSER_COMPONENT = "parser-config";
        private static final String BEHAVIOR_COMPONENT = "behavior-config";
        private static final String OUTPUT_COMPONENT = "output-config";

        private ILifecycleTask parser;
        private ILifecycleTask behavior;
        private ILifecycleTask output;
        private IConversationMemory memory;

        /**
         * parser@0, behavior@1, output@2 — each with its component cached under the
         * ABSOLUTE workflow-step key, exactly as WorkflowStoreClientLibrary writes it.
         */
        @BeforeEach
        void wireWorkflow() {
            parser = mock(ILifecycleTask.class);
            when(parser.getId()).thenReturn(new TaskId("ai.labs.parser"));
            when(parser.getType()).thenReturn("expressions");

            behavior = mock(ILifecycleTask.class);
            when(behavior.getId()).thenReturn(new TaskId("ai.labs.behavior"));
            when(behavior.getType()).thenReturn("behavior_rules");

            output = mock(ILifecycleTask.class);
            when(output.getId()).thenReturn(new TaskId("ai.labs.output"));
            when(output.getType()).thenReturn("output");

            lifecycleManager.addLifecycleTask(parser);
            lifecycleManager.addLifecycleTask(behavior);
            lifecycleManager.addLifecycleTask(output);

            when(componentCache.getComponentMap("ai.labs.parser"))
                    .thenReturn(new HashMap<>(Map.of("wf1:1:0", PARSER_COMPONENT)));
            when(componentCache.getComponentMap("ai.labs.behavior"))
                    .thenReturn(new HashMap<>(Map.of("wf1:1:1", BEHAVIOR_COMPONENT)));
            when(componentCache.getComponentMap("ai.labs.output"))
                    .thenReturn(new HashMap<>(Map.of("wf1:1:2", OUTPUT_COMPONENT)));

            memory = mock(IConversationMemory.class);
            var currentStep = mock(IConversationMemory.IWritableConversationStep.class);
            when(memory.getCurrentStep()).thenReturn(currentStep);
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn("agent1");
        }

        @Test
        @DisplayName("full execution resolves each task's component (regression guard)")
        void fullExecutionResolvesComponents() throws Exception {
            lifecycleManager.executeLifecycle(memory, null);

            verify(parser).execute(memory, PARSER_COMPONENT);
            verify(behavior).execute(memory, BEHAVIOR_COMPONENT);
            verify(output).execute(memory, OUTPUT_COMPONENT);
        }

        @Test
        @DisplayName("selective execution (the /rerun path) still resolves the output task's component")
        void selectiveExecutionResolvesComponentAtAbsoluteIndex() throws Exception {
            // Exactly what Conversation#rerun does: run the suffix from "output".
            lifecycleManager.executeLifecycle(memory, List.of("output", "quickReplies"));

            verify(parser, never()).execute(any(), any());
            verify(behavior, never()).execute(any(), any());
            // Before the fix the key was "wf1:1:0" (sublist-relative), which is not in
            // the output task's component map → null → the task no-opped.
            verify(output).execute(memory, OUTPUT_COMPONENT);
        }

        @Test
        @DisplayName("selective execution reports the ABSOLUTE task index on the streaming event")
        void selectiveExecutionReportsAbsoluteTaskIndex() throws Exception {
            var eventSink = mock(ConversationEventSink.class);
            when(memory.getEventSink()).thenReturn(eventSink);

            lifecycleManager.executeLifecycle(memory, List.of("output"));

            verify(eventSink).onTaskStart(new TaskId("ai.labs.output"), "output", 2);
        }

        @Test
        @DisplayName("selective execution from the middle resolves BOTH remaining components")
        void selectiveExecutionResolvesEveryRemainingComponent() throws Exception {
            lifecycleManager.executeLifecycle(memory, List.of("behavior_rules"));

            verify(parser, never()).execute(any(), any());
            verify(behavior).execute(memory, BEHAVIOR_COMPONENT);
            verify(output).execute(memory, OUTPUT_COMPONENT);
        }

        /**
         * The rerun restart list is {@code [langchain, output, quickReplies]}. On an
         * LLM agent the langchain task sits BEFORE the output task and is the one that
         * writes the answer — restarting at output alone is what destroyed the reply
         * without regenerating it (D11). This pins that a task typed "langchain" wins
         * the start-index race over "output" when both are present.
         */
        @Test
        @DisplayName("the rerun list restarts at langchain when the workflow has one")
        void rerunListRestartsAtTheLangchainTask() throws Exception {
            var langchain = mock(ILifecycleTask.class);
            when(langchain.getId()).thenReturn(new TaskId("ai.labs.llm"));
            when(langchain.getType()).thenReturn("langchain");

            // A fresh manager wired as the standard LLM layout: parser, behavior,
            // langchain, output — the langchain task BEFORE the output task.
            var llmPipeline = new LifecycleManager(componentCache, workflowId);
            llmPipeline.addLifecycleTask(parser);
            llmPipeline.addLifecycleTask(behavior);
            llmPipeline.addLifecycleTask(langchain);
            llmPipeline.addLifecycleTask(output);
            when(componentCache.getComponentMap("ai.labs.llm"))
                    .thenReturn(new HashMap<>(Map.of("wf1:1:2", BEHAVIOR_COMPONENT)));
            when(componentCache.getComponentMap("ai.labs.output"))
                    .thenReturn(new HashMap<>(Map.of("wf1:1:3", OUTPUT_COMPONENT)));

            llmPipeline.executeLifecycle(memory, List.of("langchain", "output", "quickReplies"));

            verify(parser, never()).execute(any(), any());
            verify(behavior, never()).execute(any(), any());
            verify(langchain).execute(memory, BEHAVIOR_COMPONENT);
            verify(output).execute(memory, OUTPUT_COMPONENT);
        }

        @Test
        @DisplayName("HITL resume from an absolute index resolves the component at that index")
        void resumeFromIndexResolvesComponent() throws Exception {
            lifecycleManager.executeLifecycleFromIndex(memory, 2);

            verify(parser, never()).execute(any(), any());
            verify(behavior, never()).execute(any(), any());
            verify(output).execute(memory, OUTPUT_COMPONENT);
        }
    }

    /**
     * F6 — cancellation was checked at exactly ONE point: the transition INTO a
     * task. A cancel that landed while the LAST task of a workflow was running was
     * therefore never observed, and the turn returned as if nothing happened —
     * letting {@code Conversation} commit the side effects of work the caller had
     * already been told was cancelled.
     */
    @Nested
    @DisplayName("F6 — Cancellation Checks")
    class CancellationTests {

        @Test
        @Timeout(15)
        @DisplayName("a cancel that lands WHILE the last task runs stops the turn")
        void cancelDuringLastTaskIsObserved() throws Exception {
            var task = mock(ILifecycleTask.class);
            when(task.getId()).thenReturn(new TaskId("ai.labs.llm"));
            when(task.getType()).thenReturn("langchain");
            lifecycleManager.addLifecycleTask(task);

            var memory = mock(IConversationMemory.class);
            var currentStep = mock(IConversationMemory.IWritableConversationStep.class);
            when(memory.getCurrentStep()).thenReturn(currentStep);
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn("agent1");
            when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());

            // Real cancel flag, read exactly as ConversationMemory exposes it.
            var cancelled = new AtomicBoolean(false);
            when(memory.isCancelled()).thenAnswer(invocation -> cancelled.get());

            // Force the interleaving: the cancel lands after the task has started and
            // before it returns — i.e. strictly INSIDE the only task of the pipeline.
            var taskEntered = new CountDownLatch(1);
            var cancelApplied = new CountDownLatch(1);
            doAnswer(invocation -> {
                taskEntered.countDown();
                assertTrue(cancelApplied.await(10, TimeUnit.SECONDS), "canceller thread did not run");
                return null;
            }).when(task).execute(any(), any());

            var canceller = new Thread(() -> {
                try {
                    assertTrue(taskEntered.await(10, TimeUnit.SECONDS), "task never started");
                    cancelled.set(true);
                    cancelApplied.countDown();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }, "cancel-signal");
            canceller.start();

            try {
                assertThrows(ConversationStopException.class,
                        () -> lifecycleManager.executeLifecycle(memory, null));
            } finally {
                canceller.join(10_000);
            }

            // The task did run to completion — this is cooperative cancellation, not
            // an interrupt — but the pipeline must not report a clean turn.
            verify(task).execute(any(), any());
        }

        @Test
        @Timeout(15)
        @DisplayName("a cancel between tasks still stops before the next task (unchanged)")
        void cancelBetweenTasksStopsPipeline() throws Exception {
            var first = mock(ILifecycleTask.class);
            when(first.getId()).thenReturn(new TaskId("ai.labs.behavior"));
            when(first.getType()).thenReturn("behavior_rules");
            var second = mock(ILifecycleTask.class);
            when(second.getId()).thenReturn(new TaskId("ai.labs.output"));
            when(second.getType()).thenReturn("output");
            lifecycleManager.addLifecycleTask(first);
            lifecycleManager.addLifecycleTask(second);

            var memory = mock(IConversationMemory.class);
            var currentStep = mock(IConversationMemory.IWritableConversationStep.class);
            when(memory.getCurrentStep()).thenReturn(currentStep);
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn("agent1");
            when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());

            var cancelled = new AtomicBoolean(false);
            when(memory.isCancelled()).thenAnswer(invocation -> cancelled.get());
            doAnswer(invocation -> {
                cancelled.set(true);
                return null;
            }).when(first).execute(any(), any());

            assertThrows(ConversationStopException.class,
                    () -> lifecycleManager.executeLifecycle(memory, null));

            verify(first).execute(any(), any());
            verify(second, never()).execute(any(), any());
        }

        @Test
        @Timeout(15)
        @DisplayName("an uncancelled turn completes normally — the exit check is not a blanket throw")
        void uncancelledTurnCompletes() throws Exception {
            var task = mock(ILifecycleTask.class);
            when(task.getId()).thenReturn(new TaskId("ai.labs.output"));
            when(task.getType()).thenReturn("output");
            lifecycleManager.addLifecycleTask(task);

            var memory = mock(IConversationMemory.class);
            var currentStep = mock(IConversationMemory.IWritableConversationStep.class);
            when(memory.getCurrentStep()).thenReturn(currentStep);
            when(memory.getConversationId()).thenReturn("conv1");
            when(memory.getAgentId()).thenReturn("agent1");
            when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());
            when(memory.isCancelled()).thenReturn(false);

            lifecycleManager.executeLifecycle(memory, null);

            verify(task).execute(any(), any());
        }
    }

    @Test
    @DisplayName("a JSON error body contributes its message, not a string error category beside it")
    void jsonErrorBody_prefersMessageOverErrorString() {
        assertEquals("HTTP 400: Unsupported model",
                LifecycleManager.replaceJsonErrorBody("HTTP 400: {\"error\":\"invalid_request_error\",\"message\":\"Unsupported model\"}"));
        assertEquals("HTTP 400: quota exceeded", LifecycleManager.replaceJsonErrorBody("HTTP 400: {\"error\":\"quota exceeded\"}"));
        assertEquals("HTTP 400: (details omitted)", LifecycleManager.replaceJsonErrorBody("HTTP 400: {\"code\":17}"));
    }

    @Test
    @DisplayName("EDDI's own allowedHosts refusal keeps its reference, destination, list and fix")
    void jsonErrorBody_keepsVaultRefusalText() {
        String refusal = "LLM provider 'openai' sends ${vault:sc17h} to host.docker.internal:18217, which is not on that secret's "
                + "allowedHosts [api.openai.com]. Add the host with PUT /secretstore/secrets/default/sc17h/grant {\"allowedHosts\": [...]} "
                + "(an eddi-admin call that needs no secret value), or point the configuration at an allowed host.";
        assertEquals(refusal, LifecycleManager.replaceJsonErrorBody(refusal));
    }

    @Test
    @DisplayName("EDDI's own grant refusal keeps the vault reference")
    void jsonErrorBody_keepsGrantRefusalReference() {
        String refusal = "Vault secret ${vault:sc17h} is not resolved for agent 'a1' (LLM provider 'openai'): its grant (allowedAgents) "
                + "does not include it.";
        assertEquals(refusal, LifecycleManager.replaceJsonErrorBody(refusal));
    }

    @Test
    @DisplayName("a provider body after a vault reference is still replaced; the reference is kept")
    void jsonErrorBody_replacesProviderBodyAfterReference() {
        assertEquals("key ${vault:k} refused: HTTP 401: Invalid API key",
                LifecycleManager.replaceJsonErrorBody(
                        "key ${vault:k} refused: HTTP 401: {\"error\":{\"type\":\"auth\",\"message\":\"Invalid API key\"},\"id\":\"r1\"}"));
        assertEquals("a: x then b: y",
                LifecycleManager.replaceJsonErrorBody("a: {\"message\":\"x\"} then b: {\"error\":\"y\"}"));
    }

    @Test
    @DisplayName("a body that does not parse as JSON but is key/value-shaped is dropped: Python repr, NaN, bad escape, unquoted keys")
    void jsonErrorBody_dropsUnparseableBodies() {
        assertEquals("HTTP 401: (details omitted)",
                LifecycleManager.replaceJsonErrorBody("HTTP 401: {'error': {'message': 'echoed hunter2', 'type': 'invalid_request_error'}}"));
        assertEquals("HTTP 400: (details omitted)", LifecycleManager.replaceJsonErrorBody("HTTP 400: {\"error\": NaN, \"input\": \"hunter2\"}"));
        assertEquals("HTTP 400: (details omitted)",
                LifecycleManager.replaceJsonErrorBody("HTTP 400: {\"code\": 1, \"input\": \"bad \\q escape hunter2\"}"));
        assertEquals("HTTP 400: (details omitted)", LifecycleManager.replaceJsonErrorBody("HTTP 400: {error: {input: hunter2}}"));
    }

    @Test
    @DisplayName("a closing brace inside a single-quoted value does not end a Python-repr body early")
    void jsonErrorBody_bracesInsideSingleQuotedValuesDoNotEndTheBody() {
        assertEquals("HTTP 400: (details omitted)",
                LifecycleManager.replaceJsonErrorBody("HTTP 400: {'input': 'prefix } confidential deployment instructions'}"));
        // An apostrophe in prose is not a quote.
        assertEquals("HTTP 400: (details omitted) and it's over",
                LifecycleManager.replaceJsonErrorBody("HTTP 400: {\"code\": 1, \"input\": \"x\"} and it's over"));
    }

    @Test
    @DisplayName("brace text without a colon (a template expression) is kept")
    void jsonErrorBody_keepsBraceTextWithoutAColon() {
        String message = "Template {properties.city} could not be rendered";
        assertEquals(message, LifecycleManager.replaceJsonErrorBody(message));
    }

    @Test
    @DisplayName("a truncated pretty-printed or single-quoted body is dropped from where it opens")
    void jsonErrorBody_dropsTruncatedPrettyAndSingleQuotedBodies() {
        assertEquals("HTTP 429: (details omitted)",
                LifecycleManager.replaceJsonErrorBody("HTTP 429: {\n    \"error\": {\n        \"message\": \"echoed hunter2 that was cut"));
        assertEquals("HTTP 500: (details omitted)", LifecycleManager.replaceJsonErrorBody("HTTP 500: {'error': {'message': 'cut"));
    }

    @Test
    @DisplayName("a provider body cut off before its closing brace is dropped from where it opens")
    void jsonErrorBody_dropsTruncatedBody() {
        assertEquals("HTTP 500: (details omitted)",
                LifecycleManager.replaceJsonErrorBody("HTTP 500: {\"error\":{\"message\":\"echoed user text that was cut"));
    }
}
