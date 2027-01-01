/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams;

import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.integrations.channels.hitl.ChatHitlNotices;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The Adaptive Cards of Teams approvals (schema {@value #SCHEMA_VERSION}, the
 * version {@code Action.Execute} needs in Teams).
 * <p>
 * An approval card carries, in each action's {@code data}, the integration
 * name, the subject (conversation id), the card id and the plan hash — the same
 * binding a Slack button value carries — under {@link #DATA_MARKER}. The card
 * shows only what the agent author controls (the pause reason, the tools to be
 * called by name) and never the user's message or a tool's arguments.
 *
 * @since 6.8.0
 */
public final class TeamsHitlCards {

    public static final String SCHEMA_VERSION = "1.5";
    public static final String CONTENT_TYPE = "application/vnd.microsoft.card.adaptive";

    /** {@code verb} of the approve action. */
    public static final String VERB_APPROVE = "eddi.hitl.approve";
    /** {@code verb} of the reject action. */
    public static final String VERB_REJECT = "eddi.hitl.reject";

    /** Marks the data of an EDDI approval action. */
    public static final String DATA_MARKER = "eddiHitl";
    public static final String DATA_INTEGRATION = "integration";
    public static final String DATA_SUBJECT = "subject";
    public static final String DATA_CARD = "card";
    public static final String DATA_PLAN = "plan";

    /** Input ids, read from the action data on submit. */
    public static final String INPUT_REASON = "reason";
    public static final String INPUT_ANSWER = "answer";

    /** Longest reason or edited answer accepted from a card. */
    public static final int INPUT_MAX = 4000;

    private static final int MAX_TOOLS_LISTED = 10;

    private TeamsHitlCards() {
    }

    /**
     * The approval card of a pause.
     *
     * @param allowAnswerEdit
     *            whether to offer a replacement-answer input (answer-review pauses;
     *            the engine still refuses it where the agent does not allow edits)
     */
    public static Map<String, Object> approvalCard(ChatHitlNotices.CardPlan plan, String integrationName, String conversationId,
                                                   String agentId, String planHash, PendingToolCallBatch pendingToolCalls,
                                                   boolean allowAnswerEdit) {
        List<Object> body = new ArrayList<>();
        body.add(text("⏸️ Conversation awaiting approval", true));
        List<Object> facts = new ArrayList<>();
        facts.add(fact("Conversation", conversationId));
        if (agentId != null) {
            facts.add(fact("Agent", agentId));
        }
        if (plan.pauseReason() != null && !plan.pauseReason().isBlank()) {
            facts.add(fact("Reason", TeamsMarkdown.escape(plan.pauseReason())));
        }
        if (plan.timeoutInfo() != null) {
            facts.add(fact("On timeout", TeamsMarkdown.escape(plan.timeoutInfo())));
        }
        body.add(Map.of("type", "FactSet", "facts", facts));
        List<String> tools = toolNames(pendingToolCalls);
        if (!tools.isEmpty()) {
            body.add(text("Tool calls awaiting approval: " + TeamsMarkdown.escape(String.join(", ", tools)), false));
        }
        if (plan.note() != null) {
            body.add(text(TeamsMarkdown.escape(plan.note()), false));
        }
        List<Object> actions = new ArrayList<>();
        if (plan.withActions()) {
            if (allowAnswerEdit) {
                body.add(input(INPUT_ANSWER, "Replacement answer (optional): approves with this text instead of the draft", true));
            }
            body.add(input(INPUT_REASON, "Reason (optional; shown to the user when the agent passes it on)", false));
            Map<String, Object> data = new LinkedHashMap<>();
            data.put(DATA_MARKER, "1");
            data.put(DATA_INTEGRATION, integrationName);
            data.put(DATA_SUBJECT, conversationId);
            data.put(DATA_CARD, plan.cardId());
            if (planHash != null) {
                data.put(DATA_PLAN, planHash);
            }
            actions.add(execute("Approve", VERB_APPROVE, data, "positive"));
            actions.add(execute("Reject", VERB_REJECT, data, "destructive"));
        } else if (plan.noActionsReason() == ChatHitlNotices.NoActionsReason.NO_APPROVERS) {
            body.add(text("No approvers are configured for this bot, so decide in EDDI (Manager, REST or MCP).", false));
        }
        return card(body, actions);
    }

    /** The card shown once a decision was made or the card is stale. */
    public static Map<String, Object> resolvedCard(String headline, String detail) {
        List<Object> body = new ArrayList<>();
        body.add(text(headline, true));
        if (detail != null && !detail.isBlank()) {
            body.add(text(detail, false));
        }
        return card(body, List.of());
    }

    private static Map<String, Object> card(List<Object> body, List<Object> actions) {
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("type", "AdaptiveCard");
        card.put("$schema", "http://adaptivecards.io/schemas/adaptive-card.json");
        card.put("version", SCHEMA_VERSION);
        card.put("body", body);
        if (!actions.isEmpty()) {
            // Each action carries fallback "drop": a client without Action.Execute
            // (schema 1.4+) shows the card without buttons, and its approvers
            // decide in the Manager.
            body.add(Map.of("type", "ActionSet", "actions", actions));
        }
        return card;
    }

    /** An attachment of {@code card}, for an outgoing activity. */
    public static Map<String, Object> attachment(Map<String, Object> card) {
        return Map.of("contentType", CONTENT_TYPE, "content", card);
    }

    private static Map<String, Object> execute(String title, String verb, Map<String, Object> data, String style) {
        Map<String, Object> action = new LinkedHashMap<>();
        action.put("type", "Action.Execute");
        action.put("title", title);
        action.put("verb", verb);
        action.put("data", data);
        action.put("style", style);
        action.put("fallback", "drop");
        return action;
    }

    private static Map<String, Object> input(String id, String placeholder, boolean multiline) {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("type", "Input.Text");
        input.put("id", id);
        input.put("placeholder", placeholder);
        input.put("isMultiline", multiline);
        input.put("maxLength", INPUT_MAX);
        return input;
    }

    private static Map<String, Object> text(String text, boolean heading) {
        Map<String, Object> block = new LinkedHashMap<>();
        block.put("type", "TextBlock");
        block.put("text", text);
        block.put("wrap", true);
        if (heading) {
            block.put("weight", "Bolder");
            block.put("size", "Medium");
        }
        return block;
    }

    private static Map<String, Object> fact(String title, String value) {
        return Map.of("title", title, "value", value == null ? "" : value);
    }

    private static List<String> toolNames(PendingToolCallBatch batch) {
        List<String> names = new ArrayList<>();
        if (batch == null || batch.getCalls() == null) {
            return names;
        }
        for (var call : batch.getCalls()) {
            if (call != null && call.getToolName() != null && names.size() < MAX_TOOLS_LISTED) {
                names.add(call.getToolName());
            }
        }
        return names;
    }
}
