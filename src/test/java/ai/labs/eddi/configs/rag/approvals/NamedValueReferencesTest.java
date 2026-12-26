/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.approvals;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("Which snippets and variables a text names")
class NamedValueReferencesTest {

    private static final NamedValues VALUES = name -> Map
            .of("vars.url", "https://a.example.com", "snippets.tone", "kind", "vars.outer", "${vars:url}/x", "vars.loop", "${vars:loop}")
            .get(name.label());

    private static String namesIn(Object text) {
        return NamedValueReferences.in(text).names().stream().map(NamedValue::label).collect(Collectors.joining(" "));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "Use {vars.tone}. | vars.tone",
            "{snippets.cautious_mode} | snippets.cautious_mode",
            "${vars:model} | vars.model",
            "{vars:a.b} | vars.a.b",
            "${vars:team/model} | vars.team/model",
            "{vars.default-model ?: 'small'} | vars.default-model",
            "{vars.a??} | vars.a",
            "{vars.a.or('b')} | vars.a",
            "{#if vars.x}a{/if} | vars.x",
            "{#if vars.x == 'a' && !snippets.y.isEmpty}a{/if} | snippets.y vars.x",
            "{context.a ?: vars.b} | vars.b",
            "{data:vars.x} | vars.x",
            "{this.vars.x} | vars.x",
            "{vars['a']} | vars.a",
            "{vars.get('size')} | vars.size",
            "{vars.containsKey(\"a\")} | vars.a",
            "{x.or('}').concat(vars.y)} | vars.y",
            "{#each snippets.list.split(',')}x{/each} | snippets.list",
            "{context.name}'s {vars.a} isn't {vars.b} | vars.a vars.b"})
    void named(String text, String names) {
        assertEquals(names, namesIn(text), text);
        assertFalse(NamedValueReferences.in(text).unnamed(), text);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{vars}", "{#each snippets}{it}{/each}", "a\n{#each\nsnippets}x{/each}", "{#let v=vars}{v.x}{/let}",
            "{json:stringify(snippets)}", "{this['vars'].a}", "{this.get('snippets')}", "{vars[context.a]}", "{vars.get(context.a)}",
            "{vars.values}", "{vars['keys']}", "{snippets.size}", "${vars:{context.a}}", "{vars.a+b}", "{vars.gr\u00f6sse}", "{vars.a:b}"})
    void notNamed(String text) {
        assertTrue(NamedValueReferences.in(text).unnamed(), text);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "Declare your vars and snippets.", "{\"vars\": {\"a\": 1}}", "{context.vars}", "{properties.my_vars}",
            "{memory.current.output}", "{#if context.a}vars{/if}", "{context.a ? 'vars' : 'none'}", "${vault:key}", "function() { vars = 1; }",
            "{ vars.x", "{! uses vars !}"})
    void none(String text) {
        assertEquals("", namesIn(text), text);
        assertFalse(NamedValueReferences.in(text).unnamed(), text);
    }

    @Test
    void looksIntoWholeDocuments() {
        assertEquals("snippets.b vars.a", namesIn(Map.of("k", List.of(1, Map.of("{snippets.b}", "{vars.a}")))));
        assertEquals("", namesIn(Map.of("vars", List.of("x"))));
        assertEquals("", namesIn(null));
    }

    @Test
    @DisplayName("in a value only a reference to a variable is still resolved")
    void inAValue() {
        assertEquals(Set.of(NamedValue.variable(null, "a"), NamedValue.variable("t", "b")),
                NamedValueReferences.inValue("${vars:a} {vars:t/b} {vars.c} {snippets.d}"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "{vars.url}/v1 | https://a.example.com/v1",
            "${vars:outer} | https://a.example.com/x",
            "{vars.none ?: 'b'} | b",
            "{vars['url']} | https://a.example.com",
            "{snippets.tone.raw} | kind",
            "${vars:loop} | ${vars:loop}",
            "{vars.none} | {vars.none}",
            "{vars.url.toUpperCase} | {vars.url.toUpperCase}",
            "{context.a} | {context.a}"})
    void filled(String text, String expected) {
        assertEquals(expected, NamedValueReferences.filled(text, VALUES));
    }

    @Test
    @Timeout(20)
    void aLongTextOfBracesEnds() {
        assertTrue(NamedValueReferences.in("{a".repeat(100_000) + " vars}").unnamed());
    }
}
