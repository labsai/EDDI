/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord;

import ai.labs.eddi.engine.hitl.HitlPlanHash;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch.PendingToolCall;
import ai.labs.eddi.integrations.channels.hitl.ChatHitlNotices;
import ai.labs.eddi.integrations.channels.hitl.ChatHitlNotices.CardOutcome;
import ai.labs.eddi.integrations.channels.hitl.ChatHitlNotices.CardPlan;
import ai.labs.eddi.integrations.channels.hitl.ChatHitlNotices.NoActionsReason;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("DiscordHitlCards")
class DiscordHitlCardsTest {

    static final String CONV = "64a1b2c3d4e5f60718293a4b";
    static final String CARD = "AbCdEfGhIjKlMnOpQrStUv";
    /** A plan hash as {@code HitlPlanHash} writes it. */
    static final String PLAN = "v1:" + "ab".repeat(32);

    private final ObjectMapper mapper = new ObjectMapper();

    static CardPlan plan(boolean withActions, NoActionsReason reason, String pauseReason) {
        return new CardPlan(CardOutcome.POST, withActions, reason, withActions, CARD, "1700000000000", null, pauseReason, "AUTO_REJECT (1h)");
    }

    @Test
    @DisplayName("custom ids round-trip, and anything else is not an approval action")
    void customIds() {
        var action = DiscordHitlCards.parse(DiscordHitlCards.customId(DiscordHitlCards.APPROVE, CONV, CARD));
        assertEquals(new DiscordHitlCards.Action('a', CONV, CARD), action);
        for (String bad : List.of("eh:x:" + CONV + ":" + CARD, "eh:a:" + CONV, "eh:a:" + CONV + ":short", "eg:a:" + CONV + ":" + CARD,
                "eh:a:" + CONV + ":" + CARD + ":extra", "eh:a:con v:" + CARD)) {
            assertNull(DiscordHitlCards.parse(bad), bad);
        }
        assertNull(DiscordHitlCards.parse(null));
        assertTrue(DiscordHitlCards.customId(DiscordHitlCards.SUBMIT, CONV, CARD).length() <= 100);
    }

    @Test
    @DisplayName("a card with actions: Approve, Reject, Review, and the plan carried by a disabled button")
    void cardWithActions() throws Exception {
        Map<String, Object> body = DiscordHitlCards.approvalCard(plan(true, NoActionsReason.NONE, "Send the **invoice**"), CONV, "agent-1",
                PLAN, null);
        JsonNode node = mapper.valueToTree(body);
        assertTrue(node.path("content").asText().contains("Send the \\*\\*invoice\\*\\*"), node.path("content").asText());
        assertTrue(node.path("allowed_mentions").path("parse").isEmpty());
        JsonNode buttons = node.path("components").path(0).path("components");
        assertEquals(3, buttons.size());
        assertEquals("eh:a:" + CONV + ":" + CARD, buttons.path(0).path("custom_id").asText());
        assertEquals(3, buttons.path(0).path("style").asInt());
        assertEquals("eh:r:" + CONV + ":" + CARD, buttons.path(1).path("custom_id").asText());
        assertEquals(4, buttons.path(1).path("style").asInt());
        assertEquals("eh:m:" + CONV + ":" + CARD, buttons.path(2).path("custom_id").asText());
        JsonNode planButton = node.path("components").path(1).path("components").path(0);
        assertTrue(planButton.path("disabled").asBoolean());
        assertEquals("eh:p:" + PLAN, planButton.path("custom_id").asText());
        node.path("components").forEach(row -> row.path("components")
                .forEach(c -> assertTrue(c.path("custom_id").asText().length() <= 100)));
    }

    @Test
    @DisplayName("a card without actions says why and has no buttons")
    void cardWithoutActions() {
        JsonNode node = mapper.valueToTree(DiscordHitlCards.approvalCard(plan(false, NoActionsReason.NO_APPROVERS, null), CONV, null, PLAN,
                null));
        assertTrue(node.path("components").isEmpty());
        assertTrue(node.path("content").asText().contains("hitlApproverUserIds"));
    }

    @Test
    void toolNamesAreListedAsCode() {
        var batch = new PendingToolCallBatch();
        var call = new PendingToolCallBatch.PendingToolCall();
        call.setToolName("send`mail");
        call.setArgumentsRaw("{\"secret\":\"x\"}");
        batch.setCalls(List.of(call));
        String content = mapper.valueToTree(DiscordHitlCards.approvalCard(plan(true, NoActionsReason.NONE, null), CONV, null, null, batch))
                .path("content").asText();
        assertTrue(content.contains("`send'mail`"), content);
        assertFalse(content.contains("secret"), "arguments are never shown");
    }

    @Test
    @DisplayName("the plan hash is read back from the signed message, and only a full hash counts")
    void planHashFromMessage() throws Exception {
        JsonNode card = mapper.valueToTree(DiscordHitlCards.approvalCard(plan(true, NoActionsReason.NONE, null), CONV, null, PLAN, null));
        var interaction = mapper.createObjectNode();
        interaction.set("message", card);
        assertEquals(PLAN, DiscordHitlCards.planHashOf(interaction));
        assertNull(DiscordHitlCards.planHashOf(mapper.readTree("{\"message\":{\"components\":[{\"components\":[{\"custom_id\":\"eh:p:abc\"}]}]}}")));
        assertNull(DiscordHitlCards.planHashOf(mapper.createObjectNode()));
        // bare hex is not a plan hash EDDI writes
        assertNull(DiscordHitlCards.planHashOf(mapper.readTree(
                "{\"message\":{\"components\":[{\"components\":[{\"custom_id\":\"eh:p:" + "ab".repeat(32) + "\"}]}]}}")));
    }

    @Test
    @DisplayName("a plan hash computed by HitlPlanHash is carried on the card and read back")
    void realPlanHash() {
        var batch = new PendingToolCallBatch();
        String hash = HitlPlanHash.forToolBatch(CONV, "agent-1", 3, batch);
        assertTrue(hash.startsWith(HitlPlanHash.VERSION_PREFIX), hash);
        JsonNode card = mapper.valueToTree(DiscordHitlCards.approvalCard(plan(true, NoActionsReason.NONE, null), CONV, null,
                HitlPlanHash.presentable(hash), null));
        JsonNode planButton = card.path("components").path(1).path("components").path(0);
        assertEquals("Plan " + hash.substring(3, 15), planButton.path("label").asText());
        assertTrue(planButton.path("custom_id").asText().length() <= 100);
        var interaction = mapper.createObjectNode();
        interaction.set("message", card);
        assertEquals(hash, DiscordHitlCards.planHashOf(interaction));
    }

    @Test
    @DisplayName("the card fits Discord's 2,000 characters whatever the reason and the tool names")
    void cardIsBounded() {
        var batch = new PendingToolCallBatch();
        List<PendingToolCall> calls = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            var call = new PendingToolCall();
            call.setToolName("t" + i + "_".repeat(300));
            calls.add(call);
        }
        batch.setCalls(calls);
        JsonNode card = mapper.valueToTree(DiscordHitlCards.approvalCard(plan(true, NoActionsReason.NONE, "*".repeat(5000)), CONV,
                "a".repeat(3000), PLAN, batch));
        assertTrue(card.path("content").asText().length() <= 2000, String.valueOf(card.path("content").asText().length()));
    }

    @Test
    @DisplayName("the modal: a decision select, a reason, and the edited answer only when editable")
    void modal() {
        JsonNode editable = mapper.valueToTree(DiscordHitlCards.reviewModal(CONV, CARD, true));
        assertEquals(9, editable.path("type").asInt());
        assertEquals("eh:s:" + CONV + ":" + CARD, editable.path("data").path("custom_id").asText());
        assertTrue(editable.path("data").path("title").asText().length() <= 45);
        JsonNode components = editable.path("data").path("components");
        assertEquals(3, components.size());
        components.forEach(c -> assertEquals(18, c.path("type").asInt()));
        assertEquals(3, components.path(0).path("component").path("type").asInt());
        assertEquals("verdict", components.path(0).path("component").path("custom_id").asText());
        assertEquals(4, components.path(1).path("component").path("type").asInt());
        assertEquals("answer", components.path(2).path("component").path("custom_id").asText());
        assertEquals(2, mapper.valueToTree(DiscordHitlCards.reviewModal(CONV, CARD, false)).path("data").path("components").size());
    }

    @Test
    @DisplayName("a modal submit is read from its Label-wrapped components")
    void submission() throws Exception {
        JsonNode node = mapper.readTree("""
                {"data":{"custom_id":"eh:s:x:y","components":[
                  {"type":18,"component":{"type":3,"custom_id":"verdict","values":["reject"]}},
                  {"type":18,"component":{"type":4,"custom_id":"reason","value":"  not now  "}},
                  {"type":18,"component":{"type":4,"custom_id":"answer","value":""}}]}}""");
        assertEquals(new DiscordHitlCards.Submission(false, "not now", null), DiscordHitlCards.submission(node));
        JsonNode unknown = mapper
                .readTree("{\"data\":{\"components\":[{\"type\":18,\"component\":{\"custom_id\":\"verdict\",\"values\":[\"maybe\"]}}]}}");
        assertNull(DiscordHitlCards.submission(unknown).approve());
        JsonNode longReason = mapper.readTree("{\"data\":{\"components\":[{\"type\":18,\"component\":{\"custom_id\":\"reason\",\"value\":\""
                + "x".repeat(2000) + "\"}}]}}");
        assertEquals(DiscordHitlCards.REASON_MAX, DiscordHitlCards.submission(longReason).reason().length());
    }

    @Test
    @DisplayName("an edited answer is kept as typed — leading indentation is content — and only a blank one counts as none")
    void anEditedAnswerIsNotTrimmed() {
        String typed = "    indented: code\n  key: value\n";
        var component = mapper.createObjectNode().put("type", 4).put("custom_id", "answer").put("value", typed);
        var node = mapper.createObjectNode();
        node.putObject("data").putArray("components").addObject().put("type", 18).set("component", component);
        assertEquals(typed, DiscordHitlCards.submission(node).editedAnswer());
        component.put("value", " \n ");
        assertNull(DiscordHitlCards.submission(node).editedAnswer());
        component.put("value", "y".repeat(5000));
        assertEquals(DiscordHitlCards.ANSWER_MAX, DiscordHitlCards.submission(node).editedAnswer().length());
    }

    @Test
    void resolvedCardDropsTheButtons() {
        JsonNode node = mapper.valueToTree(DiscordHitlCards.resolvedCard("✅ Approved"));
        assertEquals(7, node.path("type").asInt());
        assertTrue(node.path("data").path("components").isEmpty());
        assertEquals("✅ Approved", node.path("data").path("content").asText());
    }

    @Test
    void unknownPausePlanCarriesTheNote() {
        var unknown = new CardPlan(CardOutcome.POST, false, NoActionsReason.UNKNOWN_PAUSE, false, CARD, ChatHitlNotices.UNKNOWN_PAUSE,
                ChatHitlNotices.UNKNOWN_PAUSE_NOTE, null, null);
        String content = mapper.valueToTree(DiscordHitlCards.approvalCard(unknown, CONV, null, null, null)).path("content").asText();
        // Slack's wording ("send another message") cannot work here: an
        // interactions-mode thread ignores ordinary messages, so the card names the
        // integration's own slash command instead.
        assertFalse(content.contains(ChatHitlNotices.UNKNOWN_PAUSE_NOTE));
        assertTrue(content.contains("run `/eddi` in its thread"), content);
        assertTrue(content.contains("Manager or via the API"), content);
        String renamed = mapper.valueToTree(DiscordHitlCards.approvalCard(unknown, CONV, null, null, null, "ask")).path("content").asText();
        assertTrue(renamed.contains("run `/ask` in its thread"), renamed);
    }
}
