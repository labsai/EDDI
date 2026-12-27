/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.lifecycle.internal;

import ai.labs.eddi.engine.lifecycle.model.ReviewerEditRequest;
import ai.labs.eddi.engine.lifecycle.model.HitlRevisionRequest;
import static org.mockito.Mockito.withSettings;
import ai.labs.eddi.engine.lifecycle.IAnswerEditingTask;
import ai.labs.eddi.engine.lifecycle.IAnswerRevisingTask;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.lifecycle.ILifecycleTask;
import ai.labs.eddi.engine.lifecycle.IComponentCache;
import ai.labs.eddi.engine.lifecycle.TaskId;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.DiscussionAudience;
import ai.labs.eddi.engine.security.ResolutionPrincipal;
import ai.labs.eddi.engine.security.ResolutionPrincipal.Provenance;
import ai.labs.eddi.engine.security.ResolutionPrincipalContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The tasks of a turn that answers into a discussion other people take part in
 * run under a principal that says so.
 */
@DisplayName("LifecycleManager — the principal of a turn other people read")
class LifecycleManagerSharedDiscussionTest {

    private final ResolutionPrincipalContext principals = new ResolutionPrincipalContext();
    private LifecycleManager lifecycleManager;
    private final AtomicReference<ResolutionPrincipal> duringTask = new AtomicReference<>();

    @BeforeEach
    void setUp() throws Exception {
        var componentCache = mock(IComponentCache.class);
        when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());
        var workflowId = mock(IResourceStore.IResourceId.class);
        when(workflowId.getId()).thenReturn("wf1");
        when(workflowId.getVersion()).thenReturn(1);
        lifecycleManager = new LifecycleManager(componentCache, workflowId);
        var task = mock(ILifecycleTask.class);
        when(task.getId()).thenReturn(new TaskId("parser"));
        when(task.getType()).thenReturn("input");
        doAnswer(invocation -> {
            duringTask.set(principals.current());
            return null;
        }).when(task).execute(any(), any());
        lifecycleManager.addLifecycleTask(task);
    }

    @AfterEach
    void clear() {
        principals.clear();
    }

    private static ConversationMemory turn(Boolean shared) {
        var memory = new ConversationMemory("aabbccddeeff112233445566", "agent-1", 1, "alice");
        if (shared != null) {
            DiscussionAudience.markShared(memory, shared);
        }
        return memory;
    }

    @Test
    @DisplayName("a turn recorded as shared runs its tasks under a principal marked so, and the turn's own is restored")
    void sharedTurnNarrowsThePrincipal() throws Exception {
        var owner = new ResolutionPrincipal("alice", Provenance.VERIFIED);
        principals.bind(owner);

        lifecycleManager.executeLifecycle(turn(true), null);

        assertTrue(duringTask.get().sharedDiscussion());
        assertEquals("alice", duringTask.get().userId());
        assertEquals(Provenance.VERIFIED, duringTask.get().provenance());
        assertEquals(owner, principals.current(), "restored after the task");
    }

    @Test
    @DisplayName("a turn only its user reads keeps its principal")
    void otherTurnsKeepThePrincipal() throws Exception {
        var owner = new ResolutionPrincipal("alice", Provenance.VERIFIED);
        principals.bind(owner);

        lifecycleManager.executeLifecycle(turn(false), null);
        assertEquals(owner, duringTask.get());
        assertFalse(duringTask.get().sharedDiscussion());

        lifecycleManager.executeLifecycle(turn(null), null);
        assertEquals(owner, duringTask.get());
    }

    @Test
    @DisplayName("a turn in a discussion runs its tasks under a principal that names it, shared or not")
    void discussionTurnNamesItsDiscussion() throws Exception {
        principals.bind(new ResolutionPrincipal("alice", Provenance.VERIFIED));
        var memory = turn(false);
        memory.getCurrentStep().storeData(new Data<>("context:groupConversationId", new Context(Context.ContextType.string, "gc-1")));

        lifecycleManager.executeLifecycle(memory, null);

        assertEquals("gc-1", duringTask.get().discussionId());
        assertFalse(duringTask.get().sharedDiscussion());
    }

    @Test
    @DisplayName("a revision of an answer and a reviewer's edit run under the same principal as the task")
    void revisionAndEditRunUnderTheNarrowedPrincipal() throws Exception {
        var componentCache = mock(IComponentCache.class);
        when(componentCache.getComponentMap(anyString())).thenReturn(new HashMap<>());
        var workflowId = mock(IResourceStore.IResourceId.class);
        when(workflowId.getId()).thenReturn("wf1");
        when(workflowId.getVersion()).thenReturn(1);
        var manager = new LifecycleManager(componentCache, workflowId);
        var task = mock(ILifecycleTask.class, withSettings().extraInterfaces(IAnswerRevisingTask.class, IAnswerEditingTask.class));
        when(task.getId()).thenReturn(new TaskId("llm"));
        when(task.getType()).thenReturn("llm");
        var duringRevision = new AtomicReference<ResolutionPrincipal>();
        var duringEdit = new AtomicReference<ResolutionPrincipal>();
        when(((IAnswerRevisingTask) task).reviseAnswer(any(), any(), any())).thenAnswer(invocation -> {
            duringRevision.set(principals.current());
            return false;
        });
        when(((IAnswerEditingTask) task).replaceAnswer(any(), any(), any())).thenAnswer(invocation -> {
            duringEdit.set(principals.current());
            return null;
        });
        manager.addLifecycleTask(task);
        var owner = new ResolutionPrincipal("alice", Provenance.VERIFIED);
        principals.bind(owner);

        manager.reviseAnswerAt(turn(true), 0, mock(HitlRevisionRequest.class));
        manager.replaceAnswerAt(turn(true), 0, mock(ReviewerEditRequest.class));

        assertTrue(duringRevision.get().sharedDiscussion());
        assertTrue(duringEdit.get().sharedDiscussion());
        assertEquals(owner, principals.current(), "restored afterwards");
    }
}
