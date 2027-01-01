/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import static org.mockito.Mockito.CALLS_REAL_METHODS;
import java.util.List;
import java.util.ArrayList;
import dev.langchain4j.model.embedding.request.EmbeddingInputType;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.data.message.ChatMessage;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.lifecycle.exceptions.LifecycleException;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.modules.templating.ITemplatingEngine;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.impl.builder.OracleGenAiLanguageModelBuilder;
import ai.labs.eddi.modules.llm.impl.builder.JlamaLanguageModelBuilder;
import ai.labs.eddi.modules.llm.impl.builder.VertexGeminiLanguageModelBuilder;
import ai.labs.eddi.modules.llm.impl.builder.OllamaLanguageModelBuilder;
import ai.labs.eddi.modules.llm.impl.builder.MistralAiLanguageModelBuilder;
import ai.labs.eddi.modules.llm.impl.builder.HuggingFaceLanguageModelBuilder;
import ai.labs.eddi.modules.llm.impl.builder.GeminiLanguageModelBuilder;
import ai.labs.eddi.modules.llm.impl.builder.BedrockLanguageModelBuilder;
import ai.labs.eddi.modules.llm.impl.builder.AzureOpenAiLanguageModelBuilder;
import ai.labs.eddi.modules.llm.impl.builder.AnthropicLanguageModelBuilder;
import ai.labs.eddi.modules.llm.impl.builder.OpenAILanguageModelBuilder;
import ai.labs.eddi.engine.security.LlmProviderAuthorPolicy;
import ai.labs.eddi.modules.ingestion.extract.document.ImageBlock;
import ai.labs.eddi.modules.ingestion.extract.document.AudioBlock;
import ai.labs.eddi.engine.documents.spend.DocumentSpendGate;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.configs.rag.model.MediaModality;
import ai.labs.eddi.configs.rag.model.MultimodalSettings;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.modules.ingestion.media.ChatCompanionTextGenerator;
import ai.labs.eddi.modules.ingestion.media.CompanionTextGenerator.CompanionTextException;
import ai.labs.eddi.modules.ingestion.media.MediaSegment;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.engine.security.spaces.WorkspaceSettings;
import ai.labs.eddi.modules.llm.impl.builder.ILanguageModelBuilder;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.VaultHostAllowlist;
import ai.labs.eddi.secrets.LiteralCredentialGuard;
import ai.labs.eddi.secrets.SecretAccess;
import dev.langchain4j.model.chat.ChatModel;
import jakarta.inject.Provider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * #1621: an editor could re-point an administrator's Bedrock task by writing
 * the global variable its model id was read from.
 */
@DisplayName("A restricted provider is not pointed anywhere by a variable an editor can write")
class RestrictedProviderPointingTest {

    private static final SecretAccess AGENT = SecretAccess.agent("64b7f0c2a1d3e4f5a6b7c8e0");

    private final AtomicInteger builds = new AtomicInteger();
    private GlobalVariableResolver variables;
    private WorkspaceSettings workspaces;
    private ChatModelRegistry registry;

    @BeforeEach
    void setUp() {
        variables = mock(GlobalVariableResolver.class);
        when(variables.resolveAll(any())).thenAnswer(call -> {
            var expanded = new HashMap<>(call.<Map<String, String>>getArgument(0));
            expanded.replaceAll((key, value) -> GlobalVariableResolver.containsReference(value) ? "expanded" : value);
            return expanded;
        });
        var secrets = mock(SecretResolver.class);
        when(secrets.resolveSecrets(any(), any())).thenAnswer(call -> new HashMap<>(call.<Map<String, String>>getArgument(0)));
        ILanguageModelBuilder builder = parameters -> {
            builds.incrementAndGet();
            return mock(ChatModel.class);
        };
        Map<String, Provider<ILanguageModelBuilder>> builders = new HashMap<>();
        builders.put("bedrock", () -> builder);
        builders.put("openai", () -> builder);
        registry = new ChatModelRegistry(builders, variables, secrets, null, mock(VaultHostAllowlist.class));
        workspaces = mock(WorkspaceSettings.class);
        registry.workspaceSettings = workspaces;
    }

    private void assertRefused(Map<String, String> params) {
        assertThrows(RestrictedProviderPointing.SteerableException.class, () -> registry.getOrCreate("bedrock", params, AGENT));
        assertThrows(RestrictedProviderPointing.SteerableException.class, () -> registry.getOrCreateStreaming("bedrock", params, AGENT));
        assertThrows(RestrictedProviderPointing.SteerableException.class, () -> registry.resolveForSideModel("bedrock", params, AGENT));
        assertEquals(0, builds.get());
        verify(variables, never()).resolveAll(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"modelId", "region", "endpointOverride", "profileName", "accessKeyId", "deploymentName"})
    @DisplayName("every build path refuses a pointing parameter read from an editor-writable variable")
    void refused(String parameter) {
        assertRefused(Map.of(parameter, "${vars:steered}"));
    }

    @Test
    @DisplayName("the refusal names the parameter, not the variable")
    void message() {
        var refusal = assertThrows(RestrictedProviderPointing.SteerableException.class,
                () -> registry.getOrCreate("bedrock", Map.of("modelId", "${vars:steered}"), AGENT));

        assertTrue(refusal.getMessage().contains("modelId"), refusal.getMessage());
        assertFalse(refusal.getMessage().contains("steered"), refusal.getMessage());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("the document bridge expands variables before the build, so it is refused before it expands them")
    void documentBridge(boolean image) throws Exception {
        var store = mock(IAttachmentStore.class);
        when(store.rootOf(any(), any())).thenReturn("root");
        var bridge = new DocumentModalityBridge(store, mock(DocumentSpendGate.class), registry, DocumentSettings.none(), new SimpleMeterRegistry(),
                null);
        var steered = new EffectiveDocumentsConfig.Bridge.Model("bedrock", Map.of("modelId", "${vars:steered}"), 1.0, 1.0, 300, 0.01);
        var memory = new ConversationMemory("64b7f0c2a1d3e4f5a6b7c8d9", "64b7f0c2a1d3e4f5a6b7c8e0", 1, "user-1");
        var part = bridge.open(memory, new EffectiveDocumentsConfig.Bridge(steered, steered, 0.25), true).forPart("ref", memory.getConversationId());

        var answer = image
                ? part.describe(new ImageBlock(3, 100f, 1, "i-1", 200, 100, "Revenue", ImageBlock.Origin.EMBEDDED), id -> null)
                : part.transcribe(new AudioBlock(3, 100f, 1, "a-1", "audio/mpeg", 10L, 5.0, "clip.mp3"), id -> null);

        assertNull(answer.text());
        assertEquals("the bridge model's configuration is not allowed", answer.refusal());
        verify(variables, never()).resolveAll(any());
        assertEquals(0, builds.get());
    }

    @Test
    @DisplayName("a literal, a non-pointing parameter and an unrestricted provider are built as before")
    void unaffected() throws Exception {
        assertNotNull(registry.getOrCreate("bedrock", Map.of("modelId", "anthropic.claude"), AGENT));
        assertNotNull(registry.getOrCreate("bedrock", Map.of("modelId", "anthropic.claude", "temperature", "${vars:heat}"), AGENT));
        assertNotNull(registry.getOrCreate("openai", Map.of("modelName", "${vars:model}"), AGENT));
    }

    @Test
    @DisplayName("any provider: a plaintext key whose endpoint an editor's variable decides is refused, on the text as configured")
    void literalCredentialBesideASteeredEndpoint() {
        registry.literalCredentialGuard = new LiteralCredentialGuard(true, workspaces);
        String literal = "LITERAL-PARTNER-KEY-0123456789";

        var refusal = assertThrows(RestrictedProviderPointing.SteerableException.class,
                () -> registry.requireNotSteeredByTemplate("openai", Map.of("apiKey", literal, "baseUrl", "${vars:llm}")));
        assertTrue(refusal.getMessage().contains("baseUrl"), refusal.getMessage());
        assertFalse(refusal.getMessage().contains(literal), refusal.getMessage());

        assertDoesNotThrow(() -> registry.requireNotSteeredByTemplate("openai", Map.of("apiKey", "${vault:k}", "baseUrl", "${vars:llm}")));
        assertDoesNotThrow(() -> registry.requireNotSteeredByTemplate("openai", Map.of("apiKey", literal, "modelName", "${vars:model}")));
    }

    @Test
    @DisplayName("a cascade step's and a judge's type is judged as configured, not as the variable resolves")
    void literalCredentialUnderASteeredType() {
        registry.literalCredentialGuard = new LiteralCredentialGuard(true, workspaces);
        when(variables.resolveValue(any())).thenReturn("openai");
        var step = new LlmConfiguration.CascadeStep();
        step.setType("${vars:provider}");
        step.setParameters(Map.of("apiKey", "LITERAL-PARTNER-KEY-0123456789"));
        var task = new LlmConfiguration.Task();
        task.setId("t");
        task.setType("openai");
        task.setParameters(Map.of());
        var executor = new CascadingModelExecutor(registry, variables, mock(ITemplatingEngine.class), new LegacyChatExecutor(),
                new StreamingLegacyChatExecutor(), null, new CallerIdentityContext(null, null));

        var refusal = assertThrows(RestrictedProviderPointing.SteerableException.class,
                () -> executor.resolveStepModel(step, task, Map.of(), Map.of(), mock(IConversationMemory.class), "Cascade step"));
        assertTrue(refusal.getMessage().contains("type"), refusal.getMessage());
        assertThrows(RestrictedProviderPointing.SteerableException.class,
                () -> registry.requireNotSteeredByTemplate("openai", "${vars:provider}", step.getParameters()));
    }

    @Test
    @DisplayName("a knowledge base's companion-text model is refused before it is built")
    void companionText() {
        registry.literalCredentialGuard = new LiteralCredentialGuard(true, workspaces);
        var settings = new MultimodalSettings.CompanionText();
        settings.setProvider("openai");
        settings.setParameters(Map.of("apiKey", "LITERAL-PARTNER-KEY-0123456789", "modelName", "m", "baseUrl", "${vars:llm}"));
        var segment = mock(MediaSegment.class);
        when(segment.modality()).thenReturn(MediaModality.IMAGE);

        var failure = assertThrows(CompanionTextException.class, () -> new ChatCompanionTextGenerator(registry).describe(segment, settings));
        assertTrue(failure.getMessage().contains("baseUrl"), failure.getMessage());
        assertEquals(0, builds.get());
    }

    @Test
    @DisplayName("a knowledge base's embedding model and vector store are held to the same rule, before anything is expanded")
    void knowledgeBase() {
        var guard = new LiteralCredentialGuard(true, workspaces);
        var config = new RagConfiguration();
        config.setEmbeddingProvider("openai");
        config.setEmbeddingParameters(Map.of("apiKey", "LITERAL-PARTNER-KEY-0123456789", "baseUrl", "${vars:llm}"));
        config.setStoreType("qdrant");
        config.setStoreParameters(Map.of("apiKey", "LITERAL-PARTNER-KEY-0123456789", "host", "${vars:db}"));
        var models = new EmbeddingModelFactory(variables, mock(SecretResolver.class));
        models.literalCredentialGuard = guard;
        var stores = new EmbeddingStoreFactory(variables, mock(SecretResolver.class));
        stores.literalCredentialGuard = guard;

        assertThrows(LiteralCredentialGuard.SteeredDestinationException.class,
                () -> models.getOrCreate(config, EmbeddingInputType.DOCUMENT, AGENT));
        assertThrows(LiteralCredentialGuard.SteeredDestinationException.class, () -> stores.build("kb1", config, AGENT));
        verify(variables, never()).resolveAll(any());
    }

    @Test
    @DisplayName("under workspace enforcement the default tenant is the administrator's; a space's variable is not")
    void enforcement() throws Exception {
        when(workspaces.isEnforcing()).thenReturn(true);

        assertNotNull(registry.getOrCreate("bedrock", Map.of("modelId", "${vars:model}"), AGENT));
        assertThrows(RestrictedProviderPointing.SteerableException.class,
                () -> registry.getOrCreate("bedrock", Map.of("modelId", "${vars:t.finance.0123456789abcdef/model}"), AGENT));
    }

    @Test
    @DisplayName("a registry that does not know whether workspaces are enforced refuses")
    void unknownEnforcement() {
        registry.workspaceSettings = null;
        assertRefused(Map.of("modelId", "${vars:model}"));
    }

    @ParameterizedTest
    @CsvSource({
            "${vars:platform.model}, false, false",
            "${vars:PLATFORM.model}, false, false",
            "${vars:default/platform.model}, false, false",
            "${vars:t.finance.0123456789abcdef/platform.model}, true, true",
            "${vars:default/model}, true, false",
            "${vars:default/model}, false, true",
            "${vars:platform.a}-${vars:b}, false, true",
            "plain, false, false"})
    @DisplayName("who can write a variable: the reserved keys and, when enforced, the default tenant are the administrator's")
    void editorWritable(String value, boolean enforced, boolean writable) {
        assertEquals(writable, RestrictedProviderPointing.editorWritableReference(value, enforced).isPresent());
    }

    @ParameterizedTest
    @ValueSource(strings = {"accessToken", "customHeaders", "customQueryParams", "customParameters", "organizationId"})
    @DisplayName("credential and body parameters of the builders point too")
    void credentialParameters(String parameter) {
        assertTrue(LlmProviderAuthorPolicy.isPointing(parameter), parameter);
    }

    @Test
    @DisplayName("every parameter a builder declares secret points its provider")
    void everySecretParameterPoints() {
        for (Class<? extends ILanguageModelBuilder> builder : List.of(OpenAILanguageModelBuilder.class,
                AnthropicLanguageModelBuilder.class, AzureOpenAiLanguageModelBuilder.class, BedrockLanguageModelBuilder.class,
                GeminiLanguageModelBuilder.class, HuggingFaceLanguageModelBuilder.class, MistralAiLanguageModelBuilder.class,
                OllamaLanguageModelBuilder.class, VertexGeminiLanguageModelBuilder.class, JlamaLanguageModelBuilder.class,
                OracleGenAiLanguageModelBuilder.class)) {
            for (String parameter : mock(builder, CALLS_REAL_METHODS).secretParameters()) {
                assertTrue(LlmProviderAuthorPolicy.isPointing(parameter), builder.getSimpleName() + " " + parameter);
            }
        }
    }

    @Test
    @DisplayName("a cascade step is refused when a template reads its model from a variable an editor can write")
    void templatedCascadeStep() throws Exception {
        var step = new LlmConfiguration.CascadeStep();
        step.setType("bedrock");
        step.setParameters(Map.of("modelId", "{vars.m}"));
        var cascade = new LlmConfiguration.ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("none");
        cascade.setSteps(List.of(step));
        var task = new LlmConfiguration.Task();
        task.setId("t");
        task.setType("bedrock");
        var templating = mock(ITemplatingEngine.class);
        when(templating.processTemplate(any(), any())).thenReturn("steered-model");
        when(variables.resolveValue(any())).thenAnswer(call -> call.getArgument(0));
        var watched = spy(registry);
        var executor = new CascadingModelExecutor(watched, variables, templating, new LegacyChatExecutor(),
                new StreamingLegacyChatExecutor(), null, new CallerIdentityContext(null, null));
        var messages = new ArrayList<ChatMessage>(List.of(UserMessage.from("hi")));

        assertThrows(LifecycleException.class, () -> executor.execute(cascade, messages, "sys", Map.of(), task,
                mock(IConversationMemory.class), mock(AgentOrchestrator.class), Map.of(), false, false, false));
        assertEquals(0, builds.get());
        // A live-streamed step looks up its streaming model first.
        assertThrows(LifecycleException.class, () -> executor.execute(cascade, messages, "sys", Map.of(), task,
                mock(IConversationMemory.class), mock(AgentOrchestrator.class), Map.of(), false, false, true));
        verify(watched, never()).getOrCreateStreaming(any(), any(), any());
        // Resume, revision and reprompt of a cascade step resolve it through this.
        assertThrows(RestrictedProviderPointing.SteerableException.class,
                () -> executor.resolveStepModel(step, task, Map.of(), Map.of(), mock(IConversationMemory.class), "Cascade step"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "{vars.m} | false | true",
            "a-{vars.m}-b | false | true",
            "{vars['m']} | false | true",
            "{vars.get('m')} | false | true",
            "{vars.get(properties.k)} | false | true",
            "{#if vars.m}x{/if} | false | true",
            "{#let v=vars}{v.m}{/let} | false | true",
            "{vars['platform.m']} | false | false",
            "{vars.m} | true | false",
            "${vars:m} | false | false",
            "{context.vars} | false | false",
            "{properties.model} | false | false",
            "my-vars | false | false"})
    @DisplayName("which templates read a variable an editor can write")
    void editorWritableTemplate(String value, boolean enforced, boolean writable) {
        assertEquals(writable, RestrictedProviderPointing.editorWritableTemplate(value, enforced).isPresent());
    }
}
