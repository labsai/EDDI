/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.configs.agents.AgentSigningService;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.IGroupWorkspaceStore;
import ai.labs.eddi.configs.groups.IGroupConversationStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.GroupWorkspace;
import ai.labs.eddi.configs.groups.model.GroupConversation.GroupConversationState;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.cluster.NodeIdentity;
import ai.labs.eddi.engine.cluster.lease.IConversationLeaseManager;
import ai.labs.eddi.engine.internal.groups.RunningDiscussionWrites;
import ai.labs.eddi.engine.cluster.lease.LeaseHandle;
import ai.labs.eddi.engine.cluster.ClusterUnavailableException;
import ai.labs.eddi.engine.cluster.lease.LeaseInfo;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.cluster.rpc.IClusterRpc;
import ai.labs.eddi.engine.gdpr.UserErasureParticipant;
import ai.labs.eddi.engine.lifecycle.model.ControlSignal;
import ai.labs.eddi.engine.lifecycle.model.DiscussionControlToken;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.engine.runtime.IAgentDeploymentManagement;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.runtime.IConversationCoordinator;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.security.CallerIdentity;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.modules.templating.ITemplatingEngine;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Field;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Cluster mode: the group lease {@code g.<id>} a running discussion holds on
 * its node, and the cancel that another node forwards to that holder.
 */
@DisplayName("GroupConversationService — group lease and forwarded cancel in cluster mode")
class GroupConversationServiceClusterLeaseTest {

    private static final String GC_ID = "gc-cluster";

    private IGroupConversationStore conversationStore;
    private IConversationLeaseManager leaseManager;
    private IClusterRpc clusterRpc;
    private GroupConversationService service;

    private final List<LogRecord> warnings = new CopyOnWriteArrayList<>();
    private final Handler capture = new Handler() {
        @Override
        public void publish(LogRecord record) {
            if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
                warnings.add(record);
            }
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };
    private final Logger julLogger = Logger.getLogger(GroupConversationService.class.getName());
    private Level previousLevel;

    @BeforeEach
    void setUp() {
        conversationStore = mock(IGroupConversationStore.class);
        service = new GroupConversationService(mock(IAgentGroupStore.class), conversationStore, mock(IConversationService.class),
                mock(IAgentFactory.class), mock(ITemplatingEngine.class), mock(IJsonSerialization.class), new SimpleMeterRegistry(),
                mock(AgentSigningService.class), mock(IAgentStore.class), mock(IScheduleStore.class), null,
                new CallerIdentityContext(null, null), "default", 3);
        leaseManager = mock(IConversationLeaseManager.class);
        when(leaseManager.isClustered()).thenReturn(true);
        clusterRpc = mock(IClusterRpc.class);
        when(clusterRpc.isClustered()).thenReturn(true);
        service.leaseManager = leaseManager;
        service.clusterRpc = clusterRpc;
        service.nodeIdentity = new NodeIdentity("node-a", "boot-a");
        service.groupLeaseRetryMillis = new long[]{1, 1, 1, 1};
        // logging.properties turns ai.labs.eddi OFF for unit tests: open this logger
        // explicitly.
        previousLevel = julLogger.getLevel();
        julLogger.setLevel(Level.ALL);
        julLogger.addHandler(capture);
    }

    @AfterEach
    void tearDown() {
        julLogger.removeHandler(capture);
        julLogger.setLevel(previousLevel);
    }

    private static String message(LogRecord record) {
        Object[] params = record.getParameters();
        String text = String.valueOf(record.getMessage());
        return params == null || params.length == 0 ? text : String.format(text, params);
    }

    @Test
    @DisplayName("A11: a group lease held by another live node stops this leg: that node runs the discussion")
    void leaseHeldByAnotherNodeStopsThisLeg() {
        when(leaseManager.tryAcquireKey(IConversationLeaseManager.GROUP + GC_ID)).thenReturn(Optional.empty());
        when(leaseManager.peekKey(IConversationLeaseManager.GROUP + GC_ID)).thenReturn(Optional.of(new LeaseInfo("node-b", "boot-b", 7, 0)));

        var stopped = assertThrows(RunningDiscussionWrites.DiscussionSupersededException.class, () -> service.holdGroupLease(GC_ID),
                "two legs of one discussion must never run on two nodes at once");
        assertTrue(stopped.getCause().getMessage().contains("node-b"));
    }

    @Test
    @DisplayName("A11: a lease the previous leg is about to release is waited for, not taken for a discussion running elsewhere")
    void leaseReleasedByThePreviousLegIsTaken() {
        LeaseHandle lease = mock(LeaseHandle.class);
        when(leaseManager.tryAcquireKey(IConversationLeaseManager.GROUP + GC_ID)).thenReturn(Optional.empty(), Optional.of(lease));
        when(leaseManager.peekKey(IConversationLeaseManager.GROUP + GC_ID)).thenReturn(Optional.of(new LeaseInfo("node-b", "boot-b", 7, 0)));

        service.holdGroupLease(GC_ID);
        service.releaseGroupLease(GC_ID);

        verify(leaseManager).release(lease);
    }

    // Before A11 this test's name said the discussion "goes on" whoever held the
    // lease; now it goes on only when no holder can be read (NATS unreachable).
    @Test
    @DisplayName("a group lease that cannot be read is logged, the discussion goes on, and a later lease is still taken and released")
    void failedAcquisitionIsLoggedAndDoesNotWedge() {
        when(leaseManager.tryAcquireKey(IConversationLeaseManager.GROUP + GC_ID)).thenReturn(Optional.empty());
        when(leaseManager.peekKey(IConversationLeaseManager.GROUP + GC_ID)).thenReturn(Optional.empty());

        service.holdGroupLease(GC_ID);
        service.releaseGroupLease(GC_ID);

        assertTrue(warnings.stream().anyMatch(r -> message(r).contains(GC_ID) && message(r).contains("without its group lease")),
                "a discussion running without its lease must say so: "
                        + warnings.stream().map(GroupConversationServiceClusterLeaseTest::message).toList());
        verify(leaseManager, never()).release(any());

        LeaseHandle lease = mock(LeaseHandle.class);
        when(leaseManager.tryAcquireKey(IConversationLeaseManager.GROUP + GC_ID)).thenReturn(Optional.of(lease));
        service.holdGroupLease(GC_ID);
        service.releaseGroupLease(GC_ID);
        verify(leaseManager).release(lease);
    }

    @Test
    @DisplayName("a cancel forwarded to a holder that answers 'not running here' falls back to the database cancel")
    void forwardedCancelAnsweredFalseFallsBackToTheDatabase() throws Exception {
        when(leaseManager.peekKey(IConversationLeaseManager.GROUP + GC_ID)).thenReturn(Optional.of(new LeaseInfo("node-b", "boot-b", 7, 0)));
        when(clusterRpc.call(eq("node-b"), eq(IClusterRpc.GROUP_CONTROL), anyMap())).thenReturn(Optional.of(Map.of("cancelled", false)));
        var gc = new GroupConversation();
        gc.setId(GC_ID);
        gc.setState(GroupConversationState.AWAITING_APPROVAL);
        doReturn(gc).when(conversationStore).read(GC_ID);

        service.cancelDiscussion(GC_ID, ControlSignal.CANCEL_GRACEFUL);

        verify(clusterRpc).call(eq("node-b"), eq(IClusterRpc.GROUP_CONTROL), anyMap());
        verify(conversationStore).updateIfStateAndPause(eq(gc), eq(GroupConversationState.AWAITING_APPROVAL), any());
        assertEquals(GroupConversationState.CANCELLED, gc.getState(), "the stale holder did not cancel it, so the database path must");
    }

    @Test
    @DisplayName("a cancel the holder performed is not applied a second time through the database")
    void forwardedCancelAnsweredTrueStaysRemote() throws Exception {
        when(leaseManager.peekKey(IConversationLeaseManager.GROUP + GC_ID)).thenReturn(Optional.of(new LeaseInfo("node-b", "boot-b", 7, 0)));
        when(clusterRpc.call(anyString(), anyString(), anyMap())).thenReturn(Optional.of(Map.of("cancelled", true)));

        assertTrue(service.cancelDiscussion(GC_ID, ControlSignal.CANCEL_GRACEFUL));
        verify(conversationStore, never()).read(anyString());
    }
    @Test
    @DisplayName("a discussion that requires its lease is refused, not run lease-free, when the lease cannot be read")
    void requiredLeaseIsNotSkipped() {
        when(leaseManager.tryAcquireKey(IConversationLeaseManager.GROUP + GC_ID)).thenReturn(Optional.empty());
        when(leaseManager.peekKey(IConversationLeaseManager.GROUP + GC_ID)).thenReturn(Optional.empty());

        var refused = assertThrows(IllegalStateException.class, () -> service.holdGroupLease(GC_ID, true));

        assertTrue(refused.getMessage().contains("requires its group lease"), refused.getMessage());
    }

    @Test
    @DisplayName("a discussion that requires its lease runs normally once it holds it")
    void requiredLeaseTaken() {
        LeaseHandle lease = mock(LeaseHandle.class);
        when(leaseManager.tryAcquireKey(IConversationLeaseManager.GROUP + GC_ID)).thenReturn(Optional.of(lease));

        assertDoesNotThrow(() -> service.holdGroupLease(GC_ID, true));
        service.releaseGroupLease(GC_ID);
        verify(leaseManager).release(lease);
    }

    @Test
    @DisplayName("a leg that requires its lease is cancelled at once when the lease is lost")
    @SuppressWarnings("unchecked")
    void requiredLeaseLossCancelsTheLeg() throws Exception {
        LeaseHandle lease = mock(LeaseHandle.class);
        when(leaseManager.tryAcquireKey(IConversationLeaseManager.GROUP + GC_ID)).thenReturn(Optional.of(lease));
        running(GC_ID);

        service.holdGroupLease(GC_ID, true);
        ArgumentCaptor<Runnable> onLost = ArgumentCaptor.forClass(Runnable.class);
        verify(lease).onLost(onLost.capture());
        onLost.getValue().run();

        Field field = GroupConversationService.class.getDeclaredField("discussionControls");
        field.setAccessible(true);
        var token = ((Map<String, DiscussionControlToken>) field.get(service)).get(GC_ID);
        assertTrue(token.isCancelled(), "a leg whose lease is gone must stop before another node sees no lease");
        assertEquals(ControlSignal.CANCEL_IMMEDIATE, token.getSignal());
    }

    @Test
    @DisplayName("a leg that does not require its lease keeps today's behaviour on lease loss")
    void unrequiredLeaseRegistersNoLossStop() {
        LeaseHandle lease = mock(LeaseHandle.class);
        when(leaseManager.tryAcquireKey(IConversationLeaseManager.GROUP + GC_ID)).thenReturn(Optional.of(lease));

        service.holdGroupLease(GC_ID, false);

        verify(lease, never()).onLost(any());
    }

    @Test
    @DisplayName("a lease lost after its leg ended stops nothing")
    void leaseLossAfterTheLegIsANoOp() {
        assertDoesNotThrow(() -> service.stopLegOnLeaseLoss("gc-ended"));
    }

    private GroupConversation unflagged() {
        var gc = new GroupConversation();
        gc.setId(GC_ID);
        gc.setGroupId("group-1");
        return gc;
    }

    @Test
    @DisplayName("requiresGroupLease: a run its team's workspace names is a cadence run, flag or not (a stale or pre-flag snapshot)")
    void workspaceNamesTheClaimHolder() throws Exception {
        var workspaces = mock(IGroupWorkspaceStore.class);
        var workspace = new GroupWorkspace();
        workspace.setRunningDiscussionId(GC_ID);
        when(workspaces.find("group-1")).thenReturn(workspace);
        service.workspaceStore = workspaces;

        assertTrue(service.requiresGroupLease(unflagged()));
    }

    @Test
    @DisplayName("requiresGroupLease: a parked cadence run counts too")
    void workspaceNamesAParkedRun() throws Exception {
        var workspaces = mock(IGroupWorkspaceStore.class);
        var workspace = new GroupWorkspace();
        workspace.setParkedRuns(List.of(new GroupWorkspace.ParkedRun(GC_ID, Instant.now(), List.of())));
        when(workspaces.find("group-1")).thenReturn(workspace);
        service.workspaceStore = workspaces;

        assertTrue(service.requiresGroupLease(unflagged()));
    }

    @Test
    @DisplayName("requiresGroupLease: a discussion no workspace names is not a cadence run")
    void workspaceDoesNotNameIt() throws Exception {
        var workspaces = mock(IGroupWorkspaceStore.class);
        var workspace = new GroupWorkspace();
        workspace.setRunningDiscussionId("another-run");
        when(workspaces.find("group-1")).thenReturn(workspace);
        service.workspaceStore = workspaces;

        assertFalse(service.requiresGroupLease(unflagged()));
    }

    @Test
    @DisplayName("requiresGroupLease: an unreadable workspace counts as required")
    void unreadableWorkspaceIsRequired() throws Exception {
        var workspaces = mock(IGroupWorkspaceStore.class);
        when(workspaces.find("group-1")).thenThrow(new IResourceStore.ResourceStoreException("down"));
        service.workspaceStore = workspaces;

        assertTrue(service.requiresGroupLease(unflagged()));
    }

    @Test
    @DisplayName("requiresGroupLease: outside a cluster the workspace is not read")
    void standaloneReadsNoWorkspace() throws Exception {
        var workspaces = mock(IGroupWorkspaceStore.class);
        service.workspaceStore = workspaces;
        when(leaseManager.isClustered()).thenReturn(false);

        assertFalse(service.requiresGroupLease(unflagged()));
        verify(workspaces, never()).find(anyString());
    }

    @Test
    @DisplayName("a team cadence discussion prepared inside a call somebody else approved runs without a caller, otherwise as the caller")
    void cadenceDiscussionFollowsTheRuleForStartedTurns() throws Exception {
        var identities = spy(new CallerIdentityContext(null, null));
        var cadenceService = cadenceService(identities);
        var approver = new CallerIdentity("approver-token", "approver", "https://eddi.example:443");
        var owner = new CallerIdentity("owner-token", "owner", "https://eddi.example:443");

        identities.withIdentity(approver, identities.withApprover(approver, () -> launch(cadenceService))).call();
        verify(identities).withIdentity(isNull(), any(Runnable.class));

        identities.withIdentity(owner, () -> launch(cadenceService)).call();
        verify(identities).withIdentity(eq(owner), any(Runnable.class));
    }

    private static Void launch(GroupConversationService cadenceService) throws Exception {
        cadenceService.prepareCadenceDiscussion("group-1", "What next?", "pm", List.of(), null, null).launch();
        return null;
    }

    @Test
    @DisplayName("a team cadence discussion is created requiring its group lease")
    void cadenceDiscussionRequiresItsLease() throws Exception {
        var cadenceService = cadenceService(new CallerIdentityContext(null, null));

        var prepared = cadenceService.prepareCadenceDiscussion("group-1", "What next?", "pm", List.of(), null, null);

        assertTrue(prepared.conversation().isRequiresGroupLease());
        prepared.abandon();
    }

    private GroupConversationService cadenceService(CallerIdentityContext identities) throws Exception {
        IAgentGroupStore groupStore = mock(IAgentGroupStore.class);
        var cadenceService = new GroupConversationService(groupStore, conversationStore, mock(IConversationService.class),
                mock(IAgentFactory.class), mock(ITemplatingEngine.class), mock(IJsonSerialization.class), new SimpleMeterRegistry(),
                mock(AgentSigningService.class), mock(IAgentStore.class), mock(IScheduleStore.class), null,
                identities, "default", 3);
        IResourceStore.IResourceId resourceId = mock(IResourceStore.IResourceId.class);
        when(resourceId.getVersion()).thenReturn(1);
        when(groupStore.getCurrentResourceId("group-1")).thenReturn(resourceId);
        var config = new AgentGroupConfiguration();
        // GR4 (main): a group without members is refused before anything is created.
        config.setMembers(List.of(new AgentGroupConfiguration.GroupMember("agent-1", "Agent 1", 1, null)));
        when(groupStore.read("group-1", 1)).thenReturn(config);
        when(conversationStore.create(any())).thenReturn(GC_ID);
        return cadenceService;
    }

    @Test
    @DisplayName("isDiscussionLegRunning: a leg on this node is running, whatever the lease says")
    void legRunningLocally() throws Exception {
        running(GC_ID);

        assertTrue(service.isDiscussionLegRunning(GC_ID));
    }

    @Test
    @DisplayName("isDiscussionLegRunning: a group lease held by another node means its leg still runs there")
    void legRunningOnAnotherNode() {
        when(leaseManager.peekKeyStrict(IConversationLeaseManager.GROUP + GC_ID))
                .thenReturn(Optional.of(new LeaseInfo("node-b", "boot-b", 7, 0)));

        assertTrue(service.isDiscussionLegRunning(GC_ID),
                "a cancel that fell back to the database has not stopped that leg");
    }

    @Test
    @DisplayName("isDiscussionLegRunning: no token and no lease — no leg runs")
    void noLegRunning() {
        when(leaseManager.peekKeyStrict(IConversationLeaseManager.GROUP + GC_ID)).thenReturn(Optional.empty());

        assertFalse(service.isDiscussionLegRunning(GC_ID));
    }

    @Test
    @DisplayName("isDiscussionLegRunning: an unreadable lease store is 'running', never 'stopped'")
    void unreadableLeaseCountsAsRunning() {
        when(leaseManager.peekKeyStrict(IConversationLeaseManager.GROUP + GC_ID))
                .thenThrow(new ClusterUnavailableException("NATS down"));

        assertTrue(service.isDiscussionLegRunning(GC_ID));
    }

    @Test
    @DisplayName("isDiscussionLegRunning: outside a cluster only a local leg counts")
    void standaloneNeedsALocalLeg() {
        when(leaseManager.isClustered()).thenReturn(false);

        assertFalse(service.isDiscussionLegRunning(GC_ID));
        verify(leaseManager, never()).peekKeyStrict(anyString());
    }

    @SuppressWarnings("unchecked")
    private void running(String id) throws Exception {
        Field field = GroupConversationService.class.getDeclaredField("discussionControls");
        field.setAccessible(true);
        ((Map<String, DiscussionControlToken>) field.get(service)).put(id, new DiscussionControlToken());
    }

    @Test
    @DisplayName("a remote erasure stop that cannot read a running discussion reports it; one that finished meanwhile is not a failure")
    void remoteStopFailureIsReported() throws Exception {
        running("gc-unreadable");
        running("gc-finished");
        when(conversationStore.read("gc-unreadable")).thenThrow(new IResourceStore.ResourceStoreException("db down"));
        when(conversationStore.read("gc-finished")).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));

        assertThrows(IllegalStateException.class, () -> service.stopInFlightWorkByHash("hash"),
                "the erasing node must learn that this node could not stop the user's work");

        doThrow(new IResourceStore.ResourceNotFoundException("gone")).when(conversationStore).read("gc-unreadable");
        assertEquals(0, service.stopInFlightWorkByHash("hash"), "discussions that just finished are not a failure");
    }

    @Test
    @DisplayName("the gdpr-stop reply names a stop step that failed, so the erasing node records the cluster stop incomplete")
    @SuppressWarnings("unchecked")
    void gdprStopReplyCarriesTheFailure() {
        IClusterRpc rpc = mock(IClusterRpc.class);
        UserErasureParticipant failing = mock(UserErasureParticipant.class);
        when(failing.erasureStepName()).thenReturn("runningGroupDiscussions");
        when(failing.stopInFlightWorkByHash("hash")).thenThrow(new IllegalStateException("db down"));
        UserErasureParticipant fine = mock(UserErasureParticipant.class);
        when(fine.stopInFlightWorkByHash("hash")).thenReturn(2);
        Instance<UserErasureParticipant> participants = mock(Instance.class);
        when(participants.iterator()).thenAnswer(inv -> List.of(failing, fine).iterator());
        new ClusterControlHandlers(rpc, mock(ConversationService.class), service, participants, mock(IConversationCoordinator.class))
                .startCluster();
        ArgumentCaptor<Function<Map<String, Object>, Map<String, Object>>> handler = ArgumentCaptor.forClass(Function.class);
        verify(rpc).handle(eq(IClusterRpc.GDPR_STOP), handler.capture());

        Map<String, Object> reply = handler.getValue().apply(Map.of("userIdHash", "hash"));

        assertEquals(2, reply.get("stopped"));
        assertTrue(String.valueOf(reply.get("error")).contains("runningGroupDiscussions"), String.valueOf(reply));
    }

    @Test
    @DisplayName("an on-demand deployment that fails answers 'not ready' to the caller, not an exception")
    @SuppressWarnings("unchecked")
    void failingOnDemandDeploymentIsNotReady() throws Exception {
        ConversationService conversations = mock(ConversationService.class, CALLS_REAL_METHODS);
        IAgentDeploymentManagement management = mock(IAgentDeploymentManagement.class);
        when(management.awaitClusterDeployment(any(), anyString(), any(), any())).thenThrow(new IllegalStateException("store unreadable"));
        Instance<IAgentDeploymentManagement> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(true);
        when(instance.get()).thenReturn(management);
        Field deployments = ConversationService.class.getDeclaredField("deploymentManagement");
        deployments.setAccessible(true);
        deployments.set(conversations, instance);
        Field leases = ConversationService.class.getDeclaredField("leaseManager");
        leases.setAccessible(true);
        leases.set(conversations, leaseManager);

        assertNull(assertDoesNotThrow(() -> conversations.awaitClusterDeployment(Environment.production, "agent1", () -> "agent")));
    }
}
