/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.connections;

import ai.labs.eddi.engine.gdpr.GdprPseudonymizer;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.apicalls.model.ApiCall;
import ai.labs.eddi.configs.apicalls.model.Request;
import ai.labs.eddi.configs.connections.model.AuthType;
import ai.labs.eddi.configs.connections.model.Binding;
import ai.labs.eddi.configs.connections.model.ConnectionConfiguration;
import ai.labs.eddi.configs.connections.model.OAuthConfig;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.connections.model.ConnectionReference;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.httpclient.IHttpClient;
import ai.labs.eddi.engine.httpclient.IRequest;
import ai.labs.eddi.engine.httpclient.IResponse;
import ai.labs.eddi.engine.lifecycle.exceptions.LifecycleException;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import ai.labs.eddi.engine.runtime.IRuntime;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.CallerIdentityResolver;
import ai.labs.eddi.engine.security.CallerTokenAuthorPolicy;
import ai.labs.eddi.engine.security.CallerTokenChainPolicy;
import ai.labs.eddi.engine.security.ExecutingChain;
import ai.labs.eddi.engine.security.ResolutionPrincipal;
import ai.labs.eddi.engine.security.ResolutionPrincipalContext;
import ai.labs.eddi.modules.apicalls.impl.ApiCallExecutor;
import ai.labs.eddi.modules.apicalls.impl.PrePostUtils;
import ai.labs.eddi.modules.apicalls.impl.RequestRedactor;
import ai.labs.eddi.secrets.SecretResolver;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;

import java.lang.reflect.Field;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * An API call that names a per-user connection, run by an agent no author
 * saved, with the real executor, resolver and policy: nothing is sent, no token
 * is asked for, and what comes back to the conversation is the one plain
 * sentence — no setting or role name in it.
 */
@DisplayName("a per-user connection in an agent nobody approved: what the conversation is told")
class PersonalAccountRefusalEndToEndTest {

    private static final String AGENT = "0000000000000000000000a1";
    private static final String WORKFLOW = "0000000000000000000000f1";

    private final ResolutionPrincipalContext principals = new ResolutionPrincipalContext();
    private final AccessTokenSupplier tokens = mock(AccessTokenSupplier.class, Answers.CALLS_REAL_METHODS);
    private final IAgentStore agentStore = mock(IAgentStore.class);
    private final IWorkflowStore workflowStore = mock(IWorkflowStore.class);
    private IRequest request;
    private ApiCallExecutor executor;

    @BeforeEach
    void setUp() throws Exception {
        var connection = new ConnectionConfiguration();
        connection.setName("personal-mail");
        connection.setAuthType(AuthType.OAUTH2_AUTHORIZATION_CODE);
        connection.setBinding(Binding.PER_USER);
        connection.setBaseUrlAllowlist(List.of("https://api.example.com"));
        var oauth = new OAuthConfig();
        oauth.setTokenUrl("https://auth.example.com/token");
        oauth.setAuthorizationUrl("https://auth.example.com/authorize");
        oauth.setClientId("client");
        oauth.setClientSecret("${vault:client-secret}");
        connection.setOauth(oauth);
        ConnectionRegistry registry = mock(ConnectionRegistry.class);
        when(registry.require(any(ConnectionReference.class))).thenReturn(connection);

        SecretResolver secretResolver = mock(SecretResolver.class);
        GlobalVariableResolver variables = mock(GlobalVariableResolver.class);
        when(secretResolver.resolveValue(anyString(), any())).thenAnswer(inv -> inv.getArgument(0));
        when(variables.resolveValue(anyString())).thenAnswer(inv -> inv.getArgument(0));
        CallerIdentityContext callerIdentityContext = mock(CallerIdentityContext.class);

        // The real policy, with authorization on and a caller who holds no author role.
        var authorPolicy = new CallerTokenAuthorPolicy(mock(SecurityIdentity.class), mock(IJsonSerialization.class), true, List.of("eddi-admin"));
        var chainPolicy = new CallerTokenChainPolicy(authorPolicy, () -> mock(IResourceClientLibrary.class), () -> workflowStore,
                () -> agentStore);
        var resolver = new ConnectionResolver(registry, new CredentialReferenceResolver(secretResolver, variables), callerIdentityContext,
                new SimpleMeterRegistry(), tokens, true);
        resolver.resolutionPrincipalContext = principals;
        PersonalAccountRefusalEndToEndTest.wire(chainPolicy);
        resolver.personalAccountPolicy = chainPolicy;

        IHttpClient httpClient = mock(IHttpClient.class);
        request = mock(IRequest.class);
        when(httpClient.newRequest(any(URI.class), any())).thenReturn(request);
        when(request.toMap()).thenReturn(new HashMap<>());
        when(request.setHttpHeader(any(), any())).thenReturn(request);
        when(request.setQueryParam(any(), any())).thenReturn(request);
        IResponse response = mock(IResponse.class);
        when(request.send()).thenReturn(response);
        when(response.getHttpCode()).thenReturn(200);
        when(response.getContentAsString()).thenReturn("ok");
        when(response.getHttpHeader()).thenReturn(new HashMap<>());
        PrePostUtils prePostUtils = mock(PrePostUtils.class);
        when(prePostUtils.executePreRequestPropertyInstructions(any(), any(), any())).thenAnswer(inv -> inv.getArgument(1));
        when(prePostUtils.templateValues(anyString(), any())).thenAnswer(inv -> inv.getArgument(0));
        CallerIdentityResolver callerIdentityResolver = mock(CallerIdentityResolver.class);
        when(callerIdentityResolver.resolveValue(anyString(), any())).thenAnswer(inv -> inv.getArgument(0));
        when(callerIdentityResolver.redactCallerToken(anyString(), anyString())).thenAnswer(inv -> inv.getArgument(0));
        executor = new ApiCallExecutor(httpClient, mock(IJsonSerialization.class), mock(IRuntime.class), prePostUtils, variables, secretResolver,
                callerIdentityResolver, callerIdentityContext, new RequestRedactor(callerIdentityResolver), resolver, false, 30_000L, 2_000_000);

        // The agent version running: saved without an author role.
        var agent = new AgentConfiguration();
        agent.setWorkflows(new ArrayList<>(List.of(URI.create("eddi://ai.labs.workflow/workflowstore/workflows/" + WORKFLOW + "?version=2"))));
        agent.setCallerTokenAuthor(false);
        when(agentStore.read(AGENT, 3)).thenReturn(agent);
        principals.bind(new ResolutionPrincipal("alice", ResolutionPrincipal.Provenance.VERIFIED));
        CallerIdentityContext.bindExecutingChain(new ExecutingChain(AGENT, 3, WORKFLOW, 2));
    }

    @Test
    @DisplayName("the person who saved the agent and its workflow uses their own account in it, and nobody else does")
    void theWriterUsesTheirOwnAccount() throws Exception {
        var agent = agentStore.read(AGENT, 3);
        agent.setSavedBy("alice");
        var workflow = new WorkflowConfiguration();
        workflow.setCallerTokenAuthor(false);
        workflow.setSavedBy("alice");
        when(workflowStore.read(WORKFLOW, 2)).thenReturn(workflow);
        when(tokens.accessToken(any(), any())).thenReturn("alices-token");

        executor.execute(call(), memory(), templateData("alice"), "https://api.example.com");

        verify(request).setHttpHeader("Authorization", "Bearer alices-token");
        verify(tokens).accessToken(any(), eq("alice"));

        // Bob chats with the agent alice built: his account is not used in it.
        principals.bind(new ResolutionPrincipal("bob", ResolutionPrincipal.Provenance.VERIFIED));
        var refused = assertThrows(LifecycleException.class,
                () -> executor.execute(call(), memory(), templateData("bob"), "https://api.example.com"));
        assertTrue(refused.getMessage().contains("has not been approved"), refused.getMessage());
        verify(tokens, never()).accessToken(any(), eq("bob"));
    }

    @AfterEach
    void tearDown() {
        principals.clear();
        CallerIdentityContext.bindExecutingChain(null);
    }

    @Test
    @DisplayName("the call is not sent, no token is fetched, and the failure is the plain sentence")
    void refusalReachesTheConversationAsOnePlainSentence() throws Exception {
        var failure = assertThrows(LifecycleException.class,
                () -> executor.execute(call(), memory(), templateData("alice"), "https://api.example.com"));

        String said = failure.getMessage();
        assertTrue(said.contains("Connection 'personal-mail' was not used") && said.contains("has not been approved")
                && said.contains("An administrator can approve it"), said);
        assertFalse(said.contains("eddi.") || said.contains("author-roles") || said.contains("callerTokenAuthor"), "no setting or role name "
                + "reaches the conversation: " + said);
        verify(request, never()).send();
        verify(tokens, never()).accessToken(any(), any());
        assertTrue(failure.getCause() instanceof ConnectionException refused
                && refused.getReason() == ConnectionException.Reason.NOT_PERMITTED, String.valueOf(failure.getCause()));
    }

    private static IConversationMemory memory() {
        IConversationMemory memory = mock(IConversationMemory.class);
        when(memory.getCurrentStep()).thenReturn(mock(IWritableConversationStep.class));
        return memory;
    }

    private static ApiCall call() {
        ApiCall call = new ApiCall();
        call.setName("read-mail");
        call.setSaveResponse(false);
        call.setResponseObjectName("mail");
        call.setFireAndForget(false);
        Request spec = new Request();
        spec.setPath("/mail");
        spec.setMethod("GET");
        spec.setHeaders(new LinkedHashMap<>(Map.of("Authorization", "${connection:personal-mail}")));
        call.setRequest(spec);
        return call;
    }

    private static Map<String, Object> templateData(String userId) {
        Map<String, Object> templateData = new HashMap<>();
        templateData.put("userInfo", new HashMap<String, Object>(Map.of("userId", userId)));
        return templateData;
    }

    /** Writer tokens that can be read: the id itself. */
    @SuppressWarnings("unchecked")
    private static void wire(CallerTokenChainPolicy policy) throws Exception {
        GdprPseudonymizer pseudonymizer = mock(GdprPseudonymizer.class);
        when(pseudonymizer.stableTokenFor(anyString())).thenAnswer(i -> "gdpr-erased:s1:" + i.getArgument(0));
        Instance<GdprPseudonymizer> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(true);
        when(instance.get()).thenReturn(pseudonymizer);
        Field field = CallerTokenChainPolicy.class.getDeclaredField("pseudonymizer");
        field.setAccessible(true);
        field.set(policy, instance);
    }
}
