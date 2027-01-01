/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security;

import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import io.quarkus.security.identity.SecurityIdentity;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfigBuilder;
import jakarta.ws.rs.ForbiddenException;
import org.eclipse.microprofile.config.Config;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Before this, any {@code eddi-editor} could save an LLM config that spent the
 * server's own cloud identity (Bedrock, Vertex, OCI), made Jlama download any
 * model to any writable path, or wrote every prompt and response — other users'
 * conversations included — to the server log.
 */
@DisplayName("LlmProviderAuthorPolicy")
class LlmProviderAuthorPolicyTest {

    private SecurityIdentity editor;
    private SecurityIdentity admin;

    @BeforeEach
    void setUp() {
        editor = mock(SecurityIdentity.class);
        when(editor.hasRole("eddi-editor")).thenReturn(true);
        admin = mock(SecurityIdentity.class);
        when(admin.hasRole("eddi-admin")).thenReturn(true);
    }

    private static LlmProviderAuthorPolicy policy(SecurityIdentity identity, boolean authorization, List<String> restricted,
                                                  boolean loggingAllowed, String jlamaDir) {
        return new LlmProviderAuthorPolicy(identity, mock(IJsonSerialization.class), authorization, restricted, List.of("bedrock", "vertex"),
                loggingAllowed, Optional.ofNullable(jlamaDir));
    }

    static Config config(Map<String, String> values) {
        return new SmallRyeConfigBuilder().withSources(new PropertiesConfigSource(values, "test", 500)).build();
    }

    private LlmProviderAuthorPolicy asEditor() {
        return policy(editor, true, List.of("bedrock", "gemini-vertex", "oracle-genai", "jlama"), false, null);
    }

    @Test
    @DisplayName("refusesNewProvider and refusesNewContentLogging answer as requireMayAuthor would for a new configuration")
    void refusalsForANewConfiguration() {
        var policy = asEditor();
        assertTrue(policy.refusesNewProvider(" Bedrock ", false));
        assertThrows(ForbiddenException.class, () -> policy.requireMayAuthor(task("bedrock", "\"modelId\":\"m\""), null, "langchain"));
        assertFalse(policy.refusesNewProvider("bedrock", true), "an administrator");
        assertFalse(policy.refusesNewProvider("anthropic", false), "not restricted");
        assertFalse(policy(editor, false, List.of("bedrock"), false, null).refusesNewProvider("bedrock", false), "authorization off");

        assertTrue(policy.refusesNewContentLogging(false));
        assertFalse(policy.refusesNewContentLogging(true));
        assertFalse(policy(editor, true, List.of("bedrock"), true, null).refusesNewContentLogging(false), "editors allowed");
        assertFalse(policy(editor, false, List.of("bedrock"), false, null).refusesNewContentLogging(false), "authorization off");
    }

    private static String task(String type, String parameters) {
        return "{\"tasks\":[{\"id\":\"t1\",\"type\":\"" + type + "\",\"parameters\":{" + parameters + "}}]}";
    }

    @Nested
    @DisplayName("restricted providers")
    class Restricted {

        @Test
        @DisplayName("an editor may not create a Bedrock config — it spends the server's AWS identity")
        void editorRefused() {
            var e = assertThrows(ForbiddenException.class,
                    () -> asEditor().requireMayAuthor(task("bedrock", "\"modelId\":\"big-model\",\"region\":\"us-east-1\""), null, "langchain"));
            assertTrue(e.getMessage().contains("bedrock"), e.getMessage());
        }

        @Test
        @DisplayName("an explicitly empty eddi.llm.restricted-providers restricts nothing; unset keeps the default list")
        void emptyListRestrictsNothing() {
            Config empty = config(Map.of(LlmProviderAuthorPolicy.RESTRICTED_PROVIDERS_PROPERTY, "",
                    LlmProviderAuthorPolicy.RESTRICTED_EMBEDDING_PROVIDERS_PROPERTY, ""));
            assertEquals(Set.of(), LlmProviderAuthorPolicy.configuredProviders(empty, LlmProviderAuthorPolicy.RESTRICTED_PROVIDERS_PROPERTY,
                    LlmProviderAuthorPolicy.DEFAULT_RESTRICTED_PROVIDERS));
            var unrestricted = new LlmProviderAuthorPolicy(editor, mock(IJsonSerialization.class), true, empty, false, Optional.empty());
            assertDoesNotThrow(() -> unrestricted.requireMayAuthor(task("bedrock", "\"modelId\":\"m\""), null, "langchain"));

            Config unset = config(Map.of());
            assertEquals(Set.of("bedrock", "gemini-vertex", "oracle-genai", "jlama"), LlmProviderAuthorPolicy.configuredProviders(unset,
                    LlmProviderAuthorPolicy.RESTRICTED_PROVIDERS_PROPERTY, LlmProviderAuthorPolicy.DEFAULT_RESTRICTED_PROVIDERS));
            var defaults = new LlmProviderAuthorPolicy(editor, mock(IJsonSerialization.class), true, unset, false, Optional.empty());
            assertThrows(ForbiddenException.class, () -> defaults.requireMayAuthor(task("bedrock", "\"modelId\":\"m\""), null, "langchain"));
        }

        @Test
        @DisplayName("an editor may not swap, weaken or take off the guardrail of an administrator's Bedrock task")
        void guardrailIsTheAdministrators() {
            String guarded = "\"modelId\":\"m\",\"guardrailId\":\"g1\",\"guardrailVersion\":\"3\"";
            String stored = task("bedrock", guarded);
            assertDoesNotThrow(() -> asEditor().requireMayAuthor(task("bedrock", guarded + ",\"systemMessage\":\"b\""), stored, "langchain"));
            for (String changed : List.of("\"modelId\":\"m\"", guarded.replace("g1", "g2"), guarded.replace("\"3\"", "\"DRAFT\""),
                    guarded + ",\"guardrailStreamMode\":\"async\"")) {
                assertThrows(ForbiddenException.class, () -> asEditor().requireMayAuthor(task("bedrock", changed), stored, "langchain"), changed);
            }
        }

        @Test
        @DisplayName("refusesNamedModel: a model another document only names, judged for the caller")
        void namedModel() {
            assertTrue(asEditor().refusesNamedModel("{\"type\":\"bedrock\",\"parameters\":{\"modelId\":\"m\"}}"));
            assertTrue(asEditor().refusesNamedModel("{\"embeddingProvider\":\"vertex\",\"embeddingParameters\":{}}"));
            assertTrue(asEditor().refusesNamedModel("{\"type\":\"${vars:p}\",\"parameters\":{}}"));
            assertFalse(asEditor().refusesNamedModel("{\"type\":\"openai\",\"parameters\":{\"logRequests\":\"true\"}}"));
            assertFalse(policy(admin, true, List.of("bedrock"), false, null).refusesNamedModel("{\"type\":\"bedrock\",\"parameters\":{}}"));
        }

        @Test
        @DisplayName("Vertex, OCI and Jlama are restricted too; a provider with its own key is not")
        void otherProviders() {
            var policy = asEditor();
            assertThrows(ForbiddenException.class, () -> policy.requireMayAuthor(task("gemini-vertex", "\"project\":\"p\""), null, "langchain"));
            assertThrows(ForbiddenException.class, () -> policy.requireMayAuthor(task("oracle-genai", "\"profile\":\"DEFAULT\""), null, "langchain"));
            assertThrows(ForbiddenException.class,
                    () -> policy.requireMayAuthor(task("jlama", "\"modelName\":\"some/huge-model\""), null, "langchain"));
            assertDoesNotThrow(() -> policy.requireMayAuthor(task("openai", "\"modelName\":\"gpt-4o\""), null, "langchain"));
        }

        @Test
        @DisplayName("an administrator may, and so may anyone with authorization off")
        void adminAllowed() {
            String bedrock = task("bedrock", "\"modelId\":\"big-model\"");
            assertDoesNotThrow(() -> policy(admin, true, List.of("bedrock"), false, null).requireMayAuthor(bedrock, null, "langchain"));
            assertDoesNotThrow(() -> policy(editor, false, List.of("bedrock"), false, null).requireMayAuthor(bedrock, null, "langchain"));
        }

        @Test
        @DisplayName("an editor may edit the prompt of an administrator's Bedrock config, not re-point it")
        void carryOver() {
            String stored = task("bedrock", "\"modelId\":\"m1\",\"region\":\"eu-west-1\",\"systemMessage\":\"old\"");
            var policy = asEditor();

            assertDoesNotThrow(() -> policy.requireMayAuthor(task("bedrock", "\"modelId\":\"m1\",\"region\":\"eu-west-1\",\"systemMessage\":\"new\""),
                    stored, "langchain"));
            assertThrows(ForbiddenException.class,
                    () -> policy.requireMayAuthor(task("bedrock", "\"modelId\":\"m2\",\"region\":\"eu-west-1\",\"systemMessage\":\"old\""), stored,
                            "langchain"));
            assertThrows(ForbiddenException.class,
                    () -> policy.requireMayAuthor(task("bedrock", "\"modelId\":\"m1\",\"region\":\"us-east-1\",\"systemMessage\":\"old\""), stored,
                            "langchain"));
        }

        @Test
        @DisplayName("switching a task to a restricted provider is refused even when the document existed")
        void switchRefused() {
            assertThrows(ForbiddenException.class, () -> asEditor().requireMayAuthor(task("bedrock", "\"modelId\":\"m1\""),
                    task("openai", "\"modelName\":\"gpt-4o\""), "langchain"));
        }

        @Test
        @DisplayName("a provider named anywhere counts — a guardrail's, a cascade step's, a summary's")
        void nestedProviders() {
            var policy = asEditor();
            String guardrail = "{\"tasks\":[{\"type\":\"openai\",\"parameters\":{},\"inputGuardrails\":[{\"type\":\"classifier\","
                    + "\"parameters\":{\"provider\":\"bedrock\",\"modelId\":\"x\"}}]}]}";
            String cascade = "{\"tasks\":[{\"type\":\"openai\",\"modelCascade\":{\"steps\":[{\"type\":\"oracle-genai\",\"parameters\":{}}]}}]}";
            String summary = "{\"tasks\":[{\"type\":\"openai\",\"conversationSummary\":{\"llmProvider\":\"gemini-vertex\",\"llmModel\":\"x\"}}]}";
            String group = "{\"contextWindow\":{\"enabled\":true,\"llmProvider\":\"Bedrock\",\"llmModel\":\"x\"}}";
            assertThrows(ForbiddenException.class, () -> policy.requireMayAuthor(guardrail, null, "langchain"));
            assertThrows(ForbiddenException.class, () -> policy.requireMayAuthor(cascade, null, "langchain"));
            // A judge or step with no parameters map is a model specification all the same.
            String bareJudge = "{\"tasks\":[{\"type\":\"openai\",\"parameters\":{},\"modelCascade\":{\"judgeModel\":{\"type\":\"${vars:j}\"}}}]}";
            assertThrows(ForbiddenException.class, () -> policy.requireMayAuthor(bareJudge, null, "langchain"));
            String bareStep = "{\"tasks\":[{\"type\":\"openai\",\"parameters\":{},\"modelCascade\":{\"steps\":[{\"type\":\"${vars:p}\"}]}}]}";
            assertThrows(ForbiddenException.class, () -> policy.requireMayAuthor(bareStep, null, "langchain"));
            assertThrows(ForbiddenException.class, () -> policy.requireMayAuthor(summary, null, "langchain"));
            assertThrows(ForbiddenException.class, () -> policy.requireMayAuthor(group, null, "group"));
        }

        @Test
        @DisplayName("embedding providers with ambient credentials are restricted in a knowledge base")
        void embeddingProviders() {
            var policy = asEditor();
            assertThrows(ForbiddenException.class,
                    () -> policy.requireMayAuthor("{\"embeddingProvider\":\"bedrock\",\"embeddingParameters\":{\"region\":\"x\"}}", null, "rag"));
            assertThrows(ForbiddenException.class, () -> policy.requireMayAuthor("{\"embeddingProvider\":\"vertex\"}", null, "rag"));
            assertDoesNotThrow(() -> policy.requireMayAuthor("{\"embeddingProvider\":\"openai\"}", null, "rag"));
        }

        @Test
        @DisplayName("the list is the operator's: an empty one restricts nothing")
        void operatorList() {
            assertDoesNotThrow(() -> policy(editor, true, List.of(), false, "base").requireMayAuthor(task("bedrock", "\"modelId\":\"m\""), null,
                    "langchain"));
        }
    }

    @Nested
    @DisplayName("indirect provider names")
    class Indirect {

        @Test
        @DisplayName("a provider given as ${vars:...} or a template is refused — it could resolve to a restricted one")
        void variableOrTemplateRefused() {
            var policy = asEditor();
            assertThrows(ForbiddenException.class, () -> policy.requireMayAuthor(task("${vars:provider}", "\"modelId\":\"m\""), null, "langchain"));
            assertThrows(ForbiddenException.class, () -> policy.requireMayAuthor(task("{context.p}", ""), null, "langchain"));
            assertThrows(ForbiddenException.class, () -> policy.requireMayAuthor(task("{properties.x}", ""), null, "langchain"));
            String cascade = "{\"tasks\":[{\"type\":\"openai\",\"parameters\":{},\"modelCascade\":{\"steps\":[{\"type\":\"${vars:p}\","
                    + "\"parameters\":{}}],\"judgeModel\":{\"type\":\"${vars:j}\",\"parameters\":{}}}}]}";
            assertThrows(ForbiddenException.class, () -> policy.requireMayAuthor(cascade, null, "langchain"));
            assertThrows(ForbiddenException.class,
                    () -> policy.requireMayAuthor("{\"contextWindow\":{\"llmProvider\":\"${vars:p}\",\"llmModel\":\"x\"}}", null, "group"));
            assertThrows(ForbiddenException.class, () -> policy.requireMayAuthor("{\"embeddingProvider\":\"${vars:e}\"}", null, "rag"));
        }

        @Test
        @DisplayName("an unchanged indirect provider an administrator stored is carried over")
        void carryOver() {
            String stored = task("${vars:provider}", "\"systemMessage\":\"a\"");
            assertDoesNotThrow(() -> asEditor().requireMayAuthor(task("${vars:provider}", "\"systemMessage\":\"b\""), stored, "langchain"));
        }

        @Test
        @DisplayName("case and whitespace do not hide a restricted provider")
        void normalisation() {
            var policy = asEditor();
            assertThrows(ForbiddenException.class, () -> policy.requireMayAuthor(task(" Bedrock ", "\"modelId\":\"m\""), null, "langchain"));
            assertThrows(ForbiddenException.class, () -> policy.requireMayAuthor(task("JLAMA", ""), null, "langchain"));
        }

        @Test
        @DisplayName("a log flag given as a variable counts as on")
        void variableLogFlag() {
            assertThrows(ForbiddenException.class,
                    () -> asEditor().requireMayAuthor(task("openai", "\"logRequests\":\"${vars:debug}\""), null, "langchain"));
        }
    }

    @Nested
    @DisplayName("content logging")
    class ContentLogging {

        @Test
        @DisplayName("an editor may not turn on request or response logging")
        void refused() {
            var policy = asEditor();
            assertThrows(ForbiddenException.class, () -> policy.requireMayAuthor(task("openai", "\"logRequests\":\"true\""), null, "langchain"));
            assertThrows(ForbiddenException.class, () -> policy.requireMayAuthor(task("anthropic", "\"logResponses\":\"TRUE\""), null, "langchain"));
            assertThrows(ForbiddenException.class,
                    () -> policy.requireMayAuthor(task("gemini", "\"logRequestsAndResponses\":\"{properties.debug}\""), null, "langchain"));
            assertDoesNotThrow(
                    () -> policy.requireMayAuthor(task("openai", "\"logRequests\":\"false\",\"logResponses\":\"false\""), null, "langchain"));
        }

        @Test
        @DisplayName("a flag stored as a variable is not the flag switched on: only the value the administrator wrote carries over")
        void valueCounts() {
            String stored = task("gemini", "\"logRequestsAndResponses\":\"${vars:debug}\",\"systemMessage\":\"a\"");
            assertDoesNotThrow(() -> asEditor().requireMayAuthor(
                    task("gemini", "\"logRequestsAndResponses\":\"${vars:debug}\",\"systemMessage\":\"b\""), stored, "langchain"));
            assertDoesNotThrow(() -> asEditor().requireMayAuthor(task("gemini", "\"logRequestsAndResponses\":\"false\""), stored, "langchain"),
                    "switching it off needs nobody");
            var e = assertThrows(ForbiddenException.class,
                    () -> asEditor().requireMayAuthor(task("gemini", "\"logRequestsAndResponses\":\"true\""), stored, "langchain"));
            assertTrue(e.getMessage().contains("'logRequestsAndResponses'"), e.getMessage());
        }

        @Test
        @DisplayName("an unchanged flag an administrator set stays editable around; the operator may allow editors")
        void carryOverAndOptIn() {
            String stored = task("openai", "\"logRequests\":\"true\",\"systemMessage\":\"a\"");
            assertDoesNotThrow(() -> asEditor().requireMayAuthor(task("openai", "\"logRequests\":\"true\",\"systemMessage\":\"b\""), stored,
                    "langchain"));
            assertDoesNotThrow(() -> policy(editor, true, List.of(), true, null).requireMayAuthor(task("openai", "\"logRequests\":\"true\""), null,
                    "langchain"));
        }
    }

    @Nested
    @DisplayName("Jlama paths")
    class JlamaPaths {

        private final Path base = Path.of("jlama-base-dir").toAbsolutePath().normalize();

        /** Jlama taken off the restricted list, so only the path rule speaks. */
        private LlmProviderAuthorPolicy editorWithBase(String dir) {
            return policy(editor, true, List.of("bedrock"), false, dir);
        }

        private String jlama(String key, String value) {
            return task("jlama", "\"" + key + "\":" + "\"" + value.replace("\\", "\\\\") + "\"");
        }

        @Test
        @DisplayName("without a base directory only an administrator may set a path")
        void noBase() {
            assertThrows(ForbiddenException.class, () -> editorWithBase(null).requireMayAuthor(jlama("modelCachePath", "/var/models"), null,
                    "langchain"));
            assertDoesNotThrow(() -> editorWithBase(null).requireMayAuthor(task("jlama", "\"modelName\":\"m\""), null, "langchain"));
        }

        @Test
        @DisplayName("with a base directory a path under it is accepted, relative or absolute")
        void inside() {
            var policy = editorWithBase(base.toString());
            assertDoesNotThrow(() -> policy.requireMayAuthor(jlama("modelCachePath", "models/a"), null, "langchain"));
            assertDoesNotThrow(() -> policy.requireMayAuthor(jlama("workingDirectory", base.resolve("work").toString()), null, "langchain"));
        }

        @Test
        @DisplayName("traversal and absolute paths outside the base are refused")
        void outside() {
            var policy = editorWithBase(base.toString());
            assertThrows(ForbiddenException.class, () -> policy.requireMayAuthor(jlama("modelCachePath", "../escape"), null, "langchain"));
            assertThrows(ForbiddenException.class, () -> policy.requireMayAuthor(jlama("modelCachePath", "models/../../escape"), null, "langchain"));
            assertThrows(ForbiddenException.class,
                    () -> policy.requireMayAuthor(jlama("workingDirectory", base.getParent().resolve("elsewhere").toString()), null, "langchain"));
            // A sibling whose name starts with the base's is not under it.
            assertThrows(ForbiddenException.class,
                    () -> policy.requireMayAuthor(jlama("modelCachePath", base.getParent().resolve(base.getFileName() + "-evil").toString()), null,
                            "langchain"));
        }

        @Test
        @DisplayName("an unchanged path an administrator set is carried over")
        void carryOver() {
            String stored = jlama("modelCachePath", "/var/models");
            assertDoesNotThrow(() -> editorWithBase(null).requireMayAuthor(stored, stored, "langchain"));
        }

        @Test
        @DisplayName("an untyped cascade step under a Jlama task is judged on its own path, Jlama unrestricted")
        void untypedCascadeStepUnderJlamaTask() {
            String cascade = "{\"tasks\":[{\"id\":\"t1\",\"type\":\"jlama\",\"parameters\":{\"modelName\":\"m\"},"
                    + "\"modelCascade\":{\"steps\":[{\"parameters\":{\"modelCachePath\":\"/var/models\"}}]}}]}";
            assertThrows(ForbiddenException.class, () -> editorWithBase(null).requireMayAuthor(cascade, null, "langchain"));
            // Under the base directory it is an editor's to set.
            assertDoesNotThrow(() -> editorWithBase(base.toString()).requireMayAuthor(cascade.replace("/var/models", "models/a"), null,
                    "langchain"));
        }

        @Test
        @DisplayName("a Jlama step under another provider's task does not inherit the task's path, as at run time; its own path is judged")
        void jlamaStepOfAnotherProviderJudgedOnItsOwnPath() {
            String cascade = "{\"tasks\":[{\"id\":\"t1\",\"type\":\"openai\",\"parameters\":{\"modelCachePath\":\"/var/models\"},"
                    + "\"modelCascade\":{\"steps\":[{\"type\":\"jlama\",\"parameters\":{\"modelName\":\"m\"}}]}}]}";
            // CascadingModelExecutor.mergeParams hands a step of another provider no
            // path of its task's: the step never runs on /var/models.
            assertDoesNotThrow(() -> editorWithBase(null).requireMayAuthor(cascade, null, "langchain"));
            String ownPath = "{\"tasks\":[{\"id\":\"t1\",\"type\":\"openai\",\"parameters\":{},"
                    + "\"modelCascade\":{\"steps\":[{\"type\":\"jlama\",\"parameters\":{\"modelCachePath\":\"/var/models\"}}]}}]}";
            assertThrows(ForbiddenException.class, () -> editorWithBase(null).requireMayAuthor(ownPath, null, "langchain"));
            // Carried over unchanged, as any administrator's path.
            assertDoesNotThrow(() -> editorWithBase(null).requireMayAuthor(ownPath, ownPath, "langchain"));
        }
    }

    @Nested
    @DisplayName("review round: task identity, cascade inheritance, restorability")
    class ReviewRound {

        private String twoTasks(String firstLog, String secondLog) {
            return "{\"tasks\":[{\"id\":\"a\",\"type\":\"openai\",\"parameters\":{\"logRequests\":\"" + firstLog + "\"}},"
                    + "{\"id\":\"b\",\"type\":\"openai\",\"parameters\":{\"logRequests\":\"" + secondLog + "\"}}]}";
        }

        @Test
        @DisplayName("a logging approval cannot be moved from one task to another")
        void loggingBoundToItsTask() {
            String stored = twoTasks("true", "false");
            assertThrows(ForbiddenException.class, () -> asEditor().requireMayAuthor(twoTasks("false", "true"), stored, "langchain"));
            assertDoesNotThrow(() -> asEditor().requireMayAuthor(twoTasks("true", "false"), stored, "langchain"));
        }

        private String bedrockWithStep(String stepParameters) {
            return "{\"tasks\":[{\"id\":\"t\",\"type\":\"bedrock\",\"parameters\":{\"modelId\":\"m1\"},"
                    + "\"modelCascade\":{\"steps\":[{\"parameters\":{" + stepParameters + "}}]}}]}";
        }

        @Test
        @DisplayName("an untyped cascade step under a Bedrock task cannot re-point its model")
        void untypedStepInheritsRestrictedProvider() {
            String stored = bedrockWithStep("");
            assertThrows(ForbiddenException.class, () -> asEditor().requireMayAuthor(bedrockWithStep("\"modelId\":\"m2\""), stored, "langchain"));
            assertDoesNotThrow(() -> asEditor().requireMayAuthor(stored, stored, "langchain"));
            // An id-less step is identified by its position and content, so even a
            // non-pointing edit to it needs an administrator (the stricter rule).
            assertThrows(ForbiddenException.class,
                    () -> asEditor().requireMayAuthor(bedrockWithStep("\"temperature\":\"0.2\""), stored, "langchain"));
        }

        private String openAiWithBedrockStep(String taskModel) {
            return "{\"tasks\":[{\"id\":\"t\",\"type\":\"openai\",\"parameters\":{\"modelName\":\"" + taskModel + "\"},"
                    + "\"modelCascade\":{\"steps\":[{\"type\":\"bedrock\",\"parameters\":{\"region\":\"eu-west-1\"}}]}}]}";
        }

        @Test
        @DisplayName("a Bedrock step cannot be re-pointed through the model name it inherits from its task")
        void restrictedStepInheritsTaskParameters() {
            String stored = openAiWithBedrockStep("m1");
            assertThrows(ForbiddenException.class, () -> asEditor().requireMayAuthor(openAiWithBedrockStep("m2"), stored, "langchain"));
            assertDoesNotThrow(() -> asEditor().requireMayAuthor(openAiWithBedrockStep("m1"), stored, "langchain"));
        }

        @Test
        @DisplayName("writing an administrator's Bedrock config back over an editor's replacement is refused — so a merge checks it first")
        void restoreOverRemovalRefused() {
            String adminBedrock = task("bedrock", "\"modelId\":\"m1\"");
            String editorReplacement = task("openai", "\"modelName\":\"gpt\"");
            assertDoesNotThrow(() -> asEditor().requireMayAuthor(editorReplacement, adminBedrock, "langchain"));
            assertThrows(ForbiddenException.class, () -> asEditor().requireMayAuthor(adminBedrock, editorReplacement, "existing (restorable)"));
        }
    }

    @Nested
    @DisplayName("review round 2: facts bound to their element, duplicate ids")
    class ElementIdentity {

        private String bedrockTask(String id, String modelId, String stepParameters) {
            return "{\"id\":\"" + id + "\",\"type\":\"bedrock\",\"parameters\":{\"modelId\":\"" + modelId + "\"},"
                    + "\"modelCascade\":{\"steps\":[{\"parameters\":{" + stepParameters + "}}]}}";
        }

        private String tasks(String... tasks) {
            return "{\"tasks\":[" + String.join(",", tasks) + "]}";
        }

        @Test
        @DisplayName("a restricted setting approved on one task does not carry over to another task's step")
        void factsAreBoundToTheirTaskAndStep() {
            // Task b runs Bedrock m2 with the administrator's approval. Task a runs m1.
            String stored = tasks(bedrockTask("a", "m1", ""), bedrockTask("b", "m2", ""));
            // An untyped step under task a re-pointed to m2: m2 is approved — for task b.
            String candidate = tasks(bedrockTask("a", "m1", "\"modelId\":\"m2\""), bedrockTask("b", "m2", ""));

            assertThrows(ForbiddenException.class, () -> asEditor().requireMayAuthor(candidate, stored, "langchain"));
            assertDoesNotThrow(() -> asEditor().requireMayAuthor(stored, stored, "langchain"));
        }

        @Test
        @DisplayName("a restricted task's approval does not move to a task with another id")
        void taskIdentityForProviders() {
            String stored = tasks(task0("a", "bedrock", "m1"), task0("b", "openai", "gpt"));
            String candidate = tasks(task0("a", "openai", "gpt"), task0("b", "bedrock", "m1"));

            assertThrows(ForbiddenException.class, () -> asEditor().requireMayAuthor(candidate, stored, "langchain"));
        }

        private String task0(String id, String type, String model) {
            return "{\"id\":\"" + id + "\",\"type\":\"" + type + "\",\"parameters\":{\"modelId\":\"" + model + "\"}}";
        }

        @Test
        @DisplayName("duplicate task ids carry nothing over, in the stored document or the new one")
        void duplicateIdsCarryNothingOver() {
            String duplicate = tasks(task0("a", "bedrock", "m1"), task0("a", "openai", "gpt"));
            String unique = tasks(task0("a", "bedrock", "m1"));

            assertThrows(ForbiddenException.class, () -> asEditor().requireMayAuthor(duplicate, unique, "langchain"));
            assertThrows(ForbiddenException.class, () -> asEditor().requireMayAuthor(unique, duplicate, "langchain"));
            assertThrows(ForbiddenException.class, () -> asEditor().requireMayAuthor(duplicate, duplicate, "langchain"));
            // Without a privileged setting, duplicate ids are not the policy's concern.
            String plain = tasks(task0("a", "openai", "gpt"), task0("a", "openai", "gpt"));
            assertDoesNotThrow(() -> asEditor().requireMayAuthor(plain, null, "langchain"));
        }
    }

    @Nested
    @DisplayName("id-less elements")
    class IdLessElements {

        private String idless(String model, String log) {
            return "{\"type\":\"openai\",\"parameters\":{\"modelName\":\"" + model + "\",\"logRequests\":\"" + log + "\"}}";
        }

        @Test
        @DisplayName("removing an approved id-less task and shifting another into its slot does not carry the approval over")
        void removeAndShiftRefused() {
            // Position 0 is approved for logging; position 1 is another task.
            String stored = "{\"tasks\":[" + idless("approved", "true") + "," + idless("other", "false") + "]}";
            // Position 0 removed; the other task shifts into slot 0 with logging on.
            String candidate = "{\"tasks\":[" + idless("other", "true") + "]}";

            assertThrows(ForbiddenException.class, () -> asEditor().requireMayAuthor(candidate, stored, "langchain"));
        }

        @Test
        @DisplayName("the answer does not depend on a stored plaintext credential the caller cannot read")
        void plaintextCredentialsAreNotCompared() {
            String task = "{%s\"type\":\"azure-openai\",\"parameters\":{\"deploymentName\":\"%s\",\"apiKey\":\"%s\"}}";
            var policy = policy(editor, true, List.of("azure-openai"), false, null);
            for (String id : List.of("\"id\":\"t1\",", "")) {
                String candidate = "{\"tasks\":[" + task.formatted(id, "d1", "typed-credential") + "]}";
                String repointed = "{\"tasks\":[" + task.formatted(id, "d2", "typed-credential") + "]}";
                String reference = "{\"tasks\":[" + task.formatted(id, "d1", "${vault:other}") + "]}";
                for (String credential : List.of("typed-credential", "another-credential")) {
                    String stored = "{\"tasks\":[" + task.formatted(id, "d1", credential) + "]}";
                    assertDoesNotThrow(() -> policy.requireMayAuthor(candidate, stored, "langchain"));
                    assertThrows(ForbiddenException.class, () -> policy.requireMayAuthor(repointed, stored, "langchain"));
                    assertThrows(ForbiddenException.class, () -> policy.requireMayAuthor(reference, stored, "langchain"));
                }
            }
        }

        @Test
        @DisplayName("an unchanged id-less task keeps its approval")
        void unchangedIdLessTaskPasses() {
            String stored = "{\"tasks\":[" + idless("approved", "true") + "," + idless("other", "false") + "]}";
            assertDoesNotThrow(() -> asEditor().requireMayAuthor(stored, stored, "langchain"));
        }
    }

    @Test
    @DisplayName("a task id cannot spell out an approved step's path: ids are encoded")
    void idCannotForgeAnotherElementsPath() throws Exception {
        String step = "{\"parameters\":{\"modelId\":\"m2\"}}";
        String stepKey = LlmProviderAuthorPolicy.elementKey(new ObjectMapper().readTree(step), 0);
        String approvedTask = "{\"id\":\"a\",\"type\":\"bedrock\",\"parameters\":{\"modelId\":\"m1\"},"
                + "\"modelCascade\":{\"steps\":[" + step + "]}}";
        String stored = "{\"tasks\":[" + approvedTask + "]}";
        // A second task whose id, unencoded, would read as task a's approved step.
        String forged = "{\"id\":\"a]/modelCascade/steps[" + stepKey + "\",\"type\":\"bedrock\",\"parameters\":{\"modelId\":\"m2\"}}";
        String candidate = "{\"tasks\":[" + approvedTask + "," + forged + "]}";

        assertThrows(ForbiddenException.class, () -> asEditor().requireMayAuthor(candidate, stored, "langchain"));
    }

    @Nested
    @DisplayName("models and parameters that run on the task's restricted provider")
    class InheritedModels {

        private String bedrock(String extra) {
            return "{\"tasks\":[{\"id\":\"t\",\"type\":\"bedrock\",\"parameters\":{\"modelId\":\"m1\"}" + extra + "}]}";
        }

        @Test
        @DisplayName("a tool-response summarizer model runs on the task's Bedrock account: adding or changing it is refused")
        void summarizerModel() {
            String stored = bedrock("");
            String summarizer = ",\"toolResponseLimits\":{\"truncationStrategy\":\"summarize\",\"summarizerModel\":\"big\"}";
            assertThrows(ForbiddenException.class, () -> asEditor().requireMayAuthor(bedrock(summarizer), stored, "langchain"));
            String approved = bedrock(summarizer);
            assertDoesNotThrow(() -> asEditor().requireMayAuthor(approved, approved, "langchain"));
            assertThrows(ForbiddenException.class, () -> asEditor().requireMayAuthor(bedrock(summarizer.replace("big", "bigger")), approved,
                    "langchain"));
        }

        @Test
        @DisplayName("a rolling-summary model without a provider of its own inherits the task's Bedrock account: refused")
        void summaryModelWithoutProvider() {
            String stored = bedrock("");
            for (String provider : new String[]{"", ",\"llmProvider\":\" \""}) {
                String summary = ",\"conversationSummary\":{\"enabled\":true" + provider + ",\"llmModel\":\"big\"}";
                assertThrows(ForbiddenException.class, () -> asEditor().requireMayAuthor(bedrock(summary), stored, "langchain"));
                assertDoesNotThrow(() -> asEditor().requireMayAuthor(bedrock(summary), bedrock(summary), "langchain"));
            }
            // A summary that only switches on, keeping the task's own model, re-points
            // nothing; one naming its own non-restricted provider uses its own account.
            assertDoesNotThrow(() -> asEditor().requireMayAuthor(bedrock(",\"conversationSummary\":{\"enabled\":true}"), stored, "langchain"));
            assertDoesNotThrow(() -> asEditor().requireMayAuthor(
                    bedrock(",\"conversationSummary\":{\"enabled\":true,\"llmProvider\":\"openai\",\"llmModel\":\"gpt\"}"), stored,
                    "langchain"));
        }

        @Test
        @DisplayName("the same settings on a provider with its own key are not restricted")
        void unrestrictedTask() {
            String openAi = "{\"tasks\":[{\"id\":\"t\",\"type\":\"openai\",\"parameters\":{\"modelName\":\"gpt\"},"
                    + "\"toolResponseLimits\":{\"summarizerModel\":\"big\"},\"conversationSummary\":{\"enabled\":true,\"llmModel\":\"big\"}}]}";
            assertDoesNotThrow(() -> asEditor().requireMayAuthor(openAi, null, "langchain"));
        }

        @Test
        @DisplayName("Vertex's publisher (its legacy location) and OCI's servingType point the provider: changing them is refused")
        void publisherAndServingType() {
            String vertex = task("gemini-vertex", "\"modelId\":\"g\",\"project\":\"p\",\"publisher\":\"us-central1\"");
            assertThrows(ForbiddenException.class,
                    () -> asEditor().requireMayAuthor(vertex.replace("us-central1", "europe-west4"), vertex, "langchain"));
            String oci = task("oracle-genai", "\"modelName\":\"m\",\"compartmentId\":\"c\",\"servingType\":\"ON_DEMAND\"");
            assertThrows(ForbiddenException.class, () -> asEditor().requireMayAuthor(oci.replace("ON_DEMAND", "DEDICATED"), oci, "langchain"));
            assertDoesNotThrow(() -> asEditor().requireMayAuthor(oci, oci, "langchain"));
        }

        @Test
        @DisplayName("Azure's deploymentName selects the model on a restricted Azure task: changing it is refused, keeping it passes")
        void azureDeploymentName() {
            LlmProviderAuthorPolicy policy = policy(editor, true, List.of("azure-openai"), false, null);
            String azure = task("azure-openai", "\"endpoint\":\"https://a.openai.azure.com\",\"deploymentName\":\"gpt-4o-approved\"");
            assertThrows(ForbiddenException.class,
                    () -> policy.requireMayAuthor(azure.replace("gpt-4o-approved", "gpt-4o-other"), azure, "langchain"));
            assertDoesNotThrow(() -> policy.requireMayAuthor(azure, azure, "langchain"));
            assertDoesNotThrow(() -> policy.requireMayAuthor(azure.replace("\"deploymentName\"", "\"temperature\":\"0.2\",\"deploymentName\""),
                    azure, "langchain"));
        }

        @Test
        @DisplayName("a parameter named like the Dream model cannot mask a changed top-level llmModel; a prompt edit still passes")
        void dreamTopLevelModelNotMaskedByParameter() {
            String stored = "{\"dream\":{\"enabled\":true,\"llmProvider\":\"bedrock\",\"llmModel\":\"approved\",\"prompt\":\"p\"}}";
            // The runtime selects the model by the top-level llmModel
            // (SummarizationService):
            // the approved value copied into parameters must not stand in for it.
            String masked = "{\"dream\":{\"enabled\":true,\"llmProvider\":\"bedrock\",\"llmModel\":\"other\",\"prompt\":\"p\","
                    + "\"parameters\":{\"llmModel\":\"approved\"}}}";
            assertThrows(ForbiddenException.class, () -> asEditor().requireMayAuthor(masked, stored, "agent"));
            assertThrows(ForbiddenException.class,
                    () -> asEditor().requireMayAuthor(stored.replace("\"approved\"", "\"other\""), stored, "agent"));
            assertDoesNotThrow(() -> asEditor().requireMayAuthor(stored.replace("\"p\"", "\"new prompt\""), stored, "agent"));
            // Approved as stored with both: an unchanged save still passes.
            assertDoesNotThrow(() -> asEditor().requireMayAuthor(masked, masked, "agent"));
        }

        @Test
        @DisplayName("a parameter cannot spell the record of a shadowed top-level model: the Dream model still cannot be switched")
        void parameterCannotSpellTheShadowRecord() {
            // Stored: runs on top-level A, with B in parameters (shadowing A in the map).
            String stored = "{\"dream\":{\"llmProvider\":\"bedrock\",\"llmModel\":\"A\",\"parameters\":{\"llmModel\":\"B\"}}}";
            // Candidate: runs on top-level B, and spells the shadow record itself.
            String spelled = "{\"dream\":{\"llmProvider\":\"bedrock\",\"llmModel\":\"B\",\"parameters\":{\"^llmModel\":\"A\"}}}";
            assertThrows(ForbiddenException.class, () -> asEditor().requireMayAuthor(spelled, stored, "agent"));
            String ownField = "{\"dream\":{\"llmProvider\":\"bedrock\",\"llmModel\":\"B\",\"^llmModel\":\"A\"}}";
            assertThrows(ForbiddenException.class, () -> asEditor().requireMayAuthor(ownField, stored, "agent"));
            assertDoesNotThrow(() -> asEditor().requireMayAuthor(spelled, spelled, "agent"));
        }

        @Test
        @DisplayName("a logging flag switched on at the top level is not hidden by a parameter of the same name switched off")
        void shadowedLogFlagCounts() {
            String candidate = "{\"tasks\":[{\"id\":\"t\",\"type\":\"openai\",\"logRequests\":\"true\",\"parameters\":{\"logRequests\":\"false\"}}]}";
            assertThrows(ForbiddenException.class, () -> asEditor().requireMayAuthor(candidate, null, "langchain"));
        }
    }

    @Nested
    @DisplayName("review round 3: canonical content, unambiguous facts, cascade parity, indirect Jlama paths")
    class ReviewRound3 {

        @Test
        @DisplayName("an unchanged id-less task keeps its approval when its keys are written in another order")
        void reorderedIdLessTaskKeepsItsApproval() {
            String stored = "{\"tasks\":[{\"type\":\"bedrock\",\"parameters\":{\"modelId\":\"m1\",\"region\":\"eu-west-1\"}}]}";
            String reordered = "{\"tasks\":[{\"parameters\":{\"region\":\"eu-west-1\",\"modelId\":\"m1\"},\"type\":\"bedrock\"}]}";
            assertDoesNotThrow(() -> asEditor().requireMayAuthor(reordered, stored, "langchain"));
            // A changed value is still a changed element.
            String changed = "{\"tasks\":[{\"parameters\":{\"region\":\"eu-west-1\",\"modelId\":\"m2\"},\"type\":\"bedrock\"}]}";
            assertThrows(ForbiddenException.class, () -> asEditor().requireMayAuthor(changed, stored, "langchain"));
        }

        @Test
        @DisplayName("a value that spells a second entry does not match an approved fact")
        void valueCannotSpellAnotherEntry() {
            String stored = task("bedrock", "\"endpoint\":\"https://a.example\",\"model\":\"gpt-4o\"");
            String forged = task("bedrock", "\"endpoint\":\"https://a.example, model=gpt-4o\"");
            assertThrows(ForbiddenException.class, () -> asEditor().requireMayAuthor(forged, stored, "langchain"));
            assertDoesNotThrow(() -> asEditor().requireMayAuthor(stored, stored, "langchain"));
        }

        @Test
        @DisplayName("an encoded fact keeps keys and values apart")
        void encodingIsUnambiguous() {
            assertNotEquals(LlmProviderAuthorPolicy.encode(Map.of("endpoint", "https://a.example, model=gpt-4o")),
                    LlmProviderAuthorPolicy.encode(Map.of("endpoint", "https://a.example", "model", "gpt-4o")));
        }

        private String openAiWithBedrockStep(String taskParameters) {
            return "{\"tasks\":[{\"id\":\"t\",\"type\":\"openai\",\"parameters\":{" + taskParameters + "},"
                    + "\"modelCascade\":{\"steps\":[{\"id\":\"s\",\"type\":\"bedrock\",\"parameters\":{\"region\":\"eu-west-1\"}}]}}]}";
        }

        @Test
        @DisplayName("a step of another provider is judged only on what reaches it: the task's endpoint does not, its model name does")
        void otherProviderStepInheritsWhatTheRuntimeMerges() {
            String stored = openAiWithBedrockStep("\"modelName\":\"m1\",\"baseUrl\":\"https://one.example\"");
            assertDoesNotThrow(() -> asEditor().requireMayAuthor(openAiWithBedrockStep("\"modelName\":\"m1\",\"baseUrl\":\"https://two.example\""),
                    stored, "langchain"));
            assertThrows(ForbiddenException.class, () -> asEditor()
                    .requireMayAuthor(openAiWithBedrockStep("\"modelName\":\"m2\",\"baseUrl\":\"https://one.example\""), stored, "langchain"));
        }

        @Test
        @DisplayName("while the task's type is a variable, its step is judged on every task parameter")
        void indirectTaskTypeInheritsEverything() {
            String stored = "{\"tasks\":[{\"id\":\"t\",\"type\":\"${vars:p}\",\"parameters\":{\"baseUrl\":\"https://one.example\"},"
                    + "\"modelCascade\":{\"steps\":[{\"id\":\"s\",\"type\":\"bedrock\",\"parameters\":{\"region\":\"eu-west-1\"}}]}}]}";
            assertThrows(ForbiddenException.class,
                    () -> asEditor().requireMayAuthor(stored.replace("one.example", "two.example"), stored, "langchain"));
        }

        /** Jlama taken off the restricted list, so only the path rule speaks. */
        private LlmProviderAuthorPolicy jlamaUnrestricted() {
            return policy(editor, true, List.of("bedrock"), false, null);
        }

        @Test
        @DisplayName("a provider given as a variable is judged for the Jlama paths: a carried-over reference does not carry a changed path")
        void indirectProviderJudgedForJlamaPaths() {
            String stored = task("${vars:p}", "\"modelCachePath\":\"/var/models\"");
            assertDoesNotThrow(() -> jlamaUnrestricted().requireMayAuthor(stored, stored, "langchain"));
            assertThrows(ForbiddenException.class,
                    () -> jlamaUnrestricted().requireMayAuthor(task("${vars:p}", "\"modelCachePath\":\"/elsewhere\""), stored, "langchain"));
            String cascade = "{\"tasks\":[{\"id\":\"t\",\"type\":\"openai\",\"parameters\":{},\"modelCascade\":{\"steps\":[{\"id\":\"s\","
                    + "\"type\":\"${vars:p}\",\"parameters\":{\"modelCachePath\":\"/var/models\"}}]}}]}";
            assertThrows(ForbiddenException.class,
                    () -> jlamaUnrestricted().requireMayAuthor(cascade.replace("/var/models", "/elsewhere"), cascade, "langchain"));
        }
    }
}
