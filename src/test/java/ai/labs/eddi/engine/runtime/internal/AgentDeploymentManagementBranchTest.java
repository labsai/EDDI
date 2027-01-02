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
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.migration.ChannelConnectorMigration;
import ai.labs.eddi.configs.migration.WorkspaceAccessIndexMigration;
import ai.labs.eddi.configs.migration.IMigrationManager;
import ai.labs.eddi.configs.migration.V6QuteMigration;
import ai.labs.eddi.configs.migration.V6RenameMigration;
import ai.labs.eddi.configs.rules.IRuleSetStore;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.runtime.IAgent;
import ai.labs.eddi.engine.runtime.IRuntime;
import ai.labs.eddi.engine.runtime.internal.readiness.IAgentsReadiness;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.mockito.Mock;

import java.util.Date;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import static ai.labs.eddi.configs.deployment.model.DeploymentInfo.DeploymentStatus.deployed;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.mockito.MockitoAnnotations.openMocks;

@DisplayName("AgentDeploymentManagement — Branch Coverage Tests")
class AgentDeploymentManagementBranchTest {

    @Mock
    private IDeploymentStore deploymentStore;
    @Mock
    private IAgentFactory agentFactory;
    @Mock
    private IAgentStore agentStore;
    @Mock
    private IAgentsReadiness agentsReadiness;
    @Mock
    private IConversationMemoryStore conversationMemoryStore;
    @Mock
    private IDocumentDescriptorStore documentDescriptorStore;
    @Mock
    private IMigrationManager migrationManager;
    @Mock
    private V6RenameMigration v6RenameMigration;
    @Mock
    private V6QuteMigration v6QuteMigration;
    @Mock
    private ChannelConnectorMigration channelConnectorMigration;
    @Mock
    private IRuntime runtime;
    @Mock
    private IWorkflowStore workflowStore;
    @Mock
    private IRuleSetStore ruleSetStore;

    private AgentDeploymentManagement management;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        openMocks(this);
        var scheduledExecutorService = mock(ScheduledExecutorService.class);
        when(runtime.getScheduledExecutorService()).thenReturn(scheduledExecutorService);

        management = new AgentDeploymentManagement(
                deploymentStore, agentFactory, agentStore, agentsReadiness,
                conversationMemoryStore, documentDescriptorStore, migrationManager,
                v6RenameMigration, v6QuteMigration, channelConnectorMigration, mock(WorkspaceAccessIndexMigration.class),
                runtime, workflowStore, ruleSetStore, 30);
        // What the real factory answers once deployAgent has succeeded; the sweep
        // records a deployment as done only on READY.
        IAgent readyAgent = mock(IAgent.class);
        when(readyAgent.getDeploymentStatus()).thenReturn(Deployment.Status.READY);
        try {
            when(agentFactory.getAgent(any(), any(), any())).thenReturn(readyAgent);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Nested
    @DisplayName("autoDeployAgents")
    class AutoDeployAgents {

        @Test
        @DisplayName("migrations all succeed, then deploys agents")
        void migrationsSucceedThenDeploy() throws Exception {
            when(deploymentStore.readReadableDeploymentInfos(deployed)).thenReturn(List.of());

            doAnswer(inv -> {
                ((IMigrationManager.IMigrationFinished) inv.getArgument(0)).onComplete();
                return null;
            }).when(migrationManager).startMigrationIfFirstTimeRun(any());

            management.autoDeployAgents();

            verify(v6RenameMigration).runIfNeeded();
            verify(v6QuteMigration).runIfNeeded();
            verify(channelConnectorMigration).runIfNeeded();
            verify(agentsReadiness).setAgentsReadiness(true);
        }

        /**
         * A rename migration that did not complete leaves the deployment sweep parked,
         * so nothing is deployed — and the migration only runs at startup, so nothing
         * will be for the life of the process. Reporting ready anyway would route
         * traffic to an instance with no agents.
         */
        @Test
        @DisplayName("stays not-ready while the rename migration is pending, and deploys nothing")
        void staysNotReadyWhileTheRenameMigrationIsPending() throws Exception {
            when(v6RenameMigration.isPending()).thenReturn(true);
            doAnswer(inv -> {
                ((IMigrationManager.IMigrationFinished) inv.getArgument(0)).onComplete();
                return null;
            }).when(migrationManager).startMigrationIfFirstTimeRun(any());

            management.autoDeployAgents();

            verify(agentsReadiness, never()).setAgentsReadiness(true);
            verify(deploymentStore, never()).readReadableDeploymentInfos(any());
        }

        /**
         * E3: the document migrations read the collections the rename migration
         * populates. Run while it is pending, each found nothing, recorded itself as
         * complete, and never ran again — leaving every document the rename later moved
         * into place unmigrated. They must wait for it.
         */
        @Test
        @DisplayName("E3: document migrations are parked while the rename migration is pending")
        void documentMigrationsWaitForTheRenameMigration() {
            when(v6RenameMigration.isPending()).thenReturn(true);

            management.autoDeployAgents();

            verify(v6RenameMigration).runIfNeeded();
            verify(v6QuteMigration, never()).runIfNeeded();
            verify(channelConnectorMigration, never()).runIfNeeded();
        }

        /**
         * {@code isPending()} is fail-safe: a migration-log read that fails answers
         * "pending", because answering "not pending" would let the sweep read every
         * agent config as deleted and retire its deployment row. That is right for the
         * sweep and must not strand readiness — this used to be the only call site of
         * {@code setAgentsReadiness} in the process, so one failed read in the first
         * second left the instance not-ready for its whole life while the scheduled
         * sweep deployed its agents ten seconds later and served them correctly.
         */
        @Test
        @DisplayName("a transient pending answer at startup still reports ready once the sweep runs")
        void readinessIsGrantedByTheSweepAfterATransientPendingAnswer() throws Exception {
            // Three pending answers: autoDeployAgents asks once before the document
            // migrations (which it then parks), once inside checkDeployments and once
            // for the readiness decision. Every later answer is false, which is the
            // transient read failure clearing.
            when(v6RenameMigration.isPending()).thenReturn(true, true, true, false);
            when(deploymentStore.readReadableDeploymentInfos(deployed)).thenReturn(List.of());
            doAnswer(inv -> {
                ((IMigrationManager.IMigrationFinished) inv.getArgument(0)).onComplete();
                return null;
            }).when(migrationManager).startMigrationIfFirstTimeRun(any());

            management.autoDeployAgents();
            verify(agentsReadiness, never()).setAgentsReadiness(true);

            management.checkDeployments();

            verify(agentsReadiness).setAgentsReadiness(true);
        }

        /**
         * A health check between the two updates must not see UP with the previous
         * error count (zero at boot) while this sweep skipped an unreadable row.
         */
        @Test
        @DisplayName("the sweep that grants deferred readiness publishes its error list first")
        void deferredReadinessIsGrantedAfterTheErrorListIsPublished() throws Exception {
            when(v6RenameMigration.isPending()).thenReturn(true, true, true, false);
            when(deploymentStore.readReadableDeploymentInfos(deployed))
                    .thenReturn(new ReadableDeploymentInfos(List.of(),
                            List.of(new ReadableDeploymentInfos.SkippedRow("unrestricted", "agent-legacy", 2, "deployed"))));
            doAnswer(inv -> {
                ((IMigrationManager.IMigrationFinished) inv.getArgument(0)).onComplete();
                return null;
            }).when(migrationManager).startMigrationIfFirstTimeRun(any());

            management.autoDeployAgents();
            management.checkDeployments();

            InOrder order = inOrder(agentsReadiness);
            order.verify(agentsReadiness).setAgentsInError(List.of("unrestricted/agent-legacy/2"));
            order.verify(agentsReadiness).setAgentsReadiness(true);
        }

        @Test
        @DisplayName("a connector migration that could not decide everything runs again from the sweep when it is due")
        void connectorMigrationIsRetried() {
            when(channelConnectorMigration.isRetryDue()).thenReturn(false, true, false);
            management.checkDeployments();
            verify(channelConnectorMigration, never()).runIfNeeded();
            management.checkDeployments();
            management.checkDeployments();
            verify(channelConnectorMigration, times(1)).runIfNeeded();
        }

        @Test
        @DisplayName("document migrations parked at startup run once, before the sweep that first sees the rename complete reports ready")
        void deferredDocumentMigrationsRunWhenTheSweepSeesTheRenameComplete() throws Exception {
            when(v6RenameMigration.isPending()).thenReturn(true, true, true, false);
            when(deploymentStore.readReadableDeploymentInfos(deployed)).thenReturn(List.of());
            doAnswer(inv -> {
                ((IMigrationManager.IMigrationFinished) inv.getArgument(0)).onComplete();
                return null;
            }).when(migrationManager).startMigrationIfFirstTimeRun(any());

            management.autoDeployAgents();
            verify(v6QuteMigration, never()).runIfNeeded();

            management.checkDeployments();
            management.checkDeployments();

            InOrder order = inOrder(v6QuteMigration, channelConnectorMigration, deploymentStore, agentsReadiness);
            order.verify(v6QuteMigration).runIfNeeded();
            order.verify(channelConnectorMigration).runIfNeeded();
            order.verify(deploymentStore).readReadableDeploymentInfos(deployed);
            order.verify(agentsReadiness).setAgentsReadiness(true);
            verify(v6QuteMigration, times(1)).runIfNeeded();
            verify(channelConnectorMigration, times(1)).runIfNeeded();
        }

        /**
         * The startup callback and the scheduled sweep can both be inside
         * checkDeployments at once. The deferred flag used to be cleared when the
         * migrations STARTED, so the second caller skipped them and deployed from
         * documents the first was still migrating.
         */
        @Test
        @DisplayName("a second caller arriving while the deferred migrations run waits for them before deploying")
        void aConcurrentSweepWaitsForTheDeferredMigrations() throws Exception {
            when(v6RenameMigration.isPending()).thenReturn(true, false);
            when(deploymentStore.readReadableDeploymentInfos(deployed)).thenReturn(List.of());
            management.autoDeployAgents();

            CountDownLatch migrating = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            doAnswer(inv -> {
                migrating.countDown();
                assertTrue(release.await(10, TimeUnit.SECONDS));
                return null;
            }).when(v6QuteMigration).runIfNeeded();

            Thread first = new Thread(management::checkDeployments);
            first.start();
            assertTrue(migrating.await(10, TimeUnit.SECONDS));
            Thread second = new Thread(management::checkDeployments);
            second.start();

            // While the first caller is still migrating, nobody may read the
            // deployments to deploy them.
            verify(deploymentStore, after(500).never()).readReadableDeploymentInfos(any());

            release.countDown();
            first.join(10_000);
            second.join(10_000);

            verify(deploymentStore, times(2)).readReadableDeploymentInfos(deployed);
            verify(v6QuteMigration, times(1)).runIfNeeded();
            InOrder order = inOrder(channelConnectorMigration, deploymentStore);
            order.verify(channelConnectorMigration).runIfNeeded();
            order.verify(deploymentStore, times(2)).readReadableDeploymentInfos(deployed);
        }

        @Test
        @DisplayName("a normal boot does not run the document migrations a second time from the sweep")
        void aNormalBootRunsTheDocumentMigrationsOnlyAtStartup() throws Exception {
            when(v6RenameMigration.isPending()).thenReturn(false);
            when(deploymentStore.readReadableDeploymentInfos(deployed)).thenReturn(List.of());

            management.autoDeployAgents();
            management.checkDeployments();

            verify(v6QuteMigration, times(1)).runIfNeeded();
        }

        @Test
        @DisplayName("readiness is granted once, however many sweeps follow")
        void readinessIsGrantedOnlyOnce() throws Exception {
            when(v6RenameMigration.isPending()).thenReturn(true, true, true, false);
            when(deploymentStore.readReadableDeploymentInfos(deployed)).thenReturn(List.of());
            doAnswer(inv -> {
                ((IMigrationManager.IMigrationFinished) inv.getArgument(0)).onComplete();
                return null;
            }).when(migrationManager).startMigrationIfFirstTimeRun(any());

            management.autoDeployAgents();
            management.checkDeployments();
            management.checkDeployments();
            management.checkDeployments();

            verify(agentsReadiness, times(1)).setAgentsReadiness(true);
        }

        @Test
        @DisplayName("a migration that stays pending never reports ready, however many sweeps run")
        void aPersistentlyPendingMigrationNeverReportsReady() throws Exception {
            when(v6RenameMigration.isPending()).thenReturn(true);
            doAnswer(inv -> {
                ((IMigrationManager.IMigrationFinished) inv.getArgument(0)).onComplete();
                return null;
            }).when(migrationManager).startMigrationIfFirstTimeRun(any());

            management.autoDeployAgents();
            management.checkDeployments();
            management.checkDeployments();

            verify(agentsReadiness, never()).setAgentsReadiness(true);
            verify(deploymentStore, never()).readReadableDeploymentInfos(any());
        }

        @Test
        @DisplayName("a normal boot reports ready in the startup path and not again in the sweep")
        void aNormalBootReportsReadyOnce() throws Exception {
            when(v6RenameMigration.isPending()).thenReturn(false);
            when(deploymentStore.readReadableDeploymentInfos(deployed)).thenReturn(List.of());
            doAnswer(inv -> {
                ((IMigrationManager.IMigrationFinished) inv.getArgument(0)).onComplete();
                return null;
            }).when(migrationManager).startMigrationIfFirstTimeRun(any());

            management.autoDeployAgents();
            management.checkDeployments();

            verify(agentsReadiness, times(1)).setAgentsReadiness(true);
        }

        @Test
        @DisplayName("v6 rename migration exception is caught")
        void v6RenameException() throws Exception {
            doThrow(new RuntimeException("rename error")).when(v6RenameMigration).runIfNeeded();
            when(deploymentStore.readReadableDeploymentInfos(deployed)).thenReturn(List.of());

            doAnswer(inv -> {
                ((IMigrationManager.IMigrationFinished) inv.getArgument(0)).onComplete();
                return null;
            }).when(migrationManager).startMigrationIfFirstTimeRun(any());

            assertDoesNotThrow(() -> management.autoDeployAgents());
        }

        @Test
        @DisplayName("v6 Qute migration exception is caught")
        void v6QuteException() throws Exception {
            doThrow(new RuntimeException("qute error")).when(v6QuteMigration).runIfNeeded();
            when(deploymentStore.readReadableDeploymentInfos(deployed)).thenReturn(List.of());

            doAnswer(inv -> {
                ((IMigrationManager.IMigrationFinished) inv.getArgument(0)).onComplete();
                return null;
            }).when(migrationManager).startMigrationIfFirstTimeRun(any());

            assertDoesNotThrow(() -> management.autoDeployAgents());
        }

        @Test
        @DisplayName("channel connector migration exception is caught")
        void channelMigrationException() throws Exception {
            doThrow(new RuntimeException("channel error")).when(channelConnectorMigration).runIfNeeded();
            when(deploymentStore.readReadableDeploymentInfos(deployed)).thenReturn(List.of());

            doAnswer(inv -> {
                ((IMigrationManager.IMigrationFinished) inv.getArgument(0)).onComplete();
                return null;
            }).when(migrationManager).startMigrationIfFirstTimeRun(any());

            assertDoesNotThrow(() -> management.autoDeployAgents());
        }
    }

    @Nested
    @DisplayName("checkDeployments")
    class CheckDeployments {

        @Test
        @DisplayName("deployment with null agentId is filtered out")
        void nullAgentIdFiltered() throws Exception {
            var info = new DeploymentInfo();
            info.setAgentId(null);
            info.setAgentVersion(1);
            info.setEnvironment(Environment.production);

            when(deploymentStore.readReadableDeploymentInfos(deployed)).thenReturn(List.of(info));

            management.checkDeployments();

            verify(agentFactory, never()).deployAgent(any(), any(), anyInt(), any());
        }

        @Test
        @DisplayName("deployment with null agentVersion is filtered out")
        void nullAgentVersionFiltered() throws Exception {
            var info = new DeploymentInfo();
            info.setAgentId("agent1");
            info.setAgentVersion(null);
            info.setEnvironment(Environment.production);

            when(deploymentStore.readReadableDeploymentInfos(deployed)).thenReturn(List.of(info));

            management.checkDeployments();

            verify(agentFactory, never()).deployAgent(any(), any(), anyInt(), any());
        }

        @Test
        @DisplayName("successful deployment adds to deploymentInfos")
        void successfulDeployment() throws Exception {
            var info = new DeploymentInfo();
            info.setAgentId("agent1");
            info.setAgentVersion(1);
            info.setEnvironment(Environment.production);

            when(deploymentStore.readReadableDeploymentInfos(deployed)).thenReturn(List.of(info));

            management.checkDeployments();

            verify(agentFactory).deployAgent(Environment.production, "agent1", 1, null);
        }

        @Test
        @DisplayName("already deployed agent is not redeployed")
        void alreadyDeployedNotRedeployed() throws Exception {
            var info = new DeploymentInfo();
            info.setAgentId("agent1");
            info.setAgentVersion(1);
            info.setEnvironment(Environment.production);

            when(deploymentStore.readReadableDeploymentInfos(deployed)).thenReturn(List.of(info));
            // Tracking follows the registry: a row stays tracked while this node holds it
            // READY.
            IAgent served = mock(IAgent.class);
            when(served.getAgentId()).thenReturn("agent1");
            when(served.getAgentVersion()).thenReturn(1);
            when(served.getDeploymentStatus()).thenReturn(Deployment.Status.READY);
            when(agentFactory.getAllDeployedAgents(Environment.production)).thenReturn(List.of(served));

            // First call deploys
            management.checkDeployments();
            verify(agentFactory, times(1)).deployAgent(any(), any(), anyInt(), any());

            // Second call skips (tracked, and still READY in the registry)
            management.checkDeployments();
            verify(agentFactory, times(1)).deployAgent(any(), any(), anyInt(), any());
        }

        @Test
        @DisplayName("an unexpected failure during deploy is handled")
        void serviceExceptionHandled() throws Exception {
            var info = new DeploymentInfo();
            info.setAgentId("agent1");
            info.setAgentVersion(1);
            info.setEnvironment(Environment.production);

            when(deploymentStore.readReadableDeploymentInfos(deployed)).thenReturn(List.of(info));
            doThrow(new IllegalStateException("deploy error")).when(agentFactory)
                    .deployAgent(any(), anyString(), anyInt(), any());

            assertDoesNotThrow(() -> management.checkDeployments());
        }

        @Test
        @DisplayName("generic exception with ResourceNotFound cause marks as undeployed")
        void resourceNotFoundCause() throws Exception {
            var info = new DeploymentInfo();
            info.setAgentId("agent1");
            info.setAgentVersion(1);
            info.setEnvironment(Environment.production);

            when(deploymentStore.readReadableDeploymentInfos(deployed)).thenReturn(List.of(info));

            var rnfe = new IResourceStore.ResourceNotFoundException("not found");
            var wrapped = new IllegalStateException("wrapped", rnfe);
            doThrow(wrapped).when(agentFactory).deployAgent(any(), anyString(), anyInt(), any());

            management.checkDeployments();

            verify(deploymentStore).setDeploymentInfo(eq("production"), eq("agent1"), eq(1),
                    eq(DeploymentInfo.DeploymentStatus.undeployed));
        }

        @Test
        @DisplayName("generic exception without ResourceNotFound cause does NOT mark as undeployed")
        void genericExceptionNoUndeployMark() throws Exception {
            var info = new DeploymentInfo();
            info.setAgentId("agent1");
            info.setAgentVersion(1);
            info.setEnvironment(Environment.production);

            when(deploymentStore.readReadableDeploymentInfos(deployed)).thenReturn(List.of(info));

            doThrow(new IllegalStateException("no resource cause"))
                    .when(agentFactory).deployAgent(any(), anyString(), anyInt(), any());

            management.checkDeployments();

            verify(deploymentStore, never()).setDeploymentInfo(anyString(), anyString(), anyInt(),
                    eq(DeploymentInfo.DeploymentStatus.undeployed));
        }

        @Test
        @DisplayName("ResourceStoreException in readDeploymentInfos is caught")
        void readDeploymentsException() throws Exception {
            when(deploymentStore.readReadableDeploymentInfos(deployed))
                    .thenThrow(new IResourceStore.ResourceStoreException("db error"));

            assertDoesNotThrow(() -> management.checkDeployments());
        }
    }
}
