/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.templating.impl;

import ai.labs.eddi.modules.templating.ITemplatingEngine.TemplateEngineException;
import io.quarkus.qute.Engine;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link TemplatingEngine#readsOtherThan}, held against what it renders. */
@DisplayName("Which template data a configured text reads")
class TemplateReadsTest {

    /** Two arguments of a call and the deployment's variables. */
    private static final Set<String> KNOWN = Set.of("city", "items", "vars");

    private final TemplatingEngine engine = new TemplatingEngine(Engine.builder().addDefaults().strictRendering(false)
            .addNamespaceResolver(new ConfigReferenceNamespaceResolvers.GlobalVariable())
            .addNamespaceResolver(new ConfigReferenceNamespaceResolvers.Vault())
            .addNamespaceResolver(new ConfigReferenceNamespaceResolvers.Connection()).build());

    @ParameterizedTest
    @ValueSource(strings = {"", "plain", "{city}", "{city.toLowerCase}", "{vars.region}", "${vars:region}", "Bearer ${vault:key}",
            "Bearer ${vault:team/key.v2}", "${connection:shop}", "{ \"a\": 1 }", "{\"a\": {\"b\": \"{city}\"}}", "{\n \"a\": 1}",
            "{#if city == 'properties.x'}a{#else}b{/if}", "{#if city}a{#else if items}b{/if}", "{! {properties.x} !}", "{|{properties.x}|}",
            "\\{properties.x\\}", "{city ?: 'none'}", "{city ? 'a' : 'b'}", "{#for item in items}{item.id}{#if item_hasNext},{/if}{/for}",
            "{#for item in items}{#for part in item.parts}{part}{city}{/for}{#else}none{/for}", "{#each items}{it.id}{/each}"})
    @DisplayName("only the known names: as such, and the same text for any two users")
    void readsOnlyWhatIsKnown(String template) throws Exception {
        assertFalse(engine.readsOtherThan(template, KNOWN), template);
        assertEquals(render(template, "alice"), render(template, "bob"), template);
    }

    @Test
    @DisplayName("a request body over several lines is read like one on a single line")
    void bodyOverSeveralLines() throws Exception {
        String body = """
                {
                  "city": "{city}",
                  "region": "{vars.region}",
                  "filter": {
                    "ids": [
                      {#for item in items}
                      "{item.id}"{#if item_hasNext},{/if}
                      {/for}
                    ]
                  }
                }
                """;

        for (String template : List.of(body, body.replace("\n", "\r\n"))) {
            assertFalse(engine.readsOtherThan(template, KNOWN), template);
            assertTrue(render(template, "alice").contains("\"city\": \"Vienna\""), "the expression must be rendered");
            assertEquals(render(template, "alice"), render(template, "bob"));

            String personal = template.replace("{vars.region}", "{properties.x}");
            assertTrue(engine.readsOtherThan(personal, KNOWN), personal);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"{properties.x}", "{memory.current.input}", "{city} {userInfo.userId}",
            "Bearer \\{! {properties.x} !}", "\\{| {properties.x} |}", "{!}{properties.x}!}", "{|a|}{properties.x}{|b|}",
            "{#if properties.x == 'alice'}a{#else}b{/if}", "{#if !properties.admin}a{#else}b{/if}",
            "{#if city == 'none'}a{#else if properties.x == 'alice'}b{#else}c{/if}", "{none ?: properties.x}", "{items.get(properties.index).id}",
            "{\"a\": \"{properties.x}\"}", "${properties.x}",
            "{#let v=properties.x}{v}{/let}", "{#let city=properties.x}{city}{/let}", "{#set v=properties.x}{v}{/set}",
            "{#with properties}{x}{/with}", "{#when properties.x}{#is 'alice'}a{#else}b{/when}",
            "{#for item in properties.list}{item}{/for}", "{#for city in properties.list}{city}{/for}", "{#each properties.list}{it}{/each}",
            "{#for item in items}{properties.x}{/for}", "{#for item in items.get(1).parts}{#else}{properties.x}{/for}",
            "{#for item in items}{/for}{item}"})
    @DisplayName("a text that differs between two users reads something else")
    void whatDiffersBetweenUsersIsSeen(String template) throws Exception {
        assertNotEquals(render(template, "alice"), render(template, "bob"), "the template must tell the users apart: " + template);
        assertTrue(engine.readsOtherThan(template, KNOWN), template);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{unknown}", "{snippets.tone}", "{this}", "{data:properties}", "{inject:bean.value}", "{time:now}", "{city",
            "${vars:open",
            "{! open {properties.x}", "{#unknown}{/unknown}", "{#for item in items}{/for}{item_count}", "${vars:{properties.x}}",
            "${other:{properties.x}}", "{city.concat(properties.x)}",
            "{vars:region.concat(properties.x)}", "{vars:region ?: properties.x}", "{@java.lang.String city}{city}"})
    @DisplayName("what does not parse or is not understood counts as reading something else")
    void whatIsNotUnderstoodCounts(String template) {
        assertTrue(engine.readsOtherThan(template, KNOWN), template);
    }

    @Test
    @DisplayName("nothing configured reads nothing")
    void nothingConfigured() {
        assertFalse(engine.readsOtherThan(null, KNOWN));
    }

    @Test
    @DisplayName("the text is parsed once, together with its render")
    void parsedOnce() throws Exception {
        engine.readsOtherThan("{city}", KNOWN);
        engine.readsOtherThan("{city}", Set.of());
        render("{city}", "alice");

        assertEquals(1, engine.compiledTemplateCount());
    }

    private String render(String template, String user) throws TemplateEngineException {
        Map<String, Object> data = new HashMap<>();
        data.put("city", "Vienna");
        data.put("items", List.of(Map.of("id", "1", "parts", List.of("a", "b")), Map.of("id", "2", "parts", List.of())));
        data.put("vars", Map.of("region", "eu"));
        data.put("properties", Map.of("x", user, "admin", "alice".equals(user), "list", List.of(user), "index", "alice".equals(user) ? 0 : 1));
        data.put("memory", Map.of("current", Map.of("input", "I am " + user)));
        data.put("userInfo", Map.of("userId", user));
        // What a context entry of the client puts at the top level.
        data.put("item", user);
        data.put("x", user);
        return engine.processTemplate(template, data);
    }
}
