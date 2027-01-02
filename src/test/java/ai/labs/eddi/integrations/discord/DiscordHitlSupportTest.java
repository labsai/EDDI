/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision.HitlVerdict;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter;
import ai.labs.eddi.integrations.channels.hitl.ChannelApproverAuthority;
import ai.labs.eddi.integrations.discord.DiscordRestTransport.DiscordResponse;
import ai.labs.eddi.integrations.slack.hitl.ISlackApprovalRecordStore;
import ai.labs.eddi.integrations.slack.hitl.ISlackApprovalRecordStore.SlackApprovalRecord;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("DiscordHitlSupport")
class DiscordHitlSupportTest {

    static final String APP = "111222333444555666";
    static final String GUILD = "123456789012345678";
    static final String CHANNEL = "987654321098765432";
    static final String THREAD = "444444444444444444";
    static final String APPROVER = "222222222222222222";
    static final String OTHER = "333333333333333333";
    static final String KEY = "ab".repeat(32);
    static final String CONV = DiscordHitlCardsTest.CONV;
    static final String CARD = DiscordHitlCardsTest.CARD;
    static final String PLAN = DiscordHitlCardsTest.PLAN;
    static final Instant PAUSED_AT = Instant.ofEpochMilli(1_700_000_000_000L);
    static final String PAUSE_EPOCH = "1700000000000";
    static final String PLAN_CHANGED = DiscordHitlSupport.PLAN_CHANGED.formatted("eddi");
    static final String NOT_APPLIED = DiscordHitlSupport.NOT_APPLIED.formatted("eddi");

    private final ObjectMapper mapper = new ObjectMapper();
    private ChannelTargetRouter router;
    private IConversationService conversations;
    private DiscordApiClient api;
    private ISlackApprovalRecordStore records;
    private SimpleMeterRegistry meters;
    private DiscordHitlSupport hitl;
    private ChannelIntegrationConfiguration integration;

    @BeforeEach
    void setUp() throws Exception {
        router = mock(ChannelTargetRouter.class);
        conversations = mock(IConversationService.class);
        api = mock(DiscordApiClient.class);
        records = mock(ISlackApprovalRecordStore.class);
        meters = new SimpleMeterRegistry();
        hitl = new DiscordHitlSupport(router, conversations, api, records, new DiscordMetrics(meters));
        hitl.correctionRepeat = Duration.ZERO;
        hitl.bookmarkReadDelayMs = 0;
        integration = new ChannelIntegrationConfiguration();
        integration.setName("dev");
        integration.setChannelType("discord");
        Map<String, String> pc = new HashMap<>();
        pc.put("applicationId", APP);
        pc.put("publicKey", KEY);
        pc.put("allowedGuildIds", GUILD);
        pc.put("channelId", CHANNEL);
        pc.put("hitlApproverUserIds", APPROVER);
        integration.setPlatformConfig(pc);
        when(router.getIntegration("discord", CHANNEL)).thenReturn(Optional.of(integration));
        when(records.findBySubject("discord|dev", CONV)).thenReturn(List.of(record(CARD, PAUSE_EPOCH)));
        when(conversations.getConversationMemorySnapshot(CONV)).thenReturn(paused());
        when(api.followup(any(), any(), anyString(), anyBoolean())).thenReturn(new DiscordResponse(200, mapper.createObjectNode(), 0));
        when(api.editOriginal(any(), any(), anyString())).thenReturn(new DiscordResponse(200, mapper.createObjectNode(), 0));
    }

    @AfterEach
    void tearDown() {
        hitl.shutdown();
    }

    static SlackApprovalRecord record(String cardId, String pauseEpoch) {
        return new SlackApprovalRecord("discord|dev", CONV, pauseEpoch, cardId, THREAD, Instant.EPOCH, Instant.MAX);
    }

    static ConversationMemorySnapshot paused() {
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.AWAITING_HUMAN);
        snapshot.setHitlPausedAt(PAUSED_AT);
        snapshot.setHitlPauseReason("send the invoice");
        return snapshot;
    }

    /** A click on the card, in the thread under the bound channel. */
    ObjectNode click(char verb, String userId) {
        ObjectNode node = mapper.createObjectNode();
        node.put("id", "555555555555555555");
        node.put("type", 3);
        node.put("application_id", APP);
        node.put("token", "interaction-token");
        node.put("guild_id", GUILD);
        node.put("channel_id", THREAD);
        node.putObject("channel").put("id", THREAD).put("type", 11).put("parent_id", CHANNEL);
        node.putObject("member").putObject("user").put("id", userId);
        node.putObject("authorizing_integration_owners").put("0", GUILD);
        node.putObject("data").put("custom_id", DiscordHitlCards.customId(verb, CONV, CARD)).put("component_type", 2);
        ArrayNode rows = node.putObject("message").putArray("components");
        rows.addObject().putArray("components").addObject().put("custom_id", "eh:p:" + PLAN).put("disabled", true);
        return node;
    }

    ObjectNode submit(String verdict, String reason, String answer) {
        ObjectNode node = click(DiscordHitlCards.SUBMIT, APPROVER);
        node.put("type", 5);
        ObjectNode data = node.putObject("data");
        data.put("custom_id", DiscordHitlCards.customId(DiscordHitlCards.SUBMIT, CONV, CARD));
        ArrayNode components = data.putArray("components");
        if (verdict != null) {
            components.addObject().put("type", 18).putObject("component").put("type", 3).put("custom_id", "verdict").putArray("values")
                    .add(verdict);
        }
        if (reason != null) {
            components.addObject().put("type", 18).putObject("component").put("type", 4).put("custom_id", "reason").put("value", reason);
        }
        if (answer != null) {
            components.addObject().put("type", 18).putObject("component").put("type", 4).put("custom_id", "answer").put("value", answer);
        }
        return node;
    }

    private JsonNode handle(JsonNode node) {
        return mapper.valueToTree(hitl.handle(APP, KEY, node));
    }

    private HitlDecision resumedDecision() throws Exception {
        var captor = ArgumentCaptor.forClass(HitlDecision.class);
        verify(conversations, timeout(2000)).resumeConversation(eq(CONV), captor.capture(), any());
        return captor.getValue();
    }

    private void verifyNoResume() throws Exception {
        verify(conversations, after(200).never()).resumeConversation(anyString(), any(), any());
    }

    private double count(String outcome) {
        var counter = meters.find("eddi_discord_hitl_total").tag("outcome", outcome).counter();
        return counter == null ? 0 : counter.count();
    }

    @Nested
    @DisplayName("deciding")
    class Deciding {

        @Test
        @DisplayName("an approver's Approve resumes with the pause id, the card's plan and discord:<user>, and updates the card")
        void approve() throws Exception {
            JsonNode response = handle(click(DiscordHitlCards.APPROVE, APPROVER));
            assertEquals(7, response.path("type").asInt());
            assertTrue(response.path("data").path("components").isEmpty());
            assertTrue(response.path("data").path("content").asText().startsWith("✅ Approved by <@" + APPROVER + ">"));
            HitlDecision decision = resumedDecision();
            assertEquals(HitlVerdict.APPROVED, decision.getVerdict());
            assertEquals(PAUSE_EPOCH, decision.getPauseId());
            assertEquals(PLAN, decision.getPlanHash());
            assertEquals("discord:" + APPROVER, decision.getDecidedBy());
            assertEquals(1, count("decision_accepted"));
        }

        @Test
        void reject() throws Exception {
            handle(click(DiscordHitlCards.REJECT, APPROVER));
            assertEquals(HitlVerdict.REJECTED, resumedDecision().getVerdict());
        }

        @Test
        @DisplayName("someone not in hitlApproverUserIds is refused, privately, and nothing resumes")
        void notAnApprover() throws Exception {
            JsonNode response = handle(click(DiscordHitlCards.APPROVE, OTHER));
            assertEquals(4, response.path("type").asInt());
            assertEquals(64, response.path("data").path("flags").asInt());
            assertEquals(DiscordHitlSupport.NOT_AN_APPROVER, response.path("data").path("content").asText());
            verifyNoResume();
        }

        @Test
        @DisplayName("a list that may not (any more) decide for the agent is refused, privately, and nothing resumes")
        void notEntitled() throws Exception {
            var snapshot = paused();
            snapshot.setAgentId("agent-p");
            snapshot.setAgentVersion(3);
            when(conversations.getConversationMemorySnapshot(CONV)).thenReturn(snapshot);
            hitl.approverAuthority = mock(ChannelApproverAuthority.class);

            JsonNode response = handle(click(DiscordHitlCards.APPROVE, APPROVER));
            assertEquals(4, response.path("type").asInt());
            assertEquals(ChannelApproverAuthority.NOT_ENTITLED_REFUSAL, response.path("data").path("content").asText());
            assertEquals(4, handle(click(DiscordHitlCards.REVIEW, APPROVER)).path("type").asInt(), "no modal either");
            verifyNoResume();

            when(hitl.approverAuthority.mayDecideForAgent(integration, "agent-p", 3)).thenReturn(true);
            assertEquals(7, handle(click(DiscordHitlCards.APPROVE, APPROVER)).path("type").asInt());
            resumedDecision();
        }

        @Test
        @DisplayName("no approver list means no decisions")
        void noApprovers() throws Exception {
            var pc = integration.getPlatformConfig();
            pc.remove("hitlApproverUserIds");
            integration.setPlatformConfig(pc);
            assertEquals(DiscordHitlSupport.NOT_AN_APPROVER, handle(click(DiscordHitlCards.APPROVE, APPROVER)).path("data").path("content")
                    .asText());
            verifyNoResume();
        }

        @Test
        @DisplayName("a click from a channel no integration of this application serves is refused")
        void foreignChannel() throws Exception {
            when(router.getIntegration("discord", CHANNEL)).thenReturn(Optional.empty());
            assertEquals(DiscordHitlSupport.NOT_THIS_CARD, handle(click(DiscordHitlCards.APPROVE, APPROVER)).path("data").path("content")
                    .asText());
            verifyNoResume();
        }

        @Test
        @DisplayName("the serving integration must hold the key that verified the click")
        void otherKey() throws Exception {
            JsonNode response = mapper.valueToTree(hitl.handle(APP, "cd".repeat(32), click(DiscordHitlCards.APPROVE, APPROVER)));
            assertEquals(DiscordHitlSupport.NOT_THIS_CARD, response.path("data").path("content").asText());
            verifyNoResume();
        }

        @Test
        @DisplayName("a user install or another guild is refused")
        void userInstallAndOtherGuild() throws Exception {
            ObjectNode node = click(DiscordHitlCards.APPROVE, APPROVER);
            node.putObject("authorizing_integration_owners").put("1", APPROVER);
            assertEquals(DiscordHitlSupport.NOT_THIS_CARD, handle(node).path("data").path("content").asText());
            node = click(DiscordHitlCards.APPROVE, APPROVER);
            node.put("guild_id", "923456789012345678");
            node.putObject("authorizing_integration_owners").put("0", "923456789012345678");
            assertEquals(DiscordHitlSupport.NOT_THIS_CARD, handle(node).path("data").path("content").asText());
            verifyNoResume();
        }

        @Test
        @DisplayName("a card id this integration did not record is refused")
        void unknownCard() throws Exception {
            when(records.findBySubject("discord|dev", CONV)).thenReturn(List.of(record("ZZZZZZZZZZZZZZZZZZZZZZ", PAUSE_EPOCH)));
            assertEquals(DiscordHitlSupport.NOT_THIS_CARD, handle(click(DiscordHitlCards.APPROVE, APPROVER)).path("data").path("content")
                    .asText());
            verifyNoResume();
        }

        @Test
        @DisplayName("a card of an earlier pause, or of a conversation no longer paused, is shown as resolved")
        void staleCards() throws Exception {
            when(records.findBySubject("discord|dev", CONV)).thenReturn(List.of(record(CARD, "1600000000000")));
            JsonNode earlier = handle(click(DiscordHitlCards.APPROVE, APPROVER));
            assertEquals(7, earlier.path("type").asInt());
            assertEquals(DiscordHitlSupport.ALREADY_RESOLVED, earlier.path("data").path("content").asText());
            when(records.findBySubject("discord|dev", CONV)).thenReturn(List.of(record(CARD, PAUSE_EPOCH)));
            var ended = new ConversationMemorySnapshot();
            ended.setConversationState(ConversationState.READY);
            // a resumed conversation may still carry the old pause time: the state decides
            ended.setHitlPausedAt(PAUSED_AT);
            when(conversations.getConversationMemorySnapshot(CONV)).thenReturn(ended);
            assertEquals(DiscordHitlSupport.ALREADY_RESOLVED, handle(click(DiscordHitlCards.APPROVE, APPROVER)).path("data").path("content")
                    .asText());
            verifyNoResume();
        }

        @Test
        @DisplayName("unreadable records or pause ask for a retry instead of guessing")
        void unreadable() throws Exception {
            when(records.findBySubject("discord|dev", CONV)).thenThrow(new IllegalStateException("db"));
            assertEquals(DiscordHitlSupport.RETRY, handle(click(DiscordHitlCards.APPROVE, APPROVER)).path("data").path("content").asText());
            verifyNoResume();
        }

        @Test
        @DisplayName("Review opens the modal, without an answer field for a pause whose answer is not editable")
        void reviewOpensTheModal() throws Exception {
            JsonNode response = handle(click(DiscordHitlCards.REVIEW, APPROVER));
            assertEquals(9, response.path("type").asInt());
            assertEquals("eh:s:" + CONV + ":" + CARD, response.path("data").path("custom_id").asText());
            assertEquals(2, response.path("data").path("components").size());
            verifyNoResume();
        }

        @Test
        @DisplayName("Review by a non-approver gets no modal")
        void reviewNeedsAnApprover() {
            assertEquals(4, handle(click(DiscordHitlCards.REVIEW, OTHER)).path("type").asInt());
        }

        @Test
        @DisplayName("the modal's reject with a reason resumes with the reason as the note")
        void modalReject() throws Exception {
            JsonNode response = handle(submit("reject", "wrong account", null));
            assertTrue(response.path("data").path("content").asText().contains("wrong account"));
            HitlDecision decision = resumedDecision();
            assertEquals(HitlVerdict.REJECTED, decision.getVerdict());
            assertEquals("wrong account", decision.getNote());
            assertEquals(PLAN, decision.getPlanHash());
        }

        @Test
        @DisplayName("an edited answer is validated before anything is acknowledged; a rejection ignores it")
        void editedAnswer() throws Exception {
            handle(submit("approve", null, "better answer"));
            HitlDecision decision = resumedDecision();
            assertEquals("better answer", decision.getEditedAnswer());
            verify(conversations).validateHitlDecision(eq(CONV), any());

            doThrow(new IllegalArgumentException("not editable")).when(conversations).validateHitlDecision(eq(CONV), any());
            JsonNode refused = handle(submit("approve", null, "x"));
            assertEquals(4, refused.path("type").asInt());
            assertTrue(refused.path("data").path("content").asText().contains("not editable"));
        }

        @Test
        @DisplayName("a rejection from the modal drops an edited answer and validates nothing")
        void rejectionDropsTheEditedAnswer() throws Exception {
            handle(submit("reject", "no", "better answer"));
            HitlDecision decision = resumedDecision();
            assertEquals(HitlVerdict.REJECTED, decision.getVerdict());
            assertEquals(null, decision.getEditedAnswer());
            verify(conversations, never()).validateHitlDecision(anyString(), any());
        }

        @Test
        void modalWithoutDecision() throws Exception {
            assertEquals(DiscordHitlSupport.NO_DECISION, handle(submit(null, "x", null)).path("data").path("content").asText());
            verifyNoResume();
        }

        @Test
        @DisplayName("a submit custom id on a click, or a click id on a submit, is refused")
        void verbAndTypeMustAgree() throws Exception {
            ObjectNode node = click(DiscordHitlCards.SUBMIT, APPROVER);
            assertEquals(4, handle(node).path("type").asInt());
            ObjectNode submit = submit("approve", null, null);
            ((ObjectNode) submit.path("data")).put("custom_id", DiscordHitlCards.customId(DiscordHitlCards.APPROVE, CONV, CARD));
            assertEquals(4, handle(submit).path("type").asInt());
            verifyNoResume();
        }

        @Test
        @DisplayName("a refused resume (the plan changed) corrects the card and frees the pause for a new card")
        void planChanged() throws Exception {
            doThrow(new IConversationService.PlanMismatchException("changed")).when(conversations).resumeConversation(eq(CONV), any(), any());
            handle(click(DiscordHitlCards.APPROVE, APPROVER));
            verify(api, timeout(2000)).editOriginal(eq(integration), any(), eq(PLAN_CHANGED));
            verify(records, timeout(2000)).deleteCard("discord|dev", CONV, PAUSE_EPOCH, CARD);
            verify(api, never()).followup(any(), any(), anyString(), anyBoolean());
        }

        @Test
        @DisplayName("the correction is written again after Discord's response window, so the click's own verdict cannot overwrite it")
        void correctionIsRepeated() throws Exception {
            hitl.correctionRepeat = Duration.ofMillis(50);
            doThrow(new IConversationService.PlanMismatchException("changed")).when(conversations).resumeConversation(eq(CONV), any(), any());
            handle(click(DiscordHitlCards.APPROVE, APPROVER));
            verify(api, timeout(2000).times(2)).editOriginal(eq(integration), any(), eq(PLAN_CHANGED));
        }

        @Test
        @DisplayName("the decision's claim is released before the repeat, so a new card for the pause can be decided at once")
        void claimReleasedBeforeTheRepeat() throws Exception {
            hitl.correctionRepeat = Duration.ofSeconds(30);
            doThrow(new IConversationService.PlanMismatchException("changed")).when(conversations).resumeConversation(eq(CONV), any(), any());
            handle(click(DiscordHitlCards.APPROVE, APPROVER));
            verify(api, timeout(2000)).editOriginal(eq(integration), any(), eq(PLAN_CHANGED));
            long until = System.currentTimeMillis() + 2000;
            while (!hitl.deciding.isEmpty() && System.currentTimeMillis() < until) {
                Thread.sleep(10);
            }
            // Still inside the 30 s repeat window, yet nothing is being decided.
            assertTrue(hitl.deciding.isEmpty());
            verify(api, times(1)).editOriginal(eq(integration), any(), eq(PLAN_CHANGED));
        }

        @Test
        @DisplayName("a pause decided elsewhere in the meantime corrects the card and keeps the record")
        void decidedElsewhere() throws Exception {
            doThrow(new IConversationService.PauseMismatchException("other pause")).when(conversations).resumeConversation(eq(CONV), any(),
                    any());
            handle(click(DiscordHitlCards.REJECT, APPROVER));
            verify(api, timeout(2000)).editOriginal(eq(integration), any(), eq(DiscordHitlSupport.DECIDED_ELSEWHERE));
            verify(records, after(200).never()).deleteCard(anyString(), anyString(), anyString(), anyString());
        }

        @Test
        @DisplayName("a plain conflict while still paused (agent not deployed) frees the pause for a new card")
        void notAppliedWhileStillPaused() throws Exception {
            doThrow(new IllegalStateException("agent not deployed")).when(conversations).resumeConversation(eq(CONV), any(), any());
            handle(click(DiscordHitlCards.APPROVE, APPROVER));
            verify(api, timeout(2000)).editOriginal(eq(integration), any(), eq(NOT_APPLIED));
            verify(records, timeout(2000)).deleteCard("discord|dev", CONV, PAUSE_EPOCH, CARD);
        }

        @Test
        @DisplayName("a plain conflict once the pause is gone means it was decided elsewhere")
        void plainConflictAfterThePause() throws Exception {
            doAnswer(inv -> {
                var ended = new ConversationMemorySnapshot();
                ended.setConversationState(ConversationState.READY);
                when(conversations.getConversationMemorySnapshot(CONV)).thenReturn(ended);
                throw new IllegalStateException("not awaiting");
            }).when(conversations).resumeConversation(eq(CONV), any(), any());
            handle(click(DiscordHitlCards.APPROVE, APPROVER));
            verify(api, timeout(2000)).editOriginal(eq(integration), any(), eq(DiscordHitlSupport.DECIDED_ELSEWHERE));
            verify(records, after(200).never()).deleteCard(anyString(), anyString(), anyString(), anyString());
        }

        @Test
        @DisplayName("a resume the engine accepts and then drops (onSkipped, no exception) corrects the card and frees the pause")
        void aSkippedResumeCorrectsTheCard() throws Exception {
            doAnswer(inv -> {
                IConversationService.ConversationResponseHandler handler = inv.getArgument(2);
                handler.onSkipped(null);
                return null;
            }).when(conversations).resumeConversation(eq(CONV), any(), any());
            handle(click(DiscordHitlCards.APPROVE, APPROVER));
            verify(api, timeout(2000)).editOriginal(eq(integration), any(), eq(NOT_APPLIED));
            verify(records, timeout(2000)).deleteCard("discord|dev", CONV, PAUSE_EPOCH, CARD);
        }

        @Test
        @DisplayName("the recovery notice names the integration's slash command: an ordinary message does not reach EDDI")
        void theNoticeNamesTheCommand() throws Exception {
            Map<String, String> pc = new HashMap<>(integration.getPlatformConfig());
            pc.put("commandName", "ask");
            integration.setPlatformConfig(pc);
            doThrow(new IllegalStateException("agent not deployed")).when(conversations).resumeConversation(eq(CONV), any(), any());
            handle(click(DiscordHitlCards.APPROVE, APPROVER));
            String notice = DiscordHitlSupport.NOT_APPLIED.formatted("ask");
            assertTrue(notice.contains("`/ask`"));
            verify(api, timeout(2000)).editOriginal(eq(integration), any(), eq(notice));
        }

        @Test
        @DisplayName("a refused card whose pause has another card's record by now leaves that record, so the new card's buttons work")
        void aRefusalKeepsAReplacementCardsRecord() throws Exception {
            // The refusal's cleanup is one conditional delete bound to the refused card's
            // id: the store removes nothing when a replacement card has been recorded for
            // the same pause (it answers false), however late that happened.
            when(records.deleteCard("discord|dev", CONV, PAUSE_EPOCH, CARD)).thenReturn(false);
            doThrow(new IConversationService.PlanMismatchException("changed")).when(conversations).resumeConversation(eq(CONV), any(), any());
            handle(click(DiscordHitlCards.APPROVE, APPROVER));
            verify(api, timeout(2000)).editOriginal(eq(integration), any(), eq(PLAN_CHANGED));
            verify(records, timeout(2000)).deleteCard("discord|dev", CONV, PAUSE_EPOCH, CARD);
            verify(records, never()).delete(anyString(), anyString(), anyString());
        }

        @Test
        @DisplayName("a correction Discord refuses is sent as a private follow-up instead, and counted")
        void aRefusedCorrectionIsSentAsAFollowup() throws Exception {
            when(api.editOriginal(any(), any(), anyString())).thenReturn(new DiscordResponse(404, mapper.createObjectNode(), 0));
            doThrow(new IConversationService.PlanMismatchException("changed")).when(conversations).resumeConversation(eq(CONV), any(), any());
            handle(click(DiscordHitlCards.APPROVE, APPROVER));
            verify(api, timeout(2000)).followup(eq(integration), any(), eq(PLAN_CHANGED), eq(true));
            for (int i = 0; i < 200 && count("correction_failed") == 0; i++) {
                Thread.sleep(10);
            }
            assertEquals(1, count("correction_failed"));
        }

        @Test
        @DisplayName("a worker that released its claim early does not remove the claim of a decision taken from a newer card")
        void anEarlyReleaseOnlyEndsItsOwnClaim() throws Exception {
            // No timing window: the first worker's repeated correction is held (its
            // second edit blocks) until the second decision holds its claim, so the
            // order the test checks is the order that happens, however the threads run.
            hitl.correctionRepeat = Duration.ofMillis(1);
            var second = new CountDownLatch(1);
            var secondHoldsItsClaim = new CountDownLatch(1);
            var edits = new AtomicInteger();
            var firstWorkerEnded = new CountDownLatch(1);
            var releases = new AtomicInteger();
            var claims = new ConcurrentHashMap<String, String>() {
                @Override
                public boolean remove(Object key, Object value) {
                    boolean removed = super.remove(key, value);
                    // The first worker releases twice (before its repeat, then at its end).
                    if (releases.incrementAndGet() == 2) {
                        firstWorkerEnded.countDown();
                    }
                    return removed;
                }
            };
            hitl.deciding = claims;
            when(api.editOriginal(any(), any(), anyString())).thenAnswer(inv -> {
                if (edits.incrementAndGet() == 2) {
                    secondHoldsItsClaim.await(5, TimeUnit.SECONDS);
                }
                return new DiscordResponse(200, mapper.createObjectNode(), 0);
            });
            doThrow(new IConversationService.PlanMismatchException("changed")).doAnswer(inv -> {
                second.await(5, TimeUnit.SECONDS);
                return null;
            }).when(conversations).resumeConversation(eq(CONV), any(), any());
            try {
                handle(click(DiscordHitlCards.APPROVE, APPROVER));
                // The first worker has released its claim (the repeat's start) and is held
                // in the repeated correction.
                verify(api, timeout(2000).times(2)).editOriginal(eq(integration), any(), eq(PLAN_CHANGED));
                for (int i = 0; i < 200 && !hitl.deciding.isEmpty(); i++) {
                    Thread.sleep(10);
                }
                assertTrue(hitl.deciding.isEmpty(), "the first worker released its claim before repeating");
                // A decision for the same pause, while the first worker is still repeating.
                assertEquals(7, handle(click(DiscordHitlCards.REJECT, APPROVER)).path("type").asInt());
                assertFalse(hitl.deciding.isEmpty(), "the second decision holds its claim");
                // Only now may the first worker finish its repeat and end.
                secondHoldsItsClaim.countDown();
                // The first worker's end is its final claim release: wait for exactly that.
                assertTrue(firstWorkerEnded.await(5, TimeUnit.SECONDS), "the first worker ended");
                assertFalse(hitl.deciding.isEmpty(), "the first worker's end did not remove the second decision's claim");
                assertEquals(DiscordHitlSupport.BEING_DECIDED,
                        handle(click(DiscordHitlCards.APPROVE, APPROVER)).path("data").path("content").asText());
            } finally {
                secondHoldsItsClaim.countDown();
                second.countDown();
            }
        }

        @Test
        @DisplayName("a second click while the first decision is being applied is refused privately and changes nothing")
        void secondClickWhileApplying() throws Exception {
            var release = new CountDownLatch(1);
            doAnswer(inv -> {
                release.await(5, TimeUnit.SECONDS);
                return null;
            }).when(conversations).resumeConversation(eq(CONV), any(), any());
            assertEquals(7, handle(click(DiscordHitlCards.APPROVE, APPROVER)).path("type").asInt());
            JsonNode second = handle(click(DiscordHitlCards.REJECT, APPROVER));
            release.countDown();
            assertEquals(4, second.path("type").asInt());
            assertEquals(DiscordHitlSupport.BEING_DECIDED, second.path("data").path("content").asText());
            verify(conversations, timeout(2000).times(1)).resumeConversation(eq(CONV), any(), any());
            // once applied, the claim is released (waited for, bounded, not slept past)
            for (int i = 0; i < 200 && !hitl.deciding.isEmpty(); i++) {
                Thread.sleep(10);
            }
            assertTrue(hitl.deciding.isEmpty(), "the claim was not released");
            assertEquals(7, handle(click(DiscordHitlCards.APPROVE, APPROVER)).path("type").asInt());
        }
    }

    @Nested
    @DisplayName("posting")
    class Posting {

        private final DiscordResponse ok = new DiscordResponse(200, new ObjectMapper().createObjectNode(), 0);

        @Test
        @DisplayName("the card is recorded for its pause before it is posted, with buttons for the approvers")
        @SuppressWarnings("unchecked")
        void recordsThenPosts() {
            when(records.tryRecord(eq("discord|dev"), eq(CONV), eq(PAUSE_EPOCH), anyString(), eq(THREAD))).thenReturn(true);
            when(api.createMessage(eq(integration), eq(THREAD), any(Map.class))).thenReturn(ok);
            assertTrue(hitl.notifyApprovers(integration, THREAD, CONV, "agent-1", paused()));
            var body = ArgumentCaptor.forClass(Map.class);
            verify(api).createMessage(eq(integration), eq(THREAD), body.capture());
            JsonNode card = mapper.valueToTree(body.getValue());
            assertFalse(card.path("components").isEmpty());
            assertEquals(1, count("card_posted"));
        }

        @Test
        @DisplayName("a pause that already has a card gets none")
        @SuppressWarnings("unchecked")
        void alreadyPosted() {
            when(records.tryRecord(anyString(), anyString(), anyString(), anyString(), anyString())).thenReturn(false);
            assertFalse(hitl.notifyApprovers(integration, THREAD, CONV, "agent-1", paused()));
            verify(api, never()).createMessage(any(), anyString(), any(Map.class));
        }

        @Test
        @DisplayName("an undelivered card's record is deleted, so a later message can post it")
        @SuppressWarnings("unchecked")
        void undeliveredCardIsForgotten() {
            when(records.tryRecord(anyString(), anyString(), anyString(), anyString(), anyString())).thenReturn(true);
            when(api.createMessage(eq(integration), eq(THREAD), any(Map.class))).thenThrow(new DiscordDeliveryException("down"));
            assertFalse(hitl.notifyApprovers(integration, THREAD, CONV, "agent-1", paused()));
            // Bound to the card that failed: a replacement posted meanwhile keeps its
            // record.
            var cardId = ArgumentCaptor.forClass(String.class);
            verify(records).tryRecord(anyString(), anyString(), anyString(), cardId.capture(), anyString());
            verify(records).deleteCard("discord|dev", CONV, PAUSE_EPOCH, cardId.getValue());
            verify(records, never()).delete(anyString(), anyString(), anyString());
        }

        @Test
        @DisplayName("a card Discord refuses is forgotten too")
        @SuppressWarnings("unchecked")
        void refusedCardIsForgotten() {
            when(records.tryRecord(anyString(), anyString(), anyString(), anyString(), anyString())).thenReturn(true);
            when(api.createMessage(eq(integration), eq(THREAD), any(Map.class)))
                    .thenReturn(new DiscordResponse(403, new ObjectMapper().createObjectNode(), 0));
            assertFalse(hitl.notifyApprovers(integration, THREAD, CONV, "agent-1", paused()));
            var cardId = ArgumentCaptor.forClass(String.class);
            verify(records).tryRecord(anyString(), anyString(), anyString(), cardId.capture(), anyString());
            verify(records).deleteCard("discord|dev", CONV, PAUSE_EPOCH, cardId.getValue());
            verify(records, never()).delete(anyString(), anyString(), anyString());
            assertEquals(0, count("card_posted"));
        }

        @Test
        @DisplayName("a list that may not decide for the agent: a card without buttons that says so")
        @SuppressWarnings("unchecked")
        void notEntitledNoButtons() {
            hitl.approverAuthority = mock(ChannelApproverAuthority.class);
            when(records.tryRecord(anyString(), anyString(), anyString(), anyString(), anyString())).thenReturn(true);
            when(api.createMessage(eq(integration), eq(THREAD), any(Map.class))).thenReturn(ok);
            hitl.notifyApprovers(integration, THREAD, CONV, "agent-1", paused());
            var body = ArgumentCaptor.forClass(Map.class);
            verify(api).createMessage(eq(integration), eq(THREAD), body.capture());
            JsonNode card = mapper.valueToTree(body.getValue());
            assertTrue(card.path("components").isEmpty());
            assertTrue(card.path("content").asText().contains(ChannelApproverAuthority.NOT_ENTITLED_NOTE), card.toString());
        }

        @Test
        @DisplayName("without approvers the card is a notification without buttons")
        @SuppressWarnings("unchecked")
        void noApproversNoButtons() {
            var pc = integration.getPlatformConfig();
            pc.remove("hitlApproverUserIds");
            integration.setPlatformConfig(pc);
            when(records.tryRecord(anyString(), anyString(), anyString(), anyString(), anyString())).thenReturn(true);
            when(api.createMessage(eq(integration), eq(THREAD), any(Map.class))).thenReturn(ok);
            hitl.notifyApprovers(integration, THREAD, CONV, "agent-1", paused());
            var body = ArgumentCaptor.forClass(Map.class);
            verify(api).createMessage(eq(integration), eq(THREAD), body.capture());
            assertTrue(mapper.valueToTree(body.getValue()).path("components").isEmpty());
        }

        @Test
        void bookmarkIsReadUntilPaused() throws Exception {
            var notYet = new ConversationMemorySnapshot();
            notYet.setConversationState(ConversationState.IN_PROGRESS);
            when(conversations.getConversationMemorySnapshot(CONV)).thenReturn(notYet, paused());
            assertEquals(ConversationState.AWAITING_HUMAN, hitl.loadBookmark(CONV).getConversationState());
        }
    }
}
