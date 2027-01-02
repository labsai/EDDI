/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.channels.model.ChannelTarget;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.events.HitlResumeCompletedEvent;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision.HitlVerdict;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.triggermanagement.IUserConversationStore;
import ai.labs.eddi.engine.triggermanagement.model.UserConversation;
import ai.labs.eddi.integrations.channels.ChannelConnectionCredentials;
import ai.labs.eddi.integrations.channels.ChannelConnectionCredentials.IdentityCheck;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter;
import ai.labs.eddi.integrations.channels.ChatThreadConversations;
import ai.labs.eddi.integrations.channels.ObserveGate;
import ai.labs.eddi.integrations.slack.SlackHitlSupport;
import ai.labs.eddi.integrations.teams.refs.ITeamsConversationReferenceStore;
import ai.labs.eddi.integrations.teams.refs.ITeamsConversationReferenceStore.TeamsConversationReference;
import ai.labs.eddi.modules.llm.tools.ToolCostTracker;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("TeamsHitlResumeObserver — the outcome of an approval reaches the Teams conversation")
class TeamsHitlResumeObserverTest {

    private static final String APP = "11111111-2222-3333-4444-555555555555";
    private static final String TENANT = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee";
    private static final String GUEST_TENANT = "ffffffff-bbbb-cccc-dddd-eeeeeeeeeeee";
    private static final String OBJECT_ID = "33333333-2222-3333-4444-555555555555";
    private static final String SERVICE_URL = "https://smba.trafficmanager.net/emea/";
    private static final String CHAT = "a:personal-1";
    private static final String CHANNEL = "19:general@thread.tacv2";
    private static final String THREAD = CHANNEL + ";messageid=17";

    private IUserConversationStore mappings;
    private ITeamsConversationReferenceStore references;
    private ChannelTargetRouter router;
    private ChannelConnectionCredentials credentials;
    private TeamsConnectorClient connector;
    private TeamsGroupDiscussions groups;
    private TeamsHitlResumeObserver observer;
    private ChannelIntegrationConfiguration integration;

    @BeforeEach
    void setUp() throws Exception {
        mappings = mock(IUserConversationStore.class);
        references = mock(ITeamsConversationReferenceStore.class);
        router = mock(ChannelTargetRouter.class);
        credentials = mock(ChannelConnectionCredentials.class);
        connector = mock(TeamsConnectorClient.class);
        groups = mock(TeamsGroupDiscussions.class);
        // the real inbound gates, so the outcome passes what a message has to pass
        var handler = new TeamsActivityHandler(router, new TeamsChannelType(), credentials, mock(ChatThreadConversations.class),
                mock(IConversationService.class), connector, references, mock(TeamsHitlSupport.class), groups, mock(ObserveGate.class),
                mock(ToolCostTracker.class),
                TeamsMetrics.none(), 5, 200);
        observer = new TeamsHitlResumeObserver(mappings, references, handler, connector);

        integration = integration("dm", TENANT);
        when(router.getIntegration(any(), any())).thenReturn(Optional.empty());
        when(router.getIntegrationForApplication("teams", APP)).thenReturn(Optional.of(integration));
        when(credentials.checkRequiredIdentity(any(), any())).thenReturn(IdentityCheck.HELD);
        conversation(TENANT, CHAT);
        reference(CHAT, TENANT);
    }

    private static ChannelIntegrationConfiguration integration(String name, String tenant) {
        var config = new ChannelIntegrationConfiguration();
        config.setName(name);
        config.setChannelType("teams");
        Map<String, String> pc = new HashMap<>();
        pc.put("appId", APP);
        pc.put("tenantId", tenant);
        pc.put("connection", "teams-bot");
        config.setPlatformConfig(pc);
        config.setTargets(List.of(target(ChannelTarget.TargetType.AGENT, "agent-1")));
        return config;
    }

    private static ChannelTarget target(ChannelTarget.TargetType type, String targetId) {
        var target = new ChannelTarget();
        target.setName("helper");
        target.setType(type);
        target.setTargetId(targetId);
        return target;
    }

    private void mapping(String userId, String intent) throws Exception {
        var mapping = new UserConversation();
        mapping.setUserId(userId);
        mapping.setIntent(intent);
        when(mappings.readUserConversationByConversationId("conv-1")).thenReturn(mapping);
    }

    private void conversation(String userTenant, String teamsConversationId) throws Exception {
        mapping(TeamsUserIdentity.eddiUserId(APP, userTenant, OBJECT_ID), TeamsHitlResumeObserver.intent(APP, teamsConversationId, "agent-1"));
    }

    private void reference(String teamsConversationId, String tenant) {
        when(references.find(APP, teamsConversationId)).thenReturn(Optional.of(new TeamsConversationReference(APP, teamsConversationId,
                "personal", SERVICE_URL, tenant, "28:" + APP, null, Instant.now())));
    }

    private static HitlResumeCompletedEvent resumed(HitlVerdict verdict, ConversationState state, String answer) {
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationState(state);
        var output = new ConversationOutput();
        output.put("output", List.of(answer));
        snapshot.setConversationOutputs(List.of(output));
        return new HitlResumeCompletedEvent("conv-1", verdict, "admin", snapshot);
    }

    private String posted(String teamsConversationId) {
        var text = ArgumentCaptor.forClass(String.class);
        verify(connector).sendText(eq(integration), eq(SERVICE_URL), eq(teamsConversationId), isNull(), text.capture());
        return text.getValue();
    }

    private void verifyNothingPosted() {
        observer.onResumeCompleted(resumed(HitlVerdict.APPROVED, ConversationState.READY, "Invoice sent."));
        verify(connector, never()).sendText(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("an approval posts the outcome and the agent's answer into the chat")
    void approved() {
        observer.onResumeCompleted(resumed(HitlVerdict.APPROVED, ConversationState.READY, "Invoice sent."));
        String text = posted(CHAT);
        assertTrue(text.startsWith("✅ Approved by admin"), text);
        assertTrue(text.endsWith("\n\nInvoice sent."), text);
    }

    @Test
    @DisplayName("an answer in a channel goes to its thread, through the integration bound to the channel")
    void channelThread() throws Exception {
        conversation(TENANT, THREAD);
        reference(THREAD, TENANT);
        when(router.getIntegrationForApplication("teams", APP)).thenReturn(Optional.empty());
        when(router.getIntegration("teams", CHANNEL)).thenReturn(Optional.of(integration));
        observer.onResumeCompleted(resumed(HitlVerdict.APPROVED, ConversationState.READY, "Invoice sent."));
        assertTrue(posted(THREAD).endsWith("Invoice sent."));
    }

    @Test
    @DisplayName("a rejection and a failed continuation post the outcome only")
    void outcomeOnly() {
        observer.onResumeCompleted(resumed(HitlVerdict.REJECTED, ConversationState.READY, "ignored"));
        String text = posted(CHAT);
        assertTrue(text.startsWith("⛔ Approval rejected by admin"), text);
        assertFalse(text.contains("ignored"), text);

        clearInvocations(connector);
        observer.onResumeCompleted(resumed(HitlVerdict.APPROVED, ConversationState.ERROR, "ignored"));
        text = posted(CHAT);
        assertTrue(text.startsWith("⚠️ Approval processed by admin"), text);
        assertFalse(text.contains("ignored"), text);
    }

    @Test
    @DisplayName("the outcome is posted without the answer once the agent is no longer a target of the integration")
    void agentNoLongerATarget() {
        for (List<ChannelTarget> targets : List.of(List.of(target(ChannelTarget.TargetType.AGENT, "agent-2")),
                List.of(target(ChannelTarget.TargetType.GROUP, "agent-1")), List.<ChannelTarget>of())) {
            clearInvocations(connector);
            integration.setTargets(targets);
            observer.onResumeCompleted(resumed(HitlVerdict.APPROVED, ConversationState.READY, "Invoice sent."));
            String text = posted(CHAT);
            assertTrue(text.startsWith("✅ Approved by admin"), text);
            assertFalse(text.contains("Invoice sent."), text);
        }
    }

    @Test
    @DisplayName("the no-text placeholder is left out; an answer in italics is the agent's")
    void placeholders() {
        observer.onResumeCompleted(resumed(HitlVerdict.APPROVED, ConversationState.READY, SlackHitlSupport.NO_TEXT_OUTPUT));
        assertFalse(posted(CHAT).contains(SlackHitlSupport.NO_TEXT_OUTPUT));

        clearInvocations(connector);
        observer.onResumeCompleted(resumed(HitlVerdict.APPROVED, ConversationState.READY, "_Invoice sent._"));
        assertTrue(posted(CHAT).endsWith("_Invoice sent._"));
    }

    @Test
    @DisplayName("a conversation that is not a Teams one, or not owned by a Teams user, is left alone")
    void foreignConversations() throws Exception {
        when(mappings.readUserConversationByConversationId("conv-1")).thenReturn(null);
        verifyNothingPosted();
        mapping("slack:T1:U1", "channel:slack:C1:agent-1");
        verifyNothingPosted();
        mapping("editor", TeamsHitlResumeObserver.intent(APP, CHAT, "agent-1"));
        verifyNothingPosted();
        verify(references, never()).find(any(), any());
    }

    @Test
    @DisplayName("nothing is sent once the bot was removed from the conversation")
    void noReference() {
        when(references.find(APP, CHAT)).thenReturn(Optional.empty());
        verifyNothingPosted();
    }

    @Test
    @DisplayName("nothing is sent once no integration serves the app")
    void integrationGone() {
        when(router.getIntegrationForApplication("teams", APP)).thenReturn(Optional.empty());
        verifyNothingPosted();
    }

    @Test
    @DisplayName("the tenants of the user and of the stored conversation both have to be accepted now")
    void tenantNoLongerAccepted() throws Exception {
        reference(CHAT, GUEST_TENANT);
        verifyNothingPosted();
        reference(CHAT, TENANT);
        conversation(GUEST_TENANT, CHAT);
        verifyNothingPosted();
    }

    @Test
    @DisplayName("a connection that is not proven to be the app's own sends nothing")
    void identityNotHeld() {
        for (IdentityCheck check : IdentityCheck.values()) {
            if (check != IdentityCheck.HELD) {
                when(credentials.checkRequiredIdentity(any(), any())).thenReturn(check);
                verifyNothingPosted();
            }
        }
    }

    @Test
    @DisplayName("a message Teams does not take is logged, not thrown at the event bus")
    void deliveryFailure() {
        when(connector.sendText(any(), any(), any(), any(), anyString())).thenThrow(new TeamsDeliveryException("HTTP 403"));
        assertDoesNotThrow(() -> observer.onResumeCompleted(resumed(HitlVerdict.APPROVED, ConversationState.READY, "Invoice sent.")));
    }

    @Test
    void intentRoundTrip() {
        assertEquals(new TeamsHitlResumeObserver.Route(APP, THREAD, "agent-1"),
                TeamsHitlResumeObserver.parseIntent(TeamsHitlResumeObserver.intent(APP, THREAD, "agent-1")));
        for (String other : new String[]{null, "channel:discord:1:2:3:a", "channel:teams:", "channel:teams:" + APP, "channel:teams:" + APP + ":x",
                "channel:teams:" + APP + "::agent-1", "channel:teams:" + APP + ":x:", "channel:teams:not-a-guid:x:agent-1"}) {
            assertNull(TeamsHitlResumeObserver.parseIntent(other), other);
        }
    }

    @Test
    @DisplayName("a decider's id cannot carry markup into the message")
    void deciderIsPlainText() {
        assertEquals("jane_doe@example.org", TeamsHitlResumeObserver.decider("jane_doe@example.org"));
        assertEquals("an approver in Teams", TeamsHitlResumeObserver.decider("teams:app-1:tenant-1:object-1"), "no internal ids in a chat");
        assertEquals("at Bob at click https: evil.example",
                TeamsHitlResumeObserver.decider("<at>Bob</at> [click](https://evil.example)"));
    }

    @Test
    @DisplayName("a discussion member's answer to a follow-up is posted after an approval, while its group is still a target")
    void discussionMemberAnswersAfterApproval() throws Exception {
        mapping(TeamsUserIdentity.eddiUserId(APP, TENANT, OBJECT_ID), TeamsHitlResumeObserver.intent(APP, THREAD, "member-a"));
        reference(THREAD, TENANT);
        when(groups.followUp(APP, CHANNEL, "17")).thenReturn(Optional.of(
                new TeamsGroupDiscussions.FollowUp("dm", "group-1", "member-a", mock(TeamsGroupDiscussionListener.class))));

        integration.setTargets(List.of(target(ChannelTarget.TargetType.GROUP, "group-1")));
        observer.onResumeCompleted(resumed(HitlVerdict.APPROVED, ConversationState.READY, "Invoice sent."));
        assertTrue(posted(THREAD).contains("Invoice sent."));

        clearInvocations(connector);
        integration.setTargets(List.of(target(ChannelTarget.TargetType.GROUP, "group-2")));
        observer.onResumeCompleted(resumed(HitlVerdict.APPROVED, ConversationState.READY, "Invoice sent."));
        assertFalse(posted(THREAD).contains("Invoice sent."));
    }

    @Test
    @DisplayName("without the follow-up record (another node, a restart) the stored group decides")
    void discussionMemberWithoutTheRecord() throws Exception {
        mapping(TeamsUserIdentity.eddiUserId(APP, TENANT, OBJECT_ID), TeamsHitlResumeObserver.intent(APP, THREAD, "member-a"));
        reference(THREAD, TENANT);
        when(groups.followUp(any(), any(), any())).thenReturn(Optional.empty());
        when(groups.isMember("group-1", "member-a")).thenReturn(true);
        integration.setTargets(List.of(target(ChannelTarget.TargetType.GROUP, "group-1")));
        observer.onResumeCompleted(resumed(HitlVerdict.APPROVED, ConversationState.READY, "Invoice sent."));
        assertTrue(posted(THREAD).contains("Invoice sent."));
    }
}
