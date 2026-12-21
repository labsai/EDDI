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
     * {@code outputs} without what a tool pause wrote into the paused step: the
     * trailing pending message, whatever its wording (the default, a previous
     * build's default, or a configured {@code pendingMessage}), and the model's own
     * narration of the gated message written just ahead of it
     * ({@link PendingToolCallBatch#getInterimText()}), which can name the tool and
     * its arguments as well. What the step held before the gated message is kept;
     * the notice's fixed sentence says the rest without naming anything.
     * <p>
     * {@code batch} must be the <em>stored</em> batch (the full
     * {@code ConversationMemorySnapshot}'s): the names-only projection of a
     * conversation read carries neither the effective config nor the narration.
     * {@code agentToolApprovals} is the agent's own {@code toolApprovals}, for a
     * batch persisted without its effective config. When the placeholder cannot be
     * found the paused step's text is dropped whole (fail closed). So it is when
     * the batch does not say this is the turn's first tool pause: the narration of
     * an earlier, decided one stays in the step and cannot be told apart from the
     * rest. Unchanged for any other pause; the list and its maps are never
     * modified, a copy is returned.
     */
    static List<ConversationOutput> withoutPauseText(List<ConversationOutput> outputs, String pauseType, PendingToolCallBatch batch,
                                                     ToolApprovalsConfig agentToolApprovals) {
        if (outputs == null || outputs.isEmpty() || !isToolPause(pauseType)) {
            return outputs;
        }
        ConversationOutput last = outputs.get(outputs.size() - 1);
        if (last == null || !(last.get("output") instanceof List<?> items)) {
            return outputs;
        }
        List<String> candidates = batch == null ? List.of() : Conversation.pendingPlaceholderCandidates(batch, agentToolApprovals);
        List<Object> kept = new ArrayList<>(items);
        int placeholder = -1;
        for (int i = kept.size() - 1; i >= 0; i--) {
            if (kept.get(i) instanceof String text && candidates.contains(text)) {
                placeholder = i;
                break;
            }
        }
        if (placeholder < 0 || batch == null || batch.getPauseCountThisTurn() != 1) {
            kept.clear();
        } else {
            kept.remove(placeholder);
            String interim = batch == null ? null : batch.getInterimText();
            if (interim != null && !interim.isBlank() && placeholder > 0 && interim.equals(kept.get(placeholder - 1))) {
                kept.remove(placeholder - 1);
            }
        }
        return replaceLast(outputs, last, kept);
    }

    /**
     * {@link #withoutPauseText} when nothing about the pause can be read: the
     * paused step's text is dropped.
     */
    static List<ConversationOutput> withoutPausedStepText(List<ConversationOutput> outputs, String pauseType) {
        if (outputs == null || outputs.isEmpty() || !isToolPause(pauseType)) {
            return outputs;
        }
        ConversationOutput last = outputs.get(outputs.size() - 1);
        if (last == null || !(last.get("output") instanceof List<?>)) {
            return outputs;
        }
        return replaceLast(outputs, last, new ArrayList<>());
    }

    private static List<ConversationOutput> replaceLast(List<ConversationOutput> outputs, ConversationOutput last, List<Object> kept) {
        ConversationOutput copy = new ConversationOutput();
        copy.putAll(last);
        copy.put("output", kept);
        List<ConversationOutput> result = new ArrayList<>(outputs);
        result.set(result.size() - 1, copy);
        return result;
    }

    static boolean isToolPause(String pauseType) {
        return ConversationPauseException.PauseOrigin.TOOL_CALL.name().equals(pauseType);
    }

    /**
     * The pause reason the sender may see: for a tool pause only one the agent
     * designer wrote ({@code pauseReason} of the governing rule or of the effective
     * {@code toolApprovals}) without the {@code {toolNames}} placeholder — the
     * engine's default reason, and a designer's that names the gated tools, stay
     * with the approver. Every other pause keeps its reason ({@code hitlConfig}'s
     * {@code pauseReason}, the email gate's wait before the agent runs).
     * <p>
     * {@code agentToolApprovals} is the agent version's own {@code toolApprovals},
     * for a batch persisted without its effective config. Which rule governed such
     * a batch is not known, so its reason is carried only when it is exactly that
     * template.
     */
    static String senderReason(String storedReason, String pauseType, PendingToolCallBatch batch, ToolApprovalsConfig agentToolApprovals) {
        if (!isToolPause(pauseType)) {
            return storedReason;
        }
        if (batch == null) {
            return null;
        }
        ToolApprovalsConfig.ApprovalRule rule = batch.getEffectiveRule();
        boolean legacy = batch.getEffectiveToolApprovals() == null;
        ToolApprovalsConfig config = legacy ? agentToolApprovals : batch.getEffectiveToolApprovals();
        String template = ToolApprovalGateSupport.firstNonBlank(rule != null ? rule.getPauseReason() : null,
                config != null ? config.getPauseReason() : null);
        if (template == null || template.contains(TOOL_NAMES) || (legacy && !template.equals(storedReason))) {
            return null;
        }
        return storedReason;
    }

}
