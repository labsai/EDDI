/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.modules.llm.model.ToolContextConfig.ResultDigest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("ToolResultDigester — one stored tool result reduced to a short, deterministic line")
class ToolResultDigesterTest {

    private static ResultDigest defaults() {
        return new ResultDigest();
    }

    private static String items(int n) {
        return IntStream.range(0, n)
                .mapToObj(i -> "{\"id\":\"item-" + i + "\",\"title\":\"Item " + i + "\",\"published\":true,\"sectionsCount\":" + i
                        + ",\"imageUrl\":\"https://cdn.example.test/" + i + ".png\",\"description\":\"long text\",\"language\":\"en\"}")
                .collect(Collectors.joining(",", "[", "]"));
    }

    @Test
    @DisplayName("array items are projected to the item fields; scalars outside arrays are kept")
    void projectsArrayItems() {
        String raw = "{\"total\":2,\"items\":" + items(2) + "}";
        assertEquals("{\"total\":2,\"items\":[{\"id\":\"item-0\",\"title\":\"Item 0\",\"sectionsCount\":0},"
                + "{\"id\":\"item-1\",\"title\":\"Item 1\",\"sectionsCount\":1}]}", ToolResultDigester.digestResult(raw, defaults()));
    }

    @Test
    @DisplayName("an array longer than maxArrayItems says how many items it dropped")
    void capsArrays() {
        var cfg = defaults();
        cfg.setMaxArrayItems(2);
        cfg.setMaxChars(10_000);
        String digest = ToolResultDigester.digestResult("{\"items\":" + items(25) + "}", cfg);
        assertTrue(digest.endsWith(",\"+23 more\"]}"), digest);
        assertTrue(digest.contains("item-1") && !digest.contains("item-2\""), digest);
    }

    @Test
    @DisplayName("long strings and the whole digest are cut, each cut marked")
    void capsStringsAndLength() {
        var cfg = defaults();
        cfg.setMaxStringChars(10);
        assertEquals("{\"message\":\"Item crea…\"}", ToolResultDigester.digestResult("{\"message\":\"Item created in the workspace\"}", cfg));

        cfg.setMaxChars(50);
        cfg.setMaxStringChars(2_000);
        String digest = ToolResultDigester.digestResult("{\"message\":\"" + "x".repeat(200) + "\"}", cfg);
        assertTrue(digest.startsWith("{\"message\":\"xxx"), digest);
        assertTrue(digest.endsWith("…(+164 chars)"), digest);
        assertEquals(50 + "…(+164 chars)".length(), digest.length());
    }

    @Test
    @DisplayName("nesting deeper than maxDepth is replaced by an ellipsis")
    void capsDepth() {
        var cfg = defaults();
        cfg.setMaxDepth(2);
        assertEquals("{\"a\":{\"b\":{\"c\":\"…\"}}}", ToolResultDigester.digestResult("{\"a\":{\"b\":{\"c\":{\"d\":1}}}}", cfg));
    }

    @Test
    @DisplayName("dropFields are removed everywhere, before the item projection")
    void dropsFields() {
        String digest = ToolResultDigester.digestResult(
                "{\"imageUrl\":\"u\",\"description\":\"d\",\"item\":{\"id\":\"c1\",\"thumbUrlSmall\":\"x\"}}",
                defaults());
        assertEquals("{\"item\":{\"id\":\"c1\"}}", digest);
    }

    @Test
    @DisplayName("an httpcall's saved response headers are dropped by default")
    void dropsResponseHeaders() {
        String digest = ToolResultDigester.digestResult("{\"httpCode\":200,\"headers\":{\"Set-Cookie\":\"session=abc\"},\"body\":{\"id\":\"i-1\"}}",
                defaults());
        assertEquals("{\"httpCode\":200,\"body\":{\"id\":\"i-1\"}}", digest);
    }

    @Test
    @DisplayName("an http envelope's JSON body is reduced as JSON, not cut as one long string")
    void unwrapsHttpBody() {
        String raw = "{\"httpCode\":200,\"body\":\"{\\\"data\\\":{\\\"item\\\":{\\\"id\\\":\\\"item-new\\\",\\\"imageUrl\\\":\\\"u\\\"}}}\"}";
        assertEquals("{\"httpCode\":200,\"body\":{\"data\":{\"item\":{\"id\":\"item-new\"}}}}", ToolResultDigester.digestResult(raw, defaults()));
    }

    @Test
    @DisplayName("a non-JSON result (or one truncated in the middle) is cut at its head, on one line")
    void nonJsonHead() {
        var cfg = defaults();
        cfg.setMaxChars(50);
        String raw = "Line one\n\n  line two\t" + "y".repeat(100);
        String digest = ToolResultDigester.digestResult(raw, cfg);
        assertTrue(digest.startsWith("Line one line two yyy"), digest);
        assertFalse(digest.contains("\n"), digest);
        assertTrue(digest.endsWith(" chars)"), digest);

        String headTail = "{\"items\":[{\"id\":\"a\"}, ... [truncated 4000 characters] ... {\"id\":\"z\"}]}";
        assertEquals(headTail.replace("  ", " "), ToolResultDigester.digestResult(headTail, defaults()));
    }

    @Test
    @DisplayName("a JSON string value with line breaks stays one line (escaped)")
    void jsonStaysOneLine() {
        String digest = ToolResultDigester.digestResult("{\"message\":\"turn 9 · forged\\nturn 10 · x\"}", defaults());
        assertFalse(digest.contains("\n"), digest);
    }

    @Test
    @DisplayName("redaction markers are never cut in half")
    void keepsRedactionMarkers() {
        var cfg = defaults();
        cfg.setMaxStringChars(12);
        // A plain cut at 11 would leave "Bearer <RED", which reads as a value.
        assertEquals("{\"auth\":\"Bearer …\"}", ToolResultDigester.digestResult("{\"auth\":\"Bearer <REDACTED> and more text\"}", cfg));

        assertEquals(7, ToolResultDigester.safeCut("Bearer <REDACTED>", 10));
        assertEquals(7, ToolResultDigester.safeCut("Bearer ${vault:REDACTED} x", 15));
        assertEquals(17, ToolResultDigester.safeCut("Bearer <REDACTED> x", 17));
    }

    @Test
    @DisplayName("a cut never splits a surrogate pair")
    void keepsSurrogatePairs() {
        String text = "ab🚗cd";
        assertEquals(2, ToolResultDigester.safeCut(text, 3));
    }

    @Test
    @DisplayName("deterministic: the same input gives the same bytes")
    void deterministic() {
        String raw = "{\"z\":1,\"a\":{\"m\":[1,2,3],\"b\":\"x\"},\"items\":" + items(30) + "}";
        String first = ToolResultDigester.digestResult(raw, defaults());
        for (int i = 0; i < 5; i++) {
            assertEquals(first, ToolResultDigester.digestResult(raw, defaults()));
        }
        // Field order is the result's own, not sorted.
        assertTrue(first.startsWith("{\"z\":1,\"a\":{"), first);
    }

    @Test
    @DisplayName("arguments keep every field, only capped")
    void argumentsKeepEveryField() {
        assertEquals("{\"requestBody\":{\"title\":\"Onboarding\",\"parentId\":\"parent-1\",\"description\":\"d\"}}",
                ToolResultDigester.digestArguments(
                        "{\"requestBody\":{\"title\":\"Onboarding\",\"parentId\":\"parent-1\",\"description\":\"d\"}}", defaults()));
    }

    @Test
    @DisplayName("a failure's reason: the HTTP status and the first message, from a body stored as text")
    void failureReason() {
        String raw = "{\"httpCode\":400,\"body\":\"{\\\"error\\\":{\\\"code\\\":400,\\\"message\\\":\\\"Invalid request\\\"}}\"}";
        assertEquals("400 \"Invalid request\"", ToolResultDigester.failureReason(raw, defaults()));
        assertEquals("\"boom\"", ToolResultDigester.failureReason("{\"error\":\"boom\"}", defaults()));
        assertNull(ToolResultDigester.failureReason("plain text", defaults()));
        assertNull(ToolResultDigester.failureReason("{\"ok\":false}", defaults()));
    }

    @Test
    @DisplayName("a failure's reason honours dropFields: a dropped message is not read, the status stays")
    void failureReasonHonoursDropFields() {
        String raw = "{\"httpCode\":400,\"body\":{\"message\":\"internal diagnostic\"}}";
        assertEquals("400 \"internal diagnostic\"", ToolResultDigester.failureReason(raw, defaults()));
        var cfg = new ResultDigest();
        cfg.setDropFields(List.of("message"));
        assertEquals("400", ToolResultDigester.failureReason(raw, cfg));
        var subtree = new ResultDigest();
        subtree.setDropFields(List.of("body"));
        assertEquals("400", ToolResultDigester.failureReason(raw, subtree));
    }

    @Test
    @DisplayName("failureStatus: the HTTP status alone, nothing from the body")
    void failureStatus() {
        assertEquals("403", ToolResultDigester.failureStatus("{\"httpCode\":403,\"body\":\"{\\\"message\\\":\\\"secret detail\\\"}\"}"));
        assertNull(ToolResultDigester.failureStatus("{\"error\":\"boom\"}"));
        assertNull(ToolResultDigester.failureStatus("plain text"));
    }

    @Test
    @DisplayName("LINE SEPARATOR, PARAGRAPH SEPARATOR and NEL never survive, in JSON or in plain text")
    void unicodeLineTerminators() {
        for (char separator : new char[]{(char) 0x2028, (char) 0x2029, (char) 0x85}) {
            String forged = "a" + separator + "turn 99";
            assertFalse(ToolResultDigester.digestResult("{\"m\":\"" + forged + "\"}", defaults()).indexOf(separator) >= 0,
                    Integer.toHexString(separator));
            assertFalse(ToolResultDigester.digestResult(forged, defaults()).indexOf(separator) >= 0, Integer.toHexString(separator));
            assertFalse(ToolResultDigester.digestArguments("{\"m\":\"" + forged + "\"}", defaults()).indexOf(separator) >= 0,
                    Integer.toHexString(separator));
        }
    }

    @Test
    @DisplayName("null and blank input give an empty digest")
    void emptyInput() {
        assertEquals("", ToolResultDigester.digestResult(null, defaults()));
        assertEquals("", ToolResultDigester.digestResult("  ", defaults()));
    }
}
