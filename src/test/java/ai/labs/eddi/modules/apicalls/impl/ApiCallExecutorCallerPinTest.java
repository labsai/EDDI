/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.apicalls.impl;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import ai.labs.eddi.engine.security.CallerIdentity;
import ai.labs.eddi.configs.apicalls.model.ApiCall;
import ai.labs.eddi.configs.apicalls.model.Request;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.httpclient.IHttpClient;
import ai.labs.eddi.engine.httpclient.IRequest;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import ai.labs.eddi.engine.memory.IDataFactory;
import ai.labs.eddi.engine.runtime.IRuntime;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.CallerIdentityResolver;
import ai.labs.eddi.modules.properties.impl.SecretPropertyVault;
import ai.labs.eddi.modules.templating.impl.CallerNamespaceResolver;
import ai.labs.eddi.modules.templating.impl.ConfigReferenceNamespaceResolvers;
import ai.labs.eddi.modules.templating.impl.TemplatingEngine;
import ai.labs.eddi.secrets.SecretResolver;
import io.quarkus.qute.Engine;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * rt681 hitl F2: the HITL pin of an httpcall that carries the caller's
 * identity. An approved call runs as its approver, who is routinely not the
 * user whose turn raised the pause, so a header resolved from
 * {@code ${caller:userId}} read the owner's id at gate time and the approver's
 * at the re-check — and every cross-user approval was refused as "the request
 * changed after it was approved". The pin binds what the request does, not
 * whose identity it carries.
 */
class ApiCallExecutorCallerPinTest {

    private ApiCallExecutor executor;
    private IConversationMemory memory;
    private String currentUser;

    @BeforeEach
    void setUp() throws Exception {
        var httpClient = mock(IHttpClient.class);
        var jsonSerialization = mock(IJsonSerialization.class);
        var secretResolver = mock(SecretResolver.class);
        var callerIdentityResolver = mock(CallerIdentityResolver.class);
        var globalVariableResolver = mock(GlobalVariableResolver.class);
        when(secretResolver.resolveValue(anyString(), any())).thenAnswer(inv -> inv.getArgument(0));
        when(globalVariableResolver.resolveValue(anyString())).thenAnswer(inv -> inv.getArgument(0));
        when(callerIdentityResolver.resolveValue(anyString(), any()))
                .thenAnswer(inv -> ((String) inv.getArgument(0)).replace("${caller:userId}", currentUser));
        when(callerIdentityResolver.redactCallerToken(anyString(), anyString())).thenAnswer(inv -> inv.getArgument(0));
        var engine = Engine.builder().addDefaults().strictRendering(false)
                .addNamespaceResolver(new CallerNamespaceResolver())
                .addNamespaceResolver(new ConfigReferenceNamespaceResolvers.Vault())
                .addNamespaceResolver(new ConfigReferenceNamespaceResolvers.GlobalVariable())
                .build();
        var prePostUtils = new PrePostUtils(jsonSerialization, new TemplatingEngine(engine), mock(IDataFactory.class),
                mock(SecretPropertyVault.class));
        memory = mock(IConversationMemory.class);
        when(memory.getCurrentStep()).thenReturn(mock(IWritableConversationStep.class));

        when(httpClient.newRequest(any(URI.class), any())).thenAnswer(inv -> {
            lastRequest = recordingRequest(inv.getArgument(0));
            return lastRequest;
        });

        executor = new ApiCallExecutor(httpClient, jsonSerialization, mock(IRuntime.class), prePostUtils, globalVariableResolver,
                secretResolver, callerIdentityResolver, mock(CallerIdentityContext.class), new RequestRedactor(callerIdentityResolver), null,
                false, 30_000L, 2_000_000);
    }

    /** The request the executor built last: what would go out. */
    private IRequest lastRequest;

    /** A request whose toMap() reports what was set on it, as the real one does. */
    private static IRequest recordingRequest(URI uri) {
        var request = mock(IRequest.class);
        Map<String, Object> headers = new LinkedHashMap<>();
        Map<String, List<String>> query = new LinkedHashMap<>();
        doAnswer(inv -> {
            headers.put(inv.getArgument(0), inv.getArgument(1));
            return request;
        }).when(request).setHttpHeader(anyString(), any());
        doAnswer(inv -> {
            query.put(inv.getArgument(0), List.of((String) inv.getArgument(1)));
            return request;
        }).when(request).setQueryParam(anyString(), any());
        when(request.toMap()).thenAnswer(inv -> {
            Map<String, Object> map = new HashMap<>();
            map.put(IRequest.KEY_METHOD, "GET");
            map.put(IRequest.KEY_URI, uri.toString());
            map.put(IRequest.KEY_HEADERS, new LinkedHashMap<>(headers));
            map.put(IRequest.KEY_QUERY_PARAMS, new LinkedHashMap<>(query));
            return map;
        });
        return request;
    }

    private static ApiCall call(String callerHeader, String staticHeader) {
        var call = new ApiCall();
        call.setName("hdruser");
        call.setSaveResponse(false);
        call.setFireAndForget(false);
        var req = new Request();
        req.setPath("/hdruser");
        req.setMethod("GET");
        req.setHeaders(new LinkedHashMap<>(Map.of("X-Caller", callerHeader, "X-Static", staticHeader)));
        req.setQueryParams(new LinkedHashMap<>(Map.of("who", "${caller:userId}")));
        call.setRequest(req);
        return call;
    }

    private ResolvedRequest resolveAs(String user, ApiCall call) throws Exception {
        currentUser = user;
        return executor.resolve(call, memory, new HashMap<>(), "http://sink.example:8080");
    }

    @Test
    @DisplayName("the owner's gate-time pin and the approver's re-check of a ${caller:userId} call agree")
    void callerIdentityDoesNotChangeThePin() throws Exception {
        var call = call("${caller:userId}", "a");
        ResolvedRequest atGate = resolveAs("user", call);
        ResolvedRequest atApproval = resolveAs("he-approver", call);

        assertNotNull(atGate.fingerprint());
        assertEquals(atGate.fingerprint(), atApproval.fingerprint());
        // The approver is shown what the call carries, not the owner's id.
        assertEquals("${caller:userId}", atGate.headers().get("x-caller"), String.valueOf(atGate.headers()));
        assertEquals("${caller:userId}", String.valueOf(atGate.queryParams().get("who")), String.valueOf(atGate.queryParams()));
    }

    @Test
    @DisplayName("a ${caller:userId} query value does not change the pin either")
    void callerIdentityInAQueryValueDoesNotChangeThePin() throws Exception {
        var call = call("static", "a");
        assertEquals(resolveAs("user", call).fingerprint(), resolveAs("he-approver", call).fingerprint());
    }

    @Test
    @DisplayName("everything else in the request is still pinned")
    void otherChangesStillChangeThePin() throws Exception {
        ResolvedRequest atGate = resolveAs("user", call("${caller:userId}", "a"));

        assertNotEquals(atGate.fingerprint(), resolveAs("user", call("${caller:userId}", "b")).fingerprint(), "a static header");
        assertNotEquals(atGate.fingerprint(), resolveAs("user", call("prefix ${caller:userId}", "a")).fingerprint(),
                "the text around the reference");
    }

    private static ApiCall callWithHeader(String name, String value) {
        var call = call("static", "a");
        call.getRequest().getHeaders().put(name, value);
        return call;
    }

    /**
     * The header the engine adds while somebody other than the owner approved is
     * known only at the resume. It is no part of what the approval is pinned to, so
     * the non-owner's re-check agrees with the pin from the gate, as the owner's
     * does.
     */
    @Test
    @DisplayName("a non-owner's approval and the owner's own both match the pin from the gate")
    void theCallerlessHeaderDoesNotChangeThePin() throws Exception {
        var call = call("static", "a");
        var identities = new CallerIdentityContext(null, null);
        var approver = new CallerIdentity("approver-token", "approver", "https://eddi.example:443");

        ResolvedRequest atGate = resolveAs("user", call);
        ResolvedRequest byNonOwner = identities.withApprover(approver, () -> resolveAs("approver", call)).call();
        ResolvedRequest byOwner = resolveAs("user", call);

        assertNotNull(atGate.fingerprint());
        assertEquals(atGate.fingerprint(), byNonOwner.fingerprint(), "the request is the one that was approved");
        assertEquals(atGate.fingerprint(), byOwner.fingerprint());
        assertFalse(byNonOwner.headers().keySet().stream().anyMatch(CallerIdentityContext.STARTED_TURNS_CALLERLESS_HEADER::equalsIgnoreCase),
                String.valueOf(byNonOwner.headers()));
    }

    @Test
    @DisplayName("a configured header of the engine's name is never sent, so it can neither get through nor carry a change")
    void aConfiguredCallerlessHeaderIsNeverSent() throws Exception {
        ResolvedRequest plain = resolveAs("user", call("static", "a"));
        ResolvedRequest configured = resolveAs("user", callWithHeader("x-eddi-started-turns-callerless", "anything"));

        // On the outgoing request itself, not on the preview the header is removed
        // from.
        @SuppressWarnings("unchecked")
        Map<String, Object> outgoing = (Map<String, Object>) lastRequest.toMap().get(IRequest.KEY_HEADERS);
        assertFalse(outgoing.keySet().stream().anyMatch(CallerIdentityContext.STARTED_TURNS_CALLERLESS_HEADER::equalsIgnoreCase),
                String.valueOf(outgoing));
        assertTrue(outgoing.containsKey("X-Static"), "the other configured headers go out: " + outgoing);

        assertEquals(plain.fingerprint(), configured.fingerprint(), "the request that goes out is the same one");
        // Any other header a configuration changes still changes the pin.
        assertNotEquals(plain.fingerprint(), resolveAs("user", callWithHeader("X-Other", "anything")).fingerprint());
    }
}
