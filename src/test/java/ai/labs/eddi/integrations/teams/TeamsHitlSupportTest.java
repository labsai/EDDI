/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.hitl.audit.HitlChannel;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision.HitlVerdict;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.integrations.channels.ChannelConnectionCredentials;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter;
import ai.labs.eddi.integrations.channels.hitl.ChatHitlNotices;
import ai.labs.eddi.integrations.slack.hitl.ISlackApprovalRecordStore;
import ai.labs.eddi.integrations.slack.hitl.ISlackApprovalRecordStore.SlackApprovalRecord;
import ai.labs.eddi.integrations.teams.refs.ITeamsConversationReferenceStore;
import ai.labs.eddi.integrations.teams.refs.ITeamsConversationReferenceStore.TeamsConversationReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SuppressWarnings("unchecked")
class TeamsHitlSupportTest {

    static final String APP = "11111111-2222-3333-4444-555555555555";
    static final String TENANT = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee";
    static final String APPROVER = "33333333-2222-3333-4444-555555555555";
    static final String STRANGER = "44444444-2222-3333-4444-555555555555";
    static final String APPROVALS = "19:approvals@thread.tacv2";
    static final String SERVICE_URL = "https://smba.trafficmanager.net/emea/";
    static final String SUBJECT = "conv-1";
    static final Instant PAUSED_AT = Instant.ofEpochMilli(1_700_000_000_000L);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ChannelTargetRouter router;
    private ChannelConnectionCredentials credentials;
    private IConversationService conversationService;
    private TeamsConnectorClient connector;
    private ITeamsConversationReferenceStore references;
    private ISlackApprovalRecordStore records;
    private TeamsHitlSupport hitl;
    private ChannelIntegrationConfiguration integration;

    @BeforeEach
    void setUp() throws Exception {
        router = mock(ChannelTargetRouter.class);
        credentials = mock(ChannelConnectionCredentials.class);
        when(credentials.holdsRequiredIdentity(any(), any())).thenReturn(true);
        conversationService = mock(IConversationService.class);
        connector = mock(TeamsConnectorClient.class);
        references = mock(ITeamsConversationReferenceStore.class);
        records = mock(ISlackApprovalRecordStore.class);
        hitl = new TeamsHitlSupport(router, new TeamsChannelType(), credentials, conversationService, connector, references, records,
                TeamsMetrics.none());
        integration = new ChannelIntegrationConfiguration();
        integration.setName("helpdesk");
        integration.setChannelType("teams");
        Map<String, String> pc = new HashMap<>();
        pc.put("appId", APP);
        pc.put("tenantId", TENANT);
        pc.put("connection", "teams-bot");
        pc.put("hitlApprovalConversationId", APPROVALS);
        pc.put("hitlApproverAadObjectIds", APPROVER);
        integration.setPlatformConfig(pc);
        when(router.getIntegrationByName("teams", "helpdesk")).thenReturn(Optional.of(integration));
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.AWAITING_HUMAN);
        snapshot.setHitlPausedAt(PAUSED_AT);
        when(conversationService.getConversationMemorySnapshot(SUBJECT)).thenReturn(snapshot);
        when(records.findBySubject("teams|helpdesk", SUBJECT)).thenReturn(List.of(new SlackApprovalRecord("teams|helpdesk", SUBJECT,
                ChatHitlNotices.pauseEpochOf(PAUSED_AT), "card-1", APPROVALS, PAUSED_AT, PAUSED_AT.plusSeconds(3600))));
    }

    private JsonNode invoke(String verb, String user, String conversation, Map<String, Object> extra) {
        Map<String, Object> data = new HashMap<>(Map.of("eddiHitl", "1", "integration", "helpdesk", "subject", SUBJECT, "card", "card-1"));
        data.putAll(extra);
        Map<String, Object> activity = new HashMap<>();
        activity.put("type", "invoke");
        activity.put("name", "adaptiveCard/action");
        activity.put("serviceUrl", SERVICE_URL);
        activity.put("from", Map.of("id", "29:x", "aadObjectId", user, "name", "Ann *Admin*"));
        activity.put("recipient", Map.of("id", "28:" + APP));
        activity.put("conversation", Map.of("id", conversation, "conversationType", "channel"));
        activity.put("channelData", Map.of("tenant", Map.of("id", TENANT)));
        activity.put("value", Map.of("action", Map.of("type", "Action.Execute", "verb", verb, "data", data)));
        return MAPPER.valueToTree(activity);
    }

    private HitlDecision resumed() throws Exception {
        ArgumentCaptor<HitlDecision> decision = ArgumentCaptor.forClass(HitlDecision.class);
        verify(conversationService).resumeConversation(eq(SUBJECT), decision.capture(), any());
        return decision.getValue();
    }

    @Test
    @DisplayName("an approver's approval resumes the pause the card was posted for, as a teams: decider")
    void approve() throws Exception {
        var response = hitl.handleInvoke(APP, invoke(TeamsHitlCards.VERB_APPROVE, APPROVER, APPROVALS + ";messageid=9", Map.of()));
        HitlDecision decision = resumed();
        assertEquals(HitlVerdict.APPROVED, decision.getVerdict());
        assertEquals(HitlDecision.pauseIdOf(PAUSED_AT), decision.getPauseId());
        assertEquals("teams:" + APP + ":" + TENANT + ":" + APPROVER, decision.getDecidedBy());
        assertEquals(TeamsHitlCards.CONTENT_TYPE, response.get("type"));
        assertTrue(String.valueOf(response.get("value")).contains("Approved by Ann \\*Admin\\*"), String.valueOf(response.get("value")));
    }

    @Test
    @DisplayName("a rejection carries the reason as the note; an edited answer is validated first")
    void rejectWithReasonAndEdit() throws Exception {
        hitl.handleInvoke(APP, invoke(TeamsHitlCards.VERB_REJECT, APPROVER, APPROVALS, Map.of("reason", "  too risky ")));
        HitlDecision rejected = resumed();
        assertEquals(HitlVerdict.REJECTED, rejected.getVerdict());
        assertEquals("too risky", rejected.getNote());

        IConversationService fresh = mock(IConversationService.class);
        var paused = conversationService.getConversationMemorySnapshot(SUBJECT);
        when(fresh.getConversationMemorySnapshot(SUBJECT)).thenReturn(paused);
        hitl = new TeamsHitlSupport(router, new TeamsChannelType(), credentials, fresh, connector, references, records, TeamsMetrics.none());
        doThrow(new IllegalArgumentException("edits are not allowed")).when(fresh).validateHitlDecision(eq(SUBJECT), any());
        var response = hitl.handleInvoke(APP, invoke(TeamsHitlCards.VERB_APPROVE, APPROVER, APPROVALS, Map.of("answer", "new text")));
        assertEquals("Not applied: edits are not allowed", response.get("value"));
        verify(fresh, never()).resumeConversation(anyString(), any(), any());
    }

    @Test
    @DisplayName("someone not on the approver list cannot decide")
    void notAnApprover() throws Exception {
        var response = hitl.handleInvoke(APP, invoke(TeamsHitlCards.VERB_APPROVE, STRANGER, APPROVALS, Map.of()));
        assertEquals(TeamsHitlSupport.NOT_AN_APPROVER, response.get("value"));
        verify(conversationService, never()).resumeConversation(anyString(), any(), any());
    }

    @Test
    @DisplayName("no approver list means nobody decides")
    void noApproverList() throws Exception {
        var pc = integration.getPlatformConfig();
        pc.remove("hitlApproverAadObjectIds");
        integration.setPlatformConfig(pc); // getPlatformConfig() returns a copy
        hitl.handleInvoke(APP, invoke(TeamsHitlCards.VERB_APPROVE, APPROVER, APPROVALS, Map.of()));
        verify(conversationService, never()).resumeConversation(anyString(), any(), any());
    }

    @Test
    @DisplayName("a card clicked outside the integration's approval conversation is refused")
    void wrongConversation() throws Exception {
        var response = hitl.handleInvoke(APP, invoke(TeamsHitlCards.VERB_APPROVE, APPROVER, "19:elsewhere@thread.tacv2", Map.of()));
        assertEquals(TeamsHitlSupport.NOT_THIS_BOT, response.get("value"));
        verify(conversationService, never()).resumeConversation(anyString(), any(), any());
    }

    @Test
    @DisplayName("an integration of another bot is never used")
    void otherBot() throws Exception {
        hitl.handleInvoke("99999999-2222-3333-4444-555555555555",
                invoke(TeamsHitlCards.VERB_APPROVE, APPROVER, APPROVALS, Map.of()));
        verify(conversationService, never()).resumeConversation(anyString(), any(), any());
    }

    @Test
    @DisplayName("a foreign tenant and a connection that is not the app's own are refused")
    void tenantAndIdentity() throws Exception {
        var foreign = (ObjectNode) invoke(TeamsHitlCards.VERB_APPROVE, APPROVER, APPROVALS, Map.of());
        foreign.set("channelData", MAPPER.valueToTree(Map.of("tenant", Map.of("id", "ffffffff-bbbb-cccc-dddd-eeeeeeeeeeee"))));
        hitl.handleInvoke(APP, foreign);
        when(credentials.holdsRequiredIdentity(any(), any())).thenReturn(false);
        hitl.handleInvoke(APP, invoke(TeamsHitlCards.VERB_APPROVE, APPROVER, APPROVALS, Map.of()));
        verify(conversationService, never()).resumeConversation(anyString(), any(), any());
    }

    @Test
    @DisplayName("a card for an earlier pause is shown as resolved and resolves nothing")
    void earlierPause() throws Exception {
        var later = new ConversationMemorySnapshot();
        later.setConversationState(ConversationState.AWAITING_HUMAN);
        later.setHitlPausedAt(PAUSED_AT.plusSeconds(60));
        when(conversationService.getConversationMemorySnapshot(SUBJECT)).thenReturn(later);
        var response = hitl.handleInvoke(APP, invoke(TeamsHitlCards.VERB_APPROVE, APPROVER, APPROVALS, Map.of()));
        assertEquals(TeamsHitlCards.CONTENT_TYPE, response.get("type"));
        verify(conversationService, never()).resumeConversation(anyString(), any(), any());
    }

    @Test
    @DisplayName("a forged card id resolves nothing")
    void forgedCard() throws Exception {
        hitl.handleInvoke(APP, invoke(TeamsHitlCards.VERB_APPROVE, APPROVER, APPROVALS, Map.of("card", "guessed")));
        verify(conversationService, never()).resumeConversation(anyString(), any(), any());
    }

    @Test
    @DisplayName("the approval card is recorded under teams|<name> and posted to the approval conversation")
    void notifyApprovers() throws Exception {
        when(records.tryRecord(eq("teams|helpdesk"), eq(SUBJECT), eq(ChatHitlNotices.pauseEpochOf(PAUSED_AT)), anyString(), eq(APPROVALS)))
                .thenReturn(true);
        when(references.find(APP, APPROVALS)).thenReturn(Optional.of(new TeamsConversationReference(APP, APPROVALS, "channel", SERVICE_URL,
                TENANT, "28:" + APP, null, PAUSED_AT)));
        var bookmark = conversationService.getConversationMemorySnapshot(SUBJECT);
        hitl.notifyApprovers(integration, APP, SUBJECT, "agent-1", bookmark);
        ArgumentCaptor<Map<String, Object>> activity = ArgumentCaptor.forClass(Map.class);
        verify(connector).send(eq(integration), eq(SERVICE_URL), eq(APPROVALS), isNull(), activity.capture());
        String json = MAPPER.writeValueAsString(activity.getValue());
        assertTrue(json.contains(TeamsHitlCards.VERB_APPROVE), json);
        assertTrue(json.contains("\"integration\":\"helpdesk\""), json);
    }

    @Test
    @DisplayName("an approval conversation the bot never saw gets no card, and the record is dropped")
    void unknownApprovalConversation() throws Exception {
        when(records.tryRecord(anyString(), anyString(), anyString(), anyString(), anyString())).thenReturn(true);
        when(references.find(APP, APPROVALS)).thenReturn(Optional.empty());
        hitl.notifyApprovers(integration, APP, SUBJECT, "agent-1", conversationService.getConversationMemorySnapshot(SUBJECT));
        verify(connector, never()).send(any(), any(), any(), any(), any());
        verify(records).deleteCard(eq("teams|helpdesk"), eq(SUBJECT), eq(ChatHitlNotices.pauseEpochOf(PAUSED_AT)), anyString());
    }

    @Test
    @DisplayName("a store that fails after the card was recorded drops the record, so a later message posts the card")
    void referenceStoreFails() throws Exception {
        when(records.tryRecord(anyString(), anyString(), anyString(), anyString(), anyString())).thenReturn(true);
        when(references.find(APP, APPROVALS)).thenThrow(new IllegalStateException("database down"));
        hitl.notifyApprovers(integration, APP, SUBJECT, "agent-1", conversationService.getConversationMemorySnapshot(SUBJECT));
        verify(records).deleteCard(eq("teams|helpdesk"), eq(SUBJECT), eq(ChatHitlNotices.pauseEpochOf(PAUSED_AT)), anyString());
    }

    @Test
    @DisplayName("a failed delivery drops the record so a later message can retry")
    void deliveryFailed() throws Exception {
        when(records.tryRecord(anyString(), anyString(), anyString(), anyString(), anyString())).thenReturn(true);
        when(references.find(APP, APPROVALS)).thenReturn(Optional.of(new TeamsConversationReference(APP, APPROVALS, "channel", SERVICE_URL,
                TENANT, "28:" + APP, null, PAUSED_AT)));
        when(connector.send(any(), any(), any(), any(), any())).thenThrow(new TeamsDeliveryException("403"));
        hitl.notifyApprovers(integration, APP, SUBJECT, "agent-1", conversationService.getConversationMemorySnapshot(SUBJECT));
        verify(records).deleteCard(eq("teams|helpdesk"), eq(SUBJECT), eq(ChatHitlNotices.pauseEpochOf(PAUSED_AT)), anyString());
    }

    @Test
    @DisplayName("a Teams decision is audited with the channel TEAMS")
    void auditChannel() {
        assertEquals(HitlChannel.TEAMS, HitlChannel.of("teams:" + APP + ":" + TENANT + ":" + APPROVER, HitlChannel.MANAGER));
    }

    @Test
    @DisplayName("without approvers the card is a notification: no buttons")
    void noApproversNoButtons() throws Exception {
        var pc = integration.getPlatformConfig();
        pc.remove("hitlApproverAadObjectIds");
        integration.setPlatformConfig(pc);
        when(records.tryRecord(anyString(), anyString(), anyString(), anyString(), anyString())).thenReturn(true);
        when(references.find(APP, APPROVALS)).thenReturn(Optional.of(new TeamsConversationReference(APP, APPROVALS, "channel", SERVICE_URL,
                TENANT, "28:" + APP, null, PAUSED_AT)));
        hitl.notifyApprovers(integration, APP, SUBJECT, "agent-1", conversationService.getConversationMemorySnapshot(SUBJECT));
        ArgumentCaptor<Map<String, Object>> activity = ArgumentCaptor.forClass(Map.class);
        verify(connector).send(eq(integration), eq(SERVICE_URL), eq(APPROVALS), isNull(), activity.capture());
        String json = MAPPER.writeValueAsString(activity.getValue());
        assertTrue(!json.contains(TeamsHitlCards.VERB_APPROVE), json);
    }

    @Test
    @DisplayName("a card naming another integration of the same bot finds no record of its own: refused")
    void cardOfAnotherIntegration() throws Exception {
        var other = new ChannelIntegrationConfiguration();
        other.setName("finance");
        other.setChannelType("teams");
        other.setPlatformConfig(integration.getPlatformConfig());
        when(router.getIntegrationByName("teams", "finance")).thenReturn(Optional.of(other));
        // the card id was recorded under teams|helpdesk only
        hitl.handleInvoke(APP, invoke(TeamsHitlCards.VERB_APPROVE, APPROVER, APPROVALS, Map.of("integration", "finance")));
        verify(records).findBySubject("teams|finance", SUBJECT);
        verify(conversationService, never()).resumeConversation(anyString(), any(), any());
    }

    @Test
    @DisplayName("unreadable records ask the approver to retry and leave the card")
    void recordsUnreadable() throws Exception {
        when(records.findBySubject("teams|helpdesk", SUBJECT)).thenThrow(new IllegalStateException("down"));
        var response = hitl.handleInvoke(APP, invoke(TeamsHitlCards.VERB_APPROVE, APPROVER, APPROVALS, Map.of()));
        assertEquals(TeamsHitlSupport.RETRY, response.get("value"));
    }

    @Test
    @DisplayName("a changed plan and an already resolved pause replace the card and resolve nothing new")
    void planChangedAndAlreadyResolved() throws Exception {
        doThrow(new IConversationService.PlanMismatchException("changed")).when(conversationService)
                .resumeConversation(eq(SUBJECT), any(), any());
        var changed = hitl.handleInvoke(APP, invoke(TeamsHitlCards.VERB_APPROVE, APPROVER, APPROVALS, Map.of()));
        assertEquals(TeamsHitlCards.CONTENT_TYPE, changed.get("type"));
        assertTrue(String.valueOf(changed.get("value")).contains(TeamsHitlSupport.PLAN_CHANGED_DETAIL), String.valueOf(changed.get("value")));

        var done = new ConversationMemorySnapshot();
        done.setConversationState(ConversationState.READY);
        when(conversationService.getConversationMemorySnapshot(SUBJECT)).thenReturn(done);
        var resolved = hitl.handleInvoke(APP, invoke(TeamsHitlCards.VERB_APPROVE, APPROVER, APPROVALS, Map.of()));
        assertTrue(String.valueOf(resolved.get("value")).contains("already resolved"), String.valueOf(resolved.get("value")));
    }

    @Test
    @DisplayName("a resume refused while the conversation still waits asks for a retry; once it no longer waits the card is resolved")
    void refusedResumeRereadsThePause() throws Exception {
        doThrow(new IllegalStateException("agent not deployed")).when(conversationService).resumeConversation(eq(SUBJECT), any(), any());
        var stillWaiting = hitl.handleInvoke(APP, invoke(TeamsHitlCards.VERB_APPROVE, APPROVER, APPROVALS, Map.of()));
        assertEquals(TeamsHitlSupport.RETRY, stillWaiting.get("value"));

        var paused = conversationService.getConversationMemorySnapshot(SUBJECT);
        var done = new ConversationMemorySnapshot();
        done.setConversationState(ConversationState.READY);
        when(conversationService.getConversationMemorySnapshot(SUBJECT)).thenReturn(paused, done);
        var resolved = hitl.handleInvoke(APP, invoke(TeamsHitlCards.VERB_APPROVE, APPROVER, APPROVALS, Map.of()));
        assertTrue(String.valueOf(resolved.get("value")).contains("already resolved"), String.valueOf(resolved.get("value")));
    }

    @Test
    @DisplayName("a card whose record expired says it is no longer on record, not that it is foreign")
    void expiredRecord() throws Exception {
        when(records.findBySubject("teams|helpdesk", SUBJECT)).thenReturn(List.of());
        var response = hitl.handleInvoke(APP, invoke(TeamsHitlCards.VERB_APPROVE, APPROVER, APPROVALS, Map.of()));
        assertEquals(TeamsHitlSupport.CARD_NOT_ON_RECORD, response.get("value"));
        verify(conversationService, never()).resumeConversation(anyString(), any(), any());
        assertEquals(TeamsHitlSupport.NOT_THIS_BOT, TeamsHitlSupport.refusalText(ChatHitlNotices.CardVerdict.NOT_BOUND));
    }

    private IConversationService.ConversationResponseHandler acceptedHandler() throws Exception {
        hitl.handleInvoke(APP, invoke(TeamsHitlCards.VERB_APPROVE, APPROVER, APPROVALS, Map.of()));
        ArgumentCaptor<IConversationService.ConversationResponseHandler> handler = ArgumentCaptor
                .forClass(IConversationService.ConversationResponseHandler.class);
        verify(conversationService).resumeConversation(eq(SUBJECT), any(), handler.capture());
        return handler.getValue();
    }

    @Test
    @DisplayName("an accepted decision whose resume is dropped is reported, and its record goes so a new card can follow")
    void droppedResume() throws Exception {
        acceptedHandler().onSkipped(null);
        verify(connector, timeout(5_000)).sendText(eq(integration), eq(SERVICE_URL), eq(APPROVALS), isNull(), contains("Not applied"));
        verify(records).deleteCard("teams|helpdesk", SUBJECT, HitlDecision.pauseIdOf(PAUSED_AT), "card-1");
    }

    @Test
    @DisplayName("a dropped decision whose pause is over, or which now waits for another approval, is not reported as waiting")
    void droppedResumeOfAFinishedPause() throws Exception {
        var activity = TeamsActivityHandler.parse(invoke(TeamsHitlCards.VERB_APPROVE, APPROVER, APPROVALS, Map.of()));
        hitl.reportDropped(integration, activity, "teams|helpdesk", SUBJECT, "card-1", HitlDecision.pauseIdOf(PAUSED_AT.minusSeconds(60)));
        var done = new ConversationMemorySnapshot();
        done.setConversationState(ConversationState.READY);
        when(conversationService.getConversationMemorySnapshot(SUBJECT)).thenReturn(done);
        hitl.reportDropped(integration, activity, "teams|helpdesk", SUBJECT, "card-1", HitlDecision.pauseIdOf(PAUSED_AT));
        verify(connector, never()).sendText(any(), any(), any(), any(), any());
        verify(records, never()).deleteCard(any(), any(), any(), any());
    }

    @Test
    @DisplayName("a pause that changed after the card check is shown as resolved")
    void pauseChangedDuringTheResume() throws Exception {
        doThrow(new IConversationService.PauseMismatchException("another pause")).when(conversationService)
                .resumeConversation(eq(SUBJECT), any(), any());
        var response = hitl.handleInvoke(APP, invoke(TeamsHitlCards.VERB_APPROVE, APPROVER, APPROVALS, Map.of()));
        assertTrue(String.valueOf(response.get("value")).contains("already resolved"), String.valueOf(response.get("value")));
    }
}
