/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal.groups;

import ai.labs.eddi.configs.agents.AgentStorePrimaryReads;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.agents.model.AgentConfiguration.DynamicOrigin;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.deployment.model.DeploymentInfo;
import ai.labs.eddi.configs.deployment.model.DeploymentInfo.DeploymentStatus;
import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDiscussionException;
import ai.labs.eddi.configs.groups.IGroupConversationStore;
import ai.labs.eddi.configs.groups.ISharedArtifactStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DiscussionPhase;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DynamicAgentConfig;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.LifecyclePolicy;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.PhaseType;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.GroupConversation.GroupConversationState;
import ai.labs.eddi.configs.groups.model.SharedArtifact;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.api.IGroupConversationService;
import ai.labs.eddi.engine.cluster.lease.IConversationLeaseManager;
import ai.labs.eddi.engine.cluster.lease.LeaseHandle;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot.ConversationStepData;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot.SimpleConversationStep;
import ai.labs.eddi.engine.internal.GroupConversationService;
import ai.labs.eddi.engine.lifecycle.model.ControlSignal;
import ai.labs.eddi.engine.model.TurnError;
import ai.labs.eddi.engine.lifecycle.model.DiscussionControlToken;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.modules.llm.impl.pendingdelete.PendingSubAgentDeletes;
import ai.labs.eddi.modules.llm.tools.SubAgentLocks;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Focused unit tests for {@link GroupLifecycleOps}, extracted from
 * {@code GroupConversationService} during the Wave R (R1 step 8) refactor.
 * Covers {@code cleanupEphemeralAgents}'s lifecycle-policy branches and
 * {@code failConversation}'s terminal-state alignment directly. {@code
 * propagateDynamicAgentTracking} already has 20+ dedicated tests in {@code
 * DynamicAgentTrackingPropagationTest} (calling it through the facade's static
 * delegator, which forwards here unchanged) and isn't duplicated. The
 * post-discussion entry points (followUpWithMember/continueDiscussion/
 * closeGroupConversation/delete) are already thoroughly exercised via
 * reflection through the facade's delegators by {@code
 * GroupConversationServiceExtendedTest}, {@code RestGroupConversation*Test} and
 * the MCP group/HITL tool suites — re-verified green against this class
 * post-extraction rather than duplicated here.
 *
 * @author tests
 */
class GroupLifecycleOpsTest {

    private static final String AGENT_A = "agent-a";

    private IAgentFactory agentFactory;
    private IAgentStore agentStore;
    private IAgentGroupStore groupStore;
    private IGroupConversationStore conversationStore;
    private IDeploymentStore deploymentStore;

    private ISharedArtifactStore sharedArtifactStore;
    private IAttachmentStore attachmentStore;

    private GroupLifecycleOps ops() {
        agentFactory = mock(IAgentFactory.class);
        agentStore = mock(IAgentStore.class);
        AgentStorePrimaryReads.fromStubs(agentStore);
        conversationStore = mock(IGroupConversationStore.class);
        deploymentStore = mock(IDeploymentStore.class);
        sharedArtifactStore = mock(ISharedArtifactStore.class);
        attachmentStore = mock(IAttachmentStore.class);
        groupStore = mock(IAgentGroupStore.class);
        return new GroupLifecycleOps(conversationStore, groupStore,
                mock(IConversationService.class), agentFactory, agentStore, deploymentStore,
                sharedArtifactStore, attachmentStore,
                ConcurrentHashMap.newKeySet(), new ConcurrentHashMap<String, DiscussionControlToken>(),
                Mockito.mock(GroupConversationService.class),
                new SimpleMeterRegistry().counter("test.followup"),
                new SimpleMeterRegistry().counter("test.continue"),
                new SimpleMeterRegistry().counter("test.close"),
                new SimpleMeterRegistry().counter("test.failure"));
    }

    private GroupConversation gc(String... createdAgentIds) {
        var gc = new GroupConversation();
        gc.setId("gc-1");
        gc.getCreatedAgentIds().addAll(List.of(createdAgentIds));
        return gc;
    }

    /**
     * The marker create_sub_agent stamps; cleanup deletes only agents carrying it
     * for this discussion.
     */
    private void stubOrigin(String agentId, String createdInGroupConversationId) throws Exception {
        IResourceStore.IResourceId current = mock(IResourceStore.IResourceId.class);
        when(current.getVersion()).thenReturn(1);
        when(agentStore.getCurrentResourceId(agentId)).thenReturn(current);
        var configuration = new AgentConfiguration();
        if (createdInGroupConversationId != null) {
            configuration.setDynamicOrigin(new DynamicOrigin("parent", "member-conv", createdInGroupConversationId, "user"));
        }
        when(agentStore.read(agentId, 1)).thenReturn(configuration);
    }

    private AgentGroupConfiguration configWithPolicy(LifecyclePolicy policy) {
        var config = new AgentGroupConfiguration();
        var dynamicAgents = new DynamicAgentConfig();
        dynamicAgents.setLifecyclePolicy(policy);
        config.setDynamicAgents(dynamicAgents);
        return config;
    }

    // =================================================================
    // cleanupEphemeralAgents
    // =================================================================

    @Test
    void cleanupEphemeralAgents_noCreatedAgents_doesNothing() {
        var ops = ops();
        ops.cleanupEphemeralAgents(gc(), configWithPolicy(LifecyclePolicy.EPHEMERAL));

        verifyNoInteractions(agentFactory, agentStore);
    }

    @Test
    void cleanupEphemeralAgents_ephemeralPolicy_undeploysAndDeletes() throws Exception {
        var ops = ops();
        stubOrigin(AGENT_A, "gc-1");
        ops.cleanupEphemeralAgents(gc(AGENT_A), configWithPolicy(LifecyclePolicy.EPHEMERAL));

        verify(agentFactory).undeployAgent(any(), eq(AGENT_A), isNull());
        verify(agentStore).deleteAllPermanently(AGENT_A);
    }

    @Test
    void cleanupEphemeralAgents_recordsAnIntentBeforeTheDeleteAndClearsItAfter() throws Exception {
        var ops = ops();
        PendingSubAgentDeletes pending = mock(PendingSubAgentDeletes.class);
        when(pending.recordIntent(anyString(), anyString(), any(), anyBoolean())).thenReturn(true);
        ops.setPendingDeletes(pending);
        stubOrigin(AGENT_A, "gc-1");

        ops.cleanupEphemeralAgents(gc(AGENT_A), configWithPolicy(LifecyclePolicy.EPHEMERAL));

        var order = inOrder(pending, agentStore);
        order.verify(pending).recordIntent(eq(AGENT_A), anyString(), eq(List.of()), eq(true));
        order.verify(agentStore).deleteAllPermanently(AGENT_A);
        order.verify(pending).clearIntent(eq(AGENT_A), anyString());
        verify(pending, never()).record(anyString(), anyBoolean(), anyBoolean());
    }

    @Test
    void cleanupEphemeralAgents_intentNotRecorded_changesNothing() throws Exception {
        var ops = ops();
        PendingSubAgentDeletes pending = mock(PendingSubAgentDeletes.class);
        ops.setPendingDeletes(pending);
        stubOrigin(AGENT_A, "gc-1");

        int left = ops.cleanupEphemeralAgentsCountingPending(gc(AGENT_A), configWithPolicy(LifecyclePolicy.EPHEMERAL));

        assertEquals(1, left);
        verify(deploymentStore, never()).setDeploymentInfo(any(), anyString(), any(), any());
        verify(agentFactory, never()).undeployAgent(any(), anyString(), any());
        verify(agentStore, never()).deleteAllPermanently(any());
    }

    @Test
    void cleanupEphemeralAgents_recordsTheIntentBeforeTheFirstDeploymentChange() throws Exception {
        var ops = ops();
        PendingSubAgentDeletes pending = mock(PendingSubAgentDeletes.class);
        when(pending.recordIntent(anyString(), anyString(), any(), anyBoolean())).thenReturn(true);
        ops.setPendingDeletes(pending);
        stubOrigin(AGENT_A, "gc-1");
        when(deploymentStore.readDeploymentInfos(DeploymentStatus.deployed)).thenReturn(List.of(record(AGENT_A, 1, Environment.production)));

        ops.cleanupEphemeralAgents(gc(AGENT_A), configWithPolicy(LifecyclePolicy.EPHEMERAL));

        var order = inOrder(pending, deploymentStore, agentFactory, agentStore);
        order.verify(pending).recordIntent(eq(AGENT_A), anyString(), eq(List.of()), eq(true));
        order.verify(deploymentStore).setDeploymentInfo("production", AGENT_A, 1, DeploymentStatus.undeployed);
        order.verify(agentFactory).undeployAgent(any(), eq(AGENT_A), isNull());
        order.verify(agentStore).deleteAllPermanently(AGENT_A);
    }

    @Test
    void cleanupEphemeralAgents_failedUndeployPutsTheRecordsBackAndWithdrawsTheIntent() throws Exception {
        var ops = ops();
        PendingSubAgentDeletes pending = mock(PendingSubAgentDeletes.class);
        when(pending.recordIntent(anyString(), anyString(), any(), anyBoolean())).thenReturn(true);
        ops.setPendingDeletes(pending);
        stubOrigin(AGENT_A, "gc-1");
        when(deploymentStore.readDeploymentInfos(DeploymentStatus.deployed)).thenReturn(List.of(record(AGENT_A, 1, Environment.production)));
        doThrow(new RuntimeException("registry down")).when(agentFactory).undeployAgent(any(), eq(AGENT_A), isNull());

        int left = ops.cleanupEphemeralAgentsCountingPending(gc(AGENT_A), configWithPolicy(LifecyclePolicy.EPHEMERAL));

        assertEquals(1, left);
        ArgumentCaptor<String> intent = ArgumentCaptor.forClass(String.class);
        verify(pending).recordIntent(eq(AGENT_A), intent.capture(), eq(List.of()), eq(true));
        verify(deploymentStore).setDeploymentInfo("production", AGENT_A, 1, DeploymentStatus.deployed);
        verify(pending).withdrawIntent(AGENT_A, intent.getValue());
        verify(agentStore, never()).deleteAllPermanently(any());
    }

    @Test
    void cleanupEphemeralAgents_recordFlipThatThrowsAfterCommitIsPutBack() throws Exception {
        var ops = ops();
        stubOrigin(AGENT_A, "gc-1");
        when(deploymentStore.readDeploymentInfos(DeploymentStatus.deployed)).thenReturn(List.of(record(AGENT_A, 1, Environment.production)));
        // Cluster mode: the store commits the write, then announcing it throws.
        doThrow(new IllegalStateException("event bus down")).when(deploymentStore).setDeploymentInfo("production", AGENT_A, 1,
                DeploymentStatus.undeployed);
        doThrow(new RuntimeException("registry down")).when(agentFactory).undeployAgent(any(), eq(AGENT_A), isNull());

        ops.cleanupEphemeralAgents(gc(AGENT_A), configWithPolicy(LifecyclePolicy.EPHEMERAL));

        verify(deploymentStore).setDeploymentInfo("production", AGENT_A, 1, DeploymentStatus.deployed);
    }

    @Test
    void cleanupEphemeralAgents_deleteFailsWithTheConfigurationIntact_withdrawsTheIntentAndStaysPending() throws Exception {
        var ops = ops();
        PendingSubAgentDeletes pending = mock(PendingSubAgentDeletes.class);
        when(pending.recordIntent(anyString(), anyString(), any(), anyBoolean())).thenReturn(true);
        ops.setPendingDeletes(pending);
        stubOrigin(AGENT_A, "gc-1");
        doThrow(new IllegalStateException("delete failed")).when(agentStore).deleteAllPermanently(AGENT_A);
        when(agentStore.hasCurrentVersionOnPrimary(AGENT_A)).thenReturn(true);

        int left = ops.cleanupEphemeralAgentsCountingPending(gc(AGENT_A), configWithPolicy(LifecyclePolicy.EPHEMERAL));

        assertEquals(1, left);
        verify(pending).withdrawIntent(eq(AGENT_A), anyString());
        verify(pending, never()).record(anyString(), anyBoolean(), anyBoolean());
    }

    @Test
    void cleanupEphemeralAgents_deleteOutcomeUnreadable_keepsTheIntentAndStaysPending() throws Exception {
        var ops = ops();
        PendingSubAgentDeletes pending = mock(PendingSubAgentDeletes.class);
        when(pending.recordIntent(anyString(), anyString(), any(), anyBoolean())).thenReturn(true);
        ops.setPendingDeletes(pending);
        stubOrigin(AGENT_A, "gc-1");
        doThrow(new IllegalStateException("delete failed")).when(agentStore).deleteAllPermanently(AGENT_A);
        when(agentStore.hasCurrentVersionOnPrimary(AGENT_A)).thenThrow(new IllegalStateException("primary unreachable"));

        int left = ops.cleanupEphemeralAgentsCountingPending(gc(AGENT_A), configWithPolicy(LifecyclePolicy.EPHEMERAL));

        assertEquals(1, left);
        verify(pending, never()).withdrawIntent(anyString(), anyString());
        verify(pending, never()).clearIntent(anyString(), anyString());
    }

    @Test
    void cleanupEphemeralAgents_failedDeleteLeavesTheIntentToTheSweep() throws Exception {
        var ops = ops();
        PendingSubAgentDeletes pending = mock(PendingSubAgentDeletes.class);
        when(pending.recordIntent(anyString(), anyString(), any(), anyBoolean())).thenReturn(true);
        ops.setPendingDeletes(pending);
        stubOrigin(AGENT_A, "gc-1");
        doThrow(new IllegalStateException("history delete failed")).when(agentStore).deleteAllPermanently(AGENT_A);

        ops.cleanupEphemeralAgents(gc(AGENT_A), configWithPolicy(LifecyclePolicy.EPHEMERAL));

        verify(pending, never()).clearIntent(anyString(), anyString());
        verify(pending, never()).withdrawIntent(anyString(), anyString());
    }

    @Test
    void cleanupEphemeralAgents_recordsLeftAfterTheDeleteArePending() throws Exception {
        var ops = ops();
        PendingSubAgentDeletes pending = mock(PendingSubAgentDeletes.class);
        when(pending.recordIntent(anyString(), anyString(), any(), anyBoolean())).thenReturn(true);
        ops.setPendingDeletes(pending);
        stubOrigin(AGENT_A, "gc-1");
        doThrow(new IllegalStateException("records down")).when(deploymentStore).deleteDeploymentInfos(AGENT_A);

        ops.cleanupEphemeralAgents(gc(AGENT_A), configWithPolicy(LifecyclePolicy.EPHEMERAL));

        verify(pending).record(AGENT_A, false, true);
        verify(pending, never()).clearIntent(anyString(), anyString());
    }

    /**
     * A clustered lease manager whose lease is unfenced, or fenced and lost once
     * {@code lost} is set.
     */
    private static IConversationLeaseManager leases(boolean fenced, AtomicBoolean lost) {
        IConversationLeaseManager leases = mock(IConversationLeaseManager.class);
        when(leases.isClustered()).thenReturn(true);
        LeaseHandle handle = mock(LeaseHandle.class);
        when(handle.fence()).thenReturn(fenced ? 7L : null);
        when(handle.isLost()).thenAnswer(invocation -> lost.get());
        when(leases.acquireKey(anyString(), any(Duration.class))).thenReturn(CompletableFuture.completedFuture(handle));
        return leases;
    }

    @Test
    void cleanupEphemeralAgents_takesTheAgentsGuardAndReleasesIt() throws Exception {
        var ops = ops();
        IConversationLeaseManager leases = leases(true, new AtomicBoolean());
        ops.setLeaseManager(leases);
        stubOrigin(AGENT_A, "gc-1");

        ops.cleanupEphemeralAgents(gc(AGENT_A), configWithPolicy(LifecyclePolicy.EPHEMERAL));

        verify(leases).acquireKey(eq(SubAgentLocks.LEASE_PREFIX + AGENT_A), any(Duration.class));
        verify(leases).release(any(LeaseHandle.class));
        verify(agentStore).deleteAllPermanently(AGENT_A);
        assertFalse(SubAgentLocks.isTearingDown(AGENT_A), "the tearing-down mark is cleared with the guard");
    }

    @Test
    void cleanupEphemeralAgents_guardHeldElsewhere_agentLeftUntouchedAndTracked() throws Exception {
        var ops = ops();
        PendingSubAgentDeletes pending = mock(PendingSubAgentDeletes.class);
        when(pending.recordIntent(anyString(), anyString(), any(), anyBoolean())).thenReturn(true);
        ops.setPendingDeletes(pending);
        stubOrigin(AGENT_A, "gc-1");
        var gc = gc(AGENT_A);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            SubAgentLocks.lockFor(AGENT_A).lock();
            try {
                locked.countDown();
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                SubAgentLocks.lockFor(AGENT_A).unlock();
            }
        });
        holder.start();
        try {
            assertTrue(locked.await(5, TimeUnit.SECONDS));
            ops.cleanupEphemeralAgents(gc, configWithPolicy(LifecyclePolicy.EPHEMERAL));
        } finally {
            release.countDown();
            holder.join();
        }

        verify(agentFactory, never()).undeployAgent(any(), anyString(), any());
        verify(agentStore, never()).deleteAllPermanently(any());
        verify(pending, never()).recordIntent(anyString(), anyString(), any(), anyBoolean());
        assertTrue(gc.getCreatedAgentIds().contains(AGENT_A), "still tracked: closing or deleting the discussion cleans it up");
    }

    @Test
    void cleanupEphemeralAgents_degradedLease_agentLeftUntouched() throws Exception {
        var ops = ops();
        ops.setLeaseManager(leases(false, new AtomicBoolean()));
        stubOrigin(AGENT_A, "gc-1");

        ops.cleanupEphemeralAgents(gc(AGENT_A), configWithPolicy(LifecyclePolicy.EPHEMERAL));

        verify(agentFactory, never()).undeployAgent(any(), anyString(), any());
        verify(agentStore, never()).deleteAllPermanently(any());
    }

    @Test
    void cleanupEphemeralAgents_leaseLostBeforeTheUndeploy_nothingChanged() throws Exception {
        var ops = ops();
        ops.setLeaseManager(leases(true, new AtomicBoolean(true)));
        stubOrigin(AGENT_A, "gc-1");

        ops.cleanupEphemeralAgents(gc(AGENT_A), configWithPolicy(LifecyclePolicy.EPHEMERAL));

        verify(agentFactory, never()).undeployAgent(any(), anyString(), any());
        verify(deploymentStore, never()).readDeploymentInfos(any());
        verify(agentStore, never()).deleteAllPermanently(any());
    }

    @Test
    void cleanupEphemeralAgents_leaseLostDuringTheUndeploy_intentWithdrawnNoDelete() throws Exception {
        var ops = ops();
        PendingSubAgentDeletes pending = mock(PendingSubAgentDeletes.class);
        when(pending.recordIntent(anyString(), anyString(), any(), anyBoolean())).thenReturn(true);
        ops.setPendingDeletes(pending);
        AtomicBoolean lost = new AtomicBoolean();
        ops.setLeaseManager(leases(true, lost));
        stubOrigin(AGENT_A, "gc-1");
        doAnswer(invocation -> {
            lost.set(true);
            return null;
        }).when(agentFactory).undeployAgent(any(), eq(AGENT_A), isNull());

        ops.cleanupEphemeralAgents(gc(AGENT_A), configWithPolicy(LifecyclePolicy.EPHEMERAL));

        verify(agentFactory).undeployAgent(any(), eq(AGENT_A), isNull());
        ArgumentCaptor<String> intent = ArgumentCaptor.forClass(String.class);
        verify(pending).recordIntent(eq(AGENT_A), intent.capture(), eq(List.of()), eq(true));
        verify(pending).withdrawIntent(AGENT_A, intent.getValue());
        verify(agentStore, never()).deleteAllPermanently(any());
    }

    @Test
    void cleanupEphemeralAgents_leaseLostWhileTheIntentIsWritten_intentWithdrawnNoDelete() throws Exception {
        var ops = ops();
        PendingSubAgentDeletes pending = mock(PendingSubAgentDeletes.class);
        AtomicBoolean lost = new AtomicBoolean();
        when(pending.recordIntent(anyString(), anyString(), any(), anyBoolean())).thenAnswer(invocation -> {
            lost.set(true);
            return true;
        });
        ops.setPendingDeletes(pending);
        ops.setLeaseManager(leases(true, lost));
        stubOrigin(AGENT_A, "gc-1");

        ops.cleanupEphemeralAgents(gc(AGENT_A), configWithPolicy(LifecyclePolicy.EPHEMERAL));

        ArgumentCaptor<String> intent = ArgumentCaptor.forClass(String.class);
        verify(pending).recordIntent(eq(AGENT_A), intent.capture(), eq(List.of()), eq(true));
        verify(pending).withdrawIntent(AGENT_A, intent.getValue());
        verify(agentStore, never()).deleteAllPermanently(any());
    }

    @Test
    void cleanupEphemeralAgents_agentDecides_retainFlagOnTheAgentWinsOverAStaleList() throws Exception {
        // retain_agent writes the flag on the agent under the same guard; the
        // discussion's retained list may not have caught up yet.
        var ops = ops();
        stubOrigin(AGENT_A, "gc-1");
        agentStore.read(AGENT_A, 1).getDynamicOrigin().setRetained(true);

        ops.cleanupEphemeralAgents(gc(AGENT_A), configWithPolicy(LifecyclePolicy.AGENT_DECIDES));

        verify(agentFactory, never()).undeployAgent(any(), anyString(), any());
        verify(agentStore, never()).deleteAllPermanently(any());
    }

    @Test
    void cleanupEphemeralAgents_agentDecides_storedUnretainWinsOverAStaleListEntry() throws Exception {
        // unretain_agent stored retained=false; the discussion's list still names it.
        var ops = ops();
        stubOrigin(AGENT_A, "gc-1");
        agentStore.read(AGENT_A, 1).getDynamicOrigin().setRetained(false);
        var gc = gc(AGENT_A);
        gc.getRetainedAgentIds().add(AGENT_A);

        ops.cleanupEphemeralAgents(gc, configWithPolicy(LifecyclePolicy.AGENT_DECIDES));

        verify(agentFactory).undeployAgent(any(), eq(AGENT_A), isNull());
        verify(agentStore).deleteAllPermanently(AGENT_A);
    }

    @Test
    void cleanupEphemeralAgents_agentDecides_retainSeenOnlyOnThePrimaryKeepsTheAgent() throws Exception {
        // A lagging replica still answers the version before retain_agent.
        var ops = ops();
        stubOrigin(AGENT_A, "gc-1");
        agentStore.read(AGENT_A, 1).getDynamicOrigin().setRetained(false);
        var onPrimary = new AgentConfiguration();
        var origin = new DynamicOrigin("parent", "member-conv", "gc-1", "user");
        origin.setRetained(true);
        onPrimary.setDynamicOrigin(origin);
        doReturn(new IAgentStore.CurrentAgent(2, onPrimary)).when(agentStore).readCurrentOnPrimary(AGENT_A);

        ops.cleanupEphemeralAgents(gc(AGENT_A), configWithPolicy(LifecyclePolicy.AGENT_DECIDES));

        verify(agentFactory, never()).undeployAgent(any(), anyString(), any());
        verify(agentStore, never()).deleteAllPermanently(any());
    }

    @Test
    void cleanupEphemeralAgents_keepDeployedPolicy_noCleanup() {
        var ops = ops();
        ops.cleanupEphemeralAgents(gc(AGENT_A), configWithPolicy(LifecyclePolicy.KEEP_DEPLOYED));

        verifyNoInteractions(agentFactory, agentStore);
    }

    @Test
    void cleanupEphemeralAgents_undeployOnlyPolicy_undeploysButKeepsRecord() throws Exception {
        var ops = ops();
        ops.cleanupEphemeralAgents(gc(AGENT_A), configWithPolicy(LifecyclePolicy.UNDEPLOY_ONLY));

        verify(agentFactory).undeployAgent(any(), eq(AGENT_A), isNull());
        verify(agentStore, never()).deleteAllPermanently(any());
    }

    @Test
    void cleanupEphemeralAgents_undeployOnlyPolicy_marksTheDeploymentRecordsUndeployed() throws Exception {
        // A record left saying deployed is redeployed by the next deployment sweep,
        // which deploys what is recorded and no longer served.
        var ops = ops();
        stubOrigin(AGENT_A, "gc-1");
        when(deploymentStore.readDeploymentInfos(DeploymentStatus.deployed)).thenReturn(List.of(record(AGENT_A, 1, Environment.production),
                record(AGENT_A, 2, Environment.production), record(AGENT_A, 1, Environment.test), record("other", 1, Environment.production)));

        ops.cleanupEphemeralAgents(gc(AGENT_A), configWithPolicy(LifecyclePolicy.UNDEPLOY_ONLY));

        verify(deploymentStore).setDeploymentInfo("production", AGENT_A, 1, DeploymentStatus.undeployed);
        verify(deploymentStore).setDeploymentInfo("production", AGENT_A, 2, DeploymentStatus.undeployed);
        verify(deploymentStore, never()).setDeploymentInfo(eq("test"), any(), any(), any());
        verify(deploymentStore, never()).setDeploymentInfo(any(), eq("other"), any(), any());
    }

    @Test
    void cleanupEphemeralAgents_flipsTheRecordsBeforeLeavingTheRegistry() throws Exception {
        // The sweep deploys what is recorded deployed and not served: a sweep between a
        // registry drop and the record write would deploy the agent again.
        var ops = ops();
        stubOrigin(AGENT_A, "gc-1");
        when(deploymentStore.readDeploymentInfos(DeploymentStatus.deployed)).thenReturn(List.of(record(AGENT_A, 1, Environment.production)));

        ops.cleanupEphemeralAgents(gc(AGENT_A), configWithPolicy(LifecyclePolicy.UNDEPLOY_ONLY));

        var order = inOrder(deploymentStore, agentFactory);
        order.verify(deploymentStore).setDeploymentInfo("production", AGENT_A, 1, DeploymentStatus.undeployed);
        order.verify(agentFactory).undeployAgent(Environment.production, AGENT_A, null);
    }

    @Test
    void cleanupEphemeralAgents_failedRegistryRemovalPutsTheRecordsBack() throws Exception {
        var ops = ops();
        when(deploymentStore.readDeploymentInfos(DeploymentStatus.deployed)).thenReturn(List.of(record(AGENT_A, 1, Environment.production)));
        doThrow(new IllegalStateException("boom")).when(agentFactory).undeployAgent(Environment.production, AGENT_A, null);
        // Deletion-eligible, so the never() below fails if cleanup carries on after the
        // throw.
        stubOrigin(AGENT_A, "gc-1");

        ops.cleanupEphemeralAgents(gc(AGENT_A), configWithPolicy(LifecyclePolicy.EPHEMERAL));

        verify(deploymentStore).setDeploymentInfo("production", AGENT_A, 1, DeploymentStatus.deployed);
        verify(agentStore, never()).deleteAllPermanently(any());
    }

    private static DeploymentInfo record(String agentId, int version, Environment environment) {
        var info = new DeploymentInfo();
        info.setAgentId(agentId);
        info.setAgentVersion(version);
        info.setEnvironment(environment);
        return info;
    }

    @Test
    void cleanupEphemeralAgents_agentDecidesPolicy_retainedAgentWithoutAFlagSkipped() throws Exception {
        // No retain flag on the agent (created before it existed): the list decides.
        var ops = ops();
        stubOrigin(AGENT_A, "gc-1");
        var gc = gc(AGENT_A);
        gc.getRetainedAgentIds().add(AGENT_A);

        ops.cleanupEphemeralAgents(gc, configWithPolicy(LifecyclePolicy.AGENT_DECIDES));

        verifyNoInteractions(agentFactory);
        verify(agentStore, never()).deleteAllPermanently(any());
    }

    @Test
    void cleanupEphemeralAgents_agentDecidesPolicy_nonRetainedAgentCleaned() throws Exception {
        var ops = ops();
        stubOrigin(AGENT_A, "gc-1");
        var gc = gc(AGENT_A); // not added to retainedAgentIds

        ops.cleanupEphemeralAgents(gc, configWithPolicy(LifecyclePolicy.AGENT_DECIDES));

        verify(agentFactory).undeployAgent(any(), eq(AGENT_A), isNull());
        verify(agentStore).deleteAllPermanently(AGENT_A);
    }

    @Test
    void cleanupEphemeralAgents_unmarkedAgent_undeployedButNeverDeleted() throws Exception {
        // Review #3: a created-list entry alone must not reach a permanent delete —
        // an agent without a dynamicOrigin may have been built by a person.
        var ops = ops();
        stubOrigin(AGENT_A, null);

        ops.cleanupEphemeralAgents(gc(AGENT_A), configWithPolicy(LifecyclePolicy.EPHEMERAL));

        verify(agentFactory).undeployAgent(any(), eq(AGENT_A), isNull());
        verify(agentStore, never()).deleteAllPermanently(any());
    }

    @Test
    void cleanupEphemeralAgents_agentFromAnotherDiscussion_leftAlone() throws Exception {
        var ops = ops();
        stubOrigin(AGENT_A, "some-other-discussion");

        ops.cleanupEphemeralAgents(gc(AGENT_A), configWithPolicy(LifecyclePolicy.EPHEMERAL));

        verifyNoInteractions(agentFactory);
        verify(agentStore, never()).deleteAllPermanently(any());
    }

    @Test
    void cleanupEphemeralAgents_unreadableAgent_leftUntouchedAndPending() throws Exception {
        var ops = ops();
        when(agentStore.getCurrentResourceId(AGENT_A)).thenThrow(new RuntimeException("store down"));

        int left = ops.cleanupEphemeralAgentsCountingPending(gc(AGENT_A), configWithPolicy(LifecyclePolicy.EPHEMERAL));

        assertEquals(1, left);
        verifyNoInteractions(agentFactory);
        verify(agentStore, never()).deleteAllPermanently(any());
    }

    @Test
    void cleanupEphemeralAgents_agentAlreadyGone_isDone() throws Exception {
        var ops = ops();
        when(agentStore.getCurrentResourceId(AGENT_A)).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));

        int left = ops.cleanupEphemeralAgentsCountingPending(gc(AGENT_A), configWithPolicy(LifecyclePolicy.EPHEMERAL));

        assertEquals(0, left);
        verify(agentStore, never()).deleteAllPermanently(any());
    }

    @Test
    void deleteGroupConversation_agentLeftForALaterCleanup_keepsTheDocumentSoTheDeleteCanBeRetried() throws Exception {
        var ops = ops();
        var gc = gc(AGENT_A);
        gc.setGroupId("group-1");
        gc.setState(GroupConversationState.COMPLETED);
        doReturn(gc).when(conversationStore).read("gc-1");
        stubGroup(LifecyclePolicy.EPHEMERAL);
        // The agent's guard cannot be had: degraded cluster coordination.
        ops.setLeaseManager(leases(false, new AtomicBoolean()));
        stubOrigin(AGENT_A, "gc-1");

        assertThrows(GroupDiscussionException.class, () -> ops.deleteGroupConversation("gc-1"));

        verify(conversationStore, never()).delete("gc-1");
        verify(sharedArtifactStore, never()).deleteByGroupConversationId("gc-1");
        verify(agentStore, never()).deleteAllPermanently(any());
    }

    @Test
    void deleteGroupConversation_retriedAfterTheAgentWasDeleted_deletesTheDocument() throws Exception {
        var ops = ops();
        var gc = gc(AGENT_A);
        gc.setGroupId("group-1");
        gc.setState(GroupConversationState.COMPLETED);
        doReturn(gc).when(conversationStore).read("gc-1");
        stubGroup(LifecyclePolicy.EPHEMERAL);
        // An earlier attempt deleted the agent; its id is still on the created list.
        when(agentStore.getCurrentResourceId(AGENT_A)).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));

        ops.deleteGroupConversation("gc-1");

        verify(conversationStore).delete("gc-1");
    }

    @Test
    void deleteGroupConversation_groupConfigurationUnreadable_keepsTheDocument() throws Exception {
        var ops = ops();
        var gc = gc(AGENT_A);
        gc.setGroupId("group-1");
        gc.setState(GroupConversationState.COMPLETED);
        doReturn(gc).when(conversationStore).read("gc-1");
        when(groupStore.getCurrentResourceId("group-1")).thenThrow(new RuntimeException("store down"));

        assertThrows(GroupDiscussionException.class, () -> ops.deleteGroupConversation("gc-1"));

        verify(conversationStore, never()).delete("gc-1");
    }

    @Test
    void deleteGroupConversation_groupConfigurationGone_deletesTheDocument() throws Exception {
        var ops = ops();
        var gc = gc(AGENT_A);
        gc.setGroupId("group-1");
        gc.setState(GroupConversationState.COMPLETED);
        doReturn(gc).when(conversationStore).read("gc-1");
        when(groupStore.getCurrentResourceId("group-1")).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));

        ops.deleteGroupConversation("gc-1");

        verify(conversationStore).delete("gc-1");
        verifyNoInteractions(agentFactory);
    }

    private void stubGroup(LifecyclePolicy policy) throws Exception {
        IResourceStore.IResourceId current = mock(IResourceStore.IResourceId.class);
        when(current.getVersion()).thenReturn(1);
        when(groupStore.getCurrentResourceId("group-1")).thenReturn(current);
        when(groupStore.read("group-1", 1)).thenReturn(configWithPolicy(policy));
    }

    @Test
    void cleanupEphemeralAgents_undeployThrows_swallowedAndLogged() throws Exception {
        var ops = ops();
        doThrow(new RuntimeException("undeploy failed")).when(agentFactory).undeployAgent(any(), eq(AGENT_A), isNull());

        assertDoesNotThrow(() -> ops.cleanupEphemeralAgents(gc(AGENT_A), configWithPolicy(LifecyclePolicy.EPHEMERAL)));
    }

    // =================================================================
    // I17 — artifact cascade on lifecycle ends
    // =================================================================

    @Test
    void deleteGroupConversation_cascadesToArtifacts_beforeTheDocumentGoes() throws Exception {
        var ops = ops();
        var gc = gc();
        gc.setState(GroupConversationState.COMPLETED);
        doReturn(gc).when(conversationStore).read("gc-1");

        ops.deleteGroupConversation("gc-1");

        var order = inOrder(sharedArtifactStore, conversationStore);
        order.verify(sharedArtifactStore).deleteByGroupConversationId("gc-1");
        order.verify(conversationStore).delete("gc-1");
    }

    @Test
    void deleteGroupConversation_deletesTheDiscussionsAttachmentBlobs_beforeTheDocumentGoes() throws Exception {
        var ops = ops();
        var gc = gc();
        gc.setState(GroupConversationState.COMPLETED);
        doReturn(gc).when(conversationStore).read("gc-1");
        when(attachmentStore.deleteByConversation("gc-1")).thenReturn(2L);

        ops.deleteGroupConversation("gc-1");

        // The blobs are owned by the group conversation id; once the document is gone
        // nothing points at them, so they must go first.
        var order = inOrder(attachmentStore, conversationStore);
        order.verify(attachmentStore).deleteByConversation("gc-1");
        order.verify(conversationStore).delete("gc-1");
    }

    @Test
    void deleteGroupConversation_blobDeleteFails_keepsTheDocumentSoTheDeleteCanBeRetried() throws Exception {
        var ops = ops();
        var gc = gc();
        gc.setState(GroupConversationState.COMPLETED);
        doReturn(gc).when(conversationStore).read("gc-1");
        when(attachmentStore.deleteByConversation("gc-1")).thenThrow(new RuntimeException("gridfs down"));

        assertThrows(IResourceStore.ResourceStoreException.class, () -> ops.deleteGroupConversation("gc-1"));
        verify(conversationStore, never()).delete("gc-1");
    }

    @Test
    void deleteGroupConversation_artifactCascadeFails_discussionIsStillDeleted() throws Exception {
        var ops = ops();
        var gc = gc();
        gc.setState(GroupConversationState.COMPLETED);
        doReturn(gc).when(conversationStore).read("gc-1");
        doThrow(new IResourceStore.ResourceStoreException("artifact store down"))
                .when(sharedArtifactStore).deleteByGroupConversationId("gc-1");

        assertDoesNotThrow(() -> ops.deleteGroupConversation("gc-1"),
                "a broken artifact store must not make discussions undeletable");
        verify(conversationStore).delete("gc-1");
    }

    @Test
    void closeGroupConversation_cascadesToArtifacts() throws Exception {
        var ops = ops();
        var gc = gc();
        gc.setState(GroupConversationState.COMPLETED);
        var closed = gc();
        closed.setState(GroupConversationState.CLOSED);
        // close re-reads after the CAS — the two-read stub is load-bearing.
        when(conversationStore.read("gc-1")).thenReturn(gc, closed);
        when(conversationStore.compareAndSetState("gc-1", GroupConversationState.COMPLETED, GroupConversationState.CLOSED))
                .thenReturn(true);

        ops.closeGroupConversation("gc-1");

        verify(sharedArtifactStore).deleteByGroupConversationId("gc-1");
    }

    // =================================================================
    // closeNestedGroupConversation — the automatic close of a nested child
    // =================================================================

    private static SharedArtifact artifact(String id, String groupConversationId, String name, long version) {
        var artifact = new SharedArtifact();
        artifact.setId(id);
        artifact.setGroupConversationId(groupConversationId);
        artifact.setOwnerUserId("user-1");
        artifact.setName(name);
        artifact.setType(SharedArtifact.ArtifactType.MARKDOWN);
        artifact.setContent("content of " + name);
        artifact.setVersion(version);
        artifact.setLastEditorAgentId("agent-b");
        return artifact;
    }

    private GroupConversation liveParent() {
        var parent = new GroupConversation();
        parent.setId("parent-1");
        parent.setUserId("user-1");
        return parent;
    }

    /** Stubs gc-1 as a COMPLETED child whose close CAS succeeds. */
    private void stubClosableChild() throws Exception {
        var child = gc();
        child.setState(GroupConversationState.COMPLETED);
        child.setDepth(1);
        var closed = gc();
        closed.setState(GroupConversationState.CLOSED);
        when(conversationStore.read("gc-1")).thenReturn(child, closed);
        when(conversationStore.compareAndSetState("gc-1", GroupConversationState.COMPLETED, GroupConversationState.CLOSED))
                .thenReturn(true);
    }

    /**
     * A child's artifacts are its answer as much as its synthesis is. The automatic
     * close used to delete them the moment the parent had read the answer; now each
     * is re-pointed at the parent, keeps its id, version and content, records where
     * it came from, and is announced to the parent.
     */
    @Test
    void closeNestedGroupConversation_carriesArtifactsToTheParent() throws Exception {
        var ops = ops();
        stubClosableChild();
        var parent = liveParent();
        when(sharedArtifactStore.listByGroupConversationId("gc-1"))
                .thenReturn(List.of(artifact("a1", "gc-1", "Plan", 3), artifact("a2", "gc-1", "Notes", 1)));
        when(sharedArtifactStore.listByGroupConversationId("parent-1")).thenReturn(List.of(artifact("p1", "parent-1", "Summary", 1)));

        ops.closeNestedGroupConversation("gc-1", parent, "Research Team");

        var moved = ArgumentCaptor.forClass(SharedArtifact.class);
        var expectedVersions = ArgumentCaptor.forClass(Long.class);
        verify(sharedArtifactStore, times(2)).updateIfVersion(moved.capture(), expectedVersions.capture());
        assertEquals(List.of("a1", "a2"), moved.getAllValues().stream().map(SharedArtifact::getId).toList());
        for (SharedArtifact artifact : moved.getAllValues()) {
            assertEquals("parent-1", artifact.getGroupConversationId(), "re-pointed at the parent");
            assertEquals("gc-1", artifact.getCarriedFromGroupConversationId(), "records the child it came from");
            assertTrue(artifact.carried());
        }
        assertEquals(List.of("Plan", "Notes"), moved.getAllValues().stream().map(SharedArtifact::getName).toList(),
                "a name the parent does not use is kept");
        assertEquals(4, moved.getAllValues().get(0).getVersion(),
                "the move takes the next version, so a member's write begun before the close (still holding the old one) fails its CAS");
        assertEquals(List.of(3L, 1L), expectedVersions.getAllValues(), "the CAS presents the version the child left");

        verify(sharedArtifactStore, never()).deleteByGroupConversationId("gc-1");
        verify(sharedArtifactStore, never()).delete("a1");
        verify(sharedArtifactStore, never()).delete("a2");
        // The rest of the close still happens.
        verify(conversationStore).compareAndSetState("gc-1", GroupConversationState.COMPLETED, GroupConversationState.CLOSED);

        var announced = parent.drainArtifactChanges();
        assertEquals(List.of("a1", "a2"), announced.stream().map(GroupConversation.ArtifactChange::artifactId).toList());
        assertTrue(announced.stream().allMatch(GroupConversation.ArtifactChange::created),
                "to the parent's listeners a carried artifact is a new one");
    }

    /**
     * Artifact names are unique per discussion, case-insensitive, and the tools
     * resolve by name — a carried artifact whose name the parent already uses would
     * shadow, or be shadowed by, the parent's own. It takes the GROUP member's name
     * as a suffix, and a second one a counter.
     */
    @Test
    void closeNestedGroupConversation_renamesACarriedArtifactWhoseNameTheParentUses() throws Exception {
        var ops = ops();
        stubClosableChild();
        when(sharedArtifactStore.listByGroupConversationId("gc-1"))
                .thenReturn(List.of(artifact("a1", "gc-1", "Plan", 1), artifact("a2", "gc-1", "Draft", 1)));
        when(sharedArtifactStore.listByGroupConversationId("parent-1")).thenReturn(List.of(
                artifact("p1", "parent-1", "plan", 1), artifact("p2", "parent-1", "Draft", 1),
                artifact("p3", "parent-1", "Draft (Research Team)", 1)));

        ops.closeNestedGroupConversation("gc-1", liveParent(), "Research Team");

        var moved = ArgumentCaptor.forClass(SharedArtifact.class);
        verify(sharedArtifactStore, times(2)).updateIfVersion(moved.capture(), anyLong());
        assertEquals(List.of("Plan (Research Team)", "Draft (Research Team 2)"),
                moved.getAllValues().stream().map(SharedArtifact::getName).toList());
    }

    @Test
    void carriedArtifactName_comparesNamesTheWayArtifactToolsResolveThem() {
        Set<String> taken = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        taken.add("I");

        String renamed = GroupLifecycleOps.carriedArtifactName("\u0131", "Team", taken);

        assertEquals("\u0131 (Team)", renamed, "equalsIgnoreCase treats a dotless i as the parent's I");
        assertEquals("\u0131 (Team)", GroupLifecycleOps.carriedArtifactName("\u0131", "Team", Set.of("I")),
                "any set of taken names is compared that way");
    }

    @Test
    void carriedArtifactName_staysWithinTheNameLimit() {
        String longName = "n".repeat(SharedArtifact.MAX_NAME_LENGTH);

        String renamed = GroupLifecycleOps.carriedArtifactName(longName, "Research Team", Set.of(longName));

        assertEquals(SharedArtifact.MAX_NAME_LENGTH, renamed.length(), renamed);
        assertTrue(renamed.endsWith(" (Research Team)"), renamed);
        assertEquals("Plan", GroupLifecycleOps.carriedArtifactName(" Plan ", "Research Team", Set.of()));
    }

    /**
     * A move that fails leaves that artifact on the closed child, where it stays
     * readable; the others still move, nothing is deleted, and the parent's turn is
     * not failed.
     */
    @Test
    void closeNestedGroupConversation_anArtifactThatFailsToMoveStaysOnTheChild() throws Exception {
        var ops = ops();
        stubClosableChild();
        var parent = liveParent();
        when(sharedArtifactStore.listByGroupConversationId("gc-1"))
                .thenReturn(List.of(artifact("a1", "gc-1", "Plan", 2), artifact("a2", "gc-1", "Notes", 1)));
        when(sharedArtifactStore.listByGroupConversationId("parent-1")).thenReturn(List.of());
        doThrow(new IResourceStore.ResourceStoreException("store hiccup"))
                .when(sharedArtifactStore).updateIfVersion(argThat(a -> a != null && "a1".equals(a.getId())), anyLong());

        assertDoesNotThrow(() -> ops.closeNestedGroupConversation("gc-1", parent, "Research Team"));

        verify(sharedArtifactStore).updateIfVersion(argThat(a -> a != null && "a2".equals(a.getId())), eq(1L));
        verify(sharedArtifactStore, never()).deleteByGroupConversationId("gc-1");
        verify(sharedArtifactStore, never()).delete("a1");
        assertEquals(List.of("a2"), parent.drainArtifactChanges().stream().map(GroupConversation.ArtifactChange::artifactId).toList(),
                "only what moved is announced");
    }

    /**
     * A child that cannot be closed keeps its artifacts: nothing is listed or
     * moved.
     */
    @Test
    void closeNestedGroupConversation_refusedCloseMovesNothing() throws Exception {
        var ops = ops();
        var child = gc();
        child.setState(GroupConversationState.IN_PROGRESS);
        when(conversationStore.read("gc-1")).thenReturn(child);

        assertThrows(IGroupConversationService.GroupDiscussionException.class,
                () -> ops.closeNestedGroupConversation("gc-1", liveParent(), "Research Team"));

        verify(sharedArtifactStore, never()).listByGroupConversationId("gc-1");
        verify(sharedArtifactStore, never()).updateIfVersion(any(), anyLong());
        verify(sharedArtifactStore, never()).deleteByGroupConversationId("gc-1");
    }

    /**
     * The parent's listing is read and counted whole, so carrying stops once it
     * holds {@code MAX_ARTIFACTS_LIMIT}; what does not fit stays on the child.
     */
    @Test
    void closeNestedGroupConversation_carriesNothingIntoAFullParent() throws Exception {
        var ops = ops();
        stubClosableChild();
        List<SharedArtifact> full = new ArrayList<>();
        for (int i = 0; i < AgentGroupConfiguration.ArtifactConfig.MAX_ARTIFACTS_LIMIT; i++) {
            full.add(artifact("p" + i, "parent-1", "existing " + i, 1));
        }
        when(sharedArtifactStore.listByGroupConversationId("gc-1")).thenReturn(List.of(artifact("a1", "gc-1", "Plan", 1)));
        when(sharedArtifactStore.listByGroupConversationId("parent-1")).thenReturn(full);

        assertDoesNotThrow(() -> ops.closeNestedGroupConversation("gc-1", liveParent(), "Research Team"));

        verify(sharedArtifactStore, never()).updateIfVersion(any(), anyLong());
        verify(sharedArtifactStore, never()).deleteByGroupConversationId("gc-1");
    }

    /**
     * A parent whose document is gone (deleted while its child ran) is not a place
     * to carry to: the move would re-create artifacts keyed to a deleted
     * conversation that no later delete reaches. They stay on the closed child.
     */
    @Test
    void closeNestedGroupConversation_carriesNothingIntoAParentThatIsGone() throws Exception {
        var ops = ops();
        stubClosableChild();
        when(sharedArtifactStore.listByGroupConversationId("gc-1")).thenReturn(List.of(artifact("a1", "gc-1", "Plan", 1)));
        when(conversationStore.read("parent-1")).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));

        assertDoesNotThrow(() -> ops.closeNestedGroupConversation("gc-1", liveParent(), "Research Team"));

        verify(sharedArtifactStore, never()).updateIfVersion(any(), anyLong());
    }

    /**
     * A human rejection is terminal in its own right ({@code REJECTED}, added so
     * the Manager stops rendering a recorded decision as a red "Failed"), and an
     * operator has to be able to close it for exactly the reason a {@code FAILED}
     * one is closeable: close ends the member conversations and reclaims the
     * ephemeral agents. Leaving it out of the CAS chain would have made every
     * rejected discussion permanently uncloseable.
     */
    @Test
    void closeGroupConversation_acceptsARejectedDiscussion() throws Exception {
        var ops = ops();
        var gc = gc();
        gc.setState(GroupConversationState.REJECTED);
        var closed = gc();
        closed.setState(GroupConversationState.CLOSED);
        when(conversationStore.read("gc-1")).thenReturn(gc, closed);
        // Only the REJECTED -> CLOSED CAS succeeds; the others are tried and miss.
        when(conversationStore.compareAndSetState(eq("gc-1"), any(), eq(GroupConversationState.CLOSED)))
                .thenReturn(false);
        when(conversationStore.compareAndSetState("gc-1", GroupConversationState.REJECTED, GroupConversationState.CLOSED))
                .thenReturn(true);

        assertDoesNotThrow(() -> ops.closeGroupConversation("gc-1"));

        verify(conversationStore).compareAndSetState("gc-1", GroupConversationState.REJECTED, GroupConversationState.CLOSED);
        verify(sharedArtifactStore).deleteByGroupConversationId("gc-1");
    }

    /**
     * The message has to name the states the chain actually tries. It used to be a
     * hand-written sentence beside three hand-written {@code if} blocks, which is
     * how a state gets added to one and left out of the other.
     * <p>
     * Asserted against a LITERAL list, not against {@code CLOSEABLE_STATES}.
     * Iterating the same constant the message is built from passes for any contents
     * -- it pins the {@code .formatted(...)} wiring and nothing else. Pinning the
     * contents is the point: dropping a state from the chain has to fail here, and
     * the literal is what notices.
     */
    @Test
    void closeGroupConversation_refusalNamesEveryCloseableState() {
        var ops = ops();
        var gc = gc();
        gc.setState(GroupConversationState.IN_PROGRESS);
        try {
            when(conversationStore.read("gc-1")).thenReturn(gc);
        } catch (Exception e) {
            throw new AssertionError(e);
        }

        var thrown = assertThrows(Exception.class, () -> ops.closeGroupConversation("gc-1"));

        assertEquals(
                List.of(GroupConversationState.COMPLETED, GroupConversationState.FAILED,
                        GroupConversationState.REJECTED, GroupConversationState.CANCELLED),
                GroupLifecycleOps.CLOSEABLE_STATES,
                "a terminal state that can be closed must be in the chain, in this order");
        for (var state : List.of("COMPLETED", "FAILED", "REJECTED", "CANCELLED")) {
            assertTrue(thrown.getMessage().contains(state),
                    "the refusal must name " + state + ", which the CAS chain tries: " + thrown.getMessage());
        }
    }

    // =================================================================
    // failConversation
    // =================================================================

    @Test
    void failConversation_nonTerminalPersistedState_updatesToFailed() throws Exception {
        var ops = ops();
        var gc = gc();
        gc.setState(GroupConversationState.IN_PROGRESS);
        var persisted = gc();
        persisted.setState(GroupConversationState.IN_PROGRESS);
        doReturn(persisted).when(conversationStore).read("gc-1");

        ops.failConversation(gc);

        assertEquals(GroupConversationState.FAILED, gc.getState());
        verify(conversationStore).updateIfState(gc, GroupConversationState.IN_PROGRESS);
    }

    @Test
    void failConversation_alreadyTerminalPersistedState_alignsInsteadOfOverwriting() throws Exception {
        var ops = ops();
        var gc = gc();
        gc.setState(GroupConversationState.IN_PROGRESS);
        var persisted = gc();
        persisted.setState(GroupConversationState.COMPLETED);
        doReturn(persisted).when(conversationStore).read("gc-1");

        ops.failConversation(gc);

        // Must align with the already-terminal persisted state, not overwrite it with
        // FAILED.
        assertEquals(GroupConversationState.COMPLETED, gc.getState());
        verify(conversationStore, never()).updateIfState(any(), any());
    }

    @Test
    void failConversation_aRoundFailsAfterAnEarlierAnswer_staysCompletedAndContinuable() throws Exception {
        var ops = ops();
        var gc = gc();
        gc.setState(GroupConversationState.IN_PROGRESS);
        gc.setRound(2);
        gc.setAnsweredRounds(1);
        var persisted = gc();
        persisted.setState(GroupConversationState.IN_PROGRESS);
        doReturn(persisted).when(conversationStore).read("gc-1");

        ops.failConversation(gc);

        assertEquals(GroupConversationState.COMPLETED, gc.getState(), "round 1 answered: the discussion stays continuable");
        assertEquals(GroupConversation.DiscussionOutcome.FAILED, gc.getOutcome(), "the outcome still describes the failed round");
        verify(conversationStore).updateIfState(gc, GroupConversationState.IN_PROGRESS);
    }

    @Test
    void failConversation_alreadyTerminal_restoresTheOutcomeWithTheState() throws Exception {
        var ops = ops();
        var gc = gc();
        gc.setState(GroupConversationState.IN_PROGRESS);
        var persisted = gc();
        persisted.setState(GroupConversationState.CANCELLED);
        doReturn(persisted).when(conversationStore).read("gc-1");

        ops.failConversation(gc);

        assertEquals(GroupConversationState.CANCELLED, gc.getState());
        assertNull(gc.getOutcome(), "no FAILED outcome next to a CANCELLED state the persisted record never got");
        assertNull(gc.getOutcomeReason());
    }

    private static double unanswered(SimpleMeterRegistry registry) {
        return registry.find(DiscussionOutcomes.METER_UNANSWERED).counters().stream().mapToDouble(c -> c.count()).sum();
    }

    /** What failConversation adds to the unanswered meter. */
    private double unansweredAfterFailing(GroupConversationState persistedState, Exception writeFailure) throws Exception {
        var registry = new SimpleMeterRegistry();
        Metrics.addRegistry(registry);
        try {
            var ops = ops();
            var gc = gc();
            gc.setState(GroupConversationState.IN_PROGRESS);
            var persisted = gc();
            persisted.setState(persistedState);
            doReturn(persisted).when(conversationStore).read("gc-1");
            if (writeFailure != null) {
                doThrow(writeFailure).when(conversationStore).updateIfState(any(), any());
            }
            ops.failConversation(gc);
            return unanswered(registry);
        } finally {
            Metrics.removeRegistry(registry);
        }
    }

    @Test
    void failConversation_countsTheFailedRoundAsUnanswered_onceTheWriteCommits() throws Exception {
        assertEquals(1.0, unansweredAfterFailing(GroupConversationState.IN_PROGRESS, null));
    }

    @Test
    void failConversation_aCancelAlreadyStored_isNotAnUnansweredRound() throws Exception {
        assertEquals(0.0, unansweredAfterFailing(GroupConversationState.CANCELLED, null));
    }

    @Test
    void failConversation_aLostConditionalWrite_isNotAnUnansweredRound() throws Exception {
        assertEquals(0.0, unansweredAfterFailing(GroupConversationState.IN_PROGRESS, new IResourceStore.ResourceModifiedException("lost")));
        assertEquals(0.0, unansweredAfterFailing(GroupConversationState.IN_PROGRESS, new IResourceStore.ResourceStoreException("down")));
    }

    @Test
    void failConversation_storeReadThrows_fallsBackToInMemoryState() throws Exception {
        var ops = ops();
        var gc = gc();
        gc.setState(GroupConversationState.IN_PROGRESS);
        doThrow(new RuntimeException("store down")).when(conversationStore).read("gc-1");

        assertDoesNotThrow(() -> ops.failConversation(gc));
        verify(conversationStore).updateIfState(gc, GroupConversationState.IN_PROGRESS);
    }

    // =================================================================
    // A failed round that stays COMPLETED: its pause bookkeeping must not
    // reach the next round
    // =================================================================

    /**
     * The state a round 2 leaves behind when it paused at an approval gate after N
     * turns, was approved, and its resumed leg then failed: round 1 answered, the
     * run is IN_PROGRESS, and the pause's turn count and fingerprint are still set
     * (the resume preserves pausedTurnCount to seed the resumed leg's counter).
     */
    private GroupConversation resumedRoundThatFails() {
        var gc = completedGc();
        gc.setState(GroupConversationState.IN_PROGRESS);
        gc.setRound(2);
        gc.setAnsweredRounds(1);
        gc.setPausedTurnCount(17);
        gc.setHitlLastPauseFingerprint("phase-1|task-a,");
        return gc;
    }

    private IAgentGroupStore continueGroupStore;

    /**
     * Ops whose continueDiscussion reaches a mocked executeDiscussion, which
     * records the pausedTurnCount it was handed — the value its turn counter is
     * seeded from.
     */
    private GroupLifecycleOps continueOps(GroupConversation stored, AtomicInteger seededTurnCount,
                                          AtomicReference<String> seededFingerprint)
            throws Exception {
        return continueOps(stored, seededTurnCount, seededFingerprint, false);
    }

    private GroupLifecycleOps continueOps(GroupConversation stored, AtomicInteger seededTurnCount,
                                          AtomicReference<String> seededFingerprint, boolean withheld)
            throws Exception {
        conversationStore = mock(IGroupConversationStore.class);
        continueGroupStore = mock(IAgentGroupStore.class);
        var facade = Mockito.mock(GroupConversationService.class);
        when(facade.startsWithheld()).thenReturn(withheld);
        when(conversationStore.read("gc-1")).thenReturn(stored);
        when(conversationStore.compareAndSetState(eq("gc-1"), any(), any())).thenReturn(true);
        IResourceStore.IResourceId groupResource = mock(IResourceStore.IResourceId.class);
        when(groupResource.getVersion()).thenReturn(1);
        when(continueGroupStore.getCurrentResourceId("group-1")).thenReturn(groupResource);
        var config = new AgentGroupConfiguration();
        when(continueGroupStore.read("group-1", 1)).thenReturn(config);
        when(facade.resolvePhases(config)).thenReturn(List.of(new DiscussionPhase("Opinion", PhaseType.OPINION)));
        when(facade.executeDiscussion(any(), any(), any(), any(), any(), anyInt())).thenAnswer(inv -> {
            GroupConversation g = inv.getArgument(0);
            seededTurnCount.set(g.getPausedTurnCount());
            seededFingerprint.set(g.getHitlLastPauseFingerprint());
            return g;
        });
        return new GroupLifecycleOps(conversationStore, continueGroupStore, mock(IConversationService.class),
                mock(IAgentFactory.class), mock(IAgentStore.class), mock(IDeploymentStore.class),
                mock(ISharedArtifactStore.class), mock(IAttachmentStore.class), ConcurrentHashMap.newKeySet(),
                new ConcurrentHashMap<String, DiscussionControlToken>(), facade,
                new SimpleMeterRegistry().counter("test.followup"), new SimpleMeterRegistry().counter("test.continue"),
                new SimpleMeterRegistry().counter("test.close"), new SimpleMeterRegistry().counter("test.failure"));
    }

    @Test
    void failConversation_thatStaysCompleted_clearsThePauseBookkeepingOfTheFailedRound() throws Exception {
        var ops = ops();
        var gc = resumedRoundThatFails();
        var persisted = gc();
        persisted.setState(GroupConversationState.IN_PROGRESS);
        doReturn(persisted).when(conversationStore).read("gc-1");
        // What the conditional write receives, captured when it is made.
        var written = new AtomicReference<List<Object>>();
        doAnswer(inv -> {
            GroupConversation doc = inv.getArgument(0);
            written.set(Arrays.asList(doc.getState(), doc.getPausedTurnCount(), doc.getHitlLastPauseFingerprint()));
            return null;
        }).when(conversationStore).updateIfState(any(), eq(GroupConversationState.IN_PROGRESS));

        ops.failConversation(gc);

        assertEquals(Arrays.asList(GroupConversationState.COMPLETED, 0, null), written.get(),
                "a continuable COMPLETED discussion must not be stored with the failed round's turn count or fingerprint");
    }

    @Test
    void continueDiscussion_afterAPausedRoundFailedOnResume_startsTheNewRoundsTurnCounterAtZero() throws Exception {
        // Round 2 paused after 17 turns, was approved, and its resumed leg failed.
        var failedRound = resumedRoundThatFails();
        var ops = ops();
        var persisted = gc();
        persisted.setState(GroupConversationState.IN_PROGRESS);
        doReturn(persisted).when(conversationStore).read("gc-1");
        ops.failConversation(failedRound);
        assertEquals(GroupConversationState.COMPLETED, failedRound.getState(), "round 1 answered: continuable");

        // Round 3 continues the document exactly as failConversation left it.
        var seeded = new AtomicInteger(-1);
        var fingerprint = new AtomicReference<String>("unset");
        continueOps(failedRound, seeded, fingerprint).continueDiscussion("gc-1", "round three?", null);

        assertEquals(0, seeded.get(), "the new round's turn counter must start at zero, not at the failed round's count");
        assertNull(fingerprint.get(), "the new round's no-progress guard must start clean");
    }

    @Test
    void continueDiscussion_fromAWithheldTurn_marksTheDiscussionForGood() throws Exception {
        var stored = completedGc();
        var ops = continueOps(stored, new AtomicInteger(), new AtomicReference<String>());
        ops.continueDiscussion("gc-1", "round two?", null);
        assertFalse(stored.isCredentialsWithheld(), "an ordinary round is judged by the group");

        stored.setState(GroupConversationState.COMPLETED);
        continueOps(stored, new AtomicInteger(), new AtomicReference<String>(), true).continueDiscussion("gc-1", "round three?", null);
        assertTrue(stored.isCredentialsWithheld());

        stored.setState(GroupConversationState.COMPLETED);
        ops = continueOps(stored, new AtomicInteger(), new AtomicReference<String>());
        ops.continueDiscussion("gc-1", "round four?", null);
        assertTrue(stored.isCredentialsWithheld(), "a later round does not clear it: it reads what the withheld one said");
    }

    @Test
    void continueDiscussion_whoseReReadAfterTheCasFails_handsTheDiscussionBackAsCompleted() throws Exception {
        var stored = completedGc();
        var ops = continueOps(stored, new AtomicInteger(), new AtomicReference<String>());
        // First read (before the CAS) works, the re-read after it throws.
        when(conversationStore.read("gc-1")).thenReturn(stored).thenThrow(new IResourceStore.ResourceStoreException("store down"));

        assertThrows(IResourceStore.ResourceStoreException.class, () -> ops.continueDiscussion("gc-1", "round three?", null));

        verify(conversationStore).compareAndSetState("gc-1", GroupConversationState.IN_PROGRESS, GroupConversationState.COMPLETED);
    }

    @Test
    void continueDiscussion_ofADocumentFromANewerVersion_isRefusedBeforeTheClaim() throws Exception {
        var stored = completedGc();
        stored.setSchemaVersion(GroupConversation.CURRENT_SCHEMA_VERSION + 1);
        var ops = continueOps(stored, new AtomicInteger(), new AtomicReference<String>());
        when(conversationStore.read("gc-1")).thenReturn(stored);

        assertThrows(GroupDiscussionException.class, () -> ops.continueDiscussion("gc-1", "round three?", null));

        // Nothing was claimed, so there is nothing to hand back and nothing to strand.
        verify(conversationStore, never()).compareAndSetState(any(), any(), any());
    }

    @Test
    void discussionThatLostItsEmailGate_isNeitherContinuedNorFollowedUp() throws Exception {
        var stored = completedGc();
        stored.setSchemaVersion(GroupConversation.EMAIL_GATE_SCHEMA_VERSION);
        var continued = continueOps(stored, new AtomicInteger(), new AtomicReference<String>());
        when(conversationStore.read("gc-1")).thenReturn(stored);
        assertThrows(IGroupConversationService.GroupEmailGateLostException.class, () -> continued.continueDiscussion("gc-1", "round three?", null));
        // checked here: followUpOps replaces the store mock
        verify(conversationStore, never()).compareAndSetState(any(), any(), any());

        var followedUp = followUpOps(stored);
        assertThrows(IGroupConversationService.GroupEmailGateLostException.class, () -> followedUp.followUpWithMember("gc-1", AGENT_A, "one more?"));

        verify(conversationStore, never()).compareAndSetState(any(), any(), any());
    }

    @Test
    void continueDiscussion_ofADocumentStoredWithStalePauseState_resetsItBeforeTheRoundRuns() throws Exception {
        // A COMPLETED document written before failConversation cleared these.
        var stored = completedGc();
        stored.setRound(2);
        stored.setAnsweredRounds(1);
        stored.setPausedTurnCount(17);
        stored.setHitlLastPauseFingerprint("phase-1|task-a,");
        var seeded = new AtomicInteger(-1);
        var fingerprint = new AtomicReference<String>("unset");

        continueOps(stored, seeded, fingerprint).continueDiscussion("gc-1", "round three?", null);

        assertEquals(0, seeded.get(), "a COMPLETED discussion is never paused: its stored turn count belongs to an earlier round");
        assertNull(fingerprint.get());
    }

    @Test
    void constructedWithMockedCollaborators_doesNotThrow() {
        assertDoesNotThrow(this::ops);
    }

    // =================================================================
    // followUpWithMember — budget and bookkeeping like a phase turn
    // =================================================================

    private IConversationService followUpConversationService;
    private GroupConversationService followUpFacade;

    private GroupLifecycleOps followUpOps(GroupConversation stored) throws Exception {
        conversationStore = mock(IGroupConversationStore.class);
        followUpConversationService = mock(IConversationService.class);
        followUpFacade = Mockito.mock(GroupConversationService.class);
        when(conversationStore.read("gc-1")).thenReturn(stored);
        when(conversationStore.compareAndSetState(eq("gc-1"), any(), any())).thenReturn(true);
        when(followUpFacade.resolveAgentTimeoutSeconds(any())).thenReturn(5);
        when(followUpFacade.extractResponse(any())).thenReturn("the answer");
        when(followUpFacade.resolveEffectiveCostCeiling(any())).thenReturn(null); // unlimited unless a test says so
        return new GroupLifecycleOps(conversationStore, mock(IAgentGroupStore.class), followUpConversationService,
                mock(IAgentFactory.class), mock(IAgentStore.class), mock(IDeploymentStore.class),
                mock(ISharedArtifactStore.class), mock(IAttachmentStore.class), ConcurrentHashMap.newKeySet(),
                new ConcurrentHashMap<String, DiscussionControlToken>(), followUpFacade,
                new SimpleMeterRegistry().counter("test.followup"), new SimpleMeterRegistry().counter("test.continue"),
                new SimpleMeterRegistry().counter("test.close"), new SimpleMeterRegistry().counter("test.failure"));
    }

    private GroupConversation completedGc() {
        var gc = new GroupConversation();
        gc.setId("gc-1");
        gc.setGroupId("group-1");
        gc.setState(GroupConversationState.COMPLETED);
        gc.getMemberConversationIds().put(AGENT_A, "member-conv");
        gc.setMemberDisplayNames(Map.of(AGENT_A, "Agent A"));
        return gc;
    }

    @Test
    void followUp_ofADocumentFromANewerVersion_isRefusedBeforeTheMemberRuns() throws Exception {
        var gc = completedGc();
        gc.setSchemaVersion(GroupConversation.CURRENT_SCHEMA_VERSION + 1);
        var ops = followUpOps(gc);

        assertThrows(GroupDiscussionException.class, () -> ops.followUpWithMember("gc-1", AGENT_A, "one more?"));

        verify(followUpConversationService, never()).say(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any());
        // Refused before the claim: nothing to hand back, nothing to strand
        // IN_PROGRESS.
        verify(conversationStore, never()).compareAndSetState(any(), any(), any());
    }

    @Test
    void followUp_deliversPendingSharesWithTheirHopState_markedOnceProcessed() throws Exception {
        var gc = completedGc();
        var shared = AttachmentSelector.wholeFile("6560a1b2c3d4e5f6a7b8c911");
        GroupAttachmentBinder.addMemberShare(gc, shared, "a.pdf", "application/pdf", 1, "sharer-conv", 1, 1);
        var ops = followUpOps(gc);
        doAnswer(inv -> {
            List<AttachmentSelector> marks = inv.getArgument(3);
            marks.add(shared);
            return 1;
        }).when(followUpFacade).deliverMemberShares(eq(gc), eq("member-conv"), any(), any());
        var sent = new InputData[1];
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.READY);
        doAnswer(inv -> {
            sent[0] = inv.getArgument(6);
            inv.getArgument(8, IConversationService.ConversationResponseHandler.class).onComplete(snapshot);
            return null;
        }).when(followUpConversationService).say(any(), eq(AGENT_A), eq("member-conv"), any(), any(), any(), any(), anyBoolean(), any());

        ops.followUpWithMember("gc-1", AGENT_A, "one more?");

        assertEquals("1", sent[0].getContext().get("attachmentShareDepthMax").getValue());
        assertTrue(gc.getMemberShares().getFirst().deliveredTo().contains("member-conv"));
    }

    @Test
    void followUp_thatIsSkipped_recordsNoAnswerAndLeavesTheSharesOwed() throws Exception {
        var gc = completedGc();
        var shared = AttachmentSelector.wholeFile("6560a1b2c3d4e5f6a7b8c911");
        GroupAttachmentBinder.addMemberShare(gc, shared, "a.pdf", "application/pdf", 1, "sharer-conv", 1, 1);
        var ops = followUpOps(gc);
        doAnswer(inv -> {
            List<AttachmentSelector> marks = inv.getArgument(3);
            marks.add(shared);
            return 1;
        }).when(followUpFacade).deliverMemberShares(eq(gc), eq("member-conv"), any(), any());
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.IN_PROGRESS);
        doAnswer(inv -> {
            inv.getArgument(8, IConversationService.ConversationResponseHandler.class).onSkipped(snapshot);
            return null;
        }).when(followUpConversationService).say(any(), eq(AGENT_A), eq("member-conv"), any(), any(), any(), any(), anyBoolean(), any());

        assertThrows(GroupDiscussionException.class, () -> ops.followUpWithMember("gc-1", AGENT_A, "one more?"));

        assertFalse(gc.getMemberShares().getFirst().deliveredTo().contains("member-conv"));
        assertTrue(gc.getTranscript().isEmpty(), "neither the question nor an earlier turn's output is recorded");
        assertEquals(GroupConversationState.COMPLETED, gc.getState());
        verify(followUpFacade).chargeTeamBudget(gc);
    }

    @Test
    void followUp_onAHistoryMadeForTheStarterAlone_isAskedInAFreshConversation() throws Exception {
        var gc = completedGc();
        var ops = followUpOps(gc);
        when(followUpFacade.replaceFollowUpConversation(eq(gc), eq(AGENT_A), eq("Agent A"), eq("member-conv"), any(), any()))
                .thenReturn("fresh-conv");
        doThrow(new IConversationService.ConversationHistoryAudienceException("member-conv"))
                .when(followUpConversationService).say(any(), any(), eq("member-conv"), any(), any(), any(), any(), anyBoolean(), any());
        var sent = new InputData[1];
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.READY);
        doAnswer(inv -> {
            sent[0] = inv.getArgument(6);
            inv.getArgument(8, IConversationService.ConversationResponseHandler.class).onComplete(snapshot);
            return null;
        }).when(followUpConversationService).say(any(), eq(AGENT_A), eq("fresh-conv"), any(), any(), any(), any(), anyBoolean(), any());

        ops.followUpWithMember("gc-1", AGENT_A, "one more?");

        assertEquals(Set.of("gc-1"), sent[0].getHistoryAudience());
        assertEquals("the answer", gc.getTranscript().getLast().content());
    }

    /**
     * The start of the fresh conversation can call a model as well, so the group's
     * rule on the asking person's credentials holds for it too.
     */
    @Test
    void followUp_startsTheFreshConversationUnderTheGroupsCredentialRule() throws Exception {
        var gc = completedGc();
        var ops = followUpOps(gc);
        when(followUpFacade.releasesCallerTokensOutsideLeg(any())).thenReturn(false);
        var withheld = new AtomicReference<Boolean>();
        when(followUpFacade.replaceFollowUpConversation(any(), any(), any(), any(), any(), any())).thenAnswer(inv -> {
            withheld.set(CallerIdentityContext.isCredentialsWithheld());
            return "fresh-conv";
        });
        doThrow(new IConversationService.ConversationHistoryAudienceException("member-conv"))
                .when(followUpConversationService).say(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any());

        assertThrows(GroupDiscussionException.class, () -> ops.followUpWithMember("gc-1", AGENT_A, "one more?"));

        assertEquals(Boolean.TRUE, withheld.get());
    }

    /** The follow-up's turn on {@code conversationId} waits and is not run. */
    private void skippedInTheQueue(String conversationId, String errorCode) throws Exception {
        var skipped = new SimpleConversationMemorySnapshot();
        skipped.setConversationId(conversationId);
        skipped.setConversationState(ConversationState.READY);
        skipped.setError(new TurnError(errorCode, false, null, "not run"));
        doAnswer(inv -> {
            inv.getArgument(8, IConversationService.ConversationResponseHandler.class).onSkipped(skipped);
            return null;
        }).when(followUpConversationService).say(any(), any(), eq(conversationId), any(), any(), any(), any(), anyBoolean(), any());
    }

    /**
     * Somebody joins while the question waits in the queue: as when it is refused
     * at once.
     */
    @Test
    void followUp_refusedWhileQueued_isAskedInAFreshConversationUnderTheSameCredentialRule() throws Exception {
        var gc = completedGc();
        var ops = followUpOps(gc);
        when(followUpFacade.releasesCallerTokensOutsideLeg(any())).thenReturn(false);
        var withheld = new AtomicReference<Boolean>();
        when(followUpFacade.replaceFollowUpConversation(eq(gc), eq(AGENT_A), eq("Agent A"), eq("member-conv"), any(), any()))
                .thenAnswer(inv -> {
                    withheld.set(CallerIdentityContext.isCredentialsWithheld());
                    return "fresh-conv";
                });
        skippedInTheQueue("member-conv", TurnError.HISTORY_NOT_FOR_AUDIENCE);
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.READY);
        doAnswer(inv -> {
            inv.getArgument(8, IConversationService.ConversationResponseHandler.class).onComplete(snapshot);
            return null;
        }).when(followUpConversationService).say(any(), eq(AGENT_A), eq("fresh-conv"), any(), any(), any(), any(), anyBoolean(), any());

        ops.followUpWithMember("gc-1", AGENT_A, "one more?");

        assertEquals("the answer", gc.getTranscript().getLast().content());
        assertEquals(Boolean.TRUE, withheld.get());
    }

    /** Refused at once and in the queue count together. */
    @Test
    void followUp_refusedEveryTime_failsAfterTwoFreshConversationsAndSaysWhy() throws Exception {
        var gc = completedGc();
        var ops = followUpOps(gc);
        when(followUpFacade.replaceFollowUpConversation(any(), any(), any(), any(), any(), any())).thenReturn("fresh-1", "fresh-2", "fresh-3");
        doThrow(new IConversationService.ConversationHistoryAudienceException("member-conv"))
                .when(followUpConversationService).say(any(), any(), eq("member-conv"), any(), any(), any(), any(), anyBoolean(), any());
        skippedInTheQueue("fresh-1", TurnError.HISTORY_NOT_FOR_AUDIENCE);
        skippedInTheQueue("fresh-2", TurnError.HISTORY_NOT_FOR_AUDIENCE);

        var failure = assertThrows(GroupDiscussionException.class, () -> ops.followUpWithMember("gc-1", AGENT_A, "one more?"));

        assertTrue(failure.getMessage().contains("may not read"), failure.getMessage());
        verify(followUpFacade, times(MemberTurnExecutor.MAX_REFUSED_HISTORIES)).replaceFollowUpConversation(any(), any(), any(), any(), any(),
                any());
    }

    @Test
    void followUp_refusedWhileQueued_startsNothingForADiscussionThatIsGone() throws Exception {
        var gc = completedGc();
        var ops = followUpOps(gc);
        when(followUpFacade.discussionEnded("gc-1")).thenReturn(true);
        skippedInTheQueue("member-conv", TurnError.HISTORY_NOT_FOR_AUDIENCE);

        assertThrows(GroupDiscussionException.class, () -> ops.followUpWithMember("gc-1", AGENT_A, "one more?"));

        verify(followUpFacade, never()).replaceFollowUpConversation(any(), any(), any(), any(), any(), any());
    }

    @Test
    void followUp_skippedForAnotherReason_keepsItsConversationAndMessage() throws Exception {
        var gc = completedGc();
        var ops = followUpOps(gc);
        skippedInTheQueue("member-conv", "something_else");

        var failure = assertThrows(GroupDiscussionException.class, () -> ops.followUpWithMember("gc-1", AGENT_A, "one more?"));

        assertTrue(failure.getMessage().contains("busy or paused"), failure.getMessage());
        verify(followUpFacade, never()).replaceFollowUpConversation(any(), any(), any(), any(), any(), any());
    }

    /** The timeout stops the attempt that is running, not the refused one. */
    @Test
    void followUp_timingOutInTheFreshConversation_stopsThatOne() throws Exception {
        var gc = completedGc();
        var ops = followUpOps(gc);
        when(followUpFacade.resolveAgentTimeoutSeconds(any())).thenReturn(1);
        when(followUpFacade.replaceFollowUpConversation(any(), any(), any(), any(), any(), any())).thenReturn("fresh-conv");
        skippedInTheQueue("member-conv", TurnError.HISTORY_NOT_FOR_AUDIENCE);

        assertThrows(IGroupConversationService.GroupTimeoutException.class, () -> ops.followUpWithMember("gc-1", AGENT_A, "one more?"));

        verify(followUpConversationService).cancelConversation("fresh-conv", ControlSignal.CANCEL_GRACEFUL, "system:group");
        verify(followUpConversationService, never()).cancelConversation(eq("member-conv"), any(), any());
    }

    /** A conversation a member no longer uses is not somebody to ask. */
    @Test
    void followUp_toAReplacedConversation_isAnUnknownMember() throws Exception {
        var gc = completedGc();
        gc.getMemberConversationIds().put(AGENT_A + ":old-conv", "old-conv");
        var ops = followUpOps(gc);

        assertThrows(IGroupConversationService.GroupMemberNotFoundException.class,
                () -> ops.followUpWithMember("gc-1", AGENT_A + ":old-conv", "one more?"));

        verify(followUpConversationService, never()).say(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any());
    }

    @Test
    void followUp_pastTheCostCeiling_isRefusedBeforeTheMemberRuns() throws Exception {
        var gc = completedGc();
        gc.setTotalCost(2.0);
        var ops = followUpOps(gc);
        when(followUpFacade.resolveEffectiveCostCeiling(any())).thenReturn(1.0);

        assertThrows(IGroupConversationService.GroupCostCeilingExceededException.class,
                () -> ops.followUpWithMember("gc-1", AGENT_A, "one more?"));

        verify(followUpConversationService, never()).say(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any());
    }

    @Test
    void followUp_thatTimesOut_stopsTheMembersTurn() throws Exception {
        var gc = completedGc();
        var ops = followUpOps(gc);
        when(followUpFacade.resolveAgentTimeoutSeconds(any())).thenReturn(1);
        // The member's turn never answers within the follow-up's timeout.

        assertThrows(IGroupConversationService.GroupTimeoutException.class, () -> ops.followUpWithMember("gc-1", AGENT_A, "one more?"));

        // Left running, its later spend and the agents it creates would land on a copy
        // of the discussion that is never stored again.
        verify(followUpConversationService).cancelConversation("member-conv", ControlSignal.CANCEL_GRACEFUL, "system:group");
    }

    @Test
    void followUp_thatTimesOut_keepsTheSpendOfTheTurnItStopped() throws Exception {
        var gc = completedGc();
        var ops = followUpOps(gc);
        when(followUpFacade.resolveAgentTimeoutSeconds(any())).thenReturn(1);
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationId("member-conv");
        snapshot.setConversationState(ConversationState.READY);
        snapshot.setConversationCost(0.4);
        var handler = new AtomicReference<IConversationService.ConversationResponseHandler>();
        doAnswer(inv -> {
            handler.set(inv.getArgument(8, IConversationService.ConversationResponseHandler.class));
            return null;
        }).when(followUpConversationService).say(any(), eq(AGENT_A), eq("member-conv"), any(), any(), any(), any(), anyBoolean(), any());
        // The stop lets the running turn finish: its callback runs while the follow-up
        // waits for it.
        doAnswer(inv -> {
            handler.get().onComplete(snapshot);
            return null;
        }).when(followUpConversationService).cancelConversation("member-conv", ControlSignal.CANCEL_GRACEFUL, "system:group");
        var written = new AtomicReference<Double>();
        doAnswer(inv -> {
            written.set(inv.<GroupConversation>getArgument(0).getTotalCost());
            return null;
        }).when(conversationStore).updateIfState(any(), eq(GroupConversationState.IN_PROGRESS));

        assertThrows(IGroupConversationService.GroupTimeoutException.class, () -> ops.followUpWithMember("gc-1", AGENT_A, "one more?"));

        assertEquals(0.4, written.get(), "the late turn's spend reaches the stored discussion, which its ceiling reads");
    }

    @Test
    void followUp_thatFails_keepsTheSpendAndCreatedAgents_butNotTheQuestion() throws Exception {
        var gc = completedGc();
        var ops = followUpOps(gc);
        int transcriptBefore = gc.getTranscript().size();
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationId("member-conv");
        snapshot.setConversationState(ConversationState.ERROR);
        snapshot.setConversationCost(0.25);
        var step = new SimpleConversationStep();
        step.getConversationStep().add(new ConversationStepData(MemoryKeys.DYNAMIC_CREATED_AGENT_IDS,
                new CopyOnWriteArrayList<>(List.of("sub-1")), null, null));
        snapshot.getConversationSteps().add(step);
        when(followUpFacade.extractResponse(any())).thenReturn(null);
        doAnswer(inv -> {
            inv.getArgument(8, IConversationService.ConversationResponseHandler.class).onComplete(snapshot);
            return null;
        }).when(followUpConversationService).say(any(), eq(AGENT_A), eq("member-conv"), any(), any(), any(), any(),
                anyBoolean(), any());
        // What the conditional write receives, captured when it is made: the document
        // is mutable, so reading it after the call returns proves nothing about it.
        var written = new AtomicReference<List<Object>>();
        doAnswer(inv -> {
            GroupConversation doc = inv.getArgument(0);
            written.set(List.of(doc.getTotalCost(), List.copyOf(doc.getCreatedAgentIds()), doc.getTranscript().size(), doc.getState()));
            return null;
        }).when(conversationStore).updateIfState(any(), eq(GroupConversationState.IN_PROGRESS));

        assertThrows(IGroupConversationService.GroupExecutionException.class, () -> ops.followUpWithMember("gc-1", AGENT_A, "one more?"));

        // The failed turn cost money and created an agent: both are written
        // (conditionally, on the run state) so later ceilings and cleanup see them —
        // but no answer and no question are recorded.
        verify(conversationStore).updateIfState(gc, GroupConversationState.IN_PROGRESS);
        assertEquals(List.of(0.25, List.of("sub-1"), transcriptBefore, GroupConversationState.COMPLETED), written.get());
    }

    @Test
    void followUp_harvestsCostAndPropagatesCreatedAgents() throws Exception {
        var gc = completedGc();
        var ops = followUpOps(gc);
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationId("member-conv");
        snapshot.setConversationState(ConversationState.READY);
        snapshot.setConversationCost(0.25);
        var step = new SimpleConversationStep();
        step.getConversationStep().add(new ConversationStepData(MemoryKeys.DYNAMIC_CREATED_AGENT_IDS,
                new CopyOnWriteArrayList<>(List.of("sub-1")), null, null));
        snapshot.getConversationSteps().add(step);
        doAnswer(inv -> {
            inv.getArgument(8, IConversationService.ConversationResponseHandler.class).onComplete(snapshot);
            return null;
        }).when(followUpConversationService).say(any(), eq(AGENT_A), eq("member-conv"), any(), any(), any(), any(),
                anyBoolean(), any());

        ops.followUpWithMember("gc-1", AGENT_A, "one more?");

        assertEquals(0.25, gc.getMemberCosts().get(AGENT_A));
        assertEquals(0.25, gc.getTotalCost());
        assertEquals(List.of("sub-1"), List.copyOf(gc.getCreatedAgentIds()),
                "a sub-agent created in a follow-up must be in the cleanup registry");
        verify(followUpFacade).chargeTeamBudget(gc); // F6: the follow-up's spend goes to the team
    }

    @Test
    void followUp_chargesTheHarvestedCostToTheTeamRightAway() throws Exception {
        var gc = completedGc();
        var ops = followUpOps(gc);
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationId("member-conv");
        snapshot.setConversationState(ConversationState.READY);
        snapshot.setConversationCost(0.4);
        doAnswer(inv -> {
            inv.getArgument(8, IConversationService.ConversationResponseHandler.class).onComplete(snapshot);
            return null;
        }).when(followUpConversationService).say(any(), eq(AGENT_A), eq("member-conv"), any(), any(), any(), any(),
                anyBoolean(), any());
        var totalAtCharge = new AtomicReference<Double>();
        doAnswer(inv -> {
            totalAtCharge.set(inv.getArgument(0, GroupConversation.class).getTotalCost());
            return null;
        }).when(followUpFacade).chargeTeamBudget(any());

        ops.followUpWithMember("gc-1", AGENT_A, "one more?");

        // A follow-up starts no leg, so without this charge its spend reached the
        // team only if the discussion was ever continued.
        verify(followUpFacade).chargeTeamBudget(gc);
        assertEquals(0.4, totalAtCharge.get(), 1e-12, "charged after the turn's cost was harvested");
    }
}
