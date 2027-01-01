/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit.perf;

import ai.labs.eddi.engine.audit.AuditHmac;
import ai.labs.eddi.engine.audit.AuditHmac.SigningKey;
import ai.labs.eddi.engine.audit.model.AuditEntry;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.ToIntFunction;

/**
 * Microbenchmark for {@link AuditHmac#computeHmac(AuditEntry, SigningKey)}: the
 * current code (Mac.getInstance + init per entry) against the same canonical
 * string signed with a clone of a pre-initialised Mac. Not a test; run with
 * {@code main} from the test classpath.
 */
public final class AuditHmacBenchmark {

    private static final MethodHandle CANONICAL_V5;
    static {
        try {
            Method m = AuditHmac.class.getDeclaredMethod("buildCanonicalStringV5", AuditEntry.class, byte[].class);
            m.setAccessible(true);
            CANONICAL_V5 = MethodHandles.lookup().unreflect(m)
                    .asType(MethodType.methodType(String.class, AuditEntry.class, byte[].class));
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static volatile long sink;

    private AuditHmacBenchmark() {
    }

    public static void main(String[] args) throws Exception {
        int rounds = args.length > 0 ? Integer.parseInt(args[0]) : 7;
        byte[] rawKey = new byte[32];
        for (int i = 0; i < rawKey.length; i++) {
            rawKey[i] = (byte) (i * 7 + 3);
        }
        SigningKey key = AuditHmac.signingKey(rawKey);
        Mac prototype = Mac.getInstance("HmacSHA256");
        prototype.init(new SecretKeySpec(key.hmacKey(), "HmacSHA256"));

        for (int size : List.of(2_000, 20_000)) {
            AuditEntry entry = entry(size);
            String canonical = canonical(entry, key);
            System.out.printf("%n== payload %d chars, canonical %d chars ==%n", size, canonical.length());
            Map<String, ToIntFunction<AuditEntry>> variants = new LinkedHashMap<>();
            variants.put("current", e -> AuditHmac.computeHmac(e, key).length());
            variants.put("cloned-mac", e -> clonedMac(e, key, prototype).length());
            variants.put("getInstance+init", e -> setupOnly(key).length);
            variants.put("clone only", e -> cloneOnly(prototype).length);
            int ops = size < 10_000 ? 20_000 : 4_000;
            for (int w = 0; w < 5; w++) {
                for (var v : variants.values()) {
                    measure(v, entry, ops);
                }
            }
            Map<String, StringBuilder> rows = new LinkedHashMap<>();
            variants.keySet().forEach(k -> rows.put(k, new StringBuilder()));
            for (int r = 0; r < rounds; r++) {
                for (var v : variants.entrySet()) {
                    rows.get(v.getKey()).append(String.format(" %9.0f", measure(v.getValue(), entry, ops)));
                }
            }
            rows.forEach((k, row) -> System.out.printf("%-18s ns/op:%s%n", k, row));
            if (!AuditHmac.computeHmac(entry, key).equals(clonedMac(entry, key, prototype))) {
                throw new IllegalStateException("variants disagree");
            }
        }
    }

    private static double measure(ToIntFunction<AuditEntry> op, AuditEntry entry, int ops) {
        long acc = 0;
        long start = System.nanoTime();
        for (int i = 0; i < ops; i++) {
            acc += op.applyAsInt(entry);
        }
        long elapsed = System.nanoTime() - start;
        sink += acc;
        return (double) elapsed / ops;
    }

    private static String clonedMac(AuditEntry entry, SigningKey key, Mac prototype) {
        try {
            Mac mac = (Mac) prototype.clone();
            byte[] hash = mac.doFinal(canonical(entry, key).getBytes(StandardCharsets.UTF_8));
            return "v5:" + key.id() + ":" + HexFormat.of().formatHex(hash);
        } catch (CloneNotSupportedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] setupOnly(SigningKey key) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.hmacKey(), "HmacSHA256"));
            return mac.doFinal();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] cloneOnly(Mac prototype) {
        try {
            return ((Mac) prototype.clone()).doFinal();
        } catch (CloneNotSupportedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String canonical(AuditEntry entry, SigningKey key) {
        try {
            return (String) CANONICAL_V5.invokeExact(entry, key.pseudonymKey());
        } catch (Throwable t) {
            throw new IllegalStateException(t);
        }
    }

    private static AuditEntry entry(int payloadChars) {
        String text = "The user asked about weekend weather in Lisbon and the assistant answered with a three day forecast. ";
        StringBuilder sb = new StringBuilder();
        while (sb.length() < payloadChars / 2) {
            sb.append(text);
        }
        String half = sb.substring(0, payloadChars / 2);
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("input", half);
        input.put("context", Map.of("language", "en", "channel", "web"));
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("output", List.of(half));
        output.put("actions", List.of("send_message"));
        return new AuditEntry("0b3c6d1e-1111-4a2b-8c9d-0123456789ab", "6750b1e2c3d4e5f601234567", "6750b1e2c3d4e5f60abcdef0", 3,
                "user-42", "production", 2, "ai.labs.llm", "llm", 4, 812L, input, output, null, null, List.of("send_message"),
                0.0021, Instant.parse("2026-12-16T10:15:42.118Z"), null, null, 17L);
    }
}
