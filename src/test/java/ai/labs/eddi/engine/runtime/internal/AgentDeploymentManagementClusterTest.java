/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime.internal;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.deployment.model.DeploymentInfo;
import ai.labs.eddi.configs.deployment.model.ReadableDeploymentInfos;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.migration.ChannelConnectorMigration;
import ai.labs.eddi.configs.migration.IMigrationManager;
import ai.labs.eddi.engine.org.OrgContext;
import ai.labs.eddi.engine.org.OrgId;
import ai.labs.eddi.configs.migration.V6QuteMigration;
import ai.labs.eddi.configs.migration.V6RenameMigration;
import ai.labs.eddi.configs.migration.WorkspaceAccessIndexMigration;
import ai.labs.eddi.configs.rules.IRuleSetStore;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.configs.deployment.mongo.DeploymentStore;
import ai.labs.eddi.engine.cluster.ClusterConfig;
import ai.labs.eddi.engine.cluster.events.ClusterEvent;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.engine.runtime.IAgent;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.runtime.IRuntime;
import ai.labs.eddi.engine.runtime.internal.readiness.IAgentsReadiness;
import ai.labs.eddi.engine.runtime.service.ServiceException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Cluster mode, round robin: the first request after a deploy on node A often
 * reaches node B before B's sweep has deployed the agent, and B answered 404. B
 * now deploys on demand, bounded, when the store says the agent is deployed.
 */
@DisplayName("AgentDeploymentManagement — on-demand deployment in cluster mode")
class AgentDeploymentManagementClusterTest {

    private IDeploymentStore deploymentStore;
    private IAgentFactory agentFactory;
    private AgentDeploymentManagement management;
    private V6RenameMigration v6RenameMigration;
    /** Runs what is submitted on the calling thread, unless a test re-stubs it. */
    private ExecutorService executor;

    @BeforeEach
    void setUp() throws Exception {
        deploymentStore = mock(IDeploymentStore.class);
        agentFactory = mock(IAgentFactory.class);
        IRuntime runtime = mock(IRuntime.class);
        executor = mock(ExecutorService.class);
        when(executor.submit(any(Runnable.class))).thenAnswer(inv -> {
            ((Runnable) inv.getArgument(0)).run();
            return null;
        });
        when(runtime.getExecutorService()).thenReturn(executor);
        when(runtime.getScheduledExecutorService()).thenReturn(mock(ScheduledExecutorService.class));
        v6RenameMigration = mock(V6RenameMigration.class);
        management = new AgentDeploymentManagement(deploymentStore, agentFactory, mock(IAgentStore.class), mock(IAgentsReadiness.class),
                mock(IConversationMemoryStore.class), mock(IDocumentDescriptorStore.class), mock(IMigrationManager.class),
                v6RenameMigration, mock(V6QuteMigration.class), mock(ChannelConnectorMigration.class),
                mock(WorkspaceAccessIndexMigration.class), runtime, mock(IWorkflowStore.class), mock(IRuleSetStore.class), 30);
        IAgent ready = mock(IAgent.class);
        when(ready.getDeploymentStatus()).thenReturn(Deployment.Status.READY);
        when(agentFactory.getAgent(any(), any(), any())).thenReturn(ready);
    }

    private void clustered(boolean nats) {
        ClusterConfig config = mock(ClusterConfig.class);
        when(config.isNats()).thenReturn(nats);
        management.clusterConfig = config;
    }

    private static DeploymentInfo deployed(String agentId) {
        var info = new DeploymentInfo();
        info.setEnvironment(Environment.production);
        info.setAgentId(agentId);
        info.setAgentVersion(1);
        info.setDeploymentStatus(DeploymentInfo.DeploymentStatus.deployed);
        return info;
    }

    @Test
    @DisplayName("an agent deployed on another node is deployed here and returned once ready")
    void deploysOnDemand() throws Exception {
        clustered(true);
        when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(deployed("agent1")));
        AtomicInteger lookups = new AtomicInteger();

        String found = management.awaitClusterDeployment(Environment.production, "agent1",
                () -> lookups.incrementAndGet() < 3 ? null : "agent1-ready", Duration.ofSeconds(5));

        assertEquals("agent1-ready", found);
        verify(agentFactory).deployAgent(Environment.production, "agent1", 1, null);
        assertTrue(lookups.get() >= 3);
    }

    @Test
    @DisplayName("an agent deployed nowhere answers at once, without deploying anything")
    void notDeployedAnywhere() throws Exception {
        clustered(true);
        when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(deployed("other")));

        long start = System.nanoTime();
        assertNull(management.awaitClusterDeployment(Environment.production, "agent1", () -> "never", Duration.ofSeconds(5)));
        assertTrue(System.nanoTime() - start < Duration.ofSeconds(2).toNanos(), "a real 404 must not wait");
        verify(agentFactory, never()).deployAgent(any(), any(), any(), any());
    }

    @Test
    @DisplayName("a version missing here while the migrations are owed answers at once: nothing would deploy it during the wait")
    void missingWhileMigrationsAreOwedDoesNotWait() throws Exception {
        clustered(true);
        when(v6RenameMigration.isPending()).thenReturn(true);
        when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(deployed("agent1")));
        when(agentFactory.getAllDeployedAgents(Environment.production)).thenReturn(List.of());

        long start = System.nanoTime();
        assertNull(management.awaitClusterDeployment(Environment.production, "agent1", () -> null, Duration.ofSeconds(5)));
        assertTrue(System.nanoTime() - start < Duration.ofSeconds(2).toNanos(), "an undeployable version must not cost the full wait");
        verify(agentFactory, never()).deployAgent(any(), any(), any(), any());
    }

    @Test
    @DisplayName("the wait is bounded")
    void boundedWait() throws Exception {
        clustered(true);
        when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(deployed("agent1")));

        long start = System.nanoTime();
        assertNull(management.awaitClusterDeployment(Environment.production, "agent1", () -> null, Duration.ofMillis(300)));
        assertTrue(System.nanoTime() - start < Duration.ofSeconds(3).toNanos());
    }

    private static IAgent registered(String agentId, int version, Deployment.Status status) {
        IAgent agent = mock(IAgent.class);
        when(agent.getAgentId()).thenReturn(agentId);
        when(agent.getAgentVersion()).thenReturn(version);
        when(agent.getDeploymentStatus()).thenReturn(status);
        return agent;
    }

    /** Runs what is submitted on a separate thread, where no org is bound. */
    private void submitOffThread() {
        when(executor.submit(any(Runnable.class))).thenAnswer(inv -> {
            Thread worker = Thread.ofPlatform().start((Runnable) inv.getArgument(0));
            worker.join();
            return null;
        });
    }

    private AtomicReference<Optional<OrgId>> recordBindingOnDeploy() throws Exception {
        AtomicReference<Optional<OrgId>> bound = new AtomicReference<>();
        doAnswer(i -> {
            bound.set(OrgContext.current());
            return null;
        }).when(agentFactory).deployAgent(any(), any(), any(), any());
        return bound;
    }

    @Test
    @DisplayName("an on-demand deploy runs in the requester's org on the worker thread (plan §6.3)")
    void onDemandDeployRunsInTheRequestersOrg() throws Exception {
        clustered(true);
        submitOffThread();
        when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(deployed("agent1")));
        AtomicReference<Optional<OrgId>> bound = recordBindingOnDeploy();

        OrgContext.callAs(OrgId.DEFAULT,
                () -> management.awaitClusterDeployment(Environment.production, "agent1", () -> "agent1-ready", Duration.ofSeconds(5)));

        assertEquals(Optional.of(OrgId.DEFAULT), bound.get());
    }

    @Test
    @DisplayName("a deploy another node asked for binds as a background job, though the event arrives unbound (plan §7.4)")
    void transientDeployBindsAsAJob() throws Exception {
        clustered(true);
        submitOffThread();
        AtomicReference<Optional<OrgId>> bound = recordBindingOnDeploy();
        when(agentFactory.getAgent(Environment.production, "agent7", 3)).thenReturn(null);

        management.onRemoteDeploymentChange(new ClusterEvent(1, "e1", ClusterEvent.DEPLOYMENT_CHANGED, "n2", "b2", 0L, null,
                Map.of("env", "production", "agentId", "agent7", "version", 3, "status", DeploymentStore.TRANSIENT)));

        assertEquals(Optional.of(OrgId.DEFAULT), bound.get());
    }

    @Test
    @DisplayName("the deployment sweep binds as a background job")
    void theSweepBindsAsAJob() throws Exception {
        AtomicReference<Optional<OrgId>> bound = new AtomicReference<>();
        when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenAnswer(i -> {
            bound.set(OrgContext.current());
            return List.of();
        });

        management.checkDeployments();

        assertEquals(Optional.of(OrgId.DEFAULT), bound.get());
        assertEquals(Optional.empty(), OrgContext.current());
    }

    @Test
    @DisplayName("an on-demand deploy deploys the requested agent only, not every agent this node is missing")
    void onDemandDeploysOnlyTheRequestedAgent() throws Exception {
        clustered(true);
        when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed))
                .thenReturn(List.of(deployed("other"), deployed("agent1")));
        when(agentFactory.getAllDeployedAgents(Environment.production)).thenReturn(List.of());

        assertEquals("agent1-ready",
                management.awaitClusterDeployment(Environment.production, "agent1", () -> "agent1-ready", Duration.ofSeconds(5)));

        verify(agentFactory).deployAgent(Environment.production, "agent1", 1, null);
        verify(agentFactory, never()).deployAgent(Environment.production, "other", 1, null);
    }

    @Test
    @DisplayName("an on-demand deploy is not held behind a sweep that is deploying other agents")
    void onDemandIsNotHeldBehindARunningSweep() throws Exception {
        clustered(true);
        when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed))
                .thenReturn(List.of(deployed("slow"), deployed("agent1")));
        CountDownLatch sweepDeploying = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(inv -> {
            sweepDeploying.countDown();
            release.await();
            return null;
        }).when(agentFactory).deployAgent(Environment.production, "slow", 1, null);
        Thread sweep = new Thread(management::checkDeployments, "sweep");
        sweep.start();
        try {
            assertTrue(sweepDeploying.await(5, TimeUnit.SECONDS), "the sweep never started deploying");

            assertTimeoutPreemptively(Duration.ofSeconds(3),
                    () -> management.awaitClusterDeployment(Environment.production, "agent1", () -> null, Duration.ofMillis(300)));
            verify(agentFactory).deployAgent(Environment.production, "agent1", 1, null);
        } finally {
            release.countDown();
            sweep.join(5_000);
        }
    }

    @Test
    @DisplayName("a version whose deployment failed on this node is neither retried nor waited for: the sweep owns its retries")
    void aVersionThatFailedHereIsNotWaitedFor() throws Exception {
        clustered(true);
        when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(deployed("agent1")));
        IAgent failed = registered("agent1", 1, Deployment.Status.ERROR);
        when(agentFactory.getAllDeployedAgents(Environment.production)).thenReturn(List.of(failed));

        long start = System.nanoTime();
        assertNull(management.awaitClusterDeployment(Environment.production, "agent1", () -> null, Duration.ofSeconds(5)));
        assertTrue(System.nanoTime() - start < Duration.ofSeconds(2).toNanos(), "a failed deployment must not cost the full wait");
        verify(agentFactory, never()).deployAgent(any(), any(), any(), any());
    }

    @Test
    @DisplayName("a burst of requests submits one on-demand deploy, not one per request")
    void aBurstSubmitsOneDeploy() throws Exception {
        clustered(true);
        when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(deployed("agent1")));
        when(agentFactory.getAllDeployedAgents(Environment.production)).thenReturn(List.of());
        List<Runnable> queued = new ArrayList<>();
        when(executor.submit(any(Runnable.class))).thenAnswer(inv -> {
            queued.add(inv.getArgument(0));
            return null;
        });

        for (int i = 0; i < 3; i++) {
            management.awaitClusterDeployment(Environment.production, "agent1", () -> "agent1-ready", Duration.ofSeconds(5));
        }
        assertEquals(1, queued.size(), "the requests that arrived while the deploy was queued must not queue it again");

        queued.get(0).run();
        verify(agentFactory).deployAgent(Environment.production, "agent1", 1, null);
        management.awaitClusterDeployment(Environment.production, "agent1", () -> "agent1-ready", Duration.ofSeconds(5));
        assertEquals(2, queued.size(), "once the deploy has run, a request that still finds nothing deploys again");
    }

    @Test
    @DisplayName("a redeploy recorded on another node is deployed here after this node undeployed the version itself")
    void redeployRecordedElsewhereAfterALocalUndeploy() throws Exception {
        clustered(true);
        IAgent served = registered("agent1", 1, Deployment.Status.READY);
        when(agentFactory.getAllDeployedAgents(Environment.production)).thenReturn(List.of(served));
        when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(deployed("agent1")));
        Instant t0 = Instant.parse("2026-10-03T10:00:00Z");
        sweepAt(t0);
        verify(agentFactory, times(1)).deployAgent(Environment.production, "agent1", 1, null);

        // Undeployed by this node itself (REST, retirement, delete cascade): the
        // registry loses the agent and the record flips, and no event reaches this
        // node.
        when(agentFactory.getAllDeployedAgents(Environment.production)).thenReturn(List.of());
        when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of());
        sweepAt(t0.plusSeconds(10));

        // Deployed again by a request that reached another node.
        when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(deployed("agent1")));
        management.clock = Clock.fixed(t0.plusSeconds(20), ZoneOffset.UTC);
        management.onRemoteDeploymentChange(new ClusterEvent(1, "e3", ClusterEvent.DEPLOYMENT_CHANGED, "n2", "b2", 0L, null,
                Map.of("env", "production", "agentId", "agent1", "version", 1, "status", "deployed")));

        verify(agentFactory, times(2)).deployAgent(Environment.production, "agent1", 1, null);
    }

    @Test
    @DisplayName("a deployment the registry still holds READY stays tracked and is not deployed again")
    void aServedDeploymentStaysTracked() throws Exception {
        clustered(true);
        IAgent served = registered("agent1", 1, Deployment.Status.READY);
        when(agentFactory.getAllDeployedAgents(Environment.production)).thenReturn(List.of(served));
        when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(deployed("agent1")));
        Instant t0 = Instant.parse("2026-10-03T10:00:00Z");

        sweepAt(t0);
        sweepAt(t0.plusSeconds(10));
        sweepAt(t0.plusSeconds(20));

        verify(agentFactory, times(1)).deployAgent(Environment.production, "agent1", 1, null);
    }

    @Test
    @DisplayName("an undeploy that lands while the sweep reads the records is not reverted by that sweep")
    void anUndeployDuringTheRecordsReadIsNotReverted() throws Exception {
        AtomicReference<List<IAgent>> registry = new AtomicReference<>(List.of(registered("agent1", 1, Deployment.Status.READY)));
        when(agentFactory.getAllDeployedAgents(Environment.production)).thenAnswer(inv -> registry.get());
        when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(deployed("agent1")));
        Instant t0 = Instant.parse("2026-10-03T10:00:00Z");
        sweepAt(t0);

        // A REST undeploy drops the agent from the registry, then flips its record.
        // Here the registry drop lands after the sweep has read the record, which
        // therefore still says deployed.
        when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenAnswer(inv -> {
            registry.set(List.of());
            return List.of(deployed("agent1"));
        });
        sweepAt(t0.plusSeconds(10));

        verify(agentFactory, times(1)).deployAgent(Environment.production, "agent1", 1, null);
    }

    @Test
    @DisplayName("a registry that cannot be read untracks nothing")
    void anUnreadableRegistryUntracksNothing() throws Exception {
        IAgent served = registered("agent1", 1, Deployment.Status.READY);
        when(agentFactory.getAllDeployedAgents(Environment.production)).thenReturn(List.of(served));
        when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(deployed("agent1")));
        Instant t0 = Instant.parse("2026-10-03T10:00:00Z");
        sweepAt(t0);

        when(agentFactory.getAllDeployedAgents(Environment.production)).thenThrow(new ServiceException("registry unavailable"));
        sweepAt(t0.plusSeconds(10));

        verify(agentFactory, times(1)).deployAgent(Environment.production, "agent1", 1, null);
    }

    @Test
    @DisplayName("an undeploy event is applied at once, not after the sweep that is running")
    void anUndeployEventIsNotHeldBehindARunningSweep() throws Exception {
        clustered(true);
        IAgent served = registered("agent1", 1, Deployment.Status.READY);
        when(agentFactory.getAllDeployedAgents(Environment.production)).thenReturn(List.of(served));
        when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(deployed("slow")));
        CountDownLatch sweepDeploying = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(inv -> {
            sweepDeploying.countDown();
            release.await();
            return null;
        }).when(agentFactory).deployAgent(Environment.production, "slow", 1, null);
        Thread sweep = new Thread(management::checkDeployments, "sweep");
        sweep.start();
        try {
            assertTrue(sweepDeploying.await(5, TimeUnit.SECONDS), "the sweep never started deploying");

            assertTimeoutPreemptively(Duration.ofSeconds(2),
                    () -> management.onRemoteDeploymentChange(new ClusterEvent(1, "e4", ClusterEvent.DEPLOYMENT_CHANGED, "n2", "b2", 0L,
                            null, Map.of("env", "production", "agentId", "agent1", "version", 1, "status", "undeployed"))));
            verify(agentFactory).undeployAgent(Environment.production, "agent1", 1);
        } finally {
            release.countDown();
            sweep.join(5_000);
        }
    }

    @Test
    @DisplayName("an unrecorded (autoDeploy=false) deploy on another node is deployed here too")
    void transientDeployFromAnotherNode() throws Exception {
        clustered(true);
        IRuntime runtime = mock(IRuntime.class);
        ExecutorService inline = mock(ExecutorService.class);
        when(inline.submit(any(Runnable.class))).thenAnswer(inv -> {
            ((Runnable) inv.getArgument(0)).run();
            return null;
        });
        when(runtime.getExecutorService()).thenReturn(inline);
        when(runtime.getScheduledExecutorService()).thenReturn(mock(ScheduledExecutorService.class));
        management = new AgentDeploymentManagement(deploymentStore, agentFactory, mock(IAgentStore.class), mock(IAgentsReadiness.class),
                mock(IConversationMemoryStore.class), mock(IDocumentDescriptorStore.class), mock(IMigrationManager.class),
                mock(V6RenameMigration.class), mock(V6QuteMigration.class), mock(ChannelConnectorMigration.class),
                mock(WorkspaceAccessIndexMigration.class), runtime, mock(IWorkflowStore.class), mock(IRuleSetStore.class), 30);
        clustered(true);
        when(agentFactory.getAgent(Environment.production, "agent7", 3)).thenReturn(null);

        management.onRemoteDeploymentChange(new ClusterEvent(1, "e1", ClusterEvent.DEPLOYMENT_CHANGED, "n2", "b2", 0L, null,
                Map.of("env", "production", "agentId", "agent7", "version", 3, "status", DeploymentStore.TRANSIENT)));

        verify(agentFactory).deployAgent(Environment.production, "agent7", 3, null);
    }

    private void sweepAt(Instant at) {
        management.clock = Clock.fixed(at, ZoneOffset.UTC);
        management.checkDeployments();
    }

    @Test
    @DisplayName("an agent whose record went away (undeployed elsewhere) is undeployed here after two sweeps 5 s apart")
    void recordGoneIsUndeployed() throws Exception {
        clustered(true);
        IAgent served = mock(IAgent.class);
        when(served.getAgentId()).thenReturn("agent1");
        when(served.getAgentVersion()).thenReturn(1);
        when(agentFactory.getAllDeployedAgents(Environment.production)).thenReturn(List.of(served));
        when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(deployed("agent1")));
        Instant t0 = Instant.parse("2026-10-03T10:00:00Z");
        sweepAt(t0);

        when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of());
        sweepAt(t0.plusSeconds(10));
        verify(agentFactory, never()).undeployAgent(Environment.production, "agent1", 1);
        sweepAt(t0.plusSeconds(16));
        verify(agentFactory).undeployAgent(Environment.production, "agent1", 1);
    }

    @Test
    @DisplayName("an agent whose own row cannot be read is not undeployed, nor while the confirmation read fails")
    void anUnreadableRowIsNotARecordGone() throws Exception {
        clustered(true);
        IAgent served = mock(IAgent.class);
        when(served.getAgentId()).thenReturn("agent1");
        when(served.getAgentVersion()).thenReturn(1);
        when(agentFactory.getAllDeployedAgents(Environment.production)).thenReturn(List.of(served));
        when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(deployed("agent1")));
        Instant t0 = Instant.parse("2026-10-03T10:00:00Z");
        sweepAt(t0);

        // The row became unreadable: the lenient read leaves it out, and so would a
        // strict read filtered on status in SQL (an unknown status is not 'deployed').
        // The unfiltered confirmation read reports it as skipped.
        when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of());
        when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of());
        when(deploymentStore.readReadableDeploymentInfos()).thenReturn(new ReadableDeploymentInfos(List.of(),
                List.of(new ReadableDeploymentInfos.SkippedRow("production", "agent1", 1, "PAUSED"))));
        sweepAt(t0.plusSeconds(10));
        sweepAt(t0.plusSeconds(20));
        verify(agentFactory, never()).undeployAgent(any(), any(), any());

        // The confirmation read fails outright: no information, still held.
        when(deploymentStore.readReadableDeploymentInfos()).thenThrow(new IResourceStore.ResourceStoreException("down"));
        sweepAt(t0.plusSeconds(30));
        verify(agentFactory, never()).undeployAgent(any(), any(), any());

        // Readable again and genuinely gone: the pending absence is acted on.
        doReturn(List.of()).when(deploymentStore).readReadableDeploymentInfos();
        sweepAt(t0.plusSeconds(40));
        verify(agentFactory).undeployAgent(Environment.production, "agent1", 1);
    }

    @Test
    @DisplayName("an agent the lenient read missed but the strict read finds is not undeployed")
    void aRecordTheStrictReadFindsIsNotGone() throws Exception {
        clustered(true);
        IAgent served = mock(IAgent.class);
        when(served.getAgentId()).thenReturn("agent1");
        when(served.getAgentVersion()).thenReturn(1);
        when(agentFactory.getAllDeployedAgents(Environment.production)).thenReturn(List.of(served));
        when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(deployed("agent1")));
        Instant t0 = Instant.parse("2026-10-03T10:00:00Z");
        sweepAt(t0);

        when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of());
        when(deploymentStore.readReadableDeploymentInfos()).thenReturn(List.of(deployed("agent1")));
        sweepAt(t0.plusSeconds(10));
        sweepAt(t0.plusSeconds(20));
        sweepAt(t0.plusSeconds(30));
        verify(agentFactory, never()).undeployAgent(any(), any(), any());
    }

    @Test
    @DisplayName("the confirmation read counts only deployed records: an undeployed one does not keep the agent")
    void anUndeployedRecordInTheStrictReadIsGone() throws Exception {
        clustered(true);
        IAgent served = mock(IAgent.class);
        when(served.getAgentId()).thenReturn("agent1");
        when(served.getAgentVersion()).thenReturn(1);
        when(agentFactory.getAllDeployedAgents(Environment.production)).thenReturn(List.of(served));
        when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(deployed("agent1")));
        Instant t0 = Instant.parse("2026-10-03T10:00:00Z");
        sweepAt(t0);

        DeploymentInfo undeployedRecord = deployed("agent1");
        undeployedRecord.setDeploymentStatus(DeploymentInfo.DeploymentStatus.undeployed);
        when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of());
        when(deploymentStore.readReadableDeploymentInfos()).thenReturn(List.of(undeployedRecord));
        sweepAt(t0.plusSeconds(10));
        sweepAt(t0.plusSeconds(16));
        verify(agentFactory).undeployAgent(Environment.production, "agent1", 1);
    }

    @Test
    @DisplayName("an unreadable row of another agent does not hold the undeploy of this one")
    void anUnrelatedUnreadableRowDoesNotHoldTheUndeploy() throws Exception {
        clustered(true);
        IAgent served = mock(IAgent.class);
        when(served.getAgentId()).thenReturn("agent1");
        when(served.getAgentVersion()).thenReturn(1);
        when(agentFactory.getAllDeployedAgents(Environment.production)).thenReturn(List.of(served));
        when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(deployed("agent1")));
        Instant t0 = Instant.parse("2026-10-03T10:00:00Z");
        sweepAt(t0);

        when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of());
        when(deploymentStore.readReadableDeploymentInfos()).thenReturn(new ReadableDeploymentInfos(List.of(),
                List.of(new ReadableDeploymentInfos.SkippedRow("unrestricted", "agent2", 1, "deployed"),
                        new ReadableDeploymentInfos.SkippedRow("production", "agent1", 2, "PAUSED"))));
        sweepAt(t0.plusSeconds(10));
        sweepAt(t0.plusSeconds(16));
        verify(agentFactory).undeployAgent(Environment.production, "agent1", 1);
    }

    @Test
    @DisplayName("an unreadable row holds only its own environment; one whose environment cannot be read holds them all")
    void anUnreadableRowHoldsOnlyItsOwnEnvironment() throws Exception {
        clustered(true);
        IAgent served = mock(IAgent.class);
        when(served.getAgentId()).thenReturn("agent1");
        when(served.getAgentVersion()).thenReturn(1);
        when(agentFactory.getAllDeployedAgents(Environment.test)).thenReturn(List.of(served));
        DeploymentInfo inTest = deployed("agent1");
        inTest.setEnvironment(Environment.test);
        when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(inTest));
        Instant t0 = Instant.parse("2026-10-03T10:00:00Z");
        sweepAt(t0);

        // test/agent1/1 is gone; the same agent version's production row cannot be
        // read. That row is about production only: it does not hold the test removal.
        when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of());
        when(deploymentStore.readReadableDeploymentInfos()).thenReturn(new ReadableDeploymentInfos(List.of(),
                List.of(new ReadableDeploymentInfos.SkippedRow("production", "agent1", 1, "PAUSED"))));
        sweepAt(t0.plusSeconds(10));
        sweepAt(t0.plusSeconds(16));
        verify(agentFactory).undeployAgent(Environment.test, "agent1", 1);
    }

    @Test
    @DisplayName("a row whose environment cannot be read holds its agent version in every environment")
    void aRowWithAnUnreadableEnvironmentHoldsEveryEnvironment() throws Exception {
        clustered(true);
        IAgent served = mock(IAgent.class);
        when(served.getAgentId()).thenReturn("agent1");
        when(served.getAgentVersion()).thenReturn(1);
        when(agentFactory.getAllDeployedAgents(Environment.test)).thenReturn(List.of(served));
        DeploymentInfo inTest = deployed("agent1");
        inTest.setEnvironment(Environment.test);
        when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(inTest));
        Instant t0 = Instant.parse("2026-10-03T10:00:00Z");
        sweepAt(t0);

        when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of());
        when(deploymentStore.readReadableDeploymentInfos()).thenReturn(new ReadableDeploymentInfos(List.of(),
                List.of(new ReadableDeploymentInfos.SkippedRow("staging", "agent1", 1, "deployed"))));
        sweepAt(t0.plusSeconds(10));
        sweepAt(t0.plusSeconds(16));
        sweepAt(t0.plusSeconds(30));
        verify(agentFactory, never()).undeployAgent(any(), any(), any());
    }

    @Test
    @DisplayName("an agent deployed without a record (autoDeploy=false) is never taken for one that lost it")
    void unrecordedDeploymentSurvivesTheSweep() throws Exception {
        clustered(true);
        IAgent served = mock(IAgent.class);
        when(served.getAgentId()).thenReturn("transient");
        when(served.getAgentVersion()).thenReturn(1);
        when(agentFactory.getAllDeployedAgents(Environment.production)).thenReturn(List.of(served));
        when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of());
        Instant t0 = Instant.parse("2026-10-03T10:00:00Z");
        sweepAt(t0);
        sweepAt(t0.plusSeconds(10));
        sweepAt(t0.plusSeconds(20));
        verify(agentFactory, never()).undeployAgent(any(), any(), any());
    }

    @Test
    @DisplayName("an unrecorded redeploy of a version that was recorded once, then undeployed, is not taken for a lost record")
    void unrecordedRedeployOfAPreviouslyRecordedVersionSurvives() throws Exception {
        clustered(true);
        IAgent served = mock(IAgent.class);
        when(served.getAgentId()).thenReturn("agent1");
        when(served.getAgentVersion()).thenReturn(1);
        when(agentFactory.getAllDeployedAgents(Environment.production)).thenReturn(List.of(served));
        // Recorded and deployed once ...
        when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(deployed("agent1")));
        Instant t0 = Instant.parse("2026-10-03T10:00:00Z");
        sweepAt(t0);
        // ... undeployed (the record flips), then deployed again with autoDeploy=false.
        when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of());
        management.noteUnrecordedDeployment(Environment.production, "agent1", 1);

        sweepAt(t0.plusSeconds(10));
        sweepAt(t0.plusSeconds(20));
        sweepAt(t0.plusSeconds(30));

        verify(agentFactory, never()).undeployAgent(any(), any(), any());
    }

    @Test
    @DisplayName("single node: nothing to wait for")
    void singleNode() throws Exception {
        clustered(false);
        assertNull(management.awaitClusterDeployment(Environment.production, "agent1", () -> "x", Duration.ofSeconds(5)));
        verify(deploymentStore, never()).readReadableDeploymentInfos(any());
    }
    @Test
    @DisplayName("an unrecorded redeploy whose event overtook the undeploy event is not undeployed again by the sweep")
    void undeployForgetsTheRecordHistory() throws Exception {
        clustered(true);
        IAgent served = mock(IAgent.class);
        when(served.getAgentId()).thenReturn("agent1");
        when(served.getAgentVersion()).thenReturn(1);
        when(agentFactory.getAllDeployedAgents(Environment.production)).thenReturn(List.of(served));
        // Recorded and deployed once ...
        when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(deployed("agent1")));
        Instant t0 = Instant.parse("2026-10-03T10:00:00Z");
        sweepAt(t0);
        // ... redeployed elsewhere with autoDeploy=false, whose event arrives first ...
        when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of());
        management.noteUnrecordedDeployment(Environment.production, "agent1", 1);
        // ... then the undeploy event of the recorded version; the transient deploy
        // runs again after it.
        management.onRemoteDeploymentChange(new ClusterEvent(1, "e2", ClusterEvent.DEPLOYMENT_CHANGED, "n2", "b2", 0L, null,
                Map.of("env", "production", "agentId", "agent1", "version", 1, "status", "undeployed")));
        verify(agentFactory, times(1)).undeployAgent(Environment.production, "agent1", 1);

        sweepAt(t0.plusSeconds(10));
        sweepAt(t0.plusSeconds(20));
        sweepAt(t0.plusSeconds(30));

        verify(agentFactory, times(1)).undeployAgent(Environment.production, "agent1", 1);
    }
}
