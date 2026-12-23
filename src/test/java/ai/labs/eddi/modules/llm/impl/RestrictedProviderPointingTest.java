/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.modules.ingestion.extract.document.ImageBlock;
import ai.labs.eddi.modules.ingestion.extract.document.AudioBlock;
import ai.labs.eddi.engine.documents.spend.DocumentSpendGate;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.engine.security.spaces.WorkspaceSettings;
import ai.labs.eddi.modules.llm.impl.builder.ILanguageModelBuilder;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.VaultHostAllowlist;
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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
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
}
