/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.slack;

import ai.labs.eddi.engine.hitl.HitlToolCallPreview;
import ai.labs.eddi.engine.internal.TurnNotStored;
import ai.labs.eddi.integrations.channels.hitl.ChatHitlNotices;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.modules.output.model.OutputItem;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Shared Slack HITL (human-in-the-loop) helpers: config-key access, Block Kit
 * builders for approval notifications, approver authorization, and the
 * Slack-friendly conversation response-text extraction.
 * <p>
 * Kept as a small static-utility class (no CDI) so it can be reused by
 * {@link SlackEventHandler} (in-thread pause notice + approval notification),
 * the interactivity endpoint handler (authorization), and
 * {@link SlackGroupDiscussionListener} (group pause notification) without
 * duplication.
 *
 * @since 6.1.0
 */
public final class SlackHitlSupport {

    // ─── platformConfig keys (see ChannelIntegrationConfiguration Javadoc) ───
    public static final String CFG_HITL_APPROVAL_CHANNEL = "hitlApprovalChannel";
    public static final String CFG_HITL_APPROVER_USER_IDS = "hitlApproverUserIds";
    /**
     * {@code "true"} shows the agent's {@code approvalContext} on the card, in the
     * channel.
     */
    public static final String CFG_HITL_APPROVAL_CONTEXT = "hitlApprovalContext";

    // ─── Block Kit action ids ───
    public static final String ACTION_APPROVE = "hitl_approve";
    public static final String ACTION_REJECT = "hitl_reject";

    /**
     * Prefix marking an action value as targeting a group discussion (routed to
     * {@code resumeDiscussion}) rather than a single conversation. A plain value
     * (no prefix) is a conversationId.
     */
    public static final String GROUP_VALUE_PREFIX = "group:";

    /**
     * Separator between the parts of an approval button value:
     * {@code <integrationName>|<subject>|<cardId>}, where the subject is a
     * conversationId or {@code group:<groupConversationId>} and the card id binds
     * the click to the one card it was posted on (see
     * {@link ai.labs.eddi.integrations.slack.hitl.ISlackApprovalRecordStore}).
     * Carrying the owning integration in the value binds the HITL decision to a
     * specific integration — so signature verification and authorization use THAT
     * integration's secret and approver list, closing the cross-integration IDOR (a
     * shared approval channel can no longer let one integration's secret govern
     * another's decision).
     */
    public static final String VALUE_SEPARATOR = "|";

    /**
     * {@code hitlPauseType} value for a tool-call gate (vs. a behavior-rule pause).
     */
    public static final String PAUSE_TYPE_TOOL_CALL = "TOOL_CALL";

    /** Shown in place of the buttons when no approver user ids are configured. */
    public static final String NO_APPROVERS_NOTE = "No approver user ids configured — approve or reject via the API.";

    /**
     * Shown in place of the buttons on a conversation's card whose pause could not
     * be read yet: buttons that do not know their pause could approve a later one.
     * Only the conversation's own user reaches it by writing in the thread; a
     * message from anyone else opens their own conversation.
     */
    public static final String UNKNOWN_PAUSE_NOTE = ChatHitlNotices.UNKNOWN_PAUSE_NOTE;

    /**
     * The group counterpart of {@link #UNKNOWN_PAUSE_NOTE}: a reply in the
     * discussion's thread does not post the card again.
     */
    public static final String UNKNOWN_GROUP_PAUSE_NOTE = "The pause could not be read, so this card has no buttons — approve or reject "
            + "via the API (REST or MCP).";

    /** In-thread notice posted when a conversation enters AWAITING_HUMAN. */
    public static final String PAUSE_NOTICE = ChatHitlNotices.PAUSE_NOTICE;

    /** Notice when the user keeps messaging a paused conversation. */
    public static final String STILL_AWAITING_NOTICE = ChatHitlNotices.STILL_AWAITING_NOTICE;

    /**
     * Notice when a message was dropped because the conversation is not currently
     * accepting input (busy processing another turn, ended, or interrupted).
     */
    public static final String CONVERSATION_NOT_ACTIVE_NOTICE = ChatHitlNotices.CONVERSATION_NOT_ACTIVE_NOTICE;

    private SlackHitlSupport() {
        // Utility class
    }

    // ─── Action value (button payload) ───

    /**
     * Whether an approval card of the integration named {@code integrationName} can
     * carry buttons: the name is the first field of the button value, so it must be
     * present and must not contain the {@code |} separator. The integration store
     * refuses such a name on save, but a configuration stored before that rule is
     * loaded as it is — its buttons would be split at the wrong place and every
     * click refused, so its cards are posted without buttons instead.
     */
    public static boolean isBindableIntegrationName(String integrationName) {
        return integrationName != null && !integrationName.isBlank() && !integrationName.contains(VALUE_SEPARATOR);
    }

    /**
     * Build the approval button value {@code <integrationName>|<subject>|<cardId>},
     * which binds a click to the owning integration and to the one card it was
     * posted on. {@code subject} is a plain conversationId or
     * {@code group:<groupConversationId>}; {@code cardId} is the id recorded for
     * the card.
     * <p>
     * Without an integration name the bare subject is produced, and without a card
     * id the card id part is left off. The interactivity handler refuses both, so
     * such a value is only ever useful on a card that has no buttons.
     */
    public static String buildActionValue(String integrationName, String subject, String cardId) {
        return buildActionValue(integrationName, subject, cardId, null);
    }

    /**
     * As above, with the pause's plan hash as a fourth field, so a click decides
     * exactly the plan the card was posted for ({@code HitlDecision.planHash}) and
     * Slack approvals satisfy strict plan binding. The hash ({@code v1:} and hex)
     * never contains the separator; it is only appended to a card-bound value.
     */
    public static String buildActionValue(String integrationName, String subject, String cardId, String planHash) {
        if (integrationName == null || integrationName.isBlank()) {
            return subject;
        }
        String bound = integrationName + VALUE_SEPARATOR + subject;
        if (cardId == null || cardId.isBlank()) {
            return bound;
        }
        String carded = bound + VALUE_SEPARATOR + cardId;
        return planHash == null || planHash.isBlank() || planHash.contains(VALUE_SEPARATOR)
                ? carded
                : carded + VALUE_SEPARATOR + planHash;
    }

    /**
     * Parse an approval button value into the owning integration name (null for a
     * legacy bare value), the subject (conversationId or {@code group:<id>}) and
     * the card id (null for a value posted before card binding). Integration names
     * must not contain {@code |} (validated at the integration store), subject ids
     * never do, and card ids are URL-safe base64, so the first separator ends the
     * name and a second one starts the card id. Returns {@code null} only for a
     * null/blank value.
     */
    public static ActionValue parseActionValue(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        int sep = value.indexOf(VALUE_SEPARATOR);
        if (sep < 0) {
            // Legacy bare value — no integration binding available.
            return new ActionValue(null, value, null);
        }
        String integrationName = value.substring(0, sep);
        String rest = value.substring(sep + VALUE_SEPARATOR.length());
        String subject = rest;
        String cardId = null;
        String planHash = null;
        int cardSep = rest.indexOf(VALUE_SEPARATOR);
        if (cardSep >= 0) {
            subject = rest.substring(0, cardSep);
            cardId = rest.substring(cardSep + VALUE_SEPARATOR.length());
            // 6.8: a card posted with a plan hash carries it after the card id.
            int planSep = cardId.indexOf(VALUE_SEPARATOR);
            if (planSep >= 0) {
                planHash = cardId.substring(planSep + VALUE_SEPARATOR.length());
                cardId = cardId.substring(0, planSep);
            }
        }
        return new ActionValue(integrationName.isBlank() ? null : integrationName, subject,
                cardId == null || cardId.isBlank() ? null : cardId, planHash == null || planHash.isBlank() ? null : planHash);
    }

    /**
     * Parsed approval button value.
     *
     * @param integrationName
     *            the owning integration name, or {@code null} for a legacy bare
     *            value (no integration binding — treated as unverifiable)
     * @param subject
     *            the conversationId, or {@code group:<groupConversationId>}
     * @param cardId
     *            the id of the card the button was on, or {@code null} for a value
     *            posted before card binding (refused)
     * @param planHash
     *            the plan hash of the pause the card was posted for, or
     *            {@code null} for a card posted before plan hashing (or for a pause
     *            without one)
     */
    public record ActionValue(String integrationName, String subject, String cardId, String planHash) {

        public ActionValue(String integrationName, String subject, String cardId) {
            this(integrationName, subject, cardId, null);
        }

        /** Whether the subject targets a group discussion. */
        public boolean isGroup() {
            return subject != null && subject.startsWith(GROUP_VALUE_PREFIX);
        }

        /** The groupConversationId (subject minus the {@code group:} prefix). */
        public String groupConversationId() {
            return isGroup() ? subject.substring(GROUP_VALUE_PREFIX.length()) : null;
        }
    }

    // ─── Config access ───

    /**
     * Parse the comma-separated {@code hitlApproverUserIds} value into a set.
     * Returns an empty set if unset/blank — the fail-closed default (no buttons,
     * nobody authorized).
     */
    public static Set<String> parseApproverUserIds(String csv) {
        if (csv == null || csv.isBlank()) {
            return Set.of();
        }
        return Arrays.stream(csv.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }

    /**
     * Whether {@code slackUserId} is authorized to decide, given the configured
     * comma-separated approver list. Fail-closed: an unset list authorizes nobody.
     */
    public static boolean isAuthorizedApprover(String slackUserId, String approverUserIdsCsv) {
        if (slackUserId == null || slackUserId.isBlank()) {
            return false;
        }
        return parseApproverUserIds(approverUserIdsCsv).contains(slackUserId);
    }

    // ─── Block Kit builders ───

    /**
     * Build the interactive approval-notification blocks for a paused
     * conversation/group. If {@code includeButtons} is false (no approver list
     * configured), the actions block is omitted — notification-only, fail-closed.
     *
     * @param title
     *            leading section title (e.g. "⏸️ Conversation awaiting approval")
     * @param subjectLabel
     *            label for the subject id (e.g. "Conversation" or "Discussion")
     * @param subjectId
     *            the conversationId or groupConversationId
     * @param agentLabel
     *            agent/group descriptor (may be null)
     * @param pauseReason
     *            the pause reason from the HITL bookmark (may be null)
     * @param timeoutInfo
     *            human-readable timeout policy/deadline (may be null)
     * @param actionValue
     *            the value carried by both buttons (conversationId, or
     *            {@code group:<id>} for a group discussion)
     * @param includeButtons
     *            whether to render Approve/Reject buttons
     */
    public static List<Map<String, Object>> buildApprovalBlocks(
                                                                String title, String subjectLabel, String subjectId, String agentLabel,
                                                                String pauseReason, String timeoutInfo, String actionValue, boolean includeButtons) {
        return buildApprovalBlocks(title, subjectLabel, subjectId, agentLabel, pauseReason,
                timeoutInfo, actionValue, includeButtons, null, null);
    }

    /**
     * Build the interactive approval-notification blocks for a paused
     * conversation/group, additionally rendering pending-tool-call detail when the
     * pause is a tool-call gate.
     * <p>
     * When {@code pauseType} equals {@link #PAUSE_TYPE_TOOL_CALL} and
     * {@code pendingToolCalls} carries at least one call, one context block per
     * call is appended (max {@value HitlToolCallPreview#MAX_RENDERED_CALLS}, then a
     * single "+N more" line):
     * {@code "<toolName> — <argumentsRedacted truncated to 300
     * chars>"}. {@code argumentsRedacted} is already redaction-filtered at batch
     * build time (see {@code PendingToolCallBatch}) — the 300-char DISPLAY
     * truncation happens here, and only here. This intentionally relaxes the
     * names-only data-minimization stance of the plain overload above, but ONLY for
     * the approval channel: a reviewer cannot responsibly approve
     * {@code transfer_funds} without seeing the amount. The raw (unredacted)
     * argument value is NEVER accessed here.
     * <p>
     * For a RULE pause (any other {@code pauseType}, including {@code null}) or a
     * {@code null}/empty batch, this renders identically to the plain overload — no
     * tool-detail blocks, no behavior change.
     *
     * @param pauseType
     *            the bookmark's {@code hitlPauseType} ({@code "TOOL_CALL"},
     *            {@code "RULE"}, or {@code null})
     * @param pendingToolCalls
     *            the bookmark's pending tool-call batch (may be {@code null})
     */
    public static List<Map<String, Object>> buildApprovalBlocks(
                                                                String title, String subjectLabel, String subjectId, String agentLabel,
                                                                String pauseReason, String timeoutInfo, String actionValue, boolean includeButtons,
                                                                String pauseType, PendingToolCallBatch pendingToolCalls) {
        return buildApprovalBlocks(title, subjectLabel, subjectId, agentLabel, pauseReason, timeoutInfo, actionValue, includeButtons,
                pauseType, pendingToolCalls, SlackHitlEditModal.CardEdits.NONE);
    }

    /**
     * As above, with the card's edit controls (6.7): "✏️ Edit &amp; approve" and
     * "Reject with reason…" join Approve and Reject in the {@code actions} block,
     * which stays the LAST block of the card; a hint line goes right above it.
     *
     * @param edits
     *            see {@link SlackHitlEditModal#forCard}; {@code CardEdits.NONE}
     *            renders the pre-6.7 card
     */
    public static List<Map<String, Object>> buildApprovalBlocks(
                                                                String title, String subjectLabel, String subjectId, String agentLabel,
                                                                String pauseReason, String timeoutInfo, String actionValue, boolean includeButtons,
                                                                String pauseType, PendingToolCallBatch pendingToolCalls,
                                                                SlackHitlEditModal.CardEdits edits) {
        return buildApprovalBlocks(title, subjectLabel, subjectId, agentLabel, pauseReason, timeoutInfo, actionValue, includeButtons,
                pauseType, pendingToolCalls, edits, null);
    }

    /**
     * As above, with the line shown in place of the buttons when there are none:
     * {@code null} for {@link #NO_APPROVERS_NOTE}, or why this card has none (for
     * example {@link #UNKNOWN_PAUSE_NOTE}) so the reader knows what to do instead.
     */
    public static List<Map<String, Object>> buildApprovalBlocks(
                                                                String title, String subjectLabel, String subjectId, String agentLabel,
                                                                String pauseReason, String timeoutInfo, String actionValue, boolean includeButtons,
                                                                String pauseType, PendingToolCallBatch pendingToolCalls,
                                                                SlackHitlEditModal.CardEdits edits, String noButtonsNote) {

        var blocks = new ArrayList<Map<String, Object>>();

        blocks.add(section(markdown("*" + title + "*")));

        var fields = new ArrayList<Map<String, Object>>();
        fields.add(markdown("*" + subjectLabel + ":*\n`" + safe(subjectId) + "`"));
        if (agentLabel != null && !agentLabel.isBlank()) {
            fields.add(markdown("*Agent:*\n" + safe(agentLabel)));
        }
        if (pauseReason != null && !pauseReason.isBlank()) {
            fields.add(markdown("*Reason:*\n" + safe(pauseReason)));
        }
        if (timeoutInfo != null && !timeoutInfo.isBlank()) {
            fields.add(markdown("*Timeout:*\n" + safe(timeoutInfo)));
        }
        var fieldsSection = new LinkedHashMap<String, Object>();
        fieldsSection.put("type", "section");
        fieldsSection.put("fields", fields);
        blocks.add(fieldsSection);

        if (PAUSE_TYPE_TOOL_CALL.equals(pauseType)) {
            blocks.addAll(buildToolCallDetailBlocks(pendingToolCalls));
        }

        if (includeButtons) {
            SlackHitlEditModal.CardEdits cardEdits = edits != null ? edits : SlackHitlEditModal.CardEdits.NONE;
            if (cardEdits.hint() != null && !cardEdits.hint().isBlank()) {
                blocks.add(context(safe(cardEdits.hint())));
            }
            var elements = new ArrayList<Map<String, Object>>();
            elements.add(button("✅ Approve", ACTION_APPROVE, actionValue, "primary"));
            if (cardEdits.edit()) {
                elements.add(button("✏️ Edit & approve", SlackHitlEditModal.ACTION_EDIT, actionValue, null));
            }
            elements.add(button("⛔ Reject", ACTION_REJECT, actionValue, "danger"));
            if (cardEdits.rejectWithReason()) {
                elements.add(button("Reject with reason…", SlackHitlEditModal.ACTION_REJECT_REASON, actionValue, null));
            }
            var actions = new LinkedHashMap<String, Object>();
            actions.put("type", "actions");
            actions.put("elements", elements);
            blocks.add(actions);
        } else {
            blocks.add(context(noButtonsNote != null ? noButtonsNote : NO_APPROVERS_NOTE));
        }

        return blocks;
    }

    /**
     * One context block per {@link HitlToolCallPreview#lines} line — the same
     * preview the email notification shows. Empty when {@code batch} is null or has
     * no calls — never throws.
     */
    private static List<Map<String, Object>> buildToolCallDetailBlocks(PendingToolCallBatch batch) {
        var detailBlocks = new ArrayList<Map<String, Object>>();
        for (String line : HitlToolCallPreview.lines(batch)) {
            detailBlocks.add(context(safe(line)));
        }
        return detailBlocks;
    }

    /**
     * Build the finalized (buttons-removed) blocks shown after a decision is made
     * or when the message must reflect a resolved state.
     */
    public static List<Map<String, Object>> buildResolvedBlocks(String resolutionMarkdown) {
        return List.of(section(markdown(resolutionMarkdown)));
    }

    // ─── Block Kit primitives ───

    private static Map<String, Object> section(Map<String, Object> text) {
        var block = new LinkedHashMap<String, Object>();
        block.put("type", "section");
        block.put("text", text);
        return block;
    }

    private static Map<String, Object> context(String text) {
        var block = new LinkedHashMap<String, Object>();
        block.put("type", "context");
        block.put("elements", List.of(markdown(text)));
        return block;
    }

    private static Map<String, Object> markdown(String text) {
        var obj = new LinkedHashMap<String, Object>();
        obj.put("type", "mrkdwn");
        obj.put("text", text);
        return obj;
    }

    private static Map<String, Object> button(String text, String actionId, String value, String style) {
        var btn = new LinkedHashMap<String, Object>();
        btn.put("type", "button");
        var txt = new LinkedHashMap<String, Object>();
        txt.put("type", "plain_text");
        txt.put("text", text);
        txt.put("emoji", true);
        btn.put("text", txt);
        btn.put("action_id", actionId);
        btn.put("value", value);
        if (style != null) {
            btn.put("style", style);
        }
        return btn;
    }

    /**
     * Untrusted text for a mrkdwn field: the pause reason, agent label and tool
     * preview can carry model- or user-influenced text, which must render as
     * literal text in the bot's trusted approval card - never as a
     * {@code <!channel>} ping or a {@code <url|label>} link.
     */
    private static String safe(String s) {
        return SlackMrkdwn.escape(s);
    }

    // ─── Response-text extraction (shared with SlackEventHandler) ───

    /**
     * What {@link #extractSlackResponseText} answers when the turn produced no
     * text: a placeholder, never the agent's words. Compare with it, not with a
     * leading {@code _}, which an answer in italics starts with too.
     */
    public static final String NO_RESPONSE_TEXT = "_No response from agent._";

    /**
     * What {@link #extractSlackResponseText} answers when the turn has outputs but
     * none of them is text (actions only, an empty output list): a placeholder too.
     */
    public static final String NO_TEXT_OUTPUT = "_Agent completed but produced no text output._";

    /**
     * Whether {@code text} is one of {@link #extractSlackResponseText}'s
     * placeholders rather than the agent's words — the one comparison every caller
     * that suppresses a placeholder (a paused turn, a continuation) makes. An
     * answer that merely starts with {@code _} (italics) is not a placeholder.
     */
    public static boolean producedNoText(String text) {
        return NO_RESPONSE_TEXT.equals(text) || NO_TEXT_OUTPUT.equals(text);
    }

    /**
     * Extract the text response from a conversation snapshot, returning a
     * Slack-friendly placeholder (never null) when no meaningful output exists.
     * Handles output items stored as {@link OutputItem} POJOs (live memory callback
     * path) or as Maps (deserialized from MongoDB).
     * <p>
     * This is the single source of truth for both the normal say path and the HITL
     * continuation push, so both surfaces format agent output identically.
     */
    public static String extractSlackResponseText(SimpleConversationMemorySnapshot snapshot) {
        if (snapshot == null) {
            return NO_RESPONSE_TEXT;
        }
        if (TurnNotStored.isNotStored(snapshot.getError())) {
            // The turn ran but is not in the conversation: say so instead of "no response".
            return "⚠️ " + TurnNotStored.userMessage(snapshot.getError());
        }
        var outputs = snapshot.getConversationOutputs();
        if (outputs == null || outputs.isEmpty()) {
            return NO_RESPONSE_TEXT;
        }

        var lastOutput = outputs.get(outputs.size() - 1);
        if (lastOutput == null) {
            return NO_RESPONSE_TEXT;
        }

        var texts = new ArrayList<String>();

        // Format 1: Nested "output" array — may contain TextOutputItem POJOs or Maps
        Object outputArray = lastOutput.get("output");
        if (outputArray instanceof List<?> list) {
            for (var item : list) {
                if (item instanceof String s) {
                    texts.add(s);
                } else if (item instanceof OutputItem oi && oi.toString() != null) {
                    // TextOutputItem.toString() returns the text field
                    texts.add(oi.toString());
                } else if (item instanceof Map<?, ?> map && map.get("text") instanceof String s) {
                    texts.add(s);
                }
            }
            if (!texts.isEmpty()) {
                return String.join("\n", texts);
            }
        }

        // Format 2: Flat keys like "output:text:agent" or "output:text:*"
        for (var entry : lastOutput.entrySet()) {
            if (entry.getKey() instanceof String key && key.startsWith("output:text:")) {
                Object val = entry.getValue();
                if (val instanceof String s) {
                    texts.add(s);
                } else if (val instanceof List<?> list) {
                    for (var item : list) {
                        if (item instanceof String s) {
                            texts.add(s);
                        } else if (item instanceof Map<?, ?> map && map.get("text") instanceof String s) {
                            texts.add(s);
                        }
                    }
                }
            }
        }

        if (!texts.isEmpty()) {
            return String.join("\n", texts);
        }

        return NO_TEXT_OUTPUT;
    }
}
