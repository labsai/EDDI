/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.backup.impl;

import ai.labs.eddi.configs.apicalls.model.ApiCallsConfiguration;
import ai.labs.eddi.configs.snippets.model.PromptSnippet;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What a merge import writes where the archive has only the placeholder of a
 * credential.
 */
class ExistingCredentialsTest {

    private static final String X = "${vault:REDACTED}";

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final IJsonSerialization json = new JsonSerialization(mapper);

    @Test
    @DisplayName("an LLM task keeps its stored key and takes everything else from the archive")
    void llmKeyIsKept() throws Exception {
        var kept = ExistingCredentials.keepIn(llm("openai", X, "new-model"), llm("openai", "stored-value", "old-model"), json);

        assertEquals("stored-value", parameter(kept.document(), "apiKey"));
        assertEquals("new-model", parameter(kept.document(), "modelName"));
        assertTrue(kept.findings().isEmpty(), kept.findings().toString());
    }

    @Test
    @DisplayName("a real vault reference in the archive is written, unlike in a sync")
    void archiveReferenceIsWritten() throws Exception {
        assertEquals("${vault:new-key}",
                parameter(ExistingCredentials.keepIn(llm("openai", "${vault:new-key}", "m"), llm("openai", "${vault:old-key}", "m"), json)
                        .document(), "apiKey"));
        assertEquals("${vault:old-key}",
                parameter(ExistingCredentials.keepIn(llm("openai", X, "m"), llm("openai", "${vault:old-key}", "m"), json).document(), "apiKey"));
    }

    @Test
    @DisplayName("a stored literal does not follow a changed provider or host")
    void literalDoesNotFollowAChangedDestination() throws Exception {
        assertEquals(X, parameter(ExistingCredentials.keepIn(llm("mistral", X, "m"), llm("openai", "stored-value", "m"), json).document(),
                "apiKey"));

        String call = "{\"targetServerUrl\":\"%s\",\"httpCalls\":[{\"name\":\"a\",\"request\":{\"headers\":{\"Authorization\":\"%s\"}}}]}";
        var stored = mapper.readValue(call.formatted("https://api.example.com", "Bearer stored-value"), ApiCallsConfiguration.class);
        var same = mapper.readValue(call.formatted("https://api.example.com/v2", "Bearer " + X), ApiCallsConfiguration.class);
        var moved = mapper.readValue(call.formatted("https://other.example.com", "Bearer " + X), ApiCallsConfiguration.class);
        // Compared as written: this reference is not replaced by the stored host.
        var referenced = mapper.readValue(call.formatted("https://${vault:host}", "Bearer " + X), ApiCallsConfiguration.class);

        assertTrue(json.serialize(ExistingCredentials.keepIn(same, stored, json).document()).contains("Bearer stored-value"));
        assertFalse(json.serialize(ExistingCredentials.keepIn(moved, stored, json).document()).contains("stored-value"));
        assertFalse(json.serialize(ExistingCredentials.keepIn(referenced, stored, json).document()).contains("stored-value"));
    }

    @Test
    @DisplayName("a longer text around a credential stays as stored and is named")
    void longerTextAroundACredential() {
        var stored = snippet("Call it with token stored-value, politely.");

        var kept = ExistingCredentials.keepIn(snippet("Use token " + X + " now."), stored, json);

        assertEquals(stored.getContent(), kept.document().getContent());
        assertEquals(1, kept.findings().size());
        assertTrue(kept.findings().getFirst().contains("$.content"), kept.findings().getFirst());
        assertFalse(kept.findings().getFirst().contains("stored-value"), kept.findings().getFirst());
    }

    @Test
    @DisplayName("the findings do not depend on the stored credential: a right guess at it reads like a wrong one")
    void findingsDoNotDependOnTheStoredValue() throws Exception {
        for (String guess : List.of("s" + X, "sto" + X, X + "value", X + "red" + X, "Bearer " + X, X)) {
            var archive = llm("openai", guess, "m");
            assertEquals(ExistingCredentials.keepIn(archive, llm("openai", "other", "m"), json).findings(),
                    ExistingCredentials.keepIn(archive, llm("openai", "stored-value", "m"), json).findings(), guess);
        }
        assertTrue(ExistingCredentials.keepIn(llm("openai", "Bearer " + X, "m"), llm("openai", "Bearer stored-value", "m"), json).findings()
                .isEmpty(), "a scheme word is no text to report");
    }

    @Test
    @DisplayName("without a placeholder, or without a stored document, the archive's document is written as it is")
    void nothingToKeep() throws Exception {
        var plain = llm("openai", "${vault:key}", "m");
        assertSame(plain, ExistingCredentials.keepIn(plain, llm("openai", "stored-value", "m"), json).document());
        var scrubbed = llm("openai", X, "m");
        assertSame(scrubbed, ExistingCredentials.keepIn(scrubbed, null, json).document());
    }

    @Test
    @DisplayName("when the two cannot be combined nothing is written, and the error tells nothing of the content")
    void refusesInsteadOfOverwriting() throws Exception {
        var broken = mock(IJsonSerialization.class);
        when(broken.serialize(any())).thenThrow(new IOException("stored-value"));

        var refused = assertThrows(IllegalStateException.class,
                () -> ExistingCredentials.keepIn(llm("openai", X, "m"), llm("openai", "stored-value", "m"), broken));

        assertFalse(refused.getMessage().contains("stored-value"), refused.getMessage());
        assertNull(refused.getCause());
    }

    @Test
    @DisplayName("workflow steps keep their stored keys although the import has moved their references to new versions")
    void workflowSteps() throws Exception {
        var stored = workflow(step(1, "a", "k1"), step(1, "b", "k2"));

        var kept = ExistingCredentials.keepIn(workflow(step(2, "a", X), step(2, "edited", X)), stored, json).document();

        assertEquals("k1", key(kept, 0));
        assertEquals("k2", key(kept, 1));
        assertTrue(kept.getWorkflowSteps().getFirst().getConfig().get("uri").toString().endsWith("?version=2"), "the new version stays");
        // Both steps changed: nothing proves which is which.
        var unclear = ExistingCredentials.keepIn(workflow(step(2, "x", X), step(2, "y", X)), stored, json).document();
        assertEquals(X, key(unclear, 0));
        // A reference of the archive is written here as well.
        assertEquals("${vault:new}", key(ExistingCredentials.keepIn(workflow(step(2, "a", "${vault:new}"), step(2, "b", X)), stored, json)
                .document(), 0));
    }

    @Test
    @DisplayName("a schedule keeps the credential in its message and metadata, and stays the same object")
    void schedule() {
        var stored = new ScheduleConfiguration();
        stored.setMessage("report with stored-value");
        stored.setMetadata(Map.of("token", "stored-token", "topic", "old"));
        var imported = new ScheduleConfiguration();
        imported.setMessage("daily report with " + X);
        imported.setMetadata(Map.of("token", X, "topic", "new"));

        List<String> findings = ExistingCredentials.keepInSchedule(imported, stored);

        assertEquals("report with stored-value", imported.getMessage());
        assertEquals(Map.of("token", "stored-token", "topic", "new"), imported.getMetadata());
        assertEquals(1, findings.size());
        assertTrue(findings.getFirst().contains("$.message") && !findings.getFirst().contains("$.metadata"), findings.getFirst());

        var untouched = new ScheduleConfiguration();
        untouched.setMessage("hello");
        assertTrue(ExistingCredentials.keepInSchedule(untouched, stored).isEmpty());
        assertEquals("hello", untouched.getMessage());
        assertFalse(untouched.hasMetadata(), "a field the archive did not have still counts as absent");
    }

    private LlmConfiguration llm(String type, String apiKey, String model) throws Exception {
        return mapper.readValue(mapper.writeValueAsString(Map.of("tasks", List.of(Map.of("id", "t", "type", type, "actions", List.of("*"),
                "parameters", Map.of("apiKey", apiKey, "modelName", model))))), LlmConfiguration.class);
    }

    private static String parameter(LlmConfiguration llm, String name) {
        return llm.tasks().getFirst().getParameters().get(name);
    }

    private static PromptSnippet snippet(String content) {
        var snippet = new PromptSnippet();
        snippet.setName("s");
        snippet.setContent(content);
        return snippet;
    }

    private WorkflowConfiguration workflow(Object... steps) throws Exception {
        return mapper.readValue(mapper.writeValueAsString(Map.of("workflowSteps", steps)), WorkflowConfiguration.class);
    }

    private static Map<String, Object> step(int version, String content, String apiKey) {
        return Map.of("type", "eddi://ai.labs.parser", "config", Map.of(
                "uri", "eddi://ai.labs.parser/parserstore/parsers/aaaa11112222333344445555?version=" + version,
                "semanticFallback", Map.of("embeddingProvider", "openai", "embeddingParameters", Map.of("apiKey", apiKey),
                        "examples", List.of(Map.of("text", content)))));
    }

    private static Object key(WorkflowConfiguration workflow, int step) {
        var fallback = (Map<?, ?>) workflow.getWorkflowSteps().get(step).getConfig().get("semanticFallback");
        return ((Map<?, ?>) fallback.get("embeddingParameters")).get("apiKey");
    }
}
