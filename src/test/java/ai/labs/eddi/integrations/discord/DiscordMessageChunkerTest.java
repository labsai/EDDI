/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("DiscordMessageChunker")
class DiscordMessageChunkerTest {

    @Test
    void shortTextIsOneChunk() {
        assertEquals(List.of("hello"), DiscordMessageChunker.chunk("hello"));
        assertEquals(List.of(), DiscordMessageChunker.chunk(" "));
        assertEquals(List.of(), DiscordMessageChunker.chunk(null));
    }

    @Test
    void exactlyTheLimitIsOneChunk() {
        String text = "a".repeat(2000);
        assertEquals(List.of(text), DiscordMessageChunker.chunk(text));
    }

    @Test
    void everyChunkFitsTheLimit() {
        String text = ("line of text number x\n").repeat(400);
        List<String> chunks = DiscordMessageChunker.chunk(text);
        assertTrue(chunks.size() > 1);
        chunks.forEach(c -> assertTrue(c.length() <= 2000, "chunk of " + c.length()));
        assertEquals(text.replace("\n", ""), String.join("", chunks).replace("\n", ""));
    }

    @Test
    @DisplayName("splits at the last line break that fits")
    void splitsOnLineBreaks() {
        String first = "a".repeat(1500);
        String second = "b".repeat(1000);
        List<String> chunks = DiscordMessageChunker.chunk(first + "\n" + second);
        assertEquals(List.of(first, second), chunks);
    }

    @Test
    void fallsBackToSpacesThenAHardCut() {
        String words = ("word ").repeat(500);
        DiscordMessageChunker.chunk(words).forEach(c -> assertFalse(c.endsWith("wor"), c));
        String solid = "x".repeat(4500);
        List<String> chunks = DiscordMessageChunker.chunk(solid);
        chunks.forEach(c -> assertTrue(c.length() <= 2000));
        assertEquals(solid, String.join("", chunks));
    }

    @Test
    @DisplayName("never splits a surrogate pair")
    void keepsSurrogatePairs() {
        // One leading char puts every pair across an even cut point.
        String text = "a" + "😀".repeat(1500);
        for (String chunk : DiscordMessageChunker.chunk(text)) {
            assertFalse(Character.isLowSurrogate(chunk.charAt(0)));
            assertFalse(Character.isHighSurrogate(chunk.charAt(chunk.length() - 1)));
        }
    }

    @Test
    @DisplayName("a code block cut in two is closed and reopened with its language")
    void reopensCodeFences() {
        StringBuilder code = new StringBuilder("Here:\n```java\n");
        for (int i = 0; i < 200; i++) {
            code.append("int value").append(i).append(" = ").append(i).append(";\n");
        }
        code.append("```\nDone.");
        List<String> chunks = DiscordMessageChunker.chunk(code.toString());
        assertTrue(chunks.size() > 1);
        for (String chunk : chunks) {
            assertTrue(chunk.length() <= 2000);
            assertEquals(null, DiscordMessageChunker.openFenceAtEnd(chunk), "unbalanced fence in: " + chunk);
        }
        assertTrue(chunks.get(1).startsWith("```java\n"));
        assertTrue(chunks.getLast().endsWith("Done."));
    }

    @Test
    void openFenceDetection() {
        assertEquals(null, DiscordMessageChunker.openFenceAtEnd("```\na\n```"));
        assertEquals("", DiscordMessageChunker.openFenceAtEnd("```\na"));
        assertEquals("py", DiscordMessageChunker.openFenceAtEnd("x\n```py\na"));
        assertEquals("", DiscordMessageChunker.openFenceAtEnd("```" + "x".repeat(40) + "\na"));
    }

    @Test
    void backticksContinuingACutLineDoNotOpenAFence() {
        // the hard cut lands right before the backticks, which then start the next
        // piece
        String text = "a".repeat(1996) + "```java\n" + "b".repeat(2100);
        var chunks = DiscordMessageChunker.chunk(text);
        assertTrue(chunks.size() >= 3);
        for (String chunk : chunks) {
            assertTrue(chunk.length() <= 2000);
            assertTrue(!chunk.endsWith("\n```") && !chunk.startsWith("```java\n"), "a fence was invented around prose");
        }
        assertEquals("a".repeat(1996), chunks.get(0));
        assertTrue(chunks.get(1).startsWith("```java"), chunks.get(1));
    }

    @Test
    void aRealFenceIsStillReopenedAfterAMidLineCut() {
        String text = "```java\n" + "x ".repeat(1500) + "\n```";
        var chunks = DiscordMessageChunker.chunk(text);
        assertTrue(chunks.size() >= 2);
        assertTrue(chunks.get(1).startsWith("```java\n"));
    }

    @Test
    @DisplayName("a run of line breaks never becomes a whitespace-only message, and the text after it still arrives")
    void noChunkIsBlank() {
        String text = "start" + "\n".repeat(5000) + "end";
        List<String> chunks = DiscordMessageChunker.chunk(text);
        chunks.forEach(c -> assertFalse(c.isBlank(), "blank chunk"));
        assertTrue(chunks.stream().anyMatch(c -> c.contains("start")));
        assertTrue(chunks.get(chunks.size() - 1).endsWith("end"));
    }

    @Test
    @DisplayName("a source line that starts like a closing fence but continues is not a closing fence")
    void aPartialSourceLineIsNotAClosingFence() {
        assertEquals("java", DiscordMessageChunker.openFenceAtEnd("```java\ncode\n```\t", -1, false));
        assertNull(DiscordMessageChunker.openFenceAtEnd("```java\ncode\n```", -1, true), "a cut exactly at the fence's newline still closes it");
    }

    @Test
    @DisplayName("a closing fence whose trailing whitespace spans a cut still closes the block")
    void closingFenceWithWhitespaceAcrossACut() {
        String text = "```java\ncode\n```" + "\t".repeat(2100) + "\nDone.";
        List<String> chunks = DiscordMessageChunker.chunk(text);
        String last = chunks.get(chunks.size() - 1);
        assertEquals("Done.", last, "text after the closed fence must not be reopened inside a code block");
    }

    @Test
    @DisplayName("whitespace that ends a long line inside a code fence is kept, not dropped at the cut")
    void whitespaceInsideAFenceSurvivesACut() {
        int tabs = 5000;
        String text = "```\n" + "a".repeat(1900) + "\t".repeat(tabs) + "\nmore\n```";
        List<String> chunks = DiscordMessageChunker.chunk(text);
        long kept = chunks.stream().mapToLong(c -> c.chars().filter(ch -> ch == '\t').count()).sum();
        assertEquals(tabs, kept, "every tab of the code line reaches Discord");
        chunks.forEach(c -> assertNull(DiscordMessageChunker.openFenceAtEnd(c), "unbalanced fence in a chunk"));
    }
}
