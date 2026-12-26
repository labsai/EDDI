/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.apicalls.impl;

import ai.labs.eddi.modules.properties.impl.SecretPropertyVault;

import ai.labs.eddi.configs.apicalls.model.ApiCall;
import ai.labs.eddi.configs.apicalls.model.BatchRequestBuildingInstruction;
import ai.labs.eddi.configs.apicalls.model.ForEachInstruction;
import ai.labs.eddi.configs.apicalls.model.HttpPreRequest;
import ai.labs.eddi.configs.apicalls.model.Request;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.agenttests.ToolMockRegistry;
import ai.labs.eddi.engine.httpclient.IHttpClient;
import ai.labs.eddi.engine.httpclient.IRequest;
import ai.labs.eddi.engine.httpclient.IResponse;
import ai.labs.eddi.engine.lifecycle.exceptions.LifecycleException;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import ai.labs.eddi.engine.memory.IDataFactory;
import ai.labs.eddi.engine.runtime.IRuntime;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.CallerIdentityResolver;
import ai.labs.eddi.modules.apicalls.impl.ToolArgumentBodyEscaper.ArgumentRefusedException;
import ai.labs.eddi.modules.templating.impl.ConfigReferenceNamespaceResolvers;
import ai.labs.eddi.modules.templating.impl.TemplatingEngine;
import ai.labs.eddi.secrets.SecretResolver;
import io.quarkus.qute.Engine;
import io.quarkus.qute.ValueResolver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * A model-supplied tool argument must not be able to change WHICH endpoint an
 * httpcall hits.
 * <p>
 * LLM tool arguments are merged into the template data as top-level entries
 * ({@code HttpCallToolsProvider#safeTemplateMerge}) and substituted into path
 * templates such as {@code /agentstore/agents/{id}}. Without encoding, a value
 * of {@code ../../secretstore/secrets/default/key} rewrites the target path.
 * That matters most for the Platform Operator: its gate classifies on the
 * CONFIGURED endpoint, and read endpoints are exempt from approval, so a GET
 * tool steered to a different same-host GET would execute with no human in the
 * loop, carrying whatever Authorization the config resolves.
 * <p>
 * These tests use a REAL Qute engine and a REAL {@link PrePostUtils} — mocking
 * {@code templateValues} (as the sibling executor tests do) would step over the
 * very substitution under test.
 */
class ApiCallExecutorPathEncodingTest {

    private static final long DEFAULT_TIMEOUT_MILLIS = 30_000L;
    private static final int DEFAULT_MAX_RESPONSE_SIZE = 2_000_000;

    private IHttpClient httpClient;
    private ApiCallExecutor executor;
    private IConversationMemory memory;
    private IRequest mockRequest;
    private IRuntime runtime;
    private GlobalVariableResolver globalVariableResolver;

    @BeforeEach
    void setUp() throws Exception {
        httpClient = mock(IHttpClient.class);
        var jsonSerialization = mock(IJsonSerialization.class);
        runtime = mock(IRuntime.class);
        var secretResolver = mock(SecretResolver.class);
        var callerIdentityResolver = mock(CallerIdentityResolver.class);
        var callerIdentityContext = mock(CallerIdentityContext.class);
        when(callerIdentityContext.propagate(any(Callable.class))).thenAnswer(inv -> inv.getArgument(0));
        globalVariableResolver = mock(GlobalVariableResolver.class);

        when(secretResolver.resolveValue(anyString(), any())).thenAnswer(inv -> inv.getArgument(0));
        when(globalVariableResolver.resolveValue(anyString())).thenAnswer(inv -> inv.getArgument(0));
        when(callerIdentityResolver.resolveValue(anyString(), any())).thenAnswer(inv -> inv.getArgument(0));
        when(callerIdentityResolver.redactCallerToken(anyString(), anyString())).thenAnswer(inv -> inv.getArgument(0));

        // Real templating: the point of these tests.
        var realEngine = Engine.builder().addDefaults().strictRendering(false)
                .addNamespaceResolver(new ConfigReferenceNamespaceResolvers.GlobalVariable())
                // two of EDDI's string functions, which Quarkus generates at build time
                .addValueResolver(ValueResolver.builder().applyToBaseClass(String.class).applyToName("toLowerCase")
                        .resolveSync(ctx -> ((String) ctx.getBase()).toLowerCase()).build())
                .addValueResolver(ValueResolver.builder().applyToBaseClass(String.class).applyToName("replace")
                        .resolveSync(ctx -> ((String) ctx.getBase()).replace("%2E", ".")).build())
                .build();
        var prePostUtils = new PrePostUtils(jsonSerialization, new TemplatingEngine(realEngine), mock(IDataFactory.class),
                mock(SecretPropertyVault.class));

        executor = new ApiCallExecutor(httpClient, jsonSerialization, runtime, prePostUtils, globalVariableResolver,
                secretResolver, callerIdentityResolver, callerIdentityContext, new RequestRedactor(callerIdentityResolver),
                null, false, DEFAULT_TIMEOUT_MILLIS, DEFAULT_MAX_RESPONSE_SIZE);

        memory = mock(IConversationMemory.class);
        when(memory.getCurrentStep()).thenReturn(mock(IWritableConversationStep.class));

        mockRequest = mock(IRequest.class);
        var mockResponse = mock(IResponse.class);
        when(mockRequest.toMap()).thenReturn(new HashMap<>());
        when(httpClient.newRequest(any(URI.class), any())).thenReturn(mockRequest);
        when(mockRequest.send()).thenReturn(mockResponse);
        when(mockRequest.setBodyEntity(any(), any(), any())).thenReturn(mockRequest);
        when(mockRequest.setHttpHeader(any(), any())).thenReturn(mockRequest);
        when(mockRequest.setQueryParam(any(), any())).thenReturn(mockRequest);
        when(mockResponse.getHttpCode()).thenReturn(200);
        when(mockResponse.getContentAsString()).thenReturn("{}");
        when(mockResponse.getHttpHeader()).thenReturn(new HashMap<>());
    }

    private URI executeWithId(String idValue) throws Exception {
        var call = new ApiCall();
        call.setName("readAgent");
        call.setSaveResponse(false);
        call.setFireAndForget(false);
        var request = new Request();
        request.setPath("/agentstore/agents/{id}");
        request.setMethod("GET");
        call.setRequest(request);

        Map<String, Object> templateData = new HashMap<>();
        templateData.put("id", idValue);

        executor.execute(call, memory, templateData, "http://localhost:7070");

        var captor = ArgumentCaptor.forClass(URI.class);
        verify(httpClient).newRequest(captor.capture(), any());
        return captor.getValue();
    }

    /**
     * Assertions use {@link URI#getRawPath()}, never {@code getPath()}:
     * {@code getPath()} percent-DECODES, so it reports the attacker's original
     * string and reads like a failure even when the wire format is correctly
     * encoded. What travels on the wire — and what the receiving server routes on —
     * is the raw form.
     */
    @Test
    @DisplayName("a traversal argument cannot escape its path segment")
    void traversalArgumentStaysWithinItsSegment() throws Exception {
        URI uri = executeWithId("../../secretstore/secrets/default/masterkey");

        assertFalse(uri.getRawPath().contains("/secretstore/"),
                "the argument rewrote the endpoint — resolved to: " + uri);
        assertEquals("/agentstore/agents/", uri.getRawPath().substring(0, "/agentstore/agents/".length()),
                "the call must still target the configured endpoint, got: " + uri);
        assertEquals(3, uri.getRawPath().chars().filter(c -> c == '/').count(),
                "the substituted value must remain a single path segment: " + uri);
        // normalize() removes dot segments from the raw path, without decoding.
        assertEquals(uri.getRawPath(), uri.normalize().getRawPath(),
                "the path collapsed a level once normalized: " + uri.normalize());
    }

    @Test
    @DisplayName("a query/fragment argument cannot rewrite the query or truncate the URL")
    void queryAndFragmentArgumentsAreEncoded() throws Exception {
        URI uri = executeWithId("abc?admin=true#x");

        assertNull(uri.getRawQuery(), "the argument injected a query string: " + uri);
        assertNull(uri.getRawFragment(), "the argument injected a fragment: " + uri);
        assertTrue(uri.toString().contains("%3F"), "'?' must be percent-encoded, got: " + uri);
        assertTrue(uri.toString().contains("%23"), "'#' must be percent-encoded, got: " + uri);
    }

    @Test
    @DisplayName("ordinary identifiers round-trip unchanged")
    void ordinaryIdentifiersAreUntouched() throws Exception {
        URI uri = executeWithId("6a7d818a524a6102900dea0f");

        assertEquals("http://localhost:7070/agentstore/agents/6a7d818a524a6102900dea0f", uri.toString());
    }

    // ==================== dot segments ====================

    private ApiCall callTo(String path) {
        var call = new ApiCall();
        call.setName("readAgent");
        call.setSaveResponse(false);
        call.setFireAndForget(false);
        var request = new Request();
        request.setPath(path);
        request.setMethod("GET");
        call.setRequest(request);
        return call;
    }

    /** Template data as the LLM tool path hands it over. */
    private static Map<String, Object> toolArguments(Map<String, Object> arguments) {
        Map<String, Object> data = new HashMap<>(arguments);
        data.put(ToolMockRegistry.TOOL_PATH_MARKER, Boolean.TRUE);
        return data;
    }

    private URI sentTo(String path, Map<String, Object> arguments) throws Exception {
        clearInvocations(httpClient);
        executor.execute(callTo(path), memory, toolArguments(arguments), "http://localhost:7070");
        var captor = ArgumentCaptor.forClass(URI.class);
        verify(httpClient).newRequest(captor.capture(), any());
        return captor.getValue();
    }

    private ArgumentRefusedException refused(String path, Map<String, Object> arguments) {
        return assertThrows(ArgumentRefusedException.class,
                () -> executor.execute(callTo(path), memory, toolArguments(arguments), "http://localhost:7070"), path + " " + arguments);
    }

    @Test
    @DisplayName("a value that makes a path segment '.' or '..' is refused and no request is sent")
    void dotSegmentValueSendsNothing() {
        refused("/agents/{id}/versions", Map.of("id", ".."));
        refused("/agents/{id}", Map.of("id", "."));
        refused("/agents/{id}?full=true", Map.of("id", ".."));
        refused("/agents/{properties.id}", Map.of("properties", Map.of("id", "..")));
        // put together from several values, or from literal text and a value
        refused("/agents/{a}{b}", Map.of("a", ".", "b", "."));
        refused("/agents/.{a}", Map.of("a", "."));
        refused("/agents/{a}.", Map.of("a", "."));
        refused("/agents/%{a}{b}", Map.of("a", "2E", "b", "."));
        refused("/agents/{a.toLowerCase()}", Map.of("a", ".."));
        refused("/agents/{a.replace('%2E', '.')}", Map.of("a", ".."));
        refused("/agents/{a};v=1", Map.of("a", ".."));
        // a literal '..' elsewhere does not cover the value's own
        refused("/agents/%2E%2E/{a}", Map.of("a", ".."));

        verifyNoInteractions(httpClient);
    }

    @Test
    @DisplayName("a value the template rewrites after encoding is recognised in every spelling")
    void rewrittenDotSegments() {
        String base = "https://api.example.com:8443/agents/";
        for (String sent : List.of("..", "%2e%2E", ".%2e", "%2E.")) {
            assertEquals("..", RenderedPathSegments.substitutedDotSegment(base + "{a.toLowerCase()}/x", base + sent + "/x"), sent);
        }
        assertEquals(".", RenderedPathSegments.substitutedDotSegment(base + "{a}", base + "%2e"));
        assertNull(RenderedPathSegments.substitutedDotSegment(base + "{a}", base + "%252E%252E"));
        assertNull(RenderedPathSegments.substitutedDotSegment(base + "{a}", base + "%2E%2E%2E"));
    }

    @Test
    @DisplayName("the refusal names the placeholder and what to use, and no rendered value")
    void dotSegmentRefusalMessage() {
        String message = refused("/agents/{id}/{other}", Map.of("id", "..", "other", "s3cr3t-value")).getMessage();

        assertTrue(message.contains("{id}"), message);
        assertTrue(message.contains("'..'"), message);
        assertTrue(message.contains("name or id"), message);
        assertFalse(message.contains("s3cr3t-value"), message);
    }

    @Test
    @DisplayName("values that only contain dots, and segments the author wrote, are sent as before")
    void otherDotsAreSent() throws Exception {
        for (String value : List.of("6.2.0", "..name", "a..b", "...", ".hidden", "v1.")) {
            assertEquals("/agents/" + value, sentTo("/agents/{id}", Map.of("id", value)).getPath(), value);
        }
        // reads as the text %2E%2E after one decoding
        assertEquals("/agents/%252E%252E", sentTo("/agents/{id}", Map.of("id", "%2E%2E")).getRawPath());
        assertEquals("/agents/", sentTo("/agents/{id}", Map.of("id", "")).getRawPath());
        assertEquals("/a/../b/x", sentTo("/a/../b/{id}", Map.of("id", "x")).getRawPath());
        assertEquals("/a/%2E%2E/b/x", sentTo("/a/%2E%2E/b/{id}", Map.of("id", "x")).getRawPath());
        assertEquals("/a/../b/x", sentTo("/a/{#if up}../{/if}b/{id}", Map.of("id", "x", "up", true)).getRawPath());
        assertEquals("p=../%2E%2E", sentTo("/a?p=../{id}", Map.of("id", "..")).getRawQuery());
    }

    @Test
    @DisplayName("a dot segment inside a global variable is the operator's text; a value next to a variable is not")
    void globalVariablesInThePath() throws Exception {
        when(globalVariableResolver.resolveValue(anyString()))
                .thenAnswer(inv -> inv.<String>getArgument(0).replace("${vars:base}", "x/../y").replace("${vars:suffix}", "/v1"));

        assertEquals("/x/../y/1", sentTo("/${vars:base}/{id}", Map.of("id", "1")).getRawPath());
        clearInvocations(httpClient);
        refused("/agents/{id}${vars:suffix}", Map.of("id", ".."));
        verifyNoInteractions(httpClient);
    }

    @Test
    @DisplayName("resolve() refuses what execute() refuses, so no approval is asked for it")
    void resolveRefusesTheSameValue() {
        assertThrows(ArgumentRefusedException.class,
                () -> executor.resolve(callTo("/agents/{id}"), memory, toolArguments(Map.of("id", "..")), "http://localhost:7070"));
        verifyNoInteractions(httpClient);
    }

    @Test
    @DisplayName("a call a behavior rule triggers fails its step like any request that cannot be built")
    void ruleTriggeredCallFailsItsStep() {
        var failure = assertThrows(LifecycleException.class,
                () -> executor.execute(callTo("/agents/{id}"), memory, new HashMap<>(Map.of("id", "..")), "http://localhost:7070"));

        assertTrue(failure.getMessage().contains("{id}"), failure.getMessage());
        verifyNoInteractions(httpClient);
    }

    @Test
    @DisplayName("a batch with one such value sends none of its requests")
    void batchIsRefusedBeforeAnythingIsSent() {
        var batch = new BatchRequestBuildingInstruction();
        batch.setPathToTargetArray("ids");
        batch.setIterationObjectName("id");
        var preRequest = new HttpPreRequest();
        preRequest.setBatchRequests(batch);
        var call = callTo("/agents/{id}");
        call.setFireAndForget(true);
        call.setPreRequest(preRequest);

        assertThrows(ArgumentRefusedException.class,
                () -> executor.execute(call, memory, toolArguments(Map.of("ids", List.of("a", ".."))), "http://localhost:7070"));
        // triggered by a rule
        assertThrows(LifecycleException.class,
                () -> executor.execute(call, memory, new HashMap<>(Map.of("ids", List.of("a", ".."))), "http://localhost:7070"));
        verifyNoInteractions(runtime);
        verify(mockRequest, never()).setQueryParam(any(), any());
    }

    @Test
    @DisplayName("forEach: a tool call is refused as a whole, a rule's other items are still sent")
    void forEachItems() throws Exception {
        var forEach = new ForEachInstruction();
        forEach.setPathToTargetArray("ids");
        var call = callTo("/agents/{item}");
        call.setForEach(forEach);

        assertThrows(ArgumentRefusedException.class,
                () -> executor.execute(call, memory, toolArguments(Map.of("ids", List.of("a", ".."))), "http://localhost:7070"));
        verify(mockRequest, never()).send();

        executor.execute(call, memory, new HashMap<>(Map.of("ids", List.of("a", "..", "b"))), "http://localhost:7070");
        verify(mockRequest, times(2)).send();
    }

    // ==================== nested (conversation-state) values ====================

    /**
     * The encoding cannot stop at tool arguments. A conversation property is
     * routinely captured FROM user input — {@code PropertySetterTask} with
     * {@code valueString: "{memory.current.input}"} is the documented slot-filling
     * pattern — so a path of {@code /agentstore/agents/{properties.agentId}}
     * substitutes whatever the user typed. Who authored the template is not who
     * controls the value.
     */
    @Test
    @DisplayName("a nested conversation property cannot escape its path segment either")
    void nestedPropertyIsEncoded() throws Exception {
        var call = new ApiCall();
        call.setName("readAgent");
        call.setSaveResponse(false);
        call.setFireAndForget(false);
        var request = new Request();
        request.setPath("/agentstore/agents/{properties.agentId}");
        request.setMethod("GET");
        call.setRequest(request);

        Map<String, Object> templateData = new HashMap<>();
        templateData.put("properties", Map.of("agentId", "../../secretstore/secrets/default/masterkey"));

        executor.execute(call, memory, templateData, "http://localhost:7070");

        var captor = ArgumentCaptor.forClass(URI.class);
        verify(httpClient).newRequest(captor.capture(), any());
        URI uri = captor.getValue();

        assertFalse(uri.getRawPath().contains("/secretstore/"),
                "a user-captured property rewrote the endpoint — resolved to: " + uri);
        assertEquals(3, uri.getRawPath().chars().filter(c -> c == '/').count(),
                "the substituted property must remain a single path segment: " + uri);
    }

    /**
     * Neither a number nor a boolean can render a {@code /}, {@code ?} or {@code #}
     * via {@code toString()}, so encoding them would only mangle legitimate output.
     */
    @Test
    @DisplayName("non-String scalars pass through untouched")
    void nonStringScalarsAreLeftAlone() {
        assertEquals(42, ApiCallExecutor.encodePathValue(42, 0));
        assertEquals(true, ApiCallExecutor.encodePathValue(true, 0));
    }

    /**
     * The depth bound exists so a pathological or self-referential structure cannot
     * turn a request into a stack overflow. Past the ceiling a container is
     * replaced by an empty one (fail closed), see
     * {@link #nothingUnencodedPastTheDepthCeiling()}.
     */
    @Test
    @DisplayName("recursion is depth-bounded and terminates on a self-referential map")
    void recursionIsDepthBounded() {
        var selfReferential = new HashMap<String, Object>();
        selfReferential.put("self", selfReferential);
        selfReferential.put("value", "../escape");

        assertDoesNotThrow(() -> ApiCallExecutor.encodePathValue(selfReferential, 0),
                "a cyclic template structure must not blow the stack");
    }

    /**
     * A string nested deeper than the ceiling used to reach the path unencoded —
     * the container was passed through as it was.
     */
    @Test
    @DisplayName("no string reaches the path unencoded, however deep it is nested")
    void nothingUnencodedPastTheDepthCeiling() {
        Object nested = new HashMap<>(Map.of("leaf", "../../admin?x=1#f"));
        for (int i = 0; i < ApiCallExecutor.MAX_PATH_VIEW_DEPTH + 2; i++) {
            nested = new HashMap<>(Map.of("n", i % 2 == 0 ? nested : List.of(nested)));
        }

        String encoded = String.valueOf(ApiCallExecutor.encodePathValue(nested, 0));

        assertFalse(encoded.contains("../"), encoded);
        assertFalse(encoded.contains("?x=1"), encoded);
    }

    // ==================== the encoder itself ====================

    @Test
    void encodePathSegment_leavesUnreservedAlone() {
        assertEquals("abcXYZ019-_~", ApiCallExecutor.encodePathSegment("abcXYZ019-_~"));
    }

    @Test
    void encodePathSegment_encodesSeparatorsAndDots() {
        assertEquals("%2E%2E", ApiCallExecutor.encodePathSegment(".."));
        assertEquals("a%2Fb", ApiCallExecutor.encodePathSegment("a/b"));
        assertEquals("a%3Fb", ApiCallExecutor.encodePathSegment("a?b"));
        assertEquals("a%23b", ApiCallExecutor.encodePathSegment("a#b"));
    }

    @Test
    @DisplayName("multi-byte characters are encoded per UTF-8 byte")
    void encodePathSegment_encodesUtf8PerByte() {
        assertEquals("%C3%A4", ApiCallExecutor.encodePathSegment("ä"));
        assertEquals("%E2%82%AC", ApiCallExecutor.encodePathSegment("€"));
    }
}
