/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools;

import java.util.List;
import ai.labs.eddi.secrets.ResolvedCredentials;
import ai.labs.eddi.connections.ConnectionException;
import dev.langchain4j.mcp.client.McpApplicationErrorException;
import dev.langchain4j.mcp.client.McpException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.ExecutionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An MCP server's own {@code isError: true} text reaches the model (rt681 llm
 * F1): it was reported as "failed with an internal error … Do not retry", so
 * the model could not correct its arguments.
 */
class ToolExecutionServiceMcpErrorTest {

    private static final String SERVER_TEXT = "{\"error\":\"Failed to read conversation: No conversation found! (conversationId=0000000000000000000000ab)\"}";

    @Test
    void anMcpErrorResultIsPassedToTheModel() {
        String described = ToolExecutionService.describeFailure("read_conversation", 43, new McpApplicationErrorException(SERVER_TEXT));

        assertEquals("Error: the MCP tool 'read_conversation' reported: " + SERVER_TEXT, described);
        assertFalse(ToolExecutionService.isInternalFailure(described, "read_conversation"));
    }

    @Test
    void anMcpErrorResultIsFoundThroughTheBoundedExecutionWrapper() {
        var wrapped = new RuntimeException(new ExecutionException(new McpApplicationErrorException("no such id")));

        assertEquals("Error: the MCP tool 'x' reported: no such id", ToolExecutionService.describeFailure("x", 1, wrapped));
    }

    @Test
    void theServerTextIsCappedAndStrippedOfControlCharacters() {
        String described = ToolExecutionService.describeFailure("t", 1,
                new McpApplicationErrorException("a\u0000b\u001b[31mc\nd" + "x".repeat(5_000)));

        assertTrue(described.startsWith("Error: the MCP tool 't' reported: ab[31mc\nd"));
        assertTrue(described.endsWith("…"));
        assertTrue(described.length() < ToolExecutionService.MAX_REMOTE_ERROR_CHARS + 100);
    }

    @Test
    void aCredentialTheCapWouldCutThroughIsRedactedFirst() {
        // The key starts 10 characters before the cap: cut first, its head is too
        // short for the shape rules the tool loop applies afterwards.
        String key = "ghp_" + "q".repeat(32);
        String text = "x".repeat(ToolExecutionService.MAX_REMOTE_ERROR_CHARS - 11) + " " + key + " and more";

        String described = ToolExecutionService.describeFailure("t", 1, new McpApplicationErrorException(text));

        assertFalse(described.contains("ghp_q"), "a credential prefix reached the model: " + described.substring(described.length() - 40));
    }

    @Test
    void aBlankServerTextStillSaysWhatHappened() {
        // The exception itself refuses a blank message; the helper still guards one.
        assertEquals("the server gave no reason.", ToolExecutionService.remoteErrorText("  "));
        assertEquals("the server gave no reason.", ToolExecutionService.remoteErrorText(null));
    }

    @Test
    void aJsonRpcProtocolErrorStaysGeneric() {
        String described = ToolExecutionService.describeFailure("t", 1, new McpException(-32603, "internal stack detail"));

        assertTrue(ToolExecutionService.isInternalFailure(described, "t"));
        assertFalse(described.contains("internal stack detail"));
    }

    @Test
    void aConnectionThatWasNotUsedOnPurposeReachesTheModelAsItsPlainSentence() {
        String sentence = "Connection 'personal-mail' was not used: this assistant has not been approved to act with people's own "
                + "accounts yet. An administrator can approve it.";
        // As an MCP or A2A tool call raises it: wrapped by the transport.
        var wrapped = new ExecutionException(
                new RuntimeException(new ConnectionException(ConnectionException.Reason.NOT_PERMITTED, sentence)));

        assertEquals("Error: " + sentence, ToolExecutionService.describeFailure("read_mail", 3, wrapped));

        // Any other connection failure stays generic: its message can name internals.
        String other = ToolExecutionService.describeFailure("read_mail", 3,
                new RuntimeException(new ConnectionException(ConnectionException.Reason.TARGET_NOT_ALLOWED, "origin https://internal.example")));
        assertFalse(other.contains("internal.example"), other);
        assertTrue(other.contains("reference"), other);
    }

    @Test
    @DisplayName("the model's copy does not confirm a guess of a secret resolved elsewhere on the node")
    void remoteErrorTextIsNoOracle() {
        String model = "opaque" + "7Qz".repeat(6);
        String other = "guessed" + "8Kv".repeat(6);
        var credentials = new ResolvedCredentials();
        credentials.record(List.of(model));
        credentials.rememberConfigured(other, null);
        credentials.activate();
        try {
            assertEquals("<REDACTED> " + other, ToolExecutionService.remoteErrorText(model + " " + other));
        } finally {
            ResolvedCredentials.deactivate();
        }
    }
}
