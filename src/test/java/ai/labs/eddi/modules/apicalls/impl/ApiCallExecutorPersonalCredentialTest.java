/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.apicalls.impl;

import ai.labs.eddi.configs.apicalls.model.ApiCall;
import ai.labs.eddi.configs.apicalls.model.BatchRequestBuildingInstruction;
import ai.labs.eddi.configs.apicalls.model.ForEachInstruction;
import ai.labs.eddi.configs.apicalls.model.HttpPreRequest;
import ai.labs.eddi.configs.apicalls.model.Request;
import ai.labs.eddi.configs.connections.model.Binding;
import ai.labs.eddi.configs.properties.model.Property;
import ai.labs.eddi.configs.properties.model.Property.Scope;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.connections.ConnectionResolver;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.httpclient.IHttpClient;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.IDataFactory;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.runtime.IRuntime;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.CallerIdentityResolver;
import ai.labs.eddi.modules.apicalls.impl.IApiCallExecutor.ResultAudience;
import ai.labs.eddi.modules.properties.impl.SecretPropertyVault;
import ai.labs.eddi.modules.templating.impl.TemplatingEngine;
import ai.labs.eddi.secrets.SecretResolver;
import io.quarkus.qute.Engine;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Whose later calls the answer of a configured call may serve, before any is
 * sent.
 */
@DisplayName("ApiCallExecutor — whom the answer of a call may be kept for")
class ApiCallExecutorPersonalCredentialTest {

    private static final String SERVER = "https://api.example.com";

    private GlobalVariableResolver variables;
    private ConnectionResolver connections;
    private SecretResolver secrets;
    private ConversationMemory memory;
    private ApiCallExecutor executor;

    @BeforeEach
    void setUp() {
        variables = mock(GlobalVariableResolver.class);
        connections = mock(ConnectionResolver.class);
        secrets = mock(SecretResolver.class);
        when(secrets.resolveValue(contains("${vault:api-key}"), any())).thenReturn("Bearer sk-1");
        memory = new ConversationMemory("conv-1", "agent-1", 1, "alice");
        var callerIdentity = mock(CallerIdentityResolver.class);
        var templates = new TemplatingEngine(Engine.builder().addDefaults().strictRendering(false).build());
        var prePostUtils = new PrePostUtils(mock(IJsonSerialization.class), templates, mock(IDataFactory.class), mock(SecretPropertyVault.class));
        executor = new ApiCallExecutor(mock(IHttpClient.class), mock(IJsonSerialization.class), mock(IRuntime.class), prePostUtils,
                variables, secrets, callerIdentity, mock(CallerIdentityContext.class), new RequestRedactor(callerIdentity),
                connections, false, 30_000L, 2_000_000);
    }

    private static ApiCall callWithHeader(String value) {
        var request = new Request();
        request.setPath("/orders/{orderId}");
        request.setHeaders(Map.of("Authorization", value));
        var call = new ApiCall();
        call.setName("orders");
        call.setParameters(Map.of("orderId", "The order"));
        call.setRequest(request);
        return call;
    }

    private ResultAudience audience(ApiCall call) {
        return executor.resultAudience(call, SERVER, memory);
    }

    private ResultAudience withHeader(String headerValue) {
        return audience(callWithHeader(headerValue));
    }

    private void vaultedForTheUser(String name) {
        var property = new Property(name, "${vault:conv-1-" + name + "}", Scope.secret);
        property.setAutoVaulted(true);
        memory.getConversationProperties().put(name, property);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Bearer ${caller:token}", "${caller:userId}", "Bearer ${context:shopToken}"})
    @DisplayName("what the caller brings is personal")
    void callerReferences(String headerValue) {
        assertEquals(ResultAudience.NOBODY, withHeader(headerValue));
    }

    @ParameterizedTest
    @EnumSource(Binding.class)
    @DisplayName("a connection is personal unless it is the deployment's own")
    void connectionBindings(Binding binding) {
        when(connections.bindingOf("${connection:shop}")).thenReturn(Optional.of(binding));

        assertEquals(binding == Binding.SERVICE ? ResultAudience.AS_SCOPED : ResultAudience.NOBODY, withHeader("${connection:shop}"));
    }

    @Test
    @DisplayName("a connection that is missing or cannot be read counts as personal")
    void unreadableConnection() {
        when(connections.bindingOf(contains("gone"))).thenReturn(Optional.empty());
        when(connections.bindingOf(contains("broken"))).thenThrow(new IllegalStateException("db"));

        assertEquals(ResultAudience.NOBODY, withHeader("${connection:gone}"));
        assertEquals(ResultAudience.NOBODY, withHeader("${connection:broken}"));
    }

    @Test
    @DisplayName("a variable is judged by what it expands to")
    void behindAVariable() {
        var values = Map.of("${vars:region}", "eu", "${vars:service}", "${connection:service}", "${vars:auth}", "${vars:inner}", "${vars:inner}",
                "${connection:shop}");
        when(variables.resolveValueWithin(anyString(), anyInt()))
                .thenAnswer(inv -> values.getOrDefault(inv.<String>getArgument(0), inv.getArgument(0)));
        when(connections.bindingOf("${connection:service}")).thenReturn(Optional.of(Binding.SERVICE));
        when(connections.bindingOf("${connection:shop}")).thenReturn(Optional.of(Binding.PER_USER));

        assertEquals(ResultAudience.AS_SCOPED, withHeader("${vars:region}"));
        assertEquals(ResultAudience.AS_SCOPED, withHeader("${vars:service}"));
        assertEquals(ResultAudience.NOBODY, withHeader("${vars:auth}"), "two variables deep");
        assertEquals(ResultAudience.NOBODY, withHeader("${vars:unknown}"), "cannot be told");
    }

    @Test
    @DisplayName("the caller's id in the path, a query parameter or the body counts too")
    void callerIdOutsideAHeader() {
        ApiCall call = callWithHeader("Bearer ${vault:api-key}");
        assertEquals(ResultAudience.AS_SCOPED, audience(call), "a vault key is the deployment's");
        call.getRequest().setPath("/users/${caller:userId}");
        assertEquals(ResultAudience.NOBODY, audience(call));

        call.getRequest().setPath("/users");
        call.getRequest().setQueryParams(Map.of("user", "${caller:userId}"));
        assertEquals(ResultAudience.NOBODY, audience(call));

        call.getRequest().setQueryParams(Map.of("q", "{orderId}"));
        call.getRequest().setBody("{\"user\":\"${caller:userId}\"}");
        assertEquals(ResultAudience.NOBODY, audience(call));
    }

    @Test
    @DisplayName("a vault secret whose value names the caller is personal; one that cannot be read is too")
    void behindAVaultSecret() {
        when(secrets.resolveValue(contains("${vault:signed}"), any())).thenReturn("Bearer sk-1:${caller:userId}");
        when(secrets.resolveValue(eq("${vault:missing}"), any())).thenReturn("${vault:missing}");

        assertEquals(ResultAudience.NOBODY, withHeader("${vault:signed}"));
        assertEquals(ResultAudience.NOBODY, withHeader("${vault:missing}"));
        assertEquals(ResultAudience.AS_SCOPED, withHeader("Bearer ${vault:api-key}"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Bearer {properties.shopKey}", "{context.shopKey}", "Bearer {memory.current.input}", "{shopKey}",
            "{#if properties.shopKey}x{/if}"})
    @DisplayName("a header that reads the conversation is personal, whatever the value turns out to be")
    void headerFromTheConversation(String headerValue) {
        assertEquals(ResultAudience.NOBODY, withHeader(headerValue));
    }

    @Test
    @DisplayName("so is a query parameter with a credential's name")
    void credentialInTheQuery() {
        ApiCall call = callWithHeader("Bearer ${vault:api-key}");
        call.getRequest().setQueryParams(Map.of("api_key", "{context.shopKey}"));

        assertEquals(ResultAudience.NOBODY, audience(call));
    }

    @Test
    @DisplayName("a secret vaulted for the user is personal wherever the request names it")
    void aSecretVaultedForTheUser() {
        vaultedForTheUser("shopKey");

        assertEquals(ResultAudience.NOBODY, withHeader("Bearer {properties.shopKey}"));

        ApiCall inTheBody = callWithHeader("Bearer ${vault:api-key}");
        inTheBody.getRequest().setBody("{\"key\":\"{properties.shopKey}\"}");
        assertEquals(ResultAudience.NOBODY, audience(inTheBody));

        ApiCall inTheQuery = callWithHeader("Bearer ${vault:api-key}");
        inTheQuery.getRequest().setQueryParams(Map.of("q", "{properties.shopKey}"));
        assertEquals(ResultAudience.NOBODY, audience(inTheQuery));
    }

    @Test
    @DisplayName("other conversation data in the path, query or body: kept for the same user")
    void conversationDataOutsideACredential() {
        for (String template : new String[]{"{properties.city}", "{context.language}", "{userInfo.userId}", "{memory.current.input}"}) {
            ApiCall path = callWithHeader("Bearer ${vault:api-key}");
            path.getRequest().setPath("/orders/" + template);
            assertEquals(ResultAudience.SAME_USER, audience(path), template);

            ApiCall query = callWithHeader("Bearer ${vault:api-key}");
            query.getRequest().setQueryParams(Map.of("q", template));
            assertEquals(ResultAudience.SAME_USER, audience(query), template);

            ApiCall body = callWithHeader("Bearer ${vault:api-key}");
            body.getRequest().setBody("{\"q\":\"" + template + "\"}");
            assertEquals(ResultAudience.SAME_USER, audience(body), template);
        }
    }

    @Test
    @DisplayName("an ordinary call is cached as before: arguments, global variables, a vault key, a JSON body")
    void ordinaryCalls() {
        ApiCall call = callWithHeader("Bearer ${vault:api-key}");
        call.getRequest().setQueryParams(Map.of("q", "{orderId}", "region", "{vars.region}"));
        call.getRequest().setBody("{\"order\": \"{orderId}\", \"nested\": {\"region\": \"{vars.region}\"}}");
        assertEquals(ResultAudience.AS_SCOPED, audience(call));

        assertEquals(ResultAudience.AS_SCOPED, withHeader("{vars.accept}"));
        assertEquals(ResultAudience.AS_SCOPED, withHeader("{orderId}"), "an argument is part of the cache key");
        assertEquals(ResultAudience.AS_SCOPED, withHeader("application/json"));
    }

    private static ForEachInstruction forEach(String path, String element, String filter) {
        var forEach = new ForEachInstruction();
        forEach.setPathToTargetArray(path);
        forEach.setIterationObjectName(element);
        forEach.setTemplateFilterExpression(filter);
        return forEach;
    }

    /** One request per element, whose name is a declared argument's too. */
    private static ApiCall perElement(ForEachInstruction forEach) {
        ApiCall call = callWithHeader("Bearer ${vault:api-key}");
        call.setParameters(Map.of("item", "?", "orders", "?"));
        call.getRequest().setPath("/orders/{item.id}");
        call.setForEach(forEach);
        return call;
    }

    private static ApiCall batch(String path, String element, String filter) {
        var batch = new BatchRequestBuildingInstruction();
        batch.setPathToTargetArray(path);
        batch.setIterationObjectName(element);
        batch.setTemplateFilterExpression(filter);
        var preRequest = new HttpPreRequest();
        preRequest.setBatchRequests(batch);
        ApiCall call = perElement(null);
        call.setPreRequest(preRequest);
        return call;
    }

    @ParameterizedTest
    @ValueSource(strings = {"properties.orders", "memory.current.orders", "unknown", "orders+properties.orders", "orders.x-properties.y",
            "item-orders"})
    @DisplayName("a call repeated for elements of the conversation reads it, also under an argument's name")
    void repeatedForTheConversation(String path) {
        assertEquals(ResultAudience.SAME_USER, audience(perElement(forEach(path, "item", null))));
        assertEquals(ResultAudience.SAME_USER, audience(batch(path, "item", "")));

        ApiCall header = perElement(forEach(path, "item", null));
        header.getRequest().setHeaders(Map.of("Authorization", "Bearer {item.key}"));
        assertEquals(ResultAudience.NOBODY, audience(header));

        ApiCall variables = perElement(forEach(path, "vars", null));
        variables.getRequest().setHeaders(Map.of("Authorization", "Bearer {vars.key}"));
        assertEquals(ResultAudience.NOBODY, audience(variables), "the element hides the variables");
    }

    @Test
    @DisplayName("a call repeated for an argument's elements is cached as before, unless the filter reads the conversation")
    void repeatedForAnArgument() {
        assertEquals(ResultAudience.AS_SCOPED, audience(perElement(forEach("orders", "item", null))));
        assertEquals(ResultAudience.AS_SCOPED, audience(perElement(forEach("orders[0].lines", "item", "item.open && vars.region == 'eu'"))));
        assertEquals(ResultAudience.AS_SCOPED, audience(batch("orders", "item", "item.open")));

        assertEquals(ResultAudience.SAME_USER, audience(perElement(forEach("orders", "item", "item.owner == userInfo.userId"))));
        assertEquals(ResultAudience.SAME_USER, audience(batch("orders", "item", "item.owner == userInfo.userId")));
    }

    @Test
    @DisplayName("an argument a context entry stands in for, when the model leaves it out, may be the conversation's")
    void anArgumentWithAContextEntryOfItsName() {
        ApiCall call = callWithHeader("Bearer ${vault:api-key}");
        assertEquals(ResultAudience.AS_SCOPED, audience(call));

        memory.getCurrentStep().storeData(new Data<>("context:orderId", new Context(Context.ContextType.string, "o-1")));

        assertEquals(ResultAudience.SAME_USER, audience(call));
    }

    @Test
    @DisplayName("an escaped brace does not hide what the template reads")
    void behindAnEscapedBrace() {
        assertEquals(ResultAudience.NOBODY, withHeader("Bearer \\{! {properties.secret} !}"));
        assertEquals(ResultAudience.NOBODY, withHeader("\\{| {properties.secret} |}"));
        assertEquals(ResultAudience.NOBODY, withHeader("{!}{properties.secret}!}"));
    }

    @Test
    @DisplayName("an argument declared under one of the conversation's names is not one")
    void anArgumentNamedLikeTheConversation() {
        ApiCall call = callWithHeader("{context}");
        call.setParameters(Map.of("context", "?"));

        assertEquals(ResultAudience.NOBODY, audience(call));
    }
}
