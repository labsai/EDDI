/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.engine.model.AgentDeploymentStatus;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.engine.security.LegacyChannelAuthorPolicy;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.channels.rest.RestChannelIntegrationStore;
import ai.labs.eddi.configs.migration.LegacyConnectorApprovals;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.audit.rest.AdminActionRecorder;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.engine.memory.model.ConversationActivitySummary;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.rest.IRestConversationStore;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.model.DeploymentFailure;
import ai.labs.eddi.engine.runtime.IAgent;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.runtime.IRuntime;
import ai.labs.eddi.engine.runtime.internal.IDeploymentListener;
import ai.labs.eddi.engine.runtime.service.ServiceException;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import io.quarkus.security.ForbiddenException;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.InternalServerErrorException;
import jakarta.ws.rs.ServiceUnavailableException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.mockito.ArgumentCaptor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import ai.labs.eddi.engine.tenancy.QuotaExceededException;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import ai.labs.eddi.engine.tenancy.model.AgentSlotReservation;
import java.util.ArrayList;
import java.util.Arrays;
import java.net.URI;
import java.util.Date;

import java.util.List;
import java.util.concurrent.*;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.anyInt;

/**
 * Unit tests for {@link RestAgentAdministration}.
 */
class RestAgentAdministrationTest {

    private IRuntime runtime;
    private IAgentFactory agentFactory;
    private IAgentStore agentStore;
    private IDeploymentStore deploymentStore;
    private IConversationMemoryStore conversationMemoryStore;
    private IRestConversationStore restConversationStore;
    private IDocumentDescriptorStore documentDescriptorStore;
    private IDeploymentListener deploymentListener;
    private IScheduleStore scheduleStore;
    private TenantQuotaService tenantQuotaService;
    private RestAgentAdministration restAgentAdmin;
    private ResourceAccessGuard resourceAccessGuard;

    @BeforeEach
    void setUp() throws Exception {
        runtime = mock(IRuntime.class);
        agentFactory = mock(IAgentFactory.class);
        deploymentStore = mock(IDeploymentStore.class);
        conversationMemoryStore = mock(IConversationMemoryStore.class);
        restConversationStore = mock(IRestConversationStore.class);
        documentDescriptorStore = mock(IDocumentDescriptorStore.class);
        deploymentListener = mock(IDeploymentListener.class);
        scheduleStore = mock(IScheduleStore.class);
        tenantQuotaService = mock(TenantQuotaService.class);
        // Quota gate transparent by default so the existing deploy assertions are
        // unaffected; the gate itself is covered by RestAgentAdministrationQuotaTest.
        lenient().when(deploymentStore.readDeploymentInfos(any())).thenReturn(List.of());
        lenient().when(agentFactory.getAllLatestAgents(any())).thenReturn(List.of());
        lenient().when(tenantQuotaService.reserveAgentSlot(any(), any())).thenReturn(AgentSlotReservation.NOT_NEEDED);
        agentStore = mock(IAgentStore.class);
        // Everything visible by default, as with workspaces off; the scoping itself is
        // covered in GetDeploymentStatuses below.
        resourceAccessGuard = mock(ResourceAccessGuard.class);
        lenient().when(resourceAccessGuard.currentLevel(any())).thenReturn(AccessLevel.OWN);
        restAgentAdmin = new RestAgentAdministration(runtime, agentFactory, agentStore, deploymentStore,
                conversationMemoryStore, restConversationStore, documentDescriptorStore,
                deploymentListener, scheduleStore, tenantQuotaService, resourceAccessGuard);
    }

    @Nested
    @DisplayName("deployAgent")
    class DeployAgent {

        @Test
        @DisplayName("a legacy Slack connector's groupId needs the deployer's USE on that group")
        @SuppressWarnings("removal")
        void legacyConnectorGroupNeedsUse() throws Exception {
            var connector = new AgentConfiguration.ChannelConnector();
            connector.setType(URI.create("slack"));
            connector.setConfig(Map.of("channelId", "C1", "groupId", "foreign-group"));
            var config = new AgentConfiguration();
            config.setChannels(List.of(connector));
            when(agentStore.read("agent-1", 1)).thenReturn(config);
            doThrow(new ForbiddenException("no")).when(resourceAccessGuard).requireUseAccess("foreign-group", "group");

            assertThrows(ForbiddenException.class, () -> restAgentAdmin.deployAgent(Deployment.Environment.production, "agent-1", 1, true, false));
            verify(runtime, never()).submitCallable(any(Callable.class), any());
        }

        @SuppressWarnings("removal")
        private AgentConfiguration withConnector(String channelId) {
            var connector = new AgentConfiguration.ChannelConnector();
            connector.setType(URI.create("slack"));
            connector.setConfig(Map.of("channelId", channelId, "botToken", "xoxb-b", "signingSecret", "b-known-secret-0123456789"));
            var config = new AgentConfiguration();
            config.setChannels(List.of(connector));
            return config;
        }

        @SuppressWarnings("unchecked")
        private RestChannelIntegrationStore deployedBy(boolean administrator) {
            var rules = mock(RestChannelIntegrationStore.class);
            restAgentAdmin.channelIntegrations = mock(Instance.class);
            when(restAgentAdmin.channelIntegrations.get()).thenReturn(rules);
            var caller = mock(SecurityIdentity.class);
            when(caller.hasRole("eddi-admin")).thenReturn(administrator);
            restAgentAdmin.legacyConnectorApprovals = mock(LegacyConnectorApprovals.class);
            restAgentAdmin.legacyChannelAuthorPolicy = new LegacyChannelAuthorPolicy(caller, true);
            when(runtime.submitCallable(any(Callable.class), any())).thenReturn(CompletableFuture.completedFuture(null));
            return rules;
        }

        /** Production deployment with the outcome {@code status}, waited for. */
        private Response deployed(Deployment.Status status, boolean approveChannels) throws Exception {
            when(runtime.submitCallable(any(Callable.class), any())).thenAnswer(inv -> {
                var run = new FutureTask<>((Callable<?>) inv.getArgument(0));
                run.run();
                return run;
            });
            var agent = mock(IAgent.class);
            when(agent.getDeploymentStatus()).thenReturn(status);
            when(agentFactory.getAgent(Deployment.Environment.production, "agent-1", 1))
                    .thenReturn(status == Deployment.Status.IN_PROGRESS ? agent : null, agent);
            doAnswer(inv -> {
                inv.getArgument(3, IAgentFactory.DeploymentProcess.class).completed(status);
                return null;
            }).when(agentFactory).deployAgent(any(), any(), any(), any());
            return restAgentAdmin.deployAgent(Deployment.Environment.production, "agent-1", 1, true, true, approveChannels);
        }

        @Test
        @DisplayName("a deployment approves no legacy Slack connector by itself, an administrator's neither, and says how to")
        void noApprovalWithoutAsking() throws Exception {
            when(agentStore.read("agent-1", 1)).thenReturn(withConnector("CATTACK01"));
            for (boolean administrator : new boolean[]{true, false}) {
                var rules = deployedBy(administrator);
                // Only an administrator's request counts.
                var response = deployed(Deployment.Status.READY, !administrator);
                assertEquals(RestAgentAdministration.LEGACY_CHANNEL_NOT_APPROVED, response.getHeaderString(RestAgentAdministration.WARNINGS_HEADER));
                assertTrue(String.valueOf(((Map<?, ?>) response.getEntity()).get("warnings")).contains("approveChannels=true"));
                verify(restAgentAdmin.legacyConnectorApprovals, never()).approve(any(), any());
                // The migrated agent: its integration serves the channel.
                when(rules.hasSlackIntegrationFor("CATTACK01")).thenReturn(true);
                assertNull(deployed(Deployment.Status.READY, false).getHeaderString(RestAgentAdministration.WARNINGS_HEADER));
            }
        }

        @Test
        @DisplayName("an administrator who asks for it approves the connector, once the deployment has succeeded")
        void approvalOnRequest() throws Exception {
            when(agentStore.read("agent-1", 1)).thenReturn(withConnector("CATTACK01"));
            var settings = withConnector("CATTACK01").getChannels().get(0).getConfig();
            deployedBy(true);
            var approvals = restAgentAdmin.legacyConnectorApprovals;

            restAgentAdmin.deployAgent(Deployment.Environment.test, "agent-1", 1, true, false, true);
            var adminActions = mock(AdminActionRecorder.class);
            when(adminActions.caller()).thenReturn("admin-ann");
            restAgentAdmin.adminActions = adminActions;
            // IN_PROGRESS: somebody else is deploying this version, without asking.
            for (var notInService : List.of(Deployment.Status.ERROR, Deployment.Status.IN_PROGRESS)) {
                var response = deployed(notInService, true);
                assertEquals(RestAgentAdministration.LEGACY_CHANNEL_NOT_APPROVED, response.getHeaderString(RestAgentAdministration.WARNINGS_HEADER));
                assertTrue(String.valueOf(((Map<?, ?>) response.getEntity()).get("warnings")).contains("again with approveChannels=true"));
            }
            verify(approvals, never()).approve(any(), any());
            verify(adminActions, never()).recordChannelApproval(any(), any(), any(), any(), any());

            when(approvals.approve("agent-1", settings)).thenReturn(true);
            var response = deployed(Deployment.Status.READY, true);
            verify(adminActions).recordChannelApproval("admin-ann", "agent-1", 1, "CATTACK01", "RestAgentAdministration#deployAgent");
            assertEquals(RestAgentAdministration.LEGACY_CHANNEL_APPROVED, response.getHeaderString(RestAgentAdministration.WARNINGS_HEADER));
            verify(approvals).approve("agent-1", settings);

            when(approvals.isApproved("agent-1", settings)).thenReturn(true);
            assertNull(deployed(Deployment.Status.READY, true).getHeaderString(RestAgentAdministration.WARNINGS_HEADER), "said once");
        }

        @Test
        @DisplayName("a deployment the quota refuses approves nothing")
        void quotaRefusalApprovesNothing() throws Exception {
            when(agentStore.read("agent-1", 1)).thenReturn(withConnector("C1"));
            deployedBy(true);
            when(tenantQuotaService.reserveAgentSlot(any(), any())).thenThrow(new QuotaExceededException("full"));
            assertThrows(QuotaExceededException.class, () -> deployed(Deployment.Status.READY, true));
            verify(restAgentAdmin.legacyConnectorApprovals, never()).approve(any(), any());
        }

        @Test
        @DisplayName("without authorization every production deployment approves")
        void approvalWithoutAuthorization() throws Exception {
            when(agentStore.read("agent-1", 1)).thenReturn(withConnector("C1"));
            deployedBy(false);
            restAgentAdmin.legacyChannelAuthorPolicy = new LegacyChannelAuthorPolicy(null, false);
            deployed(Deployment.Status.READY, false);
            verify(restAgentAdmin.legacyConnectorApprovals).approve(eq("agent-1"), any());
        }

        @Test
        @DisplayName("a connector whose author can change its bot token is not approved, and the answer names the way out")
        void barredConnector() throws Exception {
            when(agentStore.read("agent-1", 1)).thenReturn(withConnector("C1"));
            deployedBy(true);
            when(restAgentAdmin.legacyConnectorApprovals.isBarred(any())).thenReturn(true);
            var response = deployed(Deployment.Status.READY, true);
            assertEquals(RestAgentAdministration.LEGACY_CHANNEL_NOT_APPROVED, response.getHeaderString(RestAgentAdministration.WARNINGS_HEADER));
            assertTrue(String.valueOf(((Map<?, ?>) response.getEntity()).get("warnings")).contains("platformConfig.teamId"));
            verify(restAgentAdmin.legacyConnectorApprovals, never()).approve(any(), any());
        }

        @Test
        @DisplayName("an approval that could not be read refuses the deployment: 503; one that could not be stored is said beside READY")
        void approvalStoreFails() throws Exception {
            when(agentStore.read("agent-1", 1)).thenReturn(withConnector("C1"));
            deployedBy(true);
            var approvals = restAgentAdmin.legacyConnectorApprovals;
            when(approvals.approve(any(), any())).thenThrow(new IllegalStateException("not stored"));
            var response = deployed(Deployment.Status.READY, true);
            var body = (Map<?, ?>) response.getEntity();
            assertEquals("READY", body.get("status"));
            assertEquals(RestAgentAdministration.LEGACY_CHANNEL_NOT_APPROVED, response.getHeaderString(RestAgentAdministration.WARNINGS_HEADER));
            assertTrue(String.valueOf(body.get("warnings")).contains("again with approveChannels=true"));

            when(approvals.mayServe(any(), any())).thenThrow(new IllegalStateException("down"));
            assertThrows(ServiceUnavailableException.class, () -> deployed(Deployment.Status.READY, false));
        }

        @Test
        @DisplayName("should return 202 Accepted when not waiting")
        void returns202WhenNotWaiting() throws Exception {
            when(agentFactory.getAgent(any(), anyString(), anyInt())).thenReturn(null);
            when(runtime.submitCallable(any(Callable.class), any()))
                    .thenReturn(CompletableFuture.completedFuture(null));

            Response response = restAgentAdmin.deployAgent(
                    Deployment.Environment.test, "agent-1", 1, true, false);

            assertEquals(202, response.getStatus());
        }

        @Test
        @DisplayName("should return 200 with status when waiting for completion")
        void returns200WhenWaiting() throws Exception {
            var agent = mock(IAgent.class);
            when(agent.getDeploymentStatus()).thenReturn(Deployment.Status.READY);
            when(agentFactory.getAgent(any(), anyString(), anyInt())).thenReturn(agent);
            when(runtime.submitCallable(any(Callable.class), any()))
                    .thenReturn(CompletableFuture.completedFuture(null));

            Response response = restAgentAdmin.deployAgent(
                    Deployment.Environment.test, "agent-1", 1, true, true);

            assertEquals(200, response.getStatus());
            @SuppressWarnings("unchecked")
            var body = (Map<String, Object>) response.getEntity();
            assertEquals("READY", body.get("status"));
        }

        @Test
        @DisplayName("should throw InternalServerError on exception")
        void throwsOnException() throws Exception {
            when(agentFactory.getAgent(any(), anyString(), anyInt()))
                    .thenThrow(new ServiceException("DB error"));
            when(runtime.submitCallable(any(Callable.class), any()))
                    .thenReturn(CompletableFuture.completedFuture(null));

            assertThrows(InternalServerErrorException.class,
                    () -> restAgentAdmin.deployAgent(
                            Deployment.Environment.test, "agent-1", 1, true, true));
        }

        @Test
        @DisplayName("an agent that does not exist is a 404, not an accepted deploy")
        void unknownAgentIsNotFound() throws Exception {
            when(agentStore.read("no-such-agent", 1))
                    .thenThrow(new IResourceStore.ResourceNotFoundException("no such agent"));

            assertThrows(IResourceStore.ResourceNotFoundException.class,
                    () -> restAgentAdmin.deployAgent(
                            Deployment.Environment.test, "no-such-agent", 1, true, false));

            // Nothing was queued: answering 202 and then failing on the runtime
            // executor is precisely the shape this replaces, because no status code
            // can reach the caller from there.
            verify(runtime, never()).submitCallable(any(Callable.class), any());
        }

        @Test
        @DisplayName("an id the datastore cannot parse is a 404 in EDDI's words, not the driver's")
        void unparseableAgentIdIsNotFound() throws Exception {
            // The MongoDB driver rejects a non-hex or wrong-length id before any
            // lookup: "state should be: hexString has 24 characters". Surfacing that
            // blames the wrong thing and names the datastore behind the API.
            when(agentStore.read("agent-abc-123", 1))
                    .thenThrow(new IllegalArgumentException("state should be: hexString has 24 characters"));

            var thrown = assertThrows(IResourceStore.ResourceNotFoundException.class,
                    () -> restAgentAdmin.deployAgent(
                            Deployment.Environment.test, "agent-abc-123", 1, true, false));

            assertTrue(thrown.getMessage().contains("agent-abc-123"),
                    "the message must name the id that was not found: " + thrown.getMessage());
            assertFalse(thrown.getMessage().contains("hexString"),
                    "the driver's wording must not reach the caller: " + thrown.getMessage());
            verify(runtime, never()).submitCallable(any(Callable.class), any());
        }

        @Test
        @DisplayName("a store outage does not masquerade as a missing agent, and is not deployed unchecked: 503, not 404")
        void storeOutageIsRetryableNotMissing() throws Exception {
            when(agentStore.read("agent-1", 1))
                    .thenThrow(new IResourceStore.ResourceStoreException("mongo down"));

            // The legacy channel-group check cannot read the configuration, so it fails
            // closed - as a retryable 503, never as the 404 of a missing agent.
            assertThrows(ServiceUnavailableException.class, () -> restAgentAdmin.deployAgent(
                    Deployment.Environment.test, "agent-1", 1, true, false));
            verify(runtime, never()).submitCallable(any(Callable.class), any());
        }
    }

    @Nested
    @DisplayName("undeployAgent")
    class UndeployAgent {

        @Test
        @DisplayName("should return 202 when no active conversations")
        void returns202WhenNoActiveConversations() throws Exception {
            when(conversationMemoryStore.getActiveConversationCount("agent-1", 1))
                    .thenReturn(0L);
            when(runtime.submitCallable(any(Callable.class), any()))
                    .thenReturn(CompletableFuture.completedFuture(null));

            Response response = restAgentAdmin.undeployAgent(
                    Deployment.Environment.test, "agent-1", 1, false, false);

            assertEquals(202, response.getStatus());
        }

        @Test
        @DisplayName("should return 409 Conflict when active conversations exist and not forcing")
        void returns409WithActiveConversations() throws Exception {
            when(conversationMemoryStore.getActiveConversationCount("agent-1", 1))
                    .thenReturn(5L);

            Response response = restAgentAdmin.undeployAgent(
                    Deployment.Environment.test, "agent-1", 1, false, false);

            assertEquals(409, response.getStatus());
        }

        @Test
        @DisplayName("should end conversations and undeploy when force=true")
        void endsConversationsWhenForced() throws Exception {
            when(conversationMemoryStore.getActiveConversationCount("agent-1", 1))
                    .thenReturn(3L)
                    .thenReturn(0L); // After ending
            when(conversationMemoryStore.loadOpenConversationActivity(eq("agent-1"), eq(1), isNull(), anyInt()))
                    .thenReturn(List.of(new ConversationActivitySummary("c1c1c1c1c1c1c1c1c1c1c1c1", ConversationState.READY, "agent-1", 1, null)));
            when(runtime.submitCallable(any(Callable.class), any()))
                    .thenReturn(CompletableFuture.completedFuture(null));

            Response response = restAgentAdmin.undeployAgent(
                    Deployment.Environment.test, "agent-1", 1, true, false);

            assertEquals(202, response.getStatus());
            var ended = ArgumentCaptor.forClass(List.class);
            verify(restConversationStore).endActiveConversations(ended.capture(), eq(IConversationService.END_REASON_AGENT_VERSION_RETIRED));
            assertEquals(1, ended.getValue().size());
            // The /active listing reads a descriptor per conversation for a field undeploy
            // never uses; undeploy must list from the store projection instead.
            verify(restConversationStore, never()).getActiveConversations(any(), any());
        }

        @Test
        @DisplayName("does not undeploy when some active conversation could not be ended")
        void doesNotUndeployWhenEndFailed() throws Exception {
            // The bulk end continues past a failed conversation and reports a 500;
            // undeploying on top of a conversation still open is what it must not do.
            when(conversationMemoryStore.getActiveConversationCount("agent-1", 1)).thenReturn(1L);
            when(restConversationStore.getActiveConversations("agent-1", 1)).thenReturn(List.of());
            when(restConversationStore.endActiveConversations(any(), any())).thenReturn(Response.serverError().build());

            assertThrows(InternalServerErrorException.class,
                    () -> restAgentAdmin.undeployAgent(Deployment.Environment.test, "agent-1", 1, true, false));
            verify(runtime, never()).submitCallable(any(Callable.class), any());
        }
    }

    @Nested
    @DisplayName("getDeploymentStatus")
    class GetDeploymentStatus {

        @Test
        @DisplayName("should return JSON status by default")
        void returnsJsonStatus() throws Exception {
            var agent = mock(IAgent.class);
            when(agent.getDeploymentStatus()).thenReturn(Deployment.Status.READY);
            when(agentFactory.getAgent(any(), anyString(), anyInt())).thenReturn(agent);

            Response response = restAgentAdmin.getDeploymentStatus(
                    Deployment.Environment.test, "agent-1", 1, null);

            assertEquals(200, response.getStatus());
        }

        @Test
        @DisplayName("should return text/plain when format=text")
        void returnsTextStatus() throws Exception {
            var agent = mock(IAgent.class);
            when(agent.getDeploymentStatus()).thenReturn(Deployment.Status.READY);
            when(agentFactory.getAgent(any(), anyString(), anyInt())).thenReturn(agent);

            Response response = restAgentAdmin.getDeploymentStatus(
                    Deployment.Environment.test, "agent-1", 1, "text");

            assertEquals(200, response.getStatus());
            assertEquals("READY", response.getEntity());
        }

        @Test
        @DisplayName("should return NOT_FOUND when agent is null")
        void returnsNotFoundForNullAgent() throws Exception {
            when(agentFactory.getAgent(any(), anyString(), anyInt())).thenReturn(null);

            Response response = restAgentAdmin.getDeploymentStatus(
                    Deployment.Environment.test, "agent-1", 1, "text");

            assertEquals(200, response.getStatus());
            assertEquals("NOT_FOUND", response.getEntity());
        }
    }

    @Nested
    @DisplayName("getDeploymentStatuses")
    class GetDeploymentStatuses {

        @Test
        @DisplayName("should return empty list when no agents deployed")
        void emptyList() throws Exception {
            when(agentFactory.getAllLatestAgents(any())).thenReturn(List.of());

            var result = restAgentAdmin.getDeploymentStatuses(Deployment.Environment.test);

            assertTrue(result.isEmpty());
        }

        @Test
        @DisplayName("should return sorted list of deployed agents")
        void returnsSortedList() throws Exception {
            var agent1 = mock(IAgent.class);
            when(agent1.getAgentId()).thenReturn("agent-1");
            when(agent1.getAgentVersion()).thenReturn(1);
            when(agent1.getDeploymentStatus()).thenReturn(Deployment.Status.READY);

            var desc1 = new DocumentDescriptor();
            desc1.setLastModifiedOn(new Date(1000));
            when(documentDescriptorStore.readDescriptor("agent-1", 1)).thenReturn(desc1);

            when(agentFactory.getAllLatestAgents(any())).thenReturn(List.of(agent1));

            var result = restAgentAdmin.getDeploymentStatuses(Deployment.Environment.test);

            assertEquals(1, result.size());
            assertEquals("agent-1", result.get(0).getAgentId());
        }

        @Test
        @DisplayName("should throw ISE on ServiceException")
        void throwsOnServiceException() throws Exception {
            when(agentFactory.getAllLatestAgents(any()))
                    .thenThrow(new ServiceException("DB fail"));

            assertThrows(InternalServerErrorException.class,
                    () -> restAgentAdmin.getDeploymentStatuses(Deployment.Environment.test));
        }

        private void deployed(String agentId, DocumentDescriptor descriptor) throws Exception {
            var agent = mock(IAgent.class);
            when(agent.getAgentId()).thenReturn(agentId);
            when(agent.getAgentVersion()).thenReturn(1);
            when(agent.getDeploymentStatus()).thenReturn(Deployment.Status.READY);
            when(documentDescriptorStore.readDescriptor(agentId, 1)).thenReturn(descriptor);
            var current = new ArrayList<>(agentFactory.getAllLatestAgents(Deployment.Environment.production));
            current.add(agent);
            when(agentFactory.getAllLatestAgents(any())).thenReturn(current);
        }

        @Test
        @DisplayName("drops agents the caller may not USE (MCP list_agents / discover_agents share this)")
        void dropsAgentsWithoutUse() throws Exception {
            var mine = new DocumentDescriptor();
            mine.setLastModifiedOn(new Date(2000));
            var theirs = new DocumentDescriptor();
            theirs.setLastModifiedOn(new Date(1000));
            deployed("mine", mine);
            deployed("theirs", theirs);
            when(resourceAccessGuard.currentLevel("theirs")).thenReturn(null);

            var result = restAgentAdmin.getDeploymentStatuses(Deployment.Environment.production);

            assertEquals(List.of("mine"), result.stream().map(AgentDeploymentStatus::getAgentId).toList());
        }

        @Test
        @DisplayName("redacts every descriptor it returns with the level decided on the current descriptor")
        void redactsDescriptors() throws Exception {
            var descriptor = new DocumentDescriptor();
            descriptor.setLastModifiedOn(new Date(1000));
            deployed("shared", descriptor);
            when(resourceAccessGuard.currentLevel("shared")).thenReturn(AccessLevel.USE);

            restAgentAdmin.getDeploymentStatuses(Deployment.Environment.production);

            verify(resourceAccessGuard).redactUnlessOwner(descriptor, AccessLevel.USE);
        }

        @Test
        @DisplayName("the serving version is the highest READY one: a refused newer version neither counts nor hides it")
        void servingDeployments() throws Exception {
            var v1 = registered("agent-1", 1, Deployment.Status.READY);
            var v2 = registered("agent-1", 2, Deployment.Status.READY);
            var v3 = registered("agent-1", 3, Deployment.Status.ERROR);
            var refused = registered("agent-2", 1, Deployment.Status.ERROR);
            when(agentFactory.getAllDeployedAgents(Deployment.Environment.production)).thenReturn(List.of(v3, v1, refused, v2));

            var result = restAgentAdmin.readServingDeployments(Deployment.Environment.production);

            assertEquals(1, result.size());
            assertEquals("agent-1", result.get(0).getAgentId());
            assertEquals(2, result.get(0).getAgentVersion());
        }

        private IAgent registered(String agentId, int version, Deployment.Status status) throws Exception {
            var agent = mock(IAgent.class);
            when(agent.getAgentId()).thenReturn(agentId);
            when(agent.getAgentVersion()).thenReturn(version);
            when(agent.getDeploymentStatus()).thenReturn(status);
            var descriptor = new DocumentDescriptor();
            descriptor.setLastModifiedOn(new Date(version));
            when(documentDescriptorStore.readDescriptor(agentId, version)).thenReturn(descriptor);
            return agent;
        }

        @Test
        @DisplayName("the unscoped reader for engine code neither filters nor redacts")
        void unscopedReaderIsRaw() throws Exception {
            var descriptor = new DocumentDescriptor();
            descriptor.setLastModifiedOn(new Date(1000));
            deployed("private", descriptor);
            when(resourceAccessGuard.currentLevel("private")).thenReturn(null);

            var result = restAgentAdmin.readAllDeploymentStatuses(Deployment.Environment.production);

            assertEquals(1, result.size());
            verify(resourceAccessGuard, never()).redactUnlessOwner(any(), any());
        }
    }

    // --- Deploy wait paths ---

    @Nested
    @DisplayName("deployAgent wait paths")
    class DeployAgentWait {

        @Test
        @DisplayName("should include error when future times out")
        void timeoutPath() throws Exception {
            var agent = mock(IAgent.class);
            when(agent.getDeploymentStatus()).thenReturn(Deployment.Status.IN_PROGRESS);
            when(agentFactory.getAgent(any(), anyString(), anyInt())).thenReturn(agent);

            // Use a mock Future that throws TimeoutException from get() —
            // CompletableFuture wraps exceptions in ExecutionException, which
            // would hit the wrong catch block
            @SuppressWarnings("unchecked")
            Future<Void> timeoutFuture = mock(Future.class);
            when(timeoutFuture.get(anyLong(), any(TimeUnit.class)))
                    .thenThrow(new TimeoutException("timed out"));
            when(runtime.submitCallable(any(Callable.class), any())).thenReturn(timeoutFuture);

            Response response = restAgentAdmin.deployAgent(
                    Deployment.Environment.test, "agent-1", 1, true, true);

            assertEquals(200, response.getStatus());
            @SuppressWarnings("unchecked")
            var body = (Map<String, Object>) response.getEntity();
            assertNotNull(body.get("status"));
            assertEquals("Deployment timed out", body.get("error"));
        }

        @Test
        @DisplayName("an agent in service after the wait: the answer says whether its deployment was recorded")
        void slowButInService() throws Exception {
            var agent = mock(IAgent.class);
            when(agent.getDeploymentStatus()).thenReturn(Deployment.Status.READY);
            when(agentFactory.getAgent(any(), anyString(), anyInt())).thenReturn(agent);
            @SuppressWarnings("unchecked")
            Future<String> deployment = mock(Future.class);
            when(runtime.submitCallable(any(Callable.class), any())).thenReturn(deployment);

            doThrow(new TimeoutException()).doReturn(null).when(deployment).get(anyLong(), any(TimeUnit.class));
            assertFalse(readyAnswer(true).containsKey("error"), "recorded in the meantime");

            doThrow(new TimeoutException()).doReturn("could not be recorded").when(deployment).get(anyLong(), any(TimeUnit.class));
            assertEquals("could not be recorded", readyAnswer(true).get("error"));

            doThrow(new TimeoutException()).doThrow(new ExecutionException(new IllegalStateException("database down")))
                    .when(deployment).get(anyLong(), any(TimeUnit.class));
            assertEquals("Deployment failed. Check server logs for details.", readyAnswer(true).get("error"));

            doThrow(new TimeoutException()).when(deployment).get(anyLong(), any(TimeUnit.class));
            String unknown = String.valueOf(readyAnswer(true).get("error"));
            assertTrue(unknown.contains("runs on this server"), unknown);
            assertTrue(unknown.contains("not confirmed yet"), unknown);
            assertFalse(readyAnswer(false).containsKey("error"), "a deployment without autoDeploy is never recorded");
        }

        @Test
        @DisplayName("an agent that is gone when it is read again is not said to run, whatever the recording says")
        void goneAfterTheWait() throws Exception {
            var agent = mock(IAgent.class);
            when(agent.getDeploymentStatus()).thenReturn(Deployment.Status.READY);
            @SuppressWarnings("unchecked")
            Future<String> deployment = mock(Future.class);
            when(runtime.submitCallable(any(Callable.class), any())).thenReturn(deployment);

            for (String recording : Arrays.asList(null, "Agent agent-1 v1 runs on this server, but could not be recorded", "never ends")) {
                doReturn(agent, (IAgent) null).when(agentFactory).getAgent(any(), anyString(), anyInt());
                var waits = doThrow(new TimeoutException());
                ("never ends".equals(recording) ? waits.doThrow(new TimeoutException()) : waits.doReturn(recording))
                        .when(deployment).get(anyLong(), any(TimeUnit.class));

                var body = (Map<?, ?>) restAgentAdmin.deployAgent(Deployment.Environment.test, "agent-1", 1, true, true).getEntity();

                assertEquals("NOT_FOUND", body.get("status"));
                String error = String.valueOf(body.get("error"));
                assertTrue(error.contains("is not in service"), error);
                assertFalse(error.contains("runs on this server"), error);
            }

            var failed = mock(IAgent.class);
            when(failed.getDeploymentStatus()).thenReturn(Deployment.Status.ERROR);
            when(failed.getDeploymentFailure()).thenReturn(DeploymentFailure.generic("the reason"));
            doReturn(agent, failed).when(agentFactory).getAgent(any(), anyString(), anyInt());
            doThrow(new TimeoutException()).when(deployment).get(anyLong(), any(TimeUnit.class));
            var body = (Map<?, ?>) restAgentAdmin.deployAgent(Deployment.Environment.test, "agent-1", 1, true, true).getEntity();
            assertEquals("the reason", body.get("error"));
        }

        @Test
        @DisplayName("an agent that is gone after a deployment that ended in time is not said to run; a failed deployment stays one")
        void goneAfterACompletedWait() throws Exception {
            String notRecorded = "Agent agent-1 v1 runs on this server, but could not be recorded";
            when(runtime.submitCallable(any(Callable.class), any())).thenReturn(CompletableFuture.completedFuture(notRecorded));
            doReturn(null).when(agentFactory).getAgent(any(), anyString(), anyInt());
            var gone = (Map<?, ?>) restAgentAdmin.deployAgent(Deployment.Environment.test, "agent-1", 1, true, true).getEntity();
            assertEquals("NOT_FOUND", gone.get("status"));
            assertTrue(String.valueOf(gone.get("error")).contains("is not in service"), String.valueOf(gone.get("error")));

            var failed = mock(IAgent.class);
            when(failed.getDeploymentStatus()).thenReturn(Deployment.Status.ERROR);
            when(failed.getDeploymentFailure()).thenReturn(DeploymentFailure.generic("the reason"));
            doReturn(failed).when(agentFactory).getAgent(any(), anyString(), anyInt());
            var error = (Map<?, ?>) restAgentAdmin.deployAgent(Deployment.Environment.test, "agent-1", 1, true, true).getEntity();
            assertEquals("the reason", error.get("error"));

            when(runtime.submitCallable(any(Callable.class), any())).thenReturn(CompletableFuture.failedFuture(new IllegalStateException("x")));
            doReturn(null).when(agentFactory).getAgent(any(), anyString(), anyInt());
            var never = (Map<?, ?>) restAgentAdmin.deployAgent(Deployment.Environment.test, "agent-1", 1, true, true).getEntity();
            assertEquals("Deployment failed. Check server logs for details.", never.get("error"));
        }

        private Map<?, ?> readyAnswer(boolean autoDeploy) {
            var body = (Map<?, ?>) restAgentAdmin.deployAgent(Deployment.Environment.test, "agent-1", 1, autoDeploy, true).getEntity();
            assertEquals("READY", body.get("status"));
            return body;
        }

        @Test
        @DisplayName("should include error when future fails with ExecutionException")
        void executionExceptionPath() throws Exception {
            var agent = mock(IAgent.class);
            when(agent.getDeploymentStatus()).thenReturn(Deployment.Status.ERROR);
            when(agentFactory.getAgent(any(), anyString(), anyInt())).thenReturn(agent);

            CompletableFuture<Void> failed = new CompletableFuture<>();
            failed.completeExceptionally(new RuntimeException("Deploy failed"));
            when(runtime.submitCallable(any(Callable.class), any())).thenReturn(failed);

            Response response = restAgentAdmin.deployAgent(
                    Deployment.Environment.test, "agent-1", 1, true, true);

            assertEquals(200, response.getStatus());
            @SuppressWarnings("unchecked")
            var body = (Map<String, Object>) response.getEntity();
            assertEquals("ERROR", body.get("status"));
            assertNotNull(body.get("error"));
        }
    }

    // --- Undeploy cascading ---

    @Nested
    @DisplayName("undeployAgent cascading versions")
    class UndeployAgentCascading {

        @Test
        @DisplayName("should undeploy multiple versions when cascading")
        void undeploysMultipleVersions() throws Exception {
            when(conversationMemoryStore.getActiveConversationCount(anyString(), anyInt()))
                    .thenReturn(0L);
            when(runtime.submitCallable(any(Callable.class), any()))
                    .thenReturn(CompletableFuture.completedFuture(null));
            var currentId = mock(IResourceStore.IResourceId.class);
            when(currentId.getVersion()).thenReturn(3);
            when(documentDescriptorStore.getCurrentResourceId("agent-1")).thenReturn(currentId);

            Response response = restAgentAdmin.undeployAgent(
                    Deployment.Environment.test, "agent-1", 3, false, true);

            assertEquals(202, response.getStatus());
            // Should submit 3 undeploy calls (versions 3, 2, 1)
            verify(runtime, times(3)).submitCallable(any(Callable.class), any());
        }

        @Test
        @DisplayName("should throw ISE on generic exception")
        void throwsOnException() throws Exception {
            when(conversationMemoryStore.getActiveConversationCount(anyString(), anyInt()))
                    .thenThrow(new RuntimeException("DB crash"));

            assertThrows(InternalServerErrorException.class,
                    () -> restAgentAdmin.undeployAgent(
                            Deployment.Environment.test, "agent-1", 1, false, false));
        }
    }

    @Nested
    @DisplayName("F5: getDeploymentStatus is gated like the listing")
    class GetDeploymentStatusGate {

        @Test
        @DisplayName("an agent the caller may not use is refused before anything is looked up")
        void refusesAnAgentTheCallerMayNotUse() throws Exception {
            doThrow(new ForbiddenException("no")).when(resourceAccessGuard).requireUseAccess("theirs", "agent");

            assertThrows(ForbiddenException.class,
                    () -> restAgentAdmin.getDeploymentStatus(Deployment.Environment.production, "theirs", 1, "json"));
            verify(agentFactory, never()).getAgent(any(), anyString(), anyInt());
        }

        @Test
        @DisplayName("an agent the caller may use is answered")
        void answersAnAgentTheCallerMayUse() throws Exception {
            Response response = restAgentAdmin.getDeploymentStatus(Deployment.Environment.production, "mine", 1, "json");

            assertEquals(200, response.getStatus());
            verify(resourceAccessGuard).requireUseAccess("mine", "agent");
        }
    }
}
