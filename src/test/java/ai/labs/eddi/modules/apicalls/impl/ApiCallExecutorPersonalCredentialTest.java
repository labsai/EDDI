/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.apicalls.impl;

import ai.labs.eddi.configs.apicalls.model.ApiCall;
import ai.labs.eddi.configs.apicalls.model.Request;
import ai.labs.eddi.configs.connections.model.Binding;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.connections.ConnectionResolver;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.httpclient.IHttpClient;
import ai.labs.eddi.engine.runtime.IRuntime;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.CallerIdentityResolver;
import ai.labs.eddi.secrets.SecretResolver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Which configured calls carry one person's credential, before any is sent. */
@DisplayName("ApiCallExecutor — calls that carry a personal credential")
class ApiCallExecutorPersonalCredentialTest {

    private static final String SERVER = "https://api.example.com";

    private GlobalVariableResolver variables;
    private ConnectionResolver connections;
    private ApiCallExecutor executor;

    @BeforeEach
    void setUp() {
        variables = mock(GlobalVariableResolver.class);
        connections = mock(ConnectionResolver.class);
        var callerIdentity = mock(CallerIdentityResolver.class);
        executor = new ApiCallExecutor(mock(IHttpClient.class), mock(IJsonSerialization.class), mock(IRuntime.class), mock(PrePostUtils.class),
                variables, mock(SecretResolver.class), callerIdentity, mock(CallerIdentityContext.class), new RequestRedactor(callerIdentity),
                connections, false, 30_000L, 2_000_000);
    }

    private static ApiCall callWithHeader(String value) {
        var request = new Request();
        request.setPath("/orders");
        request.setHeaders(Map.of("Authorization", value));
        var call = new ApiCall();
        call.setName("orders");
        call.setRequest(request);
        return call;
    }

    private boolean personal(String headerValue) {
        return executor.carriesPersonalCredential(callWithHeader(headerValue), SERVER);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Bearer ${caller:token}", "${caller:userId}", "Bearer ${context:shopToken}"})
    @DisplayName("what the caller brings is personal")
    void callerReferences(String headerValue) {
        assertTrue(personal(headerValue));
    }

    @ParameterizedTest
    @EnumSource(Binding.class)
    @DisplayName("a connection is personal unless it is the deployment's own")
    void connectionBindings(Binding binding) {
        when(connections.bindingOf("${connection:shop}")).thenReturn(Optional.of(binding));

        assertEquals(binding != Binding.SERVICE, personal("${connection:shop}"));
    }

    @Test
    @DisplayName("a connection that is missing or cannot be read counts as personal")
    void unreadableConnection() {
        when(connections.bindingOf(contains("gone"))).thenReturn(Optional.empty());
        when(connections.bindingOf(contains("broken"))).thenThrow(new IllegalStateException("db"));

        assertTrue(personal("${connection:gone}"));
        assertTrue(personal("${connection:broken}"));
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

        assertFalse(personal("${vars:region}"));
        assertFalse(personal("${vars:service}"));
        assertTrue(personal("${vars:auth}"), "two variables deep");
        assertTrue(personal("${vars:unknown}"), "cannot be told");
    }

    @Test
    @DisplayName("the caller's id in the path, a query parameter or the body counts too")
    void callerIdOutsideAHeader() {
        ApiCall call = callWithHeader("Bearer ${vault:api-key}");
        assertFalse(executor.carriesPersonalCredential(call, SERVER), "a vault key is the deployment's");
        call.getRequest().setPath("/users/${caller:userId}");
        assertTrue(executor.carriesPersonalCredential(call, SERVER));

        call.getRequest().setPath("/users");
        call.getRequest().setQueryParams(Map.of("user", "${caller:userId}"));
        assertTrue(executor.carriesPersonalCredential(call, SERVER));

        call.getRequest().setQueryParams(Map.of("q", "{query}"));
        call.getRequest().setBody("{\"user\":\"${caller:userId}\"}");
        assertTrue(executor.carriesPersonalCredential(call, SERVER));
    }
}
