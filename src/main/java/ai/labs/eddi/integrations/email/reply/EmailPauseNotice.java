/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.reply;

import ai.labs.eddi.configs.hitl.model.ToolApprovalsConfig;
import ai.labs.eddi.engine.lifecycle.exceptions.ConversationPauseException;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.engine.runtime.internal.Conversation;
import ai.labs.eddi.modules.llm.impl.orchestration.ToolApprovalGateSupport;

import java.util.ArrayList;
import java.util.List;

/**
 * What of a tool pause the in-thread notice to the mail's sender may carry
 * (docs/hitl.md "Email conversations"): never the gated tool's name. A tool
 * pause writes two texts that name it — the pending message, stored as the
 * paused step's last output ({@code Conversation.resolvePendingMessage}), and
 * the approver-facing pause reason ({@code ToolApprovalGateSupport}) — and both
 * default to wording with {@code {toolNames}} substituted. The sender is
 * outside the organisation: which tools an agent holds is not theirs to learn.
 *
 * @since 6.8.0
 */
final class EmailPauseNotice {

    static final String TOOL_NAMES = "{toolNames}";

    private EmailPauseNotice() {
    }

    /**
     * {@code outputs} without the pending message of a tool pause: the last
     * output's trailing placeholder, whatever its wording (the default, a previous
     * build's default, or a configured {@code pendingMessage}). The notice's own
     * fixed sentence says the same without naming anything. Unchanged for any other
     * pause and when the placeholder is not found; the list and its maps are never
     * modified, a copy is returned instead.
     */
    static List<ConversationOutput> withoutPendingPlaceholder(List<ConversationOutput> outputs, String pauseType, PendingToolCallBatch batch) {
        if (outputs == null || outputs.isEmpty() || !isToolPause(pauseType)) {
            return outputs;
        }
        ConversationOutput last = outputs.get(outputs.size() - 1);
        if (last == null || !(last.get("output") instanceof List<?> items)) {
            return outputs;
        }
        List<String> candidates = Conversation.pendingPlaceholderCandidates(batch, null);
        for (int i = items.size() - 1; i >= 0; i--) {
            if (items.get(i) instanceof String text && candidates.contains(text)) {
                List<Object> kept = new ArrayList<>(items);
                kept.remove(i);
                ConversationOutput copy = new ConversationOutput();
                copy.putAll(last);
                copy.put("output", kept);
                List<ConversationOutput> result = new ArrayList<>(outputs);
                result.set(result.size() - 1, copy);
                return result;
            }
        }
        return outputs;
    }

    /**
     * The pause reason the sender may see: for a tool pause only one the agent
     * designer wrote ({@code pauseReason} of the governing rule or of the effective
     * {@code toolApprovals}) without the {@code {toolNames}} placeholder — the
     * engine's default reason, and a designer's that names the gated tools, stay
     * with the approver. Every other pause keeps its reason ({@code hitlConfig}'s
     * {@code pauseReason}, the email gate's wait before the agent runs).
     */
    static String senderReason(String storedReason, String pauseType, PendingToolCallBatch batch) {
        if (!isToolPause(pauseType)) {
            return storedReason;
        }
        if (batch == null) {
            return null;
        }
        ToolApprovalsConfig.ApprovalRule rule = batch.getEffectiveRule();
        ToolApprovalsConfig config = batch.getEffectiveToolApprovals();
        String template = ToolApprovalGateSupport.firstNonBlank(rule != null ? rule.getPauseReason() : null,
                config != null ? config.getPauseReason() : null);
        if (template == null || template.contains(TOOL_NAMES)) {
            return null;
        }
        return storedReason;
    }

    private static boolean isToolPause(String pauseType) {
        return ConversationPauseException.PauseOrigin.TOOL_CALL.name().equals(pauseType);
    }
}
