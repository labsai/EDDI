/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.configs.agents.AgentSigningService;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.IGroupConversationStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IGroupConversationService;
import ai.labs.eddi.engine.cluster.NodeIdentity;
import ai.labs.eddi.engine.cluster.lease.IConversationLeaseManager;
import ai.labs.eddi.engine.cluster.rpc.IClusterRpc;
import ai.labs.eddi.engine.internal.groups.LiveDiscussionRegistry;
import ai.labs.eddi.engine.userevents.UserEvent;
import ai.labs.eddi.engine.userevents.UserEventPublisher;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.CallerTokenChainPolicy;
import ai.labs.eddi.modules.templating.ITemplatingEngine;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Proves {@code GroupConversationService#executeDiscussion} actually wires
 * {@link LiveDiscussionRegistry} the way F1 requires (Wave 0): {@code register}
 * at the top of the leg, {@code unregister} unconditionally in the
 * {@code finally} block, in that order, for every exit path. Unit coverage for
 * the registry class itself (identity semantics, replace-on-same-id, isolation)
 * lives in {@code LiveDiscussionRegistryTest}; this class is only about whether
 * the facade calls it correctly.
 * <p>
 * Drives {@code executeDiscussion} with an empty phase list so the run falls
 * straight through to the post-loop completion path without needing to mock the
 * phase-execution machinery — {@code conversationStore} is a plain mock, so
 * {@code updateIfState} returns Mockito's default and the completion path falls
 * through cleanly to {@code return gc;}.
 *
 * @author tests
 */
class GroupConversationServiceLiveDiscussionTest {

    private static final int MAX_DEPTH = 3;
    private static final String DEFAULT_TENANT = "default";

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

    private GroupConversationService service;
    private LiveDiscussionRegistry registry;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        service = new GroupConversationService(
                groupStore, conversationStore, conversationService,
                agentFactory, templatingEngine, jsonSerialization,
                new SimpleMeterRegistry(), agentSigningService, agentStore,
                mock(IScheduleStore.class), null, new CallerIdentityContext(null, null),
                DEFAULT_TENANT, MAX_DEPTH);
        registry = spy(new LiveDiscussionRegistry());
        service.liveDiscussionRegistry = registry;
    }

    private GroupConversation gc(String id) {
        var gc = new GroupConversation();
        gc.setId(id);
        gc.setGroupId("group-1");
        return gc;
    }

    @Test
    void executeDiscussion_normalCompletion_registersThenUnregisters() throws Exception {
        var gc = gc("gc-1");
        var config = new AgentGroupConfiguration();
        config.setMembers(List.of());

        service.executeDiscussion(gc, config, List.of(), "Q?", null, 0);

        InOrder order = inOrder(registry);
        order.verify(registry).register(same(gc), notNull());
        order.verify(registry).unregister("gc-1");
        assertTrue(registry.get("gc-1").isEmpty(), "must not remain registered once the leg has finished");
        assertTrue(registry.signingGuard("gc-1").isEmpty(), "nor its signing guard");
    }

    /**
     * A leg executes the configuration it was started with, so that is what its
     * member turns are judged by for the caller's credentials — not whatever
     * version of the group is current by then.
     */
    @Test
    void executeDiscussion_bindsTheConfigurationItsMemberTurnsAreJudgedBy() throws Exception {
        var policy = mock(CallerTokenChainPolicy.class);
        service.callerTokenChainPolicy = policy;
        var gc = gc("gc-7");
        var config = new AgentGroupConfiguration();
        config.setMembers(List.of());

        // Before any leg ran nothing vouches for a member turn.
        assertFalse(service.releasesCallerTokens(gc));
        verify(policy).discussionReleasesCallerTokens(eq("group-1"), isNull(), anyCollection());

        service.executeDiscussion(gc, config, List.of(), "Q?", null, 0);

        assertSame(config, gc.getGoverningConfig());
        when(policy.discussionReleasesCallerTokens(eq("group-1"), same(config), anyCollection())).thenReturn(true);
        assertTrue(service.releasesCallerTokens(gc));
        verify(policy, never()).groupReleasesCallerTokens(anyString(), anyCollection());

        // A follow-up on a discussion loaded afresh runs outside any leg: the group's
        // current version decides.
        when(policy.groupReleasesCallerTokens(eq("group-1"), anyCollection())).thenReturn(true);
        assertTrue(service.releasesCallerTokensOutsideLeg(gc("gc-7")));
        // On the object of a leg, that leg's configuration is judged as well.
        when(policy.discussionReleasesCallerTokens(eq("group-1"), same(config), anyCollection())).thenReturn(false);
        assertFalse(service.releasesCallerTokensOutsideLeg(gc));
    }

    @Test
    void executeDiscussion_throws_stillUnregisters() throws Exception {
        var gc = gc("gc-2");
        var config = new AgentGroupConfiguration();
        config.setMembers(List.of());
        // Force the completion path to throw so the run exits through the catch
        // blocks instead of the happy path — the finally block must still fire.
        doThrow(new RuntimeException("store down")).when(conversationStore).updateIfState(any(), any());

        assertThrows(IGroupConversationService.GroupExecutionException.class,
                () -> service.executeDiscussion(gc, config, List.of(), "Q?", null, 0));

        verify(registry).register(same(gc), notNull());
        verify(registry).unregister("gc-2");
        assertTrue(registry.get("gc-2").isEmpty());
    }

    /**
     * A cluster whose lease store cannot be read: no lease is taken, and no holder
     * is known.
     */
    private void clusteredWithoutLeases() {
        var leases = mock(IConversationLeaseManager.class);
        when(leases.isClustered()).thenReturn(true);
        when(leases.tryAcquireKey(anyString())).thenReturn(Optional.empty());
        when(leases.peekKey(anyString())).thenReturn(Optional.empty());
        var rpc = mock(IClusterRpc.class);
        when(rpc.isClustered()).thenReturn(true);
        service.leaseManager = leases;
        service.clusterRpc = rpc;
        service.nodeIdentity = new NodeIdentity("node-a", "boot-a");
        service.groupLeaseRetryMillis = new long[]{1};
    }

    @Test
    void executeDiscussion_requiresItsLease_failsInsteadOfRunningLeaseFree() throws Exception {
        clusteredWithoutLeases();
        var gc = gc("gc-4");
        gc.setState(GroupConversation.GroupConversationState.IN_PROGRESS);
        gc.setRequiresGroupLease(true);
        var config = new AgentGroupConfiguration();
        config.setMembers(List.of());
        when(conversationStore.read("gc-4")).thenReturn(gc);

        assertThrows(IGroupConversationService.GroupExecutionException.class,
                () -> service.executeDiscussion(gc, config, List.of(), "Q?", null, 0));

        assertEquals(GroupConversation.GroupConversationState.FAILED, gc.getState(),
                "a cadence leg that cannot hold its lease must end, so its tasks go back to the backlog");
        verify(registry).unregister("gc-4");
    }

    @Test
    void executeDiscussion_withoutTheRequirement_stillRunsLeaseFree() {
        clusteredWithoutLeases();
        var gc = gc("gc-5");
        var config = new AgentGroupConfiguration();
        config.setMembers(List.of());

        assertDoesNotThrow(() -> service.executeDiscussion(gc, config, List.of(), "Q?", null, 0));
        assertNotEquals(GroupConversation.GroupConversationState.FAILED, gc.getState());
    }

    @Test
    void executeDiscussion_announcesStartAndEndOnTheUserEventStream() throws Exception {
        var publisher = mock(UserEventPublisher.class);
        service.userEventPublisher = publisher;
        var gc = gc("gc-4");
        gc.setUserId("owner");
        var config = new AgentGroupConfiguration();
        config.setMembers(List.of());

        service.executeDiscussion(gc, config, List.of(), "Q?", null, 0);

        var events = ArgumentCaptor.forClass(UserEvent.class);
        verify(publisher, times(2)).publish(events.capture(), any());
        assertEquals(UserEvent.KIND_TEAM_STARTED, events.getAllValues().get(0).kind());
        assertEquals(UserEvent.KIND_TEAM_ENDED, events.getAllValues().get(1).kind());
        assertEquals("COMPLETED", events.getAllValues().get(1).state());
        assertEquals("gc-4", events.getAllValues().get(1).groupConversationId());
    }

    @Test
    void executeDiscussion_resumedLeg_isNoStart_butStillAnnouncesHowItEnded() throws Exception {
        var publisher = mock(UserEventPublisher.class);
        service.userEventPublisher = publisher;
        var gc = gc("gc-5");
        gc.setUserId("owner");
        var config = new AgentGroupConfiguration();
        config.setMembers(List.of());

        service.executeDiscussion(gc, config, List.of(), "Q?", null, 1);

        var events = ArgumentCaptor.forClass(UserEvent.class);
        verify(publisher).publish(events.capture(), any());
        assertEquals(UserEvent.KIND_TEAM_ENDED, events.getValue().kind());
    }

    @Test
    void executeDiscussion_nullRegistry_isANoOpNotAFailure() {
        service.liveDiscussionRegistry = null;
        var gc = gc("gc-3");
        var config = new AgentGroupConfiguration();
        config.setMembers(List.of());

        assertDoesNotThrow(() -> service.executeDiscussion(gc, config, List.of(), "Q?", null, 0));
    }
}
