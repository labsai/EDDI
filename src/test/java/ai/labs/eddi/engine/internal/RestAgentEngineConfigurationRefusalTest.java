/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.modules.llm.impl.RestrictedProviderPointing;
import ai.labs.eddi.engine.security.LlmProviderAuthorPolicy;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.datastore.IResourceStore.ResourceStoreException;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IGroupConversationService;
import ai.labs.eddi.engine.hitl.HitlAccessGuard;
import ai.labs.eddi.engine.hitl.tools.IHitlToolJournalStore;
import ai.labs.eddi.engine.lifecycle.exceptions.AgentConfigurationRefusal;
import ai.labs.eddi.engine.lifecycle.exceptions.LifecycleException;
import ai.labs.eddi.engine.memory.ConversationTooLargeException;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.modules.rules.impl.RuleEvaluationFailedException;
import ai.labs.eddi.engine.security.ConversationAccessGuard;
import ai.labs.eddi.engine.security.OwnershipValidator;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.VaultHostAllowlist;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.ws.rs.InternalServerErrorException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * A conversation start the agent's own configuration refuses answers 422 with a
 * displayable reason; every other failure of the start turn stays a 500.
 */
class RestAgentEngineConfigurationRefusalTest {

    private IConversationService conversationService;
    private RestAgentEngine restAgentEngine;
    private ResourceAccessGuard resourceAccessGuard;
    private SecurityIdentity identity;

    @BeforeEach
    void setUp() {
        conversationService = mock(IConversationService.class);
        var descriptorStore = mock(IConversationDescriptorStore.class);
        identity = mock(SecurityIdentity.class);
        resourceAccessGuard = mock(ResourceAccessGuard.class);
        // An administrator unless a test says otherwise: the detailed answers below.
        when(resourceAccessGuard.isAdmin()).thenReturn(true);
        var ownershipValidator = mock(OwnershipValidator.class);
        var conversationAccessGuard = new ConversationAccessGuard(identity, ownershipValidator, descriptorStore);
        var hitlAccessGuard = new HitlAccessGuard(identity, ownershipValidator, descriptorStore, conversationService,
                mock(IGroupConversationService.class));
        restAgentEngine = new RestAgentEngine(conversationService, mock(IConversationMemoryStore.class), identity, ownershipValidator,
                conversationAccessGuard, resourceAccessGuard, hitlAccessGuard, mock(IHitlToolJournalStore.class),
                mock(AgentDisplayNameResolver.class), 30);
    }

    /**
     * The chain ConversationService builds around a task failure on the start turn.
     */
    private static ResourceStoreException startTurnFailure(Exception taskFailure) {
        var task = new LifecycleException(taskFailure.getMessage(), taskFailure);
        var pipeline = new LifecycleException("Error while executing lifecycle!", task);
        return new ResourceStoreException(pipeline.getLocalizedMessage(), pipeline);
    }

    private Response start() {
        return restAgentEngine.startConversationWithContext("agent-1", Environment.production, "user-1", Map.of());
    }

    @Test
    @DisplayName("an httpcall vault reference naming no secret: 422 agent_misconfigured, naming the call and the tenant")
    void unresolvedVaultReferenceIs422() throws Exception {
        var refusal = SecretResolver.unresolvedReferenceFailure("header 'X-Api-Key'", "${vault:api-key}",
                SecretResolver.UnresolvedReason.NOT_FOUND);
        var named = new SecretResolver.MisconfiguredVaultReferenceException("API call 'weather': " + refusal.getMessage(), refusal);
        when(conversationService.startConversation(any(), anyString(), any(), any())).thenThrow(startTurnFailure(named));

        Response response = start();

        assertEquals(422, response.getStatus());
        assertEquals(MediaType.APPLICATION_JSON_TYPE, response.getMediaType());
        @SuppressWarnings("unchecked")
        var body = (Map<String, Object>) response.getEntity();
        assertEquals(RestAgentEngine.AGENT_MISCONFIGURED, body.get("error"));
        assertEquals(false, body.get("retryable"));
        String message = (String) body.get("message");
        assertTrue(message.startsWith("API call 'weather': header 'X-Api-Key' references ${vault:api-key}"), message);
        assertTrue(message.contains("tenant 'default'"), message);
        assertFalse(message.contains("Error while executing lifecycle"), message);
        assertFalse(message.contains("\tat "), message);
    }

    @Test
    @DisplayName("a secret sent to a host its allowedHosts does not name: 422")
    void hostRefusalIs422() throws Exception {
        var refusal = new VaultHostAllowlist.HostRefusedException("API call 'weather' sends ${vault:api-key} to evil.example:443, which is not "
                + "on that secret's allowedHosts [api.example]");
        when(conversationService.startConversation(any(), anyString(), any(), any())).thenThrow(startTurnFailure(refusal));

        Response response = start();

        assertEquals(422, response.getStatus());
        @SuppressWarnings("unchecked")
        var body = (Map<String, Object>) response.getEntity();
        assertTrue(((String) body.get("message")).contains("allowedHosts [api.example]"));
    }

    @Test
    @DisplayName("a restricted provider an editor's variable points: 422, with the parameter named for who may read the configuration only")
    @SuppressWarnings("unchecked")
    void steerableProviderIs422() throws Exception {
        var refusal = new RestrictedProviderPointing.SteerableException("Provider \"bedrock\" is restricted, and its parameter \"modelId\" "
                + LlmProviderAuthorPolicy.STEERED);
        when(conversationService.startConversation(any(), anyString(), any(), any())).thenThrow(startTurnFailure(refusal));

        Response response = start();

        assertEquals(422, response.getStatus());
        var body = (Map<String, Object>) response.getEntity();
        assertEquals(RestAgentEngine.AGENT_MISCONFIGURED, body.get("error"));
        assertTrue(((String) body.get("message")).contains("modelId"));
        var chatUser = (Map<String, Object>) RestAgentEngine.configurationRefused("agent-1", refusal, false).getEntity();
        assertEquals(RestAgentEngine.GENERIC_MISCONFIGURED_MESSAGE, chatUser.get("message"));
    }

    @Test
    @DisplayName("a refusal thrown unwrapped as a RuntimeException is a 422 too")
    void uncheckedRefusalIs422() throws Exception {
        when(conversationService.startConversation(any(), anyString(), any(), any()))
                .thenThrow(new VaultHostAllowlist.HostRefusedException("refused"));

        assertEquals(422, start().getStatus());
    }

    @Test
    @DisplayName("a vault that could not be read is NOT a misconfiguration: still a 500")
    void vaultOutageStays500() throws Exception {
        var outage = SecretResolver.unresolvedReferenceFailure("header 'X-Api-Key'", "${vault:api-key}",
                SecretResolver.UnresolvedReason.PROVIDER_FAILED);
        assertNull(AgentConfigurationRefusal.find(outage));
        when(conversationService.startConversation(any(), anyString(), any(), any())).thenThrow(startTurnFailure(outage));

        assertThrows(InternalServerErrorException.class, this::start);
    }

    @Test
    @DisplayName("the allowed hosts could not be read: still a 500")
    void unreadableAllowListStays500() throws Exception {
        var unreadable = new VaultHostAllowlist.HostNotAllowedException("The allowed hosts of ${vault:api-key} could not be read");
        when(conversationService.startConversation(any(), anyString(), any(), any())).thenThrow(startTurnFailure(unreadable));

        assertThrows(InternalServerErrorException.class, this::start);
    }

    @Test
    @DisplayName("any other task failure (a plain IllegalArgumentException) stays a 500")
    void otherFailureStays500() throws Exception {
        when(conversationService.startConversation(any(), anyString(), any(), any()))
                .thenThrow(startTurnFailure(new IllegalArgumentException("Cannot resolve hostname: api.example")));

        assertThrows(InternalServerErrorException.class, this::start);
    }

    @Test
    @DisplayName("a failing rule set on the start turn (a dependency cycle): 422 agent_start_failed with fixed text, no driver text")
    void ruleSetFailureIs422AgentStartFailed() throws Exception {
        var cycle = new RuleEvaluationFailedException("Error while evaluating behavior rules!",
                new IllegalStateException("reached infinite  loop: -> A -> B -> A jdbc:postgresql://secret-host/db"));
        when(conversationService.startConversation(any(), anyString(), any(), any())).thenThrow(startTurnFailure(cycle));

        Response response = start();

        assertEquals(422, response.getStatus());
        assertEquals(MediaType.APPLICATION_JSON_TYPE, response.getMediaType());
        @SuppressWarnings("unchecked")
        var body = (Map<String, Object>) response.getEntity();
        assertEquals(RestAgentEngine.AGENT_START_FAILED, body.get("error"));
        assertEquals(false, body.get("retryable"));
        String message = (String) body.get("message");
        assertFalse(message.contains("jdbc") || message.contains("infinite"), message);
    }

    @Test
    @DisplayName("a greeting the size guard refuses: 507 conversation_too_large naming the limit, not a 500")
    void greetingOverTheSizeLimitIs507() throws Exception {
        when(conversationService.startConversation(any(), anyString(), any(), any()))
                .thenThrow(new ConversationTooLargeException("conv-1", 20_000_000L, 14_680_064L));

        Response response = start();

        assertEquals(507, response.getStatus());
        assertEquals(MediaType.APPLICATION_JSON_TYPE, response.getMediaType());
        @SuppressWarnings("unchecked")
        var body = (Map<String, Object>) response.getEntity();
        assertEquals(RestAgentEngine.CONVERSATION_TOO_LARGE, body.get("error"));
        assertEquals(14_680_064L, body.get("limitBytes"));
        assertEquals(false, body.get("retryable"));
        assertTrue(((String) body.get("message")).contains("eddi.conversations.max-document-bytes"));
    }

    @Test
    @DisplayName("the size refusal is found when wrapped in another store exception")
    void wrappedSizeRefusalIs507() throws Exception {
        when(conversationService.startConversation(any(), anyString(), any(), any()))
                .thenThrow(new ResourceStoreException("start failed", new ConversationTooLargeException("conv-1", 2L, 1L)));

        assertEquals(507, start().getStatus());
    }

    @Test
    @DisplayName("an interrupted or infrastructure failure of the start turn is not agent_start_failed")
    void infrastructureFailureStays500() throws Exception {
        when(conversationService.startConversation(any(), anyString(), any(), any()))
                .thenThrow(new ResourceStoreException("db down", new LifecycleException("Failed to load user properties")));

        assertThrows(InternalServerErrorException.class, this::start);
    }

    @Test
    @DisplayName("an unchecked failure that is not a refusal is rethrown unchanged")
    void otherUncheckedFailureIsRethrown() throws Exception {
        var failure = new IllegalStateException("boom");
        when(conversationService.startConversation(any(), anyString(), any(), any())).thenThrow(failure);

        assertSame(failure, assertThrows(IllegalStateException.class, this::start));
    }

    @Test
    @DisplayName("the message is redacted and bounded")
    void messageIsRedactedAndBounded() {
        var refusal = new VaultHostAllowlist.HostRefusedException("Authorization: Bearer sk-live-abcdefghijklmnopqrstuvwxyz0123456789 "
                + "x".repeat(5000));

        @SuppressWarnings("unchecked")
        var body = (Map<String, Object>) RestAgentEngine.configurationRefused("agent-1", refusal).getEntity();
        String message = (String) body.get("message");

        assertFalse(message.contains("sk-live-abcdefghijklmnopqrstuvwxyz0123456789"), message);
        assertTrue(message.length() <= RestAgentEngine.MAX_REFUSAL_MESSAGE_CHARS + 3, String.valueOf(message.length()));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> body(Response response) {
        return (Map<String, Object>) response.getEntity();
    }

    @Test
    @DisplayName("a vault grant that leaves the agent out, on the start turn: 403 secret_not_granted naming the fix, not a bare 500")
    void grantRefusalOnStartIs403() throws Exception {
        var refused = new SecretResolver.SecretNotGrantedException("Vault secret ${vault:echo} is not resolved for agent 'a1': its grant "
                + "(allowedAgents) does not include it. Fix (eddi-admin): POST /secretstore/secrets/default/echo/grant/agents/a1, or remove "
                + "the reference.");
        // the shape seen live: the task wraps the refusal once more
        var task = new LifecycleException(refused.getMessage(), refused);
        when(conversationService.startConversation(any(), anyString(), any(), any())).thenThrow(startTurnFailure(task));

        Response response = start();

        assertEquals(403, response.getStatus());
        assertEquals(MediaType.APPLICATION_JSON_TYPE, response.getMediaType());
        assertEquals(RestAgentEngine.SECRET_NOT_GRANTED, body(response).get("error"));
        assertEquals(false, body(response).get("retryable"));
        String message = (String) body(response).get("message");
        assertTrue(message.contains("${vault:echo}"), message);
        assertTrue(message.contains("POST /secretstore/secrets/default/echo/grant/agents/a1"), message);
    }

    @Test
    @DisplayName("an LLM vault key that no longer exists, on the start turn: 422 agent_misconfigured")
    void missingSecretOnStartIs422() throws Exception {
        var missing = new SecretResolver.SecretMissingException(
                "LLM provider 'openai' uses ${vault:llm-key}, which does not exist (it may just have been deleted)");
        when(conversationService.startConversation(any(), anyString(), any(), any())).thenThrow(startTurnFailure(missing));

        Response response = start();

        assertEquals(422, response.getStatus());
        assertEquals(RestAgentEngine.AGENT_MISCONFIGURED, body(response).get("error"));
        assertTrue(((String) body(response).get("message")).contains("${vault:llm-key}"));
    }

    @Test
    @DisplayName("a secret being changed while its grant was checked: 503 secret_changing, retryable — never 422 or 403")
    void changingSecretOnStartIs503() throws Exception {
        var changing = new SecretResolver.SecretChangingException("Vault secret ${vault:k} is not resolved: its grant could not be read");
        when(conversationService.startConversation(any(), anyString(), any(), any())).thenThrow(startTurnFailure(changing));

        Response response = start();

        assertEquals(503, response.getStatus());
        assertEquals(RestAgentEngine.SECRET_CHANGING, body(response).get("error"));
        assertEquals(true, body(response).get("retryable"));
        assertEquals("5", response.getHeaderString("Retry-After"));
    }

    @Test
    @DisplayName("a grant refusal thrown unwrapped as a RuntimeException is answered the same way")
    void uncheckedGrantRefusalIs403() throws Exception {
        when(conversationService.startConversation(any(), anyString(), any(), any()))
                .thenThrow(new SecretResolver.SecretNotGrantedException("refused"));

        assertEquals(403, start().getStatus());
    }

    @Test
    @DisplayName("a chat user (not admin, not editor) gets the code and a generic sentence: no reference, no agent id, no admin fix")
    void nonPrivilegedCallerGetsGenericMessages() throws Exception {
        when(resourceAccessGuard.isAdmin()).thenReturn(false);
        when(identity.hasRole("eddi-editor")).thenReturn(false);
        var refused = new SecretResolver.SecretNotGrantedException("Vault secret ${vault:echo} is not resolved for agent 'a1': ... Fix "
                + "(eddi-admin): POST /secretstore/secrets/default/echo/grant/agents/a1, or remove the reference.");
        var missing = new SecretResolver.SecretMissingException("LLM provider 'openai' uses ${vault:llm-key}, which does not exist");
        var changing = new SecretResolver.SecretChangingException("Vault secret ${vault:k} is not resolved: being changed");
        var named = new SecretResolver.MisconfiguredVaultReferenceException("API call 'weather': header references ${vault:api-key}",
                new IllegalStateException("x"));
        when(conversationService.startConversation(any(), anyString(), any(), any())).thenThrow(startTurnFailure(refused),
                startTurnFailure(missing), startTurnFailure(changing), startTurnFailure(named));

        Response notGranted = start();
        Response misconfigured = start();
        Response secretChanging = start();
        Response httpcallRefused = start();

        assertEquals(403, notGranted.getStatus());
        assertEquals(RestAgentEngine.GENERIC_NOT_GRANTED_MESSAGE, body(notGranted).get("message"));
        assertEquals(422, misconfigured.getStatus());
        assertEquals(RestAgentEngine.GENERIC_MISCONFIGURED_MESSAGE, body(misconfigured).get("message"));
        assertEquals(503, secretChanging.getStatus());
        assertEquals(RestAgentEngine.GENERIC_CHANGING_MESSAGE, body(secretChanging).get("message"));
        assertEquals(422, httpcallRefused.getStatus());
        assertEquals(RestAgentEngine.AGENT_MISCONFIGURED, body(httpcallRefused).get("error"));
        for (Response r : new Response[]{notGranted, misconfigured, secretChanging, httpcallRefused}) {
            String message = (String) body(r).get("message");
            assertFalse(message.contains("vault"), message);
            assertFalse(message.contains("/secretstore"), message);
            assertFalse(message.contains("a1"), message);
        }
    }

    @Test
    @DisplayName("an editor who may view the agent gets the full refusal text")
    void editorGetsTheFullMessage() throws Exception {
        when(resourceAccessGuard.isAdmin()).thenReturn(false);
        when(identity.hasRole("eddi-editor")).thenReturn(true);
        when(resourceAccessGuard.hasAccess("agent-1", AccessLevel.VIEW)).thenReturn(true);
        var refused = new SecretResolver.SecretNotGrantedException("Vault secret ${vault:echo} is not resolved for agent 'a1'. Fix "
                + "(eddi-admin): POST /secretstore/secrets/default/echo/grant/agents/a1");
        when(conversationService.startConversation(any(), anyString(), any(), any())).thenThrow(startTurnFailure(refused));

        Response response = start();

        assertEquals(403, response.getStatus());
        assertTrue(((String) body(response).get("message")).contains("POST /secretstore/secrets/default/echo/grant/agents/a1"));
    }

    @Test
    @DisplayName("an editor with USE but not VIEW on the agent gets the generic text for every refusal")
    void useOnlyEditorGetsGenericMessages() throws Exception {
        when(resourceAccessGuard.isAdmin()).thenReturn(false);
        when(identity.hasRole("eddi-editor")).thenReturn(true);
        when(resourceAccessGuard.hasAccess("agent-1", AccessLevel.VIEW)).thenReturn(false);
        var refused = new SecretResolver.SecretNotGrantedException("Vault secret ${vault:echo} is not resolved for agent 'a1'. Fix "
                + "(eddi-admin): POST /secretstore/secrets/default/echo/grant/agents/a1");
        var named = new SecretResolver.MisconfiguredVaultReferenceException("API call 'weather': header references ${vault:api-key}",
                new IllegalStateException("x"));
        when(conversationService.startConversation(any(), anyString(), any(), any())).thenThrow(startTurnFailure(refused),
                startTurnFailure(named));

        Response notGranted = start();
        Response misconfigured = start();

        assertEquals(403, notGranted.getStatus());
        assertEquals(RestAgentEngine.GENERIC_NOT_GRANTED_MESSAGE, body(notGranted).get("message"));
        assertEquals(422, misconfigured.getStatus());
        assertEquals(RestAgentEngine.GENERIC_MISCONFIGURED_MESSAGE, body(misconfigured).get("message"));
        verify(resourceAccessGuard, times(2)).hasAccess("agent-1", AccessLevel.VIEW);
    }

    @Test
    @DisplayName("find walks the cause chain, stops on a cycle and on depth")
    void findIsBoundedAndCycleSafe() {
        var refusal = new VaultHostAllowlist.HostRefusedException("refused");
        assertSame(refusal, AgentConfigurationRefusal.find(new RuntimeException(new RuntimeException(refusal))));
        assertNull(AgentConfigurationRefusal.find(null));

        var a = new RuntimeException("a");
        var b = new RuntimeException("b", a);
        a.initCause(b);
        assertNull(AgentConfigurationRefusal.find(a));

        Throwable deep = refusal;
        for (int i = 0; i < AgentConfigurationRefusal.MAX_CAUSE_DEPTH; i++) {
            deep = new RuntimeException(deep);
        }
        assertNull(AgentConfigurationRefusal.find(deep));
    }
}
