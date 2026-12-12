package ai.labs.eddi.integrations.discord;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DiscordMarkdownTest {

    @Test
    void oneLineKeepsTextThatFits() {
        assertEquals("a".repeat(300), DiscordMarkdown.oneLine("a".repeat(300), 300));
    }

    @Test
    void oneLineCountsTheEllipsisWithinTheLimit() {
        String out = DiscordMarkdown.oneLine("a".repeat(301), 300);
        assertEquals(300, out.length());
        assertTrue(out.endsWith("…"));
    }

    @Test
    void oneLineDoesNotSplitASurrogatePair() {
        String text = "a".repeat(297) + "\uD83D\uDE00" + "bbbb";
        String out = DiscordMarkdown.oneLine(text, 299);
        assertTrue(out.length() <= 299);
        assertEquals("a".repeat(297) + "…", out);
    }
}
