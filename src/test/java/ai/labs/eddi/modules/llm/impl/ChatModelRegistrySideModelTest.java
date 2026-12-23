/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.modules.llm.impl.builder.ILanguageModelBuilder;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.VaultHostAllowlist;
import ai.labs.eddi.secrets.VaultReferencePlacement.MisplacedVaultReferenceException;
import dev.langchain4j.model.chat.ChatModel;
import jakarta.inject.Provider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link ChatModelRegistry#resolveForSideModel}: the transcription model of the
 * modality bridge gets its parameters through the same guards as a chat model,
 * and no model is built.
 */
@DisplayName("ChatModelRegistry — parameters for a side model")
class ChatModelRegistrySideModelTest {

    private static final SecretAccess AGENT = SecretAccess.agent("64b7f0c2a1d3e4f5a6b7c8e0");

    private SecretResolver secrets;
    private ChatModelRegistry registry;
    private final AtomicInteger builds = new AtomicInteger();

    @BeforeEach
    void setUp() {
        secrets = mock(SecretResolver.class);
        when(secrets.resolveSecrets(any(), any())).thenAnswer(inv -> {
            Map<String, String> in = inv.getArgument(0);
            var out = new HashMap<>(in);
            out.replaceAll((k, v) -> v != null && v.startsWith("${vault:") ? "plain-" + k : v);
            return out;
        });
        GlobalVariableResolver vars = mock(GlobalVariableResolver.class);
        when(vars.resolveAll(any())).thenAnswer(inv -> {
            Map<String, String> in = inv.getArgument(0);
            var out = new HashMap<>(in);
            out.replaceAll((k, v) -> "${vars:speech}".equals(v) ? "whisper-1" : v);
            return out;
        });
        Map<String, Provider<ILanguageModelBuilder>> builders = new HashMap<>();
        builders.put("openai", () -> new ApiKeyLanguageModelBuilder() {
            @Override
            public ChatModel build(Map<String, String> parameters) {
                builds.incrementAndGet();
                return mock(ChatModel.class);
            }
        });
        registry = new ChatModelRegistry(builders, vars, secrets, null, mock(VaultHostAllowlist.class));
    }

    @Test
    @DisplayName("a vault reference in the credential key is resolved for the agent; logging flags are not passed on")
    void resolves() throws Exception {
        Map<String, String> params = Map.of("modelName", "whisper-1", "apiKey", "${vault:openai-api-key}", "logRequests", "true");

        Map<String, String> resolved = registry.resolveForSideModel("openai", params, AGENT);

        assertTrue(resolved.get("apiKey").startsWith("plain-"), "resolved through the vault: " + resolved.get("apiKey"));
        assertEquals("whisper-1", resolved.get("modelName"));
        assertFalse(resolved.containsKey("logRequests"), "the provider's own body logging stays off");
        verify(secrets).requireGranted(anyMap(), eq(AGENT), anyString());
        assertEquals(0, builds.get(), "no chat model is built");
    }

    @Test
    @DisplayName("a secret not granted to the agent is refused before anything is resolved")
    void notGranted() {
        doThrow(new SecretResolver.SecretNotGrantedException("not granted")).when(secrets).requireGranted(anyMap(), eq(AGENT), anyString());

        assertThrows(SecretResolver.SecretNotGrantedException.class,
                () -> registry.resolveForSideModel("openai", Map.of("apiKey", "${vault:someone-elses-key}"), AGENT));
        verify(secrets, never()).resolveSecrets(any(), any());
    }

    @Test
    @DisplayName("a vault reference outside a credential key is refused, so its plaintext is never sent as data")
    void referenceInADataKey() {
        assertThrows(MisplacedVaultReferenceException.class,
                () -> registry.resolveForSideModel("openai", Map.of("modelName", "${vault:openai-api-key}"), AGENT));
        verify(secrets, never()).resolveSecrets(any(), any());
    }

    @Test
    @DisplayName("expanding a model's name reads variables only: a vault reference stays a reference")
    void expandsVariablesOnly() throws Exception {
        var expanded = registry.withVariablesExpanded("openai", Map.of("modelName", "${vars:speech}", "baseUrl", "${vault:some-key}"));

        assertEquals(Map.of("modelName", "whisper-1", "baseUrl", "${vault:some-key}"), expanded);
        verify(secrets, never()).resolveSecrets(any(), any());
    }

    @Test
    @DisplayName("an unknown provider type is refused")
    void unknownType() {
        assertThrows(ChatModelRegistry.UnsupportedLlmTaskException.class, () -> registry.resolveForSideModel("nope", Map.of(), AGENT));
    }
}
