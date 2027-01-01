/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.sanitize;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.LongAdder;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The anchor pre-scan of {@link SecretRedactionFilter#redact}: when no anchor
 * occurs the input is returned as it is, and for EVERY input the result must be
 * what the full pipeline ({@link SecretRedactionFilter#redactFull}) returns — a
 * miss publishes a secret into the audit ledger and the logs.
 */
class SecretRedactionFilterFastPathTest {

    // Characters that fold to ASCII letters under Unicode case rules, built from
    // numeric constants because the formatter would decode a \\u escape.
    private static final String DOTLESS_I = String.valueOf((char) 0x0131);
    private static final String DOTTED_CAPITAL_I = String.valueOf((char) 0x0130);
    private static final String KELVIN = String.valueOf((char) 0x212A);
    private static final String LONG_S = String.valueOf((char) 0x017F);

    /**
     * The anchors and one positive example each, written here independently of the
     * production table so that removing an anchor there fails a case here. Each
     * example contains its own anchor and no other (checked below), so the only way
     * the gate can open for it is through that anchor.
     */
    private static Map<String, String> anchorExamples() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("authorization", "Authorization=digest " + "q".repeat(12));
        m.put("token", "token=" + "q".repeat(12));
        m.put("secret", "{\"secret\":\"" + "q".repeat(12) + "\"}");
        m.put("password", "password: " + "q".repeat(12));
        m.put("apikey", "apikey=" + "q".repeat(12));
        m.put("api_key", "?api_key=" + "q".repeat(12));
        m.put("api-key", "api-key: " + "q".repeat(12));
        m.put("bearer", "Bearer " + "q".repeat(24));
        m.put("basic", "Basic " + Base64.getEncoder().encodeToString("user:pw".getBytes(StandardCharsets.UTF_8)));
        m.put("cookie", "Cookie: sid=" + "q".repeat(8));
        m.put("subscription-key", "Subscription-Key: " + "q".repeat(12));
        m.put("mongodb", "mongodb://u:" + "q".repeat(8) + "@host/db");
        m.put("postgres", "postgresql://u:" + "q".repeat(8) + "@host/db");
        m.put("mysql", "mysql://u:" + "q".repeat(8) + "@host/db");
        m.put("redis", "rediss://u:" + "q".repeat(8) + "@host/0");
        m.put("amqp", "amqp://u:" + "q".repeat(8) + "@host/vh");
        m.put("sk-", "sk-" + "q".repeat(24));
        m.put("AIza", "AIza" + "q".repeat(36));
        m.put("xai-", "xai-" + "q".repeat(24));
        m.put("gsk_", "gsk_" + "q".repeat(24));
        m.put("ghp_", "ghp_" + "q".repeat(32));
        m.put("gho_", "gho_" + "q".repeat(32));
        m.put("ghu_", "ghu_" + "q".repeat(32));
        m.put("ghs_", "ghs_" + "q".repeat(32));
        m.put("ghr_", "ghr_" + "q".repeat(32));
        m.put("github_pat_", "github_pat_" + "q".repeat(24));
        m.put("xox", "xoxb-" + "q".repeat(12));
        m.put("AKIA", "AKIA" + "Q".repeat(16));
        m.put("ASIA", "ASIA" + "Q".repeat(16));
        m.put("eyJ", "eyJ" + "q".repeat(10) + ".eyJ" + "w".repeat(10) + ".fixturesig");
        return m;
    }

    private static final Set<String> CASE_INSENSITIVE = Set.of("authorization", "token", "secret", "password", "apikey", "api_key",
            "api-key", "bearer", "basic", "cookie", "subscription-key", "mongodb", "postgres", "mysql", "redis", "amqp");

    /** Prose with none of the anchors in it, case-insensitively. */
    private static final String FILLER = "The quick brown fox jumps over the lazy dog while a user writes a long note about lunch "
            + "plans, weather, travel and the price of coffee in three cities; nothing here is a credential. ";

    static Stream<Arguments> anchors() {
        return anchorExamples().entrySet().stream().map(e -> Arguments.of(e.getKey(), e.getValue()));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("anchors")
    @DisplayName("each anchor alone opens the gate, and the redaction then matches the full pipeline")
    void eachAnchorOpensTheGate(String anchor, String example) {
        for (String other : anchorExamples().keySet()) {
            if (!other.equals(anchor)) {
                assertFalse(containsLiteral(example, other), () -> "example for " + anchor + " also contains " + other);
            }
        }
        assertFalse(containsAnyTestAnchor(FILLER));

        String embedded = FILLER + example + " " + FILLER;
        assertTrue(SecretRedactionFilter.containsAnchor(embedded), anchor);
        String redacted = SecretRedactionFilter.redact(embedded);
        assertNotEquals(embedded, redacted, () -> "nothing was redacted for " + anchor);
        assertEquals(SecretRedactionFilter.redactFull(embedded), redacted);

        if (CASE_INSENSITIVE.contains(anchor)) {
            String upper = FILLER + example.toUpperCase(Locale.ROOT) + " " + FILLER;
            assertEquals(SecretRedactionFilter.redactFull(upper), SecretRedactionFilter.redact(upper));
            assertTrue(SecretRedactionFilter.containsAnchor(upper), anchor + " upper-case");
        }
    }

    @Test
    @DisplayName("the literal lexer ends a text block after an even run of backslashes")
    void lexerTextBlockEndingInEscapedBackslash() {
        String source = "String a = QQQ\n  one\\\\QQQ;\nString b = \"two\";\n".replace("QQQ", "\"\"\"");
        List<String> literals = literalsOf(source);
        assertTrue(literals.contains("one\\"), literals.toString());
        assertTrue(literals.contains("two"), "the literal after the block is not swallowed: " + literals);
    }

    @Test
    @DisplayName("no anchor: the identical instance comes back, from redact and redactCredentialShapes")
    void noAnchorReturnsSameInstance() {
        String text = FILLER.repeat(30) + " 1234567890 " + "x".repeat(64) + " http://example.com/a?b=c " + DOTLESS_I + KELVIN;
        assertFalse(SecretRedactionFilter.containsAnchor(text));
        assertSame(text, SecretRedactionFilter.redact(text));
        assertSame(text, SecretRedactionFilter.redactCredentialShapes(text));
    }

    @Test
    @DisplayName("(?i) in these patterns folds ASCII only: Unicode look-alikes match nothing")
    void caseInsensitivePatternsFoldAsciiOnly() {
        assertFalse(Pattern.compile("(?i)token").matcher("to" + KELVIN + "en").find());
        assertFalse(Pattern.compile("(?i)basic").matcher("bas" + DOTLESS_I + "c").find());
        assertFalse(Pattern.compile("(?i)basic").matcher("BAS" + DOTTED_CAPITAL_I + "C").find());
        assertFalse(Pattern.compile("(?i)secret").matcher(LONG_S + "ecret").find());
        assertFalse(Pattern.compile("(?i)[a-z]").matcher(KELVIN + DOTLESS_I + DOTTED_CAPITAL_I + LONG_S).find());
        // And the filter itself agrees: a look-alike field name redacts nothing.
        String lookAlike = "to" + KELVIN + "en=" + "q".repeat(12) + " " + LONG_S + "ecret: " + "q".repeat(12);
        assertEquals(lookAlike, SecretRedactionFilter.redactFull(lookAlike));
        assertFalse(SecretRedactionFilter.containsAnchor(lookAlike));
    }

    @Test
    @DisplayName("every string literal of the existing redaction tests redacts exactly as the full pipeline does")
    void existingTestInputsAreEquivalent() {
        List<String> inputs = existingTestInputs();
        assertTrue(inputs.size() > 1000, "collected only " + inputs.size() + " inputs");
        int changed = 0;
        for (String input : inputs) {
            assertEquivalent(input);
            if (!SecretRedactionFilter.redactFull(input).equals(input)) {
                changed++;
            }
        }
        assertTrue(changed > 200, "only " + changed + " collected inputs are redacted at all");
    }

    @Test
    @DisplayName("each positive example at a random offset, in random case, in escaped JSON, is equivalent")
    void embeddedExamplesAreEquivalent() {
        Random random = new Random(20261216L);
        List<String> examples = new ArrayList<>(anchorExamples().values());
        List<String> texts = new ArrayList<>();
        for (int round = 0; round < 400; round++) {
            for (String example : examples) {
                String body = round % 2 == 0 ? example : randomCase(example, random);
                int cut = random.nextInt(FILLER.length());
                String text = FILLER.substring(0, cut) + body + FILLER.substring(cut);
                for (int depth = 0; depth <= 3; depth++) {
                    texts.add(text);
                    texts.add("{\"note\":\"" + text + "\"}");
                    text = escapeJson(text);
                }
            }
        }
        // Built in order from the seed above, checked in parallel: the strings are
        // the same on every run, only the checking is spread across cores.
        texts.parallelStream().forEach(SecretRedactionFilterFastPathTest::assertEquivalent);
    }

    /** Size of the generated corpus both corpus tests share. */
    private static final int CORPUS_SIZE = 200_000;

    private static List<String> corpus;

    /**
     * The 200,000 generated strings, built once from seed 42 and shared by
     * {@link #generatedStringsAreEquivalent} and
     * {@link #closedGateMeansNoPatternMatches}.
     */
    private static synchronized List<String> corpus() {
        if (corpus == null) {
            Random random = new Random(42L);
            List<String> fragments = fragments();
            List<String> built = new ArrayList<>(CORPUS_SIZE);
            for (int n = 0; n < CORPUS_SIZE; n++) {
                built.add(generated(random, fragments));
            }
            corpus = List.copyOf(built);
        }
        return corpus;
    }

    @Test
    @DisplayName("200 000 generated strings from anchor, near-anchor and Unicode fragments are equivalent")
    void generatedStringsAreEquivalent() {
        List<String> strings = corpus();
        assertEquals(CORPUS_SIZE, strings.size());
        LongAdder fastPath = new LongAdder();
        LongAdder redacted = new LongAdder();
        strings.parallelStream().forEach(s -> {
            if (!SecretRedactionFilter.containsAnchor(s)) {
                fastPath.increment();
            }
            String full = SecretRedactionFilter.redactFull(s);
            if (!full.equals(s)) {
                redacted.increment();
            }
            assertEquals(full, SecretRedactionFilter.redact(s), () -> "differs for: " + s);
            assertEquals(SecretRedactionFilter.redactCredentialShapesFull(s), SecretRedactionFilter.redactCredentialShapes(s),
                    () -> "redactCredentialShapes differs for: " + s);
        });
        // Neither direction may be vacuous.
        assertTrue(fastPath.sum() > 20_000, "fast path taken only " + fastPath.sum() + " times");
        assertTrue(redacted.sum() > 20_000, "full pipeline redacted only " + redacted.sum() + " strings");
    }

    /**
     * The property the gate rests on, checked pattern by pattern rather than
     * through the pipeline's output: when the gate is closed, no pattern any pass
     * searches with finds anything. This is what fails when a pattern is added to
     * {@link SecretRedactionFilter#PATTERNS} without an anchor.
     */
    @Test
    @DisplayName("a closed gate means no pattern of any pass finds a match")
    void closedGateMeansNoPatternMatches() {
        List<Pattern> patterns = SecretRedactionFilter.PATTERNS;
        assertEquals(20, patterns.size(), "13 shape rules, 2 unquoted rules and 5 pass patterns");
        List<String> inputs = new ArrayList<>(existingTestInputs());
        inputs.addAll(corpus());
        LongAdder closed = new LongAdder();
        inputs.parallelStream().filter(s -> !SecretRedactionFilter.containsAnchor(s)).forEach(s -> {
            closed.increment();
            for (Pattern pattern : patterns) {
                assertFalse(pattern.matcher(s).find(), () -> "gate closed but " + pattern + " matches: " + s);
            }
        });
        assertTrue(closed.sum() > 50_000, "the gate was closed for only " + closed.sum() + " inputs");
    }

    @Test
    @DisplayName("a keyword, or a keyword and part of what must follow it, at the very end of the string")
    void keywordsAtTheEndAreEquivalent() {
        List<String> words = new ArrayList<>(KEYWORDS);
        words.addAll(List.of("mongodb", "mongodb+srv", "postgres", "postgresql", "mysql", "redis", "rediss", "amqp", "amqps", "sk-", "eyJ",
                "AKIA", "github_pat_", "xox"));
        for (String word : words) {
            for (String partial : List.of("", "\\", "\"", "'", " ", "\t", "\\\"", " \t", ":", "=", ":/", "://", " q", " " + "q".repeat(7),
                    " " + "q".repeat(19))) {
                for (String text : List.of(word + partial, FILLER + word + partial, FILLER + word.toUpperCase(Locale.ROOT) + partial)) {
                    assertEquivalent(text);
                }
            }
        }
    }

    /**
     * The pre-scan must stay linear: each input is a megabyte built to make a
     * careless follow check rescan the same run again and again.
     */
    @Test
    @DisplayName("the pre-scan finishes on 1 MB adversarial inputs within a generous bound")
    void preScanIsLinearOnAdversarialInputs() {
        int megabyte = 1 << 20;
        Map<String, String> inputs = new LinkedHashMap<>();
        inputs.put("token repeated", "token".repeat(megabyte / 5));
        inputs.put("bearer then spaces", "bearer" + " ".repeat(megabyte));
        inputs.put("password then backslashes", "password" + "\\".repeat(megabyte));
        inputs.put("token, backslashes, quote, repeated", ("token" + "\\".repeat(50) + "\"").repeat(megabyte / 56));
        inputs.put("anchor first letters repeated", "atspbcmrxgAe".repeat(megabyte / 12));
        String prefixes = "tokepasswosecreauthorizatiobearebasicookimongodpostgreredisamqgithub_paxoAKIeyAIzxaigsk";
        inputs.put("anchor prefixes repeated", prefixes.repeat(megabyte / prefixes.length()));
        for (var input : inputs.entrySet()) {
            assertTimeoutPreemptively(Duration.ofSeconds(2), () -> assertFalse(SecretRedactionFilter.containsAnchor(input.getValue())),
                    input.getKey());
        }
    }

    // --- follow conditions of the credential words ----------------------------

    /** Every character regex \s means here; the vertical tab from a constant. */
    private static final String[] REGEX_SPACES = {" ", "\t", "\n", String.valueOf((char) 0x0B), "\f", "\r"};

    private static final List<String> KEYWORDS = List.of("authorization", "token", "secret", "password", "apikey", "api_key", "api-key",
            "cookie", "set-cookie", "subscription-key", "bearer", "basic");

    /** Every whitespace sequence of length 0 to 3 over {@link #REGEX_SPACES}. */
    private static List<String> spaceRuns() {
        List<String> runs = new ArrayList<>(List.of(""));
        List<String> previous = List.of("");
        for (int length = 1; length <= 3; length++) {
            List<String> next = new ArrayList<>();
            for (String run : previous) {
                for (String space : REGEX_SPACES) {
                    next.add(run + space);
                }
            }
            runs.addAll(next);
            previous = next;
        }
        return runs;
    }

    @Test
    @DisplayName("every keyword x 0-8 backslashes x quote x 0-3 whitespace x separator is equivalent")
    void keywordFollowerGridIsEquivalent() {
        List<String> runs = spaceRuns();
        assertEquals(259, runs.size());
        String[] quotes = {"", "\"", "'"};
        String[] separators = {"=", ":", "x"};
        int n = 0;
        int opened = 0;
        int redacted = 0;
        for (String keyword : KEYWORDS) {
            for (int backslashes = 0; backslashes <= 8; backslashes++) {
                for (String quote : quotes) {
                    for (String run : runs) {
                        for (String separator : separators) {
                            String word = n % 2 == 0 ? keyword : keyword.toUpperCase(Locale.ROOT);
                            String valueQuote = quote.isEmpty() ? "\"" : quote;
                            String tail = switch (n % 3) {
                                case 0 -> "q".repeat(24);
                                case 1 -> valueQuote + "q".repeat(12) + valueQuote;
                                default -> " dXNlcjpwdw==";
                            };
                            String s = "note " + word + "\\".repeat(backslashes) + quote + run + separator + tail + " end";
                            n++;
                            if (SecretRedactionFilter.containsAnchor(s)) {
                                opened++;
                            }
                            String full = SecretRedactionFilter.redactFull(s);
                            if (!full.equals(s)) {
                                redacted++;
                            }
                            assertEquals(full, SecretRedactionFilter.redact(s), () -> "differs for: " + s);
                            assertEquals(SecretRedactionFilter.redactCredentialShapesFull(s), SecretRedactionFilter.redactCredentialShapes(s),
                                    () -> "redactCredentialShapes differs for: " + s);
                        }
                    }
                }
            }
        }
        assertEquals(KEYWORDS.size() * 9 * 3 * 259 * 3, n);
        assertTrue(redacted > 10_000, "only " + redacted + " grid strings are redacted at all");
        assertTrue(n - opened > 10_000, "the gate stayed closed for only " + (n - opened) + " grid strings");
    }

    @Test
    @DisplayName("bearer and basic followed by whitespace and values of every length up to the floor are equivalent")
    void valueLengthBoundariesAreEquivalent() {
        for (String word : List.of("bearer", "Basic", "BEARER")) {
            for (String run : spaceRuns()) {
                for (int length = 0; length <= 22; length++) {
                    for (String value : List.of("q".repeat(length), "dXNlcjpwdw==dXNlcjpwdw==".substring(0, Math.min(length, 24)),
                            "a-b_c.d+e/f=".repeat(2).substring(0, Math.min(length, 24)))) {
                        String s = "x " + word + run + value + " y";
                        assertEquals(SecretRedactionFilter.redactFull(s), SecretRedactionFilter.redact(s), () -> "differs for: " + s);
                    }
                }
            }
        }
    }

    @Test
    @DisplayName("connection-string schemes with and without their suffix, before every near-miss of :// are equivalent")
    void schemeFollowersAreEquivalent() {
        Map<String, String> suffixes = Map.of("mongodb", "+srv", "postgres", "ql", "mysql", "", "redis", "s", "amqp", "s");
        for (var entry : suffixes.entrySet()) {
            for (String suffix : List.of("", entry.getValue(), entry.getValue().toUpperCase(Locale.ROOT), "x")) {
                for (String separator : List.of("://", "//", ":/", ":", " ://", ":\\/\\/", "")) {
                    for (String word : List.of(entry.getKey(), entry.getKey().toUpperCase(Locale.ROOT))) {
                        String s = "db " + word + suffix + separator + "u:pw12345@host/db";
                        assertEquivalent(s);
                    }
                }
            }
        }
    }

    @Test
    @DisplayName("prose that only mentions a credential word leaves the gate closed and returns the same instance")
    void proseKeepsTheGateClosed() {
        List<String> prose = List.of(
                "Each answer must stay under 500 tokens, and every token counts.",
                "Users on the basic plan get three agents; the basic tier is free.",
                "Follow the password policy: twelve characters, rotated yearly.",
                "The office runs a secret santa every December, and the secret is kept.",
                "Send me a cookie recipe, and remember that the cookie jar is empty.",
                "I am the bearer of news, and bearer bonds are a thing of the past.",
                "Ask for an API key in settings; the apikey field and api_key docs explain it.",
                "Authorization is granted by the team lead after a short review.",
                "We store data in mongodb and postgres, cache in redis and queue in amqp, as mysql did before.",
                "The subscription-key header is described in the APIM documentation.");
        for (String text : prose) {
            String big = FILLER + text + " " + FILLER;
            assertFalse(SecretRedactionFilter.containsAnchor(big), () -> "gate opened for: " + text);
            assertSame(big, SecretRedactionFilter.redact(big));
            assertSame(big, SecretRedactionFilter.redactCredentialShapes(big));
        }
    }

    private static void assertEquivalent(String s) {
        assertEquals(SecretRedactionFilter.redactFull(s), SecretRedactionFilter.redact(s), () -> "differs for: " + s);
        assertEquals(SecretRedactionFilter.redactCredentialShapesFull(s), SecretRedactionFilter.redactCredentialShapes(s),
                () -> "redactCredentialShapes differs for: " + s);
    }

    private static List<String> fragments() {
        List<String> f = new ArrayList<>(anchorExamples().keySet());
        f.addAll(anchorExamples().values());
        f.addAll(List.of(
                // near-anchors
                "tok en", "toke", "oken", "Bearer", "bearer ", "Basic ", "basic plan", "sk", "sk_", "s k-", "ey", "eyj", "EYJ", "AKI",
                "ASI", "akia", "xo", "xai", "gh_", "ghx_", "github_pat", "cooki", "subscription", "-key", "mongo", "postgre", "redi",
                "amq", "api", "key", "passwor", "secre", "authorizatio", "Digest ", "digest", "username=\"u\"", "response=\"abc\"",
                "Set-", "set-", "+srv", "ql", "://", "@", "u:", "${vault:k}", "${eddivault:", "<REDACTED>", "sk-<REDACTED>",
                // separators and structure
                ": ", ":", "=", "\":\"", "\": \"", ",", ";", "{", "}", "[", "]", " ", "  ", "\t", "\n", "\r\n", "\\n",
                // quotes and backslashes
                "\"", "'", "\\\"", "\\\\\"", "\\\\\\\"", "\\", "\\\\", "\\'",
                // Unicode letters that fold to ASCII under Unicode rules
                DOTLESS_I, DOTTED_CAPITAL_I, KELVIN, LONG_S, "to" + KELVIN + "en", "bas" + DOTLESS_I + "c", "BAS" + DOTTED_CAPITAL_I + "C",
                LONG_S + "ecret", "coo" + KELVIN + "ie", "api" + KELVIN + "ey", "pa" + LONG_S + LONG_S + "word", "é", "ß", "日本",
                // digits, base64 and value runs
                "0", "12345678", "1234567890123456", "dXNlcjpwdw==", "YTpi", "Zm9vYmFy", "q".repeat(8), "q".repeat(20),
                "Q".repeat(16), "abcDEF012-_.+/=", "hello world", "the ", "a"));
        // supplementary characters and lone surrogates
        f.addAll(List.of(new String(Character.toChars(0x1F600)), new String(Character.toChars(0x1D400)),
                String.valueOf((char) 0xD83D), String.valueOf((char) 0xDE00), "x" + (char) 0xDBFF));
        // backslash runs longer than the grid's 8
        for (int run : new int[]{9, 15, 16, 17, 31, 40}) {
            f.add("\\".repeat(run));
            f.add("token" + "\\".repeat(run) + "\":");
        }
        // Unicode whitespace that regex \s does NOT match, between a word and what
        // follows it
        for (char space : NON_REGEX_SPACES) {
            String sp = String.valueOf(space);
            f.addAll(List.of(sp, "token" + sp + ":", "password" + sp + "=", "cookie" + sp + ":", "authorization" + sp + "=",
                    "bearer" + sp + "q".repeat(24), "basic" + sp + "dXNlcjpwdw==", "subscription-key" + sp + ":"));
        }
        return f;
    }

    /**
     * Unicode whitespace outside Java's ASCII-only {@code \s}, from numeric
     * constants.
     */
    private static final char[] NON_REGEX_SPACES = {(char) 0x00A0, (char) 0x0085, (char) 0x2028, (char) 0x2029, (char) 0x3000};

    private static String generated(Random random, List<String> fragments) {
        StringBuilder sb = new StringBuilder();
        int parts = 1 + random.nextInt(12);
        for (int p = 0; p < parts; p++) {
            String fragment = fragments.get(random.nextInt(fragments.size()));
            sb.append(random.nextInt(4) == 0 ? randomCase(fragment, random) : fragment);
        }
        return sb.toString();
    }

    private static String randomCase(String s, Random random) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            sb.append(random.nextBoolean() ? Character.toUpperCase(c) : Character.toLowerCase(c));
        }
        return sb.toString();
    }

    private static String escapeJson(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static boolean containsAnyTestAnchor(String s) {
        return anchorExamples().keySet().stream().anyMatch(a -> containsLiteral(s, a));
    }

    private static boolean containsLiteral(String s, String anchor) {
        return CASE_INSENSITIVE.contains(anchor)
                ? s.toLowerCase(Locale.ROOT).contains(anchor)
                : s.contains(anchor);
    }

    // --- every input of the existing tests: their string literals -------------

    /**
     * The string literals and text blocks of every test that exercises the
     * redaction filter, each alone and each run of literals joined by {@code +}.
     * Values a test computes at runtime ({@code .repeat}, encoders) are only partly
     * covered — the literal pieces are.
     */
    private static List<String> existingTestInputs() {
        Path testRoot = Path.of("src", "test", "java");
        Set<String> inputs = new LinkedHashSet<>();
        try (Stream<Path> files = Files.walk(testRoot)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                String source = Files.readString(file, StandardCharsets.UTF_8);
                boolean relevant = file.toString().contains("sanitize") || source.contains("SecretRedactionFilter")
                        || source.contains("SecretScrubber");
                if (relevant && !file.getFileName().toString().equals("SecretRedactionFilterFastPathTest.java")) {
                    inputs.addAll(literalsOf(source));
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return new ArrayList<>(inputs);
    }

    /** A small Java lexer: comments and char literals skipped, strings decoded. */
    static List<String> literalsOf(String source) {
        List<String> out = new ArrayList<>();
        StringBuilder joined = null;
        int i = 0;
        int n = source.length();
        while (i < n) {
            char c = source.charAt(i);
            if (c == '/' && i + 1 < n && source.charAt(i + 1) == '/') {
                i = source.indexOf('\n', i);
                i = i < 0 ? n : i;
            } else if (c == '/' && i + 1 < n && source.charAt(i + 1) == '*') {
                i = source.indexOf("*/", i + 2);
                i = i < 0 ? n : i + 2;
            } else if (c == '\'') {
                i++;
                while (i < n && source.charAt(i) != '\'') {
                    i += source.charAt(i) == '\\' ? 2 : 1;
                }
                i++;
            } else if (source.startsWith("\"\"\"", i)) {
                int start = source.indexOf('\n', i) + 1;
                int end = i + 3;
                while (true) {
                    end = source.indexOf("\"\"\"", end);
                    if (end < 0 || !escaped(source, end)) {
                        break;
                    }
                    end++;
                }
                end = end < 0 ? n : end;
                String value = decode(source.substring(start, end).stripIndent());
                out.add(value);
                joined = append(joined, value);
                i = Math.min(n, end + 3);
                continue;
            } else if (c == '"') {
                int end = i + 1;
                while (end < n && source.charAt(end) != '"') {
                    end += source.charAt(end) == '\\' ? 2 : 1;
                }
                String value = decode(source.substring(i + 1, Math.min(end, n)));
                out.add(value);
                joined = append(joined, value);
                i = end + 1;
                continue;
            } else if (Character.isWhitespace(c) || c == '+') {
                // between the pieces of a concatenation: keep joining
                i++;
                continue;
            } else {
                i++;
            }
            // anything else ends a concatenation
            if (joined != null) {
                out.add(joined.toString());
                joined = null;
            }
        }
        if (joined != null) {
            out.add(joined.toString());
        }
        return out;
    }

    /**
     * True when the character at {@code index} follows an odd run of backslashes.
     */
    private static boolean escaped(String source, int index) {
        int backslashes = 0;
        while (index - 1 - backslashes >= 0 && source.charAt(index - 1 - backslashes) == '\\') {
            backslashes++;
        }
        return backslashes % 2 == 1;
    }

    private static StringBuilder append(StringBuilder joined, String value) {
        return (joined == null ? new StringBuilder() : joined).append(value);
    }

    private static final Pattern UNICODE_ESCAPE = Pattern.compile("\\\\u+([0-9a-fA-F]{4})");

    private static String decode(String literal) {
        String unicode = UNICODE_ESCAPE.matcher(literal)
                .replaceAll(m -> String.valueOf((char) Integer.parseInt(m.group(1), 16)).replace("\\", "\\\\").replace("$", "\\$"));
        try {
            return unicode.translateEscapes();
        } catch (IllegalArgumentException e) {
            return unicode;
        }
    }
}
