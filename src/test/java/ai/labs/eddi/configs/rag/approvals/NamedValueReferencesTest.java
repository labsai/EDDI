/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.approvals;

import ai.labs.eddi.modules.templating.impl.extensions.TemplateHelperStandIns;
import ai.labs.eddi.utils.PathNavigator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.HashMap;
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
            "${vars:a.b} | vars['a.b']",
            "$\\{vars:a} | vars.a",
            "{this['vars'].a} | vars.a",
            "{get('vars').get('a')} | vars.a",
            "{vars['a.b']} | vars['a.b']",
            "{vars.a+b} | vars['a+b']",
            "{vars.gr\u00f6sse} | vars['gr\u00f6sse']",
            "{#when x}{#is in vars.a vars.b}c{/when} | vars.a vars.b",
            "{#let k?=snippets.a}{k}{/let} | snippets.a",
            "${vars:team/model} | vars:team/model",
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
            "{json:stringify(snippets)}", "{this.get('snippets')}", "{#let vars?=1}{/let}", "{vars.get(context.a)}",
            "{vars.values}", "{vars['keys']}", "{snippets.size}", "${vars:{context.a}}", "${vars:a ?: context.b}",
            "${vars:a.}", "${context.none}{vars:a}", "{this.}", "{#for e in this.}{e.value}{/for}", "{#for e in this. x}{e.value}{/for}",
            "{#each this.}{it.value}{/each}", "{#let v=this.}{v}{/let}", "{str:concat(this. , '')}", "{#for e in data:this. x}{e}{/for}",
            "{#if (vars)}a{/if}", "{mappedKeys}", "{unknown(vars)}"})
    void notNamed(String text) {
        assertTrue(NamedValueReferences.in(text).unnamed(), text);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "Declare your vars and snippets.", "{\"vars\": {\"a\": 1}}", "{context.vars}", "{properties.my_vars}",
            "{memory.current.output}", "{#if context.a}vars{/if}", "{context.a ? 'vars' : 'none'}", "${vault:key}", "function() { vars = 1; }",
            "{ vars.x", "{! uses vars !}", "{this.context.a}", "{this['context'].a}", "{get('context').a}", "{#if a or b}x{/if}",
            "{context.values}", "{#let values=context.a}{/let}", "Is this {context.a} of values?",
            // Not a template, or one that is not rendered.
            "{vars[context.a]}", "{vars.a:b}", "{color: red}", "{name: string}", "{#section}", "\\{vars.a}", "{|{vars.a}|}", "{vars:team/key}",
            "\\sqrt{x}", "{a+b}", "{}", "{1}", "{ \"a\": this }", "/users/{id}/{name}"})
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
                NamedValueReferences.inValue("${vars:a} ${vars:t/b} {vars:t/c} {vars.c} {snippets.d}"));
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
        assertEquals(expected, NamedValueReferences.filled(text, VALUES, new ReadBudget()));
    }

    @ParameterizedTest
    @DisplayName("a path without braces reads a value too")
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "vars.a | vars.a",
            "vars.a + ' ' + snippets.b.c | snippets.b vars.a",
            "context.x - vars.my-key | vars.my-key",
            "vars.my-key + '!' | vars.my-key",
            "vars.my - vars.key | vars.key vars.my",
            "memory.current.vars.a | ``",
            "'vars' + context.a | ``"})
    void paths(String path, String names) {
        for (String field : List.of("fromObjectPath", "valuePath", "pathToTargetArray")) {
            NamedValueReferences found = NamedValueReferences.in(Map.of(field, path));
            assertEquals(names, found.names().stream().map(NamedValue::label).collect(Collectors.joining(" ")), path);
            assertFalse(found.unnamed(), path);
        }
        assertEquals("", namesIn(Map.of("name", path)));
    }

    @Test
    @DisplayName("what a path gives depends on the names found in it only")
    void pathsAsTheyAreRead() {
        Map<String, Object> vars = Map.of("a", "10", "b", "2", "a-b", "7", "a-1", "8", "a-b-1", "9", "a-", "6");
        List<String> operands = List.of("vars.a", "vars.b", "vars.a-b", "vars.a-1", "vars.a-b-1", "vars.a-b-c", "vars.a-", "context.n", "1", "'x'");
        List<String> paths = new ArrayList<>(operands);
        for (String left : operands) {
            for (String right : operands) {
                for (String operator : List.of("-", " - ", "+", " + ")) {
                    paths.add(left + operator + right);
                }
            }
        }
        for (String path : paths) {
            NamedValueReferences found = NamedValueReferences.in(Map.of("valuePath", path));
            for (String key : vars.keySet()) {
                if (found.unnamed() || found.names().contains(NamedValue.variable(null, key))) {
                    continue;
                }
                Map<String, Object> without = new HashMap<>(vars);
                for (String other : List.of("", "a-b", "a-1", "a-b-1", "a-")) {
                    // Also when a longer name does not exist.
                    without.remove(other);
                    Map<String, Object> changed = new HashMap<>(without);
                    changed.put(key, "changed");
                    assertEquals(valueOf(path, without), valueOf(path, changed), path + " reads " + key);
                }
            }
        }
    }

    private static Object valueOf(String path, Map<String, Object> vars) {
        return PathNavigator.getValue(path, Map.of("vars", vars, "context", Map.of("n", 5)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"vars", "snippets", " vars ", "'a' + vars", "vars[0]", "context.a - snippets", "vars + ''", "vars.a b"})
    void pathsToAllOfThem(String path) {
        assertTrue(NamedValueReferences.in(Map.of("fromObjectPath", path)).unnamed(), path);
    }

    @Test
    @DisplayName("the address of an API call is read as it is put together")
    void addresses() {
        Map<String, Object> call = Map.of("targetServerUrl", "https://{context", "httpCalls",
                List.of(Map.of("request", Map.of("path", ".a ?: vars.b}"))));
        assertEquals("vars.b", namesIn(call));
    }

    @Test
    @DisplayName("says which expression it is, so that a person finds it")
    void saysWhere() {
        assertEquals("{this}", NamedValueReferences.in("Hello {context.a}, {#if context.b}{this}{/if}").unnamedIn());
        assertTrue(NamedValueReferences.in("{json:serialize(this." + "a".repeat(5_000) + ", vars)}").unnamedIn().length() < 200);
    }

    @ParameterizedTest
    @DisplayName("whatever a render shows of a snippet or a variable is found in the text")
    @ValueSource(strings = {"{vars.a}", "{vars.a.raw}", "{vars.a ?: 'x'}", "{vars.a??}", "{vars.a.or('x')}", "{vars['a']}", "{vars.get('a')}",
            "{this.vars.a}", "{this['vars']['a']}", "{this.get('vars').a}", "{get('vars').a}", "{data:vars.a}", "{data:snippets.a}",
            "{#let v=vars}{v.a}{/let}", "{#let v=this}{v.vars.a}{/let}", "{#let v=vars.a}{v}{/let}", "{#with vars}{a}{/with}",
            "{#with this}{vars.a}{/with}", "{#with this.vars}{a}{/with}", "{#each vars}{it.value}{/each}", "{#each vars.values}{it}{/each}",
            "{#each this}{it.value}{/each}", "{#for e in this}{e.value}{/for}", "{#for e in this.entrySet}{e.value}{/for}", "{this}", "{this.values}",
            "{values}", "{entrySet}", "{#each values}{it}{/each}", "{#each entrySet}{it.value}{/each}", "{data:values}", "{data:this}",
            "{json:serialize(this)}", "{json:serialize(vars)}", "{str:concat(vars.a, 'x')}", "{this[context.key].a}", "{this.get(context.key).a}",
            "{get(context.key).a}", "{#let k=context.key}{this[k].a}{/let}", "{vars}", "{snippets}", "{raw}", "{safe}", "{this.raw}", "{or('x')}",
            "{context.key ?: this}", "{this ?: 'x'}", "{#if vars.a}{vars.a}{/if}", "{#when vars.a}{#is 'x'}{#else}{vars.a}{/when}"})
    void findsWhateverARenderShows(String text) {
        String shown;
        try {
            shown = TemplateHelperStandIns.runtimeEngine().parse(text)
                    .render(Map.of("vars", Map.of("a", "SHOWN"), "snippets", Map.of("a", "SHOWN"), "context", Map.of("key", "vars")));
        } catch (RuntimeException e) {
            // Not a template the engine renders.
            return;
        }
        NamedValueReferences found = NamedValueReferences.in(text);
        assertTrue(!shown.contains("SHOWN") || found.unnamed() || !found.names().isEmpty(), text + " shows " + shown);
    }
}
