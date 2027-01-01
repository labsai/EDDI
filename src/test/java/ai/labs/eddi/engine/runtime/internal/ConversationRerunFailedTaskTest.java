/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime.internal;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import java.util.Map;
import ai.labs.eddi.engine.memory.RestrictedTaskErrors;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.lifecycle.IComponentCache;
import ai.labs.eddi.engine.lifecycle.IConversation;
import ai.labs.eddi.engine.lifecycle.ILifecycleTask;
import ai.labs.eddi.engine.lifecycle.TaskId;
import ai.labs.eddi.engine.lifecycle.exceptions.LifecycleException;
import ai.labs.eddi.engine.lifecycle.internal.LifecycleManager;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.IPropertiesHandler;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.runtime.IExecutableWorkflow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A rerun of a failed turn restarts at the task that failed, located by its
 * position: in a workflow with two tasks of the same type, the first one, which
 * already ran, is not run again. Real memory, real lifecycle, two httpcalls
 * tasks that share a task id and type, as two httpcalls steps of one workflow
 * do.
 */
@DisplayName("Conversation — rerun of a failed turn restarts at the failed task's position")
class ConversationRerunFailedTaskTest {

    private final AtomicInteger firstCallRuns = new AtomicInteger();
    private final AtomicInteger secondCallRuns = new AtomicInteger();
    private final AtomicInteger outputRuns = new AtomicInteger();
    private final AtomicBoolean failSecondCall = new AtomicBoolean();

    private ConversationMemory memory;
    private Conversation conversation;

    @BeforeEach
    void setUp() throws Exception {
        IComponentCache componentCache = mock(IComponentCache.class);
        when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());
        IResourceStore.IResourceId workflowId = mock(IResourceStore.IResourceId.class);
        when(workflowId.getId()).thenReturn("wf-1");
        when(workflowId.getVersion()).thenReturn(1);
        LifecycleManager lifecycleManager = new LifecycleManager(componentCache, workflowId);

        ILifecycleTask firstCall = task("ai.labs.httpcalls", "httpCalls");
        doAnswer(invocation -> {
            firstCallRuns.incrementAndGet();
            return null;
        }).when(firstCall).execute(any(), any());
        ILifecycleTask secondCall = task("ai.labs.httpcalls", "httpCalls");
        doAnswer(invocation -> {
            secondCallRuns.incrementAndGet();
            if (failSecondCall.getAndSet(false)) {
                throw new LifecycleException("upstream unavailable");
            }
            return null;
        }).when(secondCall).execute(any(), any());
        ILifecycleTask output = task("ai.labs.output", "output");
        doAnswer(invocation -> {
            outputRuns.incrementAndGet();
            return null;
        }).when(output).execute(any(), any());
        lifecycleManager.addLifecycleTask(firstCall);
        lifecycleManager.addLifecycleTask(secondCall);
        lifecycleManager.addLifecycleTask(output);

        var workflow = mock(IExecutableWorkflow.class);
        when(workflow.getLifecycleManager()).thenReturn(lifecycleManager);
        when(workflow.getWorkflowId()).thenReturn("wf-1");
        memory = new ConversationMemory("conv-1", "agent-1", 1, "user-1");
        conversation = new Conversation(List.of(workflow), memory, mock(IPropertiesHandler.class),
                mock(IConversation.IConversationOutputRenderer.class));
    }

    private static ILifecycleTask task(String id, String type) {
        ILifecycleTask task = mock(ILifecycleTask.class);
        when(task.getId()).thenReturn(new TaskId(id));
        when(task.getType()).thenReturn(type);
        return task;
    }

    @Test
    @DisplayName("the second of two httpcalls tasks failed: the rerun runs it and what follows, not the first")
    void rerunDoesNotRepeatTheEarlierTaskOfTheSameType() throws Exception {
        conversation.init(new HashMap<>());
        firstCallRuns.set(0);
        secondCallRuns.set(0);
        outputRuns.set(0);

        failSecondCall.set(true);
        assertThrows(LifecycleException.class, () -> conversation.say("book it", new HashMap<>()));
        assertEquals(ConversationState.ERROR, memory.getConversationState());
        assertEquals(1, firstCallRuns.get());
        assertEquals(1, secondCallRuns.get());
        assertEquals(0, outputRuns.get());

        conversation.rerun(new HashMap<>());

        assertEquals(1, firstCallRuns.get(), "the first httpcalls task already ran in this turn and must not run again");
        assertEquals(2, secondCallRuns.get(), "the failed task must run again");
        assertEquals(1, outputRuns.get(), "the tasks after it run as well");
        assertEquals(ConversationState.READY, memory.getConversationState());
    }

    @Test
    @DisplayName("an output task before the failed httpcalls task keeps its run: the rerun starts at the failed position, not at the output restart point")
    void rerunDoesNotRestartBeforeTheFailedPosition() throws Exception {
        AtomicInteger earlyOutputRuns = new AtomicInteger();
        AtomicInteger earlyCallRuns = new AtomicInteger();
        AtomicInteger lateCallRuns = new AtomicInteger();
        AtomicBoolean failLateCall = new AtomicBoolean();
        ILifecycleTask earlyOutput = task("ai.labs.output", "output");
        doAnswer(invocation -> {
            earlyOutputRuns.incrementAndGet();
            return null;
        }).when(earlyOutput).execute(any(), any());
        ILifecycleTask earlyCall = task("ai.labs.httpcalls", "httpCalls");
        doAnswer(invocation -> {
            earlyCallRuns.incrementAndGet();
            return null;
        }).when(earlyCall).execute(any(), any());
        ILifecycleTask lateCall = task("ai.labs.httpcalls", "httpCalls");
        doAnswer(invocation -> {
            lateCallRuns.incrementAndGet();
            if (failLateCall.getAndSet(false)) {
                throw new LifecycleException("upstream unavailable");
            }
            return null;
        }).when(lateCall).execute(any(), any());

        IComponentCache componentCache = mock(IComponentCache.class);
        when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());
        IResourceStore.IResourceId workflowId = mock(IResourceStore.IResourceId.class);
        when(workflowId.getId()).thenReturn("wf-2");
        when(workflowId.getVersion()).thenReturn(1);
        LifecycleManager lifecycleManager = new LifecycleManager(componentCache, workflowId);
        lifecycleManager.addLifecycleTask(earlyOutput);
        lifecycleManager.addLifecycleTask(earlyCall);
        lifecycleManager.addLifecycleTask(lateCall);
        var workflow = mock(IExecutableWorkflow.class);
        when(workflow.getLifecycleManager()).thenReturn(lifecycleManager);
        when(workflow.getWorkflowId()).thenReturn("wf-2");
        ConversationMemory ownMemory = new ConversationMemory("conv-2", "agent-1", 1, "user-1");
        Conversation own = new Conversation(List.of(workflow), ownMemory, mock(IPropertiesHandler.class),
                mock(IConversation.IConversationOutputRenderer.class));
        own.init(new HashMap<>());
        earlyOutputRuns.set(0);
        earlyCallRuns.set(0);
        lateCallRuns.set(0);

        failLateCall.set(true);
        assertThrows(LifecycleException.class, () -> own.say("book it", new HashMap<>()));
        assertEquals(1, earlyOutputRuns.get());
        assertEquals(1, earlyCallRuns.get());
        assertEquals(1, lateCallRuns.get());

        own.rerun(new HashMap<>());

        assertEquals(1, earlyOutputRuns.get(), "the output task sits before the failed task and must not run again");
        assertEquals(1, earlyCallRuns.get(), "the earlier httpcalls task already ran and must not run again");
        assertEquals(2, lateCallRuns.get(), "the failed task must run again");
        assertEquals(ConversationState.READY, ownMemory.getConversationState());
    }

    @Test
    @DisplayName("a rerun that keeps a task error keeps the full text that belongs to it")
    void rerunKeepsTheDetailOfARetainedTaskError() throws Exception {
        conversation.init(new HashMap<>());
        conversation.say("book it", new HashMap<>());
        var step = memory.getCurrentStep();
        step.addConversationOutputList(MemoryKeys.TASK_ERRORS, List.of(Map.of("text", "generic")));
        step.set(MemoryKeys.RESTRICTED_TASK_ERRORS, List.of(RestrictedTaskErrors.stored(0, "full", "full")));

        conversation.rerun(new HashMap<>());

        assertNotNull(memory.getCurrentStep().getConversationOutput().get(MemoryKeys.TASK_ERRORS));
        assertNotNull(memory.getCurrentStep().getLatestData(MemoryKeys.RESTRICTED_TASK_ERRORS));
    }

    @Test
    @DisplayName("a rerun that removes the failure removes its full text with it")
    void rerunOfTheFailedTaskRemovesBoth() throws Exception {
        conversation.init(new HashMap<>());
        failSecondCall.set(true);
        assertThrows(LifecycleException.class, () -> conversation.say("book it", new HashMap<>()));
        assertNotNull(memory.getCurrentStep().getLatestData(MemoryKeys.RESTRICTED_TASK_ERRORS));

        conversation.rerun(new HashMap<>());

        assertNull(memory.getCurrentStep().getConversationOutput().get(MemoryKeys.TASK_ERRORS));
        var kept = memory.getCurrentStep().getLatestData(MemoryKeys.RESTRICTED_TASK_ERRORS);
        assertTrue(kept == null || kept.getResult().isEmpty());
    }
}
