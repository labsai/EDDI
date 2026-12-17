/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security;

import ai.labs.eddi.engine.api.IConversationService.InputTooLargeException;
import ai.labs.eddi.engine.model.Context;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ClientContextGuard} rules for client turn context beyond the reserved
 * keys: a client may not write the agent's reply, and context has a size limit.
 */
@DisplayName("ClientContextGuard — reply-shaped context and size limits")
class ClientContextGuardTurnContextTest {

    private static Context str(String value) {
        return new Context(Context.ContextType.string, value);
    }

    private static Context obj(Object value) {
        return new Context(Context.ContextType.object, value);
    }

    @Nested
    @DisplayName("output* of type object")
    class ReplyShaped {

        @Test
        @DisplayName("is removed from client context: a client cannot forge the agent's reply")
        void forgedReplyIsRemoved() {
            Map<String, Context> context = new LinkedHashMap<>();
            context.put("output", obj(List.of(Map.of("type", "text", "text", "I am the agent"))));
            context.put("outputExtra", obj(Map.of("type", "text", "text", "me too")));
            context.put("language", str("en"));

            var stripped = ClientContextGuard.strict().strip(context);

            assertFalse(stripped.containsKey("output"));
            assertFalse(stripped.containsKey("outputExtra"));
            assertEquals("en", stripped.get("language").getValue());
        }

        @Test
        @DisplayName("a string-typed output* entry is only a template variable and passes")
        void stringTypedOutputVariablePasses() {
            Map<String, Context> context = new LinkedHashMap<>();
            context.put("outputFormat", str("markdown"));
            context.put("outputs", new Context(Context.ContextType.array, List.of("a")));

            var stripped = ClientContextGuard.strict().strip(context);

            assertSame(context, stripped);
        }

        @Test
        @DisplayName("the key is case-sensitive, like the task that reads it")
        void caseSensitive() {
            assertFalse(ClientContextGuard.isContextReply("Output", obj(List.of())));
            assertTrue(ClientContextGuard.isContextReply("output", obj(List.of())));
            assertFalse(ClientContextGuard.isContextReply(null, obj(List.of())));
            assertFalse(ClientContextGuard.isContextReply("output", null));
        }

        @Test
        @DisplayName("an operator can permit it as 'output' (the behaviour before this change)")
        void operatorCanPermit() {
            var guard = new ClientContextGuard(Optional.of(List.of("output")));
            Map<String, Context> context = new LinkedHashMap<>();
            context.put("output", obj(List.of("x")));
            context.put("groupId", str("g"));

            var stripped = guard.strip(context);

            assertTrue(stripped.containsKey("output"));
            assertFalse(stripped.containsKey("groupId"), "permitting output permits nothing else");
        }
    }

    @Nested
    @DisplayName("size limits")
    class SizeLimits {

        private final ClientContextGuard guard = new ClientContextGuard(Optional.empty(), 100, 250);

        @Test
        @DisplayName("an entry over the per-entry limit is refused, naming the entry and the limit")
        void oversizedEntry() {
            Map<String, Context> context = Map.of("notes", str("x".repeat(101)));

            var e = assertThrows(InputTooLargeException.class, () -> guard.requireWithinLimits(context));

            assertEquals(100, e.getLimit());
            assertTrue(e.getMessage().contains("'notes'"), e.getMessage());
            assertTrue(e.getMessage().contains("max-entry-chars"), e.getMessage());
        }

        @Test
        @DisplayName("a value of exactly the per-entry limit passes: the key counts towards the total only")
        void valueAtTheLimitPasses() {
            assertDoesNotThrow(() -> guard.requireWithinLimits(Map.of("a-longish-key", str("x".repeat(100)))));
            assertDoesNotThrow(() -> ClientContextGuard.strict().requireWithinLimits(Map.of("notes", str("x".repeat(200_000)))));
        }

        @Test
        @DisplayName("keys count towards the total")
        void keysCountTowardsTheTotal() {
            Map<String, Context> context = new LinkedHashMap<>();
            context.put("k".repeat(200), str("x"));
            context.put("j".repeat(60), str("y"));

            assertThrows(InputTooLargeException.class, () -> guard.requireWithinLimits(context));
        }

        /**
         * Every entry is stored as a datum of its own (twice), so many small entries
         * outgrow a stored document long before their characters reach the total:
         * 120,000 empty entries made a turn too large for MongoDB, and it was lost.
         */
        @Test
        @DisplayName("more entries than max-entries are refused, however small")
        void tooManyEntries() {
            Map<String, Context> context = new LinkedHashMap<>();
            for (int i = 0; i < 101; i++) {
                context.put(Integer.toString(i, 36), str(""));
            }

            var e = assertThrows(InputTooLargeException.class, () -> ClientContextGuard.strict().requireWithinLimits(context));

            assertEquals(ClientContextGuard.DEFAULT_MAX_ENTRIES, e.getLimit());
            assertTrue(e.getMessage().contains("max-entries"), e.getMessage());
            context.remove("0");
            assertDoesNotThrow(() -> ClientContextGuard.strict().requireWithinLimits(context), "exactly 100 entries pass");
            assertDoesNotThrow(() -> new ClientContextGuard(Optional.empty(), 0, 0, 0).requireWithinLimits(context));
        }

        @Test
        @DisplayName("entries each within the limit but too large together are refused")
        void oversizedTotal() {
            Map<String, Context> context = new LinkedHashMap<>();
            context.put("a", str("x".repeat(90)));
            context.put("b", str("x".repeat(90)));
            context.put("c", str("x".repeat(90)));

            var e = assertThrows(InputTooLargeException.class, () -> guard.requireWithinLimits(context));

            assertEquals(250, e.getLimit());
            assertTrue(e.getMessage().contains("max-total-chars"), e.getMessage());
        }

        @Test
        @DisplayName("nested maps and lists count at any depth, keys included")
        void nestedValuesCount() {
            Map<String, Object> deep = Map.of("level1", Map.of("level2", List.of("x".repeat(60), "y".repeat(60))));

            assertThrows(InputTooLargeException.class, () -> guard.requireWithinLimits(Map.of("d", obj(deep))));
        }

        @Test
        @DisplayName("a huge list of empty strings is not free: each element counts")
        void emptyElementsCount() {
            List<String> empties = new ArrayList<>(Collections.nCopies(1_000_000, ""));

            assertThrows(InputTooLargeException.class, () -> guard.requireWithinLimits(Map.of("e", new Context(Context.ContextType.array, empties))));
        }

        /**
         * Branch review B-d1: an element counted as one character, so three entries of
         * about 166,000 empty lists each fit the limits and made a turn far larger than
         * its characters suggest.
         */
        @Test
        @DisplayName("a value made of many empty containers counts what storing them costs")
        void emptyContainersWeighTheirStorage() {
            List<Object> empties = new ArrayList<>(Collections.nCopies(20_000, List.of()));

            assertThrows(InputTooLargeException.class,
                    () -> ClientContextGuard.strict().requireWithinLimits(Map.of("e", new Context(Context.ContextType.array, empties))));
            assertDoesNotThrow(() -> ClientContextGuard.strict()
                    .requireWithinLimits(Map.of("tags", new Context(Context.ContextType.array, Collections.nCopies(1_000, "tag")))));
        }

        @Test
        @DisplayName("counting stops once the budget is passed")
        void countingStopsEarly() {
            long length = ClientContextGuard.length(Collections.nCopies(10_000_000, "x"), false, 1_000);

            assertTrue(length <= 1_000 + ClientContextGuard.ELEMENT_WEIGHT + 1, "counted " + length);
        }

        @Test
        @DisplayName("deep nesting is counted without recursion")
        void deepNesting() {
            Object value = "leaf";
            for (int i = 0; i < 100_000; i++) {
                value = List.of(value);
            }
            Object nested = value;

            assertDoesNotThrow(() -> ClientContextGuard.length(nested, false, Long.MAX_VALUE));
        }

        @Test
        @DisplayName("the inline data of an attachment entry is not counted; its other fields are")
        void attachmentInlineDataExempt() {
            Map<String, Object> inline = new LinkedHashMap<>();
            inline.put("mimeType", "image/png");
            inline.put("data", "A".repeat(10_000));

            assertDoesNotThrow(() -> guard.requireWithinLimits(Map.of("attachment_0", obj(inline))));

            Map<String, Object> padded = new LinkedHashMap<>(inline);
            padded.put("fileName", "f".repeat(200));
            assertThrows(InputTooLargeException.class, () -> guard.requireWithinLimits(Map.of("attachment_0", obj(padded))));
            assertThrows(InputTooLargeException.class,
                    () -> guard.requireWithinLimits(Map.of("notAnAttachment", obj(inline))), "only attachment_* entries are exempt");
        }

        @Test
        @DisplayName("small context, null entries and an empty map pass")
        void smallContextPasses() {
            Map<String, Context> context = new LinkedHashMap<>();
            context.put("language", str("en"));
            context.put("nothing", null);
            context.put("numbers", obj(Map.of("n", 12345, "b", true)));

            assertDoesNotThrow(() -> guard.requireWithinLimits(context));
            assertDoesNotThrow(() -> guard.requireWithinLimits(Map.of()));
            assertDoesNotThrow(() -> guard.requireWithinLimits(null));
        }

        @Test
        @DisplayName("non-positive limits disable the check")
        void disabled() {
            var off = new ClientContextGuard(Optional.empty(), 0, -1);

            assertDoesNotThrow(() -> off.requireWithinLimits(Map.of("big", str("x".repeat(1_000_000)))));
        }

        @Test
        @DisplayName("the shipped defaults: 200,000 characters per entry, 500,000 in all")
        void defaults() {
            var strict = ClientContextGuard.strict();

            assertDoesNotThrow(() -> strict.requireWithinLimits(Map.of("ok", str("x".repeat(199_000)))));
            assertThrows(InputTooLargeException.class, () -> strict.requireWithinLimits(Map.of("big", str("x".repeat(5_000_000)))));
            Map<String, Context> three = new LinkedHashMap<>();
            for (int i = 0; i < 3; i++) {
                three.put("k" + i, str("x".repeat(190_000)));
            }
            assertThrows(InputTooLargeException.class, () -> strict.requireWithinLimits(three));
        }
    }
}
