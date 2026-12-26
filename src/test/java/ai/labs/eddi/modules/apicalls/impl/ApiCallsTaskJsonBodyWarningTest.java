/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.apicalls.impl;

import ai.labs.eddi.configs.apicalls.model.ApiCall;
import ai.labs.eddi.configs.apicalls.model.Request;
import ai.labs.eddi.configs.apicalls.model.ApiCallsConfiguration;
import ai.labs.eddi.configs.apicalls.model.ForEachInstruction;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Security review 2026-10-17, L16: a template expression spliced into a JSON
 * string literal of a request body is not escaped; deployment warns about it.
 */
@DisplayName("ApiCallsTask — expressions spliced into JSON string literals")
class ApiCallsTaskJsonBodyWarningTest {

    @Test
    @DisplayName("an expression inside a string literal is found")
    void findsQuotedExpressions() {
        assertEquals(List.of("{memory.current.input}"),
                ApiCallsTask.expressionsInsideJsonStrings("{\"text\": \"{memory.current.input}\", \"n\": 1}"));
        assertEquals(List.of("{properties.name}"),
                ApiCallsTask.expressionsInsideJsonStrings("{\"greeting\": \"Hello {properties.name}!\"}"));
    }

    @Test
    @DisplayName("json:serialize outside quotes, vault references and escaped quotes are not flagged")
    void safeShapesAreNotFlagged() {
        assertEquals(List.of(), ApiCallsTask.expressionsInsideJsonStrings("{\"text\": {json:serialize(memory.current.input)}}"));
        assertEquals(List.of(), ApiCallsTask.expressionsInsideJsonStrings("{\"key\": \"${vault:api-key}\"}"));
        assertEquals(List.of(), ApiCallsTask.expressionsInsideJsonStrings("{\"q\": \"a \\\"quoted\\\" word\", \"n\": {properties.n}}"));
        assertEquals(List.of(), ApiCallsTask.expressionsInsideJsonStrings("{\"json\": \"{\\\"nested\\\": 1}\"}"));
    }

    private static ApiCall toolCall(String contentType, String body) {
        var request = new Request();
        request.setContentType(contentType);
        request.setBody(body);
        var call = new ApiCall();
        call.setName("c");
        call.setParameters(Map.of("q", "the query"));
        call.setRequest(request);
        return call;
    }

    @Test
    @DisplayName("a tool argument in a body EDDI cannot escape is named; escaped content types are not")
    void argumentsInOtherContentTypes() {
        assertEquals(List.of("{q}"), ApiCallsTask.unguardedArguments(toolCall("text/plain", "say {q}")));
        assertEquals(List.of("{q}"), ApiCallsTask.unguardedArguments(toolCall("application/x-ndjson", "x\n{q}")));
        for (String type : List.of("application/x-www-form-urlencoded", "application/xml", "multipart/form-data")) {
            assertEquals(List.of(), ApiCallsTask.unguardedArguments(toolCall(type, "say {q}")), type);
        }
        assertEquals(List.of(), ApiCallsTask.unguardedArguments(toolCall("text/plain", "{q}")));
        assertEquals(List.of(), ApiCallsTask.unguardedArguments(toolCall("text/plain", "say {memory.current.input}")));
        var optedOut = toolCall("text/plain", "say {q}");
        optedOut.setEscapeToolArguments(false);
        assertEquals(List.of(), ApiCallsTask.unguardedArguments(optedOut));
    }

    private static final String FORM = "application/x-www-form-urlencoded";
    private static final String XML = "application/xml";

    /** What deploying {@code call} logs. */
    private static List<String> warningsOf(ApiCall call) {
        var config = new ApiCallsConfiguration();
        config.setHttpCalls(List.of(call));
        var messages = new ArrayList<String>();
        var handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                messages.add(record.getParameters() == null || record.getParameters().length == 0
                        ? record.getMessage()
                        : String.format(record.getMessage(), record.getParameters()));
            }

            @Override
            public void flush() {
                // nothing buffered
            }

            @Override
            public void close() {
                // nothing held
            }
        };
        var logger = Logger.getLogger(ApiCallsTask.class.getName());
        Level previousLevel = logger.getLevel();
        logger.setLevel(Level.ALL);
        logger.addHandler(handler);
        try {
            ApiCallsTask.warnAboutUnescapedJsonValues(config, "eddi://calls/1");
        } finally {
            logger.removeHandler(handler);
            logger.setLevel(previousLevel);
        }
        return messages;
    }

    private static void assertNamed(String contentType, String body, String expression, String advice) {
        List<String> warnings = warningsOf(toolCall(contentType, body));
        assertEquals(1, warnings.size(), warnings.toString());
        for (String part : List.of("httpCall 'c'", "uri:eddi://calls/1", expression, advice, "\"escapeToolArguments\": false")) {
            assertTrue(warnings.getFirst().contains(part), part + " in " + warnings);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"{encoder:urlEncode(q)}", "{str:upper(q)}", "{q.replace(' ', '+')}", "{json:serialize(q.trim())}", "{q ? 'a' : 'b'}"})
    @DisplayName("a form or XML body that computes with an argument is named, and what to do")
    void computedArgumentIsNamed(String expression) {
        assertNamed(FORM, "a=1&q=" + expression, expression, "Remove the template's own encoding");
        assertNamed(XML, "<a>" + expression + "</a>", expression, "Remove the template's own encoding");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{#if q == 'a b'}", "{#if x}{#else if q != 'a b'}", "{#when q}", "{#if q.contains('&')}", "{#for t in q.split(',')}"})
    @DisplayName("a section that compares or cuts an argument is named")
    void comparedArgumentIsNamed(String tags) {
        String tag = tags.substring(tags.lastIndexOf('{'));
        assertNamed(FORM, "a=1&b=" + tags + "x{/}", tag, "works on the encoded text");
        assertNamed(XML, "<a>" + tags + "x{/}</a>", tag, "works on the encoded text");
    }

    @Test
    @DisplayName("an alias of an argument counts as the argument")
    void aliasIsNamed() {
        assertNamed(FORM, "{#for t in q}t={str:upper(t)}&{/for}", "{str:upper(t)}", "encoded text");
        assertNamed(FORM, "{#let t=q}t={t.trim()}{/let}", "{t.trim()}", "encoded text");
    }

    @Test
    @DisplayName("a multipart header line that reads an argument in a way that cannot be followed is named; plain reads are not")
    void unfollowedMultipartHeader() {
        String part = "--XyZ\r\nContent-Disposition: form-data; filename=\"%s\"\r\n\r\n%s\r\n--XyZ--";
        for (String[] quiet : new String[][]{{"{q.name}", "{q.content}"}, {"{str:upper(q)}", "x"}, {"a", "{q.get('content')}"},
                {"{#if q.name}{q.name}{/if}", "x"}}) {
            assertEquals(List.of(), warningsOf(toolCall("multipart/form-data; boundary=XyZ", part.formatted(quiet[0], quiet[1]))), quiet[0]);
        }
        for (String read : List.of("{q.get('name')}", "{str:concat(q.name, 'x')}")) {
            var warnings = warningsOf(toolCall("multipart/form-data; boundary=XyZ", part.formatted(read, "{q.content}")));
            assertEquals(1, warnings.size(), read);
            assertTrue(warnings.getFirst().contains(read), warnings.getFirst());
        }
    }

    @Test
    @DisplayName("an argument in a CDATA section is named; element text, attributes and comments are not")
    void argumentsInCdata() {
        for (String cdata : List.of("<r><![CDATA[{q}]]></r>", "<r><!-- a --><a>{q}</a><![CDATA[x {q} y]]></r>",
                "<r><![CDATA[{#if q}{q}{/if}]]></r>")) {
            var warnings = warningsOf(toolCall(XML, cdata));
            assertEquals(1, warnings.size(), cdata + warnings);
            assertTrue(warnings.getFirst().contains("{q} stands in a CDATA section"), warnings.getFirst());
        }
        assertTrue(warningsOf(toolCall(XML, "<r>{#let v=q}<![CDATA[{v}]]>{/let}</r>")).getFirst().contains("{v} stands in a CDATA section"));
        for (String quiet : List.of("<r>{q}</r>", "<r a=\"{q}\"/>", "<r><![CDATA[fixed]]>{q}</r>", "<r><![CDATA[{properties.x}]]></r>",
                "<r><!-- <![CDATA[ -->{q}</r>")) {
            assertEquals(List.of(), warningsOf(toolCall(XML, quiet)), quiet);
        }
    }

    @Test
    @DisplayName("a computed read of an argument's property inside a with is named; plain reads and other data are not")
    void propertiesInsideWith() {
        for (String body : List.of("v={#with q}{str:upper(name)}{/with}", "v={#with q}{name.trim()}{/with}",
                "v={#with q}{#let n=name}{str:upper(n)}{/let}{/with}",
                "v={#with q}{#with address}{str:upper(city)}{/with}{/with}", "v={#with q}{#for t in tags}{str:upper(t)}{/for}{/with}",
                "v={#with q}{#if name == 'a b'}x{/if}{/with}")) {
            assertEquals(1, warningsOf(toolCall(FORM, body)).size(), body);
        }
        for (String quiet : List.of("v={#with q}{name}{/with}", "v={#with q}{name}{/with}&w={str:upper(other)}",
                "v={#with q}{name}{/}&w={str:upper(other)}",
                "v={#with q}{str:upper(properties.x)}{str:upper('name')}{/with}", "v={#with properties}{str:upper(name)}{/with}",
                "v={#with q}{#let n='a'}{str:upper(n)}{/let}{/with}", "v={#with q}{#if name}{name}{/if}{/with}")) {
            assertEquals(List.of(), warningsOf(toolCall(FORM, quiet)), quiet);
        }
    }

    @Test
    @DisplayName("the item of a forEach counts under the name the run binds it to, the default included")
    void forEachItemIsNamed() {
        for (String name : new String[]{null, " ", "item", " item "}) {
            var call = toolCall(FORM, "a={str:upper(item)}");
            var forEach = new ForEachInstruction();
            forEach.setPathToTargetArray("q");
            forEach.setIterationObjectName(name);
            call.setForEach(forEach);

            assertEquals(1, warningsOf(call).size(), "name: " + name);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"a=b&{q}", "{q}&a=b", "{q}=b", "a=b{#if q}&{q}{/if}"})
    @DisplayName("an argument that stands where a form field's name is expected is named; XML has no such place")
    void argumentAsFieldIsNamed(String body) {
        assertNamed(FORM, body, "{q}", "Write each field as key={name}");
        assertEquals(List.of(), warningsOf(toolCall(XML, "<a>" + body + "</a>")));
    }

    @Test
    @DisplayName("ordinary form and XML bodies log nothing")
    void ordinaryBodiesAreQuiet() {
        for (String body : List.of("q={q}&user={q.name}&key=${vault:q}", "q={json:serialize(q)}", "q={json:serialize(q.name)}",
                "q={#let v=q}{json:serialize(v)}{/let}", "a=1{#if q}&q={q}{/if}", "q={q ?: 'none'}",
                "{#for t in q}&t={t}{/for}", "a={str:upper(memory.current.input)}&q={q}", "a={encoder:base64('q')}", "{properties.base}&q={q}")) {
            assertEquals(List.of(), warningsOf(toolCall(FORM, body)), body);
        }
        assertEquals(List.of(), warningsOf(toolCall(XML, "<a b=\"{q}\">{q.name}{#if q && !x}<c>{q}</c>{/if}</a>")));
    }

    @Test
    @DisplayName("no warning when the call opted out, the body is one variable, or the value is a number")
    void unaffectedCallsAreQuiet() {
        var optedOut = toolCall(FORM, "a=b&{q}&c={str:upper(q)}");
        optedOut.setEscapeToolArguments(false);
        assertEquals(List.of(), warningsOf(optedOut));
        assertEquals(List.of(), warningsOf(toolCall(FORM, "{q}")));
        var number = toolCall(FORM, "a={#if q > 5}x{/if}");
        number.setArgumentSchema(Map.of("type", "object", "properties", Map.of("q", Map.of("type", "integer"))));
        assertEquals(List.of(), warningsOf(number));
    }

    @Test
    @DisplayName("a call without a request, or without a body, is deployed without a warning")
    void callWithoutARequestOrBody() {
        var withoutRequest = toolCall(FORM, "a=b&{q}");
        withoutRequest.setRequest(null);

        assertEquals(List.of(), warningsOf(withoutRequest));
        assertEquals(List.of(), warningsOf(toolCall("text/plain", null)));
    }

    @Test
    @DisplayName("a long body is scanned in time proportional to its length")
    void longBody() {
        for (String part : List.of("{", "{q", "${", "{q ", "q.", "{#if q ", "&{q}", "'")) {
            var call = toolCall(FORM, "a=" + part.repeat(200_000));
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> ApiCallsTask.encodedArgumentReads(call), part);
        }
    }
}
