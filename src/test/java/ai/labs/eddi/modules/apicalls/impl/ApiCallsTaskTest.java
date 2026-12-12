/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.apicalls.impl;

import ai.labs.eddi.configs.apicalls.model.ApiCall;
import ai.labs.eddi.configs.apicalls.model.ApiCallsConfiguration;
import ai.labs.eddi.configs.apicalls.model.Request;
import ai.labs.eddi.configs.workflows.model.ExtensionDescriptor;
import ai.labs.eddi.engine.lifecycle.exceptions.LifecycleException;
import ai.labs.eddi.engine.lifecycle.exceptions.WorkflowConfigurationException;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.IMemoryItemConverter;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import ai.labs.eddi.engine.security.ResolutionPrincipal;
import ai.labs.eddi.engine.security.ResolutionPrincipal.Provenance;
import ai.labs.eddi.engine.security.ResolutionPrincipalContext;
import ai.labs.eddi.engine.security.TurnOrigin;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Tests for {@link ApiCallsTask} — the HTTP calls lifecycle task.
 */
@DisplayName("ApiCallsTask")
class ApiCallsTaskTest {

    @Mock
    private IResourceClientLibrary resourceClientLibrary;
    @Mock
    private IMemoryItemConverter memoryItemConverter;
    @Mock
    private IApiCallExecutor httpCallExecutor;
    @Mock
    private IConversationMemory memory;
    @Mock
    private IWritableConversationStep currentStep;

    private ApiCallsTask task;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        task = new ApiCallsTask(resourceClientLibrary, memoryItemConverter, httpCallExecutor);
        when(memory.getCurrentStep()).thenReturn(currentStep);
    }

    @Test
    @DisplayName("returns correct ID")
    void getId() {
        assertEquals("ai.labs.httpcalls", task.getId().name());
    }

    @Test
    @DisplayName("returns correct type")
    void getType() {
        assertEquals("httpCalls", task.getType());
    }

    @Nested
    @DisplayName("execute")
    class Execute {

        @Test
        @DisplayName("returns early when no actions in memory")
        void noActions() throws LifecycleException {
            when(currentStep.getLatestData(MemoryKeys.ACTIONS)).thenReturn(null);

            ApiCallsConfiguration config = new ApiCallsConfiguration();
            task.execute(memory, config);

            verifyNoInteractions(httpCallExecutor);
        }

        @Test
        @DisplayName("executes matching API calls for actions")
        @SuppressWarnings("unchecked")
        void executesMatchingCalls() throws Exception {
            // Setup actions
            IData<List<String>> actionsData = mock(IData.class);
            when(actionsData.getResult()).thenReturn(List.of("greet"));
            when(currentStep.getLatestData(MemoryKeys.ACTIONS)).thenReturn(actionsData);
            when(memoryItemConverter.convert(memory)).thenReturn(new HashMap<>());

            // Setup API call config
            ApiCall greetCall = new ApiCall();
            greetCall.setActions(List.of("greet"));

            ApiCallsConfiguration config = new ApiCallsConfiguration();
            config.setHttpCalls(List.of(greetCall));
            config.setTargetServerUrl("http://localhost:8080");

            when(httpCallExecutor.execute(any(), any(), any(), any())).thenReturn(Map.of("result", "ok"));

            task.execute(memory, config);

            verify(httpCallExecutor).execute(eq(greetCall), eq(memory), any(), eq("http://localhost:8080"));
        }

        @Test
        @DisplayName("an email sender role's tool ceiling sends only the rule-driven calls it names")
        @SuppressWarnings("unchecked")
        void senderRoleCeiling() throws Exception {
            IData<List<String>> actionsData = mock(IData.class);
            when(actionsData.getResult()).thenReturn(List.of("greet"));
            when(currentStep.getLatestData(MemoryKeys.ACTIONS)).thenReturn(actionsData);
            when(memoryItemConverter.convert(memory)).thenReturn(new HashMap<>());
            ApiCall allowed = new ApiCall();
            allowed.setName("kb_search");
            allowed.setActions(List.of("greet"));
            ApiCall refused = new ApiCall();
            refused.setName("http_post");
            refused.setActions(List.of("greet"));
            ApiCallsConfiguration config = new ApiCallsConfiguration();
            config.setHttpCalls(List.of(allowed, refused));
            config.setTargetServerUrl("http://localhost:8080");
            when(httpCallExecutor.execute(any(), any(), any(), any())).thenReturn(Map.of("result", "ok"));

            var principals = new ResolutionPrincipalContext();
            principals.bind(new ResolutionPrincipal("email:x:ann@customer-a.com", Provenance.SELF_ASSERTED, TurnOrigin.EMAIL,
                    Set.of("kb_search")));
            try {
                task.execute(memory, config);
            } finally {
                principals.clear();
            }

            verify(httpCallExecutor).execute(eq(allowed), eq(memory), any(), any());
            verify(httpCallExecutor, never()).execute(eq(refused), any(), any(), any());
        }

        @Test
        @DisplayName("skips non-matching API calls")
        @SuppressWarnings("unchecked")
        void skipsNonMatching() throws Exception {
            IData<List<String>> actionsData = mock(IData.class);
            when(actionsData.getResult()).thenReturn(List.of("farewell"));
            when(currentStep.getLatestData(MemoryKeys.ACTIONS)).thenReturn(actionsData);
            when(memoryItemConverter.convert(memory)).thenReturn(new HashMap<>());

            ApiCall greetCall = new ApiCall();
            greetCall.setActions(List.of("greet"));

            ApiCallsConfiguration config = new ApiCallsConfiguration();
            config.setHttpCalls(List.of(greetCall));
            config.setTargetServerUrl("http://localhost:8080");

            task.execute(memory, config);

            verifyNoInteractions(httpCallExecutor);
        }

        @Test
        @DisplayName("wildcard action matches everything")
        @SuppressWarnings("unchecked")
        void wildcardAction() throws Exception {
            IData<List<String>> actionsData = mock(IData.class);
            when(actionsData.getResult()).thenReturn(List.of("anything"));
            when(currentStep.getLatestData(MemoryKeys.ACTIONS)).thenReturn(actionsData);
            when(memoryItemConverter.convert(memory)).thenReturn(new HashMap<>());

            ApiCall wildcardCall = new ApiCall();
            wildcardCall.setActions(List.of("*"));

            ApiCallsConfiguration config = new ApiCallsConfiguration();
            config.setHttpCalls(List.of(wildcardCall));
            config.setTargetServerUrl("http://localhost:8080");

            when(httpCallExecutor.execute(any(), any(), any(), any())).thenReturn(null);

            task.execute(memory, config);

            verify(httpCallExecutor).execute(eq(wildcardCall), any(), any(), any());
        }

        @Test
        @DisplayName("wildcard call fires exactly once for a multi-action turn")
        @SuppressWarnings("unchecked")
        void wildcardActionFiresOncePerTurn() throws Exception {
            IData<List<String>> actionsData = mock(IData.class);
            when(actionsData.getResult()).thenReturn(List.of("greet", "lookup", "farewell"));
            when(currentStep.getLatestData(MemoryKeys.ACTIONS)).thenReturn(actionsData);
            when(memoryItemConverter.convert(memory)).thenReturn(new HashMap<>());

            ApiCall wildcardCall = new ApiCall();
            wildcardCall.setActions(List.of("*"));

            ApiCallsConfiguration config = new ApiCallsConfiguration();
            config.setHttpCalls(List.of(wildcardCall));
            config.setTargetServerUrl("http://localhost:8080");

            when(httpCallExecutor.execute(any(), any(), any(), any())).thenReturn(null);

            task.execute(memory, config);

            // Once per turn — not once per action, which would repeat a non-idempotent
            // POST.
            verify(httpCallExecutor, times(1)).execute(eq(wildcardCall), any(), any(), any());
        }

        @Test
        @DisplayName("call matching several actions of the same turn fires exactly once")
        @SuppressWarnings("unchecked")
        void multiActionCallFiresOncePerTurn() throws Exception {
            IData<List<String>> actionsData = mock(IData.class);
            when(actionsData.getResult()).thenReturn(List.of("greet", "lookup"));
            when(currentStep.getLatestData(MemoryKeys.ACTIONS)).thenReturn(actionsData);
            when(memoryItemConverter.convert(memory)).thenReturn(new HashMap<>());

            ApiCall multiActionCall = new ApiCall();
            multiActionCall.setActions(List.of("greet", "lookup"));

            ApiCallsConfiguration config = new ApiCallsConfiguration();
            config.setHttpCalls(List.of(multiActionCall));
            config.setTargetServerUrl("http://localhost:8080");

            when(httpCallExecutor.execute(any(), any(), any(), any())).thenReturn(null);

            task.execute(memory, config);

            verify(httpCallExecutor, times(1)).execute(eq(multiActionCall), any(), any(), any());
        }

        @Test
        @DisplayName("each matching call still fires, in the order it is first triggered")
        @SuppressWarnings("unchecked")
        void unionKeepsTriggerOrder() throws Exception {
            IData<List<String>> actionsData = mock(IData.class);
            when(actionsData.getResult()).thenReturn(List.of("greet", "farewell"));
            when(currentStep.getLatestData(MemoryKeys.ACTIONS)).thenReturn(actionsData);
            when(memoryItemConverter.convert(memory)).thenReturn(new HashMap<>());

            ApiCall farewellCall = new ApiCall();
            farewellCall.setActions(List.of("farewell"));
            ApiCall greetCall = new ApiCall();
            greetCall.setActions(List.of("greet"));

            ApiCallsConfiguration config = new ApiCallsConfiguration();
            config.setHttpCalls(List.of(farewellCall, greetCall));
            config.setTargetServerUrl("http://localhost:8080");

            when(httpCallExecutor.execute(any(), any(), any(), any())).thenReturn(null);

            task.execute(memory, config);

            var inOrder = inOrder(httpCallExecutor);
            inOrder.verify(httpCallExecutor).execute(eq(greetCall), any(), any(), any());
            inOrder.verify(httpCallExecutor).execute(eq(farewellCall), any(), any(), any());
            verify(httpCallExecutor, times(2)).execute(any(), any(), any(), any());
        }

        @Test
        @DisplayName("call without actions is skipped instead of exploding")
        @SuppressWarnings("unchecked")
        void callWithoutActionsIsSkipped() throws Exception {
            IData<List<String>> actionsData = mock(IData.class);
            when(actionsData.getResult()).thenReturn(List.of("greet"));
            when(currentStep.getLatestData(MemoryKeys.ACTIONS)).thenReturn(actionsData);
            when(memoryItemConverter.convert(memory)).thenReturn(new HashMap<>());

            ApiCall toolOnlyCall = new ApiCall();
            toolOnlyCall.setActions(null);

            ApiCallsConfiguration config = new ApiCallsConfiguration();
            config.setHttpCalls(List.of(toolOnlyCall));
            config.setTargetServerUrl("http://localhost:8080");

            task.execute(memory, config);

            verifyNoInteractions(httpCallExecutor);
        }

        @Test
        @DisplayName("empty actions list — no API calls executed")
        @SuppressWarnings("unchecked")
        void emptyActionsList() throws Exception {
            IData<List<String>> actionsData = mock(IData.class);
            when(actionsData.getResult()).thenReturn(List.of());
            when(currentStep.getLatestData(MemoryKeys.ACTIONS)).thenReturn(actionsData);
            when(memoryItemConverter.convert(memory)).thenReturn(new HashMap<>());

            ApiCall greetCall = new ApiCall();
            greetCall.setActions(List.of("greet"));

            ApiCallsConfiguration config = new ApiCallsConfiguration();
            config.setHttpCalls(List.of(greetCall));
            config.setTargetServerUrl("http://localhost:8080");

            task.execute(memory, config);

            verifyNoInteractions(httpCallExecutor);
        }

        @Test
        @DisplayName("multiple matching API calls execute in order")
        @SuppressWarnings("unchecked")
        void multipleMatchingCallsExecuteInOrder() throws Exception {
            IData<List<String>> actionsData = mock(IData.class);
            when(actionsData.getResult()).thenReturn(List.of("greet"));
            when(currentStep.getLatestData(MemoryKeys.ACTIONS)).thenReturn(actionsData);
            when(memoryItemConverter.convert(memory)).thenReturn(new HashMap<>());

            ApiCall call1 = new ApiCall();
            call1.setActions(List.of("greet"));
            ApiCall call2 = new ApiCall();
            call2.setActions(List.of("greet"));

            ApiCallsConfiguration config = new ApiCallsConfiguration();
            config.setHttpCalls(List.of(call1, call2));
            config.setTargetServerUrl("http://localhost:8080");

            when(httpCallExecutor.execute(any(), any(), any(), any())).thenReturn(Map.of("key", "val"));

            task.execute(memory, config);

            var inOrder = inOrder(httpCallExecutor);
            inOrder.verify(httpCallExecutor).execute(eq(call1), any(), any(), any());
            inOrder.verify(httpCallExecutor).execute(eq(call2), any(), any(), any());
        }

        @Test
        @DisplayName("httpCallResult null — does not merge into templateData")
        @SuppressWarnings("unchecked")
        void nullResultNoMerge() throws Exception {
            IData<List<String>> actionsData = mock(IData.class);
            when(actionsData.getResult()).thenReturn(List.of("fetch"));
            when(currentStep.getLatestData(MemoryKeys.ACTIONS)).thenReturn(actionsData);

            var templateData = new HashMap<String, Object>();
            when(memoryItemConverter.convert(memory)).thenReturn(templateData);

            ApiCall fetchCall = new ApiCall();
            fetchCall.setActions(List.of("fetch"));

            ApiCallsConfiguration config = new ApiCallsConfiguration();
            config.setHttpCalls(List.of(fetchCall));
            config.setTargetServerUrl("http://api.example.com");

            when(httpCallExecutor.execute(any(), any(), any(), any())).thenReturn(null);

            task.execute(memory, config);

            // templateData should not have been modified (null result)
            assertTrue(templateData.isEmpty());
        }

        @Test
        @DisplayName("httpCallResult non-empty — merges into templateData for subsequent calls")
        @SuppressWarnings("unchecked")
        void nonEmptyResultMerges() throws Exception {
            IData<List<String>> actionsData = mock(IData.class);
            when(actionsData.getResult()).thenReturn(List.of("fetch"));
            when(currentStep.getLatestData(MemoryKeys.ACTIONS)).thenReturn(actionsData);

            var templateData = new HashMap<String, Object>();
            when(memoryItemConverter.convert(memory)).thenReturn(templateData);

            ApiCall fetchCall = new ApiCall();
            fetchCall.setActions(List.of("fetch"));

            ApiCallsConfiguration config = new ApiCallsConfiguration();
            config.setHttpCalls(List.of(fetchCall));
            config.setTargetServerUrl("http://api.example.com");

            when(httpCallExecutor.execute(any(), any(), any(), any()))
                    .thenReturn(Map.of("weather", "sunny", "temp", "72"));

            task.execute(memory, config);

            // templateData should now contain merged results
            assertEquals("sunny", templateData.get("weather"));
            assertEquals("72", templateData.get("temp"));
        }
    }

    @Nested
    @DisplayName("configure")
    class Configure {

        @Test
        @DisplayName("throws when no URI provided")
        void noUri() {
            Map<String, Object> config = new HashMap<>();
            assertThrows(WorkflowConfigurationException.class,
                    () -> task.configure(config, Map.of()));
        }

        @Test
        @DisplayName("throws when URI is empty")
        void emptyUri() {
            Map<String, Object> config = new HashMap<>();
            config.put("uri", "");
            assertThrows(WorkflowConfigurationException.class,
                    () -> task.configure(config, Map.of()));
        }

        @Test
        @DisplayName("loads config and strips trailing slash from targetServerUrl")
        void loadsConfigStripsSlash() throws Exception {
            ApiCallsConfiguration apiConfig = new ApiCallsConfiguration();
            apiConfig.setTargetServerUrl("http://example.com/api/");
            apiConfig.setHttpCalls(List.of());

            when(resourceClientLibrary.getResource(any(URI.class), eq(ApiCallsConfiguration.class)))
                    .thenReturn(apiConfig);

            Map<String, Object> config = Map.of("uri", "eddi://config/123");
            Object result = task.configure(config, Map.of());

            assertNotNull(result);
            assertEquals("http://example.com/api", ((ApiCallsConfiguration) result).getTargetServerUrl());
        }

        @Test
        @DisplayName("throws when the executor refuses a templated host, in targetServerUrl or a full-URL path")
        void templatedHostRefusedAtDeploy() throws Exception {
            ApiCallsConfiguration apiConfig = new ApiCallsConfiguration();
            apiConfig.setTargetServerUrl("http://example.com");
            var call = new ApiCall();
            var request = new Request();
            request.setPath(" http://{properties.host}/x");
            call.setRequest(request);
            apiConfig.setHttpCalls(List.of(call));
            when(resourceClientLibrary.getResource(any(URI.class), eq(ApiCallsConfiguration.class))).thenReturn(apiConfig);
            doThrow(new IllegalArgumentException("templated host refused")).when(httpCallExecutor)
                    .rejectTemplatedAuthority("http://{properties.host}/x");

            Map<String, Object> config = Map.of("uri", "eddi://config/123");
            var refused = assertThrows(WorkflowConfigurationException.class, () -> task.configure(config, Map.of()));
            assertTrue(refused.getMessage().contains("templated host refused"), refused.getMessage());
            verify(httpCallExecutor).rejectTemplatedAuthority("http://example.com");
        }

        @Test
        @DisplayName("checks the literal target of targetServerUrl and of every absolute path — not of a relative one")
        void literalTargetsCheckedAtDeploy() throws Exception {
            ApiCallsConfiguration apiConfig = new ApiCallsConfiguration();
            apiConfig.setTargetServerUrl("http://example.com/");
            var absolute = new ApiCall();
            var absoluteRequest = new Request();
            absoluteRequest.setPath(" http://10.0.0.5/x");
            absolute.setRequest(absoluteRequest);
            var relative = new ApiCall();
            var relativeRequest = new Request();
            relativeRequest.setPath("/relative");
            relative.setRequest(relativeRequest);
            apiConfig.setHttpCalls(List.of(absolute, relative));
            when(resourceClientLibrary.getResource(any(URI.class), eq(ApiCallsConfiguration.class))).thenReturn(apiConfig);
            doThrow(new IllegalArgumentException("private host refused")).when(httpCallExecutor).rejectRefusedLiteralTarget("http://10.0.0.5/x");

            Map<String, Object> config = Map.of("uri", "eddi://config/123");
            var refused = assertThrows(WorkflowConfigurationException.class, () -> task.configure(config, Map.of()));
            assertTrue(refused.getMessage().contains("private host refused"), refused.getMessage());
            assertTrue(refused.getMessage().contains("(uri:eddi://config/123)"), refused.getMessage());
            verify(httpCallExecutor).rejectRefusedLiteralTarget("http://example.com");
            verify(httpCallExecutor, never()).rejectRefusedLiteralTarget("/relative");
        }

        @Test
        @DisplayName("throws when targetServerUrl is empty")
        void emptyTargetServerUrl() throws Exception {
            ApiCallsConfiguration apiConfig = new ApiCallsConfiguration();
            apiConfig.setTargetServerUrl("");

            when(resourceClientLibrary.getResource(any(URI.class), eq(ApiCallsConfiguration.class)))
                    .thenReturn(apiConfig);

            Map<String, Object> config = Map.of("uri", "eddi://config/123");
            assertThrows(WorkflowConfigurationException.class,
                    () -> task.configure(config, Map.of()));
        }
    }

    @Test
    @DisplayName("extension descriptor has correct ID and display name")
    void extensionDescriptor() {
        ExtensionDescriptor descriptor = task.getExtensionDescriptor();
        assertEquals("ai.labs.httpcalls", descriptor.getType().name());
        assertEquals("Http Calls", descriptor.getDisplayName());
        assertTrue(descriptor.getConfigs().containsKey("uri"));
    }

    /**
     * The result map doubles as the LLM tool contract, which now populates
     * body/httpCode on FAILURES too — but this task's cross-call template merge
     * predates that contract and never included error text. isFailureResult is the
     * guard keeping a failed call's error body from overwriting a previous
     * successful call's {body} in template data.
     */
    @Test
    void isFailureResult_classifiesByHttpCode() {
        assertTrue(ApiCallsTask.isFailureResult(Map.of("httpCode", 400, "body", "boom")));
        assertTrue(ApiCallsTask.isFailureResult(Map.of("httpCode", 503)));
        assertFalse(ApiCallsTask.isFailureResult(Map.of("httpCode", 200, "body", "ok")));
        assertFalse(ApiCallsTask.isFailureResult(Map.of("httpCode", 204)));
        // No code is NOT failure: fire-and-forget returns an empty map, and
        // pre-contract results carried no code at all.
        assertFalse(ApiCallsTask.isFailureResult(Map.of("body", "legacy")));
        assertFalse(ApiCallsTask.isFailureResult(Map.of()));
    }

    /**
     * A declared tool argument in a string literal is escaped on the tool path, so
     * it is no splice worth a warning — but only where the escaper actually runs: a
     * JSON content type by its own predicate, and escaping not opted out.
     */
    @Test
    void unescapedSplices_skipDeclaredArgumentsOnlyWhereTheyAreEscaped() {
        ApiCall call = jsonCall("{\"a\":\"{name}\",\"b\":\"{properties.p}\",\"c\":\"{data:name}\"}", "application/json");
        call.setParameters(Map.of("name", "the name"));
        assertEquals(List.of("{properties.p}"), ApiCallsTask.unescapedSplices(call));

        call.getRequest().setContentType("application/x-ndjson");
        assertEquals(3, ApiCallsTask.unescapedSplices(call).size(), "a content type the escaper does not treat as JSON");

        call.getRequest().setContentType("application/json");
        call.setEscapeToolArguments(false);
        assertEquals(3, ApiCallsTask.unescapedSplices(call).size(), "escaping opted out");

        call.setEscapeToolArguments(null);
        call.setActions(List.of("lookup"));
        assertEquals(3, ApiCallsTask.unescapedSplices(call).size(), "a rule action runs the call without the escaper");
    }

    /**
     * CodeRabbit PRRT_kwDOBDh3Hs6-d-TU: inside {#with properties} the name {name}
     * may resolve to properties.name, which the escaper does not escape; the same
     * goes for an alias of the argument's name over author data. The warning stays
     * for those; a data: read is the template data itself.
     */
    @Test
    void unescapedSplices_keepTheWarningWhereASectionMayGiveTheNameAnotherMeaning() {
        ApiCall call = jsonCall("{\"a\":\"{#with properties}{name}{/with}\",\"b\":\"{#for name in properties.list}{name}{/for}\","
                + "\"c\":\"{#with properties}{data:name}{/with}\",\"d\":\"{name}\",\"e\":\"{#for t in properties.list}{name}{/for}\"}",
                "application/json");
        call.setParameters(Map.of("name", "the name"));
        assertEquals(List.of("{name}", "{name}"), ApiCallsTask.unescapedSplices(call));
        ApiCall let = jsonCall("{\"a\":\"{#let name?=properties.x}{name}{/let}\",\"b\":\"{name}\"}", "application/json");
        let.setParameters(Map.of("name", "the name"));
        assertEquals(List.of("{name}"), ApiCallsTask.unescapedSplices(let), "a conditional-default local shadows the name too");
        // CodeRabbit PRRT_kwDOBDh3Hs6-fyWc: a {/with} inside a comment closes nothing
        ApiCall commented = jsonCall("{\"v\":\"{#with properties}{! {/with} !}{name}{/with}\",\"w\":\"{name}\"}", "application/json");
        commented.setParameters(Map.of("name", "the name"));
        assertEquals(List.of("{name}"), ApiCallsTask.unescapedSplices(commented));
    }

    /**
     * CodeRabbit PRRT_kwDOBDh3Hs6-fyWT: a json: read through a section variable is
     * reported on its own, not among the constructs a single JSON token clears.
     */
    @Test
    void rawAliasFindings_areReportedApartFromTheCompoundFindings() {
        ApiCall call = jsonCall("{\"v\":{#let v=name}{json:serialize(v)}{/let},\"n\":{n ?: 0}}", "application/json");
        call.setParameters(Map.of("name", "the name", "n", "a number"));
        assertEquals(List.of("{json:serialize(v)}"), ApiCallsTask.rawAliasFindings(call));
        assertTrue(ApiCallsTask.toolArgumentFindings(call).stream().noneMatch(f -> f.contains("json:")),
                ApiCallsTask.toolArgumentFindings(call).toString());
        call.setEscapeToolArguments(false);
        assertEquals(List.of(), ApiCallsTask.rawAliasFindings(call));
    }

    /**
     * An LLM task's httpCallRag runs the call with the user's input bound as
     * {@code userInput} and no escaper. Declaring that name as a parameter used to
     * silence the warning for the one path it is about.
     */
    @Test
    void unescapedSplices_keepTheRagInputEvenWhenDeclared() {
        ApiCall call = jsonCall("{\"query\":\"{userInput}\",\"lang\":\"{lang}\"}", "application/json");
        call.setParameters(Map.of("userInput", "search terms", "lang", "language"));

        assertEquals(List.of("{userInput}"), ApiCallsTask.unescapedSplices(call));
    }

    /**
     * The content type the wire carries may come from the headers, with
     * {@code contentType} left empty.
     */
    @Test
    void unescapedSplices_readTheContentTypeFromTheHeadersToo() {
        ApiCall call = jsonCall("{\"a\":\"{name}\",\"b\":\"{properties.p}\"}", "");
        call.setParameters(Map.of("name", "the name"));
        assertEquals(2, ApiCallsTask.unescapedSplices(call).size(), "no JSON content type anywhere: nothing is escaped");

        call.getRequest().setHeaders(new HashMap<>(Map.of("Content-Type", "application/json")));
        assertEquals(List.of("{properties.p}"), ApiCallsTask.unescapedSplices(call));
    }

    @Test
    void toolArgumentFindings_nameTheConstructsCheckedPerCall() {
        ApiCall call = jsonCall("{\"ids\":[{id ?: 0}],\"n\":{id}}", "application/json");
        call.setArgumentSchema(Map.of("type", "object", "properties", Map.of("id", Map.of("type", "string"))));
        List<String> findings = ApiCallsTask.toolArgumentFindings(call);
        assertEquals(1, findings.size(), findings.toString());
        assertTrue(findings.getFirst().contains("{id ?: 0}"), findings.toString());

        call.setEscapeToolArguments(false);
        assertTrue(ApiCallsTask.toolArgumentFindings(call).isEmpty());
    }

    private static ApiCall jsonCall(String body, String contentType) {
        var request = new Request();
        request.setMethod("post");
        request.setPath("/x");
        request.setContentType(contentType);
        request.setBody(body);
        var call = new ApiCall();
        call.setName("c");
        call.setRequest(request);
        return call;
    }
}
