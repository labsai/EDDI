/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mcp;

import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.triggermanagement.IRestAgentTriggerStore;
import ai.labs.eddi.engine.triggermanagement.IUserConversationStore;
import ai.labs.eddi.configs.agents.IRestAgentStore;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.datastore.IResourceStore.ResourceNotFoundException;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IConversationService.ConversationResponseHandler;
import ai.labs.eddi.engine.api.IConversationService.ConversationResult;
import ai.labs.eddi.engine.api.IRestAgentAdministration;
import ai.labs.eddi.engine.api.IRestAgentEngine;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.audit.rest.IRestAuditStore;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.model.*;
import ai.labs.eddi.engine.security.ConversationAccessGuard;
import ai.labs.eddi.engine.security.OwnershipValidator;
import ai.labs.eddi.engine.triggermanagement.model.AgentTriggerConfiguration;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.engine.runtime.BoundedLogStore;
import ai.labs.eddi.engine.runtime.client.factory.IRestInterfaceFactory;
import ai.labs.eddi.engine.triggermanagement.model.UserConversation;
import java.util.LinkedHashMap;
import ai.labs.eddi.secrets.SecretResolver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.net.URI;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.quarkus.security.identity.SecurityIdentity;
import jakarta.ws.rs.NotFoundException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for McpConversationTools — MCP tools for Agent conversations.
 */
class McpConversationToolsTest {

    private static final String AGENT_ID = "test-agent-id";
    private static final String CONV_ID = "test-conv-id";

    private IConversationService conversationService;
    private IRestAgentAdministration agentAdmin;
    private IRestAgentStore AgentStore;
    private IJsonSerialization jsonSerialization;
    private BoundedLogStore boundedLogStore;
    private IRestAuditStore auditStore;
    private IRestAgentTriggerStore AgentTriggerStore;
    private IUserConversationStore userConversationStore;
    private IRestAgentEngine RestAgentEngine;
    private McpConversationTools tools;

    @BeforeEach
    void setUp() throws Exception {
        conversationService = mock(IConversationService.class);
        agentAdmin = mock(IRestAgentAdministration.class);
        AgentStore = mock(IRestAgentStore.class);
        jsonSerialization = mock(IJsonSerialization.class);
        var restInterfaceFactory = mock(IRestInterfaceFactory.class);
        boundedLogStore = mock(BoundedLogStore.class);
        auditStore = mock(IRestAuditStore.class);
        AgentTriggerStore = mock(IRestAgentTriggerStore.class);
        userConversationStore = mock(IUserConversationStore.class);
        // The claim is the store's default method; let it run over the stubs below.
        lenient().when(userConversationStore.createOrAdopt(any())).thenCallRealMethod();
        // The claim path's primary read defaults to readUserConversation, so the
        // stubs of that read decide it too.
        lenient().doCallRealMethod().when(userConversationStore).readUserConversationFromPrimary(any(), any());
        RestAgentEngine = mock(IRestAgentEngine.class);
        // Default: lenient serialize returns empty JSON
        lenient().when(jsonSerialization.serialize(any())).thenReturn("{}");
        var mockIdentity = mock(SecurityIdentity.class);
        lenient().when(mockIdentity.isAnonymous()).thenReturn(true);
        // Authorization disabled: the guard admits every caller (an unstubbed
        // descriptor store reads back no descriptor, i.e. no owner to check against).
        var conversationAccessGuard = new ConversationAccessGuard(mockIdentity, new OwnershipValidator(false),
                mock(IConversationDescriptorStore.class));
        tools = new McpConversationTools(conversationService, agentAdmin, AgentStore, restInterfaceFactory, jsonSerialization, boundedLogStore,
                auditStore, AgentTriggerStore, userConversationStore, RestAgentEngine, mockIdentity, conversationAccessGuard,
                mock(ResourceAccessGuard.class), false);
    }

    // --- listAgents ---

    @Test
    void listAgents_returnsDeployedAgents() throws IOException {
        var status = new AgentDeploymentStatus();
        status.setAgentId(AGENT_ID);
        when(agentAdmin.getDeploymentStatuses(Environment.production)).thenReturn(List.of(status));
        when(jsonSerialization.serialize(any())).thenReturn("[{\"agentId\":\"test-agent-id\"}]");

        String result = tools.listAgents("production");

        assertNotNull(result);
        assertTrue(result.contains("test-agent-id"));
        verify(agentAdmin).getDeploymentStatuses(Environment.production);
    }

    @Test
    void listAgents_defaultsToProduction() throws IOException {
        when(agentAdmin.getDeploymentStatuses(Environment.production)).thenReturn(Collections.emptyList());
        when(jsonSerialization.serialize(any())).thenReturn("[]");

        tools.listAgents(null);

        verify(agentAdmin).getDeploymentStatuses(Environment.production);
    }

    @Test
    void listAgents_handlesException() {
        when(agentAdmin.getDeploymentStatuses(any())).thenThrow(new RuntimeException("Service down"));

        String result = tools.listAgents("production");

        assertTrue(result.contains("error"));
        assertFalse(result.contains("Service down"), "an internal failure is not echoed to the caller");
    }

    // --- listAgentConfigs ---

    @Test
    void listAgentConfigs_returnsDescriptors() throws IOException {
        var descriptor = new DocumentDescriptor();
        when(AgentStore.readAgentDescriptors("", 0, 20, "")).thenReturn(List.of(descriptor));
        when(jsonSerialization.serialize(any())).thenReturn("[{\"name\":\"TestAgent\"}]");

        String result = tools.listAgentConfigs(null, null);

        assertNotNull(result);
        verify(AgentStore).readAgentDescriptors("", 0, 20, "");
    }

    @Test
    void listAgentConfigs_withFilterAndLimit() throws IOException {
        when(AgentStore.readAgentDescriptors("search", 0, 5, "")).thenReturn(Collections.emptyList());
        when(jsonSerialization.serialize(any())).thenReturn("[]");

        tools.listAgentConfigs("search", 5);

        verify(AgentStore).readAgentDescriptors("search", 0, 5, "");
    }

    // --- createConversation ---

    @Test
    void createConversation_unwrappedVaultRefusal_isNotEchoed() throws Exception {
        var refusal = new SecretResolver.MisconfiguredVaultReferenceException("API call 'weather': header references ${vault:acme/api-key}",
                new IllegalStateException("x"));
        when(conversationService.startConversation(any(), any(), any(), any())).thenThrow(refusal);

        String result = tools.createConversation(AGENT_ID, "production");

        assertTrue(result.contains("configuration cannot run"), result);
        assertFalse(result.contains("vault:"), result);
        assertFalse(result.contains("weather"), result);
    }

    @Test
    void createConversation_returnsConversationId() throws Exception {
        when(conversationService.startConversation(eq(Environment.production), eq(AGENT_ID), isNull(), anyMap()))
                .thenReturn(new ConversationResult(CONV_ID, URI.create("eddi://conv/" + CONV_ID)));
        when(jsonSerialization.serialize(any(Map.class))).thenReturn("{\"conversationId\":\"test-conv-id\"}");

        String result = tools.createConversation(AGENT_ID, "production");

        assertNotNull(result);
        assertTrue(result.contains("test-conv-id"));
    }

    @Test
    void createConversation_agentNotReady_returnsError() throws Exception {
        when(conversationService.startConversation(any(), eq(AGENT_ID), isNull(), anyMap()))
                .thenThrow(new IConversationService.AgentNotReadyException("Agent not deployed"));

        String result = tools.createConversation(AGENT_ID, null);

        assertTrue(result.contains("error"));
        assertTrue(result.contains("Agent not deployed"));
    }

    // --- talkToAgent ---

    @Test
    void talkToAgent_sendsMessageAndReturnsResponse() throws Exception {
        doAnswer(invocation -> {
            // ConversationResponseHandler is arg index 6 (0-indexed) in conversation-only
            // overload
            ConversationResponseHandler handler = invocation.getArgument(6);
            handler.onComplete(new SimpleConversationMemorySnapshot());
            return null;
        }).when(conversationService).say(eq(CONV_ID), anyBoolean(), anyBoolean(), anyList(), any(InputData.class), anyBoolean(),
                any(ConversationResponseHandler.class));

        when(jsonSerialization.serialize(any(LinkedHashMap.class)))
                .thenReturn("{\"conversationState\":\"READY\",\"response\":{\"conversationSteps\":[]}}");

        String result = tools.talkToAgent(AGENT_ID, CONV_ID, "Hello agent!", "production", null);

        assertNotNull(result);
        assertTrue(result.contains("conversationState"));

        // Verify the message was sent correctly
        ArgumentCaptor<InputData> inputCaptor = ArgumentCaptor.forClass(InputData.class);
        verify(conversationService).say(eq(CONV_ID), eq(false), eq(true), eq(Collections.emptyList()), inputCaptor.capture(), eq(false), any());

        assertEquals("Hello agent!", inputCaptor.getValue().getInput());
    }

    @Test
    void talkToAgent_nullSnapshot_returnsError() throws Exception {
        doAnswer(invocation -> {
            ConversationResponseHandler handler = invocation.getArgument(6);
            handler.onComplete(null); // null snapshot triggers completeExceptionally
            return null;
        }).when(conversationService).say(any(), anyBoolean(), anyBoolean(), anyList(), any(), anyBoolean(), any(ConversationResponseHandler.class));

        String result = tools.talkToAgent(AGENT_ID, CONV_ID, "Hello!", null, null);

        assertTrue(result.contains("error"));
        assertTrue(result.contains("null response"));
    }

    @Test
    void talkToAgent_handlesServiceException() throws Exception {
        doThrow(new RuntimeException("Connection lost")).when(conversationService).say(any(), anyBoolean(), anyBoolean(), anyList(), any(),
                anyBoolean(), any());

        String result = tools.talkToAgent(AGENT_ID, CONV_ID, "Hello!", null, null);

        assertTrue(result.contains("error"));
        assertFalse(result.contains("Connection lost"), "an internal failure is not echoed to the caller");
        assertTrue(result.contains("reference"), result);
    }

    // --- chatWithAgent (composite) ---

    @Test
    void chatWithAgent_createsConversationAndSendsMessage() throws Exception {
        // Mock conversation creation
        when(conversationService.startConversation(eq(Environment.production), eq(AGENT_ID), isNull(), anyMap()))
                .thenReturn(new ConversationResult(CONV_ID, URI.create("eddi://conv/" + CONV_ID)));

        // Mock say — conversation-only overload (7 args)
        doAnswer(invocation -> {
            ConversationResponseHandler handler = invocation.getArgument(6);
            handler.onComplete(new SimpleConversationMemorySnapshot());
            return null;
        }).when(conversationService).say(eq(CONV_ID), anyBoolean(), anyBoolean(), anyList(), any(InputData.class), anyBoolean(),
                any(ConversationResponseHandler.class));

        when(jsonSerialization.serialize(any(Map.class))).thenReturn("{\"conversationId\":\"test-conv-id\",\"response\":{}}");

        String result = tools.chatWithAgent(AGENT_ID, "Hello!", null, "production", null);

        assertNotNull(result);
        assertTrue(result.contains("test-conv-id"));
        verify(conversationService).startConversation(any(), eq(AGENT_ID), isNull(), anyMap());
        verify(conversationService).say(eq(CONV_ID), anyBoolean(), anyBoolean(), anyList(), any(), anyBoolean(), any());
    }

    @Test
    void chatWithAgent_reusesExistingConversation() throws Exception {
        doAnswer(invocation -> {
            ConversationResponseHandler handler = invocation.getArgument(6);
            handler.onComplete(new SimpleConversationMemorySnapshot());
            return null;
        }).when(conversationService).say(eq(CONV_ID), anyBoolean(), anyBoolean(), anyList(), any(InputData.class), anyBoolean(),
                any(ConversationResponseHandler.class));

        when(jsonSerialization.serialize(any(Map.class))).thenReturn("{\"conversationId\":\"test-conv-id\"}");

        tools.chatWithAgent(AGENT_ID, "Follow-up", CONV_ID, null, null);

        // Should NOT create a new conversation
        verify(conversationService, never()).startConversation(any(), any(), any(), anyMap());
        // Should send message to existing conversation
        verify(conversationService).say(eq(CONV_ID), anyBoolean(), anyBoolean(), anyList(), any(), anyBoolean(), any());
    }

    // --- readConversation ---

    @Test
    void readConversation_defaultsToCurrentStepOnly() throws Exception {
        var snapshot = new SimpleConversationMemorySnapshot();
        when(conversationService.readConversation(eq(CONV_ID), eq(false), eq(true), eq(Collections.emptyList()))).thenReturn(snapshot);
        when(jsonSerialization.serialize(snapshot)).thenReturn("{\"agentId\":\"test-agent-id\"}");

        String result = tools.readConversation(AGENT_ID, CONV_ID, "production", null, null, null);

        assertNotNull(result);
        assertTrue(result.contains("test-agent-id"));
        // Verify currentStepOnly defaults to true
        verify(conversationService).readConversation(any(), eq(false), eq(true), anyList());
    }

    @Test
    void readConversation_withReturningFields() throws Exception {
        var output = new ConversationOutput();
        output.put("input", "hello");
        output.put("output", List.of("hi"));
        output.put("actions", List.of("greet"));
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationOutputs(List.of(output));
        when(conversationService.readConversation(eq(CONV_ID), eq(false), eq(false), anyList())).thenReturn(snapshot);
        when(jsonSerialization.serialize(snapshot)).thenReturn("{}");

        tools.readConversation(AGENT_ID, CONV_ID, "production", false, false, " input , output ");

        // Output keys are not sections: the service is asked for conversationOutputs
        // (it filters by section only — passing "input" dropped every section) and the
        // keys select within it.
        verify(conversationService).readConversation(any(), eq(false), eq(false), eq(List.of("conversationOutputs")));
        assertEquals(1, snapshot.getConversationOutputs().size());
        assertEquals(Set.of("input", "output"), snapshot.getConversationOutputs().getFirst().keySet());
    }

    @Test
    void readConversation_sectionNamesPassThroughAndKeepTheWholeSection() throws Exception {
        var output = new ConversationOutput();
        output.put("input", "hello");
        output.put("actions", List.of("greet"));
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationOutputs(List.of(output));
        when(conversationService.readConversation(eq(CONV_ID), eq(false), eq(true), anyList())).thenReturn(snapshot);
        when(jsonSerialization.serialize(snapshot)).thenReturn("{}");

        tools.readConversation(AGENT_ID, CONV_ID, null, null, null, "conversationOutputs,conversationProperties,input");

        verify(conversationService).readConversation(any(), eq(false), eq(true), eq(List.of("conversationOutputs", "conversationProperties")));
        assertEquals(Set.of("input", "actions"), snapshot.getConversationOutputs().getFirst().keySet());
    }

    @Test
    void readConversation_notFound_returnsError() throws Exception {
        when(conversationService.readConversation(any(), anyBoolean(), anyBoolean(), anyList()))
                .thenThrow(new ResourceNotFoundException("Not found"));

        String result = tools.readConversation(AGENT_ID, "unknown-id", null, null, null, null);

        assertTrue(result.contains("error"));
    }

    // --- readConversationLog ---

    @Test
    void readConversationLog_returnsText() throws Exception {
        when(conversationService.readConversationLog(eq(CONV_ID), eq("text"), eq(50)))
                .thenReturn(new IConversationService.ConversationLogResult("User: Hi\nAgent: Hello!", "text/plain"));

        String result = tools.readConversationLog(CONV_ID, null);

        assertEquals("User: Hi\nAgent: Hello!", result);
    }

    @Test
    void readConversationLog_handlesException() throws Exception {
        when(conversationService.readConversationLog(eq(CONV_ID), eq("text"), eq(50))).thenThrow(new RuntimeException("Conversation not found"));

        String result = tools.readConversationLog(CONV_ID, null);

        assertTrue(result.contains("error"));
        assertFalse(result.contains("Conversation not found"), "an internal failure is not echoed to the caller");
    }

    // --- input validation ---

    @Test
    void talkToAgent_nullAgentId_returnsError() {
        String result = tools.talkToAgent(null, CONV_ID, "Hello!", null, null);
        assertTrue(result.contains("error"));
        assertTrue(result.contains("agentId is required"));
    }

    @Test
    void talkToAgent_nullConversationId_returnsError() {
        String result = tools.talkToAgent(AGENT_ID, null, "Hello!", null, null);
        assertTrue(result.contains("error"));
        assertTrue(result.contains("conversationId is required"));
    }

    @Test
    void talkToAgent_nullMessage_returnsError() {
        String result = tools.talkToAgent(AGENT_ID, CONV_ID, null, null, null);
        assertTrue(result.contains("error"));
        assertTrue(result.contains("message is required"));
    }

    @Test
    void chatWithAgent_nullAgentId_returnsError() {
        String result = tools.chatWithAgent(null, "Hello!", null, null, null);
        assertTrue(result.contains("error"));
        assertTrue(result.contains("agentId is required"));
    }

    @Test
    void chatWithAgent_nullMessage_returnsError() {
        String result = tools.chatWithAgent(AGENT_ID, null, null, null, null);
        assertTrue(result.contains("error"));
        assertTrue(result.contains("message is required"));
    }

    @Test
    void chatWithAgent_conversationCreationFails_returnsError() throws Exception {
        when(conversationService.startConversation(any(), eq(AGENT_ID), isNull(), anyMap()))
                .thenThrow(new IConversationService.AgentNotReadyException("Agent not deployed"));

        String result = tools.chatWithAgent(AGENT_ID, "Hello!", null, null, null);

        assertTrue(result.contains("error"));
        assertTrue(result.contains("Agent not deployed"));
    }

    @Test
    void createConversation_nullAgentId_returnsError() {
        String result = tools.createConversation(null, null);
        assertTrue(result.contains("error"));
        assertTrue(result.contains("agentId is required"));
    }

    // --- readAgentLogs ---

    @Test
    void readAgentLogs_returnsFilteredEntries() throws IOException {
        var entry = new LogEntry(System.currentTimeMillis(), "ERROR", "ai.labs.test", "Something failed", null, AGENT_ID, 1, CONV_ID, null, "inst-1");
        when(boundedLogStore.getEntries(AGENT_ID, CONV_ID, "ERROR", 50)).thenReturn(List.of(entry));
        when(jsonSerialization.serialize(any())).thenReturn("{\"count\":1,\"entries\":[]}");

        String result = tools.readAgentLogs(AGENT_ID, CONV_ID, "ERROR", null);

        assertNotNull(result);
        verify(boundedLogStore).getEntries(AGENT_ID, CONV_ID, "ERROR", 50);
    }

    @Test
    void readAgentLogs_allNullFilters_returnsAll() throws IOException {
        when(boundedLogStore.getEntries(null, null, null, 50)).thenReturn(Collections.emptyList());
        when(jsonSerialization.serialize(any())).thenReturn("{\"count\":0}");

        tools.readAgentLogs(null, null, null, null);

        verify(boundedLogStore).getEntries(null, null, null, 50);
    }

    @Test
    void readAgentLogs_handlesException() {
        when(boundedLogStore.getEntries(any(), any(), any(), anyInt())).thenThrow(new RuntimeException("Ring buffer error"));

        String result = tools.readAgentLogs(AGENT_ID, null, null, 10);

        assertTrue(result.contains("error"));
        assertFalse(result.contains("Ring buffer error"), "an internal failure is not echoed to the caller");
    }

    // --- readAuditTrail ---

    @Test
    void readAuditTrail_returnsEntries() throws IOException {
        var auditEntry = new AuditEntry("ae1", CONV_ID, AGENT_ID, 1, "user1", "production", 0, "ai.labs.llm", "langchain", 0, 150,
                Map.of("input", "hello"), Map.of("output", "hi"), null, null, List.of("send_output"), 0.001, Instant.now(), null, null);
        when(auditStore.getAuditTrail(CONV_ID, 0, 20)).thenReturn(List.of(auditEntry));
        when(jsonSerialization.serialize(any())).thenReturn("{\"count\":1}");

        String result = tools.readAuditTrail(CONV_ID, null);

        assertNotNull(result);
        verify(auditStore).getAuditTrail(CONV_ID, 0, 20);
    }

    @Test
    void readAuditTrail_missingConversationId_returnsError() {
        String result = tools.readAuditTrail(null, null);
        assertTrue(result.contains("error"));
        assertTrue(result.contains("conversationId is required"));
    }

    // --- discover_agents ---

    @Test
    void discoverAgents_returnsEnrichedList() throws IOException {
        var status = new AgentDeploymentStatus();
        status.setAgentId(AGENT_ID);
        status.setStatus(Deployment.Status.READY);
        status.setEnvironment(Environment.production);
        var descriptor = new DocumentDescriptor();
        descriptor.setName("Test Agent");
        descriptor.setDescription("A test agent");
        status.setDescriptor(descriptor);

        when(agentAdmin.getDeploymentStatuses(Environment.production)).thenReturn(List.of(status));

        var trigger = new AgentTriggerConfiguration();
        trigger.setIntent("test_intent");
        var deployment = new AgentDeployment();
        deployment.setAgentId(AGENT_ID);
        trigger.setAgentDeployments(List.of(deployment));
        when(AgentTriggerStore.readAllAgentTriggers()).thenReturn(List.of(trigger));
        when(jsonSerialization.serialize(any())).thenReturn("{\"count\":1}");

        String result = tools.discoverAgents(null, "production");

        assertNotNull(result);
        verify(agentAdmin).getDeploymentStatuses(Environment.production);
        verify(AgentTriggerStore).readAllAgentTriggers();
    }

    @Test
    void discoverAgents_withFilter_filtersResults() throws IOException {
        var status = new AgentDeploymentStatus();
        status.setAgentId(AGENT_ID);
        status.setStatus(Deployment.Status.READY);
        status.setEnvironment(Environment.production);
        var descriptor = new DocumentDescriptor();
        descriptor.setName("Test Agent");
        status.setDescriptor(descriptor);

        when(agentAdmin.getDeploymentStatuses(Environment.production)).thenReturn(List.of(status));
        when(AgentTriggerStore.readAllAgentTriggers()).thenReturn(Collections.emptyList());
        when(jsonSerialization.serialize(any())).thenReturn("{\"count\":1}");

        String result = tools.discoverAgents("Test", "production");

        assertNotNull(result);
    }

    @Test
    void discoverAgents_triggerReadFailure_stillReturns() throws IOException {
        var status = new AgentDeploymentStatus();
        status.setAgentId(AGENT_ID);
        status.setStatus(Deployment.Status.READY);
        status.setEnvironment(Environment.production);
        var descriptor = new DocumentDescriptor();
        descriptor.setName("Test Agent");
        status.setDescriptor(descriptor);

        when(agentAdmin.getDeploymentStatuses(Environment.production)).thenReturn(List.of(status));
        when(AgentTriggerStore.readAllAgentTriggers()).thenThrow(new RuntimeException("trigger error"));
        when(jsonSerialization.serialize(any())).thenReturn("{\"count\":1}");

        String result = tools.discoverAgents(null, "production");

        // Should still return results — trigger read is non-fatal
        assertNotNull(result);
        assertFalse(result.contains("error"));
    }

    // --- chat_managed ---

    @Test
    void chatManaged_missingIntent_returnsError() {
        String result = tools.chatManaged(null, "user1", "hello", "production");
        assertTrue(result.contains("error"));
        assertTrue(result.contains("intent is required"));
    }

    @Test
    void chatManaged_missingUserId_returnsError() {
        String result = tools.chatManaged("support", null, "hello", "production");
        assertTrue(result.contains("error"));
        assertTrue(result.contains("userId is required"));
    }

    @Test
    void chatManaged_missingMessage_returnsError() {
        String result = tools.chatManaged("support", "user1", null, "production");
        assertTrue(result.contains("error"));
        assertTrue(result.contains("message is required"));
    }

    @Test
    void chatManaged_noTriggerConfigured_returnsError() throws Exception {
        when(userConversationStore.readUserConversation("no_trigger", "user1"))
                .thenReturn(null);
        when(AgentTriggerStore.readAgentTrigger("no_trigger")).thenReturn(null);

        String result = tools.chatManaged("no_trigger", "user1", "hello", "production");

        assertTrue(result.contains("error"));
    }

    @Test
    void chatManaged_happyPath_createsConversationAndSendsMessage() throws Exception {
        // No existing UserConversation
        when(userConversationStore.readUserConversation("support", "user1"))
                .thenReturn(null);

        // Trigger exists with a deployment
        var trigger = new AgentTriggerConfiguration();
        trigger.setIntent("support");
        var deployment = new AgentDeployment();
        deployment.setAgentId(AGENT_ID);
        deployment.setEnvironment(Environment.production);
        deployment.setInitialContext(Collections.emptyMap());
        trigger.setAgentDeployments(List.of(deployment));
        when(AgentTriggerStore.readAgentTrigger("support")).thenReturn(trigger);

        // Conversation creation succeeds
        when(conversationService.startConversation(eq(Environment.production), eq(AGENT_ID), eq("user1"), anyMap()))
                .thenReturn(new ConversationResult(CONV_ID, URI.create("eddi://conv/" + CONV_ID)));

        // Mock say for sendMessageAndWait
        doAnswer(invocation -> {
            ConversationResponseHandler handler = invocation.getArgument(6);
            handler.onComplete(new SimpleConversationMemorySnapshot());
            return null;
        }).when(conversationService).say(eq(CONV_ID), anyBoolean(), anyBoolean(), anyList(),
                any(InputData.class), anyBoolean(), any(ConversationResponseHandler.class));

        when(jsonSerialization.serialize(any(LinkedHashMap.class))).thenReturn(
                "{\"intent\":\"support\",\"conversationId\":\"test-conv-id\",\"agentId\":\"test-agent-id\"}");

        String result = tools.chatManaged("support", "user1", "Hello!", "production");

        assertNotNull(result);
        assertTrue(result.contains("test-conv-id"));
        verify(userConversationStore).createUserConversation(any());
        verify(conversationService).startConversation(any(), eq(AGENT_ID), eq("user1"), anyMap());
    }

    @Test
    void chatManaged_existingConversation_reusesIt() throws Exception {
        // Existing UserConversation found
        var existing = new UserConversation(
                "support", "user1", Environment.production, AGENT_ID, CONV_ID);
        when(userConversationStore.readUserConversation("support", "user1")).thenReturn(existing);

        // Trigger still exists
        var trigger = new AgentTriggerConfiguration();
        trigger.setIntent("support");
        when(AgentTriggerStore.readAgentTrigger("support")).thenReturn(trigger);

        // Conversation state is READY (not ended)
        when(RestAgentEngine.getConversationState(CONV_ID))
                .thenReturn(ConversationState.READY);

        // Mock say
        doAnswer(invocation -> {
            ConversationResponseHandler handler = invocation.getArgument(6);
            handler.onComplete(new SimpleConversationMemorySnapshot());
            return null;
        }).when(conversationService).say(eq(CONV_ID), anyBoolean(), anyBoolean(), anyList(),
                any(InputData.class), anyBoolean(), any(ConversationResponseHandler.class));

        when(jsonSerialization.serialize(any(LinkedHashMap.class))).thenReturn("{\"conversationId\":\"test-conv-id\"}");

        tools.chatManaged("support", "user1", "Follow-up message", "production");

        // Should NOT create a new conversation — should reuse existing
        verify(conversationService, never()).startConversation(any(), any(), any(), anyMap());
        verify(userConversationStore, never()).createUserConversation(any());
    }

    @Test
    void chatManaged_staleConversation_recreatesFresh() throws Exception {
        // Existing UserConversation references a deleted conversation
        var existing = new UserConversation(
                "support", "user1", Environment.production, AGENT_ID, "deleted-conv-id");
        when(userConversationStore.readUserConversation("support", "user1")).thenReturn(existing);

        // Trigger still exists
        var trigger = new AgentTriggerConfiguration();
        trigger.setIntent("support");
        var deployment = new AgentDeployment();
        deployment.setAgentId(AGENT_ID);
        deployment.setEnvironment(Environment.production);
        deployment.setInitialContext(Collections.emptyMap());
        trigger.setAgentDeployments(List.of(deployment));
        when(AgentTriggerStore.readAgentTrigger("support")).thenReturn(trigger);

        // getConversationState throws — conversation no longer exists
        when(RestAgentEngine.getConversationState("deleted-conv-id"))
                .thenThrow(new IConversationService.ConversationNotFoundException("Conversation not found"));

        // New conversation creation succeeds
        when(conversationService.startConversation(eq(Environment.production), eq(AGENT_ID), eq("user1"), anyMap()))
                .thenReturn(new ConversationResult("new-conv-id", URI.create("eddi://conv/new-conv-id")));

        // Mock say
        doAnswer(invocation -> {
            ConversationResponseHandler handler = invocation.getArgument(6);
            handler.onComplete(new SimpleConversationMemorySnapshot());
            return null;
        }).when(conversationService).say(eq("new-conv-id"), anyBoolean(), anyBoolean(), anyList(),
                any(InputData.class), anyBoolean(), any(ConversationResponseHandler.class));

        when(jsonSerialization.serialize(any(LinkedHashMap.class))).thenReturn("{\"conversationId\":\"new-conv-id\"}");

        tools.chatManaged("support", "user1", "Hello!", "production");

        // Should clean up stale mapping and create a new one
        verify(userConversationStore).deleteUserConversationIfMatches("support", "user1", "deleted-conv-id");
        verify(userConversationStore).createUserConversation(any());
        verify(conversationService).startConversation(any(), eq(AGENT_ID), eq("user1"), anyMap());
    }

    @Test
    void chatManaged_purgedConversation_guardNotFound_recreatesFresh() throws Exception {
        // Regression (review #1): once the mapped conversation is permanently deleted
        // or swept by retention, the conversation guard answers a non-admin with a
        // JAX-RS NotFoundException, not ConversationNotFoundException. That used to
        // escape before the stale mapping was removed, failing every later call.
        var existing = new UserConversation(
                "support", "user1", Environment.production, AGENT_ID, "purged-conv-id");
        when(userConversationStore.readUserConversation("support", "user1")).thenReturn(existing);

        var trigger = new AgentTriggerConfiguration();
        trigger.setIntent("support");
        var deployment = new AgentDeployment();
        deployment.setAgentId(AGENT_ID);
        deployment.setEnvironment(Environment.production);
        deployment.setInitialContext(Collections.emptyMap());
        trigger.setAgentDeployments(List.of(deployment));
        when(AgentTriggerStore.readAgentTrigger("support")).thenReturn(trigger);

        when(RestAgentEngine.getConversationState("purged-conv-id"))
                .thenThrow(new NotFoundException("Conversation not found"));

        when(conversationService.startConversation(eq(Environment.production), eq(AGENT_ID), eq("user1"), anyMap()))
                .thenReturn(new ConversationResult("new-conv-id", URI.create("eddi://conv/new-conv-id")));
        doAnswer(invocation -> {
            ConversationResponseHandler handler = invocation.getArgument(6);
            handler.onComplete(new SimpleConversationMemorySnapshot());
            return null;
        }).when(conversationService).say(eq("new-conv-id"), anyBoolean(), anyBoolean(), anyList(),
                any(InputData.class), anyBoolean(), any(ConversationResponseHandler.class));
        when(jsonSerialization.serialize(any(LinkedHashMap.class))).thenReturn("{\"conversationId\":\"new-conv-id\"}");

        String result = tools.chatManaged("support", "user1", "Hello!", "production");

        assertFalse(result.contains("\"error\""), "expected a reply, got: " + result);
        verify(userConversationStore).deleteUserConversationIfMatches("support", "user1", "purged-conv-id");
        verify(userConversationStore).createUserConversation(any());
        verify(conversationService).startConversation(any(), eq(AGENT_ID), eq("user1"), anyMap());
    }

    @Test
    void chatManaged_endedConversation_recreatesFresh() throws Exception {
        // Existing UserConversation references an ended conversation
        var existing = new UserConversation(
                "support", "user1", Environment.production, AGENT_ID, "ended-conv-id");
        when(userConversationStore.readUserConversation("support", "user1")).thenReturn(existing);

        // Trigger still exists
        var trigger = new AgentTriggerConfiguration();
        trigger.setIntent("support");
        var deployment = new AgentDeployment();
        deployment.setAgentId(AGENT_ID);
        deployment.setEnvironment(Environment.production);
        deployment.setInitialContext(Collections.emptyMap());
        trigger.setAgentDeployments(List.of(deployment));
        when(AgentTriggerStore.readAgentTrigger("support")).thenReturn(trigger);

        // getConversationState returns ENDED
        when(RestAgentEngine.getConversationState("ended-conv-id"))
                .thenReturn(ConversationState.ENDED);

        // New conversation creation succeeds
        when(conversationService.startConversation(eq(Environment.production), eq(AGENT_ID), eq("user1"), anyMap()))
                .thenReturn(new ConversationResult("new-conv-id", URI.create("eddi://conv/new-conv-id")));

        // Mock say
        doAnswer(invocation -> {
            ConversationResponseHandler handler = invocation.getArgument(6);
            handler.onComplete(new SimpleConversationMemorySnapshot());
            return null;
        }).when(conversationService).say(eq("new-conv-id"), anyBoolean(), anyBoolean(), anyList(),
                any(InputData.class), anyBoolean(), any(ConversationResponseHandler.class));

        when(jsonSerialization.serialize(any(LinkedHashMap.class))).thenReturn("{\"conversationId\":\"new-conv-id\"}");

        tools.chatManaged("support", "user1", "Hello!", "production");

        // Should delete ended conversation and create a new one
        verify(userConversationStore).deleteUserConversationIfMatches("support", "user1", "ended-conv-id");
        verify(userConversationStore).createUserConversation(any());
        verify(conversationService).startConversation(any(), eq(AGENT_ID), eq("user1"), anyMap());
    }

    @Test
    void chatManaged_transientStateError_doesNotRecreate() throws Exception {
        // Existing UserConversation is valid
        var existing = new UserConversation(
                "support", "user1", Environment.production, AGENT_ID, CONV_ID);
        when(userConversationStore.readUserConversation("support", "user1")).thenReturn(existing);

        // Trigger still exists
        var trigger = new AgentTriggerConfiguration();
        trigger.setIntent("support");
        when(AgentTriggerStore.readAgentTrigger("support")).thenReturn(trigger);

        // getConversationState throws a transient error (NOT NotFoundException)
        when(RestAgentEngine.getConversationState(CONV_ID))
                .thenThrow(new RuntimeException("Database connection timeout"));

        String result = tools.chatManaged("support", "user1", "Hello!", "production");

        // Should NOT delete the mapping — transient errors must propagate,
        // not silently discard a valid conversation
        verify(userConversationStore, never()).deleteUserConversation(any(), any());
        verify(userConversationStore, never()).deleteUserConversationIfMatches(any(), any(), any());
        verify(conversationService, never()).startConversation(any(), any(), any(), anyMap());
        assertTrue(result.contains("error"));
        assertFalse(result.contains("Database connection timeout"), "an internal failure is not echoed to the caller");
    }

    @Test
    void chatManaged_triggerDeleted_returnsError() throws Exception {
        // Existing UserConversation found
        var existing = new UserConversation(
                "deleted_intent", "user1", Environment.production, AGENT_ID, CONV_ID);
        when(userConversationStore.readUserConversation("deleted_intent", "user1")).thenReturn(existing);

        // Trigger was deleted — readAgentTrigger throws ResourceNotFoundException via
        // sneakyThrow (bypasses checked exception declaration). Mockito's thenThrow()
        // validates declared exceptions, so we use doAnswer to replicate sneakyThrow.
        doAnswer(inv -> {
            throw new ResourceNotFoundException("Trigger not found");
        }).when(AgentTriggerStore).readAgentTrigger("deleted_intent");

        String result = tools.chatManaged("deleted_intent", "user1", "hello", "production");

        assertTrue(result.contains("error"));
        assertTrue(result.contains("no longer exists"));
        // Should clean up stale UserConversation
        verify(userConversationStore).deleteUserConversation("deleted_intent", "user1");
    }

    @Test
    void chatManaged_triggerNotVisible_isARefusalNotAnInternalError() throws Exception {
        var existing = new UserConversation("support", "user1", Environment.production, AGENT_ID, CONV_ID);
        when(userConversationStore.readUserConversation("support", "user1")).thenReturn(existing);
        doAnswer(inv -> {
            throw new IRestAgentTriggerStore.TriggerNotVisibleException("support");
        }).when(AgentTriggerStore).readAgentTrigger("support");

        String result = tools.chatManaged("support", "user1", "hello", "production");

        assertTrue(result.contains("is not available to you"), result);
        assertFalse(result.contains("INTERNAL"), result);
        verify(userConversationStore, never()).deleteUserConversation(any(), any());
    }

    @Test
    void chatManaged_triggerNoLongerVisible_refusesButKeepsTheMapping() throws Exception {
        // The trigger still exists but now routes to an agent this caller may not use
        // (review finding: a refusal used to read as "deleted" and destroy the
        // mapping).
        var existing = new UserConversation(
                "support", "user1", Environment.production, AGENT_ID, CONV_ID);
        when(userConversationStore.readUserConversation("support", "user1")).thenReturn(existing);
        doAnswer(inv -> {
            throw new IRestAgentTriggerStore.TriggerNotVisibleException("No agent trigger for this intent.");
        }).when(AgentTriggerStore).readAgentTrigger("support");

        String result = tools.chatManaged("support", "user1", "hello", "production");

        assertTrue(result.contains("error"));
        verify(userConversationStore, never()).deleteUserConversation(any(), any());
        verify(conversationService, never()).startConversation(any(), any(), any(), anyMap());
    }

    /** A trigger for "support" with one production deployment of AGENT_ID. */
    private void givenSupportTrigger() throws Exception {
        var trigger = new AgentTriggerConfiguration();
        trigger.setIntent("support");
        var deployment = new AgentDeployment();
        deployment.setAgentId(AGENT_ID);
        deployment.setEnvironment(Environment.production);
        deployment.setInitialContext(Collections.emptyMap());
        trigger.setAgentDeployments(List.of(deployment));
        when(AgentTriggerStore.readAgentTrigger("support")).thenReturn(trigger);
    }

    /** Every turn on {@code conversationId} completes with an empty snapshot. */
    private void givenTurnsComplete(String conversationId) throws Exception {
        doAnswer(invocation -> {
            ConversationResponseHandler handler = invocation.getArgument(6);
            handler.onComplete(new SimpleConversationMemorySnapshot());
            return null;
        }).when(conversationService).say(eq(conversationId), anyBoolean(), anyBoolean(), anyList(),
                any(InputData.class), anyBoolean(), any(ConversationResponseHandler.class));
    }

    @Test
    void chatManaged_agentNotReady_returnsUnavailable() throws Exception {
        // Startup or a rolling deploy: no version of the trigger's agent is ready.
        // REST answers 503 + Retry-After; MCP used to answer a generic failure.
        when(userConversationStore.readUserConversation("support", "user1")).thenReturn(null);
        givenSupportTrigger();
        when(conversationService.startConversation(any(), eq(AGENT_ID), eq("user1"), anyMap()))
                .thenThrow(new IConversationService.AgentNotReadyException("Agent not deployed"));

        String result = tools.chatManaged("support", "user1", "hello", "production");

        assertTrue(result.contains("\"errorCode\":\"UNAVAILABLE\""), result);
        assertTrue(result.contains("not ready yet; retry shortly"), result);
        assertFalse(result.contains("Failed to chat"), result);
        verify(userConversationStore, never()).createUserConversation(any());
    }

    @Test
    void chatManaged_mappingReadFails_doesNotCreateASecondConversation() throws Exception {
        // A store failure on the read is not "no mapping": creating one would leave
        // the user's existing conversation unreachable.
        when(userConversationStore.readUserConversation("support", "user1"))
                .thenThrow(new IResourceStore.ResourceStoreException("connection reset"));
        givenSupportTrigger();

        String result = tools.chatManaged("support", "user1", "hello", "production");

        assertTrue(result.contains("error"), result);
        verify(conversationService, never()).startConversation(any(), any(), any(), anyMap());
        verify(userConversationStore, never()).createUserConversation(any());
    }

    @Test
    void chatManaged_concurrentFirstCall_adoptsWinnerAndEndsOwnConversation() throws Exception {
        // Two first calls for the same intent and user: both find no mapping, both
        // start a conversation, and the other one stored its mapping first.
        var winner = new UserConversation("support", "user1", Environment.production, AGENT_ID, "winner-conv-id");
        when(userConversationStore.readUserConversation("support", "user1")).thenReturn(null).thenReturn(winner);
        givenSupportTrigger();
        when(conversationService.startConversation(eq(Environment.production), eq(AGENT_ID), eq("user1"), anyMap()))
                .thenReturn(new ConversationResult("own-conv-id", URI.create("eddi://conv/own-conv-id")));
        doThrow(new IResourceStore.ResourceAlreadyExistsException("duplicate key"))
                .when(userConversationStore).createUserConversation(any());
        givenTurnsComplete("winner-conv-id");
        when(jsonSerialization.serialize(any(LinkedHashMap.class))).thenAnswer(inv -> inv.getArgument(0).toString());

        String result = tools.chatManaged("support", "user1", "Hello!", "production");

        assertTrue(result.contains("conversationId=winner-conv-id"), result);
        verify(conversationService).say(eq("winner-conv-id"), anyBoolean(), anyBoolean(), anyList(), any(InputData.class), anyBoolean(),
                any(ConversationResponseHandler.class));
        verify(conversationService, never()).say(eq("own-conv-id"), anyBoolean(), anyBoolean(), anyList(), any(InputData.class),
                anyBoolean(), any(ConversationResponseHandler.class));
        verify(conversationService).endConversation("own-conv-id", "system:lost-create-race");
    }

    @Test
    void chatManaged_concurrentReplaceOfEndedConversation_keepsTheWinnersMapping() throws Exception {
        // Both calls found the same ended conversation. The other one replaced it
        // first, so the conditional delete here matches nothing and this call adopts
        // the winner instead of deleting its fresh mapping.
        var ended = new UserConversation("support", "user1", Environment.production, AGENT_ID, "ended-conv-id");
        var winner = new UserConversation("support", "user1", Environment.production, AGENT_ID, "winner-conv-id");
        when(userConversationStore.readUserConversation("support", "user1")).thenReturn(ended).thenReturn(winner);
        givenSupportTrigger();
        when(RestAgentEngine.getConversationState("ended-conv-id")).thenReturn(ConversationState.ENDED);
        when(userConversationStore.deleteUserConversationIfMatches("support", "user1", "ended-conv-id")).thenReturn(false);
        when(conversationService.startConversation(eq(Environment.production), eq(AGENT_ID), eq("user1"), anyMap()))
                .thenReturn(new ConversationResult("own-conv-id", URI.create("eddi://conv/own-conv-id")));
        doThrow(new IResourceStore.ResourceAlreadyExistsException("duplicate key"))
                .when(userConversationStore).createUserConversation(any());
        givenTurnsComplete("winner-conv-id");

        String result = tools.chatManaged("support", "user1", "Hello!", "production");

        assertFalse(result.contains("\"error\""), result);
        verify(userConversationStore, never()).deleteUserConversation(any(), any());
        verify(conversationService).say(eq("winner-conv-id"), anyBoolean(), anyBoolean(), anyList(), any(InputData.class), anyBoolean(),
                any(ConversationResponseHandler.class));
        verify(conversationService).endConversation("own-conv-id", "system:lost-create-race");
    }

    @Test
    void chatManaged_claimFails_endsOwnConversation() throws Exception {
        // The mapping cannot be stored at all: the conversation just started is
        // unreachable, so it is ended rather than left live.
        when(userConversationStore.readUserConversation("support", "user1")).thenReturn(null);
        givenSupportTrigger();
        when(conversationService.startConversation(eq(Environment.production), eq(AGENT_ID), eq("user1"), anyMap()))
                .thenReturn(new ConversationResult("own-conv-id", URI.create("eddi://conv/own-conv-id")));
        doThrow(new IResourceStore.ResourceStoreException("write timeout"))
                .when(userConversationStore).createUserConversation(any());

        String result = tools.chatManaged("support", "user1", "Hello!", "production");

        assertTrue(result.contains("error"), result);
        verify(conversationService).endConversation("own-conv-id", "system:lost-create-race");
        verify(conversationService, never()).say(any(), anyBoolean(), anyBoolean(), anyList(), any(InputData.class), anyBoolean(),
                any(ConversationResponseHandler.class));
    }

    @Test
    void chatManaged_claimFailsUnchecked_endsOwnConversation() throws Exception {
        // The MongoDB store lets driver failures through unchecked (PostgreSQL wraps
        // them as ResourceStoreException). The conversation just started is just as
        // unreachable, so it is ended on both stores.
        when(userConversationStore.readUserConversation("support", "user1")).thenReturn(null);
        givenSupportTrigger();
        when(conversationService.startConversation(eq(Environment.production), eq(AGENT_ID), eq("user1"), anyMap()))
                .thenReturn(new ConversationResult("own-conv-id", URI.create("eddi://conv/own-conv-id")));
        doThrow(new IllegalStateException("Timed out while waiting for a server"))
                .when(userConversationStore).createUserConversation(any());

        String result = tools.chatManaged("support", "user1", "Hello!", "production");

        assertTrue(result.contains("error"), result);
        verify(conversationService).endConversation("own-conv-id", "system:lost-create-race");
        verify(conversationService, never()).say(any(), anyBoolean(), anyBoolean(), anyList(), any(InputData.class), anyBoolean(),
                any(ConversationResponseHandler.class));
    }

    @Test
    void chatManaged_claimFailsButMappingNamesOwnConversation_leavesItRunning() throws Exception {
        // The insert committed and the store failed afterwards: the mapping names the
        // conversation started here, and a concurrent call may already be using it.
        var own = new UserConversation("support", "user1", Environment.production, AGENT_ID, "own-conv-id");
        when(userConversationStore.readUserConversation("support", "user1")).thenReturn(null).thenReturn(own);
        givenSupportTrigger();
        when(conversationService.startConversation(eq(Environment.production), eq(AGENT_ID), eq("user1"), anyMap()))
                .thenReturn(new ConversationResult("own-conv-id", URI.create("eddi://conv/own-conv-id")));
        doThrow(new IResourceStore.ResourceStoreException("connection closed after commit"))
                .when(userConversationStore).createUserConversation(any());

        String result = tools.chatManaged("support", "user1", "Hello!", "production");

        assertTrue(result.contains("error"), result);
        verify(conversationService, never()).endConversation(any(), any());
    }

    @Test
    void chatManaged_claimFailsAndMappingOnlyOnPrimary_leavesItRunning() throws Exception {
        // A lagging secondary still sees no mapping; the primary holds the committed
        // one.
        var own = new UserConversation("support", "user1", Environment.production, AGENT_ID, "own-conv-id");
        when(userConversationStore.readUserConversation("support", "user1")).thenReturn(null);
        // doReturn: when(...) would run the real default, and the stub would bind to
        // the readUserConversation call inside it.
        doReturn(own).when(userConversationStore).readUserConversationFromPrimary("support", "user1");
        givenSupportTrigger();
        when(conversationService.startConversation(eq(Environment.production), eq(AGENT_ID), eq("user1"), anyMap()))
                .thenReturn(new ConversationResult("own-conv-id", URI.create("eddi://conv/own-conv-id")));
        doThrow(new IResourceStore.ResourceStoreException("connection closed after commit"))
                .when(userConversationStore).createUserConversation(any());

        String result = tools.chatManaged("support", "user1", "Hello!", "production");

        assertTrue(result.contains("error"), result);
        verify(conversationService, never()).endConversation(any(), any());
    }

    @Test
    void chatManaged_claimFailsAndMappingCannotBeReRead_leavesItRunning() throws Exception {
        // Whether the mapping names the conversation is unknown, so it is not ended.
        when(userConversationStore.readUserConversation("support", "user1")).thenReturn(null)
                .thenThrow(new IResourceStore.ResourceStoreException("store down"));
        givenSupportTrigger();
        when(conversationService.startConversation(eq(Environment.production), eq(AGENT_ID), eq("user1"), anyMap()))
                .thenReturn(new ConversationResult("own-conv-id", URI.create("eddi://conv/own-conv-id")));
        doThrow(new IResourceStore.ResourceStoreException("write timeout"))
                .when(userConversationStore).createUserConversation(any());

        String result = tools.chatManaged("support", "user1", "Hello!", "production");

        assertTrue(result.contains("error"), result);
        verify(conversationService, never()).endConversation(any(), any());
    }
}
