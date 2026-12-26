/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.CallerIdentity;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDiscussionEventListener;
import ai.labs.eddi.engine.internal.GroupConversationService;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.modules.llm.tools.GroupDiscussionLauncher;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * WP-7.5: the launcher {@code delegate_to_group} starts discussions with runs
 * the trusted-source {@code discuss} overload and carries the turn's origin
 * taint onto the worker thread.
 */
@DisplayName("AgentOrchestrator — delegate_to_group launcher")
class AgentOrchestratorGroupLauncherTest {

    private static final String SOURCE = "aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String GROUP = "0123456789abcdef01234567";

    @SuppressWarnings("unchecked")
    private static Instance<GroupConversationService> instance(GroupConversationService service, boolean resolvable) {
        Instance<GroupConversationService> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(resolvable);
        when(instance.get()).thenReturn(service);
        return instance;
    }

    @Test
    @DisplayName("no group service: no launcher, so the tool is never offered")
    void noServiceNoLauncher() {
        assertNull(AgentOrchestrator.groupDiscussionLauncher(null, null));
        assertNull(AgentOrchestrator.groupDiscussionLauncher(instance(mock(GroupConversationService.class), false), null));
    }

    @Test
    @DisplayName("runs discuss with the bound source, no inherited ceiling, and the caller's origin taint on the worker thread")
    void runsTheTrustedSourceOverloadWithTheTaint() throws Exception {
        var service = mock(GroupConversationService.class);
        when(service.maxDepth()).thenReturn(4);
        var gc = new GroupConversation();
        AtomicReference<String> originOnWorker = new AtomicReference<>();
        when(service.discussDelegated(anyString(), anyString(), anyString(), anyInt(), any(), any(), anyString(), anyInt(), anyInt()))
                .thenAnswer(inv -> {
                    originOnWorker.set(TurnOrigin.current());
                    return gc;
                });
        GroupDiscussionLauncher launcher = AgentOrchestrator.groupDiscussionLauncher(instance(service, true), null);
        var listener = new GroupDiscussionEventListener() {
        };
        List<Attachment> files = List.of(new Attachment("application/pdf", "report.pdf", 10, "6560a1b2c3d4e5f6a7b8c9d0"));

        Callable<GroupConversation> work = TurnOrigin.callWith(TurnOrigin.EMAIL,
                () -> launcher.prepare(GROUP, "summarize", "user-1", 2, listener, files, SOURCE));
        GroupConversation result = CompletableFuture.supplyAsync(() -> {
            try {
                return work.call();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }).get();

        assertSame(gc, result);
        assertEquals(TurnOrigin.EMAIL, originOnWorker.get());
        verify(service).discussDelegated(eq(GROUP), eq("summarize"), eq("user-1"), eq(2), eq(listener), eq(files), eq(SOURCE), eq(-1), eq(-1));
        assertEquals(4, launcher.maxDepth());
    }

    @Test
    @DisplayName("a discussion launched by a call somebody else approved binds no caller and no approver")
    void discussionLaunchedUnderForeignApproverBindsNoCallerAndNoApprover() throws Exception {
        var context = new CallerIdentityContext(null, null);
        var approver = new CallerIdentity("approver-token", "approver", "https://eddi.example:443");
        var service = mock(GroupConversationService.class);
        AtomicReference<CallerIdentity[]> seen = new AtomicReference<>();
        when(service.discussDelegated(anyString(), anyString(), anyString(), anyInt(), any(), any(), anyString(), anyInt(), anyInt()))
                .thenAnswer(inv -> {
                    seen.set(new CallerIdentity[]{context.current(), context.approver(), context.callerForStartedTurn()});
                    return new GroupConversation();
                });
        GroupDiscussionLauncher launcher = AgentOrchestrator.groupDiscussionLauncher(instance(service, true), context);

        Callable<GroupConversation> work = context.withIdentity(null, context.withApprover(approver,
                () -> context.callAsApprover(() -> launcher.prepare(GROUP, "summarize", "user-1", 2, null, List.of(), SOURCE)))).call();
        CompletableFuture.supplyAsync(() -> {
            try {
                return work.call();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }).get();

        assertArrayEquals(new CallerIdentity[]{null, null, null}, seen.get());
    }

    @Test
    @DisplayName("a discussion launched by the owner's own call runs as the owner")
    void discussionLaunchedByTheOwnerRunsAsTheOwner() throws Exception {
        var context = new CallerIdentityContext(null, null);
        var owner = new CallerIdentity("owner-token", "owner", "https://eddi.example:443");
        var service = mock(GroupConversationService.class);
        AtomicReference<CallerIdentity> seen = new AtomicReference<>();
        when(service.discussDelegated(anyString(), anyString(), anyString(), anyInt(), any(), any(), anyString(), anyInt(), anyInt()))
                .thenAnswer(inv -> {
                    seen.set(context.callerForStartedTurn());
                    return new GroupConversation();
                });
        GroupDiscussionLauncher launcher = AgentOrchestrator.groupDiscussionLauncher(instance(service, true), context);

        Callable<GroupConversation> work = context
                .withIdentity(owner, () -> launcher.prepare(GROUP, "summarize", "user-1", 2, null, List.of(), SOURCE)).call();
        CompletableFuture.supplyAsync(() -> {
            try {
                return work.call();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }).get();

        assertEquals(owner, seen.get());
    }
}
