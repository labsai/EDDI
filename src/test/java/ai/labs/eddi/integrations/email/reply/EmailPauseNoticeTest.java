/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.reply;

import ai.labs.eddi.configs.hitl.model.ToolApprovalsConfig;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.engine.runtime.internal.Conversation;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * The email pause notice never names a gated tool (docs/hitl.md "Email
 * conversations").
 */
class EmailPauseNoticeTest {

    private static PendingToolCallBatch batch(ToolApprovalsConfig effective) {
        var call = new PendingToolCallBatch.PendingToolCall();
        call.setCallId("call-1");
        call.setToolName("delete_account");
        var batch = new PendingToolCallBatch();
        batch.setCalls(List.of(call));
        batch.setEffectiveToolApprovals(effective);
        batch.setPauseCountThisTurn(1);
        return batch;
    }

    private static ToolApprovalsConfig config(String pauseReason, String pendingMessage) {
        var config = new ToolApprovalsConfig();
        config.setPauseReason(pauseReason);
        config.setPendingMessage(pendingMessage);
        return config;
    }

    private static ConversationOutput step(Object... items) {
        var output = new ConversationOutput();
        output.put("output", List.of(items));
        return output;
    }

    @Test
    @DisplayName("reason: the engine default and a designer template with {toolNames} stay with the approver")
    void toolPauseReason() {
        assertNull(EmailPauseNotice.senderReason("Tool call requires approval: delete_account", "TOOL_CALL", batch(config(null, null)), null));
        assertNull(EmailPauseNotice.senderReason("Approve delete_account", "TOOL_CALL", batch(config("Approve {toolNames}", null)), null));
        assertNull(EmailPauseNotice.senderReason("Tool call requires approval: delete_account", "TOOL_CALL", null, null), "a legacy pause: none");
        assertEquals("A person checks deletions.",
                EmailPauseNotice.senderReason("A person checks deletions.", "TOOL_CALL", batch(config("A person checks deletions.", null)), null));

        var rule = new ToolApprovalsConfig.ApprovalRule();
        rule.setPauseReason("Payments need a second pair of eyes.");
        var ruled = batch(config("Approve {toolNames}", null));
        ruled.setEffectiveRule(rule);
        assertEquals("Payments need a second pair of eyes.",
                EmailPauseNotice.senderReason("Payments need a second pair of eyes.", "TOOL_CALL", ruled, null), "the governing rule's reason wins");
    }

    @Test
    @DisplayName("reason: a rule pause and the email gate's wait keep theirs")
    void otherPauses() {
        assertEquals("Refunds need approval.", EmailPauseNotice.senderReason("Refunds need approval.", "RULE", null, null));
        assertEquals("A mail is waiting.", EmailPauseNotice.senderReason("A mail is waiting.", null, null, null));
    }

    @Test
    @DisplayName("reason: a batch without its effective config takes the agent's own, fail closed when it is not that text")
    void legacyPauseReason() {
        var agent = config("Finance must approve this refund.", null);
        assertEquals("Finance must approve this refund.",
                EmailPauseNotice.senderReason("Finance must approve this refund.", "TOOL_CALL", batch(null), agent));
        assertNull(EmailPauseNotice.senderReason("Approve delete_account", "TOOL_CALL", batch(null), agent), "another rule's reason");
        assertNull(EmailPauseNotice.senderReason("Approve delete_account", "TOOL_CALL", batch(null), config("Approve {toolNames}", null)));
        assertNull(EmailPauseNotice.senderReason("Finance must approve this refund.", "TOOL_CALL", batch(null), null), "agent unreadable");

        var blankRule = batch(null);
        blankRule.setEffectiveRule(new ToolApprovalsConfig.ApprovalRule());
        assertNull(EmailPauseNotice.senderReason("Tool call requires approval: delete_account", "TOOL_CALL", blankRule, agent),
                "a rule without its own reason: the stored text is still compared");
    }

    @Test
    @DisplayName("output: the pending placeholder is dropped, default or configured; what came before the gated message stays")
    void placeholderDropped() {
        var defaults = batch(config(null, null));
        String pending = Conversation.resolvePendingMessage(defaults, null);
        var outputs = List.of(step("Hello."), step("Let me look.", pending));

        var stripped = EmailPauseNotice.withoutPauseText(outputs, "TOOL_CALL", defaults, null);

        assertEquals(List.of("Let me look."), stripped.get(1).get("output"));
        assertEquals(List.of("Let me look.", pending), outputs.get(1).get("output"), "the snapshot itself is not changed");
        assertSame(outputs.get(0), stripped.get(0));

        var configured = batch(config(null, "Waiting for approval to run {toolNames}."));
        var withConfigured = List.of(step("Let me look.", "Waiting for approval to run delete_account."));
        assertEquals(List.of("Let me look."), EmailPauseNotice.withoutPauseText(withConfigured, "TOOL_CALL", configured, null).get(0).get("output"));
    }

    @Test
    @DisplayName("output: the model's narration of the gated message goes with the placeholder")
    void narrationDropped() {
        var batch = batch(config(null, null));
        batch.setInterimText("I'll call delete_account for user 42.");
        String pending = Conversation.resolvePendingMessage(batch, null);
        var outputs = List.of(step("Hello.", "I'll call delete_account for user 42.", pending));

        assertEquals(List.of("Hello."), EmailPauseNotice.withoutPauseText(outputs, "TOOL_CALL", batch, null).get(0).get("output"));
    }

    @Test
    @DisplayName("output: a batch without its effective config is matched against the agent's own toolApprovals")
    void legacyBatchUsesAgentConfig() {
        var legacy = batch(null);
        var outputs = List.of(step("Hello.", "Waiting to run delete_account."));

        assertEquals(List.of("Hello."),
                EmailPauseNotice.withoutPauseText(outputs, "TOOL_CALL", legacy, config(null, "Waiting to run {toolNames}.")).get(0).get("output"));
        assertEquals(List.of(), EmailPauseNotice.withoutPauseText(outputs, "TOOL_CALL", legacy, null).get(0).get("output"),
                "not recognised: the paused step's text is dropped whole");
        assertEquals(List.of(), EmailPauseNotice.withoutPausedStepText(outputs, "TOOL_CALL").get(0).get("output"));
    }

    @Test
    @DisplayName("output: unchanged for a rule pause")
    void unchanged() {
        var defaults = batch(config(null, null));
        String pending = Conversation.resolvePendingMessage(defaults, null);
        var rulePause = List.of(step(pending));
        assertSame(rulePause, EmailPauseNotice.withoutPauseText(rulePause, "RULE", defaults, null));
        assertSame(rulePause, EmailPauseNotice.withoutPausedStepText(rulePause, null));
    }
}
