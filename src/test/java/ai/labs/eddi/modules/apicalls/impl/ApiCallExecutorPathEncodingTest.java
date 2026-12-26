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
import ai.labs.eddi.modules.templating.impl.RuntimeTemplateEngineFactory;
import ai.labs.eddi.modules.templating.impl.TemplatingEngine;
import ai.labs.eddi.secrets.SecretResolver;
import io.quarkus.qute.Engine;
import io.quarkus.qute.ValueResolver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
 * of {@code ../../secretstore/secrets/default/key} rewrites the target path; it
 * is refused. That matters most for the Platform Operator: its gate classifies
 * on the CONFIGURED endpoint, and read endpoints are exempt from approval, so a
 * GET tool steered to a different same-host GET would execute with no human in
 * the loop, carrying whatever Authorization the config resolves.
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
        setUp(RuntimeTemplateEngineFactory.Settings.defaults());
    }

    private void setUp(RuntimeTemplateEngineFactory.Settings limits) throws Exception {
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
        var prePostUtils = new PrePostUtils(jsonSerialization, new TemplatingEngine(realEngine, limits), mock(IDataFactory.class),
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
    @DisplayName("a value with separators stays one path segment")
    void valueWithSeparatorsStaysWithinItsSegment() throws Exception {
        assertEquals("/agentstore/agents/a%2Fb%5Cc", executeWithId("a/b\\c").getRawPath());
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

    @ParameterizedTest
    @ValueSource(strings = {"../x", "..\\x", "/..", "x/../y", "./", "x/.", "..;x", "..;/x", "x/..;y/z", "..?x", "..#x", "..\0", ".. ", "..\t",
            "x/..\r\n/y",
            "../../secretstore/secrets/default/masterkey"})
    @DisplayName("a value with a separator is refused when one of its pieces is a dot segment")
    void dotSegmentBetweenSeparatorsOfAValue(String value) {
        refused("/agents/{id}/versions", Map.of("id", value));
        refused("/agents/{properties.id}", Map.of("properties", Map.of("id", value)));
        verifyNoInteractions(httpClient);
    }

    @Test
    @DisplayName("a value the template rewrites after encoding is recognised in every spelling")
    void rewrittenDotSegments() {
        String base = "https://api.example.com:8443/agents/";
        for (String sent : List.of("..", "%2e%2E", ".%2e", "%2E.")) {
            assertEquals("..", RenderedPathSegments.substitutedDotSegment(base + sent + "/x"), sent);
        }
        assertEquals(".", RenderedPathSegments.substitutedDotSegment(base + "%2e"));
        assertNull(RenderedPathSegments.substitutedDotSegment(base + "%252E%252E"));
        assertNull(RenderedPathSegments.substitutedDotSegment(base + "%2E%2E%2E"));
    }

    @Test
    @DisplayName("dot segments the author wrote are sent, wherever they stand in the template")
    void authoredDotSegments() throws Exception {
        String branches = "/a/{#if up}..{#else}x{/if}/{id}";
        assertEquals("/a/../1", sentTo(branches, Map.of("id", "1", "up", true)).getRawPath());
        assertEquals("/a/x/1", sentTo(branches, Map.of("id", "1", "up", false)).getRawPath());
        assertEquals("/a/..;v/b", sentTo("/a/..;{id}/b", Map.of("id", "v")).getRawPath());
        assertEquals("/a/%2e%2E/1", sentTo("/a/%2e%2E/{id}", Map.of("id", "1")).getRawPath());
        assertEquals("/a/../1", sentTo("/a{! it's a note !}/../{id}", Map.of("id", "1")).getRawPath());
        assertEquals("/a/../1", sentTo("/a/{|..|}/{id}", Map.of("id", "1")).getRawPath());
        assertEquals("/a/../../1", sentTo("/a/{#for x in xs}../{/for}{id}", Map.of("id", "1", "xs", List.of("p", "q"))).getRawPath());
    }

    @Test
    @DisplayName("an authored dot segment, sent or not, does not cover one made with a value")
    void authoredDotSegmentCoversNothing() {
        refused("/a/{#if up}../{/if}{id}/b", Map.of("id", "..", "up", false));
        refused("/a/{#if up}../{/if}{id}/b", Map.of("id", "..", "up", true));
        refused("/a/{#if up}../{/if}{id.replace('%2E', '.')}/b", Map.of("id", "..", "up", false));
        refused("/a/..;{id}/b", Map.of("id", "x/.."));
        // the author's dots, but the segment reads '..' only because of the value
        refused("/a/..{id}/b", Map.of("id", ""));
        refused("/a/{|..|}/{id}/b", Map.of("id", ".."));
        refused("/a/{id}/b", Map.of("id", "..\0x"));
        refused("/a/{#for x in xs}../{x}/{/for}b", Map.of("xs", List.of("p", "..")));
        // a default inside the expression counts as its value
        refused("/a/{id ?: '..'}/b", Map.of());
        verifyNoInteractions(httpClient);
    }

    @Test
    @DisplayName("the characters that mark the author's dots are encoded in a value")
    void markCharactersInAValue() throws Exception {
        for (String marks : List.of("\uE000\uE000", "\uE001\uE002", "\uE003\uE000")) {
            String sent = RenderedPathSegments.unmark(RenderedPathSegments.marksIn("/a/x/" + marks + "/b"));
            assertTrue(sent.startsWith("/a/x/%EE%80%8"), sent + ": also in a text that reached the path as it is");
        }
        assertEquals("/a/%EE%80%80%EE%80%80/b", sentTo("/a/{id}/b", Map.of("id", "\uE000\uE000")).getRawPath());
    }

    @Test
    @DisplayName("the same characters in the author's own text are kept, encoded, and are no dots")
    void markCharactersInTheTemplate() throws Exception {
        assertEquals("/a/%EE%80%80%EE%80%80/1", sentTo("/a/\uE000\uE000/{id}", Map.of("id", "1")).getRawPath());
        assertEquals("/a/x%EE%80%83y%EE%80%81%EE%80%82/1", sentTo("/a/x\uE003y\uE001\uE002/{id}", Map.of("id", "1")).getRawPath());
    }

    @Test
    @DisplayName("the marks do not count against the engine's output limit, and the check holds without them")
    void outputLimit() throws Exception {
        var defaults = RuntimeTemplateEngineFactory.Settings.defaults();
        setUp(new RuntimeTemplateEngineFactory.Settings(24, defaults.maxIterations(), defaults.strictRendering(), defaults.removeStandaloneLines(),
                defaults.iterationMetadataPrefix(), defaults.timeoutMillis()));

        assertEquals("/a/v1.0/x.json", sentTo("/a/v1.0/{id}.json", Map.of("id", "x")).getRawPath());
        clearInvocations(httpClient);
        refused("/a/v1.0/{id}/b", Map.of("id", ".."));
        assertThrows(LifecycleException.class, () -> sentTo("/a/{id}", Map.of("id", "x".repeat(30))), "over the limit by itself");
        verifyNoInteractions(httpClient);
    }

    @Test
    @DisplayName("text in any collection is encoded")
    void collectionsInThePath() throws Exception {
        assertEquals("/agents/a%2Fb", sentTo("/agents/{#each ids}{it}{/each}", Map.of("ids", Set.of("a/b"))).getRawPath());
        assertEquals("/agents/a%2Fb", sentTo("/agents/{id}", Map.of("id", new StringBuilder("a/b"))).getRawPath());
        assertEquals("/agents/a%2Fb", sentTo("/agents/{#each ids}{it}{/each}", Map.of("ids", new String[]{"a/b"})).getRawPath());
    }

    @Test
    @DisplayName("an error in the path template quotes it as it was written")
    void templateErrorShowsNoMarks() {
        String message = messagesOf(assertThrows(Exception.class, () -> sentTo("/a.b/../{#if}/x", Map.of("id", "1"))));
        assertFalse(message.contains(RenderedPathSegments.mark(".").substring(0, 12)), message);
        assertTrue(message.contains("/a.b/../{#if}"), message);
    }

    private static String messagesOf(Throwable e) {
        StringBuilder all = new StringBuilder();
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            all.append(cause.getMessage()).append('\n');
        }
        return all.toString();
    }

    @Test
    @DisplayName("the keys of a map are encoded and checked like its values")
    void mapKeysInThePath() throws Exception {
        String path = "/agents{#each m}/{it.key}{/each}";
        assertEquals("/agents/a%2Fb%3Fc", sentTo(path, Map.of("m", Map.of("a/b?c", 1))).getRawPath());
        assertEquals("/agents/v", sentTo("/agents/{m.a-b}", Map.of("m", Map.of("a-b", "v"))).getRawPath());
        assertEquals("v", ((Map<?, ?>) ApiCallExecutor.encodePathValue(Map.of("a/b", "v"), 0)).get("a/b"), "read by its own key");
        assertEquals("/agents/a%2Fb=v%2Fw",
                sentTo("/agents{#for k in m.keySet}/{k}={m.get(k)}{/for}", Map.of("m", Map.of("a/b", "v/w"))).getRawPath(),
                "read by a key it gave");
        clearInvocations(httpClient);
        refused(path, Map.of("m", Map.of("..", 1)));
        verifyNoInteractions(httpClient);
    }

    @Test
    @DisplayName("the refusal names the placeholder and what to use, and no rendered value")
    void dotSegmentRefusalMessage() {
        String message = refused("/agents/{id}/{other}", Map.of("id", "..", "other", "s3cr3t-value")).getMessage();

        assertTrue(message.contains("{id}"), message);
        assertTrue(message.contains("'..'"), message);
        assertTrue(message.contains("name or id"), message);
        assertFalse(message.contains("s3cr3t-value"), message);

        message = refused("/agents/{#if up}x/{/if}{id}?q={other}#{part}", Map.of("id", "..", "up", false, "other", "1", "part", "2")).getMessage();
        assertTrue(message.contains("({id})"), message);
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

        // the chat user can read this message and those of its causes
        assertFalse(failure.getMessage().contains("{id}"), failure.getMessage());
        assertTrue(failure.getMessage().contains("server log"), failure.getMessage());
        assertNull(failure.getCause());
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

        call.setSaveResponse(true);
        call.setResponseObjectName("agents");
        var result = executor.execute(call, memory, new HashMap<>(Map.of("ids", List.of("a", "..", "b"))), "http://localhost:7070");
        verify(mockRequest, times(2)).send();
        String items = String.valueOf(result.get("body"));
        assertTrue(items.contains("request not built"), items);
        assertFalse(items.contains("{item}"), "the stored results name no placeholder: " + items);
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
        templateData.put("properties", Map.of("agentId", "a/secretstore/secrets/default/masterkey"));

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
