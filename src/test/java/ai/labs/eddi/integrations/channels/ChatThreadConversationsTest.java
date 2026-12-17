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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A conversation is used only once its mapping is stored: otherwise the next
 * message of the thread could not find it, and it would run on unreachable.
 */
class ChatThreadConversationsTest {

    private static final String AGENT = "agent-1";
    private static final String USER = "teams:t:u";
    private static final String INTENT = "channel:teams:app:conv:agent-1";

    private IConversationService conversations;
    private IUserConversationStore store;
    private ChatThreadConversations threads;

    @BeforeEach
    void setUp() throws Exception {
        conversations = mock(IConversationService.class);
        store = mock(IUserConversationStore.class);
        when(conversations.startConversation(eq(Deployment.Environment.production), eq(AGENT), eq(USER), any()))
                .thenReturn(new ConversationResult("new-conv", URI.create("eddi://conversation/new-conv")));
        threads = new ChatThreadConversations(conversations, store);
    }

    @Test
    @DisplayName("a fresh mapping is stored and its conversation used")
    void created() throws Exception {
        assertEquals("new-conv", threads.open(AGENT, USER, INTENT).conversationId());
        verify(conversations, never()).endConversation(anyString(), anyString());
    }

    @Test
    @DisplayName("a mapping that cannot be written ends the new conversation and fails")
    void mappingWriteFails() throws Exception {
        doThrow(new IResourceStore.ResourceStoreException("db down")).when(store).createUserConversation(any());
        assertThrows(IResourceStore.ResourceStoreException.class, () -> threads.open(AGENT, USER, INTENT));
        verify(conversations).endConversation(eq("new-conv"), anyString());
    }

    @Test
    @DisplayName("losing the create race adopts the winner and ends ours")
    void lostRace() throws Exception {
        doThrow(new IResourceStore.ResourceAlreadyExistsException("taken")).when(store).createUserConversation(any());
        var winner = new UserConversation(INTENT, USER, Deployment.Environment.production, AGENT, "winner-conv");
        when(store.readUserConversation(INTENT, USER)).thenReturn(null, winner);

        assertEquals("winner-conv", threads.open(AGENT, USER, INTENT).conversationId());
        verify(conversations).endConversation(eq("new-conv"), anyString());
    }

    @Test
    @DisplayName("a conflict whose winner cannot be read fails instead of using an unstored conversation")
    void conflictWithoutWinner() throws Exception {
        doThrow(new IResourceStore.ResourceAlreadyExistsException("taken")).when(store).createUserConversation(any());
        when(store.readUserConversation(INTENT, USER)).thenReturn(null, (UserConversation) null);

        assertThrows(IResourceStore.ResourceStoreException.class, () -> threads.open(AGENT, USER, INTENT));
        verify(conversations).endConversation(eq("new-conv"), anyString());
    }

    @Test
    @DisplayName("a conflict whose winner read fails ends ours and passes the failure on")
    void conflictReadFails() throws Exception {
        doThrow(new IResourceStore.ResourceAlreadyExistsException("taken")).when(store).createUserConversation(any());
        when(store.readUserConversation(INTENT, USER)).thenReturn(null).thenThrow(new IResourceStore.ResourceStoreException("db down"));

        assertThrows(IResourceStore.ResourceStoreException.class, () -> threads.open(AGENT, USER, INTENT));
        verify(conversations).endConversation(eq("new-conv"), anyString());
    }
}
