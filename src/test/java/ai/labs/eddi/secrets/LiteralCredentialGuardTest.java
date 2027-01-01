/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets;

import ai.labs.eddi.engine.security.spaces.WorkspaceSettings;
import ai.labs.eddi.secrets.LiteralCredentialGuard.SteeredDestinationException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("LiteralCredentialGuard — a plaintext credential does not follow a variable an editor can write")
class LiteralCredentialGuardTest {

    private static final String LITERAL = "LITERAL-PARTNER-KEY-0123456789";

    private static LiteralCredentialGuard guard(boolean authorization, boolean workspaces) {
        WorkspaceSettings settings = mock(WorkspaceSettings.class);
        when(settings.isEnforcing()).thenReturn(workspaces);
        return new LiteralCredentialGuard(authorization, settings);
    }

    private static Optional<String> steered(String type, Map<String, String> parameters) {
        return guard(true, false).steeredDestination(type, parameters);
    }

    @Test
    @DisplayName("an LLM or embedding endpoint read from a variable beside a literal key is refused, naming neither value nor variable")
    void endpoint() {
        var parameters = Map.of("apiKey", LITERAL, "baseUrl", "${vars:llm-base}", "modelName", "${vars:model}");
        assertEquals(Optional.of("baseUrl"), steered("openai", parameters));
        assertEquals(Optional.of("baseUrl"), steered("openai", Map.of("apiKey", LITERAL, "baseUrl", "{vars.llm}/v1")));
        assertEquals(Optional.of("type"), steered("${vars:provider}", Map.of("apiKey", LITERAL)));
        assertEquals(Optional.of("host"), steered("pgvector", Map.of("password", LITERAL, "host", "${vars:db}")));

        var guard = guard(true, false);
        var refused = assertThrows(SteeredDestinationException.class, () -> guard.requireFixedDestination("openai", parameters, "embedding model"));
        assertFalse(refused.getMessage().contains(LITERAL) || refused.getMessage().contains("llm-base"), refused.getMessage());
    }

    @Test
    @DisplayName("allowed: a vault reference, a placeholder key, a variable that is no destination, and a variable only an administrator writes")
    void allowed() {
        assertEquals(Optional.empty(), steered("openai", Map.of("apiKey", "${vault:k}", "baseUrl", "${vars:llm-base}")));
        assertEquals(Optional.empty(), steered("openai", Map.of("apiKey", "{context.userKey}", "baseUrl", "${vars:llm-base}")));
        assertEquals(Optional.empty(), steered("openai", Map.of("apiKey", "not-needed", "baseUrl", "${vars:llm-base}")));
        assertEquals(Optional.empty(), steered("openai", Map.of("baseUrl", "${vars:llm-base}", "customHeaders",
                "{\"Authorization\":\"GenieKey ${vault:k}\",\"X-Api-Key\":\"none\"}")));
        assertEquals(Optional.of("baseUrl"), steered("openai", Map.of("baseUrl", "${vars:llm-base}", "customHeaders",
                "{\"Authorization\":\"GenieKey " + LITERAL + "\"}")));
        assertEquals(Optional.empty(), steered("openai", Map.of("apiKey", LITERAL, "modelName", "${vars:model}")));
        assertEquals(Optional.empty(), steered("openai", Map.of("apiKey", LITERAL, "baseUrl", "${vars:platform.llm}")));

        var parameters = Map.of("apiKey", LITERAL, "baseUrl", "${vars:llm-base}");
        assertEquals(Optional.empty(), guard(true, true).steeredDestination("openai", parameters), "workspaces: the variable is the admin's");
        assertEquals(Optional.empty(), guard(false, false).steeredDestination("openai", parameters), "no authorization: nobody is an editor");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"${vars:base}/v1", "https://${vars:host}/v1", "https://${vars:tenant/host}:8443", "${vars:scheme}://h/v1",
            "https://api.example${vars:suffix}?q=1"})
    @DisplayName("a target whose host a variable decides is refused")
    void steeredTargets(String target) {
        assertThrows(SteeredDestinationException.class, () -> guard(true, false).requireFixedTarget(target, "API call 'x'"));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"https://api.example.com/${vars:version}/x", "https://api.example.com?region=${vars:region}",
            "https://api.example.com/v1"})
    @DisplayName("a variable behind the host does not move the request")
    void fixedTargets(String target) {
        assertDoesNotThrow(() -> guard(true, false).requireFixedTarget(target, "API call 'x'"));
    }
}
