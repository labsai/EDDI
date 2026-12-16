/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("McpToolProviderManager.redactedMessage — URLs in a failure message")
class McpToolProviderManagerRedactionTest {

    @Test
    @DisplayName("a URL under the limit has its credential parameter reduced")
    void shortUrl() {
        String message = McpToolProviderManager
                .redactedMessage(new RuntimeException("connect failed: https://host.example/mcp?access_token=SECRET1 refused"));

        assertFalse(message.contains("SECRET1"), message);
        assertTrue(message.startsWith("connect failed: "), message);
        assertTrue(message.endsWith(" refused"), message);
    }

    @Test
    @DisplayName("a URL longer than the limit is replaced whole, with no credential tail")
    void longUrlIsReplacedWhole() {
        String url = "https://host.example/mcp?padding=" + "x".repeat(2100) + "&access_token=SECRET2";
        String message = McpToolProviderManager.redactedMessage(new RuntimeException("connect failed: " + url + " refused"));

        assertFalse(message.contains("SECRET2"), message);
        assertFalse(message.contains("xxxx"), message);
        assertEquals("connect failed: " + McpToolProviderManager.LONG_URL_REDACTED + " refused", message);
    }

    @Test
    @DisplayName("an apostrophe in the URL path does not end the match before the credential parameter")
    void apostropheInPathKeepsRedacting() {
        String message = McpToolProviderManager
                .redactedMessage(new RuntimeException("connect failed: https://host.example/o'hare/mcp?access_token=SECRET3 refused"));

        assertFalse(message.contains("SECRET3"), message);
        assertTrue(message.startsWith("connect failed: "), message);
    }
}
