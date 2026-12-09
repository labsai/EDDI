/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime.internal;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.deployment.model.DeploymentInfo;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.hitl.model.ToolApprovalsConfig;
import ai.labs.eddi.configs.migration.IMigrationManager;
import ai.labs.eddi.configs.migration.ChannelConnectorMigration;
import ai.labs.eddi.configs.migration.WorkspaceAccessIndexMigration;
import ai.labs.eddi.configs.migration.V6QuteMigration;
import ai.labs.eddi.configs.migration.V6RenameMigration;
import ai.labs.eddi.configs.properties.mongo.PropertiesMigrationService;
import jakarta.enterprise.inject.Instance;
import ai.labs.eddi.configs.rules.IRuleSetStore;
import ai.labs.eddi.configs.rules.model.RuleConfiguration;
import ai.labs.eddi.configs.rules.model.RuleGroupConfiguration;
import ai.labs.eddi.configs.rules.model.RuleSetConfiguration;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.lifecycle.IConversation;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.model.ConversationActivitySummary;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.runtime.IAgent;
import ai.labs.eddi.engine.runtime.IRuntime;
import ai.labs.eddi.engine.runtime.internal.readiness.IAgentsReadiness;
import ai.labs.eddi.engine.model.Deployment.Environment;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@DisplayName("AgentDeploymentManagement Tests")
class AgentDeploymentManagementTest {

    private IDeploymentStore deploymentStore;
    private IAgentFactory agentFactory;
    private IAgentStore agentStore;
    private IAgentsReadiness agentsReadiness;
    private IConversationMemoryStore conversationMemoryStore;
    private IDocumentDescriptorStore documentDescriptorStore;
    private IMigrationManager migrationManager;
    private V6RenameMigration v6RenameMigration;
    private V6QuteMigration v6QuteMigration;
    private ChannelConnectorMigration channelConnectorMigration;
    private IRuntime runtime;
    private IWorkflowStore workflowStore;
    private IRuleSetStore ruleSetStore;
    private AgentDeploymentManagement management;

    @BeforeEach
    void setUp() {
        deploymentStore = mock(IDeploymentStore.class);
        agentFactory = mock(IAgentFactory.class);
        agentStore = mock(IAgentStore.class);
        agentsReadiness = mock(IAgentsReadiness.class);
        conversationMemoryStore = mock(IConversationMemoryStore.class);
        documentDescriptorStore = mock(IDocumentDescriptorStore.class);
        migrationManager = mock(IMigrationManager.class);
        v6RenameMigration = mock(V6RenameMigration.class);
        v6QuteMigration = mock(V6QuteMigration.class);
        channelConnectorMigration = mock(ChannelConnectorMigration.class);
        runtime = mock(IRuntime.class);
        workflowStore = mock(IWorkflowStore.class);
        ruleSetStore = mock(IRuleSetStore.class);

        var scheduler = mock(ScheduledExecutorService.class);
        when(runtime.getScheduledExecutorService()).thenReturn(scheduler);

        management = new AgentDeploymentManagement(
                deploymentStore, agentFactory, agentStore, agentsReadiness,
                conversationMemoryStore, documentDescriptorStore,
                migrationManager, v6RenameMigration, v6QuteMigration,
                channelConnectorMigration, mock(WorkspaceAccessIndexMigration.class),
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
    @DisplayName("checkDeployments")
    class CheckDeploymentsTests {

        @Test
        @DisplayName("deploys new agents from deployment store")
        void deploysNewAgents() throws Exception {
            var info = new DeploymentInfo();
            info.setEnvironment(Environment.production);
            info.setAgentId("agent1");
            info.setAgentVersion(1);

            when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed))
                    .thenReturn(List.of(info));

            management.checkDeployments();

            verify(agentFactory).deployAgent(Environment.production, "agent1", 1, null);
        }

        @Test
        @DisplayName("retires a deployment record whose Agent config no longer exists")
        void retiresStaleDeploymentRecord() throws Exception {
            var info = new DeploymentInfo();
            info.setEnvironment(Environment.production);
            info.setAgentId("deletedAgent");
            info.setAgentVersion(1);

            when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(info));
            when(agentStore.read("deletedAgent", 1)).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));

            management.checkDeployments();

            // Without this the runtime re-attempts the deploy and logs an ERROR
            // on every startup.
            verify(agentFactory, never()).deployAgent(any(), eq("deletedAgent"), anyInt(), any());
            // Deleted, not marked undeployed: setDeploymentInfo upserts, so marking would
            // resurrect a row the delete cascade may have already removed.
            verify(deploymentStore).deleteDeploymentInfo("production", "deletedAgent", 1);
            verify(deploymentStore, never()).setDeploymentInfo(any(), any(), any(), any());
            // Scoped, never agent-wide — sibling versions were not checked.
            verify(deploymentStore, never()).deleteDeploymentInfos(any());
        }

        @Test
        @DisplayName("retires the record of a locally tracked deployment whose Agent config is gone")
        void retiresStaleRecordOfLocallyTrackedDeployment() throws Exception {
            var info = new DeploymentInfo();
            info.setEnvironment(Environment.production);
            info.setAgentId("deletedLater");
            info.setAgentVersion(1);

            when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(info));
            when(agentStore.read("deletedLater", 1)).thenReturn(new AgentConfiguration());
            Instant[] now = {Instant.parse("2026-01-01T00:00:00Z")};
            management.clock = new Clock() {
                @Override
                public ZoneOffset getZone() {
                    return ZoneOffset.UTC;
                }

                @Override
                public Clock withZone(ZoneId zone) {
                    return this;
                }

                @Override
                public Instant instant() {
                    return now[0];
                }
            };
            servedReady("deletedLater", 1);
            // First sweep deploys it, so this node tracks the row (one config read).
            management.checkDeployments();
            verify(agentFactory).deployAgent(Environment.production, "deletedLater", 1, null);
            // (the missing-config check, plus the deploy-time HITL lint's own read)
            verify(agentStore, times(2)).read("deletedLater", 1);

            // First sweep as a tracked row checks the config once...
            management.checkDeployments();
            verify(agentStore, times(3)).read("deletedLater", 1);
            // ...and further sweeps inside the interval do not read the store again.
            now[0] = now[0].plus(AgentDeploymentManagement.TRACKED_CONFIG_CHECK_INTERVAL).minusSeconds(1);
            management.checkDeployments();
            verify(agentStore, times(3)).read("deletedLater", 1);

            // The Agent is then deleted but the shared row survives (cascade delete
            // failed).
            when(agentStore.read("deletedLater", 1)).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));
            management.checkDeployments();
            verify(deploymentStore, never()).deleteDeploymentInfo(any(), any(), any());
            now[0] = now[0].plusSeconds(2);
            management.checkDeployments();

            verify(deploymentStore).deleteDeploymentInfo("production", "deletedLater", 1);
            verify(agentFactory).undeployAgent(Environment.production, "deletedLater", 1);
            // No second deploy happened.
            verify(agentFactory, times(1)).deployAgent(Environment.production, "deletedLater", 1, null);
        }

        /**
         * The sweep runs on its own ten-second schedule, not after the startup
         * migrations. Until the 6.x rename migration has completed, the agent configs
         * are still in {@code bots} and {@code agents} does not exist — so every
         * deployed agent reads as deleted and the retire path above deletes the
         * deployment row of every agent in the database. Observed on a real EDDI 5.5.1
         * staging database: both deployed agents lost their deployment rows before the
         * migration had started.
         */
        @Test
        @DisplayName("deletes nothing while the V6 rename migration is still pending")
        void skipsTheSweepWhileTheRenameMigrationIsPending() throws Exception {
            var info = new DeploymentInfo();
            info.setEnvironment(Environment.production);
            info.setAgentId("agentStillUnderItsV5Name");
            info.setAgentVersion(1);

            when(v6RenameMigration.isPending()).thenReturn(true);
            when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(info));
            // What a pre-rename database answers: there is no `agents` collection yet.
            when(agentStore.read(anyString(), anyInt())).thenThrow(new IResourceStore.ResourceNotFoundException("no agents collection"));

            management.checkDeployments();

            verify(deploymentStore, never()).deleteDeploymentInfo(any(), any(), any());
            verify(deploymentStore, never()).deleteDeploymentInfos(any());
            verify(deploymentStore, never()).setDeploymentInfo(any(), any(), any(), any());
            verify(agentFactory, never()).deployAgent(any(), anyString(), anyInt(), any());
        }

        @Test
        @DisplayName("still deploys when the Agent lookup fails for a reason other than not-found")
        void doesNotRetireOnStoreTrouble() throws Exception {
            var info = new DeploymentInfo();
            info.setEnvironment(Environment.production);
            info.setAgentId("agent1");
            info.setAgentVersion(1);

            when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(info));
            when(agentStore.read("agent1", 1)).thenThrow(new IResourceStore.ResourceStoreException("db down", new RuntimeException()));

            management.checkDeployments();

            // A store outage is not proof the Agent is gone — the record must survive.
            verify(agentFactory).deployAgent(Environment.production, "agent1", 1, null);
            verify(deploymentStore, never()).deleteDeploymentInfo(any(), any(), any());
            verify(deploymentStore, never()).deleteDeploymentInfos(any());
        }

        @Test
        @DisplayName("retires only the missing version, leaving a sibling version deployed")
        void retiresOnlyTheMissingVersion() throws Exception {
            var missing = new DeploymentInfo();
            missing.setEnvironment(Environment.production);
            missing.setAgentId("agent1");
            missing.setAgentVersion(1);

            var live = new DeploymentInfo();
            live.setEnvironment(Environment.production);
            live.setAgentId("agent1");
            live.setAgentVersion(2);

            when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(missing, live));
            when(agentStore.read("agent1", 1)).thenThrow(new IResourceStore.ResourceNotFoundException("v1 gone"));
            when(agentStore.read("agent1", 2)).thenReturn(new AgentConfiguration());

            management.checkDeployments();

            // v1's record goes, exactly once.
            verify(deploymentStore, times(1)).deleteDeploymentInfo("production", "agent1", 1);
            // v2 must survive and still deploy. Asserting only the v1 delete would let a
            // regression that removes the live sibling too slip through, so pin the
            // negative: no delete of version 2, in any environment, by either method.
            verify(deploymentStore, never()).deleteDeploymentInfo(any(), any(), eq(2));
            verify(deploymentStore, never()).deleteDeploymentInfos(any());
            verify(agentFactory).deployAgent(Environment.production, "agent1", 2, null);
            verify(agentFactory, never()).deployAgent(any(), eq("agent1"), eq(1), any());
        }

        @Test
        @DisplayName("skips agents with null agentId")
        void skipsNullAgentId() throws Exception {
            var info = new DeploymentInfo();
            info.setEnvironment(Environment.production);
            info.setAgentId(null);
            info.setAgentVersion(1);

            when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed))
                    .thenReturn(List.of(info));

            management.checkDeployments();

            verify(agentFactory, never()).deployAgent(any(), any(), anyInt(), any());
        }

        @Test
        @DisplayName("skips agents with null version")
        void skipsNullVersion() throws Exception {
            var info = new DeploymentInfo();
            info.setEnvironment(Environment.production);
            info.setAgentId("agent1");
            info.setAgentVersion(null);

            when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed))
                    .thenReturn(List.of(info));

            management.checkDeployments();

            verify(agentFactory, never()).deployAgent(any(), any(), anyInt(), any());
        }

        @Test
        @DisplayName("does not re-deploy already deployed agents")
        void doesNotRedeploy() throws Exception {
            var info = new DeploymentInfo();
            info.setEnvironment(Environment.production);
            info.setAgentId("agent1");
            info.setAgentVersion(1);

            when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed))
                    .thenReturn(List.of(info));
            servedReady("agent1", 1);

            // First call deploys
            management.checkDeployments();
            verify(agentFactory, times(1)).deployAgent(any(), any(), anyInt(), any());

            // Second call should not re-deploy
            management.checkDeployments();
            verify(agentFactory, times(1)).deployAgent(any(), any(), anyInt(), any());
        }

        @Test
        @DisplayName("handles ResourceStoreException gracefully")
        void handlesStoreException() throws Exception {
            when(deploymentStore.readReadableDeploymentInfos(any()))
                    .thenThrow(new IResourceStore.ResourceStoreException("DB error"));

            assertDoesNotThrow(() -> management.checkDeployments());
        }

        @Test
        @DisplayName("handles deploy failure gracefully")
        void handlesDeployFailure() throws Exception {
            var info = new DeploymentInfo();
            info.setEnvironment(Environment.production);
            info.setAgentId("agent1");
            info.setAgentVersion(1);

            when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed))
                    .thenReturn(List.of(info));
            doThrow(new IllegalStateException("Access denied"))
                    .when(agentFactory).deployAgent(any(), any(), anyInt(), any());

            assertDoesNotThrow(() -> management.checkDeployments());
        }

        @Test
        @DisplayName("marks stale deployment as undeployed when ResourceNotFoundException")
        void marksStaleDeployment() throws Exception {
            var info = new DeploymentInfo();
            info.setEnvironment(Environment.production);
            info.setAgentId("agent1");
            info.setAgentVersion(1);

            when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed))
                    .thenReturn(List.of(info));

            var rnfe = new IResourceStore.ResourceNotFoundException("Not found");
            doThrow(new IllegalStateException("Wrapped", rnfe))
                    .when(agentFactory).deployAgent(any(), any(), anyInt(), any());

            management.checkDeployments();

            verify(deploymentStore).setDeploymentInfo(
                    eq("production"), eq("agent1"), eq(1),
                    eq(DeploymentInfo.DeploymentStatus.undeployed));
        }
    }

    @Nested
    @DisplayName("checkDeployments — Task 15: inert hitlConfig lint")
    class InertHitlConfigDeployLintTests {

        private void stubDeploymentOf(String agentId, int version) throws Exception {
            var info = new DeploymentInfo();
            info.setEnvironment(Environment.production);
            info.setAgentId(agentId);
            info.setAgentVersion(version);

            when(deploymentStore.readReadableDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed))
                    .thenReturn(List.of(info));
        }

        private AgentConfiguration agentWithHitlConfig(AgentConfiguration.HitlConfig hitlConfig, URI... workflowUris) {
            var agentConfiguration = new AgentConfiguration();
            agentConfiguration.setHitlConfig(hitlConfig);
            agentConfiguration.setWorkflows(List.of(workflowUris));
            return agentConfiguration;
        }

        private WorkflowConfiguration behaviorWorkflow(URI ruleSetUri) {
            var step = new WorkflowConfiguration.WorkflowStep();
            step.setType(URI.create("eddi://ai.labs.behavior"));
            step.setConfig(Map.of("uri", ruleSetUri.toString()));

            var workflowConfiguration = new WorkflowConfiguration();
            workflowConfiguration.setWorkflowSteps(List.of(step));
            return workflowConfiguration;
        }

        private RuleSetConfiguration ruleSetWithActions(String... actions) {
            var rule = new RuleConfiguration();
            rule.setName("r1");
            rule.setActions(List.of(actions));

            var group = new RuleGroupConfiguration();
            group.setRules(List.of(rule));

            var ruleSetConfiguration = new RuleSetConfiguration();
            ruleSetConfiguration.setBehaviorGroups(List.of(group));
            return ruleSetConfiguration;
        }

        @Test
        @DisplayName("no hitlConfig -> workflow/ruleset stores are never consulted, even though the agent has workflows")
        void noHitlConfigSkipsLint() throws Exception {
            stubDeploymentOf("agent1", 1);
            var workflowUri = URI.create("eddi://ai.labs.workflow/workflowstore/workflows/aaaaaaaaaaaaaaaaaaaaaaaa?version=1");
            var agentConfiguration = agentWithHitlConfig(null, workflowUri);
            when(agentStore.read("agent1", 1)).thenReturn(agentConfiguration);

            management.checkDeployments();

            verify(workflowStore, never()).read(any(), any());
            verify(ruleSetStore, never()).read(any(), any());
        }

        @Test
        @DisplayName("hitlConfig set, no ruleset emits PAUSE_CONVERSATION, no requireApproval -> deployment still succeeds (non-fatal)")
        void inertHitlConfigDoesNotBlockDeployment() throws Exception {
            stubDeploymentOf("agent1", 1);
            var workflowUri = URI.create("eddi://ai.labs.workflow/workflowstore/workflows/aaaaaaaaaaaaaaaaaaaaaaaa?version=1");
            var ruleSetUri = URI.create("eddi://ai.labs.rules/rulestore/rulesets/bbbbbbbbbbbbbbbbbbbbbbbb?version=1");

            var agentConfiguration = agentWithHitlConfig(new AgentConfiguration.HitlConfig(), workflowUri);
            when(agentStore.read("agent1", 1)).thenReturn(agentConfiguration);
            when(workflowStore.read("aaaaaaaaaaaaaaaaaaaaaaaa", 1)).thenReturn(behaviorWorkflow(ruleSetUri));
            when(ruleSetStore.read("bbbbbbbbbbbbbbbbbbbbbbbb", 1)).thenReturn(ruleSetWithActions("greet_user"));

            // Non-fatal: deployment must still be recorded even though the lint fires.
            management.checkDeployments();

            verify(agentFactory).deployAgent(Environment.production, "agent1", 1, null);
        }

        @Test
        @DisplayName("hitlConfig set AND a ruleset emits PAUSE_CONVERSATION -> ruleset store is still consulted but deploy proceeds normally")
        void rulesetEmittingPauseStillDeploys() throws Exception {
            stubDeploymentOf("agent1", 1);
            var workflowUri = URI.create("eddi://ai.labs.workflow/workflowstore/workflows/aaaaaaaaaaaaaaaaaaaaaaaa?version=1");
            var ruleSetUri = URI.create("eddi://ai.labs.rules/rulestore/rulesets/bbbbbbbbbbbbbbbbbbbbbbbb?version=1");

            var agentConfiguration = agentWithHitlConfig(new AgentConfiguration.HitlConfig(), workflowUri);
            when(agentStore.read("agent1", 1)).thenReturn(agentConfiguration);
            when(workflowStore.read("aaaaaaaaaaaaaaaaaaaaaaaa", 1)).thenReturn(behaviorWorkflow(ruleSetUri));
            when(ruleSetStore.read("bbbbbbbbbbbbbbbbbbbbbbbb", 1))
                    .thenReturn(ruleSetWithActions(IConversation.PAUSE_CONVERSATION));

            management.checkDeployments();

            verify(agentFactory).deployAgent(Environment.production, "agent1", 1, null);
            verify(ruleSetStore).read("bbbbbbbbbbbbbbbbbbbbbbbb", 1);
        }

        @Test
        @DisplayName("hitlConfig set with requireApproval configured -> no ruleset lookup needed to avoid the warning, deploy proceeds")
        void requireApprovalConfiguredStillDeploys() throws Exception {
            stubDeploymentOf("agent1", 1);
            var toolApprovals = new ToolApprovalsConfig();
            toolApprovals.setRequireApproval(List.of("mcp:*"));
            var hitlConfig = new AgentConfiguration.HitlConfig();
            hitlConfig.setToolApprovals(toolApprovals);

            var agentConfiguration = agentWithHitlConfig(hitlConfig);
            when(agentStore.read("agent1", 1)).thenReturn(agentConfiguration);

            management.checkDeployments();

            verify(agentFactory).deployAgent(Environment.production, "agent1", 1, null);
        }

        @Test
        @DisplayName("agentStore lookup failure during lint does not prevent deployment from being recorded")
        void agentStoreLookupFailureIsNonFatal() throws Exception {
            stubDeploymentOf("agent1", 1);
            when(agentStore.read("agent1", 1)).thenThrow(new RuntimeException("boom"));

            assertDoesNotThrow(() -> management.checkDeployments());

            verify(agentFactory).deployAgent(Environment.production, "agent1", 1, null);
        }
    }

    @Nested
    @DisplayName("autoDeployAgents")
    class AutoDeployTests {

        @Test
        @DisplayName("runs migrations before deployment")
        void runsMigrations() throws Exception {
            when(deploymentStore.readReadableDeploymentInfos(any())).thenReturn(List.of());

            // migrationManager.startMigrationIfFirstTimeRun runs the callback
            doAnswer(inv -> {
                IMigrationManager.IMigrationFinished callback = inv.getArgument(0);
                callback.onComplete();
                return null;
            }).when(migrationManager).startMigrationIfFirstTimeRun(any());

            management.autoDeployAgents();

            verify(v6RenameMigration).runIfNeeded();
            verify(v6QuteMigration).runIfNeeded();
            verify(migrationManager).startMigrationIfFirstTimeRun(any());
        }

        @Test
        @DisplayName("runs the legacy properties migration after the rename and before readiness, on the sweep thread")
        @SuppressWarnings("unchecked")
        void runsPropertiesMigrationBeforeReadiness() throws Exception {
            when(deploymentStore.readReadableDeploymentInfos(any())).thenReturn(List.of());
            PropertiesMigrationService propertiesMigration = mock(PropertiesMigrationService.class);
            Instance<PropertiesMigrationService> instance = mock(Instance.class);
            when(instance.isResolvable()).thenReturn(true);
            when(instance.get()).thenReturn(propertiesMigration);
            management.propertiesMigrationInstance = instance;
            doAnswer(inv -> {
                IMigrationManager.IMigrationFinished callback = inv.getArgument(0);
                callback.onComplete();
                return null;
            }).when(migrationManager).startMigrationIfFirstTimeRun(any());

            management.autoDeployAgents();

            var order = inOrder(v6RenameMigration, propertiesMigration, migrationManager, agentsReadiness);
            order.verify(v6RenameMigration).runIfNeeded();
            order.verify(propertiesMigration).runIfNeeded();
            order.verify(migrationManager).startMigrationIfFirstTimeRun(any());
            order.verify(agentsReadiness).setAgentsReadiness(true);
        }

        @Test
        @DisplayName("a failing properties migration does not stop the deployment")
        @SuppressWarnings("unchecked")
        void failingPropertiesMigrationDoesNotBlockDeployment() throws Exception {
            when(deploymentStore.readReadableDeploymentInfos(any())).thenReturn(List.of());
            PropertiesMigrationService propertiesMigration = mock(PropertiesMigrationService.class);
            doThrow(new IllegalStateException("boom")).when(propertiesMigration).runIfNeeded();
            Instance<PropertiesMigrationService> instance = mock(Instance.class);
            when(instance.isResolvable()).thenReturn(true);
            when(instance.get()).thenReturn(propertiesMigration);
            management.propertiesMigrationInstance = instance;

            management.autoDeployAgents();

            verify(migrationManager).startMigrationIfFirstTimeRun(any());
        }
    }

    @Nested
    @DisplayName("endOldConversationsWithOldAgents — Finding #7")
    class IdleSweepHitlTests {

        @Test
        @DisplayName("skips AWAITING_HUMAN conversations (no raw ENDED write)")
        void skipsPausedConversations() throws Exception {
            var paused = snapshot("conv-paused", ConversationState.AWAITING_HUMAN);

            when(conversationMemoryStore.loadOpenConversationActivity(eq("agent1"), eq(1), isNull(), anyInt()))
                    .thenReturn(List.of(paused));

            invokeEndOldConversations("agent1", 1);

            // A paused conversation must never be force-ENDed by the idle sweep.
            verify(conversationMemoryStore, never())
                    .setConversationState(eq("conv-paused"), any());
            // And its descriptor is never even read (we short-circuit before that).
            verify(documentDescriptorStore, never()).readDescriptor(eq("agent1"), eq(1));
        }

        @Test
        @DisplayName("Task 14/3: skips a PENDING TOOL_CALL pause identically — the spare check only reads "
                + "ConversationState, never hitlPauseType, so undeploy is allowed the same way for both pause flavors")
        void skipsPausedToolCallConversation() throws Exception {
            // The sweep reads only the state: a tool-call pause looks exactly like a rule
            // pause to it, whatever the pending batch holds.
            var toolPaused = snapshot("conv-tool-paused", ConversationState.AWAITING_HUMAN);

            when(conversationMemoryStore.loadOpenConversationActivity(eq("agent1"), eq(1), isNull(), anyInt()))
                    .thenReturn(List.of(toolPaused));

            invokeEndOldConversations("agent1", 1);

            // Same guarantee as the RULE-pause variant: never force-ENDed, descriptor
            // never read — the pending tool-call batch survives the sweep untouched so
            // a later redeploy + resume can still process it.
            verify(conversationMemoryStore, never())
                    .setConversationState(eq("conv-tool-paused"), any());
            verify(documentDescriptorStore, never()).readDescriptor(eq("agent1"), eq(1));
        }
    }

    private static ConversationActivitySummary snapshot(
                                                        String id,
                                                        ConversationState state) {
        return new ConversationActivitySummary(id, state, "agent1", 1, null);
    }

    /**
     * The registry holding the agent READY, as after a successful deploy: the sweep
     * keeps a row tracked only while the registry does.
     */
    private void servedReady(String agentId, int version) throws Exception {
        IAgent served = mock(IAgent.class);
        when(served.getAgentId()).thenReturn(agentId);
        when(served.getAgentVersion()).thenReturn(version);
        when(served.getDeploymentStatus()).thenReturn(Deployment.Status.READY);
        when(agentFactory.getAllDeployedAgents(Environment.production)).thenReturn(List.of(served));
    }

    private void invokeEndOldConversations(String agentId, Integer agentVersion) throws Exception {
        var m = AgentDeploymentManagement.class.getDeclaredMethod(
                "endOldConversationsWithOldAgents", String.class, Integer.class);
        m.setAccessible(true);
        m.invoke(management, agentId, agentVersion);
    }
}
