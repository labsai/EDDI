/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.agents.rest;

import ai.labs.eddi.configs.agents.AgentCascadeService;
import ai.labs.eddi.configs.agents.AgentSigningService;
import ai.labs.eddi.configs.agents.CapabilityRegistryService;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.deployment.IDeploymentStore;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.rag.approvals.KnowledgeBaseApprovals;
import ai.labs.eddi.configs.schema.IJsonSchemaCreator;
import ai.labs.eddi.configs.workflows.IRestWorkflowStore;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.connections.PersonalAccountAgents;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.model.DeploymentPreflight;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.security.CallerTokenChainPolicy;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.secrets.VaultGrantService;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Approving an agent version to act with people's own accounts is an explicit
 * re-save by an author role: the workflows no author saved, and the agent, are
 * stored again as new versions. Nothing is marked in place and nothing is
 * deployed.
 */
@DisplayName("RestAgentStore — approving an agent for personal accounts")
class RestAgentStorePersonalAccountApprovalTest {

    private static final String AGENT = "aabbccddee1122334455";
    private static final String UNMARKED = "ff00112233445566aa77";
    private static final String MARKED = "ff00112233445566aa88";
    private static final URI UNMARKED_URI = URI.create("eddi://ai.labs.workflow/workflowstore/workflows/" + UNMARKED + "?version=2");
    private static final URI MARKED_URI = URI.create("eddi://ai.labs.workflow/workflowstore/workflows/" + MARKED + "?version=5");

    private IAgentStore agentStore;
    private IRestWorkflowStore restWorkflowStore;
    private IWorkflowStore workflowStore;
    private CallerTokenChainPolicy policy;
    private PersonalAccountAgents personalAccounts;
    private RestAgentStore rest;
    private AgentConfiguration agent;

    private static IResourceStore.IResourceId version(String id, int version) {
        IResourceStore.IResourceId resourceId = mock(IResourceStore.IResourceId.class);
        when(resourceId.getId()).thenReturn(id);
        when(resourceId.getVersion()).thenReturn(version);
        return resourceId;
    }

    @BeforeEach
    void setUp() throws Exception {
        agentStore = mock(IAgentStore.class);
        restWorkflowStore = mock(IRestWorkflowStore.class);
        workflowStore = mock(IWorkflowStore.class);
        policy = mock(CallerTokenChainPolicy.class);
        personalAccounts = mock(PersonalAccountAgents.class);
        rest = new RestAgentStore(agentStore, restWorkflowStore, mock(IDocumentDescriptorStore.class), mock(IJsonSchemaCreator.class),
                mock(IScheduleStore.class), mock(CapabilityRegistryService.class), mock(IDeploymentStore.class), mock(ResourceAccessGuard.class),
                mock(AgentSigningService.class), mock(IAgentFactory.class), "default", mock(AgentCascadeService.class),
                mock(VaultGrantService.class));
        rest.callerTokenChainPolicy = policy;
        rest.personalAccountAgents = personalAccounts;
        rest.workflowStore = workflowStore;

        agent = new AgentConfiguration();
        agent.setWorkflows(new ArrayList<>(List.of(UNMARKED_URI, MARKED_URI)));
        when(agentStore.read(AGENT, 3)).thenReturn(agent);
        IResourceStore.IResourceId current = version(AGENT, 3);
        when(agentStore.getCurrentResourceId(AGENT)).thenReturn(current);
        when(agentStore.update(eq(AGENT), eq(3), any(), anyBoolean())).thenReturn(4);

        when(policy.isActive()).thenReturn(true);
        when(policy.authorMark()).thenReturn(Boolean.TRUE);
        when(policy.workflowsNotSavedByAnAuthor(agent)).thenReturn(List.of(UNMARKED_URI));
        when(personalAccounts.assess(AGENT, 3)).thenReturn(new PersonalAccountAgents.Assessment(AGENT, 3, List.of("personal-mail"),
                List.of("workflow " + UNMARKED + " (version 2) was saved without an author role"), true, false, "needs approval"));

        IResourceStore.IResourceId newestWorkflow = version(UNMARKED, 2);
        when(workflowStore.getCurrentResourceId(UNMARKED)).thenReturn(newestWorkflow);
        when(workflowStore.read(UNMARKED, 2)).thenReturn(new WorkflowConfiguration());
        when(restWorkflowStore.updateWorkflow(eq(UNMARKED), eq(2), any())).thenReturn(Response.ok()
                .location(URI.create("eddi://ai.labs.workflow/workflowstore/workflows/" + UNMARKED + "?version=3")).build());
    }

    @Test
    @DisplayName("the unmarked workflow and the agent are saved again as new versions, and the answer says what was vouched for")
    void approvalResavesWhatNoAuthorSaved() throws Exception {
        Response response = rest.approvePersonalAccountUse(AGENT, 3);

        assertEquals(200, response.getStatus());
        Map<?, ?> body = (Map<?, ?>) response.getEntity();
        assertEquals(4, body.get("approvedVersion"));
        assertEquals(3, body.get("fromVersion"));
        assertEquals(List.of("personal-mail"), body.get("connections"));
        assertTrue(String.valueOf(body.get("message")).contains("Deploy"), String.valueOf(body.get("message")));
        verify(restWorkflowStore).updateWorkflow(eq(UNMARKED), eq(2), any());
        verify(restWorkflowStore, never()).updateWorkflow(eq(MARKED), anyInt(), any());
        ArgumentCaptor<AgentConfiguration> saved = ArgumentCaptor.forClass(AgentConfiguration.class);
        verify(agentStore).update(eq(AGENT), eq(3), saved.capture(), eq(true));
        assertEquals(List.of(URI.create("eddi://ai.labs.workflow/workflowstore/workflows/" + UNMARKED + "?version=3"), MARKED_URI),
                saved.getValue().getWorkflows());
    }

    private static final String SECOND = "ff00112233445566aa99";
    private static final URI SECOND_URI = URI.create("eddi://ai.labs.workflow/workflowstore/workflows/" + SECOND + "?version=4");

    /** A second workflow no author saved, at its current version. */
    private WorkflowConfiguration secondUnmarkedWorkflow() throws Exception {
        agent.setWorkflows(new ArrayList<>(List.of(UNMARKED_URI, SECOND_URI, MARKED_URI)));
        when(policy.workflowsNotSavedByAnAuthor(agent)).thenReturn(List.of(UNMARKED_URI, SECOND_URI));
        IResourceStore.IResourceId newest = version(SECOND, 4);
        when(workflowStore.getCurrentResourceId(SECOND)).thenReturn(newest);
        var second = new WorkflowConfiguration();
        when(workflowStore.read(SECOND, 4)).thenReturn(second);
        when(restWorkflowStore.updateWorkflow(eq(SECOND), eq(4), any())).thenReturn(Response.ok()
                .location(URI.create("eddi://ai.labs.workflow/workflowstore/workflows/" + SECOND + "?version=5")).build());
        return second;
    }

    @Test
    @DisplayName("everything is checked before anything is written: a second workflow that cannot be approved leaves the first unsaved")
    void nothingIsWrittenWhenALaterWorkflowIsRefused() throws Exception {
        secondUnmarkedWorkflow();
        IResourceStore.IResourceId movedOn = version(SECOND, 9);
        when(workflowStore.getCurrentResourceId(SECOND)).thenReturn(movedOn);
        when(workflowStore.read(SECOND, 9)).thenReturn(new WorkflowConfiguration());

        var refused = assertThrows(WebApplicationException.class, () -> rest.approvePersonalAccountUse(AGENT, 3));

        assertEquals(409, refused.getResponse().getStatus());
        assertTrue(String.valueOf(refused.getResponse().getEntity()).contains("Nothing was changed"));
        verify(restWorkflowStore, never()).updateWorkflow(anyString(), anyInt(), any());
        verify(agentStore, never()).update(anyString(), anyInt(), any(), anyBoolean());
    }

    @Test
    @DisplayName("a workflow that cannot be read stops the approval before anything is written")
    void unreadableWorkflowStopsBeforeWriting() throws Exception {
        secondUnmarkedWorkflow();
        when(workflowStore.read(SECOND, 4)).thenThrow(new IResourceStore.ResourceStoreException("down"));

        var refused = assertThrows(WebApplicationException.class, () -> rest.approvePersonalAccountUse(AGENT, 3));

        assertEquals(503, refused.getResponse().getStatus());
        verify(restWorkflowStore, never()).updateWorkflow(anyString(), anyInt(), any());
    }

    @Test
    @DisplayName("a write that fails halfway says which workflows were saved again, and that the agent is not approved")
    void partialWriteIsReportedTruthfully() throws Exception {
        secondUnmarkedWorkflow();
        when(restWorkflowStore.updateWorkflow(eq(SECOND), eq(4), any())).thenThrow(new IllegalStateException("store down"));

        var failed = assertThrows(WebApplicationException.class, () -> rest.approvePersonalAccountUse(AGENT, 3));

        assertEquals(500, failed.getResponse().getStatus());
        Map<?, ?> body = (Map<?, ?>) failed.getResponse().getEntity();
        assertEquals(Boolean.FALSE, body.get("approved"));
        assertEquals(1, ((List<?>) body.get("workflowsSavedAgain")).size());
        assertTrue(String.valueOf(body.get("workflowsSavedAgain")).contains(UNMARKED), String.valueOf(body));
        assertTrue(String.valueOf(body.get("error")).contains("Repeating the approval is safe"), String.valueOf(body.get("error")));
        verify(agentStore, never()).update(anyString(), anyInt(), any(), anyBoolean());
    }

    @Test
    @DisplayName("repeating an approval that stopped halfway takes the workflow saved before as it is, and saves only what is missing")
    void repeatedApprovalDoesNotSaveTwice() throws Exception {
        WorkflowConfiguration second = secondUnmarkedWorkflow();
        // The first workflow was saved again by the earlier attempt: version 3 is
        // version 2 with an author's mark.
        IResourceStore.IResourceId savedBefore = version(UNMARKED, 3);
        when(workflowStore.getCurrentResourceId(UNMARKED)).thenReturn(savedBefore);
        var copy = new WorkflowConfiguration();
        when(workflowStore.read(UNMARKED, 3)).thenReturn(copy);
        when(policy.isAuthorSavedCopyOf(eq(copy), any())).thenReturn(true);

        Response response = rest.approvePersonalAccountUse(AGENT, 3);

        assertEquals(200, response.getStatus());
        verify(restWorkflowStore, never()).updateWorkflow(eq(UNMARKED), anyInt(), any());
        verify(restWorkflowStore).updateWorkflow(eq(SECOND), eq(4), eq(second));
        ArgumentCaptor<AgentConfiguration> saved = ArgumentCaptor.forClass(AgentConfiguration.class);
        verify(agentStore).update(eq(AGENT), eq(3), saved.capture(), eq(true));
        assertEquals(List.of(URI.create("eddi://ai.labs.workflow/workflowstore/workflows/" + UNMARKED + "?version=3"),
                URI.create("eddi://ai.labs.workflow/workflowstore/workflows/" + SECOND + "?version=5"), MARKED_URI), saved.getValue().getWorkflows());
    }

    @Test
    @DisplayName("an approval of an agent that also forwards the sign-in token says so: the same mark releases it")
    void approvalNamesTheSignInToken() throws Exception {
        when(personalAccounts.assess(AGENT, 3)).thenReturn(new PersonalAccountAgents.Assessment(AGENT, 3, List.of("personal-mail"),
                List.of("workflow " + UNMARKED + " (version 2) was saved without an author role"), true, true, "needs approval"));

        Map<?, ?> body = (Map<?, ?>) rest.approvePersonalAccountUse(AGENT, 3).getEntity();

        assertEquals(Boolean.TRUE, body.get("alsoForwardsSignInToken"));
        assertTrue(String.valueOf(body.get("message")).contains("sign-in token"), String.valueOf(body.get("message")));
    }

    @Test
    @DisplayName("only an author role approves")
    void onlyAnAuthorApproves() throws Exception {
        when(policy.authorMark()).thenReturn(Boolean.FALSE);

        var refused = assertThrows(ForbiddenException.class, () -> rest.approvePersonalAccountUse(AGENT, 3));

        assertTrue(refused.getMessage().contains("administrator"), refused.getMessage());
        verify(restWorkflowStore, never()).updateWorkflow(anyString(), anyInt(), any());
        verify(agentStore, never()).update(anyString(), anyInt(), any(), anyBoolean());
    }

    @Test
    @DisplayName("an agent with nothing to approve is left as it is")
    void nothingToApproveChangesNothing() throws Exception {
        when(personalAccounts.assess(AGENT, 3)).thenReturn(new PersonalAccountAgents.Assessment(AGENT, 3, List.of(), List.of(), false, false, null));

        Response response = rest.approvePersonalAccountUse(AGENT, 3);

        assertEquals(Boolean.FALSE, ((Map<?, ?>) response.getEntity()).get("changed"));
        verify(agentStore, never()).update(anyString(), anyInt(), any(), anyBoolean());
    }

    @Test
    @DisplayName("a version that is not current, or a workflow pinned behind its current version, answers 409 before anything is saved")
    void staleVersionsAreRefused() throws Exception {
        IResourceStore.IResourceId movedOn = version(UNMARKED, 7);
        when(workflowStore.getCurrentResourceId(UNMARKED)).thenReturn(movedOn);
        var pinned = assertThrows(WebApplicationException.class, () -> rest.approvePersonalAccountUse(AGENT, 3));
        assertEquals(409, pinned.getResponse().getStatus());

        IResourceStore.IResourceId newerAgent = version(AGENT, 9);
        when(agentStore.getCurrentResourceId(AGENT)).thenReturn(newerAgent);
        var stale = assertThrows(WebApplicationException.class, () -> rest.approvePersonalAccountUse(AGENT, 3));
        assertEquals(409, stale.getResponse().getStatus());

        verify(restWorkflowStore, never()).updateWorkflow(anyString(), anyInt(), any());
        verify(agentStore, never()).update(anyString(), anyInt(), any(), anyBoolean());
    }

    @Test
    @DisplayName("the preview answers what the approval would vouch for")
    void previewReadsTheAssessment() {
        assertTrue(rest.readPersonalAccountUse(AGENT, 3).needsApproval());
    }

    @Test
    @DisplayName("a save says which personal knowledge base the saved version is not approved for")
    void saveNamesUnapprovedKnowledgeBases() throws Exception {
        rest.knowledgeBaseApprovals = mock(KnowledgeBaseApprovals.class);
        when(rest.knowledgeBaseApprovals.notices(AGENT, 4))
                .thenReturn(List.of(new DeploymentPreflight.Notice(KnowledgeBaseApprovals.NEEDS_APPROVAL, false, "Approve it.")));

        Response saved = rest.updateAgent(AGENT, 3, agent, false);

        assertEquals(KnowledgeBaseApprovals.NEEDS_APPROVAL, saved.getHeaderString("X-Eddi-Warnings"));
        assertEquals(Map.of("warnings", List.of("Approve it.")), saved.getEntity());
        assertTrue(saved.getLocation().toString().endsWith("version=4"));
    }
}
