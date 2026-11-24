/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.engine.events.HitlResumeCompletedEvent;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision.HitlVerdict;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.triggermanagement.IUserConversationStore;
import ai.labs.eddi.engine.triggermanagement.model.UserConversation;
import ai.labs.eddi.integrations.teams.refs.ITeamsConversationReferenceStore;
import ai.labs.eddi.integrations.teams.refs.ITeamsConversationReferenceStore.TeamsConversationReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TeamsHitlResumeObserverTest {

    static final String APP = "11111111-2222-3333-4444-555555555555";
    static final String CONV = "19:general@thread.tacv2;messageid=17";
    static final String SERVICE_URL = "https://smba.trafficmanager.net/emea/";

    @Test
    @DisplayName("the intent is parsed with a conversation id that itself contains colons")
    void parseIntent() {
        var route = TeamsHitlResumeObserver.parseIntent("channel:teams:" + APP + ":" + CONV + ":6a1b2c3d4e5f60718293a4b5");
        assertEquals(APP, route.appId());
        assertEquals(CONV, route.conversationId());
        assertNull(TeamsHitlResumeObserver.parseIntent("channel:slack:C1:agent:main"));
        assertNull(TeamsHitlResumeObserver.parseIntent("channel:teams:not-a-guid:a:1:x"));
        assertNull(TeamsHitlResumeObserver.parseIntent("channel:teams:" + APP + ":agentonly"));
    }

    private TeamsHitlResumeObserver observer(UserConversation mapping, TeamsConnectorClient connector) throws Exception {
        IUserConversationStore store = mock(IUserConversationStore.class);
        when(store.readUserConversationByConversationId("conv-1")).thenReturn(mapping);
        ITeamsConversationReferenceStore references = mock(ITeamsConversationReferenceStore.class);
        when(references.find(APP, CONV)).thenReturn(Optional.of(new TeamsConversationReference(APP, CONV, "channel", SERVICE_URL, null,
                "28:" + APP, null, Instant.now())));
        TeamsActivityHandler handler = mock(TeamsActivityHandler.class);
        when(handler.owningIntegration(APP, "19:general@thread.tacv2")).thenReturn(Optional.of(new ChannelIntegrationConfiguration()));
        return new TeamsHitlResumeObserver(store, references, handler, connector);
    }

    private static UserConversation mapping(String userId) {
        var mapping = new UserConversation();
        mapping.setIntent("channel:teams:" + APP + ":" + CONV + ":agent1");
        mapping.setUserId(userId);
        return mapping;
    }

    @Test
    @DisplayName("an approval posts the summary and the continuation into the Teams thread")
    void approved() throws Exception {
        TeamsConnectorClient connector = mock(TeamsConnectorClient.class);
        var snapshot = new SimpleConversationMemorySnapshot();
        var output = new ConversationOutput();
        output.put("output", List.of("done it"));
        snapshot.setConversationOutputs(List.of(output));
        observer(mapping("teams:t:u"), connector).deliver(new HitlResumeCompletedEvent("conv-1", HitlVerdict.APPROVED, "teams:t:u", snapshot));
        verify(connector).sendText(any(), eq(SERVICE_URL), eq(CONV), isNull(), eq("✅ Approved by an approver — continuing.\n\ndone it"));
    }

    @Test
    @DisplayName("a conversation with a Teams-shaped intent but a non-Teams owner gets nothing")
    void notATeamsOwner() throws Exception {
        TeamsConnectorClient connector = mock(TeamsConnectorClient.class);
        observer(mapping("slack:U1"), connector).deliver(new HitlResumeCompletedEvent("conv-1", HitlVerdict.REJECTED, "x", null));
        verify(connector, never()).sendText(any(), any(), any(), any(), any());
    }

    @Test
    void markdownIsEscaped() {
        assertEquals("\\*\\*bold\\*\\* ‹at›x‹/at› \\[a\\](b) e.g. send\\_mail", TeamsMarkdown.escape("**bold** <at>x</at> [a](b) e.g. send_mail"));
        assertEquals("\\# title\n\\- item, a-b\n  \\+ x", TeamsMarkdown.escape("# title\n- item, a-b\n  + x"));
        assertEquals("\n\n> line one\n> two", TeamsMarkdown.quote("line one\ntwo"));
    }
}
