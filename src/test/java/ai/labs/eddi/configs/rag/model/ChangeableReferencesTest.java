/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.model;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChangeableReferencesTest {

    @ParameterizedTest
    @ValueSource(strings = {"${vars:model}", "{vars:model}", "Use {vars.tone}.", "{snippets.cautious_mode}", "{#if vars.x}a{/if}",
            "{context.a ?: vars.b}", "{#let v=vars}{v.x}{/let}", "{json:stringify(snippets)}", "{data:vars.x}", "{this.vars.x}", "{ vars.x",
            "{vars['a']}", "{this['vars'].a}", "{this.get('snippets')}", "{x.or('}').concat(vars.y)}", "a\n{#each\nsnippets}x{/each}"})
    void readsAVariableOrASnippet(String text) {
        // Qute reads "{ vars.x" as text, so it is the one that does not count.
        assertEquals(!text.startsWith("{ "), ChangeableReferences.readsVariableOrSnippet(text), text);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "Declare your vars and snippets.", "{\"vars\": {\"a\": 1}}", "{context.vars}", "{properties.my_vars}",
            "{memory.current.output}", "{#if context.a}vars{/if}", "{context.a ? 'vars' : 'none'}", "${vault:key}", "function() { vars = 1; }"})
    void readsNone(String text) {
        assertFalse(ChangeableReferences.readsVariableOrSnippet(text), text);
    }

    @Test
    void looksIntoWholeDocuments() {
        assertTrue(ChangeableReferences.readsVariableOrSnippet((Object) Map.of("a", List.of(1, Map.of("b", "{vars.x}")))));
        assertTrue(ChangeableReferences.readsVariableOrSnippet((Object) Map.of("{snippets.x}", 1)));
        assertFalse(ChangeableReferences.readsVariableOrSnippet((Object) Map.of("vars", List.of("x"))));
        assertFalse(ChangeableReferences.readsVariableOrSnippet((Object) null));
    }

    @Test
    void aFilledInValueIsOneTheConversationDecides() {
        for (String filled : List.of("{properties.url}", "https://{context.host}/v1", "${vault:a}{context.b}")) {
            assertTrue(ChangeableReferences.isFilledIn(filled), filled);
        }
        for (String written : List.of("https://api.example.com/v1", "${vault:key}", "{vault:key}", "${connection:crm}", "${caller:token}",
                "{\"type\": \"json\"}", "{}", "")) {
            assertFalse(ChangeableReferences.isFilledIn(written), written);
        }
    }

    @Test
    void namesTheParameterThatHoldsAVariable() {
        assertEquals("embeddingParameters.baseUrl", ChangeableReferences.variableIn("embeddingParameters", Map.of("baseUrl", "${vars:url}")));
        assertNull(ChangeableReferences.variableIn("embeddingParameters", Map.of("apiKey", "${vault:key}")));
        assertNull(ChangeableReferences.variableIn("embeddingParameters", null));
    }
}
