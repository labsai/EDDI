/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.sanitize.perf;

import ai.labs.eddi.secrets.sanitize.SecretRedactionFilter;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * Microbenchmark of {@link SecretRedactionFilter#redact}'s anchor pre-scan
 * against the full pipeline ({@code redactFull}), plus the anchor check written
 * as one combined {@link Pattern} for comparison. Not a test (surefire ignores
 * the name); run it with {@code main} from the test classpath. Variants
 * alternate within every round, after a warm-up.
 */
public final class RedactionFastPathBenchmark {

    private static final MethodHandle REDACT_FULL;
    private static final MethodHandle CONTAINS_ANCHOR;
    static {
        try {
            Method full = SecretRedactionFilter.class.getDeclaredMethod("redactFull", String.class);
            full.setAccessible(true);
            REDACT_FULL = MethodHandles.lookup().unreflect(full).asType(MethodType.methodType(String.class, String.class));
            Method anchor = SecretRedactionFilter.class.getDeclaredMethod("containsAnchor", String.class);
            anchor.setAccessible(true);
            CONTAINS_ANCHOR = MethodHandles.lookup().unreflect(anchor).asType(MethodType.methodType(boolean.class, String.class));
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /**
     * The same anchors as one alternation, ASCII case-insensitive where theirs are.
     */
    private static final Pattern COMBINED = Pattern.compile(
            "(?i:authorization|token|secret|password|api[_-]?key|bearer|basic|cookie|subscription-key|mongodb|postgres|mysql|redis|amqp)"
                    + "|sk-|AIza|xai-|gsk_|gh[pousr]_|github_pat_|xox|AKIA|ASIA|eyJ");

    private static volatile long sink;

    private RedactionFastPathBenchmark() {
    }

    public static void main(String[] args) throws Throwable {
        int rounds = args.length > 0 ? Integer.parseInt(args[0]) : 7;
        Map<String, String> inputs = inputs();
        Map<String, UnaryOperator<String>> variants = new LinkedHashMap<>();
        variants.put("old(redactFull)", RedactionFastPathBenchmark::full);
        variants.put("new(redact)", SecretRedactionFilter::redact);

        // Anchor check alone, hand scan vs combined Pattern, on the no-anchor inputs.
        Map<String, UnaryOperator<String>> scans = new LinkedHashMap<>();
        scans.put("scan(hand)", s -> anchor(s) ? s : "");
        scans.put("scan(Pattern)", s -> COMBINED.matcher(s).find() ? s : "");

        for (var input : inputs.entrySet()) {
            System.out.printf("%n== %s (%d chars, anchor=%s, redacts=%s) ==%n", input.getKey(), input.getValue().length(),
                    anchor(input.getValue()), !full(input.getValue()).equals(input.getValue()));
            run(variants, input.getValue(), rounds);
            // The Pattern checks the anchor words alone; the production scan also needs the
            // separators around some of them. The two are timed against each other only
            // where they return the same answer, and a difference is reported, not timed.
            boolean hand = anchor(input.getValue());
            boolean pattern = COMBINED.matcher(input.getValue()).find();
            if (hand == pattern) {
                run(scans, input.getValue(), rounds);
            } else {
                System.out.printf("scans differ (hand=%s, Pattern=%s: it ignores the follower conditions); not timed%n", hand, pattern);
            }
        }
    }

    private static void run(Map<String, UnaryOperator<String>> variants, String input, int rounds) {
        int ops = Math.max(2_000, 4_000_000 / Math.max(1, input.length()));
        // warm-up
        for (int w = 0; w < 5; w++) {
            for (var v : variants.values()) {
                measure(v, input, ops);
            }
        }
        Map<String, StringBuilder> rows = new LinkedHashMap<>();
        variants.keySet().forEach(k -> rows.put(k, new StringBuilder()));
        for (int r = 0; r < rounds; r++) {
            for (var v : variants.entrySet()) {
                rows.get(v.getKey()).append(String.format(" %10.1f", measure(v.getValue(), input, ops)));
            }
        }
        rows.forEach((k, row) -> System.out.printf("%-16s ns/op:%s%n", k, row));
    }

    private static double measure(UnaryOperator<String> op, String input, int ops) {
        long acc = 0;
        long start = System.nanoTime();
        for (int i = 0; i < ops; i++) {
            acc += op.apply(input).length();
        }
        long elapsed = System.nanoTime() - start;
        sink += acc;
        return (double) elapsed / ops;
    }

    private static String full(String s) {
        try {
            return (String) REDACT_FULL.invokeExact(s);
        } catch (Throwable t) {
            throw new IllegalStateException(t);
        }
    }

    private static boolean anchor(String s) {
        try {
            return (boolean) CONTAINS_ANCHOR.invokeExact(s);
        } catch (Throwable t) {
            throw new IllegalStateException(t);
        }
    }

    private static Map<String, String> inputs() {
        String chat = "Hi there! Could you help me plan a weekend trip to the coast? We would like a quiet hotel near the beach, "
                + "a couple of good seafood restaurants, and maybe a short hike on Sunday morning before we drive home again. ";
        String chat300 = chat.repeat(2).substring(0, 300);
        StringBuilder prompt = new StringBuilder("You are a helpful travel assistant for a small agency. Answer politely, keep "
                + "answers short, and never invent prices. Prefer local, independent places over chains.\n");
        int turn = 0;
        while (prompt.length() < 4000) {
            prompt.append(turn++ % 2 == 0 ? "User: " : "Assistant: ").append(chat).append('\n');
        }
        String prompt4k = prompt.substring(0, 4000);
        String withWords = prompt4k.substring(0, 1800) + " Each guest gets a token of thanks with the basic plan. "
                + prompt4k.substring(1856);
        String prose = prompt4k.substring(0, 1000) + " Keep every answer under 300 tokens; the token budget is strict. "
                + prompt4k.substring(1000, 2000) + " Guests on the basic plan read the password policy first. "
                + prompt4k.substring(2000, 3000) + " The surprise is a secret until Friday. " + prompt4k.substring(3000, 3830);
        String json = "{\"url\":\"https://api.example.com/v1/forecast\",\"method\":\"POST\",\"headers\":{\"Content-Type\":"
                + "\"application/json\"},\"body\":{\"city\":\"Lisbon\",\"days\":3},\"apiKey\":\"" + "k".repeat(32) + "\"}";
        String log = "2026-12-16 10:15:42,118 INFO  [ai.labs.eddi.engine.runtime.internal.ConversationService] (executor-thread-7) "
                + "Conversation 6750b1e2c3d4e5f601234567 of agent 6750b1e2c3d4e5f60abcdef0 finished step 3 in 412 ms";
        Map<String, String> m = new LinkedHashMap<>();
        m.put("1 chat sentence, no anchor", chat300);
        m.put("2 4k prompt+history, no anchor", prompt4k);
        m.put("3 4k with 'token' and 'basic plan'", withWords);
        m.put("4 JSON body with apiKey", json);
        m.put("5 typical log line", log);
        m.put("6 4k with token, basic plan, password policy, secret", prose);
        return m;
    }
}
