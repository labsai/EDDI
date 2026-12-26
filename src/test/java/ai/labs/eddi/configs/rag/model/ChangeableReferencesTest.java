/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.model;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChangeableReferencesTest {

    @Test
    void aFilledInValueIsOneTheConversationDecides() {
        for (String filled : List.of("{properties.url}", "https://{context.host}/v1", "${vault:a}{context.b}", "{vault : context.url}",
                "${vault : context.url}", "{ vault:x}{vault: context.url}", "{vault:x ? context.url : ''}", "${vault:x ?: context.url}",
                "{vault:x.or(context.url)}", "{connection:crm ?: context.url}", "{caller:token ? context.url : 1}", "{caller:other}", "{vault:}",
                "{vault:x || context.url}", "{vault:x\tcontext.url}", "{vault:x[context.url]}", "{${vault:a} context.url}",
                "{vault:x:context.url}")) {
            assertTrue(ChangeableReferences.isFilledIn(filled), filled);
        }
        for (String written : List.of("https://api.example.com/v1", "${vault:key}", "{vault:key}", "${connection:crm}", "${caller:token}",
                "${caller:userId}", "${eddivault:team/key-1.a_b}",
                "https://${vault:host}/v1", "{connection:crm}",
                "{\"type\": \"json\"}", "{}", "")) {
            assertFalse(ChangeableReferences.isFilledIn(written), written);
        }
    }

    @Test
    void namesTheParameterThatHoldsAVariable() {
        assertEquals("embeddingParameters.baseUrl", ChangeableReferences.variableIn("embeddingParameters", Map.of("baseUrl", "${vars:url}")));
        assertNull(ChangeableReferences.variableIn("embeddingParameters", Map.of("apiKey", "${vault:key}")));
        assertNull(ChangeableReferences.variableIn("embeddingParameters", Map.of("apiKey", "${vault:team/my key}")));
        assertEquals("embeddingParameters.baseUrl", ChangeableReferences.variableIn("embeddingParameters", Map.of("baseUrl", "${vault : url}")));
        assertNull(ChangeableReferences.variableIn("embeddingParameters", null));
    }
}
