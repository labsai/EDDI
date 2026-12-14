/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime.internal;

import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.properties.model.Property;
import ai.labs.eddi.configs.properties.model.Property.Scope;
import ai.labs.eddi.configs.properties.model.Property.Visibility;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import ai.labs.eddi.engine.lifecycle.IConversation;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.IPropertiesHandler;
import ai.labs.eddi.engine.runtime.IExecutableWorkflow;
import ai.labs.eddi.engine.security.TurnOrigin;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Long-term memory and the origin taint: what a mail-started conversation
 * persists carries the taint, and a conversation no mail started does not load
 * it.
 */
@DisplayName("Conversation — long-term memory origin")
class ConversationMemoryOriginTest {

    private ConversationMemory memory;
    private IUserMemoryStore store;
    private IPropertiesHandler propertiesHandler;

    @BeforeEach
    void setUp() {
        memory = new ConversationMemory("aabbccddeeff112233445566", "agent-1", 1, "user-1");
        store = mock(IUserMemoryStore.class);
        propertiesHandler = mock(IPropertiesHandler.class);
        when(propertiesHandler.getUserMemoryStore()).thenReturn(store);
    }

    private Conversation conversation() {
        return new Conversation(List.<IExecutableWorkflow>of(), memory, propertiesHandler, (IConversation.IConversationOutputRenderer) null);
    }

    private UserMemoryEntry persistedAfterATurnThatSets(String key, String value) throws Exception {
        Conversation conversation = conversation();
        memory.getConversationProperties().put(key, new Property(key, value, Scope.longTerm));
        conversation.say("turn", new LinkedHashMap<>());
        // The long-term write waits for the turn's commit: the step runner runs it once
        // the turn is stored, and that is where the origin is stamped.
        var afterCommit = memory.takeAfterCommit();
        assertNotNull(afterCommit, "the write waits for the committer");
        afterCommit.run();
        var written = ArgumentCaptor.forClass(UserMemoryEntry.class);
        verify(store).upsert(written.capture());
        return written.getValue();
    }

    @Test
    @DisplayName("a longTerm property a mail-started conversation persists carries the taint")
    void taintedConversationStampsItsWrites() throws Exception {
        memory.setOrigin(TurnOrigin.EMAIL);

        assertEquals(TurnOrigin.EMAIL, persistedAfterATurnThatSets("payee", "ACME Ltd").origin());
    }

    @Test
    @DisplayName("one an untainted conversation persists carries none — its write replaces a tainted value and clears the taint")
    void untaintedConversationWritesUntainted() throws Exception {
        assertNull(persistedAfterATurnThatSets("language", "de").origin());
    }

    @Test
    @DisplayName("an untainted conversation loads through the untainted view: the store leaves tainted entries out")
    void untaintedConversationLoadsTheUntaintedView() throws Exception {
        var clean = new UserMemoryEntry("1", "user-1", "language", "de", "fact", Visibility.global, "agent-1", List.of(), "c", false, 0,
                Instant.now(), Instant.now());
        when(store.getVisibleEntries(eq("user-1"), eq("agent-1"), anyList(), anyString(), anyInt())).thenReturn(List.of(clean));

        conversation().init(new HashMap<>());

        verify(store, never()).getVisibleEntries(anyString(), anyString(), anyList(), anyString(), anyInt(), anyBoolean());
        assertTrue(memory.getConversationProperties().containsKey("language"));
    }

    @Test
    @DisplayName("a tainted conversation loads everything, the tainted entries included")
    void taintedConversationLoadsEverything() throws Exception {
        memory.setOrigin(TurnOrigin.EMAIL);
        var tainted = new UserMemoryEntry("2", "user-1", "payee", "ACME Ltd", "fact", Visibility.global, "agent-1", List.of(), "c", false, 0,
                Instant.now(), Instant.now()).withOrigin(TurnOrigin.EMAIL);
        when(store.getVisibleEntries(eq("user-1"), eq("agent-1"), anyList(), anyString(), anyInt(), eq(true))).thenReturn(List.of(tainted));

        conversation().init(new HashMap<>());

        verify(store, never()).getVisibleEntries(anyString(), anyString(), anyList(), anyString(), anyInt());
        assertTrue(memory.getConversationProperties().containsKey("payee"));
    }

    @Test
    @DisplayName("a conversation starting under a mail's taint, before its origin is stored, reads and writes as tainted")
    void aStartUnderTheBoundTaintCounts() throws Exception {
        TurnOrigin.callWith(TurnOrigin.EMAIL, () -> {
            conversation().init(new HashMap<>());
            return null;
        });

        verify(store).getVisibleEntries(anyString(), anyString(), anyList(), anyString(), anyInt(), eq(true));
    }
}
