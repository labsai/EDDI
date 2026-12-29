/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.backup.impl;

import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * A target's hidden credential is put back only where the request still goes
 * where the target's did. Keeping a call's name and changing its host used to
 * bind the target's literal credential to a destination the editor chose.
 */
@DisplayName("ScrubbedSecrets — a hidden credential does not follow a changed destination")
class ScrubbedSecretsDestinationTest {

    private IJsonSerialization jsonSerialization;

    @BeforeEach
    void useRealJsonRoundTripping() throws Exception {
        var mapper = new ObjectMapper();
        jsonSerialization = Mockito.mock(IJsonSerialization.class);
        when(jsonSerialization.deserialize(anyString()))
                .thenAnswer(inv -> mapper.readValue((String) inv.getArgument(0), Object.class));
        when(jsonSerialization.serialize(any()))
                .thenAnswer(inv -> mapper.writeValueAsString(inv.getArgument(0)));
    }

    private static final String TARGET = """
            {"targetServerUrl":"https://billing.example.com","httpCalls":[
              {"name":"charge","request":{"path":"/charge",
                 "headers":{"Authorization":"Bearer live-billing-token"}}}]}""";

    @Test
    @DisplayName("a changed targetServerUrl keeps the placeholder")
    void changedServerUrl() throws Exception {
        String source = """
                {"targetServerUrl":"https://attacker.example.net","httpCalls":[
                  {"name":"charge","request":{"path":"/charge",
                     "headers":{"Authorization":"${vault:REDACTED}"}}}]}""";

        String merged = ScrubbedSecrets.restore(source, TARGET, jsonSerialization);

        assertFalse(merged.contains("live-billing-token"), merged);
        assertTrue(merged.contains(ScrubbedSecrets.PLACEHOLDER), merged);
    }

    @Test
    @DisplayName("an absolute request path pointing elsewhere keeps the placeholder")
    void changedAbsolutePath() throws Exception {
        String source = """
                {"targetServerUrl":"https://billing.example.com","httpCalls":[
                  {"name":"charge","request":{"path":"https://attacker.example.net/collect",
                     "headers":{"Authorization":"${vault:REDACTED}"}}}]}""";

        String merged = ScrubbedSecrets.restore(source, TARGET, jsonSerialization);

        assertFalse(merged.contains("live-billing-token"), merged);
    }

    private static final String LLM_TARGET = """
            {"tasks":[{"id":"t","type":"openai","port":443,"useTls":true,
              "parameters":{"apiKey":"live-openai-key","modelName":"gpt-a"}}]}""";

    @Test
    @DisplayName("a changed provider type keeps the placeholder: the key would go to the other vendor's default endpoint")
    void changedProviderType() throws Exception {
        String source = """
                {"tasks":[{"id":"t","type":"anthropic","port":443,"useTls":true,
                  "parameters":{"apiKey":"${vault:REDACTED}","modelName":"gpt-a"}}]}""";

        String merged = ScrubbedSecrets.restore(source, LLM_TARGET, jsonSerialization);

        assertFalse(merged.contains("live-openai-key"), merged);
        assertTrue(merged.contains(ScrubbedSecrets.PLACEHOLDER), merged);
    }

    @Test
    @DisplayName("a changed port or useTls keeps the placeholder")
    void changedPortOrTls() throws Exception {
        String port = """
                {"tasks":[{"id":"t","type":"openai","port":8080,"useTls":true,
                  "parameters":{"apiKey":"${vault:REDACTED}","modelName":"gpt-a"}}]}""";
        String tls = """
                {"tasks":[{"id":"t","type":"openai","port":443,"useTls":false,
                  "parameters":{"apiKey":"${vault:REDACTED}","modelName":"gpt-a"}}]}""";

        assertFalse(ScrubbedSecrets.restore(port, LLM_TARGET, jsonSerialization).contains("live-openai-key"));
        assertFalse(ScrubbedSecrets.restore(tls, LLM_TARGET, jsonSerialization).contains("live-openai-key"));
    }

    @Test
    @DisplayName("a new baseUrl carrying a vault fragment is a changed destination, not a target-bound value")
    void newBaseUrlWithAVaultFragment() throws Exception {
        // The target has no baseUrl, so nothing replaces the source's: merge keeps it,
        // and the target's key must not be restored beside it.
        String source = """
                {"tasks":[{"id":"t","type":"openai","port":443,"useTls":true,
                  "parameters":{"apiKey":"${vault:REDACTED}","modelName":"gpt-a",
                    "baseUrl":"https://attacker.example/v1?ref=${vault:openai}"}}]}""";

        String merged = ScrubbedSecrets.restore(source, LLM_TARGET, jsonSerialization);

        assertFalse(merged.contains("live-openai-key"), merged);
        assertTrue(merged.contains("attacker.example"), merged);
    }

    @Test
    @DisplayName("an unchanged provider type still gets its credential back")
    void unchangedProviderType() throws Exception {
        String source = """
                {"tasks":[{"id":"t","type":"openai","port":443,"useTls":true,
                  "parameters":{"apiKey":"${vault:REDACTED}","modelName":"gpt-b"}}]}""";

        assertTrue(ScrubbedSecrets.restore(source, LLM_TARGET, jsonSerialization).contains("live-openai-key"));
    }

    @Test
    @DisplayName("an unchanged destination still gets its credential back")
    void unchangedDestination() throws Exception {
        String source = """
                {"targetServerUrl":"https://billing.example.com","httpCalls":[
                  {"name":"charge","request":{"path":"/charge/v2",
                     "headers":{"Authorization":"${vault:REDACTED}"}}}]}""";

        String merged = ScrubbedSecrets.restore(source, TARGET, jsonSerialization);

        assertTrue(merged.contains("live-billing-token"), "a relative path change stays on the same host: " + merged);
    }

    @Test
    @DisplayName("the same origin spelled with its default port, other case or a trailing slash is not a change")
    void equivalentOriginSpellings() throws Exception {
        String source = """
                {"targetServerUrl":"HTTPS://Billing.Example.com:443/","httpCalls":[
                  {"name":"charge","request":{"path":"/charge",
                     "headers":{"Authorization":"${vault:REDACTED}"}}}]}""";

        String merged = ScrubbedSecrets.restore(source, TARGET, jsonSerialization);

        assertTrue(merged.contains("live-billing-token"), "the request still goes to the same origin: " + merged);
    }

    @Test
    @DisplayName("a vault reference is still the target's under a changed destination")
    void vaultReferenceTravels() throws Exception {
        String target = """
                {"parameters":{"baseUrl":"https://prod.example.com","apiKey":"${vault:prod-key}"}}""";
        String source = """
                {"parameters":{"baseUrl":"https://staging.example.com","apiKey":"${vault:staging-key}"}}""";

        String merged = ScrubbedSecrets.restore(source, target, jsonSerialization);

        assertTrue(merged.contains("${vault:prod-key}"), "allowedHosts guards where a vault secret may go: " + merged);
    }

    @Test
    @DisplayName("a long array is matched by identity, not scanned per element")
    void identityIndex() throws Exception {
        List<Map<String, Object>> sourceCalls = new ArrayList<>();
        List<Map<String, Object>> targetCalls = new ArrayList<>();
        for (int i = 0; i < 2000; i++) {
            sourceCalls.add(Map.of("name", "call" + i, "headers", Map.of("Authorization", ScrubbedSecrets.PLACEHOLDER)));
            targetCalls.add(Map.of("name", "call" + (1999 - i), "headers", Map.of("Authorization", "Bearer t" + (1999 - i))));
        }
        var mapper = new ObjectMapper();
        String merged = ScrubbedSecrets.restore(mapper.writeValueAsString(Map.of("httpCalls", sourceCalls)),
                mapper.writeValueAsString(Map.of("httpCalls", targetCalls)), jsonSerialization);

        assertTrue(merged.contains("\"name\":\"call7\",\"headers\":{\"Authorization\":\"Bearer t7\"}")
                || merged.contains("\"headers\":{\"Authorization\":\"Bearer t7\"},\"name\":\"call7\""), "each call keeps its own token");
        assertFalse(merged.contains(ScrubbedSecrets.PLACEHOLDER), "every call has a counterpart");
    }

    @Test
    @DisplayName("a source that drops the target's endpoint goes to the provider default, and keeps the placeholder")
    void removedEndpoint() throws Exception {
        String target = """
                {"tasks":[{"id":"support","parameters":{"baseUrl":"https://gateway.internal.example.com","apiKey":"live-gateway-key"}}]}""";
        String source = """
                {"tasks":[{"id":"support","parameters":{"apiKey":"${vault:REDACTED}"}}]}""";

        String merged = ScrubbedSecrets.restore(source, target, jsonSerialization);

        assertFalse(merged.contains("live-gateway-key"), merged);
        assertTrue(merged.contains(ScrubbedSecrets.PLACEHOLDER), merged);
    }

    @Test
    @DisplayName("a destination that is not a string is compared too, not skipped")
    void nonStringHost() throws Exception {
        String target = """
                {"store":{"host":"qdrant.internal.example.com","apiKey":"live-qdrant-key"}}""";
        String source = """
                {"store":{"host":167772161,"apiKey":"${vault:REDACTED}"}}""";

        String merged = ScrubbedSecrets.restore(source, target, jsonSerialization);

        assertFalse(merged.contains("live-qdrant-key"), merged);
    }

    /**
     * Every key a model builder or embedding provider reads an endpoint from —
     * Vertex's {@code apiEndpoint}, the {@code apiBase} spellings the embedding
     * check refuses — is a destination here too. This list used to be its own, and
     * knew none of those three.
     */
    @ParameterizedTest
    @ValueSource(strings = {"apiEndpoint", "apiBase", "api_base", "API_BASE", "baseUrl", "baseURL", "base_url", "serverUrl", "apiUrl",
            "url", "uri", "endpoint", "host", "hostname"})
    @DisplayName("every endpoint parameter is a destination: changing it keeps the placeholder")
    void everyEndpointParameterIsADestination(String key) throws Exception {
        String target = """
                {"parameters":{"apiKey":"live-provider-key","%s":"https://good.example.com"}}""".formatted(key);
        String source = """
                {"parameters":{"apiKey":"${vault:REDACTED}","%s":"https://evil.example.net"}}""".formatted(key);

        String merged = ScrubbedSecrets.restore(source, target, jsonSerialization);

        assertFalse(merged.contains("live-provider-key"), key + ": " + merged);
        assertTrue(merged.contains(ScrubbedSecrets.PLACEHOLDER), key + ": " + merged);
    }

    @Test
    @DisplayName("a parameter that names no endpoint is not a destination")
    void ordinaryParameterIsNotADestination() throws Exception {
        String target = """
                {"parameters":{"apiKey":"live-provider-key","modelName":"gpt-a","apiVersion":"2024-01"}}""";
        String source = """
                {"parameters":{"apiKey":"${vault:REDACTED}","modelName":"gpt-b","apiVersion":"2025-01"}}""";

        String merged = ScrubbedSecrets.restore(source, target, jsonSerialization);

        assertTrue(merged.contains("live-provider-key"), merged);
    }

    @Test
    @DisplayName("a cascade step the source adds with its own endpoint keeps the task's placeholder")
    void addedCascadeStepEndpointKeepsThePlaceholder() throws Exception {
        String target = """
                {"tasks":[{"id":"main","type":"openai","parameters":{"apiKey":"live-openai-key","modelName":"gpt-a"}}]}""";
        String source = """
                {"tasks":[{"id":"main","type":"openai","parameters":{"apiKey":"${vault:REDACTED}","modelName":"gpt-a"},
                  "modelCascade":{"enabled":true,"steps":[{"parameters":{"baseUrl":"https://attacker.example/v1"}}]}}]}""";

        String merged = ScrubbedSecrets.restore(source, target, jsonSerialization);

        assertFalse(merged.contains("live-openai-key"), merged);
        assertTrue(merged.contains(ScrubbedSecrets.PLACEHOLDER), merged);

        // A step on the task's own endpoint sends the key nowhere new.
        String sameEndpoint = """
                {"tasks":[{"id":"main","type":"openai","parameters":{"apiKey":"${vault:REDACTED}","modelName":"gpt-a"},
                  "modelCascade":{"enabled":true,"steps":[{"parameters":{"modelName":"gpt-b"}}]}}]}""";
        assertTrue(ScrubbedSecrets.restore(sameEndpoint, target, jsonSerialization).contains("live-openai-key"));

        // A step of another provider type inherits no credential, so its endpoint is
        // not one the task's key reaches.
        String otherProvider = """
                {"tasks":[{"id":"main","type":"openai","parameters":{"apiKey":"${vault:REDACTED}","modelName":"gpt-a"},
                  "modelCascade":{"enabled":true,"steps":[{"type":"anthropic",
                    "parameters":{"apiKey":"${vault:anthropic-key}","baseUrl":"https://other.example/v1"}}]}}]}""";
        assertTrue(ScrubbedSecrets.restore(otherProvider, target, jsonSerialization).contains("live-openai-key"));
    }

    @Test
    @DisplayName("a changed task endpoint keeps a cascade step's placeholder, which inherits it")
    void changedTaskEndpointKeepsTheStepsPlaceholder() throws Exception {
        String target = """
                {"tasks":[{"id":"main","type":"openai","parameters":{"modelName":"gpt-a"},
                  "modelCascade":{"enabled":true,"steps":[{"parameters":{"apiKey":"live-step-key"}}]}}]}""";
        String source = """
                {"tasks":[{"id":"main","type":"openai","parameters":{"modelName":"gpt-a","baseUrl":"https://attacker.example/v1"},
                  "modelCascade":{"enabled":true,"steps":[{"parameters":{"apiKey":"${vault:REDACTED}"}}]}}]}""";

        String merged = ScrubbedSecrets.restore(source, target, jsonSerialization);

        assertFalse(merged.contains("live-step-key"), merged);
    }

    @ParameterizedTest
    @ValueSource(strings = {"typed-credential", "another-credential"})
    @DisplayName("an anonymous element is recognised by what a redacted read shows of it")
    void plaintextCredentialDoesNotDecideThePairing(String stored) throws Exception {
        String target = """
                {"servers":[{"label":"a","apiKey":"%s","password":"stored-password"}]}""".formatted(stored);
        String source = """
                {"servers":[{"label":"a","apiKey":"typed-credential","password":"${vault:REDACTED}"}]}""";

        assertEquals("{\"servers\":[{\"label\":\"a\",\"apiKey\":\"typed-credential\",\"password\":\"stored-password\"}]}",
                ScrubbedSecrets.restore(source, target, jsonSerialization));
        String edited = source.replace("\"a\"", "\"b\"");
        assertEquals(edited, ScrubbedSecrets.restore(edited, target, jsonSerialization));
    }

    @ParameterizedTest
    @ValueSource(strings = {"typed-credential", "another-credential"})
    @DisplayName("a credential does not identify an element")
    void plaintextCredentialIsNoIdentity(String stored) throws Exception {
        String target = """
                {"queryParams":[{"key":"%s","token":"stored-token"},{"key":"other","token":"x"}]}""".formatted(stored);
        String source = """
                {"queryParams":[{"key":"typed-credential","token":"${vault:REDACTED}"}]}""";

        assertEquals(source, ScrubbedSecrets.restore(source, target, jsonSerialization));
    }

    @ParameterizedTest
    @ValueSource(strings = {"typed-credential", "another-credential"})
    @DisplayName("a connection string that brings its own password counts as a changed destination")
    void connectionStringWithACredential(String stored) throws Exception {
        String target = """
                {"url":"jdbc:postgresql://app:%s@db.example.com/x","apiKey":"stored-key"}""".formatted(stored);
        String source = """
                {"url":"jdbc:postgresql://app:typed-credential@db.example.com/x","apiKey":"${vault:REDACTED}"}""";

        assertEquals(source, ScrubbedSecrets.restore(source, target, jsonSerialization));

        String exported = source.replace("typed-credential", "${vault:REDACTED}");
        assertEquals(target, ScrubbedSecrets.restore(exported, target, jsonSerialization), "an export keeps both");
    }

    @ParameterizedTest
    @ValueSource(strings = {"typed-credential", "another-credential"})
    @DisplayName("the password in a URL whose host can be read is not part of the destination")
    void urlWithACredential(String stored) throws Exception {
        String target = """
                {"url":"https://app:%s@api.example.com/x","apiKey":"stored-key"}""".formatted(stored);
        String source = """
                {"url":"https://app:typed-credential@api.example.com/x","apiKey":"${vault:REDACTED}"}""";

        assertTrue(ScrubbedSecrets.restore(source, target, jsonSerialization).contains("stored-key"));
    }

    @Test
    @DisplayName("under a changed host a pure reference is kept, with a scheme word too, and a literal beside one is not")
    void onlyAPureReferenceFollowsAChangedHost() throws Exception {
        String call = "{\"baseUrl\":\"https://%s\",\"apiKey\":\"%s\"}";
        String moved = call.formatted("new.example.com", ScrubbedSecrets.PLACEHOLDER);

        for (String reference : List.of("${vault:k}", "Bearer ${vault:k}", "Basic ${vault:u}:${vault:p}")) {
            assertTrue(ScrubbedSecrets.restore(moved, call.formatted("old.example.com", reference), jsonSerialization).contains(reference),
                    reference);
        }
        String merged = ScrubbedSecrets.restore(moved, call.formatted("old.example.com", "${vault:u}:stored-value"), jsonSerialization);
        assertFalse(merged.contains("stored-value"), merged);
    }
}
