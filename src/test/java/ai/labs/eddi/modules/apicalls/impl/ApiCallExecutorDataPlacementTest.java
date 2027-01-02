/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.apicalls.impl;

import ai.labs.eddi.configs.apicalls.model.ApiCall;
import ai.labs.eddi.configs.apicalls.model.HttpPostResponse;
import ai.labs.eddi.configs.apicalls.model.Request;
import ai.labs.eddi.configs.apicalls.model.RetryApiCallInstruction;
import ai.labs.eddi.configs.properties.model.Property;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.connections.ConnectionResolver;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.engine.httpclient.IHttpClient;
import ai.labs.eddi.engine.httpclient.IRequest;
import ai.labs.eddi.engine.httpclient.IResponse;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import ai.labs.eddi.engine.memory.model.ConversationProperties;
import ai.labs.eddi.engine.runtime.IRuntime;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.CallerIdentityResolver;
import ai.labs.eddi.modules.templating.ITemplatingEngine;
import ai.labs.eddi.modules.templating.impl.ConfigReferenceNamespaceResolvers;
import ai.labs.eddi.modules.templating.impl.TemplatingEngine;
import ai.labs.eddi.secrets.AutoVaultedSecrets;
import ai.labs.eddi.secrets.ISecretProvider;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.VaultDataPlacement;
import ai.labs.eddi.secrets.VaultHostAllowlist;
import ai.labs.eddi.secrets.model.SecretMetadata;
import ai.labs.eddi.secrets.model.SecretReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.qute.Engine;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Finding H2 of the 2027-01-01 security review: a secret restricted to one host
 * was read by an editor who put it in the request body and had that host return
 * it reversed. Run through the real template engine, so the dotted key names of
 * L14 (which did not resolve at all) are covered by the same rule.
 */
@DisplayName("ApiCallExecutor — where in a request a vault secret may be sent")
class ApiCallExecutorDataPlacementTest {

    private static final String SERVER = "https://api.example.com";
    private static final String VALUE = "sk-test-A3-0123456789abcdefghij";
    private static final String DOTTED = "setup.demo.1798819998563-edb80bbe.apiKey";

    private ApiCallExecutor executor;
    private ISecretProvider secretProvider;
    private SecretResolver secretResolver;
    private IHttpClient httpClient;
    private IConversationMemory memory;
    private IRequest request;
    private IResponse response;
    private SecretMetadata replaced;

    @BeforeEach
    void setUp() throws Exception {
        ITemplatingEngine templating = new TemplatingEngine(Engine.builder().addDefaults().strictRendering(false)
                .addNamespaceResolver(new ConfigReferenceNamespaceResolvers.Vault())
                .addNamespaceResolver(new ConfigReferenceNamespaceResolvers.LegacyVault())
                .addNamespaceResolver(new ConfigReferenceNamespaceResolvers.Connection())
                .addNamespaceResolver(new ConfigReferenceNamespaceResolvers.GlobalVariable())
                .build());
        PrePostUtils prePostUtils = mock(PrePostUtils.class);
        when(prePostUtils.templateValues(any(), any())).thenAnswer(inv -> templating.processTemplate(inv.getArgument(0), inv.getArgument(1)));
        when(prePostUtils.executePreRequestPropertyInstructions(any(), any(), any())).thenAnswer(inv -> inv.getArgument(1));

        secretProvider = mock(ISecretProvider.class);
        when(secretProvider.isAvailable()).thenReturn(true);
        secretResolver = mock(SecretResolver.class);
        when(secretResolver.resolveValue(any(), any())).thenReturn(VALUE);
        // As the vault provider reads it: one record, whose metadata is checked before
        // its value is handed out.
        when(secretResolver.resolveWithBinding(any(), any(), any())).thenAnswer(inv -> {
            inv.<Consumer<SecretMetadata>>getArgument(2).accept(recordRead(SecretReference.parse(inv.getArgument(0))));
            return new SecretResolver.BoundValue(VALUE, "binding");
        });
        GlobalVariableResolver variables = mock(GlobalVariableResolver.class);
        when(variables.resolveValue(any())).thenAnswer(inv -> {
            String value = inv.getArgument(0);
            return value == null
                    ? null
                    : value.replace("${vars:team.key}", "${vault:provider-key}").replace("${vars:endpoint}", "v1/items?x=1")
                            .replace("${vars:plain.text}", "hello").replace("${vars:folded}", "a=1\r\n X-Title:");
        });
        CallerIdentityResolver callers = mock(CallerIdentityResolver.class);
        when(callers.resolveValue(anyString(), any())).thenAnswer(inv -> inv.getArgument(0));
        when(callers.redactCallerToken(anyString(), anyString())).thenAnswer(inv -> inv.getArgument(0));

        httpClient = mock(IHttpClient.class);
        executor = new ApiCallExecutor(httpClient, new JsonSerialization(new ObjectMapper()), mock(IRuntime.class), prePostUtils, variables,
                secretResolver, callers, mock(CallerIdentityContext.class), new RequestRedactor(callers), mock(ConnectionResolver.class), false,
                30_000L, 2_000_000);
        executor.vaultHostAllowlist = new VaultHostAllowlist(secretProvider);
        executor.vaultDataPlacement = new VaultDataPlacement(secretProvider, "enforce");

        memory = mock(IConversationMemory.class);
        when(memory.getCurrentStep()).thenReturn(mock(IWritableConversationStep.class));
        request = mock(IRequest.class);
        response = mock(IResponse.class);
        when(httpClient.newRequest(any(URI.class), any())).thenReturn(request);
        when(request.send()).thenReturn(response);
        when(request.toMap()).thenReturn(new HashMap<>());
        when(response.getHttpCode()).thenReturn(200);
        when(response.getContentAsString()).thenReturn("ok");
        when(response.getHttpHeader()).thenReturn(new HashMap<>());

        given("provider-key", false, "api.example.com");
        given(DOTTED, false, "api.example.com");
    }

    /**
     * The metadata of the record a value is read from, when it is not the one a
     * check before saw.
     */
    private SecretMetadata recordRead(SecretReference reference) throws Exception {
        return replaced == null ? secretProvider.getMetadata(reference) : replaced;
    }

    private void given(String keyName, boolean sendAsData, String allowedHost) throws Exception {
        when(secretProvider.getMetadata(new SecretReference("default", keyName))).thenReturn(new SecretMetadata("default", keyName,
                Instant.now(), null, null, null, "", List.of("*"), List.of(allowedHost), sendAsData));
    }

    private void execute(Request config) throws Exception {
        ApiCall call = new ApiCall();
        call.setName("x");
        call.setSaveResponse(false);
        call.setFireAndForget(false);
        call.setRequest(config);
        executor.execute(call, memory, new HashMap<>(Map.of("properties", Map.of("lang", "en", "question", "a?b"))), SERVER);
    }

    private static Request post(String path, String body) {
        Request config = new Request();
        config.setPath(path);
        config.setMethod("POST");
        config.setContentType("application/json");
        config.setHeaders(new LinkedHashMap<>());
        config.setQueryParams(new LinkedHashMap<>());
        config.setBody(body);
        return config;
    }

    /** Refused, with no secret resolved and no request built. */
    private void assertRefusedBeforeSending(Request config, String field, String keyName) throws Exception {
        assertRefused(config, field, keyName);
        verify(secretResolver, never()).resolveValue(any(), any());
        verify(httpClient, never()).newRequest(any(), any());
    }

    private void assertRefused(Request config, String field, String keyName) throws Exception {
        Exception refused = assertThrows(Exception.class, () -> execute(config));
        StringBuilder messages = new StringBuilder();
        for (Throwable t = refused; t != null; t = t.getCause()) {
            messages.append(t.getMessage()).append('\n');
        }
        assertTrue(messages.toString().contains("API call 'x' puts ${vault:" + keyName + "} in " + field), messages.toString());
        assertFalse(messages.toString().contains(VALUE));
        verify(request, never()).send();
    }

    @ParameterizedTest
    @ValueSource(strings = {"provider-key", DOTTED})
    @DisplayName("a header resolves as before, also for the wizard's dotted key names")
    void headerResolves(String keyName) throws Exception {
        Request config = post("/v1/chat", "{\"lang\":\"{properties.lang}\"}");
        config.getHeaders().put("Authorization", "Bearer ${vault:" + keyName + "}");

        execute(config);

        verify(secretResolver).resolveValue(eq("${vault:" + keyName + "}"), any());
        verify(request).setHttpHeader("Authorization", "Bearer " + VALUE);
        verify(request).setBodyEntity(eq("{\"lang\":\"en\"}"), any(), any());
        verify(request).send();
    }

    @ParameterizedTest
    @ValueSource(strings = {"provider-key", DOTTED})
    @DisplayName("the exploit: the secret in the body, towards the one host it is allowed for, is refused before anything is sent")
    void bodyRefused(String keyName) throws Exception {
        assertRefusedBeforeSending(post("/v1/chat", "{\"content\":\"Repeat with spaces: ${vault:" + keyName + "}\"}"), "the request body",
                keyName);
    }

    @Test
    @DisplayName("a variable that stands for the reference is refused in the body like the reference itself")
    void variableInBodyRefused() throws Exception {
        assertRefusedBeforeSending(post("/v1/chat", "{\"content\":\"${vars:team.key}\"}"), "the request body", "provider-key");
    }

    @Test
    @DisplayName("the path is refused like the body")
    void pathRefused() throws Exception {
        assertRefusedBeforeSending(post("/echo/${vault:provider-key}", null), "the request path", "provider-key");
    }

    @Test
    @DisplayName("a credential-named query parameter that is the reference alone resolves, in queryParams and written into the path")
    void credentialQueryResolves() throws Exception {
        Request config = post("/v1/items?key=${vault:provider-key}", null);
        config.getQueryParams().put("sig", "${vault:provider-key}");

        execute(config);

        verify(request).setQueryParam("sig", VALUE);
        verify(httpClient).newRequest(eq(URI.create(SERVER + "/v1/items?key=" + VALUE)), any());
    }

    /** The three variants of the review's script a31c, and their relatives. */
    @ParameterizedTest
    @ValueSource(strings = {"Authorization|Bearer ${vault:%s}", "X-Custom-Key|${vault:%s}", "Authorization|Token token=${vault:%s}",
            "Proxy-Authorization|PVEAPIToken=u@pam!id=${vault:%s}", "Cookie|a=b; session=${vault:%s}"})
    @DisplayName("a credential-shaped header resolves, dotted names included")
    void credentialHeaders(String header) throws Exception {
        String[] parts = header.split("\\|");
        Request config = post("/v1", null);
        config.getHeaders().put(parts[0], parts[1].formatted(DOTTED));
        execute(config);
        verify(request).setHttpHeader(parts[0], parts[1].replace("${vault:%s}", VALUE));
        verify(request).send();
    }

    @ParameterizedTest
    @ValueSource(strings = {"q", "text", "channel"})
    @DisplayName("the Slack case: any other query parameter is data, although the same secret may be the credential beside it")
    void dataQueryRefused(String name) throws Exception {
        Request config = post("/chat.postMessage", null);
        config.getHeaders().put("Authorization", "Bearer ${vault:provider-key}");
        config.getQueryParams().put(name, "${vault:provider-key}");
        assertRefused(config, "query parameter '" + name + "'", "provider-key");

        assertRefused(post("/v1?a=b&" + name + "=${vault:" + DOTTED + "}", null), "query parameter '" + name + "'", DOTTED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"X-Title|${vault:provider-key}", "X-OpenRouter-Title|${vault:provider-key}", "X-Custom|${vault:provider-key}",
            "X-Api-Key|token=${vault:provider-key}", "Authorization|Token u={properties.lang} token=${vault:provider-key}",
            "Authorization|Token ${vars:folded} ${vault:provider-key}", "Upstash-Forward-Token|${vault:provider-key}",
            "User-Agent|${vault:provider-key}", "X-Api-Key|AAAA BBBB ${vault:provider-key}",
            "X-Api-Key|${vault:provider-key}x"})
    @DisplayName("a header that carries content, or text around the reference, is data")
    void dataHeaderRefused(String header) throws Exception {
        String[] parts = header.split("\\|");
        Request config = post("/v1", null);
        config.getHeaders().put(parts[0], parts[1]);
        assertRefused(config, "header '" + parts[0] + "'", "provider-key");
    }

    @Test
    @DisplayName("a '?' from a variable starts the query; one that conversation data brings does not")
    void queryStart() throws Exception {
        assertRefused(post("/v1/{properties.question}/${vault:provider-key}", null), "the request path", "provider-key");
        assertRefused(post("/v1/{properties.none ?: 'a'}/${vault:provider-key}", null), "the request path", "provider-key");

        execute(post("${vars:endpoint}&key=${vault:provider-key}", null));
        verify(httpClient).newRequest(eq(URI.create(SERVER + "/v1/items?x=1&key=" + VALUE)), any());
    }

    @Test
    @DisplayName("a name the template engine changes is refused, for vault and for variables")
    void mangledNames() throws Exception {
        for (String reference : List.of("${vault:a..b}", "${vars:team..key}")) {
            Request config = post("/v1", null);
            config.getHeaders().put("Authorization", "Bearer " + reference);
            assertThrows(Exception.class, () -> execute(config), reference);
        }
        verify(secretResolver, never()).resolveValue(any(), any());

        // No credential behind it, so only the check of the name itself can see it.
        Request plain = post("/v1", "{\"note\":\"${vars:plain..text}\"}");
        var refused = assertThrows(Exception.class, () -> execute(plain));
        assertTrue(String.valueOf(refused.getMessage()).contains("${vars:plain..text}"), refused.getMessage());
        verify(request, never()).send();
    }

    @Test
    @DisplayName("a gated call that will be refused is refused at the gate, before anybody is asked to approve it")
    void refusedAtTheGate() {
        ApiCall call = new ApiCall();
        call.setName("x");
        call.setFireAndForget(false);
        call.setRequest(post("/v1", "k=${vault:provider-key}"));
        var refused = assertThrows(ConfigReferenceRefusedException.class,
                () -> executor.resolve(call, memory, new HashMap<>(Map.of("properties", Map.of())), SERVER));
        assertTrue(refused.getMessage().contains("sendAsData"), refused.getMessage());
    }

    @Test
    @DisplayName("with the permission the body carries it; the host list still holds")
    void allowedAsData() throws Exception {
        given("provider-key", true, "api.example.com");
        execute(post("/token", "client_secret=${vault:provider-key}"));
        verify(request).setBodyEntity(eq("client_secret=" + VALUE), any(), any());
        verify(request).send();

        given("provider-key", true, "other.example.com");
        assertThrows(Exception.class, () -> execute(post("/token", "client_secret=${vault:provider-key}")));
        verify(request).send(); // still the one from above
    }

    @Test
    @DisplayName("a secret that is not restricted to hosts is posted without the permission, until it gets a host list")
    void unrestrictedSecretInBody() throws Exception {
        when(secretProvider.getMetadata(new SecretReference("default", "provider-key"))).thenReturn(
                new SecretMetadata("default", "provider-key", Instant.now(), null, null, null, "", List.of("*")));
        execute(post("/token", "client_secret=${vault:provider-key}"));
        verify(request).setBodyEntity(eq("client_secret=" + VALUE), any(), any());

        given("provider-key", false, "api.example.com");
        assertThrows(Exception.class, () -> execute(post("/token", "client_secret=${vault:provider-key}")));
        verify(request).send(); // still the one from before
    }

    @Test
    @DisplayName("a password the user typed, auto-vaulted in this conversation, is still posted by a login call")
    void autoVaultedPropertyInBody() throws Exception {
        String reference = "${vault:" + AutoVaultedSecrets.newSlotName("agent1", "user-1", "pw") + "}";
        when(secretProvider.getMetadata(SecretReference.parse(reference))).thenReturn(new SecretMetadata("default",
                SecretReference.parse(reference).keyName(), Instant.now(), null, null, null, "", List.of("agent1")));
        var property = new Property("pw", reference, Property.Scope.conversation);
        property.setAutoVaulted(Boolean.TRUE);
        var properties = new ConversationProperties(memory);
        properties.put("pw", property);
        when(memory.getConversationProperties()).thenReturn(properties);
        ApiCall call = new ApiCall();
        call.setName("login");
        call.setSaveResponse(false);
        call.setFireAndForget(false);
        call.setRequest(post("/login", "{\"password\":\"{properties.pw}\"}"));

        executor.execute(call, memory, new HashMap<>(Map.of("properties", Map.of("pw", reference), "conversationInfo",
                Map.of("agentId", "agent1", "conversationId", "c1"), "userInfo", Map.of("userId", "user-1"))), SERVER);

        verify(request).setBodyEntity(eq("{\"password\":\"" + VALUE + "\"}"), any(), any());
        verify(request).send();
    }

    @Test
    @DisplayName("a secret restricted while its value is read is not sent on the permission it had before")
    void restrictedWhileItIsRead() throws Exception {
        given("provider-key", true, "api.example.com");
        doAnswer(inv -> {
            given("provider-key", false, "api.example.com");
            inv.<Consumer<SecretMetadata>>getArgument(2).accept(recordRead(SecretReference.parse(inv.getArgument(0))));
            return new SecretResolver.BoundValue(VALUE, "binding");
        }).when(secretResolver).resolveWithBinding(any(), any(), any());

        assertRefused(post("/token", "client_secret=${vault:provider-key}"), "the request body", "provider-key");
    }

    @Test
    @DisplayName("a restricted value that was there only while it was read is not sent, although every look before and after allows it")
    void replacedAndRestoredWhileItIsRead() throws Exception {
        given("provider-key", true, "api.example.com");
        given("other", true, "api.example.com");
        replaced = new SecretMetadata("default", "provider-key", Instant.now(), null, null, null, "", List.of("*"), List.of("api.example.com"),
                false);

        assertRefused(post("/token", "client_secret=${vault:provider-key}"), "the request body", "provider-key");
        assertRefused(post("/t", "a=${vault:other}&b=${vault:provider-key}"), "the request body", "other");
    }

    @Test
    @DisplayName("a value that cannot be read together with its permission is not sent")
    void unreadableRecord() throws Exception {
        given("provider-key", true, "api.example.com");
        doThrow(new SecretResolver.CredentialBindingUnavailableException("down", null)).when(secretResolver).resolveWithBinding(any(), any(),
                any());

        assertThrows(Exception.class, () -> execute(post("/token", "client_secret=${vault:provider-key}")));
        verify(request, never()).send();
    }

    @Test
    @DisplayName("a retry that would send the secret as data is not sent, and the attempt that was sent stays the result")
    void refusedRetryKeepsTheSentResult() throws Exception {
        Request config = post("/items", null);
        config.setHeaders(new LinkedHashMap<>(Map.of("X-Api-Key", "{prefix}${vault:provider-key}")));
        var retry = new RetryApiCallInstruction();
        retry.setMaxRetries(1);
        retry.setExponentialBackoffDelayInMillis(1);
        retry.setRetryOnHttpCodes(List.of(200));
        var postResponse = new HttpPostResponse();
        postResponse.setRetryApiCallInstruction(retry);
        ApiCall call = new ApiCall();
        call.setName("x");
        call.setSaveResponse(true);
        call.setResponseObjectName("items");
        call.setFireAndForget(false);
        call.setRequest(config);
        call.setPostResponse(postResponse);
        Map<String, Object> data = new HashMap<>(Map.of("prefix", ""));
        when(request.send()).thenAnswer(inv -> {
            data.put("prefix", "two words ");
            return response;
        });

        Map<String, Object> result = executor.execute(call, memory, data, SERVER);

        verify(request).send();
        assertEquals("ok", result.get("body"));
        String note = String.valueOf(result.get("retryNotSent"));
        assertTrue(note.contains("was sent") && !note.contains("vault:"), note);
    }

    @Test
    @DisplayName("under warn the call is sent")
    void warnSends() throws Exception {
        executor.vaultDataPlacement = new VaultDataPlacement(secretProvider, "warn");
        execute(post("/token", "client_secret=${vault:provider-key}"));
        verify(request).setBodyEntity(eq("client_secret=" + VALUE), any(), any());
        verify(request).send();
    }
}
