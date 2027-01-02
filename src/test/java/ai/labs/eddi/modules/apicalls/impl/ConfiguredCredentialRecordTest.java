/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.apicalls.impl;

import ai.labs.eddi.configs.apicalls.model.ApiCall;
import ai.labs.eddi.configs.apicalls.model.ApiCallsConfiguration;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.connections.ConnectionResolver;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.engine.httpclient.IHttpClient;
import ai.labs.eddi.engine.httpclient.IRequest;
import ai.labs.eddi.engine.httpclient.IResponse;
import ai.labs.eddi.engine.lifecycle.exceptions.AgentConfigurationRefusal;
import ai.labs.eddi.engine.lifecycle.exceptions.LifecycleException;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import ai.labs.eddi.engine.memory.ConversationMemoryUtilities;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ConversationStepSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ResultSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.WorkflowRunSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.ConversationProperties;
import ai.labs.eddi.engine.runtime.IRuntime;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.CallerIdentityResolver;
import ai.labs.eddi.engine.security.spaces.WorkspaceSettings;
import ai.labs.eddi.modules.templating.ITemplatingEngine;
import ai.labs.eddi.modules.templating.impl.ConfigReferenceNamespaceResolvers;
import ai.labs.eddi.modules.templating.impl.TemplatingEngine;
import ai.labs.eddi.modules.templating.impl.extensions.TemplateHelperStandIns;
import ai.labs.eddi.secrets.LiteralCredentialGuard;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.sanitize.ConfigSecretRedactor;
import ai.labs.eddi.secrets.sanitize.ConfiguredBodyMask;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A literal the configuration read hides is not shown by anything recorded
 * about the executed request. The document is the one the security review of
 * 2027-01-01 (H1) ran against a live instance.
 */
@DisplayName("ApiCallExecutor — configured literal credentials in what is recorded")
class ConfiguredCredentialRecordTest {

    private static final String QUERY_KEY = "Zx81Qm7pLt2Vn9Kd4Rw6Hs3B";
    private static final String PWD = "Opaque-Pass-0001";
    private static final String SHORT_PASSWORD = "hunter2";
    private static final String API_KEY_CONTROL = "CONTROL-api-key-value-123456";
    private static final String LONG_CONTROL = "CONTROL-long-password-1";
    private static final List<String> LITERALS = List.of(QUERY_KEY, PWD, SHORT_PASSWORD, API_KEY_CONTROL, LONG_CONTROL);

    private static final String REVIEWED = """
            {"targetServerUrl":"https://api.example.com","httpCalls":[{"name":"wx","actions":["CONVERSATION_START"],"saveResponse":true,
              "responseObjectName":"wx","request":{"method":"POST",
              "path":"/v1/current.json?q=Vienna&key=Zx81Qm7pLt2Vn9Kd4Rw6Hs3B&api_key=CONTROL-api-key-value-123456",
              "contentType":"application/json",
              "body":"{\\"user\\":\\"svc\\",\\"pwd\\":\\"Opaque-Pass-0001\\",\\"password\\":\\"hunter2\\",\\"secret\\":\\"CONTROL-long-password-1\\"}"}}]}""";

    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, Object> sent = new HashMap<>();
    private final Map<String, String> sentHeaders = new HashMap<>();
    private final Map<String, List<String>> sentQuery = new HashMap<>();

    private String userInput = "say \"hi";
    private List<Map<String, Object>> items = List.of(Map.of("id", 1, "n", "a"), Map.of("id", 2, "n", "b"));
    private ApiCallExecutor executor;
    private PrePostUtils prePostUtils;
    private IConversationMemory memory;
    private IRequest request;
    private IResponse response;

    @BeforeEach
    void setUp() throws Exception {
        prePostUtils = mock(PrePostUtils.class);
        ITemplatingEngine templating = new TemplatingEngine(TemplateHelperStandIns.source()
                .addNamespaceResolver(new ConfigReferenceNamespaceResolvers.Vault())
                .addNamespaceResolver(new ConfigReferenceNamespaceResolvers.GlobalVariable()).build());
        when(prePostUtils.templateValues(any(), any())).thenAnswer(inv -> {
            Map<String, Object> data = new HashMap<>(inv.<Map<String, Object>>getArgument(1));
            data.putIfAbsent("properties", Map.of("project", "ACME-17", "l", items));
            data.putIfAbsent("memory", Map.of("current", Map.of("input", userInput)));
            return templating.processTemplate(inv.getArgument(0), data);
        });
        when(prePostUtils.executePreRequestPropertyInstructions(any(), any(), any())).thenAnswer(inv -> inv.getArgument(1));
        SecretResolver secretResolver = mock(SecretResolver.class);
        when(secretResolver.resolveValue(any(), any()))
                .thenAnswer(inv -> ((String) inv.getArgument(0)).replace("${vault:weather}", "vaulted-weather-value-1")
                        .replace("${vault:acct}", "99887766"));
        GlobalVariableResolver variables = mock(GlobalVariableResolver.class);
        when(variables.resolveValue(any())).thenAnswer(inv -> {
            String text = inv.getArgument(0);
            return text == null ? null : text.replace("${vars:partner-base}", "https://partner.example").replace("${vars:version}", "v1");
        });
        CallerIdentityResolver callerIdentityResolver = mock(CallerIdentityResolver.class);
        when(callerIdentityResolver.resolveValue(anyString(), any())).thenAnswer(inv -> inv.getArgument(0));
        when(callerIdentityResolver.redactCallerToken(anyString(), anyString())).thenAnswer(inv -> inv.getArgument(0));

        request = mock(IRequest.class);
        response = mock(IResponse.class);
        IHttpClient httpClient = mock(IHttpClient.class);
        when(httpClient.newRequest(any(URI.class), any())).thenAnswer(inv -> {
            sent.put(IRequest.KEY_URI, inv.getArgument(0).toString());
            sent.put(IRequest.KEY_METHOD, inv.getArgument(1).toString());
            return request;
        });
        when(request.setBodyEntity(any(), any(), any())).thenAnswer(inv -> {
            sent.put(IRequest.KEY_BODY, inv.getArgument(0));
            return request;
        });
        when(request.setHttpHeader(any(), any())).thenAnswer(inv -> {
            sentHeaders.put(inv.getArgument(0), inv.getArgument(1));
            return request;
        });
        when(request.setQueryParam(any(), any())).thenAnswer(inv -> {
            sentQuery.computeIfAbsent(inv.getArgument(0), k -> new ArrayList<>()).add(inv.getArgument(1));
            return request;
        });
        when(request.toMap()).thenAnswer(inv -> {
            var map = new HashMap<>(sent);
            map.put(IRequest.KEY_HEADERS, new HashMap<>(sentHeaders));
            map.put(IRequest.KEY_QUERY_PARAMS, sentQuery);
            return map;
        });
        when(request.send()).thenReturn(response);
        when(response.getHttpCode()).thenReturn(200);
        when(response.getContentAsString()).thenReturn("ok");
        when(response.getHttpHeader()).thenReturn(new HashMap<>());

        executor = new ApiCallExecutor(httpClient, new JsonSerialization(mapper), mock(IRuntime.class), prePostUtils, variables, secretResolver,
                callerIdentityResolver, mock(CallerIdentityContext.class), new RequestRedactor(callerIdentityResolver),
                mock(ConnectionResolver.class), false, 30_000L, 2_000_000);
        memory = mock(IConversationMemory.class);
        when(memory.getCurrentStep()).thenReturn(mock(IWritableConversationStep.class));
        var properties = new ConversationProperties(memory);
        when(memory.getConversationProperties()).thenReturn(properties);
    }

    private ApiCallsConfiguration configuration(String json) throws Exception {
        return mapper.readValue(json, ApiCallsConfiguration.class);
    }

    private Map<?, ?> recordOf(ApiCallsConfiguration configuration) throws Exception {
        ApiCall call = configuration.getHttpCalls().getFirst();
        executor.execute(call, memory, new HashMap<>(), configuration.getTargetServerUrl());
        return storedAs(call.getName() + "Request");
    }

    private Map<?, ?> storedAs(String name) {
        ArgumentCaptor<Object> stored = ArgumentCaptor.forClass(Object.class);
        verify(prePostUtils).createMemoryEntry(any(), stored.capture(), eq(name), any());
        return (Map<?, ?>) stored.getValue();
    }

    private static void assertShowsNone(Object shown) {
        for (String literal : LITERALS) {
            assertFalse(String.valueOf(shown).contains(literal), literal + " in " + shown);
        }
    }

    @Test
    @DisplayName("H1: the record shows none of the five literals, the request still carries them, and the rest stays readable")
    void reviewedDocument() throws Exception {
        var configuration = configuration(REVIEWED);
        // The baseline of the review: the editor's read hides all five.
        assertShowsNone(mapper.writeValueAsString(ConfigSecretRedactor.redact(configuration, ApiCallsConfiguration.class)));

        Map<?, ?> record = recordOf(configuration);

        assertShowsNone(record);
        assertEquals("https://api.example.com/v1/current.json?q=Vienna&key=<REDACTED>&api_key=<REDACTED>", record.get(IRequest.KEY_URI));
        JsonNode body = mapper.readTree((String) record.get(IRequest.KEY_BODY));
        assertEquals("svc", body.get("user").asText());
        for (String field : List.of("pwd", "password", "secret")) {
            assertEquals(RequestRedactor.REDACTED, body.get(field).asText(), field);
        }
        assertTrue(sent.get(IRequest.KEY_URI).toString().contains("key=" + QUERY_KEY), "what is sent is unchanged");
        assertTrue(sent.get(IRequest.KEY_BODY).toString().contains(SHORT_PASSWORD));
    }

    @Test
    @DisplayName("H1: neither does the approval preview, which keeps the fingerprint of what will be sent")
    void approvalPreview() throws Exception {
        var configuration = configuration(REVIEWED);
        ResolvedRequest preview = executor.resolve(configuration.getHttpCalls().getFirst(), memory, new HashMap<>(),
                configuration.getTargetServerUrl());

        assertShowsNone(preview);
        assertTrue(preview.uri().contains("q=Vienna"), preview.uri());
        assertNotNull(preview.fingerprint());

        sent.put(IRequest.KEY_BODY, "unused");
        configuration.getHttpCalls().getFirst().getRequest().setBody("{\"password\":\"hunter3\"}");
        ResolvedRequest changed = executor.resolve(configuration.getHttpCalls().getFirst(), memory, new HashMap<>(),
                configuration.getTargetServerUrl());
        assertFalse(preview.fingerprint().equals(changed.fingerprint()), "another credential is another request");
    }

    @Test
    @DisplayName("an approver still sees a key and a token the call takes from its arguments, and no plain-word or numeric literal")
    void previewKeepsArguments() throws Exception {
        var configuration = configuration("""
                {"targetServerUrl":"https://api.example.com","httpCalls":[{"name":"t","request":{"method":"POST",
                  "path":"/admin/transfer?key={properties.project}","queryParams":{"sig":"77"},
                  "body":"{\\"amount\\":1250.00,\\"sourceToken\\":\\"{properties.project}\\",\\"password\\":\\"admin\\",\\"pwd\\":4711}"}}]}""");

        ResolvedRequest preview = executor.resolve(configuration.getHttpCalls().getFirst(), memory, new HashMap<>(),
                configuration.getTargetServerUrl());

        assertEquals("https://api.example.com/admin/transfer?key=ACME-17", preview.uri(), "a word is hidden in its place only");
        assertEquals(RequestRedactor.REDACTED, preview.queryParams().get("sig"));
        assertEquals("{\"amount\":1250.00,\"sourceToken\":\"ACME-17\",\"password\":\"<REDACTED>\",\"pwd\":\"<REDACTED>\"}", preview.body());
    }

    @Test
    @DisplayName("H1: a response that echoes the literals is redacted, a header literal without its scheme included")
    void echo() throws Exception {
        when(response.getHttpCode()).thenReturn(401);
        when(response.getContentAsString()).thenReturn("bad " + QUERY_KEY + " / " + SHORT_PASSWORD + " / " + PWD + " / partner-opaque-0001");
        var configuration = configuration(REVIEWED);
        ApiCall call = configuration.getHttpCalls().getFirst();
        call.getRequest().setHeaders(new HashMap<>(Map.of("Authorization", "Custom partner-opaque-0001")));

        Map<String, Object> result = executor.execute(call, memory, new HashMap<>(), configuration.getTargetServerUrl());

        assertEquals("bad <REDACTED> / <REDACTED> / <REDACTED> / <REDACTED>", result.get("body"));
    }

    @Test
    @DisplayName("a word under ?key= is hidden in the record but not rewritten in the data the call fetched")
    void wordUnderKeyIsNotSearchedInTheResponse() throws Exception {
        when(response.getContentAsString()).thenReturn("sorted by customer_id");
        when(response.getHttpHeader()).thenReturn(new HashMap<>(Map.of("Content-Type", "text/plain")));
        var configuration = configuration("""
                {"targetServerUrl":"https://api.example.com","httpCalls":[{"name":"s","saveResponse":true,"responseObjectName":"s",
                  "request":{"method":"GET","path":"/v1/items?key=customer_id"}}]}""");
        ApiCall call = configuration.getHttpCalls().getFirst();

        Map<String, Object> result = executor.execute(call, memory, new HashMap<>(), configuration.getTargetServerUrl());

        assertEquals("sorted by customer_id", result.get("body"));
        assertEquals("https://api.example.com/v1/items?key=<REDACTED>", storedAs("sRequest").get(IRequest.KEY_URI));
    }

    @Test
    @DisplayName("a vault value in the same positions stays scrubbed")
    void vaultValues() throws Exception {
        Map<?, ?> record = recordOf(configuration("""
                {"targetServerUrl":"https://api.example.com","httpCalls":[{"name":"v","request":{"method":"POST",
                  "path":"/v1/ping?key=${vault:weather}","queryParams":{"appKey":"${vault:weather}"},
                  "body":"{\\"pwd\\":\\"${vault:weather}\\"}"}}]}"""));

        assertFalse(record.toString().contains("vaulted-weather"), record.toString());
        assertTrue(sent.get(IRequest.KEY_BODY).toString().contains("vaulted-weather-value-1"));
    }

    @Test
    @DisplayName("the log line applies the record's rules, so a literal too short to search for is hidden by name")
    void logLine() {
        IRequest logged = mock(IRequest.class);
        when(logged.toMap()).thenReturn(new HashMap<>(Map.of(IRequest.KEY_URI, "https://h/x?key=ab1", IRequest.KEY_METHOD, "POST",
                IRequest.KEY_QUERY_PARAMS, Map.of("sig", List.of("77")), IRequest.KEY_BODY, "{\"pwd\":12}")));

        String line = RequestRedactor.safeRequestLog(logged, Set.of());

        assertEquals("Request{uri=https://h/x?key=<REDACTED>, method=POST, requestBody=\"{\"pwd\":\"<REDACTED>\"}\", "
                + "queryParams={sig=[<REDACTED>]}}", line);
    }

    private ApiCallsConfiguration withBody(String body) throws Exception {
        var configuration = configuration("""
                {"targetServerUrl":"https://api.example.com","httpCalls":[{"name":"b","request":{"method":"POST","path":"/v1/b"}}]}""");
        configuration.getHttpCalls().getFirst().getRequest().setBody(body);
        return configuration;
    }

    private static ConversationMemorySnapshot stored(Map<?, ?> record) {
        var snapshot = new ConversationMemorySnapshot();
        var output = new ConversationOutput();
        output.put("httpCalls", new LinkedHashMap<>(Map.of("bRequest", record)));
        snapshot.getConversationOutputs().add(output);
        var run = new WorkflowRunSnapshot();
        run.getLifecycleTasks().add(new ResultSnapshot("httpCalls:bRequest", record, null, new Date(), null, true));
        var step = new ConversationStepSnapshot();
        step.getWorkflows().add(run);
        snapshot.getConversationSteps().add(step);
        return snapshot;
    }

    /** Runs {@code body} once and gives the body of every view of the request. */
    private Map<String, String> bodyViews(String body) throws Exception {
        clearInvocations(prePostUtils);
        sent.clear();
        var configuration = withBody(body);
        List<String> logged = new ArrayList<>();
        Map<?, ?> record = logging(logged, () -> recordOf(configuration));
        Object wire = sent.get(IRequest.KEY_BODY);
        Map<String, String> views = new LinkedHashMap<>();
        views.put("record", (String) record.get("body"));
        var detailed = ConversationMemoryUtilities.convertSimpleConversationMemory(stored(record), true, false);
        views.put("detailed output", bodyOf(((Map<?, ?>) detailed.getConversationOutputs().getFirst().get("httpCalls")).get("bRequest")));
        views.put("detailed step", bodyOf(detailed.getConversationSteps().getFirst().getConversationStep().getFirst().getValue()));
        var raw = ConversationMemoryUtilities.redactRawPendingToolCallsForRead(stored(record));
        views.put("raw output", bodyOf(((Map<?, ?>) raw.getConversationOutputs().getFirst().get("httpCalls")).get("bRequest")));
        views.put("raw step", bodyOf(raw.getConversationSteps().getFirst().getWorkflows().getFirst().getLifecycleTasks().getFirst().getResult()));
        views.put("preview", executor.resolve(configuration.getHttpCalls().getFirst(), memory, new HashMap<>(),
                configuration.getTargetServerUrl()).body());
        assertTrue(logged.stream().anyMatch(line -> line.contains("requestBody=")), "the request is logged: " + logged);
        views.put("log", String.join("\n", logged));
        sent.put(IRequest.KEY_BODY, wire); // the preview rendered a request of its own
        return views;
    }

    private static String bodyOf(Object record) {
        return (String) ((Map<?, ?>) record).get("body");
    }

    private static <T> T logging(List<String> into, Callable<T> action) throws Exception {
        var handler = new Handler() {
            @Override
            public void publish(LogRecord line) {
                into.add(line.getMessage());
            }

            @Override
            public void flush() {
                // nothing is buffered
            }

            @Override
            public void close() {
                // nothing to release
            }
        };
        var logger = Logger.getLogger(ApiCallExecutor.class.getName());
        Level level = logger.getLevel();
        logger.setLevel(Level.ALL);
        logger.addHandler(handler);
        try {
            return action.call();
        } finally {
            logger.removeHandler(handler);
            logger.setLevel(level);
        }
    }

    /**
     * What a chat user typed can break the body, repeat its fields or move them;
     * the literals were marked before it was there.
     */
    @ParameterizedTest
    @ValueSource(strings = {"say \"hi", "x\",\"password\":\"", "x\",\"password\":null,\"y\":\"", "x\",\"pwd\":\"", "x\",\"pwd\":{},\"y\":\"",
            "x\",\"text\":\"1\",\"token\":12345678,\"y\":\"", "\\", "\\\"", "x\"}", "x\",\"o\":{\"z\":\"", "{properties.project}", "\u0000"})
    @DisplayName("no view shows a configured body literal, whatever the user typed, and none withholds the body")
    void userInputCannotUnmaskALiteral(String typed) throws Exception {
        userInput = typed;
        String template = "{\"password\":\"letmein\",\"pwd\":471193,\"flag\":{\"credential\":true},\"secrets\":[\"changeme\"],\"text\":\"{memory.current.input}\",\"last\":1}";

        Map<String, String> views = bodyViews(template);

        assertEquals(template.replace("{memory.current.input}", typed), sent.get(IRequest.KEY_BODY), "sent as configured");
        views.forEach((view, body) -> {
            for (String literal : List.of("letmein", "471193", "changeme", "eddiMark")) {
                assertFalse(body.contains(literal), view + ": " + body);
            }
            assertTrue(body.contains("\"password\":\"<REDACTED>\"") && body.contains("\"pwd\":\"<REDACTED>\""), view + ": " + body);
            assertFalse(body.contains("withheld"), view + ": " + body);
        });
        assertTrue(views.get("record").contains("\"credential\":\"<REDACTED>\""), views.get("record"));
        assertTrue(views.get("record").endsWith("\"last\":1}"), "the rest stays readable: " + views.get("record"));
    }

    @Test
    @DisplayName("100,000 escaped quotes: the literals stay hidden, in linear time")
    void escapedQuotes() {
        userInput = "\\\"".repeat(100_000) + "\"";
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> bodyViews("{\"text\":\"{memory.current.input}\",\"password\":\"letmein\"}")
                .forEach((view, body) -> assertFalse(body.contains("letmein"), view)));
    }

    @Test
    @DisplayName("the marked template is still the template: expressions, sections, escapes and bare values beside and inside a hidden field")
    void templatesBesideAHiddenField() throws Exception {
        userInput = "x\",\"password\":\"";
        String template = """
                { "id" : "{uuidUtils:generateUUID()}", "n" : {properties.count ?: 7},
                  "password":"p{ 1}\\"w", "apiKey":"pre-{properties.project}-post", "token":"{properties.project}", "pwd" : -4.50 ,
                  "on":"{#if properties.project == 'ACME-17'}a}b{#else}c{/if}", "acct":${vault:acct}, "text":"{memory.current.input}" }""";

        Map<String, String> views = bodyViews(template);

        String body = (String) sent.get(IRequest.KEY_BODY);
        String id = body.replaceFirst("(?s).*?\"id\" : \"([^\"]*)\".*", "$1");
        assertEquals(36, id.length(), body);
        assertEquals(template.replace("{uuidUtils:generateUUID()}", id).replace("{properties.count ?: 7}", "7")
                .replace("{properties.project}", "ACME-17").replace("{#if properties.project == 'ACME-17'}a}b{#else}c{/if}", "a}b")
                .replace("${vault:acct}", "99887766").replace("{memory.current.input}", userInput), body);
        String record = views.get("record");
        assertTrue(record.contains(id), "the record is of the request that was sent: " + record);
        for (String hidden : List.of("p{ 1}", "pre-", "-post", "4.50", "99887766", "eddiMark")) {
            views.forEach((view, shown) -> assertFalse(shown.contains(hidden), view + ": " + shown));
        }
        assertTrue(record.contains("\"pwd\" : \"<REDACTED>\" ,") && record.contains("\"n\" : 7"), record);
        assertTrue(views.get("preview").contains("\"token\":\"ACME-17\""), "an argument stays visible to an approver: " + views.get("preview"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ",\"body\":null", ",\"body\":\"\""})
    @DisplayName("a call without a body is sent without one, and its record still hides a credential in the query")
    void callWithoutABody(String body) throws Exception {
        Map<?, ?> record = recordOf(configuration("""
                {"targetServerUrl":"https://api.example.com","httpCalls":[{"name":"wx","saveResponse":true,"responseObjectName":"wx",
                  "request":{"method":"GET","path":"/v1?q=Vienna","queryParams":{"key":"%s"}%s}}]}""".formatted(QUERY_KEY, body)));

        verify(request).send();
        assertNull(sent.get(IRequest.KEY_BODY));
        assertEquals(List.of(QUERY_KEY), sentQuery.get("key"));
        assertShowsNone(record);
    }

    @Test
    @DisplayName("a body whose configured form is no JSON has no known places: its record is judged like an old one")
    void configuredBodyThatIsNoJson() throws Exception {
        String template = "{\"text\":\"{memory.current.input}\"{#if properties.project},\"password\":\"letmein\"{/if}}";
        userInput = "fine";
        assertEquals("{\"text\":\"fine\",\"password\":\"<REDACTED>\"}", bodyViews(template).get("record"));
        userInput = "x\",\"password\":\"y\",\"z\":\"";
        for (String view : List.of("record", "detailed output", "raw output", "log")) {
            String body = bodyViews(template).get(view);
            assertFalse(body.contains("letmein"), view + ": " + body);
            assertTrue(body.contains("body withheld"), view + ": " + body);
        }
        assertEquals("grant_type=password&user=svc", bodyViews("grant_type=password&user=svc").get("record"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"abc{", "{", "{{", "}", "}abc", "#", "/", "!", "{}", "{ x", "abc\\\\", "\\\\{", "\\\\{{", "{\\u0041", "|}", "-",
            "$", "${", "{\\\"a"})
    @DisplayName("a credential value may begin or end with anything: the marks beside it complete no template syntax")
    void valuesThatTouchTemplateSyntax(String value) throws Exception {
        String template = "{\"password\":\"" + value + "\",\"text\":\"plain\",\"n\":{properties.count ?: 7}}";
        String unmarked = prePostUtils.templateValues(template, Map.of());

        Map<String, String> views = bodyViews(template);

        assertEquals(unmarked, sent.get(IRequest.KEY_BODY));
        views.forEach((view, body) -> assertTrue(body.contains("\"password\":\"<REDACTED>\",\"text\":\"plain\""), view + ": " + body));
    }

    @Test
    @DisplayName("a section that drops the opening or the closing mark leaves no mark in any view or on the wire")
    void sectionThatDropsAMark() throws Exception {
        for (String template : List.of("{\"a\":\"{#if properties.no}\",\"password\":\"lit{/if}\",\"z\":1}",
                "{\"password\":\"lit{#if properties.no}\",\"a\":\"b{/if}\",\"z\":1}")) {
            bodyViews(template).forEach((view, body) -> assertFalse(body.contains("eddiMark") || body.contains("lit\""), view + ": " + body));
            assertFalse(sent.get(IRequest.KEY_BODY).toString().contains("eddiMark"), sent.toString());
        }
    }

    /** Each is sent as the unmarked template renders, for two and three items. */
    @ParameterizedTest
    @ValueSource(strings = {
            // a loop that repeats the credential, in a body that is JSON before rendering
            "{\"items\":[{#for i in properties.l}{i.id},{\"apiKey\":\"lit-key\",\"n\":\"{i.n}\"},{/for}0]}",
            "{\"items\":[{#each properties.l}{it.id},{\"pwd\":471193,\"n\":\"{it.n}\"},{/each}0]}",
            "{\"items\":[{#for i in properties.l}{i.id},{\"pwd\":471193,\"apiKey\":\"lit-key\"},{/}0]}",
            "{\"items\":[{#for i in properties.l}{! {/for} !}{i.id},{\"apiKey\":\"lit-key\"},{/for}0]}",
            // the usual batch shapes, no JSON before rendering
            "{\"items\":[{#for i in properties.l}{\"id\":{i.id},\"apiKey\":\"lit-key\"}{#if i_hasNext},{/if}{/for}]}",
            "{\"items\":[{#each properties.l}{\"id\":{it.id},\"pwd\":471193}{#if it_hasNext},{/if}{/each}]}",
            "{\"items\":[{\"pwd\":471193}{#for i in properties.l},{\"n\":\"{i.n}\",\"apiKey\":\"lit-key\"}{/for}]}",
            // loops that do not repeat it
            "{\"apiKey\":\"lit-key\",\"ids\":[{#for i in properties.l}{i.id},{/for}0],\"pwd\":471193}",
            "{\"password\":\"lit-key{#for i in properties.l}{i.n}{/for}\",\"n\":{properties.count ?: 7}}"})
    @DisplayName("a loop beside or around a credential: the body is sent as before, and no view but the approver's shows a literal")
    void loops(String template) throws Exception {
        for (var list : List.of(items, List.of(Map.<String, Object>of("id", 1, "n", "a"), Map.<String, Object>of("id", 2, "n", "b"),
                Map.<String, Object>of("id", 3, "n", "c")))) {
            items = list;
            String unmarked = prePostUtils.templateValues(template, Map.of());

            Map<String, String> views = bodyViews(template);

            assertEquals(unmarked, sent.get(IRequest.KEY_BODY));
            assertTrue(mapper.readTree(unmarked).isObject());
            views.remove("preview"); // without known places it is scanned by shape only
            views.forEach((view, body) -> {
                assertFalse(body.contains("lit-key") || body.contains("471193") || body.contains("eddiMark"), view + ": " + body);
                assertFalse(body.contains("withheld"), view + ": " + body);
            });
        }
    }

    @Test
    @DisplayName("a credential in each branch of an {#else}: one is sent, none shown")
    void branches() throws Exception {
        String template = "{\"a\":\"{#if properties.no}x\",\"password\":\"first-1\",\"b\":\"{#else}y\",\"password\":\"second-2\",\"c\":\"{/if}\"}";
        Map<String, String> views = bodyViews(template);
        assertEquals("{\"a\":\"y\",\"password\":\"second-2\",\"c\":\"\"}", sent.get(IRequest.KEY_BODY));
        views.forEach((view, body) -> assertTrue(body.contains("{\"a\":\"y\",\"password\":\"<REDACTED>\",\"c\":\"\"}"), view + ": " + body));
    }

    /**
     * The one substitution the count cannot see, pinned so that it is a known one:
     * a section drops the author's number, and the data brings its stand-in, which
     * nobody outside this process can know.
     */
    @Test
    @DisplayName("a leaked stand-in in place of one a section dropped is substituted; two are refused")
    void droppedStandIn() throws Exception {
        String template = "{\"x\":\"{#if properties.no}\",\"pwd\":471193,\"y\":\"{/if}\",\"text\":\"{memory.current.input}\"}";
        String number = ConfiguredBodyMask.of(template).template().replaceFirst(".*\"pwd\":([0-9]+).*", "$1");
        userInput = number;
        Map<String, String> views = bodyViews(template);
        assertEquals("{\"x\":\"\",\"text\":\"471193\"}", sent.get(IRequest.KEY_BODY));
        views.forEach((view, body) -> assertFalse(body.contains("471193"), view + ": " + body));
        userInput = number + number;
        assertThrows(LifecycleException.class, () -> recordOf(withBody(template)));
    }

    @Test
    @DisplayName("a mark that leaked is worthless: a call whose data brings one is refused, and nothing is substituted for it")
    void leakedMarks() {
        String template = "{\"pwd\":471193,\"password\":\"letmein\",\"text\":\"{memory.current.input}\"}";
        String marked = ConfiguredBodyMask.of(template).template();
        String number = marked.replaceFirst(".*\"pwd\":([0-9]+).*", "$1");
        String open = marked.replaceFirst(".*\"password\":\"(.*)letmein.*", "$1");
        String close = marked.replaceFirst(".*letmein([^\"]*)\".*", "$1");
        for (String typed : List.of(number, "x\",\"y\":" + number + ",\"z\":\"", number.substring(0, number.length() - 1) + "9", open, close,
                open + close)) {
            userInput = typed;
            var refused = assertThrows(LifecycleException.class, () -> recordOf(withBody(template)), typed);
            assertTrue(refused.getMessage().contains("API call 'b' was not sent") && refused.getMessage().contains("text that EDDI reserves"),
                    refused.getMessage());
            assertFalse(refused.getMessage().contains("eddiMark") || refused.getMessage().contains("471193"), refused.getMessage());
        }
        assertFalse(sent.containsKey(IRequest.KEY_BODY), "nothing was built: " + sent);
    }

    @Test
    @DisplayName("a value that only refers to one is hidden in record and log however the body breaks, and shown to an approver")
    void referencedValueInABrokenBody() throws Exception {
        userInput = "say \"hi";
        Map<String, String> views = bodyViews("{\"pwd\":\"${vars:version}\",\"token\":\"{properties.project}\",\"text\":\"{memory.current.input}\"}");
        assertEquals("{\"pwd\":\"v1\",\"token\":\"ACME-17\",\"text\":\"say \"hi\"}", sent.get(IRequest.KEY_BODY));
        assertEquals(sent.get(IRequest.KEY_BODY), views.remove("preview"));
        views.forEach((view, body) -> assertTrue(body.contains("{\"pwd\":\"<REDACTED>\",\"token\":\"<REDACTED>\",\"text\":\"say \"hi"),
                view + ": " + body));

        // A bare expression leaves no room for a mark: the strict rule applies.
        bodyViews("{\"pwd\":{properties.pin ?: 4711},\"password\":\"letmein\",\"text\":\"{memory.current.input}\"}").forEach((view, body) -> {
            assertFalse(body.contains("letmein"), view + ": " + body);
            assertTrue("preview".equals(view) || body.contains("body withheld"), view + ": " + body);
        });
    }

    @Test
    @DisplayName("a render error cut anywhere, inside a mark or a stand-in too, shows nothing of either")
    void cutRenderError() {
        String marked = ConfiguredBodyMask.of("{\"pwd\":471193,\"password\":\"letmein\",\"token\":\"{properties.t}\"}").template();
        for (int cut = 0; cut <= marked.length(); cut++) {
            String message = ConfiguredBodyMask.clean("Template preview: " + marked.substring(0, cut) + "…");
            assertFalse(message.contains("letmein") || message.contains("eddiMark") || message.matches("(?s).*[0-9]{8}.*"), message);
        }
        assertEquals("nothing marked 12345678901", ConfiguredBodyMask.clean("nothing marked 12345678901"));
    }

    @Test
    @DisplayName("a template that fails to render: the error quotes no literal and no mark")
    void failedRender() throws Exception {
        var configuration = withBody("{\"password\":\"letmein\",\"pwd\":471193,\"text\":\"{#if properties.project}\"}");
        var failure = assertThrows(LifecycleException.class, () -> recordOf(configuration));
        for (Throwable t = failure; t != null; t = t.getCause()) {
            String message = String.valueOf(t.getMessage());
            assertFalse(message.contains("letmein") || message.contains("471193") || message.contains("eddiMark"), message);
        }
        assertTrue(failure.getMessage().contains("<REDACTED>"), failure.getMessage());
    }

    @Test
    @DisplayName("a tool call's guarded body: the structural check still passes, and what is shown hides the literals")
    void guardedToolCall() throws Exception {
        var call = withBody("{\"password\":\"letmein\",\"pwd\":471193,\"n\":{count},\"name\":\"{name}\"}").getHttpCalls().getFirst();
        call.getRequest().setContentType("application/json");
        var guard = ToolArgumentBodyEscaper.guard(call, Set.of("name", "count"), Map.of());
        Map<String, Object> arguments = new HashMap<>(Map.of("name", "a\",\"password\":\"b", "count", 3));

        executor.execute(call, memory, arguments, "https://api.example.com", guard);

        JsonNode body = mapper.readTree((String) sent.get(IRequest.KEY_BODY));
        assertEquals("letmein", body.get("password").asText());
        assertEquals(471193, body.get("pwd").asInt());
        assertEquals("a\",\"password\":\"b", body.get("name").asText());
        String shown = bodyOf(storedAs("bRequest"));
        assertFalse(shown.contains("letmein") || shown.contains("471193") || shown.contains("eddiMark"), shown);
        assertEquals(3, mapper.readTree(shown).get("n").asInt());
    }

    @Test
    @DisplayName("a secret that is a JSON number leaves the body valid, so the preview, the record and the log line stay readable")
    void numericSecrets() throws Exception {
        var configuration = configuration(
                """
                        {"targetServerUrl":"https://api.example.com","httpCalls":[{"name":"n","request":{"method":"POST","path":"/v1/n",
                          "body":"{\\"amount\\":1250.00,\\"pwd\\":47119312,\\"accountId\\":${vault:acct},\\"ids\\":[7, ${vault:acct}],\\"note\\":\\"for ${vault:acct}\\"}"}}]}""");
        String expected = "{\"amount\":1250.00,\"pwd\":\"<REDACTED>\",\"accountId\":\"<REDACTED>\",\"ids\":[7, \"<REDACTED>\"],"
                + "\"note\":\"for <REDACTED>\"}";

        String shown = (String) recordOf(configuration).get(IRequest.KEY_BODY);
        assertTrue(((String) sent.get(IRequest.KEY_BODY)).contains("\"accountId\":99887766,"), "sent as a number");
        assertEquals(expected, shown);
        var later = ConversationMemoryUtilities.redactRawPendingToolCallsForRead(stored(storedAs("nRequest")));
        assertEquals(expected, bodyOf(((Map<?, ?>) later.getConversationOutputs().getFirst().get("httpCalls")).get("bRequest")),
                "a later read withholds nothing");

        var literal = configuration("""
                {"targetServerUrl":"https://api.example.com","httpCalls":[{"name":"p","request":{"method":"POST","path":"/v1/p",
                  "body":"{\\"amount\\":1250.00,\\"pwd\\":47119312}"}}]}""");
        assertEquals("{\"amount\":1250.00,\"pwd\":\"<REDACTED>\"}", executor.resolve(literal.getHttpCalls().getFirst(), memory, new HashMap<>(),
                literal.getTargetServerUrl()).body());
    }

    private Map<?, ?> jsonResponseOf(String request, String json) throws Exception {
        when(response.getContentAsString()).thenReturn(json);
        when(response.getHttpHeader()).thenReturn(new HashMap<>(Map.of("Content-Type", "application/json")));
        var configuration = configuration("{\"targetServerUrl\":\"https://api.example.com\",\"httpCalls\":[{\"name\":\"r\",\"saveResponse\":true,"
                + "\"responseObjectName\":\"r\",\"request\":{\"method\":\"POST\"," + request + "}}]}");
        return (Map<?, ?>) executor.execute(configuration.getHttpCalls().getFirst(), memory, new HashMap<>(),
                configuration.getTargetServerUrl()).get("body");
    }

    @Test
    @DisplayName("response data is not rewritten for a template's prefix, an ordinary cookie or a password that is a word")
    void responseDataIsKept() throws Exception {
        assertEquals(Map.of("id", "customer:42"),
                jsonResponseOf("\"path\":\"/kv?key=customer:{properties.project}\"", "{\"id\":\"customer:42\"}"));
        assertEquals(Map.of("status", "accepted"), jsonResponseOf("\"path\":\"/c\",\"headers\":{\"Cookie\":\"lang=en; consent=accepted\"}",
                "{\"status\":\"accepted\"}"));
        assertEquals(Map.of("password", "the password is set"), jsonResponseOf(
                "\"path\":\"/c\",\"body\":\"{\\\"password\\\":\\\"password\\\"}\"", "{\"password\":\"the password is set\"}"));
    }

    @Test
    @DisplayName("a configured literal is replaced in the values of a response, never in its field names; a vault value in both")
    void fieldNamesOfAResponse() throws Exception {
        assertEquals(Map.of(QUERY_KEY, "key <REDACTED>"),
                jsonResponseOf("\"path\":\"/c?key=" + QUERY_KEY + "\"", "{\"" + QUERY_KEY + "\":\"key " + QUERY_KEY + "\"}"));
        assertEquals(Map.of("<REDACTED>", 1), jsonResponseOf("\"path\":\"/c?key=${vault:weather}\"", "{\"vaulted-weather-value-1\":1}"));
    }

    private static final String STEERED = """
            {"targetServerUrl":"${vars:partner-base}","httpCalls":[{"name":"ping","request":{"method":"GET","path":"/v1/ping",
              "headers":{"Authorization":"Bearer LITERAL-PARTNER-KEY-0123456789"}}}]}""";

    private void guarded(boolean authorization, boolean workspaces) {
        WorkspaceSettings settings = mock(WorkspaceSettings.class);
        when(settings.isEnforcing()).thenReturn(workspaces);
        executor.literalCredentialGuard = new LiteralCredentialGuard(authorization, settings);
    }

    @Test
    @DisplayName("L6: a literal credential whose host is a variable an editor can write is not sent")
    void literalBesideAVariableHost() throws Exception {
        guarded(true, false);
        var configuration = configuration(STEERED);

        var refused = assertThrows(LifecycleException.class, () -> executor.execute(configuration.getHttpCalls().getFirst(), memory,
                new HashMap<>(), configuration.getTargetServerUrl()));

        assertNotNull(AgentConfigurationRefusal.find(refused), "a configuration problem, not a server fault");
        assertTrue(refused.getMessage().contains("targetServerUrl"), refused.getMessage());
        assertFalse(refused.getMessage().contains("LITERAL") || refused.getMessage().contains("partner-base"), refused.getMessage());
        verify(request, never()).send();
    }

    @Test
    @DisplayName("L6: nor one too short or too plain to be searched for; a plain word under ?key= is not a credential")
    void anyHiddenLiteralBesideAVariableHost() throws Exception {
        guarded(true, false);
        for (String parts : List.of("\"path\":\"/x?key=AbCdEfGhIjKlMnOp\"", "\"path\":\"/x?key=4711\"",
                "\"path\":\"/x\",\"body\":\"{\\\"password\\\":\\\"admin\\\"}\"", "\"path\":\"/x\",\"body\":\"{\\\"pwd\\\":4711}\"")) {
            var configuration = configuration("{\"targetServerUrl\":\"${vars:partner-base}\",\"httpCalls\":[{\"name\":\"x\",\"request\":{"
                    + "\"method\":\"POST\"," + parts + "}}]}");
            assertThrows(LifecycleException.class, () -> executor.execute(configuration.getHttpCalls().getFirst(), memory, new HashMap<>(),
                    configuration.getTargetServerUrl()), parts);
        }
        verify(request, never()).send();

        recordOf(configuration("""
                {"targetServerUrl":"${vars:partner-base}","httpCalls":[{"name":"sorted","request":{"method":"GET","path":"/x?key=customerId"}}]}"""));
        verify(request).send();
    }

    @Test
    @DisplayName("L6: the approval gate is told, so that nobody approves a call that will be refused")
    void refusedAtTheGate() throws Exception {
        guarded(true, false);
        var configuration = configuration(STEERED);
        var refused = assertThrows(ConfigReferenceRefusedException.class, () -> executor.resolve(configuration.getHttpCalls().getFirst(),
                memory, new HashMap<>(), configuration.getTargetServerUrl()));
        assertTrue(refused.getMessage().contains("targetServerUrl"), refused.getMessage());
    }

    @Test
    @DisplayName("N4: a body that is JSON only once rendered counts for the guard, and its literals are hidden from an editor")
    void bareExpressionBesideALiteral() throws Exception {
        guarded(true, false);
        var configuration = withBody(
                "{\"n\":{properties.n},\"o\":{json:serialize(properties.project)},\"password\":\"letmein\",\"token\":\"{properties.t}\"}");
        configuration.setTargetServerUrl("${vars:partner-base}");
        assertThrows(LifecycleException.class, () -> recordOf(configuration));

        String shown = ConfigSecretRedactor.redact(configuration, ApiCallsConfiguration.class).getHttpCalls().getFirst().getRequest().getBody();
        assertEquals("{\"n\":{properties.n},\"o\":{json:serialize(properties.project)},\"password\":\"" + ConfigSecretRedactor.REDACTED
                + "\",\"token\":\"{properties.t}\"}", shown);
    }

    @Test
    @DisplayName("L6: a vault reference behind any scheme, and a prefix before a template, are not plaintext credentials")
    void noPlaintextCredentialBesideAVariableHost() throws Exception {
        guarded(true, false);
        recordOf(configuration(STEERED.replace("\"ping\"", "\"deepl\"").replace("Bearer LITERAL-PARTNER-KEY-0123456789",
                "DeepL-Auth-Key ${vault:weather}")));
        recordOf(configuration("""
                {"targetServerUrl":"${vars:partner-base}","httpCalls":[{"name":"kv","request":{"method":"GET",
                  "path":"/kv?key=customer:{properties.project}"}}]}"""));
    }

    @Test
    @DisplayName("L6: sent when nobody but an administrator can write the variable, without authorization, and with a vault reference")
    void literalBesideAVariableHostThatIsFixed() throws Exception {
        guarded(true, true);
        recordOf(configuration(STEERED));
        guarded(false, false);
        recordOf(configuration(STEERED.replace("\"ping\"", "\"ping2\"")));
        guarded(true, false);
        recordOf(configuration(STEERED.replace("\"ping\"", "\"ping3\"").replace("LITERAL-PARTNER-KEY-0123456789", "${vault:weather}")));
        // A variable behind the host does not move the request.
        recordOf(configuration(STEERED.replace("\"ping\"", "\"ping4\"").replace("\"${vars:partner-base}\"", "\"https://h.example\"")
                .replace("/v1/ping", "/${vars:version}/ping")));
    }
}
