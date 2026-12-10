/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.datastore.serialization.JsonSerialization;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("StreamTextFieldExtractor — one top-level string field, decoded while the reply streams")
class StreamTextFieldExtractorTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Replies whose parsed "answer" field is the expected stream. */
    private static final List<String> JSON_REPLIES = List.of(
            "{\"answer\": \"Hello, world!\"}",
            "{\"answer\":\"say \\\"hi\\\" \\\\ back\\/forth\\b\\f\\n\\r\\t end\"}",
            "{\"answer\": \"caf\\u00e9 \\u20AC \\ud83d\\ude00 done\"}",
            "{\"answer\": \"raw emoji 😀 and ü\"}",
            "{\"analysis\": {\"answer\": \"nested, not me\", \"x\": [1, {\"answer\": \"deep\"}]}, \"answer\": \"the real one\"}",
            "{\"note\": \"the text \\\"answer\\\": \\\"fake\\\" is inside a string\", \"answer\": \"real\"}",
            "{\"n\": 12.5e3, \"ok\": true, \"none\": null, \"list\": [\"a\", \"b\"], \"answer\": \"after scalars\", \"quickReplies\": [\"x\"]}",
            "{\n  \"answer\" :\n  \"spaced out\"\n}",
            "{\"answer\": \"\"}",
            "{\"answer\": \"first\", \"answer2\": \"no\"}",
            "{\"answers\": \"no\", \"answer\": \"yes\"}");

    private static String parsedAnswer(String json) throws Exception {
        Map<?, ?> map = MAPPER.readValue(json, Map.class);
        return (String) map.get("answer");
    }

    private static String feedAll(StreamTextFieldExtractor extractor, List<String> chunks) {
        StringBuilder out = new StringBuilder();
        for (String chunk : chunks) {
            String piece = extractor.feed(chunk);
            if (!piece.isEmpty()) {
                // a returned piece never ends on half a surrogate pair
                assertFalse(Character.isHighSurrogate(piece.charAt(piece.length() - 1)), "piece ends on a high surrogate: " + piece);
                assertFalse(Character.isLowSurrogate(piece.charAt(0)), "piece starts on a low surrogate: " + piece);
            }
            out.append(piece);
        }
        return out.toString();
    }

    private static String extract(List<String> chunks) {
        return feedAll(new StreamTextFieldExtractor("answer", false), chunks);
    }

    @Nested
    @DisplayName("every chunking gives the parsed value")
    class Chunking {

        @Test
        @DisplayName("split at every possible single boundary")
        void everyTwoWaySplit() throws Exception {
            for (String reply : JSON_REPLIES) {
                String expected = parsedAnswer(reply);
                for (int i = 0; i <= reply.length(); i++) {
                    assertEquals(expected, extract(List.of(reply.substring(0, i), reply.substring(i))), reply + " split at " + i);
                }
            }
        }

        @Test
        @DisplayName("split at every pair of boundaries")
        void everyThreeWaySplit() throws Exception {
            for (String reply : JSON_REPLIES) {
                String expected = parsedAnswer(reply);
                for (int i = 0; i <= reply.length(); i++) {
                    for (int j = i; j <= reply.length(); j++) {
                        var chunks = List.of(reply.substring(0, i), reply.substring(i, j), reply.substring(j));
                        assertEquals(expected, extract(chunks), reply + " split at " + i + "/" + j);
                    }
                }
            }
        }

        @Test
        @DisplayName("one character at a time, and random chunk sizes")
        void characterByCharacterAndRandom() throws Exception {
            Random random = new Random(42);
            for (String reply : JSON_REPLIES) {
                String expected = parsedAnswer(reply);
                List<String> single = new ArrayList<>();
                for (char c : reply.toCharArray()) {
                    single.add(String.valueOf(c));
                }
                assertEquals(expected, extract(single), reply);
                for (int round = 0; round < 50; round++) {
                    List<String> chunks = new ArrayList<>();
                    int at = 0;
                    while (at < reply.length()) {
                        int len = 1 + random.nextInt(6);
                        chunks.add(reply.substring(at, Math.min(reply.length(), at + len)));
                        at += len;
                    }
                    assertEquals(expected, extract(chunks), reply);
                }
            }
        }
    }

    @Nested
    @DisplayName("what precedes the object")
    class Preamble {

        @ParameterizedTest
        @ValueSource(strings = {"  \n {\"answer\": \"x y\"}", "```json\n{\"answer\": \"x y\"}\n```",
                "Sure! Here it is: {\"answer\": \"x y\"} Hope it helps.",
                "```\n{\"answer\": \"x y\"}```"})
        @DisplayName("whitespace, a fence and prose are skipped")
        void skipped(String reply) {
            for (int i = 0; i <= reply.length(); i++) {
                assertEquals("x y", extract(List.of(reply.substring(0, i), reply.substring(i))));
            }
        }

        @Test
        @DisplayName("in pass mode, prose before the JSON is returned, the JSON only as its field")
        void passMode() {
            var extractor = new StreamTextFieldExtractor("answer", true);
            assertEquals("Let me check. ", feedAll(extractor, List.of("Let me ", "check. ")));
            assertEquals("ok", feedAll(extractor, List.of("{\"answer\":", " \"ok\"}")));
        }

        @Test
        @DisplayName("in pass mode, a fence switches to JSON and its backticks are not shown")
        void passModeFence() {
            var extractor = new StreamTextFieldExtractor("answer", true);
            assertEquals("Result: v", feedAll(extractor, List.of("Result: `", "``json\n{\"answer\":\"v\"}```")));
            var other = new StreamTextFieldExtractor("answer", true);
            assertEquals("use `code` here", feedAll(other, List.of("use `co", "de` here")));
        }

        @Test
        @DisplayName("in pass mode, a reply that starts with the object shows only the field")
        void passModeJsonFirst() {
            var extractor = new StreamTextFieldExtractor("answer", true);
            assertEquals("only this", feedAll(extractor, List.of("\n{\"a\": 1, \"answer\": \"only this\"}")));
        }
    }

    @Nested
    @DisplayName("nothing to show")
    class Nothing {

        @ParameterizedTest
        @ValueSource(strings = {"{\"answer\": null}", "{\"answer\": 42, \"other\": \"x\"}", "{\"answer\": {\"text\": \"nested\"}}",
                "{\"answer\": [\"a\"]}", "{\"other\": \"answer\"}", "{\"x\": {\"answer\": \"deep\"}}", "plain prose, no JSON", "",
                "\"{\\\"answer\\\": \\\"double-escaped\\\"}\""})
        @DisplayName("a non-string value, a missing or nested key, prose")
        void emitsNothing(String reply) {
            var extractor = new StreamTextFieldExtractor("answer", false);
            assertEquals("", feedAll(extractor, List.of(reply)));
            assertFalse(extractor.emittedFieldText());
        }

        @Test
        @DisplayName("found, but not a string: done without text")
        void nonStringIsDone() {
            var extractor = new StreamTextFieldExtractor("answer", false);
            extractor.feed("{\"answer\": null, \"answer\": \"later\"}");
            assertTrue(extractor.found());
            assertTrue(extractor.done());
        }

        @Test
        @DisplayName("after the closing quote nothing more is returned")
        void stopsAtClosingQuote() {
            var extractor = new StreamTextFieldExtractor("answer", false);
            assertEquals("a", extractor.feed("{\"answer\": \"a\""));
            assertTrue(extractor.done());
            assertEquals("", extractor.feed(", \"answer\": \"b\"}"));
            assertTrue(extractor.emittedFieldText());
        }

        @Test
        @DisplayName("a truncated reply shows what arrived")
        void truncated() {
            var extractor = new StreamTextFieldExtractor("answer", false);
            assertEquals("partial te", extractor.feed("{\"answer\": \"partial te"));
            assertFalse(extractor.done());
        }

        @Test
        @DisplayName("a lone escape split at the end of the stream is held, not shown raw")
        void escapeAtEnd() {
            var extractor = new StreamTextFieldExtractor("answer", false);
            assertEquals("a", extractor.feed("{\"answer\": \"a\\"));
            assertEquals("", extractor.feed("u00"));
            assertEquals("é", extractor.feed("e9"));
        }
    }

    @Nested
    @DisplayName("review round 1")
    class ReviewRound1 {

        @Test
        @DisplayName("an object without the field does not end the scan: a later object is searched")
        void laterObject() {
            for (String reply : List.of("{\"x\":1} {\"answer\":\"hi\"}", "{\"x\": {\"y\": [1, \"}\"]}}\n\n{\"answer\": \"hi\"}")) {
                for (int i = 0; i <= reply.length(); i++) {
                    assertEquals("hi", extract(List.of(reply.substring(0, i), reply.substring(i))), reply + " split at " + i);
                }
            }
        }

        @Test
        @DisplayName("pass mode: braces in commentary are shown once they close, and the JSON after them still streams its field")
        void passModeBracesInProse() {
            String reply = "I'll check {the order} now. {\"answer\": \"Shipped\"}";
            for (int i = 0; i <= reply.length(); i++) {
                var extractor = new StreamTextFieldExtractor("answer", true);
                assertEquals("I'll check {the order} now. Shipped", feedAll(extractor, List.of(reply.substring(0, i), reply.substring(i))),
                        "split at " + i);
            }
        }

        @Test
        @DisplayName("pass mode: a JSON object without the field is never shown raw")
        void passModeObjectWithoutField() {
            var extractor = new StreamTextFieldExtractor("answer", true);
            assertEquals("Note: ", feedAll(extractor, List.of("Note: {\"x\": 1}")));
        }

        @Test
        @DisplayName("a high surrogate followed by the closing quote is dropped, not sent alone")
        void loneHighSurrogateAtClose() {
            var extractor = new StreamTextFieldExtractor("answer", false);
            assertEquals("a", extractor.feed("{\"answer\": \"a\\ud83d"));
            assertEquals("", extractor.feed("\"}"));
            assertTrue(extractor.done());
        }

        @Test
        @DisplayName("a high surrogate followed by something other than its partner is dropped")
        void loneHighSurrogateMidValue() {
            var extractor = new StreamTextFieldExtractor("answer", false);
            assertEquals("ab", feedAll(extractor, List.of("{\"answer\": \"a\\ud83d", "b\"}")));
        }
    }

    @Nested
    @DisplayName("review round 2")
    class ReviewRound2 {

        @Test
        @DisplayName("pass mode: whitespace after an object without the field is shown only in front of prose")
        void whitespaceAfterClosedObject() {
            assertEquals("", feedAll(new StreamTextFieldExtractor("answer", true), List.of("{\"x\":1}", "\n")));
            assertEquals("", feedAll(new StreamTextFieldExtractor("answer", true), List.of("{\"x\":1}\n```")));
            assertEquals("\nok", feedAll(new StreamTextFieldExtractor("answer", true), List.of("{\"x\":1}\n", "ok")));
            assertEquals("hi", feedAll(new StreamTextFieldExtractor("answer", true), List.of("{\"x\":1}\n \n{\"answer\":\"hi\"}")));
        }
    }

    @Nested
    @DisplayName("CodeRabbit review")
    class CodeRabbitReview {

        @Test
        @DisplayName("a key is compared by its decoded name: unicode escapes in keys, also split across chunks")
        void escapedKey() throws Exception {
            String reply = "{\"\\u0061nswer\": \"decoded\", \"u0061nswer\": \"literal\"}";
            assertEquals("decoded", parsedAnswer(reply));
            for (int i = 0; i <= reply.length(); i++) {
                assertEquals("decoded", extract(List.of(reply.substring(0, i), reply.substring(i))), "split at " + i);
            }
            assertEquals("literal", feedAll(new StreamTextFieldExtractor("u0061nswer", false), List.of(reply)));
            assertEquals("tab", feedAll(new StreamTextFieldExtractor("a\tb", false), List.of("{\"a\\tb\": \"tab\"}")));
        }

        @Test
        @DisplayName("prose returned in pass mode is not field text: a non-string field after it emitted nothing")
        void proseIsNotFieldText() {
            var extractor = new StreamTextFieldExtractor("answer", true);
            assertEquals("Thinking. ", extractor.feed("Thinking. {\"answer\":null}"));
            assertTrue(extractor.found());
            assertFalse(extractor.emittedFieldText());
            var streamed = new StreamTextFieldExtractor("answer", true);
            assertEquals("Thinking. hi", streamed.feed("Thinking. {\"answer\":\"hi\"}"));
            assertTrue(streamed.emittedFieldText());
        }
    }

    @Nested
    @DisplayName("a root array")
    class RootArray {

        @Test
        @DisplayName("a field the parser never selects — inside an array, or after a mismatched bracket — is never returned, whatever the split, in either mode")
        void nestedFieldNotStreamed() {
            for (String reply : List.of("[{\"answer\": \"nested\"}]", "  \n[{\"answer\": \"nested\"}]",
                    "```json\n[{\"answer\": \"nested\"}]\n```", "```\n[ {\"answer\": \"nested\"} ]```", "Here: [{\"answer\": \"nested\"}]",
                    "Here:\n[\n  {\"answer\": \"nested\"}\n]",
                    "{\"x\": 1} [{\"answer\": \"nested\"}]", "Here: [1, {\"answer\": \"nested\"}]", "[\"a]\", {\"answer\": \"nested\"}]",
                    "[[1], {\"answer\": \"nested\"}]", "[unclosed {\"answer\": \"nested\"}", "Here: [1, } {\"answer\": \"nested\"}]",
                    "[1} {\"answer\": \"nested\"}",
                    "{\"a\": [1}, \"answer\": \"nested\"}", "{\"a\": 1] , \"answer\": \"nested\"}", "{\"a\": {\"b\": 1]}, \"answer\": \"nested\"}",
                    "{\"answer\" ] : \"nested\"}", "{\"answer\" x : \"nested\"}", "{\"a\": \"x\" y, \"answer\": \"nested\"}",
                    "{\"a\": , \"answer\": \"nested\"}", "{x \"answer\": \"nested\"}")) {
                // the parser selects no "answer" from it either
                Object parsed = new ModelOutputParser(new JsonSerialization(MAPPER)).parse(reply, true).value();
                assertFalse(parsed instanceof Map<?, ?> map && map.containsKey("answer"), reply + " parsed to " + parsed);
                for (boolean pass : new boolean[]{false, true}) {
                    for (int i = 0; i <= reply.length(); i++) {
                        var extractor = new StreamTextFieldExtractor("answer", pass);
                        String shown = feedAll(extractor, List.of(reply.substring(0, i), reply.substring(i)));
                        // pass mode may show the prose before the array, never the nested field
                        assertFalse(shown.contains("nested"), reply + " pass=" + pass + " split at " + i + ": " + shown);
                        if (!pass) {
                            assertEquals("", shown, reply + " split at " + i);
                        }
                        assertFalse(extractor.emittedFieldText());
                    }
                }
            }
        }

        @Test
        @DisplayName("a root object, also after prose or a fence, still streams; a bracket in prose does not stop it")
        void objectsStillStream() {
            assertEquals("hi", extract(List.of("```json\n{\"answer\": \"hi\"}\n```")));
            assertEquals("hi", extract(List.of("Here [1] is it: {\"answer\": \"hi\"}")));
            assertEquals("hi", extract(List.of("{\"list\": [1, 2], \"answer\": \"hi\"}")));
            assertEquals("Note [x]: hi", feedAll(new StreamTextFieldExtractor("answer", true), List.of("Note [x]: {\"answer\": \"hi\"}")));
            // the parser skips a top-level array and takes the object after it
            assertEquals("hi", extract(List.of("[1] {\"answer\": \"hi\"}")));
            assertEquals("[note] hi", feedAll(new StreamTextFieldExtractor("answer", true), List.of("[note", "] {\"answer\": \"hi\"}")));
            // inside a fence an array is JSON, never commentary: in pass mode too
            // an object that cannot parse is skipped as a whole, as the parser does
            assertEquals("hi", extract(List.of("{\"answer\" x : \"nested\"} {\"answer\": \"hi\"}")));
            assertEquals("I'll check {the order} now. hi",
                    feedAll(new StreamTextFieldExtractor("answer", true), List.of("I'll check {the order} now. {\"answer\": \"hi\"}")));
            // a missing value or a bad scalar makes the object invalid, so a later one
            // streams
            assertEquals("ok", extract(List.of("{\"answer\":,} {\"answer\":\"ok\"}")));
            assertEquals("hi", extract(List.of("{\"x\":true false,\"answer\":\"discard\"} {\"answer\":\"hi\"}")));
            assertEquals("hi", extract(List.of("{\"x\": true, \"y\": -1.5e3 , \"z\": null,\"answer\": \"hi\"}")));
            // a scalar of any length is checked in full, as the parser does
            assertEquals("hi", extract(List.of("{\"x\":" + "x".repeat(65) + ",\"answer\":\"discard\"} {\"answer\":\"hi\"}")));
            assertEquals("hi", extract(List.of("{\"x\":" + "1".repeat(100) + "x,\"answer\":\"discard\"} {\"answer\":\"hi\"}")));
            assertEquals("hi", extract(List.of("{\"x\":" + "1".repeat(100) + ".5e-7,\"answer\":\"hi\"}")));
            for (String bad : List.of("01", "1.", "-", "1e", "1e+", ".5", "+1", "truex", "nul")) {
                assertEquals("hi", extract(List.of("{\"x\":" + bad + ",\"answer\":\"discard\"} {\"answer\":\"hi\"}")), bad);
                Object parsed = new ModelOutputParser(new JsonSerialization(MAPPER))
                        .parse("{\"x\":" + bad + ",\"answer\":\"discard\"} {\"answer\":\"hi\"}", true)
                        .value();
                assertEquals(Map.of("answer", "hi"), parsed, bad);
            }
            assertEquals("", extract(List.of("{\"answer\": null} {\"answer\": \"later\"}")));
            // an escape JSON does not have ends what is shown
            assertEquals("a", extract(List.of("{\"answer\": \"a\\eb\"}")));
            assertEquals("a", extract(List.of("{\"answer\": \"a\\u00zzb\"}")));
            assertEquals("it's", extract(List.of("{\"answer\": \"it\\'s\"}")));
            // an object inside a fence, valid or skipped, returns to the fence, not to
            // prose
            for (String fenced : List.of("```json\n[1]\n{\"answer\": \"hi\"}\n```", "```json\n{\"x\": 1}\n[1]\n{\"answer\": \"hi\"}\n```",
                    "```json\n{\"answer\" x : \"discard\"}\n[1]\n{\"answer\": \"hi\"}\n```")) {
                for (int i = 0; i <= fenced.length(); i++) {
                    assertEquals("hi", feedAll(new StreamTextFieldExtractor("answer", true), List.of(fenced.substring(0, i), fenced.substring(i))),
                            fenced + " split at " + i);
                }
            }
        }

        @Test
        @DisplayName("any stray character anywhere: what is shown is the field the parser takes, or a part of the raw reply it keeps")
        void strayCharacters() {
            var parser = new ModelOutputParser(new JsonSerialization(MAPPER));
            List<String> bases = List.of("{\"a\": \"x\", \"answer\": \"nested\"}", "{\"a\": [1, {\"b\": 2}], \"answer\": \"nested\"}",
                    "{\"a\": 1, \"answer\": \"nested\"}", "Here: {\"answer\": \"nested\"}", "[1] {\"answer\": \"nested\"}",
                    "```json\n{\"answer\": \"nested\"}\n```", "{\"answer\": \"nested\", \"b\": 2}",
                    "{\"a\": true, \"answer\": \"nested\"}");
            for (String base : bases) {
                for (int at = 0; at <= base.length(); at++) {
                    for (char stray : "]}[{:,x\"\\`".toCharArray()) {
                        for (String after : List.of("", "]", "}", "{", "[")) {
                            String reply = base.substring(0, at) + stray + after + base.substring(at);
                            Object parsed = parser.parse(reply, true).value();
                            for (boolean pass : new boolean[]{false, true}) {
                                var extractor = new StreamTextFieldExtractor("answer", pass);
                                String shown = extractor.feed(reply);
                                String field = extractor.fieldText();
                                if (parsed instanceof String raw) {
                                    // kept raw, and so is the preview (LiveAnswerStream.emitFieldOf): it is
                                    // part of the reply, decoded
                                    // escapes aside: an unterminated value is shown decoded
                                    assertTrue(raw.replace("\\", "").contains(field.replace("\\", "")), reply + " pass=" + pass + " showed " + field);
                                } else if (parsed instanceof Map<?, ?> map && map.get("answer") instanceof String answer) {
                                    // the parser took a field: a different preview would be retracted, but none
                                    // is shown
                                    assertTrue(field.isEmpty() || field.equals(answer),
                                            reply + " pass=" + pass + " showed " + field + ", parsed " + answer);
                                } else if (parsed instanceof Map<?, ?>) {
                                    // the parser took an object without the field: nothing may show, unless
                                    // the reply holds the key itself in an object the parser rejected (a
                                    // trailing comma after it), whose preview emitFieldOf withdraws
                                    assertTrue(field.isEmpty() || reply.contains("\"answer\""),
                                            reply + " pass=" + pass + " showed " + field + ", parsed " + parsed);
                                }
                                int split = reply.length() / 2;
                                assertEquals(shown,
                                        feedAll(new StreamTextFieldExtractor("answer", pass),
                                                List.of(reply.substring(0, split), reply.substring(split))),
                                        reply + " pass=" + pass);
                            }
                        }
                    }
                }
            }
        }
    }
}
