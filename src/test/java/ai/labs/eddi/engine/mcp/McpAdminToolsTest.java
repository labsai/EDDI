/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mcp;

import ai.labs.eddi.configs.agents.AgentCascadeService;
import ai.labs.eddi.configs.agents.IRestAgentStore;
import ai.labs.eddi.configs.agents.AgentCascadeService;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.agents.rest.RestAgentStore;
import ai.labs.eddi.configs.agents.AgentCascadeService;
import ai.labs.eddi.configs.descriptors.IRestDocumentDescriptorStore;
import ai.labs.eddi.configs.agents.AgentCascadeService;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.agents.AgentCascadeService;
import ai.labs.eddi.configs.workflows.IRestWorkflowStore;
import ai.labs.eddi.configs.agents.AgentCascadeService;
import ai.labs.eddi.configs.patch.PatchInstruction;
import ai.labs.eddi.configs.agents.AgentCascadeService;
import ai.labs.eddi.engine.schedule.IRestScheduleStore;
import ai.labs.eddi.configs.agents.AgentCascadeService;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.configs.agents.AgentCascadeService;
import ai.labs.eddi.engine.api.IRestAgentAdministration;
import ai.labs.eddi.configs.agents.AgentCascadeService;
import ai.labs.eddi.engine.model.AgentDeploymentStatus;
import ai.labs.eddi.configs.agents.AgentCascadeService;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.configs.agents.AgentCascadeService;
import ai.labs.eddi.engine.model.Deployment.Status;
import ai.labs.eddi.configs.agents.AgentCascadeService;
import ai.labs.eddi.engine.runtime.client.factory.IRestInterfaceFactory;
import ai.labs.eddi.configs.agents.AgentCascadeService;
import jakarta.ws.rs.core.Response;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.ws.rs.WebApplicationException;
import java.util.LinkedHashMap;
import ai.labs.eddi.configs.agents.AgentCascadeService;
import org.junit.jupiter.api.BeforeEach;
import ai.labs.eddi.configs.agents.AgentCascadeService;
import org.junit.jupiter.api.Test;
import ai.labs.eddi.configs.agents.AgentCascadeService;
import org.junit.jupiter.params.ParameterizedTest;
import ai.labs.eddi.configs.agents.AgentCascadeService;
import org.junit.jupiter.params.provider.CsvSource;
import ai.labs.eddi.configs.agents.AgentCascadeService;
import org.mockito.ArgumentCaptor;

import ai.labs.eddi.configs.agents.AgentCascadeService;
import java.io.IOException;
import ai.labs.eddi.configs.agents.AgentCascadeService;
import java.util.Collections;
import ai.labs.eddi.configs.agents.AgentCascadeService;
import java.util.List;
import java.util.Map;

import ai.labs.eddi.configs.agents.AgentCascadeService;
import ai.labs.eddi.configs.rest.StrictConfigurationParser;
import ai.labs.eddi.configs.agents.AgentCascadeService;
import java.net.URI;
import ai.labs.eddi.configs.agents.AgentCascadeService;
import io.quarkus.security.identity.SecurityIdentity;
import ai.labs.eddi.configs.agents.AgentCascadeService;
import static org.junit.jupiter.api.Assertions.*;
import ai.labs.eddi.configs.agents.AgentCascadeService;
import static org.mockito.ArgumentMatchers.*;
import ai.labs.eddi.configs.agents.AgentCascadeService;
import static org.mockito.Mockito.*;

/**
 * Unit tests for McpAdminTools — MCP tools for Agent administration.
 */
class McpAdminToolsTest {

    private static final String AGENT_ID = "test-agent-id";

    private IRestAgentAdministration agentAdmin;
    private IRestAgentStore AgentStore;
    private IRestWorkflowStore WorkflowStore;
    private IRestDocumentDescriptorStore descriptorStore;
    private IJsonSerialization jsonSerialization;
    private McpAdminTools tools;

    @BeforeEach
    void setUp() throws Exception {
        agentAdmin = mock(IRestAgentAdministration.class);
        AgentStore = mock(IRestAgentStore.class);
        WorkflowStore = mock(IRestWorkflowStore.class);
        descriptorStore = mock(IRestDocumentDescriptorStore.class);
        jsonSerialization = mock(IJsonSerialization.class);

        var restInterfaceFactory = mock(IRestInterfaceFactory.class);
        when(restInterfaceFactory.get(IRestAgentStore.class)).thenReturn(AgentStore);
        when(restInterfaceFactory.get(IRestWorkflowStore.class)).thenReturn(WorkflowStore);
        when(restInterfaceFactory.get(IRestDocumentDescriptorStore.class)).thenReturn(descriptorStore);

        var scheduleStore = mock(IRestScheduleStore.class);

        lenient().when(jsonSerialization.serialize(any())).thenReturn("{}");
        var mockIdentity = mock(SecurityIdentity.class);
        lenient().when(mockIdentity.isAnonymous()).thenReturn(true);
        tools = new McpAdminTools(restInterfaceFactory, agentAdmin, jsonSerialization, strictConfigurationParser(), scheduleStore,
                mockIdentity, false, new AgentCascadeService(restInterfaceFactory, agentAdmin));
    }

    // --- deployAgent ---

    @Test
    void deployAgent_success() throws IOException {
        when(agentAdmin.deployAgent(Environment.production, AGENT_ID, 1, true, true)).thenReturn(Response.ok().build());
        when(jsonSerialization.serialize(any())).thenReturn("{\"action\":\"deployed\"}");

        String result = tools.deployAgent(AGENT_ID, 1, "production");

        assertNotNull(result);
        verify(agentAdmin).deployAgent(Environment.production, AGENT_ID, 1, true, true);
    }

    @Test
    @SuppressWarnings("unchecked")
    void deployAgent_showsWhatIsWrongBesideReady() throws IOException {
        when(agentAdmin.deployAgent(any(), any(), anyInt(), anyBoolean(), anyBoolean()))
                .thenReturn(Response.ok(Map.of("status", "READY", "error", "not recorded")).build());

        tools.deployAgent(AGENT_ID, 1, "production");
        tools.updateAgent(AGENT_ID, 1, null, null, true, "production");

        var results = ArgumentCaptor.forClass(Object.class);
        verify(jsonSerialization, atLeast(2)).serialize(results.capture());
        var texts = results.getAllValues().stream().map(String::valueOf).filter(text -> text.contains("deployError=not recorded")).toList();
        assertEquals(2, texts.size(), results.getAllValues().toString());
        assertTrue(texts.getFirst().contains("deployed=true"), texts.getFirst());
    }

    @Test
    void deployAgent_defaultsToProduction() throws IOException {
        when(agentAdmin.deployAgent(Environment.production, AGENT_ID, 2, true, true)).thenReturn(Response.ok().build());
        when(jsonSerialization.serialize(any())).thenReturn("{\"action\":\"deployed\"}");

        tools.deployAgent(AGENT_ID, 2, null);

        verify(agentAdmin).deployAgent(Environment.production, AGENT_ID, 2, true, true);
    }

    @Test
    void deployAgent_handlesException() {
        when(agentAdmin.deployAgent(any(), any(), anyInt(), anyBoolean(), anyBoolean())).thenThrow(new RuntimeException("Deploy failed"));

        String result = tools.deployAgent(AGENT_ID, 1, null);

        assertTrue(result.contains("error"));
        assertTrue(result.contains("Failed to deploy agent"));
    }

    @ParameterizedTest
    @CsvSource({"400,BAD_REQUEST", "403,FORBIDDEN", "404,NOT_FOUND", "409,CONFLICT", "500,INTERNAL"})
    void deployAgent_refusalIsAnErrorPayloadTheLedgerRecordsWithItsStatus(int status, String code) {
        when(agentAdmin.deployAgent(Environment.production, AGENT_ID, 7, true, true))
                .thenReturn(Response.status(status).entity("refused for this test").build());

        String result = tools.deployAgent(AGENT_ID, 7, "production");

        assertTrue(McpErrorResultInterceptor.isErrorPayload(result), result);
        assertTrue(result.contains("\"errorCode\":\"" + code + "\""), result);
        assertTrue(result.contains("refused for this test"), result);
        assertEquals(status, McpAuditInterceptor.statusOf(result));
    }

    // --- uriToResourceType ---

    @ParameterizedTest
    @CsvSource({"eddi://ai.labs.rules, behavior", "eddi://ai.labs.behavior, behavior", "eddi://ai.labs.llm, langchain",
            "eddi://ai.labs.langchain, langchain", "eddi://ai.labs.apicalls, httpcalls", "eddi://ai.labs.httpcalls, httpcalls",
            "eddi://ai.labs.mcpcalls, mcpcalls", "eddi://ai.labs.output, output", "eddi://ai.labs.property, propertysetter",
            "eddi://ai.labs.parser, dictionaries", "eddi://ai.labs.dictionary, dictionaries", "eddi://ai.labs.templating, unknown",
            "eddi://ai.labs.rag, rag", "eddi://ai.labs.outputsomething, unknown"})
    void uriToResourceType_mapsEveryStepTypeExactly(String stepType, String expected) {
        assertEquals(expected, McpAdminTools.uriToResourceType(stepType));
    }

    // --- undeployAgent ---

    @Test
    void undeployAgent_success() throws IOException {
        when(agentAdmin.undeployAgent(Environment.production, AGENT_ID, 1, false, false)).thenReturn(Response.ok().build());
        when(jsonSerialization.serialize(any())).thenReturn("{\"action\":\"undeployed\"}");

        String result = tools.undeployAgent(AGENT_ID, 1, "production", false);

        assertNotNull(result);
        verify(agentAdmin).undeployAgent(Environment.production, AGENT_ID, 1, false, false);
    }

    @Test
    void undeployAgent_withEndConversations() throws IOException {
        when(agentAdmin.undeployAgent(Environment.production, AGENT_ID, 1, true, false)).thenReturn(Response.ok().build());
        when(jsonSerialization.serialize(any())).thenReturn("{\"action\":\"undeployed\"}");

        tools.undeployAgent(AGENT_ID, 1, null, true);

        verify(agentAdmin).undeployAgent(Environment.production, AGENT_ID, 1, true, false);
    }

    @ParameterizedTest
    @CsvSource({"400,BAD_REQUEST", "403,FORBIDDEN", "409,CONFLICT"})
    void undeployAgent_refusalIsAnErrorPayloadTheLedgerRecordsWithItsStatus(int status, String code) {
        when(agentAdmin.undeployAgent(Environment.production, AGENT_ID, 7, false, false))
                .thenReturn(Response.status(status).entity("refused for this test").build());

        String result = tools.undeployAgent(AGENT_ID, 7, "production", false);

        assertTrue(McpErrorResultInterceptor.isErrorPayload(result), result);
        assertTrue(result.contains("\"errorCode\":\"" + code + "\""), result);
        assertTrue(result.contains("refused for this test"), result);
        assertFalse(result.contains("undeployed"), result);
        assertEquals(status, McpAuditInterceptor.statusOf(result));
    }

    // --- getDeploymentStatus ---

    @Test
    void getDeploymentStatus_returnsStatus() throws IOException {
        var status = new AgentDeploymentStatus(Environment.production, AGENT_ID, 1, Status.READY, null);
        when(agentAdmin.getDeploymentStatus(Environment.production, AGENT_ID, 1, "json")).thenReturn(Response.ok(status).build());
        when(jsonSerialization.serialize(any())).thenReturn("{\"status\":\"READY\"}");

        String result = tools.getDeploymentStatus(AGENT_ID, 1, "production");

        assertNotNull(result);
        verify(agentAdmin).getDeploymentStatus(Environment.production, AGENT_ID, 1, "json");
    }

    @Test
    void getDeploymentStatus_nullEntity_returnsFallback() throws IOException {
        when(agentAdmin.getDeploymentStatus(Environment.production, AGENT_ID, 1, "json")).thenReturn(Response.noContent().build());
        when(jsonSerialization.serialize(any())).thenReturn("{\"action\":\"status_check\",\"httpStatus\":204}");

        String result = tools.getDeploymentStatus(AGENT_ID, 1, "production");

        assertNotNull(result);
        // Should not throw on null entity
    }

    // --- listWorkflows ---

    @Test
    void listWorkflows_returnsDescriptors() throws IOException {
        when(WorkflowStore.readWorkflowDescriptors("", 0, 20)).thenReturn(List.of(new DocumentDescriptor()));
        when(jsonSerialization.serialize(any())).thenReturn("[{\"name\":\"TestPkg\"}]");

        String result = tools.listWorkflows(null, null);

        assertNotNull(result);
        verify(WorkflowStore).readWorkflowDescriptors("", 0, 20);
    }

    @Test
    void listWorkflows_withFilterAndLimit() throws IOException {
        when(WorkflowStore.readWorkflowDescriptors("greetings", 0, 10)).thenReturn(Collections.emptyList());
        when(jsonSerialization.serialize(any())).thenReturn("[]");

        tools.listWorkflows("greetings", 10);

        verify(WorkflowStore).readWorkflowDescriptors("greetings", 0, 10);
    }

    // --- createAgent ---

    @Test
    void createAgent_createsAndPatchesDescriptor() throws IOException {
        when(AgentStore.createAgent(any(AgentConfiguration.class)))
                .thenReturn(Response.created(URI.create("/agentstore/agents/" + AGENT_ID + "?version=1")).build());
        when(jsonSerialization.serialize(any())).thenReturn("{\"action\":\"created\",\"agentId\":\"test-agent-id\",\"name\":\"My Agent\"}");

        String result = tools.createAgent("My Agent", "Test description", null);

        assertNotNull(result);
        assertTrue(result.contains("created"));
        verify(AgentStore).createAgent(any(AgentConfiguration.class));

        // Verify descriptor was patched with name and description
        @SuppressWarnings("unchecked")
        ArgumentCaptor<PatchInstruction<DocumentDescriptor>> patchCaptor = ArgumentCaptor.forClass(PatchInstruction.class);
        verify(descriptorStore).patchDescriptor(eq(AGENT_ID), eq(1), patchCaptor.capture());

        var patch = patchCaptor.getValue();
        assertEquals(PatchInstruction.PatchOperation.SET, patch.getOperation());
        assertEquals("My Agent", patch.getDocument().getName());
        assertEquals("Test description", patch.getDocument().getDescription());
    }

    /**
     * The descriptor PATCH would refuse the marker and leave an unnamed agent
     * behind, so the tool refuses before it creates anything.
     */
    @Test
    void createAgent_withTheOperatorMarker_isRefusedForAnEditor() {
        SecurityIdentity editor = mock(SecurityIdentity.class);
        when(editor.hasRole("eddi-editor")).thenReturn(true);
        var factory = mock(IRestInterfaceFactory.class);
        var secured = new McpAdminTools(factory, agentAdmin, jsonSerialization, strictConfigurationParser(), mock(IRestScheduleStore.class),
                editor, true, new AgentCascadeService(factory, agentAdmin));

        String result = secured.createAgent("Ops", "x [eddi-platform-operator]", null);

        assertTrue(result.contains("reserved"), result);
        verifyNoInteractions(factory);
    }

    @Test
    void createAgent_withWorkflowUris() throws IOException {
        when(AgentStore.createAgent(any(AgentConfiguration.class)))
                .thenReturn(Response.created(URI.create("/agentstore/agents/" + AGENT_ID + "?version=1")).build());
        when(jsonSerialization.serialize(any())).thenReturn("{\"action\":\"created\"}");

        tools.createAgent("Agent", null, "eddi://ai.labs.workflow/workflowstore/workflows/pkg1?version=1");

        ArgumentCaptor<AgentConfiguration> configCaptor = ArgumentCaptor.forClass(AgentConfiguration.class);
        verify(AgentStore).createAgent(configCaptor.capture());
        assertEquals(1, configCaptor.getValue().getWorkflows().size());
    }

    @Test
    void createAgent_descriptorPatchFailure_stillReturnsSuccess() throws IOException {
        when(AgentStore.createAgent(any(AgentConfiguration.class)))
                .thenReturn(Response.created(URI.create("/agentstore/agents/" + AGENT_ID + "?version=1")).build());
        doThrow(new RuntimeException("Patch failed")).when(descriptorStore).patchDescriptor(any(), anyInt(), any());
        when(jsonSerialization.serialize(any())).thenReturn("{\"action\":\"created\"}");

        String result = tools.createAgent("My Agent", null, null);

        // Agent creation should still be reported as successful
        assertNotNull(result);
        assertTrue(result.contains("created"));
    }

    // --- deleteAgent ---

    @Test
    void deleteAgent_success() throws IOException {
        when(AgentStore.deleteAgent(AGENT_ID, 1, false, false)).thenReturn(Response.ok().build());
        when(jsonSerialization.serialize(any())).thenReturn("{\"action\":\"deleted\"}");

        String result = tools.deleteAgent(AGENT_ID, 1, false, false);

        assertNotNull(result);
        verify(AgentStore).deleteAgent(AGENT_ID, 1, false, false);
    }

    @Test
    void deleteAgent_reportsConversationsLeftOpen() throws IOException {
        when(jsonSerialization.serialize(any())).thenAnswer(call -> String.valueOf((Object) call.getArgument(0)));
        when(AgentStore.deleteAgent(AGENT_ID, 1, false, false, true)).thenReturn(Response.ok().build(),
                Response.ok().header(RestAgentStore.CONVERSATIONS_LEFT_OPEN_HEADER, "true").build());

        assertFalse(tools.deleteAgent(AGENT_ID, 1, false, false, true).contains("conversationsLeftOpen"));
        assertTrue(tools.deleteAgent(AGENT_ID, 1, false, false, true).contains("conversationsLeftOpen=true"));
    }

    @Test
    void deleteAgent_permanentCascade() throws IOException {
        when(AgentStore.deleteAgent(AGENT_ID, 2, true, true)).thenReturn(Response.ok().build());
        when(jsonSerialization.serialize(any())).thenReturn("{\"action\":\"deleted\"}");

        tools.deleteAgent(AGENT_ID, 2, true, true);

        verify(AgentStore).deleteAgent(AGENT_ID, 2, true, true);
    }

    /**
     * The in-use guard refuses with a 409 whose body names what still uses the
     * resource and the argument that deletes anyway. The tool used to report it as
     * an INTERNAL failure with a reference id (a plain WebApplicationException is
     * not caller-facing), dropping the body the tool's description promises.
     */
    @Test
    void deleteAgent_openConversationsRefusalKeepsTheGuardsBody() throws IOException {
        var body = new LinkedHashMap<String, Object>();
        body.put("error", "1 active conversation(s) are open on this deployed agent and it was not deleted.");
        body.put("code", "AGENT_HAS_OPEN_CONVERSATIONS");
        body.put("openConversationsCount", 1L);
        body.put("override", "endAllActiveConversations=true");
        when(AgentStore.deleteAgent(AGENT_ID, 1, false, false)).thenThrow(new WebApplicationException(
                "refused", Response.status(409).entity(body).build()));
        var mapper = new ObjectMapper();
        when(jsonSerialization.serialize(any())).thenAnswer(inv -> mapper.writeValueAsString(inv.getArgument(0)));

        var result = mapper.readTree(tools.deleteAgent(AGENT_ID, 1, false, false));

        assertEquals("AGENT_HAS_OPEN_CONVERSATIONS", result.path("errorCode").asText(), result.toString());
        assertEquals("endAllActiveConversations=true", result.path("override").asText(), result.toString());
        assertEquals(1, result.path("openConversationsCount").asInt(), result.toString());
        assertTrue(result.path("error").asText().contains("not deleted"), result.toString());
    }

    /**
     * When the refusal body cannot be serialised, the fallback keeps the guard's
     * own message and code, and answers a stable message when the body's
     * {@code error} is not a string — never the text of an arbitrary object.
     */
    @Test
    void inUseRefusal_serialisationFailureFallsBackToTheGuardsMessageOrAStableOne() throws IOException {
        when(jsonSerialization.serialize(any())).thenThrow(new IOException("boom"));
        var mapper = new ObjectMapper();

        var authored = new LinkedHashMap<String, Object>();
        authored.put("error", "Still used by 2 workflow(s).");
        authored.put("code", "RESOURCE_IN_USE");
        var kept = mapper.readTree(tools.inUseRefusal(Response.status(409).entity(authored).build()));
        assertEquals("Still used by 2 workflow(s).", kept.path("error").asText(), kept.toString());
        assertEquals("RESOURCE_IN_USE", kept.path("errorCode").asText(), kept.toString());

        var odd = new LinkedHashMap<String, Object>();
        odd.put("error", new StringBuilder("internal detail"));
        odd.put("code", "RESOURCE_IN_USE");
        var stable = mapper.readTree(tools.inUseRefusal(Response.status(409).entity(odd).build()));
        assertEquals("The resource is in use", stable.path("error").asText(), stable.toString());
        assertEquals("RESOURCE_IN_USE", stable.path("errorCode").asText(), stable.toString());
    }

    @Test
    void deleteAgent_aRefusalTheStoreReturnsIsNotReportedAsDeleted() throws IOException {
        when(AgentStore.deleteAgent(AGENT_ID, 1, false, false)).thenReturn(Response.status(409).entity("stale version").build());
        when(jsonSerialization.serialize(any())).thenReturn("{\"action\":\"deleted\"}");

        String result = tools.deleteAgent(AGENT_ID, 1, false, false);

        assertFalse(result.contains("deleted\""), result);
        assertTrue(result.contains("CONFLICT"), result);
    }

    @Test
    void deleteAgent_aServerErrorTheStoreReturnsKeepsOnlyItsStatus() throws IOException {
        when(AgentStore.deleteAgent(AGENT_ID, 1, false, false))
                .thenReturn(Response.status(500).entity("com.mongodb.MongoTimeoutException at db-internal:27017").build());

        String result = tools.deleteAgent(AGENT_ID, 1, false, false);

        assertFalse(result.contains("db-internal"), result);
        assertTrue(result.contains("HTTP 500"), result);
        assertTrue(result.contains("INTERNAL"), result);
    }

    @Test
    void deleteAgent_handlesException() {
        when(AgentStore.deleteAgent(any(), anyInt(), anyBoolean(), anyBoolean())).thenThrow(new RuntimeException("Not found"));

        String result = tools.deleteAgent(AGENT_ID, 1, null, null);

        assertTrue(result.contains("error"));
        assertFalse(result.contains("Not found"), "an internal failure is not echoed to the caller");
        assertTrue(result.contains("reference"), result);
    }

    // --- createAgent validation ---

    @Test
    void createAgent_blankName_returnsError() {
        String result = tools.createAgent(null, "desc", null);
        assertTrue(result.contains("error"));
    }

    @Test
    void createAgent_emptyName_returnsError() {
        String result = tools.createAgent("  ", "desc", null);
        assertTrue(result.contains("error"));
    }

    // --- updateAgent ---

    @Test
    void updateAgent_blankAgentId_returnsError() {
        String result = tools.updateAgent(null, 1, "name", null, null, null);
        assertTrue(result.contains("error"));
    }

    @Test
    void updateAgent_emptyAgentId_returnsError() {
        String result = tools.updateAgent("  ", 1, "name", null, null, null);
        assertTrue(result.contains("error"));
    }

    @Test
    void updateAgent_withNameAndDescription_patchesDescriptor() throws IOException {
        when(jsonSerialization.serialize(any())).thenReturn("{\"action\":\"updated\"}");

        String result = tools.updateAgent(AGENT_ID, 1, "New Name", "New Desc", null, null);

        assertNotNull(result);
        verify(descriptorStore).patchDescriptor(eq(AGENT_ID), eq(1), any());
    }

    @Test
    void updateAgent_withRedeploy_callsDeployAgent() throws IOException {
        when(agentAdmin.deployAgent(any(), any(), anyInt(), anyBoolean(), anyBoolean())).thenReturn(Response.ok().build());
        when(jsonSerialization.serialize(any())).thenReturn("{\"action\":\"updated\"}");

        tools.updateAgent(AGENT_ID, 1, null, null, true, "production");

        verify(agentAdmin).deployAgent(any(), eq(AGENT_ID), eq(1), eq(true), eq(true));
    }

    @Test
    void updateAgent_redeployFails_stillReturnsResult() throws IOException {
        when(agentAdmin.deployAgent(any(), any(), anyInt(), anyBoolean(), anyBoolean()))
                .thenThrow(new RuntimeException("Deploy failed"));
        when(jsonSerialization.serialize(any())).thenReturn("{\"action\":\"updated\",\"redeployed\":false}");

        String result = tools.updateAgent(AGENT_ID, 1, null, null, true, null);

        assertNotNull(result);
    }

    @Test
    void updateAgent_handlesException() {
        doThrow(new RuntimeException("patch fail")).when(descriptorStore).patchDescriptor(any(), anyInt(), any());

        String result = tools.updateAgent(AGENT_ID, 1, "name", null, null, null);

        assertTrue(result.contains("error"));
    }

    // --- readWorkflow ---

    @Test
    void readWorkflow_blankId_returnsError() {
        String result = tools.readWorkflow(null, 1);
        assertTrue(result.contains("error"));
    }

    @Test
    void readWorkflow_emptyId_returnsError() {
        String result = tools.readWorkflow("  ", 1);
        assertTrue(result.contains("error"));
    }

    // --- readResource ---

    @Test
    void readResource_blankType_returnsError() {
        String result = tools.readResource(null, "id", 1);
        assertTrue(result.contains("error"));
    }

    @Test
    void readResource_blankId_returnsError() {
        String result = tools.readResource("behavior", null, 1);
        assertTrue(result.contains("error"));
    }

    @Test
    void readResource_emptyId_returnsError() {
        String result = tools.readResource("behavior", "  ", 1);
        assertTrue(result.contains("error"));
    }

    // --- updateResource ---

    @Test
    void updateResource_blankType_returnsError() {
        String result = tools.updateResource(null, "id", 1, "{}");
        assertTrue(result.contains("error"));
    }

    @Test
    void updateResource_blankId_returnsError() {
        String result = tools.updateResource("behavior", null, 1, "{}");
        assertTrue(result.contains("error"));
    }

    @Test
    void updateResource_blankConfig_returnsError() {
        String result = tools.updateResource("behavior", "id", 1, null);
        assertTrue(result.contains("error"));
    }

    // --- createResource ---

    @Test
    void createResource_blankType_returnsError() {
        String result = tools.createResource(null, "{}");
        assertTrue(result.contains("error"));
    }

    @Test
    void createResource_blankConfig_returnsError() {
        String result = tools.createResource("behavior", null);
        assertTrue(result.contains("error"));
    }

    // --- deleteResource ---

    @Test
    void deleteResource_blankType_returnsError() {
        String result = tools.deleteResource(null, "id", 1, false);
        assertTrue(result.contains("error"));
    }

    @Test
    void deleteResource_blankId_returnsError() {
        String result = tools.deleteResource("behavior", null, 1, false);
        assertTrue(result.contains("error"));
    }

    // --- applyAgentChanges ---

    @Test
    void applyAgentChanges_blankAgentId_returnsError() {
        String result = tools.applyAgentChanges(null, 1, "[{}]", false, null, null);
        assertTrue(result.contains("error"));
    }

    @Test
    void applyAgentChanges_blankMappings_returnsError() {
        String result = tools.applyAgentChanges(AGENT_ID, 1, null, false, null, null);
        assertTrue(result.contains("error"));
    }

    // --- listAgentResources ---

    @Test
    void listAgentResources_blankAgentId_returnsError() {
        String result = tools.listAgentResources(null, 1);
        assertTrue(result.contains("error"));
    }

    @Test
    void listAgentResources_emptyAgentId_returnsError() {
        String result = tools.listAgentResources("  ", 1);
        assertTrue(result.contains("error"));
    }

    // --- Agent Trigger CRUD validation ---

    @Test
    void createAgentTrigger_blankConfig_returnsError() {
        String result = tools.createAgentTrigger(null);
        assertTrue(result.contains("error"));
    }

    @Test
    void createAgentTrigger_emptyConfig_returnsError() {
        String result = tools.createAgentTrigger("  ");
        assertTrue(result.contains("error"));
    }

    @Test
    void updateAgentTrigger_blankIntent_returnsError() {
        String result = tools.updateAgentTrigger(null, "{}");
        assertTrue(result.contains("error"));
    }

    @Test
    void updateAgentTrigger_blankConfig_returnsError() {
        String result = tools.updateAgentTrigger("intent1", null);
        assertTrue(result.contains("error"));
    }

    @Test
    void deleteAgentTrigger_blankIntent_returnsError() {
        String result = tools.deleteAgentTrigger(null);
        assertTrue(result.contains("error"));
    }

    @Test
    void deleteAgentTrigger_emptyIntent_returnsError() {
        String result = tools.deleteAgentTrigger("  ");
        assertTrue(result.contains("error"));
    }

    // --- Schedule management validation ---

    @Test
    void deleteSchedule_blankId_returnsError() {
        String result = tools.deleteSchedule(null);
        assertTrue(result.contains("error"));
    }

    @Test
    void deleteSchedule_emptyId_returnsError() {
        String result = tools.deleteSchedule("  ");
        assertTrue(result.contains("error"));
    }

    @Test
    void fireScheduleNow_blankId_returnsError() {
        String result = tools.fireScheduleNow(null);
        assertTrue(result.contains("error"));
    }

    @Test
    void retryFailedSchedule_blankId_returnsError() {
        String result = tools.retryFailedSchedule(null);
        assertTrue(result.contains("error"));
    }

    @Test
    void readSchedule_blankId_returnsError() {
        String result = tools.readSchedule(null);
        assertTrue(result.contains("error"));
    }

    @Test
    void readSchedule_emptyId_returnsError() {
        String result = tools.readSchedule("  ");
        assertTrue(result.contains("error"));
    }

    // --- Channel integration validation ---

    @Test
    void readChannelIntegration_blankResourceId_returnsError() {
        String result = tools.readChannelIntegration(null, 1);
        assertTrue(result.contains("error"));
    }

    @Test
    void createChannelIntegration_blankConfig_returnsError() {
        String result = tools.createChannelIntegration(null);
        assertTrue(result.contains("error"));
    }

    @Test
    void updateChannelIntegration_blankResourceId_returnsError() {
        String result = tools.updateChannelIntegration(null, 1, "{}", null);
        assertTrue(result.contains("error"));
    }

    @Test
    void updateChannelIntegration_blankConfig_returnsError() {
        String result = tools.updateChannelIntegration("id", 1, null, null);
        assertTrue(result.contains("error"));
    }

    @Test
    void deleteChannelIntegration_blankResourceId_returnsError() {
        String result = tools.deleteChannelIntegration(null, 1, false);
        assertTrue(result.contains("error"));
    }

    // --- null defaults ---

    @Test
    void deployAgent_nullVersion_defaultsTo1() throws IOException {
        when(agentAdmin.deployAgent(any(), any(), anyInt(), anyBoolean(), anyBoolean())).thenReturn(Response.ok().build());
        when(jsonSerialization.serialize(any())).thenReturn("{\"action\":\"deployed\"}");

        tools.deployAgent(AGENT_ID, null, "production");

        verify(agentAdmin).deployAgent(any(), eq(AGENT_ID), eq(1), eq(true), eq(true));
    }

    @Test
    void undeployAgent_nullVersion_defaultsTo1() throws IOException {
        when(agentAdmin.undeployAgent(any(), any(), anyInt(), anyBoolean(), anyBoolean())).thenReturn(Response.ok().build());
        when(jsonSerialization.serialize(any())).thenReturn("{\"action\":\"undeployed\"}");

        tools.undeployAgent(AGENT_ID, null, "production", null);

        verify(agentAdmin).undeployAgent(any(), eq(AGENT_ID), eq(1), eq(false), eq(false));
    }

    @Test
    void deleteAgent_nullBooleans_defaultToFalse() throws IOException {
        when(AgentStore.deleteAgent(AGENT_ID, 1, false, false)).thenReturn(Response.ok().build());
        when(jsonSerialization.serialize(any())).thenReturn("{\"action\":\"deleted\"}");

        tools.deleteAgent(AGENT_ID, 1, null, null);

        verify(AgentStore).deleteAgent(AGENT_ID, 1, false, false);
    }

    // --- createSchedule validation ---

    @Test
    void createSchedule_blankAgentId_returnsError() {
        String result = tools.createSchedule(null, null, null, null, null, "name", null, null, null, null);
        assertTrue(result.contains("error"));
    }

    @Test
    void createSchedule_blankName_returnsError() {
        String result = tools.createSchedule(AGENT_ID, null, null, null, null, null, null, null, null, null);
        assertTrue(result.contains("error"));
    }

    /**
     * A parser that defers to this test's {@code jsonSerialization} mock, so the
     * existing {@code when(jsonSerialization.deserialize(...))} stubs keep
     * describing what these dispatch tests are actually about. Strictness itself is
     * covered by {@code StrictConfigurationParserTest}; here the only thing that
     * matters is that each resource type reaches the right store.
     */
    private StrictConfigurationParser strictConfigurationParser() {
        var parser = mock(StrictConfigurationParser.class);
        try {
            lenient().when(parser.parse(anyString(), any()))
                    .thenAnswer(invocation -> jsonSerialization.deserialize(invocation.getArgument(0), invocation.getArgument(1)));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return parser;
    }
}
