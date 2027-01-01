/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.api.IGroupConversationService;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDiscussionEventListener;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink.GroupStartEvent;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink.SpeakerCompleteEvent;
import ai.labs.eddi.integrations.teams.TeamsGroupDiscussionListener.AgentContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TeamsGroupDiscussionsTest {

    static final String APP = "11111111-2222-3333-4444-555555555555";
    static final String SERVICE_URL = "https://smba.trafficmanager.net/emea/";
    static final String CHANNEL = "19:general@thread.tacv2";

    private IGroupConversationService groupService;
    private TeamsConnectorClient connector;
    private TeamsGroupDiscussions discussions;
    private ChannelIntegrationConfiguration integration;

    @BeforeEach
    void setUp() {
        groupService = mock(IGroupConversationService.class);
        connector = mock(TeamsConnectorClient.class);
        discussions = new TeamsGroupDiscussions(groupService, mock(IAgentGroupStore.class), connector, TeamsMetrics.none());
        integration = new ChannelIntegrationConfiguration();
        integration.setName("general");
    }

    @Test
    @DisplayName("a member post is a follow-up for its app and channel only, naming the integration that started it")
    void memberPostIsRecorded() throws Exception {
        when(connector.sendText(any(), any(), any(), isNull(), anyString())).thenReturn("post-a");
        assertTrue(discussions.start(integration, APP, SERVICE_URL, CHANNEL, "r1", "group-1", "ship?", "teams:t:u"));
        ArgumentCaptor<GroupDiscussionEventListener> listener = ArgumentCaptor.forClass(GroupDiscussionEventListener.class);
        verify(groupService).startAndDiscussAsync(eq("group-1"), eq("ship?"), eq("teams:t:u"), listener.capture());
        listener.getValue().onGroupStart(new GroupStartEvent("gc-1", "group-1", "ship?", "DEBATE", 1, List.of("a")));
        listener.getValue().onSpeakerComplete(new SpeakerCompleteEvent("a", "Alice", "Yes.", 0, "p", null, null, null));

        var followUp = discussions.followUp(APP, CHANNEL, "post-a").orElseThrow();
        assertEquals("general", followUp.integrationName());
        assertEquals("a", followUp.agentId());
        assertEquals("Yes.", followUp.context().contribution());
        assertFalse(discussions.followUp("22222222-2222-3333-4444-555555555555", CHANNEL, "post-a").isPresent());
        assertFalse(discussions.followUp(APP, "19:other@thread.tacv2", "post-a").isPresent());
        assertFalse(discussions.followUp(APP, CHANNEL, "r1").isPresent(), "the user's own chain is not a member's");
        assertFalse(discussions.followUp(APP, CHANNEL, null).isPresent());
    }

    @Test
    @DisplayName("a discussion that cannot start says so in the user's chain")
    void startFailure() throws Exception {
        when(groupService.startAndDiscussAsync(anyString(), anyString(), anyString(), any()))
                .thenThrow(new IGroupConversationService.GroupDiscussionException("no such group"));
        assertFalse(discussions.start(integration, APP, SERVICE_URL, CHANNEL, "r1", "group-1", "ship?", "teams:t:u"));
        verify(connector).sendText(integration, SERVICE_URL, CHANNEL + ";messageid=r1", "r1", TeamsGroupDiscussions.START_FAILED);
    }

    @Test
    @DisplayName("the follow-up input carries the question, the contribution and the feedback, each cut to 500 characters")
    void followUpInput() {
        String longText = "x".repeat(600);
        String input = TeamsGroupDiscussions.followUpInput(new AgentContext("a", "Alice", longText, "From Bob: no", "ship?", "gc-1"), "why?");
        assertTrue(input.contains("Discussion question: \"ship?\""));
        assertTrue(input.contains("Your contribution: \"" + "x".repeat(500) + "...\""));
        assertTrue(input.contains("Peer feedback you received:\nFrom Bob: no"));
        assertTrue(input.endsWith("User follow-up question: why?"));
        assertFalse(TeamsGroupDiscussions.followUpInput(new AgentContext("a", "Alice", "y", "", "q", "gc"), "m").contains("Peer feedback"));
    }

    @Test
    @DisplayName("membership comes from the stored group; a group that is gone or cannot be read has no members")
    void isMember() throws Exception {
        IAgentGroupStore store = mock(IAgentGroupStore.class);
        var stored = new TeamsGroupDiscussions(groupService, store, connector, TeamsMetrics.none());
        IResourceStore.IResourceId id = mock(IResourceStore.IResourceId.class);
        when(id.getVersion()).thenReturn(3);
        when(store.getCurrentResourceId("group-1")).thenReturn(id);
        var group = new AgentGroupConfiguration();
        group.setMembers(List.of(new AgentGroupConfiguration.GroupMember("a", "Alice", 1, null, AgentGroupConfiguration.MemberType.AGENT)));
        when(store.read("group-1", 3)).thenReturn(group);
        when(store.getCurrentResourceId("broken")).thenThrow(new IllegalStateException("database down"));
        assertTrue(stored.isMember("group-1", "a"));
        assertFalse(stored.isMember("group-1", "b"));
        assertFalse(stored.isMember("gone", "a"));
        assertFalse(stored.isMember("broken", "a"));
    }
}
