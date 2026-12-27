/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.apicalls.impl;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConfiguredTemplatesTest {

    private static final Set<String> ARGUMENTS = Set.of("city", "items");

    @ParameterizedTest
    @ValueSource(strings = {"", "plain", "{city}", "{city.toLowerCase}", "{vars.region}", "${vars:region}", "Bearer ${vault:key}", "{ \"a\": 1 }",
            "{\"a\": {\"b\": \"{city}\"}}", "{\n \"a\": 1}", "{#if city == 'properties.x'}a{#else}b{/if}", "{! {properties.x} !}",
            "{|{properties.x}|}", "{city ?: 'none'}"})
    void readsNothingOfTheConversation(String template) {
        assertFalse(ConfiguredTemplates.readConversationData(template, ARGUMENTS), template);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{properties.city}", "{memory.current.input}", "{userInfo.userId}", "{snippets.tone}", "{unknown}",
            "{city} {context.x}", "{#if properties.x}a{/if}", "{city ?: properties.x}", "{city.concat(properties.x)}",
            "{\"a\": \"{properties.x}\"}", "${vars:{properties.x}}", "${other:{properties.x}}", "${properties.x}", "{city", "${vars:open",
            "{! open {properties.x}", "{inject:bean.value}"})
    void readsOrMayReadTheConversation(String template) {
        assertTrue(ConfiguredTemplates.readConversationData(template, ARGUMENTS), template);
    }

    @Test
    void nothingConfigured_readsNothing() {
        assertFalse(ConfiguredTemplates.readConversationData(null, ARGUMENTS));
    }
}
