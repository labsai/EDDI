/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.channels;

import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IConversationService.ConversationResult;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.triggermanagement.IUserConversationStore;
import ai.labs.eddi.engine.triggermanagement.model.UserConversation;
import ai.labs.eddi.integrations.channels.ChatThreadConversations.ThreadConversation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * How a thread's conversation is claimed: the mapping decides which
 * conversation the thread talks to, and a conversation nothing points at is
 * ended, never handed back as the thread's.
 */
@DisplayName("ChatThreadConversations")
class ChatThreadConversationsTest {

    private static final String AGENT = "agent-1";
    private static final String USER = "discord:555555555555555555";
    private static final String INTENT = "channel:discord:thread";

    private IConversationService conversations;
    private IUserConversationStore store;
    private ChatThreadConversations threads;

    @BeforeEach
    void setUp() throws Exception {
        conversations = mock(IConversationService.class);
        store = mock(IUserConversationStore.class);
        threads = new ChatThreadConversations(conversations, store);
        when(conversations.startConversation(eq(Deployment.Environment.production), eq(AGENT), eq(USER), anyMap()))
                .thenReturn(new ConversationResult("mine", URI.create("eddi://conversation/mine")));
    }

    private static UserConversation mapping(String conversationId) {
        return new UserConversation(INTENT, USER, Deployment.Environment.production, AGENT, conversationId);
    }

    @Test
    @DisplayName("a claimed mapping makes the new conversation the thread's")
    void claimed() throws Exception {
        when(store.createOrAdopt(any())).thenAnswer(inv -> inv.getArgument(0));
        assertEquals("mine", threads.open(AGENT, USER, INTENT).conversationId());
        verify(conversations, never()).endConversation(anyString(), anyString());
    }

    @Test
    @DisplayName("losing the race adopts the stored conversation and ends ours")
    void lostRaceAdoptsTheWinner() throws Exception {
        when(store.createOrAdopt(any())).thenReturn(mapping("theirs"));
        assertEquals("theirs", threads.open(AGENT, USER, INTENT).conversationId());
        verify(conversations).endConversation("mine", "system:lost-create-race");
    }

    @Test
    @DisplayName("a failed claim whose write landed anyway keeps the conversation")
    void ambiguousWriteThatLanded() throws Exception {
        when(store.createOrAdopt(any())).thenThrow(new IResourceStore.ResourceStoreException("timeout"));
        when(store.readUserConversationFromPrimary(INTENT, USER)).thenReturn(mapping("mine"));
        ThreadConversation thread = threads.open(AGENT, USER, INTENT);
        assertEquals("mine", thread.conversationId());
        verify(conversations, never()).endConversation(anyString(), anyString());
    }

    @Test
    @DisplayName("a secondary that has not caught up cannot retire a conversation the primary's mapping names")
    void laggingSecondaryDoesNotRetireTheCandidate() throws Exception {
        when(store.createOrAdopt(any())).thenThrow(new IResourceStore.ResourceStoreException("timeout"));
        // The ordinary read says there is no mapping; only the primary knows the write
        // landed.
        when(store.readUserConversation(INTENT, USER)).thenReturn(null);
        when(store.readUserConversationFromPrimary(INTENT, USER)).thenReturn(mapping("mine"));
        assertEquals("mine", threads.open(AGENT, USER, INTENT).conversationId());
        verify(conversations, never()).endConversation(anyString(), anyString());
    }

    @Test
    @DisplayName("a failed claim with no mapping to our conversation ends it and fails, instead of returning it unlinked")
    void failedClaimRetiresTheCandidate() throws Exception {
        when(store.createOrAdopt(any())).thenThrow(new IResourceStore.ResourceStoreException("gone again"));
        assertThrows(IResourceStore.ResourceStoreException.class, () -> threads.open(AGENT, USER, INTENT));
        verify(conversations).endConversation("mine", "system:lost-create-race");
    }

    @Test
    @DisplayName("a failed claim whose mapping cannot be read either keeps the conversation (it may be the thread's) and fails")
    void unreadableMappingAfterAFailedClaimKeepsTheCandidate() throws Exception {
        when(store.createOrAdopt(any())).thenThrow(new IResourceStore.ResourceStoreException("timeout"));
        when(store.readUserConversationFromPrimary(INTENT, USER)).thenThrow(new IResourceStore.ResourceStoreException("unreadable"));
        var thrown = assertThrows(IResourceStore.ResourceStoreException.class, () -> threads.open(AGENT, USER, INTENT));
        assertEquals("timeout", thrown.getMessage(), "the claim's own failure propagates");
        verify(conversations, never()).endConversation(anyString(), anyString());
    }
}
