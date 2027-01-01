/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.guardrails.impl;

import ai.labs.eddi.modules.llm.guardrails.GuardrailAction;
import ai.labs.eddi.modules.llm.guardrails.GuardrailContext;
import ai.labs.eddi.modules.llm.guardrails.GuardrailOutcome;
import ai.labs.eddi.modules.llm.guardrails.GuardrailPhase;
import ai.labs.eddi.modules.llm.guardrails.GuardrailService;
import ai.labs.eddi.modules.llm.guardrails.GuardrailUndecidedException;
import ai.labs.eddi.modules.llm.guardrails.GuardrailVerdict;
import ai.labs.eddi.modules.llm.guardrails.Reprompter;
import ai.labs.eddi.modules.llm.guardrails.SourceText;
import ai.labs.eddi.modules.llm.guardrails.TurnSources;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.GuardrailConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("near-copy guardrail")
class NearCopyGuardrailTest {

    private static final String SOURCE = "The city council voted on Tuesday evening to close the old harbour bridge "
            + "for at least eighteen months while engineers inspect the steel supports.";

    private final NearCopyGuardrail guardrail = new NearCopyGuardrail();

    private static SourceText tool(String text) {
        return new SourceText(SourceText.KIND_TOOLS, "webscraper", text);
    }

    private static GuardrailContext context(TurnSources sources, String... parameters) {
        Map<String, String> p = new HashMap<>();
        for (int i = 0; i < parameters.length; i += 2) {
            p.put(parameters[i], parameters[i + 1]);
        }
        return new GuardrailContext(GuardrailPhase.OUTPUT, "t", "c", "a", p, List.of()).withSources(sources);
    }

    private static TurnSources sources(SourceText... texts) {
        return new TurnSources(List.of(texts), Set.of());
    }

    private GuardrailVerdict check(String text, String source, String... parameters) {
        return guardrail.evaluate(text, context(sources(tool(source)), parameters));
    }

    /** {@code n} distinct words, so nothing repeats by chance. */
    private static String words(String prefix, int n) {
        return IntStream.range(0, n).mapToObj(i -> prefix + i).collect(Collectors.joining(" "));
    }

    @Nested
    @DisplayName("matching")
    class Matching {

        @Test
        @DisplayName("a copied run is found across case, punctuation and whitespace, and the finding carries no text")
        void acrossPunctuationAndCase() {
            var verdict = check("Officials said: THE CITY COUNCIL voted, on Tuesday evening\n to close the old harbour-bridge "
                    + "for at least a while.", SOURCE);

            assertEquals(GuardrailVerdict.Kind.VIOLATION, verdict.kind());
            assertEquals("near_copy:run:16", verdict.reason());
            assertEquals(NearCopyGuardrail.HINT, verdict.repromptHint());
        }

        @Test
        @DisplayName("a run one word short of the limit passes")
        void belowLimit() {
            assertFalse(check("the city council voted on Tuesday evening to close the old", SOURCE).triggered());
            assertTrue(check("the city council voted on Tuesday evening to close the old harbour", SOURCE).triggered());
        }

        @Test
        @DisplayName("German: umlauts, sharp s and composed characters")
        void german() {
            String source = "Die Straße über den Fluss bleibt wegen dringender Prüfungen der Brückenpfeiler "
                    + "bis zum Ende des nächsten Jahres vollständig gesperrt.";
            // decomposed umlaut and "ss" for sharp s
            String copy = "DIE STRASSE u\u0308ber den Fluss bleibt wegen dringender Pru\u0308fungen der Brückenpfeiler bis zum Ende";

            assertEquals("near_copy:run:14", check(copy, source).reason());
        }

        @Test
        @DisplayName("invisible characters do not split a word")
        void formatCharacters() {
            String copy = SOURCE.replace("council", "coun\u00ADcil").replace("harbour", "har\u200Bbour");

            assertTrue(check(copy, SOURCE).triggered());
        }

        @Test
        @DisplayName("scripts without spaces count one word per character instead of one word per sentence")
        void unspacedScripts() {
            String source = "市議会は火曜日の夜に古い港の橋を少なくとも十八か月間閉鎖することを決めました";

            assertTrue(check("報道によると市議会は火曜日の夜に古い港の橋を閉鎖します", source).triggered());
            assertFalse(check("今日は良い天気ですから公園へ散歩に行きたいと思います", source).triggered());
        }

        @Test
        @DisplayName("a run is found only within one source, not across two")
        void sourceBoundaries() {
            var two = sources(tool("alpha beta gamma delta epsilon zeta"), tool("eta theta iota kappa lambda mu"));

            var verdict = guardrail.evaluate("alpha beta gamma delta epsilon zeta eta theta iota kappa lambda mu", context(two));

            assertFalse(verdict.triggered());
        }

        @Test
        @DisplayName("allow-listed words do not let pieces from two sources, or two places of one, add up")
        void piecesAreNotJoined() {
            String text = "alpha UNESCO beta gamma";
            var two = sources(tool("alpha UNESCO beta"), tool("UNESCO beta gamma"));
            String[] allow = {"maxSharedWords", "3", "allow", "UNESCO"};

            assertFalse(guardrail.evaluate(text, context(two, allow)).triggered());
            assertFalse(check(text, "alpha UNESCO beta then later UNESCO beta gamma", allow).triggered());
            assertEquals("near_copy:run:3", check(text, "so alpha UNESCO beta gamma", allow).reason());
        }

        @Test
        @DisplayName("allow-listed words inside a run, however unevenly, do not hide it")
        void unevenAllowedWords() {
            StringBuilder text = new StringBuilder();
            for (int i = 1; i <= 200; i++) {
                text.append("w").append(i).append(" very".repeat(i % 150)).append(' ');
            }

            assertEquals("near_copy:run:200", check(text.toString(), text.toString(), "maxSharedWords", "3", "allow", "very").reason());
            assertFalse(check(text.toString(), SOURCE, "maxSharedWords", "3", "allow", "very").triggered());
        }

        @Test
        @DisplayName("passages copied from different places of a source do not make a longer run")
        void runsNeedContiguousSourcePositions() {
            String[] w = words("w", 20).split(" ");
            String source = passage(w, 0) + " one " + passage(w, 1) + " two " + passage(w, 2);
            String text = String.join(" ", List.of(w).subList(0, 14));

            assertEquals("near_copy:run:12", check(text, source).reason());
            assertFalse(check(text, source, "maxSharedWords", "13").triggered());
        }

        private static String passage(String[] words, int from) {
            return String.join(" ", List.of(words).subList(from, from + 12));
        }

        @Test
        @DisplayName("a run in a later stretch of a source, after words the text does not have, is found")
        void laterStretch() {
            String source = "a b c unheard d e f g";

            assertEquals("near_copy:run:4", check("d e f g", source, "maxSharedWords", "3").reason());
        }

        @Test
        @DisplayName("the run found is the longest stretch the text shares with a source, whatever repeats in either")
        void agreesWithBruteForce() {
            var random = new Random(7);
            String[] alphabet = {"a", "b", "c", "x"};
            for (int round = 0; round < 3000; round++) {
                String[] text = random.ints(3 + random.nextInt(30), 0, 1 + random.nextInt(4)).mapToObj(i -> alphabet[i])
                        .toArray(String[]::new);
                String[] source = random.ints(3 + random.nextInt(40), 0, 1 + random.nextInt(4)).mapToObj(i -> alphabet[i])
                        .toArray(String[]::new);
                int expected = 0;
                for (int i = 0; i < text.length; i++) {
                    for (int j = 0; j < source.length; j++) {
                        int counted = 0;
                        for (int n = 0; i + n < text.length && j + n < source.length && text[i + n].equals(source[j + n]); n++) {
                            counted += "x".equals(text[i + n]) ? 0 : 1;
                            expected = Math.max(expected, counted);
                        }
                    }
                }

                var verdict = check(String.join(" ", text), String.join(" ", source), "maxSharedWords", "3", "allow", "x",
                        "ignoreQuoted", "false");

                String context = String.join(" ", text) + " | " + String.join(" ", source);
                assertEquals(expected >= 3 ? "near_copy:run:" + expected : null, verdict.reason(), context);
            }
        }

        @Test
        @DisplayName("a JSON source is also read value by value, escapes decoded, values kept apart")
        void jsonSource() {
            String words = words("w", 24);
            String escaped = words.replaceAll("(w\\d*[05] )", "$1\\\\n").replace("w7 ", "\\u00777 ");
            String source = "{\"text\": \"" + escaped + "\"}";

            assertEquals("near_copy:run:24", check(words, source).reason());
            // quoted as it is written
            assertTrue(check("{\"text\": \"" + escaped + "\"}", source, "ignoreQuoted", "false").triggered());
            // two values are not one passage, in either reading
            String two = "{\"a\": \"" + words("a", 8) + "\", \"b\": \"" + words("b", 8) + "\"}";
            assertFalse(check(words("a", 8) + " " + words("b", 8), two).triggered());
        }

        @Test
        @DisplayName("the source kinds and excluded tools are honoured")
        void selection() {
            var retrieved = sources(new SourceText(SourceText.KIND_RETRIEVED, "", SOURCE), tool("unrelated words only here"));

            assertTrue(guardrail.evaluate(SOURCE, context(retrieved)).triggered());
            assertFalse(guardrail.evaluate(SOURCE, context(retrieved, "sources", "tools")).triggered());
            assertEquals(NearCopyGuardrail.REASON_NO_SOURCES,
                    guardrail.evaluate(SOURCE, context(sources(tool(SOURCE)), "excludeTools", "other, webscraper")).reason());
        }
    }

    @Nested
    @DisplayName("quotes and allow-list")
    class Exemptions {

        private static final String PASSAGE = "close the old harbour bridge for at least eighteen months while engineers inspect";

        @Test
        @DisplayName("straight, English, German and guillemet quotes exempt a short passage")
        void quoted() {
            for (String[] marks : List.of(new String[]{"\"", "\""}, new String[]{"\u201C", "\u201D"}, new String[]{"\u201E", "\u201C"},
                    new String[]{"\u00BB", "\u00AB"}, new String[]{"\u00AB ", " \u00BB"})) {
                String text = "The mayor announced " + marks[0] + PASSAGE + marks[1] + " in a statement.";

                assertFalse(check(text, SOURCE).triggered(), marks[0] + marks[1]);
                assertTrue(check(text, SOURCE, "ignoreQuoted", "false").triggered(), marks[0] + marks[1]);
            }
        }

        @Test
        @DisplayName("a quotation longer than maxQuotedWords, or one never closed, is counted")
        void longOrUnclosed() {
            assertTrue(check("\"" + PASSAGE + "\"", SOURCE, "maxQuotedWords", "5").triggered());
            assertTrue(check("\"" + PASSAGE, SOURCE).triggered());
        }

        @Test
        @DisplayName("an inch mark does not open a quotation that would exempt the following text")
        void inchMark() {
            assertTrue(check("A 5\" pipe. " + PASSAGE + " \"done\"", SOURCE).triggered());
        }

        @Test
        @DisplayName("text between two quotations is not exempted")
        void betweenQuotes() {
            assertTrue(check("\"yes\" " + PASSAGE + " \"no\"", SOURCE).triggered());
        }

        @Test
        @DisplayName("allow-listed words do not count towards a run, and do not end it either")
        void allowList() {
            String name = "Federal Ministry for Digital and Transport Affairs of the Republic";
            String source = "Yesterday the " + name + " said it would pay.";
            String text = "Yesterday the " + name + " said it would pay.";

            assertTrue(check(text, source).triggered());
            assertFalse(check(text, source, "allow", "something else\n" + name).triggered());
            // Copied words on both sides of an allowed phrase still add up.
            String around = words("a", 7) + " " + name + " " + words("b", 7);
            assertEquals("near_copy:run:14", check(around, around, "allow", name).reason());
        }
    }

    @Nested
    @DisplayName("JSON answers")
    class JsonAnswers {

        private static final String PASSAGE = "close the old harbour bridge for at least eighteen months while engineers inspect";

        @Test
        @DisplayName("copied text in a string value gets the verdict it gets in plain text")
        void stringValue() {
            for (String text : List.of("{\"reply\": \"" + PASSAGE + "\"}",
                    "```json\n{\"items\": [{\"text\": \"" + PASSAGE + "\"}]}\n```",
                    "Here you are: {\"reply\": \"" + PASSAGE + "\"}")) {
                assertEquals(check(PASSAGE, SOURCE).reason(), check(text, SOURCE).reason(), text);
            }
        }

        @Test
        @DisplayName("a quotation inside a string value is still exempt")
        void quotationInsideValue() {
            assertFalse(check("{\"reply\": \"The mayor said \\\"" + PASSAGE + "\\\" today.\"}", SOURCE).triggered());
        }

        @Test
        @DisplayName("escaped characters are decoded before the words are read")
        void escapes() {
            String source = "市議会は火曜日の夜に古い港の橋を少なくとも十八か月間閉鎖することを決めました";
            String escaped = source.chars().mapToObj(c -> String.format("\\u%04x", c)).collect(Collectors.joining());

            assertTrue(check("{\"reply\": \"" + escaped + "\"}", source).triggered());
        }

        @Test
        @DisplayName("text after the JSON, a repeated key and a key itself are still read")
        void nothingIsSkipped() {
            assertTrue(check("{\"a\": 1} " + PASSAGE + " {\"b\": 2}", SOURCE).triggered());
            assertTrue(check("{\"a\": \"" + PASSAGE + "\", \"a\": \"ok\"}", SOURCE, "ignoreQuoted", "false").triggered());
            assertTrue(check("{\"" + PASSAGE + "\": true}", SOURCE).triggered());
        }

        @Test
        @DisplayName("structured tool-call arguments are read value by value too, quotations inside a value exempt")
        void toolCallArguments() {
            var context = new GuardrailContext(GuardrailPhase.TOOL_CALL, "t", "c", "a", Map.of(), List.of())
                    .withSources(sources(tool(SOURCE)));

            assertTrue(guardrail.evaluate("{\"reply\":\"" + PASSAGE + "\"}", context).triggered());
            assertTrue(guardrail.evaluate("[\"" + PASSAGE + "\"]", context).triggered());
            assertFalse(guardrail.evaluate("{\"reply\":\"The mayor said \\\"" + PASSAGE + "\\\" today.\"}", context).triggered());
        }

        @Test
        @DisplayName("the separators between values are not words")
        void emptyValuesAreNoWords() {
            String empty = "[" + String.join(",", Collections.nCopies(20, "\"\"")) + "]";

            var verdict = guardrail.evaluate(empty, context(sources(), "failMode", "closed"));

            assertFalse(verdict.triggered());
            assertNull(verdict.reason());
        }

        @Test
        @DisplayName("a run does not continue from one value into the next")
        void separateValues() {
            String text = "{\"a\": \"the city council voted on Tuesday\", \"b\": \"evening to close the old harbour bridge\"}";

            assertFalse(check(text, SOURCE).triggered());
        }
    }

    @Nested
    @DisplayName("overlap")
    class Overlap {

        @Test
        @DisplayName("many short copied pieces are found by maxOverlapPercent only")
        void overlap() {
            String source = words("s", 200);
            // 8-word pieces of the source with own words between: no run of 12.
            String text = IntStream.range(0, 8)
                    .mapToObj(i -> IntStream.range(i * 20, i * 20 + 8).mapToObj(j -> "s" + j).collect(Collectors.joining(" ")) + " "
                            + words("own" + i + "x", 3))
                    .collect(Collectors.joining(" "));

            assertFalse(check(text, source).triggered());
            var verdict = check(text, source, "maxOverlapPercent", "15");
            assertTrue(verdict.triggered());
            assertTrue(verdict.reason().startsWith(NearCopyGuardrail.REASON_OVERLAP), verdict.reason());
        }

        @Test
        @DisplayName("the limit is compared before the percentage is rounded down")
        void fraction() {
            // 7 of 44 five-word sequences: 15.9 %, and no run of 12 words.
            assertEquals("near_copy:overlap:15", check(words("w", 48), words("w", 11), "maxOverlapPercent", "15").reason());
            assertFalse(check(words("w", 48), words("w", 11), "maxOverlapPercent", "16").triggered());
        }

        @Test
        @DisplayName("a short text is not flagged by overlap")
        void shortText() {
            assertFalse(check("close the old harbour bridge for at least", SOURCE, "maxOverlapPercent", "10").triggered());
        }
    }

    @Nested
    @DisplayName("what cannot be checked")
    class Undecided {

        @Test
        @DisplayName("no source text passes with a recorded note; failMode closed makes it could-not-decide")
        void noSources() {
            var verdict = guardrail.evaluate(SOURCE, context(TurnSources.EMPTY));

            assertFalse(verdict.triggered());
            assertEquals(NearCopyGuardrail.REASON_NO_SOURCES, verdict.reason());
            var closed = context(TurnSources.EMPTY, "failMode", "closed");
            var e = assertThrows(GuardrailUndecidedException.class, () -> guardrail.evaluate(SOURCE, closed));
            assertEquals(NearCopyGuardrail.REASON_NO_SOURCES, e.reason());
        }

        @Test
        @DisplayName("a text too short to be a finding records nothing")
        void tooShort() {
            assertNull(guardrail.evaluate("Done.", context(TurnSources.EMPTY)).reason());
        }

        @Test
        @DisplayName("cut sources with nothing found are not a clean pass; a finding in what was read stands")
        void cutSources() {
            var cut = new TurnSources(List.of(tool(SOURCE)), Set.of(SourceText.KIND_TOOLS));

            assertTrue(guardrail.evaluate(SOURCE, context(cut)).triggered());
            var e = assertThrows(GuardrailUndecidedException.class, () -> guardrail.evaluate(words("x", 30), context(cut)));
            assertEquals(NearCopyGuardrail.REASON_SOURCES_TOO_LARGE, e.reason());
        }

        @Test
        @DisplayName("an oversized text is not a clean pass")
        void hugeText() {
            String huge = words("y", 40_000);
            assertTrue(huge.length() > NearCopyGuardrail.MAX_TEXT_CHARS);

            var e = assertThrows(GuardrailUndecidedException.class, () -> check(huge, SOURCE));
            assertEquals(NearCopyGuardrail.REASON_TEXT_TOO_LARGE, e.reason());
            assertTrue(check(SOURCE + " " + huge, SOURCE).triggered());
        }

        @Test
        @DisplayName("large repetitive inputs finish quickly")
        void repetitive() {
            String same = "word ".repeat(30_000);

            long start = System.nanoTime();
            assertTrue(check(same, same.repeat(5)).triggered());
            assertTrue((System.nanoTime() - start) / 1_000_000 < 10_000);
        }
    }

    @Nested
    @DisplayName("configuration")
    class Configuration {

        @Test
        @DisplayName("parameters are checked")
        void validate() {
            assertNull(guardrail.validate(null));
            assertNull(guardrail.validate(Map.of("maxSharedWords", "8", "maxOverlapPercent", "15", "ignoreQuoted", "false",
                    "maxQuotedWords", "20", "sources", "retrieved, tools", "allow", "a b\nc", "excludeTools", "x")));
            for (Map<String, String> bad : List.of(Map.of("maxSharedWords", "2"), Map.of("maxSharedWords", "many"),
                    Map.of("maxOverlapPercent", "0"), Map.of("maxQuotedWords", "0"), Map.of("ignoreQuoted", "yes"),
                    Map.of("sources", "web"))) {
                assertNotNull(guardrail.validate(bad), bad.toString());
            }
        }

        @Test
        @DisplayName("redact is refused at deploy time, in every list")
        void redactRefused() {
            var service = new GuardrailService(List.of(guardrail), new SimpleMeterRegistry());
            for (String list : List.of(GuardrailService.LIST_OUTPUT, "toolCallGuardrails")) {
                var problems = service.validate(list, List.of(config("redact")));

                assertEquals(1, problems.size(), list);
                assertTrue(problems.get(0).contains("cannot redact"), problems.get(0));
                assertTrue(service.validate(list, List.of(config("require_approval"))).isEmpty());
                assertTrue(service.validate(list, List.of(config("reprompt"))).isEmpty());
            }
            assertFalse(service.unknownTypeProblems(GuardrailService.LIST_INPUT, List.of(config("block"))).isEmpty());
        }
    }

    private static GuardrailConfig config(String action, String... parameters) {
        var config = new GuardrailConfig();
        config.setType(NearCopyGuardrail.TYPE);
        config.setAction(action);
        Map<String, String> p = new HashMap<>();
        for (int i = 0; i < parameters.length; i += 2) {
            p.put(parameters[i], parameters[i + 1]);
        }
        config.setParameters(p);
        return config;
    }

    @Nested
    @DisplayName("through the guardrail service")
    class ThroughService {

        private final GuardrailService service = new GuardrailService(List.of(guardrail), new SimpleMeterRegistry());
        private final List<GuardrailOutcome> outcomes = new ArrayList<>();

        private GuardrailContext turn(TurnSources turnSources) {
            return new GuardrailContext(null, "t", "c", "a", null, List.of()).withSources(turnSources);
        }

        @Test
        @DisplayName("a reprompt sends the fixed instruction and accepts the rewritten answer")
        void reprompt() throws Exception {
            List<String> sent = new ArrayList<>();

            var result = service.runOutput(List.of(config("reprompt")), SOURCE, (previous, corrective) -> {
                sent.add(corrective);
                return new Reprompter.Attempt("Engineers will inspect it.", Map.of(), 0.0);
            }, turn(sources(tool(SOURCE))), outcomes::add);

            assertEquals("Engineers will inspect it.", result.text());
            assertEquals(List.of(NearCopyGuardrail.HINT), sent);
            assertEquals(GuardrailAction.REPROMPT, outcomes.get(0).action());
        }

        @Test
        @DisplayName("deliver-best delivers the attempt with the shortest copied run")
        void deliverBest() throws Exception {
            var config = config("reprompt");
            config.setMaxRetries(2);
            config.setOnExhausted("deliver-best");
            String[] all = SOURCE.split(" ");
            String shorter = String.join(" ", List.of(all).subList(0, 13));
            var answers = new ArrayDeque<>(List.of(shorter, SOURCE));

            var result = service.runOutput(List.of(config), SOURCE,
                    (previous, corrective) -> new Reprompter.Attempt(answers.poll(), Map.of(), 0.0),
                    turn(sources(tool(SOURCE))), outcomes::add);

            assertEquals(shorter, result.text());
            assertFalse(result.isBlocked());
        }

        @Test
        @DisplayName("a turn without sources delivers the answer and records why")
        void noSourcesRecorded() throws Exception {
            var result = service.runOutput(List.of(config("block")), SOURCE, null, turn(TurnSources.EMPTY), outcomes::add);

            assertEquals(SOURCE, result.text());
            assertEquals(1, outcomes.size());
            assertEquals(GuardrailAction.WARN, outcomes.get(0).action());
            assertEquals(NearCopyGuardrail.REASON_NO_SOURCES, outcomes.get(0).reason());
        }
    }
}
