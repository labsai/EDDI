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
import ai.labs.eddi.engine.memory.model.ConversationProperties;
import ai.labs.eddi.engine.runtime.IRuntime;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.CallerIdentityResolver;
import ai.labs.eddi.engine.security.spaces.WorkspaceSettings;
import ai.labs.eddi.secrets.LiteralCredentialGuard;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.sanitize.ConfigSecretRedactor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
    private ApiCallExecutor executor;
    private PrePostUtils prePostUtils;
    private IConversationMemory memory;
    private IRequest request;
    private IResponse response;

    @BeforeEach
    void setUp() throws Exception {
        prePostUtils = mock(PrePostUtils.class);
        when(prePostUtils.templateValues(any(), any())).thenAnswer(inv -> {
            String text = inv.getArgument(0);
            return text == null ? null : text.replace("{properties.project}", "ACME-17").replace("{memory.current.input}", userInput);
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

    @Test
    @DisplayName("a quote in the user's input breaks the body's JSON: record, preview and log line withhold it instead of showing its literals")
    void quoteInTheUserInput() throws Exception {
        var configuration = configuration("""
                {"targetServerUrl":"https://api.example.com","httpCalls":[{"name":"q","request":{"method":"POST","path":"/v1/q",
                  "body":"{\\"text\\":\\"{memory.current.input}\\",\\"password\\":\\"letmein\\",\\"pwd\\":471193}"}}]}""");

        Object shown = recordOf(configuration).get(IRequest.KEY_BODY);
        String body = (String) sent.get(IRequest.KEY_BODY);
        assertTrue(body.contains("say \"hi") && body.contains("letmein"), "sent as rendered: " + body);
        String preview = executor.resolve(configuration.getHttpCalls().getFirst(), memory, new HashMap<>(),
                configuration.getTargetServerUrl()).body();
        String line = RequestRedactor.safeRequestLog(request, Set.of());

        for (String view : List.of((String) shown, preview, line)) {
            assertFalse(view.contains("letmein") || view.contains("471193"), view);
            assertTrue(view.contains("body withheld"), view);
        }
    }

    @Test
    @DisplayName("user input that repeats a key beside a bare token number: the body is valid JSON as sent, and no view shows the password")
    void repeatedKeyInTheUserInput() throws Exception {
        userInput = "x\",\"text\":\"1\",\"token\":12345678,\"y\":\"";
        var configuration = configuration("""
                {"targetServerUrl":"https://api.example.com","httpCalls":[{"name":"d","request":{"method":"POST","path":"/v1/d",
                  "body":"{\\"password\\":\\"letmein\\",\\"text\\":\\"{memory.current.input}\\"}"}}]}""");

        String shown = (String) recordOf(configuration).get(IRequest.KEY_BODY);
        assertTrue(mapper.readTree((String) sent.get(IRequest.KEY_BODY)).has("y"), "valid JSON as sent");
        assertEquals("1", mapper.readTree(shown).get("text").asText(), "redacted field by field, not withheld");
        String preview = executor.resolve(configuration.getHttpCalls().getFirst(), memory, new HashMap<>(),
                configuration.getTargetServerUrl()).body();
        for (String view : List.of(shown, preview, RequestRedactor.safeRequestLog(request, Set.of()))) {
            assertFalse(view.contains("letmein") || view.contains("12345678"), view);
        }
    }

    @Test
    @DisplayName("a secret that is a JSON number leaves the body valid, so the preview, the record and the log line stay readable")
    void numericSecrets() throws Exception {
        var configuration = configuration(
                """
                        {"targetServerUrl":"https://api.example.com","httpCalls":[{"name":"n","request":{"method":"POST","path":"/v1/n",
                          "body":"{\\"amount\\":1250.00,\\"pwd\\":47119312,\\"accountId\\":${vault:acct},\\"ids\\":[7, ${vault:acct}],\\"note\\":\\"for ${vault:acct}\\"}"}}]}""");
        String expected = "{\"amount\":1250.00,\"pwd\":\"<REDACTED>\",\"accountId\":\"<REDACTED>\",\"ids\":[7,\"<REDACTED>\"],"
                + "\"note\":\"for <REDACTED>\"}";

        String shown = (String) recordOf(configuration).get(IRequest.KEY_BODY);
        assertTrue(((String) sent.get(IRequest.KEY_BODY)).contains("\"accountId\":99887766,"), "sent as a number");
        assertEquals(expected, shown);
        assertEquals(expected, ConfigSecretRedactor.redactRecordedBody(shown), "a later read withholds nothing");
        String line = RequestRedactor.safeRequestLog(request, Set.of("99887766", "47119312"));
        assertTrue(line.contains("\"accountId\":\"<REDACTED>\""), line);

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
