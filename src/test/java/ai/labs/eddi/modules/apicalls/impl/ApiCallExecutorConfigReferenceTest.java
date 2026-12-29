/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.apicalls.impl;

import ai.labs.eddi.configs.apicalls.model.ApiCall;
import ai.labs.eddi.configs.apicalls.model.HttpPreRequest;
import ai.labs.eddi.configs.apicalls.model.Request;
import ai.labs.eddi.configs.properties.model.Property;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.approvals.ChainFixture;
import ai.labs.eddi.configs.rag.approvals.KnowledgeBaseApprovals;
import ai.labs.eddi.configs.rag.rest.KnowledgeBaseOwnerGuard;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.SpaceReferenceGuard;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import ai.labs.eddi.configs.rag.approvals.IKnowledgeBaseApprovalStore;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.connections.ConnectionResolver;
import ai.labs.eddi.connections.ResolvedCredential;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.engine.httpclient.IHttpClient;
import ai.labs.eddi.engine.httpclient.IRequest;
import ai.labs.eddi.engine.httpclient.IResponse;
import ai.labs.eddi.engine.lifecycle.exceptions.AgentConfigurationRefusal;
import ai.labs.eddi.engine.lifecycle.exceptions.LifecycleException;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemory.IConversationProperties;
import ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import ai.labs.eddi.engine.memory.model.ConversationProperties;
import ai.labs.eddi.engine.runtime.IRuntime;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.CallerIdentityResolver;
import ai.labs.eddi.modules.templating.ITemplatingEngine;
import ai.labs.eddi.modules.templating.impl.CallerNamespaceResolver;
import ai.labs.eddi.modules.templating.impl.ConfigReferenceNamespaceResolvers;
import ai.labs.eddi.modules.templating.impl.TemplatingEngine;
import ai.labs.eddi.modules.templating.impl.extensions.TemplateHelperStandIns;
import ai.labs.eddi.secrets.SecretResolver;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.qute.Engine;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.stubbing.Answer;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Configuration references in apicall fields, run through the REAL Qute engine:
 * they reach their resolvers, a reference that arrived through conversation
 * data is refused, and a substituted vault plaintext is redacted by value from
 * the memory record and the approval preview.
 */
@DisplayName("ApiCallExecutor — configuration references through real templating")
class ApiCallExecutorConfigReferenceTest {

    private static final String SERVER = "https://api.example.com";
    private static final String SECRET = "opaque-secret-value-1234";
    private static final String AUTO_VAULTED = "auto-vaulted-value-5678";
    /** A short vaulted value — a Basic-auth username, an account id. */
    private static final String SHORT_SECRET = "alice";

    private ApiCallExecutor executor;
    private PrePostUtils prePostUtils;
    private SecretResolver secretResolver;
    private GlobalVariableResolver globalVariableResolver;
    private ConnectionResolver connectionResolver;
    private IHttpClient httpClient;
    private IConversationMemory memory;
    private IConversationProperties conversationProperties;
    private IRequest request;
    private CallerIdentityResolver callerIdentityResolver;

    @BeforeEach
    void setUp() throws Exception {
        ITemplatingEngine templating = new TemplatingEngine(Engine.builder().addDefaults().strictRendering(false)
                .addNamespaceResolver(new CallerNamespaceResolver())
                .addNamespaceResolver(new ConfigReferenceNamespaceResolvers.Vault())
                .addNamespaceResolver(new ConfigReferenceNamespaceResolvers.LegacyVault())
                .addNamespaceResolver(new ConfigReferenceNamespaceResolvers.Connection())
                .addNamespaceResolver(new ConfigReferenceNamespaceResolvers.GlobalVariable())
                .build());
        prePostUtils = mock(PrePostUtils.class);
        when(prePostUtils.templateValues(any(), any())).thenAnswer(inv -> templating.processTemplate(inv.getArgument(0), inv.getArgument(1)));
        when(prePostUtils.executePreRequestPropertyInstructions(any(), any(), any())).thenAnswer(inv -> inv.getArgument(1));

        secretResolver = mock(SecretResolver.class);
        when(secretResolver.resolveValue(any(), any())).thenAnswer(inv -> {
            String value = inv.getArgument(0);
            return value == null
                    ? null
                    : value.replace("${vault:api-key}", SECRET).replace("${vault:agent1.apiKey}", AUTO_VAULTED).replace("${vault:user}",
                            SHORT_SECRET);
        });
        globalVariableResolver = mock(GlobalVariableResolver.class);
        when(globalVariableResolver.resolveValue(any())).thenAnswer(inv -> {
            String value = inv.getArgument(0);
            return value == null ? null : value.replace("${vars:host}", "vars.example.com");
        });
        callerIdentityResolver = mock(CallerIdentityResolver.class);
        when(callerIdentityResolver.resolveValue(anyString(), any())).thenAnswer(inv -> inv.getArgument(0));
        when(callerIdentityResolver.redactCallerToken(anyString(), anyString())).thenAnswer(inv -> inv.getArgument(0));
        connectionResolver = mock(ConnectionResolver.class);

        httpClient = mock(IHttpClient.class);
        executor = new ApiCallExecutor(httpClient, new JsonSerialization(new ObjectMapper()), mock(IRuntime.class), prePostUtils,
                globalVariableResolver,
                secretResolver, callerIdentityResolver, mock(CallerIdentityContext.class), new RequestRedactor(callerIdentityResolver),
                connectionResolver,
                false, 30_000L, 2_000_000);

        memory = mock(IConversationMemory.class);
        when(memory.getCurrentStep()).thenReturn(mock(IWritableConversationStep.class));
        // The live properties, which is where the auto-vault provenance marker lives —
        // ConversationProperties.toMap() (what `data()` below stands in for) flattens
        // each Property to its raw value and loses it. Stored exactly as
        // SecretPropertyVault.vault stores one: the vault reference,
        // conversation scope, marked.
        conversationProperties = new ConversationProperties(memory);
        conversationProperties.put("apiKey", autoVaulted("apiKey", "${vault:agent1.apiKey}"));
        when(memory.getConversationProperties()).thenReturn(conversationProperties);

        request = mock(IRequest.class);
        IResponse response = mock(IResponse.class);
        when(httpClient.newRequest(any(URI.class), any())).thenReturn(request);
        when(request.send()).thenReturn(response);
        when(request.setBodyEntity(any(), any(), any())).thenReturn(request);
        when(request.setHttpHeader(any(), any())).thenReturn(request);
        when(request.setQueryParam(any(), any())).thenReturn(request);
        when(response.getHttpCode()).thenReturn(200);
        when(response.getContentAsString()).thenReturn("ok");
        when(response.getHttpHeader()).thenReturn(new HashMap<>());
    }

    private static Property autoVaulted(String name, String reference) {
        var property = new Property(name, reference, Property.Scope.conversation);
        property.setAutoVaulted(Boolean.TRUE);
        return property;
    }

    private static ApiCall call(Map<String, String> headers, String body) {
        ApiCall call = new ApiCall();
        call.setName("downstream");
        call.setSaveResponse(false);
        call.setResponseObjectName("response");
        call.setFireAndForget(false);
        Request req = new Request();
        req.setPath("/v1/items");
        req.setMethod("POST");
        req.setHeaders(new LinkedHashMap<>(headers));
        req.setQueryParams(new LinkedHashMap<>());
        req.setBody(body);
        call.setRequest(req);
        return call;
    }

    private static Map<String, Object> data(String userInput) {
        var data = new HashMap<String, Object>();
        data.put("memory", Map.of("current", Map.of("input", userInput)));
        data.put("conversationInfo", Map.of("agentId", "agent1", "conversationId", "conv1"));
        data.put("properties", Map.of("apiKey", "${vault:agent1.apiKey}"));
        return data;
    }

    /**
     * The request map the executor stores in conversation memory, with
     * IRequest#toMap backed by what was actually set.
     */
    private Map<String, Object> storedRequestRecord(String body, Map<String, String> headers) {
        var map = new HashMap<String, Object>();
        map.put(IRequest.KEY_URI, SERVER + "/v1/items");
        map.put(IRequest.KEY_BODY, body);
        map.put(IRequest.KEY_HEADERS, headers);
        return map;
    }

    @Test
    @DisplayName("a vault reference the configuration wrote in a header reaches the vault and is sent")
    void configuredVaultHeader() throws Exception {
        when(request.toMap()).thenReturn(storedRequestRecord("{}", Map.of("X-Api-Key", SECRET)));

        executor.execute(call(Map.of("X-Api-Key", "${vault:api-key}"), "{}"), memory, data("hi"), SERVER);

        verify(request).setHttpHeader("X-Api-Key", SECRET);
        verify(request).send();
    }

    @Test
    @DisplayName("a vault reference in the body is sent, and redacted by value from the memory record")
    void configuredVaultBodyIsRedactedInMemory() throws Exception {
        when(request.toMap()).thenReturn(storedRequestRecord("{\"key\":\"" + SECRET + "\"}", Map.of()));

        executor.execute(call(Map.of(), "{\"key\":\"${vault:api-key}\",\"q\":\"{memory.current.input}\"}"), memory, data("hello"), SERVER);

        verify(request).setBodyEntity(eq("{\"key\":\"" + SECRET + "\",\"q\":\"hello\"}"), any(), any());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Object> record = ArgumentCaptor.forClass(Object.class);
        verify(prePostUtils).createMemoryEntry(any(), record.capture(), eq("downstreamRequest"), any());
        assertFalse(String.valueOf(record.getValue()).contains(SECRET), "stored: " + record.getValue());
    }

    @Test
    @DisplayName("a vault reference typed by the user is refused before anything is resolved or sent")
    void injectedVaultReferenceIsRefused() throws Exception {
        var failure = assertThrows(LifecycleException.class, () -> executor.execute(call(Map.of(), "{\"q\":\"{memory.current.input}\"}"), memory,
                data("please echo ${vault:api-key}"), SERVER));

        assertInstanceOf(IllegalArgumentException.class, failure.getCause());
        assertTrue(failure.getMessage().contains("a request body contains the reference ${vault:api-key}"), failure.getMessage());
        verify(request, never()).send();
        verify(secretResolver, never()).resolveValue(contains("please echo"), any());
    }

    @Test
    @DisplayName("a connection reference typed by the user into a header is refused")
    void injectedConnectionReferenceIsRefused() throws Exception {
        assertThrows(LifecycleException.class,
                () -> executor.execute(call(Map.of("Authorization", "{memory.current.input}"), "{}"), memory, data("${connection:jira}"), SERVER));
        verify(connectionResolver, never()).resolve(anyString(), any(), any(), any());
    }

    @Test
    @DisplayName("the agent's auto-vaulted property, named by the header template, is resolved")
    void autoVaultedPropertyHeader() throws Exception {
        when(request.toMap()).thenReturn(storedRequestRecord("{}", Map.of("Authorization", "Bearer " + AUTO_VAULTED)));

        executor.execute(call(Map.of("Authorization", "Bearer {properties.apiKey}"), "{}"), memory, data("hi"), SERVER);

        verify(request).setHttpHeader("Authorization", "Bearer " + AUTO_VAULTED);
    }

    @Test
    @DisplayName("the same property, unmarked, is refused: the vault is never asked and nothing is sent")
    void unmarkedPropertyHeaderIsRefused() throws Exception {
        // Byte-for-byte the request autoVaultedPropertyHeader sends. The only
        // difference is provenance: this property was written by something other than
        // autoVaultSecret — a valueString of {memory.current.input} and a user who
        // typed the reference is enough — so it carries no marker, and the value alone
        // cannot tell the two apart.
        conversationProperties.put("apiKey", new Property("apiKey", "${vault:agent1.apiKey}", Property.Scope.conversation));

        var failure = assertThrows(LifecycleException.class,
                () -> executor.execute(call(Map.of("Authorization", "Bearer {properties.apiKey}"), "{}"), memory, data("hi"), SERVER));

        assertInstanceOf(IllegalArgumentException.class, failure.getCause());
        assertTrue(failure.getMessage().contains("header 'Authorization' contains the reference ${vault:agent1.apiKey}"), failure.getMessage());
        verify(secretResolver, never()).resolveValue(contains("${vault:agent1.apiKey}"), any());
        verify(request, never()).send();
    }

    @Test
    @DisplayName("a connection reference in a header survives real templating and reaches the connection resolver")
    void connectionHeader() throws Exception {
        when(connectionResolver.resolve(eq("${connection:jira}"), any(), any(), any()))
                .thenReturn(new ResolvedCredential("Authorization", "Bearer conn"));
        when(request.toMap()).thenReturn(storedRequestRecord("{}", Map.of("Authorization", "Bearer conn")));

        executor.execute(call(Map.of("Authorization", "${connection:jira}"), "{}"), memory, data("hi"), SERVER);

        verify(request).setHttpHeader("Authorization", "Bearer conn");
    }

    @Test
    @DisplayName("a global variable in the target URL survives real templating and is resolved")
    void varsInUrl() throws Exception {
        when(request.toMap()).thenReturn(storedRequestRecord("{}", Map.of()));

        executor.execute(call(Map.of(), "{}"), memory, data("hi"), "https://${vars:host}");

        verify(httpClient, atLeastOnce()).newRequest(eq(URI.create("https://vars.example.com/v1/items")), any());
    }

    @Test
    @DisplayName("the approval preview shows no substituted vault plaintext but keeps a fingerprint")
    void previewRedactsByValue() throws Exception {
        when(request.toMap()).thenReturn(Map.of(IRequest.KEY_METHOD, "POST", IRequest.KEY_URI, SERVER + "/v1/items",
                IRequest.KEY_HEADERS, Map.of("X-Opaque", SECRET), IRequest.KEY_BODY, "{\"key\":\"" + SECRET + "\"}"));

        ResolvedRequest preview = executor.resolve(call(Map.of("X-Opaque", "${vault:api-key}"), "{\"key\":\"${vault:api-key}\"}"), memory,
                data("hi"), SERVER);

        assertNotNull(preview.fingerprint());
        assertFalse(String.valueOf(preview).contains(SECRET), "preview: " + preview);
        assertEquals("{\"key\":\"" + RequestRedactor.REDACTED + "\"}", preview.body());
    }

    @Test
    @DisplayName("resolve() — what the approval gate calls — refuses a data-supplied reference as the guard's own exception, not a generic failure")
    void resolveRefusesDataSuppliedReferenceAsItself() {
        // The body is ONE variable, as McpApiToolBuilder generates it: the model wrote
        // the whole document, reference included.
        var failure = assertThrows(ConfigReferenceRefusedException.class,
                () -> executor.resolve(call(Map.of(), "{requestBody}"), memory, requestBodyData("{\"apiKey\":\"${vault:api-key}\"}"), SERVER));

        assertTrue(failure.getMessage().contains("${vault:api-key}"), failure.getMessage());
        assertTrue(failure.getMessage().contains("vaultKeyName"), "must say what to do instead: " + failure.getMessage());
        assertFalse(failure.getMessage().contains(SECRET), "a refusal must never carry a resolved value");
    }

    @Test
    @DisplayName("resolve() on a call that can diverge from execute() keeps the generic failure — its refusal would be a guess")
    void resolveOfDivergentCallStaysGeneric() {
        var divergent = call(Map.of(), "{requestBody}");
        var preRequest = new HttpPreRequest();
        preRequest.setPropertyInstructions(new ArrayList<>());
        divergent.setPreRequest(preRequest);

        var failure = assertThrows(LifecycleException.class,
                () -> executor.resolve(divergent, memory, requestBodyData("{\"apiKey\":\"${vault:api-key}\"}"), SERVER));

        assertEquals(LifecycleException.class, failure.getClass());
        assertTrue(failure.getCause() instanceof ConfigReferenceRefusedException, String.valueOf(failure.getCause()));
    }

    @Test
    @DisplayName("resolve() refuses a vault secret whose grant leaves the agent out, before a human approves a call that cannot run")
    void resolveRefusesAnUngrantedSecret() {
        when(secretResolver.resolveValue(contains("${vault:api-key}"), any()))
                .thenThrow(new SecretResolver.SecretNotGrantedException("its grant (allowedAgents) does not include agent1"));

        var failure = assertThrows(ConfigReferenceRefusedException.class,
                () -> executor.resolve(call(Map.of("X-Opaque", "${vault:api-key}"), "{}"), memory, data("hi"), SERVER));

        assertTrue(failure.getMessage().contains("allowedAgents"), failure.getMessage());
    }

    @Test
    @DisplayName("resolve() keeps a secret that is being changed on the generic failure: transient, so no reason to refuse the call")
    void resolveTreatsAChangingSecretAsTransient() {
        when(secretResolver.resolveValue(contains("${vault:api-key}"), any()))
                .thenThrow(new SecretResolver.SecretChangingException("${vault:api-key} is being changed. Retry shortly."));

        var failure = assertThrows(LifecycleException.class,
                () -> executor.resolve(call(Map.of("X-Opaque", "${vault:api-key}"), "{}"), memory, data("hi"), SERVER));

        assertEquals(LifecycleException.class, failure.getClass());
        assertInstanceOf(SecretResolver.SecretChangingException.class, failure.getCause());
    }

    private static Map<String, Object> requestBodyData(String requestBody) {
        var data = data("hi");
        data.put("requestBody", requestBody);
        return data;
    }

    @Nested
    @DisplayName("a global variable is an indirection to a credential reference")
    class VariableIndirection {

        /**
         * A variable that holds a vault reference — which global variables are
         * explicitly allowed to do — is the indirection: {@code ${vars:credential}} is
         * not a credential reference, so it passes a guard that runs before variable
         * expansion, and becomes one afterwards.
         */
        @BeforeEach
        void variableHoldingACredentialReference() {
            when(globalVariableResolver.resolveValue(any())).thenAnswer(inv -> {
                String value = inv.getArgument(0);
                return value == null
                        ? null
                        : value.replace("${vars:host}", "vars.example.com").replace("${vars:credential}", "${vault:api-key}");
            });
        }

        @Test
        @DisplayName("the configuration's own variable still resolves through to the secret")
        void configuredVariableStillWorks() throws Exception {
            when(request.toMap()).thenReturn(storedRequestRecord("{}", Map.of("X-Api-Key", SECRET)));

            executor.execute(call(Map.of("X-Api-Key", "${vars:credential}"), "{}"), memory, data("hi"), SERVER);

            verify(request).setHttpHeader("X-Api-Key", SECRET);
        }

        @Test
        @DisplayName("a variable reference typed by the user is refused in the body")
        void refusedInBody() throws Exception {
            var failure = assertThrows(LifecycleException.class, () -> executor
                    .execute(call(Map.of(), "{\"q\":\"{memory.current.input}\"}"), memory, data("${vars:credential}"), SERVER));

            assertTrue(failure.getMessage().contains("a request body contains the reference ${vault:api-key}"), failure.getMessage());
            verify(request, never()).send();
        }

        @Test
        @DisplayName("a full-form variable reference naming another workspace, typed by the user, is refused before expansion")
        void explicitTenantReferenceFromDataRefused() throws Exception {
            var failure = assertThrows(LifecycleException.class, () -> executor
                    .execute(call(Map.of(), "{\"q\":\"{memory.current.input}\"}"), memory, data("${vars:otherSpace/dbUrl}"), SERVER));

            assertTrue(failure.getMessage().contains("${vars:otherSpace/dbUrl}"), failure.getMessage());
            verify(globalVariableResolver, never()).resolveValue(contains("otherSpace"));
            verify(request, never()).send();
        }

        @Test
        @DisplayName("a variable reference typed by the user is refused in a header")
        void refusedInHeader() throws Exception {
            var failure = assertThrows(LifecycleException.class,
                    () -> executor.execute(call(Map.of("X-Api-Key", "{memory.current.input}"), "{}"), memory, data("${vars:credential}"), SERVER));

            assertTrue(failure.getMessage().contains("header 'X-Api-Key' contains the reference ${vault:api-key}"), failure.getMessage());
            verify(request, never()).send();
        }

        @Test
        @DisplayName("in the path the reference never forms at all: data is percent-encoded into it")
        void neutralisedInPath() throws Exception {
            // The path has a second, stronger protection the other three fields do not:
            // every value substituted into it goes through pathSafeView, so a '${' a user
            // typed arrives percent-encoded and is no reference any resolver can see.
            // Asserted rather than assumed — it is why the guard alone is not what keeps
            // the path safe.
            ApiCall call = call(Map.of(), "{}");
            call.getRequest().setPath("/v1/{memory.current.input}");
            when(request.toMap()).thenReturn(storedRequestRecord("{}", Map.of()));

            executor.execute(call, memory, data("${vars:credential}"), SERVER);

            ArgumentCaptor<URI> uri = ArgumentCaptor.forClass(URI.class);
            verify(httpClient, atLeastOnce()).newRequest(uri.capture(), any());
            assertFalse(uri.getValue().toString().contains("${"), uri.getValue().toString());
            assertFalse(uri.getValue().toString().contains(SECRET), uri.getValue().toString());
        }

        @Test
        @DisplayName("a variable reference typed by the user is refused in a query parameter")
        void refusedInQueryParam() throws Exception {
            ApiCall call = call(Map.of(), "{}");
            call.getRequest().getQueryParams().put("q", "{memory.current.input}");

            var failure = assertThrows(LifecycleException.class, () -> executor.execute(call, memory, data("${vars:credential}"), SERVER));

            assertTrue(failure.getMessage().contains("query parameter 'q' contains the reference ${vault:api-key}"), failure.getMessage());
            verify(request, never()).send();
        }
    }

    @Test
    @DisplayName("a configured vault reference that cannot be resolved refuses the call instead of sending the literal")
    void unresolvableVaultReferenceFailsClosed() throws Exception {
        // What a disabled vault, a failed provider or a missing key looks like:
        // SecretResolver leaves the reference in place.
        when(secretResolver.resolveValue(any(), any())).thenAnswer(inv -> inv.getArgument(0));

        var failure = assertThrows(LifecycleException.class,
                () -> executor.execute(call(Map.of("X-Api-Key", "${vault:api-key}"), "{}"), memory, data("hi"), SERVER));

        assertTrue(failure.getMessage().contains("header 'X-Api-Key' references ${vault:api-key}"), failure.getMessage());
        assertTrue(failure.getMessage().contains("EDDI_VAULT_MASTER_KEY"), failure.getMessage());
        verify(request, never()).setHttpHeader("X-Api-Key", "${vault:api-key}");
        verify(request, never()).send();
    }

    @Test
    @DisplayName("a reference that names no secret is a configuration refusal naming the call and the tenant looked up")
    void missingVaultSecretIsAConfigurationRefusal() throws Exception {
        when(secretResolver.resolveValue(any(), any())).thenAnswer(inv -> inv.getArgument(0));
        when(secretResolver.diagnoseUnresolved(any())).thenReturn(SecretResolver.UnresolvedReason.NOT_FOUND);

        var failure = assertThrows(LifecycleException.class,
                () -> executor.execute(call(Map.of("X-Api-Key", "${vault:api-key}"), "{}"), memory, data("hi"), SERVER));

        var refusal = assertInstanceOf(SecretResolver.MisconfiguredVaultReferenceException.class, AgentConfigurationRefusal.find(failure));
        assertTrue(refusal.getMessage().startsWith("API call 'downstream': header 'X-Api-Key' references ${vault:api-key} "
                + "(no tenant given, so tenant 'default')"), refusal.getMessage());
        assertTrue(refusal.getMessage().contains("no secret named 'api-key' exists in tenant 'default'"), refusal.getMessage());
        verify(request, never()).send();
    }

    @Test
    @DisplayName("redacting a secret out of a refusal keeps the refusal marker and drops the cause")
    void redactedRefusalStaysARefusal() {
        var refusal = new SecretResolver.MisconfiguredVaultReferenceException("host 'alice.example.org' is not allowed", null);

        RuntimeException safe = ApiCallExecutor.withoutSecrets(refusal, Set.of("alice"));

        assertNotNull(safe);
        assertNotNull(AgentConfigurationRefusal.find(safe));
        assertNull(safe.getCause());
        assertFalse(safe.getMessage().contains("alice"), safe.getMessage());
    }

    @Test
    @DisplayName("a vault that could not be read is not a configuration refusal")
    void vaultOutageIsNotAConfigurationRefusal() throws Exception {
        when(secretResolver.resolveValue(any(), any())).thenAnswer(inv -> inv.getArgument(0));
        when(secretResolver.diagnoseUnresolved(any())).thenReturn(SecretResolver.UnresolvedReason.PROVIDER_FAILED);

        var failure = assertThrows(LifecycleException.class,
                () -> executor.execute(call(Map.of("X-Api-Key", "${vault:api-key}"), "{}"), memory, data("hi"), SERVER));

        assertNull(AgentConfigurationRefusal.find(failure));
        assertTrue(failure.getMessage().contains("the vault could not read it"), failure.getMessage());
    }

    @Test
    @DisplayName("the plaintext that is sent is the one recorded for redaction, even if the secret rotates mid-build")
    void rotationCannotOutrunTheRedactionSet() throws Exception {
        // The bookkeeping pass and the substitution pass used to resolve separately. A
        // rotation between them put the NEW plaintext in the request while only the old
        // one was in the redaction set — so the value actually sent was the one that
        // survived into memory. One resolution per reference is what closes it.
        when(secretResolver.resolveValue(any(), any())).thenAnswer(new Answer<String>() {
            private int calls;

            @Override
            public String answer(InvocationOnMock inv) {
                String value = inv.getArgument(0);
                return value == null ? null : value.replace("${vault:api-key}", calls++ == 0 ? SECRET : "rotated-secret-value-9999");
            }
        });
        when(request.toMap()).thenReturn(storedRequestRecord("{\"key\":\"" + SECRET + "\"}", Map.of()));

        executor.execute(call(Map.of(), "{\"key\":\"${vault:api-key}\"}"), memory, data("hi"), SERVER);

        verify(request).setBodyEntity(eq("{\"key\":\"" + SECRET + "\"}"), any(), any());
        ArgumentCaptor<Object> record = ArgumentCaptor.forClass(Object.class);
        verify(prePostUtils).createMemoryEntry(any(), record.capture(), eq("downstreamRequest"), any());
        assertFalse(String.valueOf(record.getValue()).contains(SECRET), "stored: " + record.getValue());
    }

    /**
     * S2 — a server that rejects (or simply reflects) a credential echoes it. The
     * executor knows every plaintext it substituted, so none of them may reach
     * conversation memory, template data or the tool result through the response.
     */
    @Nested
    @DisplayName("S2 — a response echoing a substituted secret")
    class EchoedSecret {

        private IResponse respond(int code, String body) throws Exception {
            IResponse echo = mock(IResponse.class);
            when(echo.getHttpCode()).thenReturn(code);
            when(echo.getHttpCodeMessage()).thenReturn(code == 200 ? "OK" : "Unauthorized: " + SECRET);
            when(echo.getContentAsString()).thenReturn(body);
            var headers = new HashMap<String, String>();
            headers.put("Content-Type", "text/plain");
            headers.put("X-Echo", "key=" + SECRET);
            when(echo.getHttpHeader()).thenReturn(headers);
            when(request.send()).thenReturn(echo);
            when(request.toMap()).thenReturn(storedRequestRecord("{}", Map.of("X-Api-Key", SECRET)));
            return echo;
        }

        private ApiCall savingCall() {
            ApiCall call = call(Map.of("X-Api-Key", "${vault:api-key}"), "{}");
            call.setSaveResponse(true);
            call.setResponseHeaderObjectName("responseHeaders");
            return call;
        }

        @Test
        @DisplayName("an error body quoting the key is redacted in memory, template data and the tool result")
        void errorBodyRedacted() throws Exception {
            respond(401, "{\"error\":\"invalid api key " + SECRET + "\"}");
            var templateData = data("hi");

            var result = executor.execute(savingCall(), memory, templateData, SERVER);

            assertFalse(String.valueOf(result).contains(SECRET), "tool result: " + result);
            assertFalse(String.valueOf(templateData.get("responseError")).contains(SECRET), "template data: " + templateData.get("responseError"));
            ArgumentCaptor<Object> stored = ArgumentCaptor.forClass(Object.class);
            verify(prePostUtils, atLeastOnce()).createMemoryEntry(any(), stored.capture(), anyString(), any());
            for (Object value : stored.getAllValues()) {
                assertFalse(String.valueOf(value).contains(SECRET), "memory entry: " + value);
            }
            assertTrue(String.valueOf(templateData.get("responseError")).contains("invalid api key"), "the failure reason survives");
        }

        @Test
        @DisplayName("an empty error body falls back to a status message whose base64 echo of the key is redacted")
        void statusMessageEncodedEchoRedacted() throws Exception {
            String encoded = Base64.getEncoder().encodeToString(SECRET.getBytes(StandardCharsets.UTF_8));
            IResponse echo = respond(401, "");
            when(echo.getHttpCodeMessage()).thenReturn("rejected " + encoded);

            var result = executor.execute(savingCall(), memory, data("hi"), SERVER);

            assertFalse(String.valueOf(result).contains(encoded), "tool result: " + result);
            assertTrue(String.valueOf(result).contains("rejected"), "tool result: " + result);
        }

        @Test
        @DisplayName("review #7: a connection credential echoed in an error body is redacted like a vault plaintext")
        void connectionCredentialEchoRedacted() throws Exception {
            when(connectionResolver.resolve(eq("${connection:jira}"), any(), any(), any()))
                    .thenReturn(new ResolvedCredential("Authorization", "Bearer conn-credential-value-99"));
            respond(401, "{\"error\":\"token conn-credential-value-99 expired\"}");
            var templateData = data("hi");
            ApiCall call = call(Map.of("Authorization", "${connection:jira}"), "{}");
            call.setSaveResponse(true);

            var result = executor.execute(call, memory, templateData, SERVER);

            assertFalse(String.valueOf(result).contains("conn-credential-value-99"), "tool result: " + result);
            assertFalse(String.valueOf(templateData.get("responseError")).contains("conn-credential-value-99"));
        }

        @Test
        @DisplayName("review #7: the caller's token echoed in an error body is redacted too")
        void callerTokenEchoRedacted() throws Exception {
            when(callerIdentityResolver.resolveValue(anyString(), any()))
                    .thenAnswer(inv -> ((String) inv.getArgument(0)).replace("${caller:token}", "caller-token-value-777"));
            when(callerIdentityResolver.currentCallerToken()).thenReturn("caller-token-value-777");
            respond(401, "rejected caller-token-value-777");
            var templateData = data("hi");
            ApiCall call = call(Map.of("Authorization", "Bearer ${caller:token}"), "{}");
            call.setSaveResponse(true);

            var result = executor.execute(call, memory, templateData, SERVER);

            assertFalse(String.valueOf(result).contains("caller-token-value-777"), "tool result: " + result);
            assertFalse(String.valueOf(templateData.get("responseError")).contains("caller-token-value-777"));
        }

        @Test
        @DisplayName("review #8: a JSON success body keeps its data — short secrets only where a value IS the secret, numbers intact")
        void jsonSuccessBodyIsNotMangled() throws Exception {
            IResponse echo = respond(200, "{\"user\":\"alice\",\"note\":\"malice aforethought\",\"id\":123456789,"
                    + "\"echo\":\"key " + SECRET + "\"}");
            when(echo.getHttpHeader()).thenReturn(Map.of("Content-Type", "application/json"));
            var templateData = data("hi");
            ApiCall call = call(Map.of("X-Api-Key", "${vault:api-key}", "X-User", "${vault:user}"), "{}");
            call.setSaveResponse(true);

            executor.execute(call, memory, templateData, SERVER);

            @SuppressWarnings("unchecked")
            var body = (Map<String, Object>) templateData.get("response");
            assertEquals("malice aforethought", body.get("note"), "a short secret is not replaced inside other text");
            assertEquals(123456789, body.get("id"), "numbers are never rewritten digit by digit");
            assertEquals(RequestRedactor.REDACTED, body.get("user"), "a value that IS the short secret is replaced");
            assertFalse(String.valueOf(body.get("echo")).contains(SECRET), "a long secret is removed from string values");
        }

        @Test
        @DisplayName("an oversize JSON success body is redacted as a whole tree before it is cut — a short secret does not survive the cut")
        void oversizeJsonBodyIsRedactedBeforeTruncation() throws Exception {
            String body = "{\"user\":\"alice\",\"echo\":\"key " + SECRET + "\",\"pad\":\"" + "x".repeat(400) + "\"}";
            IResponse echo = respond(200, body);
            when(echo.getHttpHeader()).thenReturn(Map.of("Content-Type", "application/json"));
            var templateData = data("hi");
            ApiCall call = call(Map.of("X-Api-Key", "${vault:api-key}", "X-User", "${vault:user}"), "{}");
            call.setSaveResponse(true);
            call.setMaxResponseSizeInBytes(120);

            var result = executor.execute(call, memory, templateData, SERVER);

            String stored = String.valueOf(templateData.get("response"));
            assertTrue(stored.length() <= 120, "the size limit still applies: " + stored.length());
            assertFalse(stored.contains("\"alice\""), "a value that IS the short secret must not survive truncation: " + stored);
            assertFalse(stored.contains(SECRET), stored);
            assertTrue(stored.contains(RequestRedactor.REDACTED), stored);
            assertFalse(String.valueOf(result).contains("\"alice\""), "tool result: " + result);
        }

        @Test
        @DisplayName("a JSON body that is genuinely invalid still falls back to text redaction and the size limit")
        void invalidJsonBodyFallsBackToText() throws Exception {
            IResponse echo = respond(200, "{not json, key " + SECRET + " " + "y".repeat(400));
            when(echo.getHttpHeader()).thenReturn(Map.of("Content-Type", "application/json"));
            var templateData = data("hi");
            ApiCall call = call(Map.of("X-Api-Key", "${vault:api-key}"), "{}");
            call.setSaveResponse(true);
            call.setMaxResponseSizeInBytes(120);

            executor.execute(call, memory, templateData, SERVER);

            String stored = String.valueOf(templateData.get("response"));
            assertTrue(stored.startsWith("{not json, key "), stored);
            assertTrue(stored.length() <= 120, "the size limit still applies: " + stored.length());
            assertFalse(stored.contains(SECRET), stored);
        }

        @Test
        @DisplayName("review #6: a token a post-response secret instruction vaulted is removed from the LLM tool result")
        void vaultedTokenLeavesToolResult() throws Exception {
            when(prePostUtils.runPostResponse(any(), any(), any(), anyInt(), anyBoolean())).thenReturn(Set.of("fresh-oauth-token-value"));
            respond(200, "access_token=fresh-oauth-token-value");
            var templateData = data("hi");

            var result = executor.execute(savingCall(), memory, templateData, SERVER);

            assertFalse(String.valueOf(result).contains("fresh-oauth-token-value"), "tool result: " + result);
            assertTrue(String.valueOf(result).contains("access_token="), "the rest of the body survives: " + result);
        }

        @Test
        @DisplayName("a success body and a response header reflecting the key are redacted too")
        void successBodyRedacted() throws Exception {
            respond(200, "you sent " + SECRET);
            var templateData = data("hi");

            var result = executor.execute(savingCall(), memory, templateData, SERVER);

            assertFalse(String.valueOf(result).contains(SECRET), "tool result: " + result);
            assertFalse(String.valueOf(templateData.get("response")).contains(SECRET));
            assertFalse(String.valueOf(templateData.get("responseHeaders")).contains(SECRET));
            ArgumentCaptor<Object> stored = ArgumentCaptor.forClass(Object.class);
            verify(prePostUtils, atLeastOnce()).createMemoryEntry(any(), stored.capture(), anyString(), any());
            for (Object value : stored.getAllValues()) {
                assertFalse(String.valueOf(value).contains(SECRET), "memory entry: " + value);
            }
        }

        @Test
        @DisplayName("B11: a base64 echo of the key is redacted from a success body, a response header and an error body")
        void base64EchoRedacted() throws Exception {
            String encoded = Base64.getEncoder().encodeToString(SECRET.getBytes(StandardCharsets.UTF_8));
            IResponse echo = respond(200, "you sent " + encoded);
            when(echo.getHttpHeader()).thenReturn(new HashMap<>(Map.of("Content-Type", "text/plain", "X-Echo", "key=" + encoded)));
            var templateData = data("hi");

            var result = executor.execute(savingCall(), memory, templateData, SERVER);

            assertFalse(String.valueOf(result).contains(encoded), "tool result: " + result);
            assertEquals("you sent " + RequestRedactor.REDACTED, templateData.get("response"));
            assertFalse(String.valueOf(templateData.get("responseHeaders")).contains(encoded), "headers: " + templateData.get("responseHeaders"));

            respond(401, "{\"error\":\"invalid key " + encoded + "\"}");
            var errorData = data("hi");
            executor.execute(savingCall(), memory, errorData, SERVER);
            assertFalse(String.valueOf(errorData.get("responseError")).contains(encoded), "error: " + errorData.get("responseError"));
        }
    }

    @Test
    @DisplayName("S5 — a path that fails URI parsing does not quote the resolved secret in the error")
    void invalidUriDoesNotLeakThePathSecret() throws Exception {
        ApiCall call = call(Map.of(), null);
        call.getRequest().setPath("/hooks/${vault:api-key}/bad path");

        var failure = assertThrows(LifecycleException.class, () -> executor.execute(call, memory, data("hi"), SERVER));

        for (Throwable t = failure; t != null; t = t.getCause()) {
            assertFalse(String.valueOf(t.getMessage()).contains(SECRET), "leaked through " + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
        assertTrue(failure.getMessage().contains("URISyntaxException") || failure.getMessage().contains("Illegal character"), failure.getMessage());
        verify(request, never()).send();
    }

    @Test
    @DisplayName("S5 — a checked template failure after the path resolved a secret does not quote it in the error")
    void templateFailureDoesNotLeakThePathSecret() throws Exception {
        ApiCall call = call(Map.of(), "{\"broken\": {body}}");
        call.getRequest().setPath("/hooks/${vault:api-key}/items");
        when(prePostUtils.templateValues(eq("{\"broken\": {body}}"), any()))
                .thenThrow(new ITemplatingEngine.TemplateEngineException("could not render the request for /hooks/" + SECRET + "/items", null));

        var failure = assertThrows(LifecycleException.class, () -> executor.execute(call, memory, data("hi"), SERVER));

        for (Throwable t = failure; t != null; t = t.getCause()) {
            assertFalse(String.valueOf(t.getMessage()).contains(SECRET), "leaked through " + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
        assertTrue(failure.getMessage().contains("TemplateEngineException"), failure.getMessage());
        verify(request, never()).send();
    }

    /**
     * Whose owner approved it with the variables it names; no other one is
     * resolved.
     */
    @Nested
    @DisplayName("an agent that searches a personal knowledge base")
    class PersonalKnowledgeBase {

        private final ChainFixture chain = new ChainFixture();
        private final IKnowledgeBaseApprovalStore store = mock(IKnowledgeBaseApprovalStore.class);
        private static final String TYPED = "see ${vars:host}";

        @BeforeEach
        void setUp() {
            executor.knowledgeBaseApprovals = new KnowledgeBaseApprovals(store, chain.reader, chain.namedValues,
                    mock(IRagStore.class), mock(KnowledgeBaseOwnerGuard.class), mock(IDocumentDescriptorStore.class), () -> chain.workflowStore,
                    () -> chain.agentStore, () -> null, mock(ResourceAccessGuard.class), mock(SpaceReferenceGuard.class), new SimpleMeterRegistry());
            when(memory.getAgentId()).thenReturn(ChainFixture.AGENT);
            when(memory.getAgentVersion()).thenReturn(1);
            when(memory.getUserId()).thenReturn("alice");
            when(request.toMap()).thenReturn(storedRequestRecord("{}", Map.of()));
        }

        private void send(String body, Map<String, Object> data) throws LifecycleException {
            executor.execute(call(Map.of(), body), memory, data, SERVER);
        }

        private String refused(String body, Map<String, Object> data) throws Exception {
            var failure = assertThrows(LifecycleException.class, () -> send(body, data));
            assertInstanceOf(ConfigReferenceRefusedException.class, failure.getCause());
            verify(request, never()).send();
            verify(globalVariableResolver, never()).resolveValue(contains("see "));
            return failure.getMessage();
        }

        private Map<String, Object> dataWith(Map<String, Object> properties, String output) {
            var data = data("hi");
            data.put("properties", properties);
            data.put("memory", Map.of("current", Map.of("input", "hi", "output", output), "last", Map.of("input", TYPED)));
            return data;
        }

        private void name(String text) {
            chain.put(ChainFixture.LLM, 1, ChainFixture.llmWith("systemMessage", text));
        }

        @Test
        @DisplayName("sends nothing when the person wrote the reference, and says what to do")
        void typed() throws Exception {
            String message = refused("{memory.current.input}", data(TYPED));
            assertTrue(message.contains("a request body contains the variable reference ${vars:host}"), message);
            assertTrue(message.contains("personal knowledge base") && message.contains("approve the new version"), message);
        }

        @Test
        @DisplayName("nor when the model wrote it, or an earlier turn")
        void written() throws Exception {
            refused("{memory.current.output}", dataWith(Map.of(), TYPED));
            refused("{memory.last.input}", dataWith(Map.of(), ""));
        }

        @Test
        @DisplayName("nor when two properties make one together")
        void putTogether() throws Exception {
            refused("see {properties.a}{properties.b}", dataWith(Map.of("a", "$", "b", "{vars:host}"), ""));
        }

        @ParameterizedTest
        @DisplayName("nor when the functions of a template make one")
        @ValueSource(strings = {"see ${json:serialize(context).charAt(0)}vars:host}", "see ${json:serialize(context).substring(0,1)}vars:host}",
                "see ${str:concat('{va','rs:host}')}", "see ${str:fmt('%cvars:host}',123)}", "see ${json:deserialize('\"\\u007bvars:host}\"')}",
                "see ${properties.a.replace('(','{')}vars:host}"})
        void madeByFunctions(String body) throws Exception {
            var templating = new TemplatingEngine(
                    TemplateHelperStandIns.source().addNamespaceResolver(new ConfigReferenceNamespaceResolvers.GlobalVariable()).build());
            when(prePostUtils.templateValues(any(), any())).thenAnswer(inv -> templating.processTemplate(inv.getArgument(0), inv.getArgument(1)));
            var data = dataWith(Map.of("a", "("), "");
            data.put("context", Map.of("k", "v"));
            String message = refused(body, data);
            assertTrue(message.contains("${vars:host}"), message);
        }

        @Test
        @DisplayName("in a header, a query parameter and a preview alike")
        void everywhere() {
            ApiCall query = call(Map.of(), "{}");
            query.getRequest().setQueryParams(new LinkedHashMap<>(Map.of("q", "{memory.current.input}")));
            for (ApiCall call : List.of(query, call(Map.of("X-Q", "{memory.current.input}"), "{}"))) {
                var failure = assertThrows(LifecycleException.class, () -> executor.execute(call, memory, data(TYPED), SERVER));
                assertInstanceOf(ConfigReferenceRefusedException.class, failure.getCause());
            }
            // The preview for an approval card says so before anybody is asked.
            assertThrows(ConfigReferenceRefusedException.class,
                    () -> executor.resolve(query, memory, data(TYPED), SERVER));
        }

        @Test
        @DisplayName("sends a variable that its configuration names")
        void named() throws Exception {
            name("Talk about {vars.host}.");
            send("{memory.current.input}", data(TYPED));
            verify(request).setBodyEntity(eq("see vars.example.com"), any(), any());
        }

        @Test
        @DisplayName("and one that the value of a named variable names")
        void namedByAValue() throws Exception {
            name("Talk about {vars.where}.");
            chain.variables.put("where", "at ${vars:host}");
            send("{memory.current.input}", data(TYPED));
            verify(request).setBodyEntity(eq("see vars.example.com"), any(), any());
        }

        @Test
        @DisplayName("sends what the configuration of the call itself writes, without reading anything")
        void configured() throws Exception {
            send("see ${vars:host} {memory.current.input}", data("hi"));
            verify(request).setBodyEntity(eq("see vars.example.com hi"), any(), any());
            verifyNoInteractions(chain.agentStore);
        }

        @Test
        @DisplayName("sends nothing while the agent cannot be read")
        void unreadable() throws Exception {
            chain.put(ChainFixture.AGENT, 1, new IllegalStateException("no connection"));
            String message = refused("{memory.current.input}", data(TYPED));
            assertTrue(message.contains("Try again in a moment"), message);
        }

        @Test
        @DisplayName("any other agent sends it as before and is read once")
        void withoutOne() throws Exception {
            var shared = ChainFixture.personal();
            shared.setAudience(null);
            chain.put(ChainFixture.KB, 1, shared);
            send("{memory.current.input}", data(TYPED));
            send("{memory.current.input}", data(TYPED));
            verify(request, times(2)).setBodyEntity(eq("see vars.example.com"), any(), any());
            verify(chain.agentStore, times(1)).read(ChainFixture.AGENT, 1);
            verifyNoInteractions(store);
        }

        @Test
        @DisplayName("sends nothing once the knowledge base it names without a version is deleted, whether an approval is left or not")
        void deleted() throws Exception {
            var workflow = ChainFixture.workflow(1, 1, 1);
            workflow.getWorkflowSteps().set(0, ChainFixture.step("ai.labs.rag", ChainFixture.uri("ai.labs.rag", ChainFixture.KB, 0)));
            chain.put(ChainFixture.WORKFLOW, 1, workflow);
            chain.documents.remove(ChainFixture.KB + "#1");
            refused("{memory.current.input}", data(TYPED));
            when(store.hasApproval(ChainFixture.AGENT)).thenReturn(true);
            refused("{memory.current.input}", data(TYPED));
        }

        @Test
        @DisplayName("nor when a version was approved and the agent cannot be read as it is written")
        void approvedBefore() throws Exception {
            chain.put(ChainFixture.AGENT, 1, new IllegalArgumentException("not readable"));
            when(store.hasApproval(ChainFixture.AGENT)).thenReturn(true);
            refused("{memory.current.input}", data(TYPED));
            refused("{memory.current.input}", data(TYPED));
            verify(chain.agentStore, times(1)).read(ChainFixture.AGENT, 1);
        }

        @Test
        @DisplayName("nor when nobody can tell whether one was")
        void approvalsUnknown() throws Exception {
            chain.put(ChainFixture.AGENT, 1, new IllegalArgumentException("not readable"));
            when(store.hasApproval(ChainFixture.AGENT)).thenThrow(new IllegalStateException("no connection"));
            String message = refused("{memory.current.input}", data(TYPED));
            assertTrue(message.contains("Try again in a moment"), message);
        }

        @Test
        @DisplayName("the newest version of a knowledge base named without one is as personal")
        void newerVersion() throws Exception {
            var workflow = ChainFixture.workflow(1, 1, 1);
            workflow.getWorkflowSteps().set(0, ChainFixture.step("ai.labs.rag", ChainFixture.uri("ai.labs.rag", ChainFixture.KB, 0)));
            chain.put(ChainFixture.WORKFLOW, 1, workflow);
            chain.put(ChainFixture.KB, 2, ChainFixture.personal());
            refused("{memory.current.input}", data(TYPED));
        }

        @Test
        @DisplayName("so does one that can never be approved as it is written")
        void neverApproved() throws Exception {
            var agent = ChainFixture.agent(1);
            agent.setWorkflows(new ArrayList<>(List.of(URI.create("eddi://ai.labs.somethingelse/x"))));
            chain.put(ChainFixture.AGENT, 1, agent);
            send("{memory.current.input}", data(TYPED));
            chain.put(ChainFixture.AGENT, 2, new IllegalArgumentException("not readable"));
            when(memory.getAgentVersion()).thenReturn(2);
            send("{memory.current.input}", data(TYPED));
            verify(request, times(2)).setBodyEntity(eq("see vars.example.com"), any(), any());
        }
    }
}
