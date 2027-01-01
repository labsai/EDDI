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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

    @Test
    @DisplayName("the literals of a configured request: what is searched for, and what is hidden in its place only")
    void requestLiterals() {
        var literals = ConfigSecretRedactor.requestLiterals("https://svc:pass-word-99@h/v1?key=ab%2Bcd1234&sig=12&user={properties.u}",
                Map.of("Cookie", "sid=Zx81kQ0pLm7Tt2; theme=dark", "Idempotency-Key", "order-42-abcdef"),
                Map.of("appKey", "${vault:k}", "key", "prefix-abc123-{properties.x}"), "{\"password\":\"admin\",\"pwd\":4711,\"note\":\"hi\"}");

        assertEquals(Set.of("pass-word-99", "ab%2Bcd1234", "ab+cd1234", "sid=Zx81kQ0pLm7Tt2; theme=dark", "Zx81kQ0pLm7Tt2",
                "prefix-abc123-"), literals.values());
        assertEquals(Set.of("key", "sig"), literals.queryNames());
        assertEquals(Set.of("password", "pwd"), literals.bodyFields());
    }
}
