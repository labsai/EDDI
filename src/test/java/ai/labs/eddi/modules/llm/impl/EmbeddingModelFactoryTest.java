/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.model.SecretReference;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.embedding.request.EmbeddingInputType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.MockitoAnnotations.openMocks;

class EmbeddingModelFactoryTest {

    @Mock
    private SecretResolver secretResolver;

    @Mock
    private GlobalVariableResolver globalVariableResolver;

    private EmbeddingModelFactory factory;

    @BeforeEach
    void setUp() {
        openMocks(this);
        when(secretResolver.resolveSecrets(any(), any())).thenAnswer(inv -> resolvingVault(inv.getArgument(0)));
        when(globalVariableResolver.resolveAll(any())).thenAnswer(inv -> inv.getArgument(0));
        factory = new EmbeddingModelFactory(globalVariableResolver, secretResolver);
    }

    /**
     * A working vault: every reference resolves, except names starting with
     * {@code no-such}, which stay unresolved like a missing secret does.
     */
    private static Map<String, String> resolvingVault(Map<String, String> params) {
        if (params == null) {
            return null;
        }
        var resolved = new HashMap<>(params);
        resolved.replaceAll((key, value) -> value != null && value.startsWith("${vault:") && !value.startsWith("${vault:no-such")
                ? "resolved-secret"
                : value);
        return resolved;
    }

    @Test
    @DisplayName("an unresolvable vault reference fails before the model is built, instead of reaching the provider as the key")
    void unresolvedVaultReferenceFailsClosed() {
        var config = createConfig("openai", Map.of("model", "text-embedding-3-small", "apiKey", "${vault:no-such-key}"));

        var e = assertThrows(SecretResolver.UnresolvedSecretReferenceException.class,
                () -> factory.getOrCreate(config, EmbeddingInputType.DOCUMENT, SecretAccess.outsideAgentGrants("test")));

        assertTrue(e.getMessage().contains("'apiKey'"), e.getMessage());
        assertTrue(e.getMessage().contains("embedding model 'openai'"), e.getMessage());
    }

    @Test
    @DisplayName("a model reports the space its ${vars:...} resolved to when it was built, not what it resolves to now")
    void aModelKeepsTheSpaceItWasBuiltIn() {
        // Bedrock: its client is built without opening a socket.
        var config = createConfig("bedrock", Map.of("model", "${vars:embedding-model}", "region", "eu-west-1"));
        var current = new String[]{"emb-a"};
        when(globalVariableResolver.resolveAll(any())).thenAnswer(inv -> {
            Map<String, String> resolved = new HashMap<>(inv.<Map<String, String>>getArgument(0));
            resolved.replaceAll((key, value) -> "${vars:embedding-model}".equals(value) ? current[0] : value);
            return resolved;
        });

        EmbeddingModel model = factory.getOrCreate(config, EmbeddingInputType.DOCUMENT, SecretAccess.outsideAgentGrants("test"));
        current[0] = "emb-b";

        assertEquals("emb-a", factory.spaceOf(model).model());
        assertNull(factory.spaceOf(null));
        assertNull(factory.spaceOf(mock(EmbeddingModel.class)), "a model this factory did not build");
    }

    @Test
    void sameConfig_shouldReturnCachedInstance() {
        var config = createConfig("openai", Map.of("model", "text-embedding-3-small", "apiKey", "test-key"));

        EmbeddingModel model1 = factory.getOrCreate(config, EmbeddingInputType.DOCUMENT, SecretAccess.outsideAgentGrants("test"));
        EmbeddingModel model2 = factory.getOrCreate(config, EmbeddingInputType.DOCUMENT, SecretAccess.outsideAgentGrants("test"));

        assertSame(model1, model2, "Same config should return cached instance");
    }

    @Test
    void differentParams_shouldReturnDifferentInstances() {
        var config1 = createConfig("openai", Map.of("model", "text-embedding-3-small", "apiKey", "key1"));
        var config2 = createConfig("openai", Map.of("model", "text-embedding-3-large", "apiKey", "key2"));

        EmbeddingModel model1 = factory.getOrCreate(config1, EmbeddingInputType.DOCUMENT, SecretAccess.outsideAgentGrants("test"));
        EmbeddingModel model2 = factory.getOrCreate(config2, EmbeddingInputType.DOCUMENT, SecretAccess.outsideAgentGrants("test"));

        assertNotSame(model1, model2, "Different params should return different instances");
    }

    @Test
    void parameterMapsThatRenderAlike_doNotShareACachedClient() {
        // TreeMap.toString() renders both as {apiKey=k, model=m}: a string cache key
        // made them one entry, handing one configuration the other's client.
        var config1 = createConfig("openai", Map.of("apiKey", "k, model=m"));
        var config2 = createConfig("openai", Map.of("apiKey", "k", "model", "m"));

        EmbeddingModel model1 = factory.getOrCreate(config1, EmbeddingInputType.DOCUMENT, SecretAccess.outsideAgentGrants("test"));
        EmbeddingModel model2 = factory.getOrCreate(config2, EmbeddingInputType.DOCUMENT, SecretAccess.outsideAgentGrants("test"));

        assertNotSame(model1, model2);
    }

    @Test
    @DisplayName("a model keeps the binding it was built with after its cache entry is gone and its ${vars:...} names something else (#1179)")
    void aModelKeepsItsBindingPastInvalidation() {
        // Bedrock: its client is built without opening a socket. What the variable
        // names is what the binding has to remember, whichever parameter it is.
        var config = createConfig("bedrock", Map.of("model", "${vars:embedding-model}", "region", "eu-west-1"));
        var current = new String[]{"emb-a"};
        when(globalVariableResolver.resolveAll(any())).thenAnswer(inv -> {
            Map<String, String> resolved = new HashMap<>(inv.<Map<String, String>>getArgument(0));
            resolved.replaceAll((key, value) -> "${vars:embedding-model}".equals(value) ? current[0] : value);
            return resolved;
        });
        var access = SecretAccess.outsideAgentGrants("test");

        EmbeddingModel model = factory.getOrCreate(config, EmbeddingInputType.DOCUMENT, access);
        // A variable edit invalidates the entry; the variable now names another model.
        factory.clearCache();
        current[0] = "emb-b";

        Map<String, String> binding = factory.bindingOf(model);
        assertNotNull(binding, "the binding goes with the model, not with its cache entry");
        assertEquals("emb-a", binding.get("model"));

        clearInvocations(secretResolver);
        factory.requireGranted(config, binding, access);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> checked = ArgumentCaptor.forClass(Map.class);
        verify(secretResolver).requireGranted(checked.capture(), eq(access), anyString());
        assertEquals("emb-a", checked.getValue().get("model"), "checked against what the model was built with");
    }

    @Test
    @DisplayName("no binding refuses the grant check instead of checking the current parameters (#1179)")
    void aMissingBindingIsRefused() {
        var config = createConfig("openai", Map.of("model", "text-embedding-3-small", "apiKey", "${vars:embedding-key}"));
        var access = SecretAccess.outsideAgentGrants("test");
        assertNull(factory.bindingOf(mock(EmbeddingModel.class)), "a model this factory did not build");
        assertNull(factory.bindingOf(null));
        clearInvocations(secretResolver, globalVariableResolver);

        assertThrows(SecretResolver.SecretNotGrantedException.class, () -> factory.requireGranted(config, null, access));

        verify(globalVariableResolver, never()).resolveAll(any());
        verify(secretResolver, never()).requireGranted(anyMap(), any(), anyString());
    }

    @Test
    void clearCache_shouldEvictEntries() {
        var config = createConfig("openai", Map.of("model", "text-embedding-3-small", "apiKey", "test-key"));
        EmbeddingModel before = factory.getOrCreate(config, EmbeddingInputType.DOCUMENT, SecretAccess.outsideAgentGrants("test"));

        factory.clearCache();
        EmbeddingModel after = factory.getOrCreate(config, EmbeddingInputType.DOCUMENT, SecretAccess.outsideAgentGrants("test"));

        assertNotSame(before, after, "After clearing cache, a new instance should be created");
    }

    /**
     * The cache had no invalidation hook at all. {@code expireAfterAccess} resets
     * on every read, so a model that is actually serving traffic never reaches its
     * TTL, and {@code clearCache()} had no production caller — rotating an
     * embedding provider's API key kept authenticating with the old one for the
     * lifetime of the process.
     */
    @Nested
    @DisplayName("credential rotation evicts cached models")
    class InvalidationTests {

        @Test
        void rotatingASecretEvictsTheCachedModel() {
            var secretListener = ArgumentCaptor.forClass(Consumer.class);
            factory.registerInvalidation();
            verify(secretResolver).registerInvalidationListener(secretListener.capture());

            var config = createConfig("openai", Map.of("apiKey", "${vault:openai-key}"));
            EmbeddingModel before = factory.getOrCreate(config, EmbeddingInputType.DOCUMENT, SecretAccess.outsideAgentGrants("test"));

            @SuppressWarnings("unchecked")
            Consumer<SecretReference> listener = secretListener.getValue();
            listener.accept(new SecretReference("default", "openai-key"));

            assertNotSame(before, factory.getOrCreate(config, EmbeddingInputType.DOCUMENT, SecretAccess.outsideAgentGrants("test")),
                    "after the key rotated the model must be rebuilt, not served from the cache");
        }

        @Test
        void editingAGlobalVariableEvictsTheCachedModel() {
            var variableListener = ArgumentCaptor.forClass(Runnable.class);
            factory.registerInvalidation();
            verify(globalVariableResolver).registerInvalidationListener(variableListener.capture());

            var config = createConfig("openai", Map.of("apiKey", "test-key"));
            EmbeddingModel before = factory.getOrCreate(config, EmbeddingInputType.DOCUMENT, SecretAccess.outsideAgentGrants("test"));

            variableListener.getValue().run();

            assertNotSame(before, factory.getOrCreate(config, EmbeddingInputType.DOCUMENT, SecretAccess.outsideAgentGrants("test")));
        }
    }

    @Test
    void unsupportedProvider_shouldThrow() {
        var config = createConfig("unsupported_provider", Map.of());

        var ex = assertThrows(IllegalArgumentException.class,
                () -> factory.getOrCreate(config, EmbeddingInputType.DOCUMENT, SecretAccess.outsideAgentGrants("test")));
        assertTrue(ex.getMessage().contains("Supported:"), "Error message should list supported providers");
    }

    /**
     * {@code RagConfiguration.validate()} guards its provider check with
     * {@code embeddingProvider != null}, so a knowledge base saved with an explicit
     * null provider is accepted and only fails here. It has to fail by naming the
     * missing configuration, not as a NullPointerException raised by switching on
     * null from inside the factory.
     */
    @Test
    void nullProvider_shouldThrowNamingTheMissingConfiguration() {
        var config = createConfig(null, Map.of());

        var ex = assertThrows(IllegalArgumentException.class,
                () -> factory.getOrCreate(config, EmbeddingInputType.DOCUMENT, SecretAccess.outsideAgentGrants("test")));
        assertTrue(ex.getMessage().contains("Supported:"), "Error message should list supported providers");
    }

    /** A provider of nothing but whitespace is the same omission as a null one. */
    @Test
    void blankProvider_shouldThrowNamingTheMissingConfiguration() {
        var config = createConfig("   ", Map.of());

        var ex = assertThrows(IllegalArgumentException.class,
                () -> factory.getOrCreate(config, EmbeddingInputType.DOCUMENT, SecretAccess.outsideAgentGrants("test")));
        assertTrue(ex.getMessage().contains("Supported:"), "Error message should list supported providers");
    }

    @Test
    void openaiProvider_shouldCreateModel() {
        var config = createConfig("openai", Map.of("apiKey", "test-key"));

        EmbeddingModel model = factory.getOrCreate(config, EmbeddingInputType.DOCUMENT, SecretAccess.outsideAgentGrants("test"));

        assertNotNull(model);
    }

    @Test
    void nullEmbeddingParameters_shouldNotThrow() {
        var config = new RagConfiguration();
        config.setEmbeddingProvider("openai");
        config.setEmbeddingParameters(null);

        EmbeddingModel model = factory.getOrCreate(config, EmbeddingInputType.DOCUMENT, SecretAccess.outsideAgentGrants("test"));
        assertNotNull(model);
    }

    @Nested
    @DisplayName("New Provider Tests")
    class NewProviderTests {

        @Test
        @DisplayName("Mistral provider should create model")
        void mistralProvider_shouldCreateModel() {
            var config = createConfig("mistral", Map.of("apiKey", "test-key"));
            EmbeddingModel model = factory.getOrCreate(config, EmbeddingInputType.DOCUMENT, SecretAccess.outsideAgentGrants("test"));
            assertNotNull(model);
        }

        @Test
        @DisplayName("Vertex provider without project should throw")
        void vertexProvider_noProject_shouldThrow() {
            var config = createConfig("vertex", Map.of());
            var ex = assertThrows(IllegalArgumentException.class,
                    () -> factory.getOrCreate(config, EmbeddingInputType.DOCUMENT, SecretAccess.outsideAgentGrants("test")));
            assertTrue(ex.getMessage().contains("project"), "Error should mention missing project");
        }

        @Test
        @DisplayName("Cohere provider should create model")
        void cohereProvider_shouldCreateModel() {
            var config = createConfig("cohere", Map.of("apiKey", "test-key"));
            EmbeddingModel model = factory.getOrCreate(config, EmbeddingInputType.DOCUMENT, SecretAccess.outsideAgentGrants("test"));
            assertNotNull(model);
        }

        @Test
        @DisplayName("Gemini provider should create model with default task type")
        void geminiProvider_shouldCreateModel() {
            var config = createConfig("gemini", Map.of("apiKey", "test-key"));
            EmbeddingModel model = factory.getOrCreate(config, EmbeddingInputType.DOCUMENT, SecretAccess.outsideAgentGrants("test"));
            assertNotNull(model);
        }

        @Test
        @DisplayName("Gemini provider with custom task type should create model")
        void geminiProvider_customTaskType_shouldCreateModel() {
            var config = createConfig("gemini", Map.of(
                    "apiKey", "test-key",
                    "taskType", "RETRIEVAL_QUERY"));
            EmbeddingModel model = factory.getOrCreate(config, EmbeddingInputType.DOCUMENT, SecretAccess.outsideAgentGrants("test"));
            assertNotNull(model);
        }

        @Test
        @DisplayName("Gemini provider with invalid task type should throw")
        void geminiProvider_invalidTaskType_shouldThrow() {
            var config = createConfig("gemini", Map.of(
                    "apiKey", "test-key",
                    "taskType", "INVALID_TASK"));
            assertThrows(IllegalArgumentException.class,
                    () -> factory.getOrCreate(config, EmbeddingInputType.DOCUMENT, SecretAccess.outsideAgentGrants("test")));
        }

        @Test
        @DisplayName("Gemini provider with custom model should create model")
        void geminiProvider_customModel_shouldCreateModel() {
            var config = createConfig("gemini", Map.of(
                    "apiKey", "test-key",
                    "model", "gemini-embedding-002"));
            EmbeddingModel model = factory.getOrCreate(config, EmbeddingInputType.DOCUMENT, SecretAccess.outsideAgentGrants("test"));
            assertNotNull(model);
        }
    }

    /**
     * Tagging every RAG call with its role fixes queries being embedded as
     * documents, but a Gemini {@code taskType} set on purpose has to survive it:
     * {@code GoogleAiEmbeddingModel.toTaskType} falls back to the build-time task
     * type only when no input type is given, so an unconditional role would
     * silently retire a configured {@code SEMANTIC_SIMILARITY} and mix two vector
     * geometries in one index.
     */
    @Nested
    @DisplayName("pinsNonRetrievalTaskType — the decision, without a provider client")
    class PinnedTaskTypeDecision {

        @Test
        @DisplayName("SEMANTIC_SIMILARITY on a task-type-aware Gemini model is pinned")
        void semanticSimilarityIsPinned() {
            assertTrue(EmbeddingModelFactory.pinsNonRetrievalTaskType("gemini",
                    Map.of("model", "gemini-embedding-001", "taskType", "SEMANTIC_SIMILARITY")));
        }

        @Test
        @DisplayName("CLASSIFICATION and CLUSTERING are pinned as well")
        void otherNonRetrievalTaskTypesArePinned() {
            assertTrue(EmbeddingModelFactory.pinsNonRetrievalTaskType("gemini",
                    Map.of("model", "gemini-embedding-001", "taskType", "CLASSIFICATION")));
            assertTrue(EmbeddingModelFactory.pinsNonRetrievalTaskType("gemini",
                    Map.of("model", "gemini-embedding-001", "taskType", "CLUSTERING")));
        }

        @Test
        @DisplayName("RETRIEVAL_DOCUMENT is the default that caused the defect, so it is not a pin")
        void retrievalDocumentIsNotAPin() {
            assertFalse(EmbeddingModelFactory.pinsNonRetrievalTaskType("gemini",
                    Map.of("model", "gemini-embedding-001", "taskType", "RETRIEVAL_DOCUMENT")));
        }

        @Test
        @DisplayName("RETRIEVAL_QUERY is not a pin either — both say 'this is for retrieval'")
        void retrievalQueryIsNotAPin() {
            assertFalse(EmbeddingModelFactory.pinsNonRetrievalTaskType("gemini",
                    Map.of("model", "gemini-embedding-001", "taskType", "RETRIEVAL_QUERY")));
        }

        @Test
        @DisplayName("an absent or blank taskType is not a pin")
        void absentTaskTypeIsNotAPin() {
            assertFalse(EmbeddingModelFactory.pinsNonRetrievalTaskType("gemini", Map.of("model", "gemini-embedding-001")));
            assertFalse(EmbeddingModelFactory.pinsNonRetrievalTaskType("gemini",
                    Map.of("model", "gemini-embedding-001", "taskType", "   ")));
        }

        @Test
        @DisplayName("Gemini Embedding 2 ignores task_type, so nothing is pinned there — including the default model")
        void embedding2IsNeverAPin() {
            assertFalse(EmbeddingModelFactory.pinsNonRetrievalTaskType("gemini",
                    Map.of("model", "gemini-embedding-2", "taskType", "SEMANTIC_SIMILARITY")));
            assertFalse(EmbeddingModelFactory.pinsNonRetrievalTaskType("gemini",
                    Map.of("taskType", "SEMANTIC_SIMILARITY")),
                    "the default model is gemini-embedding-2, which sends no task_type at all");
        }

        @Test
        @DisplayName("taskType is a Gemini parameter — it pins nothing on another provider")
        void otherProvidersAreNeverPinned() {
            // A model name that is NOT embedding-2, or the Gemini-2 branch would
            // answer first and this would pass whether the provider is checked or
            // not.
            assertFalse(EmbeddingModelFactory.pinsNonRetrievalTaskType("cohere",
                    Map.of("model", "embed-english-v3.0", "taskType", "SEMANTIC_SIMILARITY")));
            assertFalse(EmbeddingModelFactory.pinsNonRetrievalTaskType("openai",
                    Map.of("model", "text-embedding-3-small", "taskType", "SEMANTIC_SIMILARITY")));
        }
    }

    @Nested
    @DisplayName("a deliberately pinned Gemini taskType survives the role")
    class PinnedTaskType {

        @Test
        @DisplayName("a non-retrieval taskType on a task-type-aware model keeps the role off the request")
        void nonRetrievalTaskType_isNotOverriddenByTheRole() {
            var config = createConfig("gemini", Map.of(
                    "apiKey", "test-key",
                    "model", "gemini-embedding-001",
                    "taskType", "SEMANTIC_SIMILARITY"));

            EmbeddingModel model = factory.getOrCreate(config, EmbeddingInputType.DOCUMENT, SecretAccess.outsideAgentGrants("test"));

            assertFalse(model instanceof InputTypedEmbeddingModel,
                    "a pinned SEMANTIC_SIMILARITY must reach the provider, so no role may be attached");
        }

        @Test
        @DisplayName("CLASSIFICATION is pinned for the query role too, not only for ingestion")
        void nonRetrievalTaskType_isNotOverriddenOnTheQuerySide() {
            var config = createConfig("gemini", Map.of(
                    "apiKey", "test-key",
                    "model", "gemini-embedding-001",
                    "taskType", "CLASSIFICATION"));

            EmbeddingModel model = factory.getOrCreate(config, EmbeddingInputType.QUERY, SecretAccess.outsideAgentGrants("test"));

            assertFalse(model instanceof InputTypedEmbeddingModel,
                    "pinning must apply to both roles, or the two sides embed with different task types");
        }

        @Test
        @DisplayName("an explicit RETRIEVAL_DOCUMENT is the defect, not a pin, so the role still applies")
        void explicitRetrievalDocument_stillGetsTheRole() {
            var config = createConfig("gemini", Map.of(
                    "apiKey", "test-key",
                    "model", "gemini-embedding-001",
                    "taskType", "RETRIEVAL_DOCUMENT"));

            EmbeddingModel model = factory.getOrCreate(config, EmbeddingInputType.QUERY, SecretAccess.outsideAgentGrants("test"));

            var typed = assertInstanceOf(InputTypedEmbeddingModel.class, model,
                    "writing the default out by hand must not opt back into embedding queries as documents");
            assertEquals(EmbeddingInputType.QUERY, typed.inputType());
        }

        @Test
        @DisplayName("Gemini Embedding 2 ignores taskType entirely, so a pin there must not cost the role")
        void embedding2_ignoresThePinAndKeepsTheRole() {
            var config = createConfig("gemini", Map.of(
                    "apiKey", "test-key",
                    "model", "gemini-embedding-2",
                    "taskType", "SEMANTIC_SIMILARITY"));

            EmbeddingModel model = factory.getOrCreate(config, EmbeddingInputType.QUERY, SecretAccess.outsideAgentGrants("test"));

            var typed = assertInstanceOf(InputTypedEmbeddingModel.class, model,
                    "langchain4j sends no task_type for an embedding-2 model and uses a role instruction instead");
            assertEquals(EmbeddingInputType.QUERY, typed.inputType());
        }

        @Test
        @DisplayName("with no taskType configured at all the role applies as before")
        void noTaskType_getsTheRole() {
            var config = createConfig("gemini", Map.of(
                    "apiKey", "test-key",
                    "model", "gemini-embedding-001"));

            EmbeddingModel model = factory.getOrCreate(config, EmbeddingInputType.DOCUMENT, SecretAccess.outsideAgentGrants("test"));

            var typed = assertInstanceOf(InputTypedEmbeddingModel.class, model);
            assertEquals(EmbeddingInputType.DOCUMENT, typed.inputType());
        }

        @Test
        @DisplayName("a non-Gemini provider that accepts an input type is unaffected by a stray taskType")
        void cohere_isUnaffected() {
            var config = createConfig("cohere", Map.of(
                    "apiKey", "test-key",
                    "taskType", "SEMANTIC_SIMILARITY"));

            EmbeddingModel model = factory.getOrCreate(config, EmbeddingInputType.QUERY, SecretAccess.outsideAgentGrants("test"));

            var typed = assertInstanceOf(InputTypedEmbeddingModel.class, model,
                    "taskType is a Gemini parameter; it must not disable the role anywhere else");
            assertEquals(EmbeddingInputType.QUERY, typed.inputType());
        }
    }

    private RagConfiguration createConfig(String provider, Map<String, String> params) {
        var config = new RagConfiguration();
        config.setEmbeddingProvider(provider);
        config.setEmbeddingParameters(params);
        return config;
    }
}
