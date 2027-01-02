/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.sanitize;

import ai.labs.eddi.engine.memory.ConversationMemoryUtilities;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ConversationStepSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ResultSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.WorkflowRunSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.security.CallerIdentityResolver;
import ai.labs.eddi.modules.apicalls.impl.RequestRedactor;
import ai.labs.eddi.secrets.sanitize.ConfigSecretRedactor.RequestLiterals;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * The request record must never show what the configuration read
 * ({@link ConfigSecretRedactor}) hides under a name. The two drifted apart once
 * for headers and once for query parameters and bodies; every name list of the
 * read is walked here, as {@link SecretScrubberRedactorParityTest} does for the
 * export. Three views of a record: as it is written, as the detailed read shows
 * one stored before the fix, and as the raw read does.
 */
@DisplayName("Request record — at least as strict by name as ConfigSecretRedactor")
class RecordedRequestRedactorParityTest {

    /** No known shape, and below the eight characters free text is scanned from. */
    private static final List<String> VALUES = List.of("zq7-x", "my-litellm-master-key");

    private final RequestRedactor redactor = new RequestRedactor(mock(CallerIdentityResolver.class));

    private static List<String> credentialNames() {
        var names = new ArrayList<>(ConfigSecretRedactor.CREDENTIAL_NAMES);
        ConfigSecretRedactor.CREDENTIAL_SUFFIXES.forEach(suffix -> names.add("vendor" + Character.toUpperCase(suffix.charAt(0))
                + suffix.substring(1)));
        return names;
    }

    private static List<String> queryNames() {
        var names = new ArrayList<>(ConfigSecretRedactor.CREDENTIAL_QUERY_NAMES);
        names.addAll(List.of("subscription-key", "accessKey", "appKey", "licenseKey", "clientKey", "signingKey", "%6Bey", "api_key", "session"));
        return names;
    }

    private static Map<String, Object> record(String uri, Map<String, ?> queryParams, String body) {
        var request = new HashMap<String, Object>();
        request.put("uri", uri);
        request.put("method", "POST");
        request.put("headers", new HashMap<>(Map.of("Accept", "text/plain")));
        request.put("queryParams", new HashMap<>(queryParams));
        request.put("body", body);
        return request;
    }

    /** The record as written, and one stored in full as the two reads show it. */
    private List<String> views(Map<String, Object> request) {
        var written = new HashMap<>(request);
        redactor.redactRequestMap(written);

        var detailed = ConversationMemoryUtilities.convertSimpleConversationMemory(stored(request), true, false);
        var raw = ConversationMemoryUtilities.redactRawPendingToolCallsForRead(stored(request));
        return List.of(written.toString(), detailed.getConversationOutputs().getFirst().toString(),
                detailed.getConversationSteps().getFirst().getConversationStep().getFirst().getValue().toString(),
                raw.getConversationOutputs().getFirst().toString(),
                raw.getConversationSteps().getFirst().getWorkflows().getFirst().getLifecycleTasks().getFirst().getResult().toString());
    }

    private static ConversationMemorySnapshot stored(Map<String, Object> request) {
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setConversationId("conv1");
        snapshot.setAgentId("agent1");
        snapshot.setAgentVersion(1);
        snapshot.setUserId("user1");
        snapshot.setEnvironment(Deployment.Environment.production);
        var output = new ConversationOutput();
        output.put("httpCalls", new LinkedHashMap<>(Map.of("wxRequest", request)));
        snapshot.getConversationOutputs().add(output);
        var run = new WorkflowRunSnapshot();
        run.getLifecycleTasks().add(new ResultSnapshot("httpCalls:wxRequest", request, null, new Date(), null, true));
        var step = new ConversationStepSnapshot();
        step.getWorkflows().add(run);
        snapshot.getConversationSteps().add(step);
        return snapshot;
    }

    private void assertHidden(List<String> leaked, String where, String value, Map<String, Object> request) {
        List<String> views = views(request);
        for (int i = 0; i < views.size(); i++) {
            if (views.get(i).contains(value)) {
                leaked.add(where + " (view " + i + ")");
            }
        }
    }

    @Test
    @DisplayName("every credential query name, in the URI and in the query map, whatever the length of its value")
    void queryParameters() {
        List<String> leaked = new ArrayList<>();
        for (String value : VALUES) {
            for (String name : queryNames()) {
                String url = "https://api.example.com/v1?q=Vienna&" + name + "=" + value;
                assertFalse(ConfigSecretRedactor.redactUrl(url).contains(value), "the read hides " + name);
                assertHidden(leaked, "uri " + name, value, record(url, Map.of(), ""));
                assertHidden(leaked, "queryParams " + name, value,
                        record("https://api.example.com/v1", Map.of(UriRedactor.decodeQueryComponent(name), List.of(value)), ""));
            }
        }
        assertTrue(leaked.isEmpty(), "shown by the record: " + leaked);
    }

    @Test
    @DisplayName("every credential name and name ending, as a field of a JSON body: short, long, numeric, in an array")
    void bodyFields() {
        List<String> leaked = new ArrayList<>();
        for (String name : credentialNames()) {
            for (String json : List.of("\"zq7-x\"", "\"my-litellm-master-key\"", "471193", "[\"zq7-x\"]")) {
                String value = json.replaceAll("[\"\\[\\]]", "");
                String body = "{\"user\":\"svc\",\"nested\":{\"" + name + "\":" + json + "}}";
                assertFalse(ConfigSecretRedactor.judge("body", null, body).contains(value), "the read hides " + name);
                assertHidden(leaked, name + " = " + json, value, record("https://api.example.com/v1", Map.of(), body));
            }
        }
        assertTrue(leaked.isEmpty(), "shown by the record: " + leaked);
    }

    @Test
    @DisplayName("everything else about the request stays readable, and an unrendered template stays a pointer")
    void ordinaryPartsStay() {
        String body = "{\"user\":\"svc\",\"key\":\"customer\",\"maxTokens\":12}";
        var request = record("https://api.example.com/v1/items?q=Vienna&page=2&key={properties.k}", Map.of("monkey", List.of("see")), body);
        for (String view : views(request)) {
            assertTrue(view.contains("https://api.example.com/v1/items?q=Vienna&page=2&key={properties.k}"), view);
            assertTrue(view.contains("monkey=[see]"), view);
            assertTrue(view.contains(body), view);
        }
    }

    @Test
    @DisplayName("a response object with a field called key or body is not taken for a request record")
    void responsesAreNotRecords() {
        var response = new LinkedHashMap<String, Object>(Map.of("key", "customer", "uri", "https://h/x?key=abc", "body", "{\"pwd\":1}"));
        var snapshot = stored(response);
        String shown = ConversationMemoryUtilities.convertSimpleConversationMemory(snapshot, true, false).getConversationOutputs().getFirst()
                .toString();
        assertTrue(shown.contains("key=customer") && shown.contains("https://h/x?key=abc"), shown);
    }

    private static RequestLiterals inHeader(String name, String value) {
        return ConfigSecretRedactor.requestLiterals("https://h/x", Map.of(name, value), Map.of(), "");
    }

    private static RequestLiterals inQuery(String name, String value) {
        return ConfigSecretRedactor.requestLiterals("https://h/x", Map.of(), Map.of(name, value), "");
    }

    @ParameterizedTest(name = "{0}: {1}")
    @CsvSource(delimiter = '|', value = {
            // name | value | searched for in a response
            "password | abc | false", "password | admin | false", "password | password | false", "password | 4711 | false",
            "password | correct horse | false", "password | DISABLED | false", "password | hunter2 | true", "password | 47119312 | true",
            "password | my-litellm-master-key | false", "password | Opaque-Pass-0001 | true", "password | abcdefghijklmnopqrstuvwxyz | true",
            "key | customer_id | false", "key | Vienna | false", "key | en-US | false", "key | v2.0 | false", "key | PROJ-1234 | false",
            "key | 2027-01-01 | false", "key | 20270101 | false", "key | customer:42 | false", "key | Zx81Qm7pLt2Vn9Kd4Rw6Hs3B | true",
            "key | AbCdEfGhIjKlMnOp | true", "key | 550e8400-e29b-41d4-a716-446655440000 | true"})
    @DisplayName("which configured literals are searched for in a response")
    void searchedLiterals(String name, String value, boolean searched) {
        RequestLiterals literals = "key".equals(name)
                ? inQuery(name, value)
                : ConfigSecretRedactor.requestLiterals("https://h/x", Map.of(), Map.of(), "{\"password\":\"" + value + "\"}");
        assertEquals(searched ? Set.of(value) : Set.of(), literals.values());
    }

    @Test
    @DisplayName("text around a template or reference is neither searched for nor a credential; a key beside one still is")
    void textAroundATemplate() {
        for (RequestLiterals literals : List.of(inQuery("key", "customer:{properties.id}"), inQuery("key", "tenant-42:{properties.id}"),
                inHeader("Authorization", "DeepL-Auth-Key ${vault:deepl}"), inHeader("Authorization", "GenieKey ${vault:ops}"),
                inHeader("Authorization", "AWS4-HMAC-SHA256 ${vault:aws}"), inHeader("Authorization", "Token token=${vault:pd}"),
                inHeader("Cookie", "lang=en; consent=accepted"), inHeader("X-Api-Key", "not-needed"))) {
            assertEquals(Set.of(), literals.values());
            assertFalse(literals.holdsCredential(), literals.toString());
        }
        for (String scheme : List.of("DeepL-Auth-Key", "GenieKey", "AWS4-HMAC-SHA256", "Klaviyo-API-Key", "Zoho-oauthtoken")) {
            assertFalse(inHeader("X-Api-Key", scheme + " {properties.token}").holdsCredential(), scheme);
        }
        RequestLiterals key = inHeader("X-Api-Key", "9f8e7d6c5b4a39281706f5e4 {properties.suffix}");
        assertEquals(Set.of("9f8e7d6c5b4a39281706f5e4"), key.values(), "24 characters of key material are no scheme");
        assertTrue(key.holdsCredential());
        RequestLiterals mixed = inHeader("Authorization", "Bearer partner-opaque-0001 {properties.suffix}");
        assertEquals(Set.of("partner-opaque-0001"), mixed.values());
        assertTrue(mixed.holdsCredential());
        assertTrue(inHeader("Cookie", "lang=en; sid=abc").holdsCredential(), "a session cookie, however short");
        assertEquals(Set.of("key"), inQuery("key", "customer:{properties.id}").queryNames(), "its own place stays hidden");
    }

    @Test
    @DisplayName("an old record that repeats a field is ambiguous: withheld when it names a credential field, shown otherwise")
    void repeatedFieldInAnOldRecord() {
        for (String name : List.of("password", "pwd")) {
            for (String typed : List.of("x\",\"" + name + "\":\"", "x\",\"" + name + "\":null,\"y\":\"",
                    "x\",\"text\":\"1\",\"token\":12345678,\"y\":\"")) {
                for (String view : views(
                        record("https://api.example.com/v1", Map.of(), "{\"" + name + "\":\"letmein\",\"text\":\"" + typed + "\"}"))) {
                    assertFalse(view.contains("letmein") || view.contains("12345678"), view);
                    assertTrue(view.contains("body withheld"), view);
                }
            }
        }
        for (String body : List.of("{\"a\":1,\"a\":2}", "{\"text\":\"{\\\"a\\\":1}\"\"}")) {
            for (String view : views(record("https://api.example.com/v1", Map.of(), body))) {
                assertTrue(view.contains(body), view);
            }
        }
    }

    @Test
    @DisplayName("a body that no longer parses is withheld when it names a credential field, in every view; any other broken body stays")
    void brokenBody() {
        for (String body : List.of("{\"text\":\"say \"hi\"\",\"password\":\"letmein\",\"pwd\":471193}",
                "{\"text\":\"a\\\",\"pwd\" : \"letmein\"}", "[{\"text\":\"\":\",\"passphrase\":\"letmein\"}",
                "{\"text\":\"\"\",\"p\\u0077d\":471193}")) {
            for (String view : views(record("https://api.example.com/v1", Map.of(), body))) {
                assertFalse(view.contains("letmein") || view.contains("471193"), view);
                assertTrue(view.contains("body withheld"), view);
            }
        }
        for (String view : views(record("https://api.example.com/v1", Map.of(), "{\"text\":\"say \"hi\"\",\"n\":1}"))) {
            assertTrue(view.contains("{\"text\":\"say \"hi\"\",\"n\":1}"), view);
        }
    }

    @Test
    @DisplayName("a credential name is found in a broken body however it is written, and only in front of a colon")
    void namesInABrokenBody() {
        for (String body : List.of("{\"password\":", "{\"password\" \n:", "{\"x\\\"y\",\"pass\\u0077ord\":1", "{\"pass\\\"word\":1",
                "{\"a\\\",\"pwd\":1")) {
            assertTrue(ConfigSecretRedactor.namesCredentialField(body), body);
        }
        for (String body : List.of("{\"text\":\"password\",", "password: x", ":", "\":", "{\"maxTokens\":1,", "")) {
            assertFalse(ConfigSecretRedactor.namesCredentialField(body), body);
        }
    }

    /** What a chat user can send: far quicker than the bound unless quadratic. */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"\\\"", "\"", "\":", "\\\":", "\"a\" ", "{", "{a", "${", "\\", " ", ":", "&", "&a=", "%41", "?", "token", "token:", "-",
            "\",\"token\":1,\"a\":\""})
    @DisplayName("repeated text in the body, URI and query of a request is redacted in linear time, in every view")
    void repeatedTextIsLinear(String unit) {
        String text = unit.repeat(400_000 / unit.length());
        var body = record("https://api.example.com/v1", Map.of(), "{\"text\":\"" + text + "\"\"}");
        var elsewhere = record("https://api.example.com/v1?q=" + text, Map.of("q", List.of(text)), "{\"text\":\"" + text + "\"}");
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            ConfigSecretRedactor.namesCredentialField("{\"text\":\"" + text + "\"\"}");
            ConfigSecretRedactor.redactRecordedRequest(body);
            ConfigSecretRedactor.redactRecordedRequest(elsewhere);
            ConfiguredBodyMask.of(text);
            ConfiguredBodyMask.of("{\"text\":\"" + text + "\"}");
        });
    }

    @Test
    @DisplayName("a header stored before its name counted as a credential is hidden in every view, a reference and a benign key stay")
    void headersOfOldRecords() {
        var request = record("https://api.example.com/v1", Map.of(), "");
        request.put("headers", new HashMap<>(Map.of("Ocp-Apim-Subscription-Key", "fixture", "Cookie", "s=fix-1", "Idempotency-Key", "order-7")));
        for (String view : views(request)) {
            assertFalse(view.contains("fixture") || view.contains("fix-1"), view);
        }
        request.put("headers", new HashMap<>(Map.of("X-Api-Key", "${vault:k}", "Idempotency-Key", "order-7")));
        String raw = views(request).getLast();
        assertTrue(raw.contains("${vault:k}") && raw.contains("order-7"), raw);
    }

    @Test
    @DisplayName("the literals of a configured request: what is searched for, and what is hidden in its place only")
    void requestLiterals() {
        var literals = ConfigSecretRedactor.requestLiterals("https://svc:pass-word-99@h/v1?key=Zx81Qm7p%2BLt2&sig=12&user={properties.u}",
                Map.of("Cookie", "sid=Zx81kQ0pLm7Tt2; theme=dark", "Idempotency-Key", "order-42-abcdef"),
                Map.of("appKey", "${vault:k}", "key", "prefix-abc123-{properties.x}"), "{\"password\":\"admin\",\"pwd\":4711,\"note\":\"hi\"}");

        assertEquals(Set.of("pass-word-99", "Zx81Qm7p%2BLt2", "Zx81Qm7p+Lt2", "sid=Zx81kQ0pLm7Tt2; theme=dark", "Zx81kQ0pLm7Tt2"),
                literals.values());
        assertEquals(Set.of("key", "sig"), literals.queryNames());
        assertEquals(Set.of("(text)", "Cookie", "key", "sig", "password", "pwd"), literals.credentials());
    }
}
