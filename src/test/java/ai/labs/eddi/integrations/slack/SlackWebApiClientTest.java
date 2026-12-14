/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.slack;

import ai.labs.eddi.engine.httpclient.outbound.ScriptedEngine;
import ai.labs.eddi.engine.httpclient.outbound.TestOutbound;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for {@link SlackWebApiClient}.
 * <p>
 * These tests verify the constructor, graceful handling of non-retryable API
 * responses, and the Markdown→mrkdwn converter. Slack is a scripted engine
 * behind the real outbound facade answering {@code ok:false}, so nothing here
 * touches the network: a run without network access used to pass on the
 * transport-failure path instead of the {@code ok:false} one.
 */
class SlackWebApiClientTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private ScriptedEngine slack;
    private SlackWebApiClient client;

    @BeforeEach
    void setUp() {
        // What Slack answers for a bad token: HTTP 200 with ok:false.
        slack = new ScriptedEngine().respond(200, "{\"ok\":false,\"error\":\"invalid_auth\"}");
        client = new SlackWebApiClient(objectMapper, TestOutbound.facade(slack));
    }

    /** The JSON body of the request Slack received. */
    private JsonNode sentBody() throws Exception {
        return objectMapper.readTree(slack.lastHop().body());
    }

    @Test
    void postBlocksMessage_defaultLeavesUnfurlingToSlack() throws Exception {
        client.postBlocksMessage("Bearer xoxb-invalid", "C0123", null, List.of(), "fallback");
        assertFalse(sentBody().has("unfurl_links"));
        assertFalse(sentBody().has("unfurl_media"));
    }

    @Test
    void postBlocksMessage_unfurlOff_setsBothFlags() throws Exception {
        client.postBlocksMessage("Bearer xoxb-invalid", "C0123", null, List.of(), "fallback", false);
        assertFalse(sentBody().path("unfurl_links").asBoolean(true));
        assertFalse(sentBody().path("unfurl_media").asBoolean(true));
        assertTrue(sentBody().has("unfurl_links"), "present and false, not merely absent");
    }

    @Test
    void workspaceOf_isBoundedByTheAcknowledgmentBudget() {
        client.workspaceOf("Bearer xoxb-invalid");

        assertEquals(SlackWebApiClient.WORKSPACE_LOOKUP_TIMEOUT, slack.lastHop().hopTimeout());
        assertTrue(SlackWebApiClient.WORKSPACE_LOOKUP_TIMEOUT.compareTo(Duration.ofSeconds(3)) < 0);
    }

    @Test
    void postMessage_keepsTheDefaultTimeout() {
        client.postMessage("Bearer xoxb-invalid", "C0123", null, "hi");

        assertNotEquals(SlackWebApiClient.WORKSPACE_LOOKUP_TIMEOUT, slack.lastHop().hopTimeout());
    }

    @Test
    void constructor_createsInstance() {
        assertNotNull(client);
    }

    @Test
    void postMessage_invalidToken_returnsNull() throws Exception {
        // Slack returns HTTP 200 + ok:false for invalid tokens — non-retryable,
        // should return null without throwing
        String result = client.postMessage("Bearer xoxb-invalid", "C0123", null, "test message");
        assertNull(result);
        assertEquals("https://slack.com/api/chat.postMessage", slack.lastHop().uri().toString());
        assertEquals("C0123", sentBody().path("channel").asText());
    }

    @Test
    void postMessage_withThreadTs_returnsNull() throws Exception {
        // Invalid token + thread_ts — verifies thread_ts is included without error
        String result = client.postMessage("Bearer xoxb-invalid", "C0123", "12345.000", "test");
        assertNull(result);
        assertEquals("12345.000", sentBody().path("thread_ts").asText());
    }

    @Test
    void postMessage_specialCharacters_noSerializationError() throws Exception {
        // Special chars (control chars, unicode) should be properly escaped by
        // Jackson — the call should reach the API without JSON serialization errors
        String textWithSpecials = "He said \"hello\"\npath\\file\ttab\u0000null";
        String result = client.postMessage("Bearer xoxb-invalid", "C0123", null, textWithSpecials);
        assertNull(result); // API rejects, but no crash
        assertEquals(textWithSpecials, sentBody().path("text").asText(), "the text must arrive intact, escaped as JSON");
    }

    @Test
    void postMessage_nullText_noNPE() {
        // Null text should be serialized by Jackson as JSON null — should not NPE
        String result = client.postMessage("Bearer xoxb-invalid", "C0123", null, null);
        assertNull(result);
    }

    @Test
    void postMessage_emptyText_returnsNull() {
        String result = client.postMessage("Bearer xoxb-invalid", "C0123", null, "");
        assertNull(result);
    }

    @Test
    void postMessage_longMessage_returnsNull() {
        String longText = "a".repeat(10_000);
        String result = client.postMessage("Bearer xoxb-invalid", "C0123", null, longText);
        assertNull(result);
    }

    // ─── convertMarkdownToSlackMrkdwn ───

    @Test
    void mrkdwn_null_returnsNull() {
        assertNull(SlackWebApiClient.convertMarkdownToSlackMrkdwn(null));
    }

    @Test
    void mrkdwn_empty_returnsEmpty() {
        assertEquals("", SlackWebApiClient.convertMarkdownToSlackMrkdwn(""));
    }

    @Test
    void mrkdwn_bold_converts() {
        assertEquals("This is *bold* text",
                SlackWebApiClient.convertMarkdownToSlackMrkdwn("This is **bold** text"));
    }

    @Test
    void mrkdwn_multipleBold_allConverted() {
        assertEquals("*first* and *second*",
                SlackWebApiClient.convertMarkdownToSlackMrkdwn("**first** and **second**"));
    }

    @Test
    void mrkdwn_heading_h1_convertsToBold() {
        assertEquals("*My Heading*",
                SlackWebApiClient.convertMarkdownToSlackMrkdwn("# My Heading"));
    }

    @Test
    void mrkdwn_heading_h3_convertsToBold() {
        assertEquals("*Sub Section*",
                SlackWebApiClient.convertMarkdownToSlackMrkdwn("### Sub Section"));
    }

    @Test
    void mrkdwn_strikethrough_converts() {
        assertEquals("This is ~deleted~ text",
                SlackWebApiClient.convertMarkdownToSlackMrkdwn("This is ~~deleted~~ text"));
    }

    @Test
    void mrkdwn_horizontalRule_convertsToUnicodeLine() {
        String result = SlackWebApiClient.convertMarkdownToSlackMrkdwn("---");
        assertTrue(result.contains("───"));
    }

    @Test
    void mrkdwn_horizontalRule_asterisks() {
        String result = SlackWebApiClient.convertMarkdownToSlackMrkdwn("***");
        assertTrue(result.contains("───"));
    }

    @Test
    void mrkdwn_codeBlock_preserved() {
        String input = "```java\nSystem.out.println(\"hello\");\n```";
        String result = SlackWebApiClient.convertMarkdownToSlackMrkdwn(input);
        // Code blocks should not have their content converted
        assertTrue(result.contains("System.out.println(\"hello\");"));
        assertTrue(result.contains("```java"));
    }

    @Test
    void mrkdwn_codeBlock_boldNotConverted() {
        String input = "```\n**not bold inside code**\n```";
        String result = SlackWebApiClient.convertMarkdownToSlackMrkdwn(input);
        // Bold inside code should NOT be converted
        assertTrue(result.contains("**not bold inside code**"));
    }

    @Test
    void mrkdwn_table_wrappedInCodeBlock() {
        String input = "| Col A | Col B |\n|---|---|\n| val1 | val2 |";
        String result = SlackWebApiClient.convertMarkdownToSlackMrkdwn(input);
        // Table should be wrapped in ``` for monospace display
        assertTrue(result.startsWith("```"));
        assertTrue(result.contains("val1"));
        // Separator row should be removed
        assertFalse(result.contains("|---|"));
    }

    @Test
    void mrkdwn_table_boldInTableRemoved() {
        String input = "| **Header** | Value |\n|---|---|\n| data | more |";
        String result = SlackWebApiClient.convertMarkdownToSlackMrkdwn(input);
        // Bold markers should be stripped inside tables
        assertTrue(result.contains("Header") && !result.contains("**Header**"));
    }

    @Test
    void mrkdwn_mixedContent_allConverted() {
        String input = "# Title\n\nSome **bold** text with ~~strike~~.\n\n---\n\nA paragraph.";
        String result = SlackWebApiClient.convertMarkdownToSlackMrkdwn(input);
        assertTrue(result.contains("*Title*"));
        assertTrue(result.contains("*bold*"));
        assertTrue(result.contains("~strike~"));
        assertTrue(result.contains("───"));
        assertTrue(result.contains("A paragraph."));
    }

    @Test
    void mrkdwn_plainText_unchanged() {
        assertEquals("Just a normal sentence.",
                SlackWebApiClient.convertMarkdownToSlackMrkdwn("Just a normal sentence."));
    }

    @Test
    void mrkdwn_inlineCode_preserved() {
        // Inline code should pass through unchanged
        assertEquals("Use `git status` to check",
                SlackWebApiClient.convertMarkdownToSlackMrkdwn("Use `git status` to check"));
    }

    @Test
    void mrkdwn_bulletList_preserved() {
        String input = "- item 1\n- item 2";
        String result = SlackWebApiClient.convertMarkdownToSlackMrkdwn(input);
        assertTrue(result.contains("- item 1"));
        assertTrue(result.contains("- item 2"));
    }

    @Test
    void mrkdwn_blockquote_preserved() {
        String input = "> This is a quote";
        assertEquals("> This is a quote",
                SlackWebApiClient.convertMarkdownToSlackMrkdwn(input));
    }

    @Test
    void mrkdwn_emoji_preserved() {
        assertEquals("🟢 Done ✅",
                SlackWebApiClient.convertMarkdownToSlackMrkdwn("🟢 Done ✅"));
    }

    @Test
    void mrkdwn_tableFollowedByCodeBlock_closesTableFence() {
        String input = "| A | B |\n|---|---|\n| 1 | 2 |\n```python\nprint('hi')\n```";
        String result = SlackWebApiClient.convertMarkdownToSlackMrkdwn(input);
        // Table should be wrapped in its own ``` block, closed before the real code
        // block
        // Count ``` occurrences — should be even (balanced)
        long fenceCount = result.lines().filter(l -> l.trim().startsWith("```")).count();
        assertEquals(0, fenceCount % 2, "Fences must be balanced, got " + fenceCount + " in:\n" + result);
        assertTrue(result.contains("print('hi')"), "Code block content should be preserved");
    }
}
