/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord;

import ai.labs.eddi.engine.hitl.HitlPlanHash;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.integrations.channels.hitl.ChatHitlNotices;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The Discord rendering of an approval card: a plain {@code content} message
 * with message components (Components V2 is not used, so the agent's text stays
 * ordinary content), and the edit-before-approve modal.
 * <p>
 * <b>Card.</b> One action row: <em>Approve</em> (success), <em>Reject</em>
 * (danger), <em>Review…</em> (secondary, opens the modal). When the pause has a
 * plan hash, a second row holds one disabled button labelled with the hash's
 * start; its {@code custom_id} carries the full hash. Discord hands the message
 * back, signed, with every click and with a modal submit started from it, so
 * the decision names the plan the approver saw without the hash having to fit
 * into each button's 100-character {@code custom_id}.
 * <p>
 * <b>custom_id.</b> {@code eh:<verb>:<conversationId>:<cardId>} — {@code a}
 * approve, {@code r} reject, {@code m} open the modal, {@code s} the modal's
 * submit. The card id is {@link ChatHitlNotices#newCardId()}; the integration
 * is never carried, it is the one the click's channel routes to.
 * <p>
 * <b>Modal</b> (type 9, Label + Text Input / String Select, the current form;
 * Action Row + Text Input is deprecated): a decision select (approve / reject),
 * a reason, and — only when the paused answer is editable and the pause is not
 * a tool call — the edited answer.
 *
 * @since 6.7.0
 */
public final class DiscordHitlCards {

    public static final String PREFIX = "eh:";
    public static final char APPROVE = 'a';
    public static final char REJECT = 'r';
    public static final char REVIEW = 'm';
    public static final char SUBMIT = 's';
    static final String PLAN_PREFIX = PREFIX + "p:";

    static final String FIELD_VERDICT = "verdict";
    static final String FIELD_REASON = "reason";
    static final String FIELD_ANSWER = "answer";

    /** Discord caps a text input at 4,000 characters. */
    static final int REASON_MAX = 1000;
    static final int ANSWER_MAX = 4000;
    static final int MAX_TOOLS_LISTED = 10;

    static final int ACTION_ROW = 1;
    static final int BUTTON = 2;
    static final int STRING_SELECT = 3;
    static final int TEXT_INPUT = 4;
    static final int LABEL = 18;

    static final int STYLE_SECONDARY = 2;
    static final int STYLE_SUCCESS = 3;
    static final int STYLE_DANGER = 4;

    /** A conversation id (EDDI ids are hex) and a card id (URL-safe base64). */
    private static final Pattern CUSTOM_ID = Pattern.compile("^eh:([armps]):([A-Za-z0-9-]{1,40}):([A-Za-z0-9_-]{16,32})$");
    /** {@link HitlPlanHash}'s format: {@code v1:} and 64 lower-case hex digits. */
    private static final Pattern PLAN_HASH = Pattern.compile("^v1:[0-9a-f]{64}$");
    /** Discord's message content limit. */
    static final int MAX_CONTENT = 2000;
    static final int MAX_REASON = 300;
    static final int MAX_TOOL_NAME = 64;

    private DiscordHitlCards() {
    }

    /** A parsed approval {@code custom_id}. */
    public record Action(char verb, String conversationId, String cardId) {
    }

    /** The action a {@code custom_id} names, or {@code null} when it is not one. */
    public static Action parse(String customId) {
        if (customId == null) {
            return null;
        }
        Matcher m = CUSTOM_ID.matcher(customId);
        return m.matches() ? new Action(m.group(1).charAt(0), m.group(2), m.group(3)) : null;
    }

    static String customId(char verb, String conversationId, String cardId) {
        return PREFIX + verb + ":" + conversationId + ":" + cardId;
    }

    /**
     * The message body of an approval card.
     *
     * @param plan
     *            what {@link ChatHitlNotices#planApprovalCard} decided
     * @param planHash
     *            the pause's presentable plan hash, or null
     */
    public static Map<String, Object> approvalCard(ChatHitlNotices.CardPlan plan, String conversationId, String agentId, String planHash,
                                                   PendingToolCallBatch pendingToolCalls) {
        return approvalCard(plan, conversationId, agentId, planHash, pendingToolCalls, DiscordChannelType.DEFAULT_COMMAND_NAME);
    }

    /**
     * What a card without buttons because its pause could not be read says to do.
     * Slack's wording ("send another message") does not apply: an interactions-mode
     * thread ignores ordinary messages, and only the slash command posts a card.
     */
    static String unknownPauseNote(String commandName) {
        return "The pause could not be read yet, so this card has no buttons. The conversation's user can run `/"
                + DiscordMarkdown.code(commandName) + "` in its thread again to get a card with buttons, or approve or reject in the "
                + "Manager or via the API (REST or MCP).";
    }

    /**
     * As above, naming the integration's own slash command where a card has to tell
     * the reader which command to run.
     *
     * @param commandName
     *            the integration's configured slash command, without the slash
     */
    public static Map<String, Object> approvalCard(ChatHitlNotices.CardPlan plan, String conversationId, String agentId, String planHash,
                                                   PendingToolCallBatch pendingToolCalls, String commandName) {
        StringBuilder content = new StringBuilder("⏸️ **A conversation is waiting for approval.**");
        if (plan.pauseReason() != null && !plan.pauseReason().isBlank()) {
            content.append("\n> ").append(DiscordMarkdown.oneLine(plan.pauseReason(), MAX_REASON));
        }
        List<String> tools = toolNames(pendingToolCalls);
        if (!tools.isEmpty()) {
            content.append("\nTools: ").append(String.join(", ", tools.stream().map(t -> "`" + DiscordMarkdown.code(t) + "`").toList()));
        }
        if (plan.timeoutInfo() != null) {
            content.append("\nTimeout: ").append(DiscordMarkdown.escape(plan.timeoutInfo()));
        }
        content.append("\n-# Conversation ").append(DiscordMarkdown.escape(conversationId));
        if (agentId != null) {
            content.append(" · agent ").append(DiscordMarkdown.escape(agentId));
        }
        if (plan.note() != null) {
            content.append("\n").append(plan.noActionsReason() == ChatHitlNotices.NoActionsReason.UNKNOWN_PAUSE
                    ? unknownPauseNote(commandName)
                    : plan.note());
        } else if (!plan.withActions()) {
            content.append("\n").append(switch (plan.noActionsReason()) {
                case NO_APPROVERS -> "No approvers are configured (hitlApproverUserIds), so this card has no buttons. Decide in the "
                        + "Manager or over the API.";
                case RECORD_FAILED -> "This card could not be recorded, so it has no buttons. Decide in the Manager or over the API.";
                default -> "Decide in the Manager or over the API.";
            });
        }
        String text = content.toString();
        if (text.length() > MAX_CONTENT) {
            // Bounded above (reason, ten capped tool names); a safety net only.
            text = text.substring(0, MAX_CONTENT - 1) + "…";
        }
        Map<String, Object> body = DiscordApiClient.messageBody(text, 0);
        List<Object> rows = new ArrayList<>();
        if (plan.withActions()) {
            rows.add(row(button(STYLE_SUCCESS, "Approve", customId(APPROVE, conversationId, plan.cardId()), false),
                    button(STYLE_DANGER, "Reject", customId(REJECT, conversationId, plan.cardId()), false),
                    button(STYLE_SECONDARY, "Review…", customId(REVIEW, conversationId, plan.cardId()), false)));
            if (planHash != null && PLAN_HASH.matcher(planHash).matches()) {
                String digits = planHash.substring(HitlPlanHash.VERSION_PREFIX.length());
                rows.add(row(button(STYLE_SECONDARY, "Plan " + digits.substring(0, 12), PLAN_PREFIX + planHash, true)));
            }
        }
        body.put("components", rows);
        return body;
    }

    /**
     * The plan hash the clicked card carried: the full hash in the disabled plan
     * button of the signed {@code message} of a component or modal-submit
     * interaction. {@code null} when the card had none.
     */
    public static String planHashOf(JsonNode interaction) {
        for (JsonNode row : interaction.path("message").path("components")) {
            for (JsonNode component : row.path("components")) {
                String id = component.path("custom_id").asText("");
                if (id.startsWith(PLAN_PREFIX) && PLAN_HASH.matcher(id.substring(PLAN_PREFIX.length())).matches()) {
                    return id.substring(PLAN_PREFIX.length());
                }
            }
        }
        return null;
    }

    /** The modal (callback type 9) for a card. */
    public static Map<String, Object> reviewModal(String conversationId, String cardId, boolean answerEditable) {
        List<Object> components = new ArrayList<>();
        Map<String, Object> select = new LinkedHashMap<>();
        select.put("type", STRING_SELECT);
        select.put("custom_id", FIELD_VERDICT);
        select.put("required", true);
        select.put("min_values", 1);
        select.put("max_values", 1);
        select.put("options", List.of(Map.of("label", "Approve", "value", "approve"), Map.of("label", "Reject", "value", "reject")));
        components.add(label("Decision", null, select));
        components.add(label("Reason", "Optional; recorded with the decision.", textInput(FIELD_REASON, REASON_MAX)));
        if (answerEditable) {
            components.add(label("Edited answer", "Optional, approve only: replaces the agent's answer.", textInput(FIELD_ANSWER, ANSWER_MAX)));
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("custom_id", customId(SUBMIT, conversationId, cardId));
        data.put("title", "Review the request");
        data.put("components", components);
        return Map.of("type", 9, "data", data);
    }

    /** What a modal submit carried. */
    public record Submission(Boolean approve, String reason, String editedAnswer) {
    }

    /**
     * Reads a modal submit's Label-wrapped components; a missing or unknown
     * decision is {@code approve == null}.
     */
    public static Submission submission(JsonNode interaction) {
        Boolean approve = null;
        String reason = null;
        String answer = null;
        for (JsonNode wrapper : interaction.path("data").path("components")) {
            JsonNode component = wrapper.has("component") ? wrapper.path("component") : wrapper;
            String id = component.path("custom_id").asText("");
            switch (id) {
                case FIELD_VERDICT -> {
                    String value = component.path("values").path(0).asText("");
                    approve = "approve".equals(value) ? Boolean.TRUE : "reject".equals(value) ? Boolean.FALSE : null;
                }
                case FIELD_REASON -> reason = trimmed(component.path("value").asText(null), REASON_MAX);
                case FIELD_ANSWER -> answer = capped(component.path("value").asText(null), ANSWER_MAX);
                default -> {
                    // ignored
                }
            }
        }
        return new Submission(approve, reason, answer);
    }

    /** The card once decided: the headline, no components. */
    public static Map<String, Object> resolvedCard(String headline) {
        Map<String, Object> data = DiscordApiClient.messageBody(headline, 0);
        data.put("components", List.of());
        return Map.of("type", 7, "data", data);
    }

    /**
     * The edited answer as the reviewer typed it: leading indentation (a code block,
     * YAML) is content, so only a blank answer counts as none.
     */
    private static String capped(String value, int max) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    private static String trimmed(String value, int max) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String t = value.trim();
        return t.length() <= max ? t : t.substring(0, max);
    }

    private static List<String> toolNames(PendingToolCallBatch batch) {
        List<String> names = new ArrayList<>();
        if (batch == null || batch.getCalls() == null) {
            return names;
        }
        for (var call : batch.getCalls()) {
            if (call != null && call.getToolName() != null && names.size() < MAX_TOOLS_LISTED) {
                String name = call.getToolName();
                names.add(name.length() > MAX_TOOL_NAME ? name.substring(0, MAX_TOOL_NAME) + "…" : name);
            }
        }
        return names;
    }

    private static Map<String, Object> row(Object... components) {
        return Map.of("type", ACTION_ROW, "components", List.of(components));
    }

    private static Map<String, Object> button(int style, String label, String customId, boolean disabled) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("type", BUTTON);
        b.put("style", style);
        b.put("label", label);
        b.put("custom_id", customId);
        if (disabled) {
            b.put("disabled", true);
        }
        return b;
    }

    private static Map<String, Object> label(String label, String description, Map<String, Object> component) {
        Map<String, Object> l = new LinkedHashMap<>();
        l.put("type", LABEL);
        l.put("label", label);
        if (description != null) {
            l.put("description", description);
        }
        l.put("component", component);
        return l;
    }

    private static Map<String, Object> textInput(String customId, int maxLength) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("type", TEXT_INPUT);
        t.put("custom_id", customId);
        t.put("style", 2);
        t.put("required", false);
        t.put("max_length", maxLength);
        return t;
    }
}
