/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory;

import ai.labs.eddi.configs.hitl.model.ToolApprovalsConfig;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.engine.model.Context;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

@DisplayName("SecretValueScrubber")
class SecretValueScrubberTest {

    private static final String SECRET = "tok-aaaa-bbbb-1111";
    private static final String MARK = "<x>";

    @Test
    @DisplayName("nested lists and maps are copied with the plaintext replaced")
    void nested() {
        Object cleaned = SecretValueScrubber.scrubValue(Map.of("headers", List.of("Bearer " + SECRET, "keep")), SECRET, MARK);

        assertEquals(Map.of("headers", List.of("Bearer " + MARK, "keep")), cleaned);
    }

    @Test
    @DisplayName("token mode replaces a short plaintext only where it stands alone")
    void wholeTokens() {
        Object cleaned = SecretValueScrubber.scrubDeepTokens(
                Map.of("reply", List.of("Your PIN 123 is set.", "order 41234", "123", "a123b")), List.of("123"), MARK);

        assertEquals(Map.of("reply", List.of("Your PIN <x> is set.", "order 41234", MARK, "a123b")), cleaned);
        assertNull(SecretValueScrubber.scrubDeepTokens("order 41234", List.of("123"), MARK));
    }

    @Test
    @DisplayName("token mode never renames a map key, only values")
    void wholeTokensLeaveMapKeysAlone() {
        Object cleaned = SecretValueScrubber.scrubDeepTokens(Map.of("id", "value id"), List.of("id"), MARK);

        assertEquals(Map.of("id", "value " + MARK), cleaned);
    }

    @Test
    @DisplayName("null when nothing carries the plaintext, and for types it cannot walk")
    void nothingToDo() {
        assertNull(SecretValueScrubber.scrubValue(Map.of("a", List.of("b")), SECRET, MARK));
        assertNull(SecretValueScrubber.scrubValue(42, SECRET, MARK));
    }

    @Test
    @DisplayName("a Context keeps its type and secret flag")
    void contextKeepsFlag() {
        var context = new Context(Context.ContextType.object, Map.of("token", SECRET));
        context.setSecret(true);

        Context cleaned = assertInstanceOf(Context.class, SecretValueScrubber.scrubValue(context, SECRET, MARK));

        assertEquals(Context.ContextType.object, cleaned.getType());
        assertEquals(Boolean.TRUE, cleaned.getSecret());
        assertEquals(Map.of("token", MARK), cleaned.getValue());
    }

    @Test
    @DisplayName("scrubAll replaces every plaintext, longest first")
    void scrubAll() {
        assertEquals("a " + MARK + " b " + MARK,
                SecretValueScrubber.scrubAll("a " + SECRET + " b tok-aaaa", List.of(SECRET, "tok-aaaa"), MARK));
        assertNull(SecretValueScrubber.scrubAll("clean", List.of(SECRET), MARK));
    }

    /** An object the plain walk cannot enter. */
    record Item(String type, String text) {
    }

    @Test
    @DisplayName("scrubDeep scrubs objects through their JSON form and leaves clean ones alone")
    void deep() {
        Object cleaned = SecretValueScrubber.scrubDeep(List.of(new Item("text", "Token was " + SECRET), new Item("text", "hi")), List.of(SECRET),
                MARK);

        assertEquals(List.of(Map.of("type", "text", "text", "Token was " + MARK), new Item("text", "hi")), cleaned);
        assertNull(SecretValueScrubber.scrubDeep(new Item("text", "clean"), List.of(SECRET), MARK));
        assertNull(SecretValueScrubber.scrubDeep(42, List.of(SECRET), MARK));
    }

    @Test
    @DisplayName("a map key carrying the plaintext is scrubbed with the values")
    void mapKey() {
        assertEquals(Map.of("id-" + MARK, "v"), SecretValueScrubber.scrubValue(Map.of("id-" + SECRET, "v"), SECRET, MARK));
        assertEquals(Map.of(MARK, List.of(MARK)), SecretValueScrubber.scrubDeep(Map.of(SECRET, List.of(SECRET)), List.of(SECRET), MARK));
    }

    @Test
    @DisplayName("a number equal to a plaintext is replaced; other numbers are not")
    void number() {
        assertEquals(List.of(MARK, 87654321L), SecretValueScrubber.scrubDeep(List.of(12345678L, 87654321L), List.of("12345678"), MARK));
        assertNull(SecretValueScrubber.scrubDeep(123456789L, List.of("12345678"), MARK), "a number only matches whole");
    }

    @Test
    @DisplayName("the longest plaintext wins whatever order the caller passes")
    void orderIndependent() {
        assertEquals(MARK, SecretValueScrubber.scrubAll(SECRET, List.of("tok-aaaa", SECRET), MARK));
        assertEquals(MARK, SecretValueScrubber.scrubDeep(SECRET, List.of("tok-aaaa", SECRET), MARK));
    }

    /** A typed value that has to come back as its own type. */
    public static class Holder {
        public String header;
        public List<String> args;
        public Map<String, Object> data;
    }

    @Test
    @DisplayName("scrubTyped returns a scrubbed copy of the same type, or null when clean")
    void typed() {
        var holder = new Holder();
        holder.header = "Bearer " + SECRET;
        holder.args = List.of("keep");

        Holder cleaned = SecretValueScrubber.scrubTyped(holder, Holder.class, List.of(SECRET), MARK);

        assertEquals("Bearer " + MARK, cleaned.header);
        assertEquals(List.of("keep"), cleaned.args);
        assertEquals("Bearer " + SECRET, holder.header, "the original is not mutated");
        holder.header = "clean";
        assertNull(SecretValueScrubber.scrubTyped(holder, Holder.class, List.of(SECRET), MARK));
    }

    @Test
    @DisplayName("scrubTyped never renames a field: a secret equal to part of a field name cannot delete that field")
    void typedKeepsFieldNames() {
        var call = new PendingToolCallBatch.PendingToolCall();
        call.setCallId("call-1");
        call.setToolName("transferFunds");
        call.setArgumentsRaw("{\"amount\":250}");
        call.setArgumentsRedacted("{\"amount\":250}");
        call.setRequestFingerprint("fp-1");
        var rule = new ToolApprovalsConfig.ApprovalRule();
        rule.setMatch("http.post:*");
        var batch = new PendingToolCallBatch();
        batch.setCalls(List.of(call));
        batch.setEffectiveRule(rule);
        // Context values a client flagged secret, chosen to match field names.
        batch.getCalls().getFirst().setToolName("transferFunds with Redacted");

        var cleaned = SecretValueScrubber.scrubTyped(batch, PendingToolCallBatch.class,
                List.of("Redacted", "effectiveRule", "requestFingerprint"), MARK);

        var cleanedCall = cleaned.getCalls().getFirst();
        assertEquals("{\"amount\":250}", cleanedCall.getArgumentsRedacted(), "argumentsRedacted must survive");
        assertEquals("fp-1", cleanedCall.getRequestFingerprint(), "requestFingerprint must survive");
        assertEquals("http.post:*", cleaned.getEffectiveRule().getMatch(), "effectiveRule must survive");
        assertEquals("transferFunds with " + MARK, cleanedCall.getToolName(), "values are still scrubbed");
    }

    @Test
    @DisplayName("scrubTyped redacts a secret held only in a nested map key, and still keeps field names")
    void typedScrubsDataKeys() {
        var holder = new Holder();
        holder.header = "clean";
        holder.data = Map.of("outer", Map.of(SECRET, "v"));

        Holder cleaned = SecretValueScrubber.scrubTyped(holder, Holder.class, List.of(SECRET, "header"), MARK);

        assertEquals(Map.of("outer", Map.of(MARK, "v")), cleaned.data);
        assertEquals("clean", cleaned.header, "a secret equal to a field name does not rename the field");
    }

    @Test
    @DisplayName("scrubTyped scrubs the keys of JSON embedded in a string value, as a raw-arguments string needs")
    void typedScrubsKeysOfEmbeddedJson() {
        var holder = new Holder();
        holder.header = "{\"headers\":{\"X-Key-" + SECRET + "\":\"1\"},\"note\":\"" + SECRET + "\"}";

        Holder cleaned = SecretValueScrubber.scrubTyped(holder, Holder.class, List.of(SECRET), MARK);

        assertEquals("{\"headers\":{\"X-Key-" + MARK + "\":\"1\"},\"note\":\"" + MARK + "\"}", cleaned.header);
    }

    @Test
    @DisplayName("null and empty plaintexts are ignored instead of expanding every string")
    void emptyPlaintexts() {
        assertNull(SecretValueScrubber.scrubValue("abc", "", MARK));
        assertNull(SecretValueScrubber.scrubValue("abc", null, MARK));
        assertNull(SecretValueScrubber.scrubAll("abc", Arrays.asList("", null), MARK));
        assertEquals("x " + MARK, SecretValueScrubber.scrubDeep("x " + SECRET, Arrays.asList("", null, SECRET), MARK));
    }

    @Test
    @DisplayName("collectPlaintexts walks lists and maps and keeps scalar string forms")
    void collect() {
        Set<String> found = new LinkedHashSet<>();

        SecretValueScrubber.collectPlaintexts(Map.of("a", List.of(SECRET, 12345678L), "b", true), found);

        assertEquals(Set.of(SECRET, "12345678", "true"), found);
    }

    @Test
    @DisplayName("S4: exact values replace a string or number that IS the value, never a substring")
    void exactValues() {
        Object cleaned = SecretValueScrubber.scrubDeepExact(Map.of("pin", "4711", "code", 4711, "note", "order 14711", "list", List.of("4711", "x")),
                List.of("4711"), "<p>");

        @SuppressWarnings("unchecked")
        var map = (Map<String, Object>) cleaned;
        assertEquals("<p>", map.get("pin"));
        assertEquals("<p>", map.get("code"));
        assertEquals("order 14711", map.get("note"));
        assertEquals(List.of("<p>", "x"), map.get("list"));
        assertNull(SecretValueScrubber.scrubDeepExact("order 14711", List.of("4711"), "<p>"), "no whole-value match, nothing to do");
    }

    @Test
    @DisplayName("S4: exact mode never renames a map key, like the whole-token mode — only values")
    void exactModeKeepsMapKeys() {
        assertNull(SecretValueScrubber.scrubDeepExact(Map.of("4711", "pin", "code-4711", "kept"), List.of("4711"), "<p>"));
        assertEquals(Map.of("4711", "<p>"), SecretValueScrubber.scrubDeepExact(Map.of("4711", "4711"), List.of("4711"), "<p>"));
    }

    @Test
    @DisplayName("S4: an exact value inside serialized JSON text is replaced, nested serialized JSON included")
    void exactValueInsideJsonText() {
        Object cleaned = SecretValueScrubber.scrubDeepExact(Map.of("argumentsRaw", "{\"pin\":\"4711\",\"note\":\"order 14711\"}",
                "transcript", "[{\"arguments\":\"{\\\"pin\\\":4711}\"}]"), List.of("4711"), "<p>");

        @SuppressWarnings("unchecked")
        var map = (Map<String, Object>) cleaned;
        assertEquals("{\"pin\":\"<p>\",\"note\":\"order 14711\"}", map.get("argumentsRaw"));
        assertEquals("[{\"arguments\":\"{\\\"pin\\\":\\\"<p>\\\"}\"}]", map.get("transcript"));
    }

    @Test
    @DisplayName("S4: text that only looks like JSON, or JSON without the value, is left alone")
    void jsonLookalikes() {
        assertNull(SecretValueScrubber.scrubDeepExact("{not json 4711}", List.of("4711"), "<p>"));
        assertNull(SecretValueScrubber.scrubDeepExact("{\"note\":\"order 14711\"}", List.of("4711"), "<p>"));
    }

    @Test
    @DisplayName("keeping references: a vault reference survives even when the plaintext occurs in it; keys are never renamed")
    void keepingReferences() {
        Object cleaned = SecretValueScrubber.scrubDeepKeepingReferences(Map.of("cessTokenKey", "${vault:agent.u1.n1.accessToken}",
                "echo", "sent cessToken and ${eddivault:x.accessToken} then cessToken"), List.of("cessToken"), "<p>");

        @SuppressWarnings("unchecked")
        var map = (Map<String, Object>) cleaned;
        assertEquals(Set.of("cessTokenKey", "echo"), map.keySet());
        assertEquals("${vault:agent.u1.n1.accessToken}", map.get("cessTokenKey"));
        assertEquals("sent <p> and ${eddivault:x.accessToken} then <p>", map.get("echo"));
        assertNull(SecretValueScrubber.scrubDeepKeepingReferences("${vault:a.cessToken}", List.of("cessToken"), "<p>"));
    }

    @Test
    @DisplayName("an unterminated reference opening is scrubbed like plain text, and the scan stays linear")
    void keepingReferencesUnterminatedOpenings() {
        assertEquals("<p> ${vault:x.cessToken} ${vault:<p>",
                SecretValueScrubber.scrubDeepKeepingReferences("cessToken ${vault:x.cessToken} ${vault:cessToken", List.of("cessToken"),
                        "<p>"));

        String hostile = "${vault:".repeat(200_000) + "cessToken";
        String cleaned = assertTimeoutPreemptively(Duration.ofSeconds(5),
                () -> (String) SecretValueScrubber.scrubDeepKeepingReferences(hostile, List.of("cessToken"), "<p>"));
        assertEquals("${vault:".repeat(200_000) + "<p>", cleaned);
    }

    @Test
    @DisplayName("substring mode finds a secret with JSON-escaped characters inside serialized JSON arguments")
    void substringModeFindsAJsonEscapedSecret() {
        String secret = "pa\"ss\\word-1234";
        // As a tool call's serialized arguments carry it: quote and backslash escaped.
        String arguments = "{\"password\":\"pa\\\"ss\\\\word-1234\",\"user\":\"bob\"}";

        Object cleaned = SecretValueScrubber.scrubAll(arguments, List.of(secret), "<secret>");

        assertEquals("{\"password\":\"<secret>\",\"user\":\"bob\"}", cleaned);
    }

    @Test
    @DisplayName("whole-token mode finds a JSON-escaped secret inside serialized JSON too")
    void wholeTokenModeFindsAJsonEscapedSecret() {
        String secret = "a\"b";
        String arguments = "{\"pin\":\"a\\\"b\"}";

        Object cleaned = SecretValueScrubber.scrubDeepTokens(arguments, List.of(secret), "<secret>");

        assertEquals("{\"pin\":\"<secret>\"}", cleaned);
    }
}
