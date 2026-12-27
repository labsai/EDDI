/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.approvals;

import ai.labs.eddi.modules.llm.impl.LlmTask;
import ai.labs.eddi.modules.templating.ITemplatingEngine.TemplateEngineException;
import ai.labs.eddi.modules.templating.impl.CallerNamespaceResolver;
import ai.labs.eddi.modules.templating.impl.ConfigReferenceNamespaceResolvers;
import ai.labs.eddi.modules.templating.impl.TemplatingEngine;
import ai.labs.eddi.modules.templating.impl.extensions.TemplateHelperStandIns;
import ai.labs.eddi.utils.PathNavigator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Renders generated templates with a marker as the value of every snippet and
 * variable. A marker in the output has to be named, or the text refused.
 */
@DisplayName("Whatever a render shows of a snippet or a variable is named, or the text is refused")
class NamedValueReferencesEngineTest {

    private static final String[] KEYS = {"a", "b", "a.b", "a_b", "a-b", "size", "keys", "values", "raw", "value", "key", "get", "this", "or"};
    private static final Pattern MARKER = Pattern.compile("Q([VS])([A-Za-z_.\\-]+?)Q");
    private static final Pattern RESOLVED_LATER = Pattern.compile("\\$\\{vars:(?:([\\w.\\-]+)/)?([\\w.\\-]+)}");

    private static final String[] ROOTS = {"vars", "snippets", "this.vars", "this['vars']", "this[\"snippets\"]", "data:vars", "data:snippets",
            "this.get('vars')", "get('vars')", "get(\"snippets\")", "this", "this.", "this. ", "this. x", "this .x", "this.\tx", "context",
            "data:this",
            "data:this.", "data:this. x", "vars.", "vars. x", "vars.raw", "vars.safe", "vars.orEmpty", "this.raw", "(vars)", "(this)", "((this.))",
            "vars.or(snippets)", "snippets.ifTruthy(vars)", "vars ?: snippets", "context.none ?: vars", "context.none.or(vars)", "this.or(vars)",
            "str:concat(vars)", "str:concat(this. , '')", "json:serialize(vars)", "json:serialize(this. x)", "json:serialize(data:this.)",
            "json:deserialize(json:serialize(vars))", "this.entrySet", "entrySet", "values", "vars.entrySet", "vars.values", "this.values",
            "vars.get('a')", "this.context", "vars:a", "vars:b", "vars:t/a", "context:a", "vault:a", "context.key ?: this", "context.list", "raw",
            "safe", "orEmpty", "mappedKeys", "or('x')", "ifTruthy(this)", "get(context.key)", "this[context.key]", "!vars", "context.key == vars.a"};
    private static final String[] ACCESS = {"", ".a", ".b", "['a']", "[\"b\"]", "['a.b']", ".get('a')", ".get(\"b\")", "[context.k]",
            ".get(context.k)", ".a.raw", ".a ?: 'x'", ".a??", ".a.or('x')", ".values", ".entrySet", ".keys", ".size", ".raw", ".vars.a",
            ".snippets.b", "['vars'].a", ".get('vars').b", ".value", ".key", ".value.a", " .a", ". a", "\n.a", ".a ", ".a\n", ".get( 'a' )",
            "[ 'a' ]", ".get('a').raw", ".getOrDefault('a','x')", ".a.toString", ".a.concat('')", "[context.key].a", ".get(context.key).a", ".a.b",
            ".a_b", ".a-b", ".vars['a']", "?.a", ".[a]", ".a.replace('x','y')", ".a ? vars.b : 'n'", " : vars.a", " ? snippets.b : 'n'",
            ".a : vars.b", " && vars.b", " || snippets.a", " or vars.b", ".a eq vars.b", ".", ".."};
    private static final String[] SHAPES = {"{%s}", "${%s}", "$\\{%s}", "{ %s}", "{#each %s}{it}{it.value}{it.a}{/each}",
            "{#for e in %s}{e}{e.value}{e.a}{e.b}{/for}", "{#for e in %s}{e.value.a}{e.value.get('b')}{/for}",
            "{#for\ne in\t%s}{#if e.key == 'vars'}{e.value.a}{/if}{/for}", "{#let v=%s}{v}{v.a}{v.b}{v.value}{/let}",
            "{#with %s}{a}{b}{vars.a}{value}{this}{/with}", "{#with %s}{this.}{values}{/with}", "{#if %s}{a}{vars.b}{/if}",
            "{#if context.none}x{#else if %s}{vars.a}{#else}{snippets.b}{/if}", "{#set v=%s}{v}{v.a}{/set}",
            "{#when %s}{#is 'x'}x{#else}{a}{/when}", "{#switch context.k}{#case 'a'}{%s}{/switch}", "{#let k='a'}{%s[k]}{/let}",
            "{#let k='vars'}{this[k].a}{%s}{/let}", "{#let v=%s /}{v.a}{v}", "{#each %s}{#each it}{it}{it.value}{/each}{/each}",
            "{#let a=%s b=vars}{a}{b.a}{/let}", "{#let v?=%s}{v}{v.a}{/let}", "{#let vars?=%s}{vars.a}{/let}", "{str:concat(%s,'')}",
            "{json:serialize(%s)}", "{#if true}{%s}{/if}", "{%s}{#with vars}{a}{/with}", "{! {%s} !}{%s}", "{|{%s}|}{%s}", "{|${%s}|}",
            "{#eval %s /}", "{#include %s /}", "{%s.or(vars.b)}", "{context.none ?: %s}", "{#let v = %s}{v.a}{/let}", "{#let v= %s}{v.a}{/let}",
            "{#for e in %s}{e_count}{e.value}{/for}", "{#each %s}{it_index}{it.value ?: it}{/each}", "{#let x=this}{x.%s}{/let}",
            "{#with this}{%s}{/with}", "{#with context}{%s}{vars.a}{/with}", "$\n{#if true}\n{%s}\n{/if}", "$\\{vars:{%s}\\}", "${'{vars:a'}}",
            "{@java.lang.String p=%s}{p}{p.a}", "${data:%s}", "${|{%s}|}", "${! x !}{%s}", "${%s.orEmpty}", "${#if true}{%s}{/if}",
            "${%s.replace('vault','vars')}", "{'$'}{%s}", "{#let v=%s}${v}{/let}", "${str:concat('{va','rs:a}')}{%s}"};
    private static final String[] BITS = {" ", ".", "(", ")", "'", "\"", "[", "]", "?", ":", "\n", "\t", "#", "this.", "!", "|", "{", "}", "$",
            "vars",
            " : ", "\\", "{|", "|}", "{!", "!}", "??"};

    /** What an element of a list and a filter can be written as. */
    private static final String[] PATHS = {"vars", "snippets", "this", "this.", "this. x", "values", "vars.a", "context.list", "properties.list",
            "context.list}{vars.b}{#each context.list", "properties.vars", "properties"};
    private static final String[] FILTERS = {"", "vars.a", "vars.a == 'QVaQ'", "obj", "true}{this.", "this.", "obj.key == 'vars'"};
    private static final String[] VALUES = {"{obj}", "{obj.value}", "{obj.value.a}", "{vars.a}", "{/if}{vars.b}{#if true}", "{#else}{snippets.a}",
            "x", "{this.}", "{obj.a}"};

    private final Set<String> missed = new TreeSet<>();
    private int rendered;

    /** As in production, the references that pass through a render included. */
    private static TemplatingEngine engine() {
        return new TemplatingEngine(TemplateHelperStandIns.source().addNamespaceResolver(new ConfigReferenceNamespaceResolvers.Vault())
                .addNamespaceResolver(new ConfigReferenceNamespaceResolvers.LegacyVault())
                .addNamespaceResolver(new ConfigReferenceNamespaceResolvers.Connection())
                .addNamespaceResolver(new ConfigReferenceNamespaceResolvers.SecretContext())
                .addNamespaceResolver(new ConfigReferenceNamespaceResolvers.GlobalVariable()).addNamespaceResolver(new CallerNamespaceResolver())
                .build());
    }

    private static Map<String, Object> data() {
        Map<String, Object> variables = new HashMap<>();
        Map<String, Object> snippets = new HashMap<>();
        for (String key : KEYS) {
            variables.put(key, "QV" + key + "Q");
            snippets.put(key, "QS" + key + "Q");
        }
        return Map.of("vars", variables, "snippets", snippets, "context", Map.of("key", "vars", "k", "a", "name", "b", "list", List.of("a", "b")),
                "properties", Map.of("list", List.of(Map.of("a", "1"), Map.of("a", "2"))));
    }

    private void check(String text, Object document, TemplatingEngine engine, Map<String, Object> data) {
        NamedValueReferences found = NamedValueReferences.in(document);
        for (String form : List.of(text, LlmTask.escapeConfigReferenceMentions(text))) {
            String shown;
            try {
                shown = engine.processTemplate(form, data);
                rendered++;
            } catch (TemplateEngineException e) {
                // An LLM parameter is then used as it is written.
                shown = text;
            }
            if (found.unnamed()) {
                return;
            }
            Matcher marker = MARKER.matcher(shown);
            while (marker.find()) {
                require(found, "V".equals(marker.group(1)) ? NamedValue.variable(null, marker.group(2)) : NamedValue.snippet(marker.group(2)), text);
            }
            Matcher later = RESOLVED_LATER.matcher(shown);
            while (later.find()) {
                require(found, NamedValue.variable(later.group(1), later.group(2)), text);
            }
        }
    }

    private void require(NamedValueReferences found, NamedValue name, String text) {
        if (!found.names().contains(name) && !text.contains("QV")) {
            missed.add(text.replace("\n", "\\n").replace("\t", "\\t") + "  shows " + name.label() + ", named: "
                    + found.names().stream().map(NamedValue::label).collect(Collectors.joining(" ")));
        }
    }

    private void nothingMissed(int atLeast) {
        assertTrue(rendered > atLeast, "rendered " + rendered);
        assertEquals("", missed.stream().limit(40).collect(Collectors.joining("\n")), missed.size() + " missed");
    }

    @Test
    void everyShapeOfEveryExpression() {
        TemplatingEngine engine = engine();
        Map<String, Object> data = data();
        int at = 0;
        for (String shape : SHAPES) {
            for (String root : ROOTS) {
                for (String access : ACCESS) {
                    // Every seventh, a different one each time: all of them take half a minute.
                    if (++at % 7 != 0) {
                        continue;
                    }
                    String text = shape.replace("%s", root + access);
                    check(text, text, engine, data);
                }
            }
        }
        nothingMissed(15_000);
    }

    @Test
    void slightlyBrokenOnes() {
        TemplatingEngine engine = engine();
        Map<String, Object> data = data();
        Random random = new Random(20261226);
        for (int i = 0; i < 15_000; i++) {
            String expression = ROOTS[random.nextInt(ROOTS.length)] + ACCESS[random.nextInt(ACCESS.length)]
                    + (random.nextInt(3) == 0 ? ACCESS[random.nextInt(ACCESS.length)] : "");
            String text = SHAPES[random.nextInt(SHAPES.length)].replace("%s", expression);
            for (int change = random.nextInt(4); change > 0; change--) {
                int at = random.nextInt(text.length());
                text = text.substring(0, at) + BITS[random.nextInt(BITS.length)] + text.substring(random.nextInt(3) == 0 ? at + 1 : at);
            }
            check(text, text, engine, data);
        }
        nothingMissed(5_000);
    }

    @Test
    @DisplayName("also through a path, however it is written")
    void everyPath() {
        String[] bits = {"vars", "snippets", "a", "b", "a-b", ".", ".", ".", "..", " ", "+", "-", " + ", " - ", "''", "' '", "'", "[0]", "[", "]",
                "context", "list", "\t", "\u0001", "1", "this", "vars.a", "snippets.b", ". + ''"};
        Map<String, Object> data = data();
        Random random = new Random(20261227);
        for (int i = 0; i < 300_000; i++) {
            StringBuilder written = new StringBuilder();
            for (int bit = random.nextInt(7); bit >= 0; bit--) {
                written.append(bits[random.nextInt(bits.length)]);
            }
            String path = written.toString();
            Object value = PathNavigator.getValue(path, data);
            if (value == null) {
                continue;
            }
            rendered++;
            NamedValueReferences found = NamedValueReferences.in(Map.of("fromObjectPath", path));
            Matcher marker = MARKER.matcher(value.toString());
            while (!found.unnamed() && marker.find()) {
                require(found, "V".equals(marker.group(1)) ? NamedValue.variable(null, marker.group(2)) : NamedValue.snippet(marker.group(2)), path);
            }
        }
        nothingMissed(10_000);
    }

    @Test
    @DisplayName("also when the fields of an instruction are put together to one template")
    void onePerElement() {
        TemplatingEngine engine = engine();
        Map<String, Object> data = data();
        for (String path : PATHS) {
            for (String filter : FILTERS) {
                for (String value : VALUES) {
                    Map<String, Object> instruction = Map.of("iterationObjectName", "obj", "pathToTargetArray", path, "templateFilterExpression",
                            filter, "outputValue", value);
                    String start = "{#for obj in " + path + "}";
                    check(filter.isEmpty() ? start + value + "{/for}" : start + "{#if " + filter + "}" + value + "{/if}{/for}", instruction, engine,
                            data);
                    if (!filter.isEmpty()) {
                        check(start + "{#if " + filter + "}" + value + "{#else}{/if}{/for}", instruction, engine, data);
                        check("{#if " + filter + "}true{/if}", instruction, engine, data);
                    }
                }
            }
        }
        nothingMissed(1_000);
    }
}
