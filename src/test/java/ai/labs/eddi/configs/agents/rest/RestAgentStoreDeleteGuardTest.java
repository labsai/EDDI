/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.agents.rest;

import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.configs.agents.AgentCascadeService;
import ai.labs.eddi.configs.agents.AgentSigningService;
import ai.labs.eddi.configs.agents.CapabilityRegistryService;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.deployment.model.DeploymentInfo;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.rest.ResourceInUseGuard;
import ai.labs.eddi.configs.schema.IJsonSchemaCreator;
import ai.labs.eddi.configs.workflows.IRestWorkflowStore;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.ReferringVersions;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.model.ConversationActivitySummary;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.rest.RestConversationStore;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.security.spaces.CallerSpaces;
import ai.labs.eddi.engine.security.spaces.DescriptorAccess;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Deleting an agent with open conversations, through the real
 * {@link ResourceInUseGuard} the container injects (M6 of the 2026-11-18
 * review): nothing irreversible happens before every check that can still
 * refuse the delete has passed.
 */
@DisplayName("RestAgentStore — delete with open conversations")
class RestAgentStoreDeleteGuardTest {

    private static final String AGENT_ID = "aabbccddee1122334455";

    private IAgentStore agentStore;
    private IDeploymentStore deploymentStore;
    private IConversationMemoryStore conversations;
    private RestConversationStore restConversations;
    private IRestWorkflowStore restWorkflowStore;
    private RestAgentStore store;

    @BeforeEach
    void setUp() throws Exception {
        agentStore = mock(IAgentStore.class);
        deploymentStore = mock(IDeploymentStore.class);
        // One store, no replicas: the primary read answers what the ordinary one does.
        when(deploymentStore.readDeploymentInfosFromPrimary(any())).thenAnswer(call -> deploymentStore.readDeploymentInfos(call.getArgument(0)));
        conversations = mock(IConversationMemoryStore.class);
        restConversations = mock(RestConversationStore.class);
        var accessGuard = mock(ResourceAccessGuard.class);
        var guard = new ResourceInUseGuard(agentStore, mock(IWorkflowStore.class), deploymentStore, mock(IDocumentDescriptorStore.class),
                conversations, restConversations, accessGuard);
        var agentFactory = mock(IAgentFactory.class);
        when(agentFactory.getAllDeployedAgents(any())).thenReturn(List.of());
        restWorkflowStore = mock(IRestWorkflowStore.class);
        store = new RestAgentStore(agentStore, restWorkflowStore, mock(IDocumentDescriptorStore.class),
                mock(IJsonSchemaCreator.class), mock(IScheduleStore.class), mock(CapabilityRegistryService.class), deploymentStore,
                accessGuard, mock(AgentSigningService.class), agentFactory, "default", mock(AgentCascadeService.class), guard);

        // Version 1 is deployed and has an active conversation.
        var deployed = new DeploymentInfo();
        deployed.setAgentId(AGENT_ID);
        deployed.setAgentVersion(1);
        deployed.setEnvironment(Deployment.Environment.production);
        when(deploymentStore.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(deployed));
        when(conversations.getActiveConversationCount(AGENT_ID, 1)).thenReturn(1L);
        when(conversations.loadOpenConversationActivity(AGENT_ID, 1, null, 500))
                .thenReturn(List.of(new ConversationActivitySummary("c1", ConversationState.READY, AGENT_ID, 1, null)));
        when(conversations.loadOpenConversationActivity(AGENT_ID, 1, "c1", 500)).thenReturn(List.of());
        when(restConversations.endActiveConversationsLeavingPaused(any(), anyString())).thenReturn(Response.ok().build());
    }

    private static IResourceStore.IResourceId version(int version) {
        return new IResourceStore.IResourceId() {
            @Override
            public String getId() {
                return AGENT_ID;
            }

            @Override
            public Integer getVersion() {
                return version;
            }
        };
    }

    @Test
    @DisplayName("a stale version is refused with 409 before a single conversation is ended (fails with the old ordering)")
    void staleVersionEndsNothing() throws Exception {
        // The agent moved on to v2; v1 is still the deployed one.
        when(agentStore.getCurrentResourceId(AGENT_ID)).thenReturn(version(2));
        doThrow(new IResourceStore.ResourceModifiedException("current version is 2")).when(agentStore).delete(AGENT_ID, 1);

        assertThrows(IResourceStore.ResourceModifiedException.class, () -> store.deleteAgent(AGENT_ID, 1, false, false, true));

        verify(restConversations, never()).endActiveConversationsLeavingPaused(any(), anyString());
        verify(deploymentStore, never()).deleteDeploymentInfos(anyString());
    }

    @Test
    @DisplayName("without endAllActiveConversations: 409, nothing ended, nothing deleted")
    void refusedWithoutOverride() throws Exception {
        when(agentStore.getCurrentResourceId(AGENT_ID)).thenReturn(version(1));

        var refused = assertThrows(WebApplicationException.class, () -> store.deleteAgent(AGENT_ID, 1, false, false));

        assertEquals(409, refused.getResponse().getStatus());
        verify(restConversations, never()).endActiveConversationsLeavingPaused(any(), anyString());
        verify(agentStore, never()).delete(anyString(), anyInt());
    }

    @Test
    @DisplayName("with endAllActiveConversations on the live version: the agent is deleted, then its conversations end")
    void deletesThenEnds() throws Exception {
        when(agentStore.getCurrentResourceId(AGENT_ID)).thenReturn(version(1));

        assertEquals(200, store.deleteAgent(AGENT_ID, 1, false, false, true).getStatus());

        InOrder order = inOrder(restConversations, agentStore);
        order.verify(agentStore).delete(AGENT_ID, 1);
        order.verify(restConversations).endActiveConversationsLeavingPaused(any(), eq(IConversationService.END_REASON_AGENT_DELETED));
    }

    /**
     * Version 2 is saved after every check passed and before the delete, which the
     * store then refuses (#1571).
     */
    @Test
    @DisplayName("an update committing between the checks and the delete: 409, and no conversation is ended")
    void anUpdateDuringTheDeleteEndsNothing() throws Exception {
        when(agentStore.getCurrentResourceId(AGENT_ID)).thenReturn(version(1));
        doThrow(new IResourceStore.ResourceModifiedException("moved on to version 2")).when(agentStore).delete(AGENT_ID, 1);

        assertThrows(IResourceStore.ResourceModifiedException.class, () -> store.deleteAgent(AGENT_ID, 1, false, false, true));

        verify(restConversations, never()).endActiveConversationsLeavingPaused(any(), anyString());
        verify(deploymentStore, never()).deleteDeploymentInfos(anyString());
    }

    @Test
    @DisplayName("a version deployed between the check and the delete has its conversations ended too")
    void aVersionDeployedDuringTheDeleteIsCovered() throws Exception {
        when(agentStore.getCurrentResourceId(AGENT_ID)).thenReturn(version(3));
        var second = new DeploymentInfo();
        second.setAgentId(AGENT_ID);
        second.setAgentVersion(2);
        second.setEnvironment(Deployment.Environment.production);
        var before = deploymentStore.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed);
        when(deploymentStore.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(before);
        doAnswer(call -> {
            when(deploymentStore.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(before.getFirst(), second));
            return null;
        }).when(agentStore).delete(AGENT_ID, 3);
        when(conversations.loadOpenConversationActivity(AGENT_ID, 2, null, 500))
                .thenReturn(List.of(new ConversationActivitySummary("c2", ConversationState.READY, AGENT_ID, 2, null)));
        when(conversations.loadOpenConversationActivity(AGENT_ID, 2, "c2", 500)).thenReturn(List.of());

        assertEquals(200, store.deleteAgent(AGENT_ID, 3, false, false, true).getStatus());

        verify(restConversations).endActiveConversationsLeavingPaused(argThat(page -> "c1".equals(page.getFirst().getConversationId())), anyString());
        verify(restConversations).endActiveConversationsLeavingPaused(argThat(page -> "c2".equals(page.getFirst().getConversationId())), anyString());
    }

    @Test
    @DisplayName("conversations that cannot be ended: the delete is finished and the response says so")
    void aFailureToEndFinishesTheDeleteAndIsReported() throws Exception {
        when(agentStore.getCurrentResourceId(AGENT_ID)).thenReturn(version(1));
        when(restConversations.endActiveConversationsLeavingPaused(any(), anyString())).thenReturn(Response.serverError().build());

        Response response = store.deleteAgent(AGENT_ID, 1, false, false, true);

        assertEquals(200, response.getStatus());
        assertEquals("true", response.getHeaderString(RestAgentStore.CONVERSATIONS_LEFT_OPEN_HEADER));
        verify(deploymentStore).deleteDeploymentInfos(AGENT_ID);
    }

    @Test
    @DisplayName("deployments that cannot be listed again after the delete: the known conversations end and the response says some may be left")
    void anIncompleteSecondLookIsReported() throws Exception {
        when(agentStore.getCurrentResourceId(AGENT_ID)).thenReturn(version(1));
        doAnswer(call -> {
            when(deploymentStore.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed))
                    .thenThrow(new IResourceStore.ResourceStoreException("store down"));
            return null;
        }).when(agentStore).delete(AGENT_ID, 1);

        Response response = store.deleteAgent(AGENT_ID, 1, false, false, true);

        assertEquals(200, response.getStatus());
        assertEquals("true", response.getHeaderString(RestAgentStore.CONVERSATIONS_LEFT_OPEN_HEADER));
        verify(restConversations).endActiveConversationsLeavingPaused(argThat(page -> "c1".equals(page.getFirst().getConversationId())), anyString());
    }

    /**
     * Ending a conversation checks EDIT on its agent, whose descriptor is flagged
     * deleted by then.
     */
    @Test
    @DisplayName("the owner of a deleted agent still holds the access that ending its conversations checks")
    void aDeletedAgentsOwnerKeepsAccess() {
        var descriptor = new DocumentDescriptor();
        descriptor.setOwnerId("alice");
        descriptor.setVisibility("private");
        descriptor.setDeleted(true);

        assertEquals(AccessLevel.OWN, DescriptorAccess.effectiveLevel(descriptor, CallerSpaces.of("alice", Set.of()), false));
    }

    @Test
    @DisplayName("deployment records that cannot be read refuse the delete with 503: an unseen deployed version is not deleted around")
    void unreadableDeploymentRecordsRefuse() throws Exception {
        when(agentStore.getCurrentResourceId(AGENT_ID)).thenReturn(version(1));
        when(deploymentStore.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed))
                .thenThrow(new IResourceStore.ResourceStoreException("store timeout"));

        var refused = assertThrows(WebApplicationException.class, () -> store.deleteAgent(AGENT_ID, 1, false, false, true));

        assertEquals(503, refused.getResponse().getStatus());
        verify(restConversations, never()).endActiveConversationsLeavingPaused(any(), anyString());
        verify(agentStore, never()).delete(anyString(), anyInt());
    }

    private static final String WORKFLOW_ID = "ff00112233445566aa77";
    private static final String OTHER_AGENT_ID = "bb99887766554433cc22";

    private static IResourceStore.IResourceId id(String id, int version) {
        return new IResourceStore.IResourceId() {
            @Override
            public String getId() {
                return id;
            }

            @Override
            public Integer getVersion() {
                return version;
            }
        };
    }

    /**
     * Agent v1 lists the workflow, which is at v2 now; the plan and the re-check
     * see no other current agent version using it.
     */
    private void cascadeOfOneWorkflow(List<IResourceStore.IResourceId> historicalListings) throws Exception {
        when(agentStore.getCurrentResourceId(AGENT_ID)).thenReturn(version(1));
        var config = new AgentConfiguration();
        config.setWorkflows(new ArrayList<>(List.of(URI.create("eddi://ai.labs.workflow/workflowstore/workflows/" + WORKFLOW_ID + "?version=1"))));
        when(agentStore.read(AGENT_ID, 1)).thenReturn(config);
        when(restWorkflowStore.getCurrentResourceId(WORKFLOW_ID)).thenReturn(id(WORKFLOW_ID, 2));
        // Before the agent delete only this agent refers to it; after it, nobody
        // current.
        when(agentStore.getAgentDescriptorsContainingWorkflow(WORKFLOW_ID, 2, true)).thenReturn(List.of(new DocumentDescriptor()), List.of());
        when(agentStore.findAgentVersionsListing(any())).thenReturn(new ReferringVersions(List.of(), historicalListings));
        when(restWorkflowStore.deleteWorkflow(anyString(), anyInt(), anyBoolean(), anyBoolean())).thenReturn(Response.ok().build());
    }

    /**
     * The cascade's own checks see current agent versions only. A deployed older
     * version of another agent that lists the workflow pins it as a direct workflow
     * delete's guard says, so the cascade must keep it.
     */
    @Test
    @DisplayName("cascade keeps a workflow a deployed older version of another agent lists")
    void cascadeKeepsAWorkflowAnotherDeployedAgentVersionLists() throws Exception {
        var otherDeployed = new DeploymentInfo();
        otherDeployed.setAgentId(OTHER_AGENT_ID);
        otherDeployed.setAgentVersion(1);
        otherDeployed.setEnvironment(Deployment.Environment.production);
        var ownDeployed = new DeploymentInfo();
        ownDeployed.setAgentId(AGENT_ID);
        ownDeployed.setAgentVersion(1);
        ownDeployed.setEnvironment(Deployment.Environment.production);
        when(deploymentStore.readDeploymentInfos(DeploymentInfo.DeploymentStatus.deployed)).thenReturn(List.of(ownDeployed, otherDeployed));
        cascadeOfOneWorkflow(List.of(id(OTHER_AGENT_ID, 1), id(AGENT_ID, 1)));

        assertEquals(200, store.deleteAgent(AGENT_ID, 1, false, true, true).getStatus());

        verify(restWorkflowStore, never()).deleteWorkflow(anyString(), anyInt(), anyBoolean(), anyBoolean());
    }

    /**
     * The agent being deleted still has its deployment records while the cascade
     * runs; its own deployed version must not count as a user.
     */
    @Test
    @DisplayName("cascade still deletes a workflow only the deleted agent's own deployed version lists")
    void cascadeDeletesAWorkflowOnlyTheDeletedAgentLists() throws Exception {
        cascadeOfOneWorkflow(List.of(id(AGENT_ID, 1)));

        assertEquals(200, store.deleteAgent(AGENT_ID, 1, false, true, true).getStatus());

        verify(restWorkflowStore).deleteWorkflow(WORKFLOW_ID, 2, false, true);
    }
}
