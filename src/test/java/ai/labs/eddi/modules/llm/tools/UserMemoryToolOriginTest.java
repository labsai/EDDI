/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools;

import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.properties.model.Property.Visibility;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The memory tool and the origin taint: a fact a mail-started conversation
 * writes carries the taint, and a conversation no mail started is not shown it.
 */
@DisplayName("UserMemoryTool — entry origin")
class UserMemoryToolOriginTest {

    private static final String USER = "user-1";
    private static final String AGENT = "agent-a";

    private IUserMemoryStore store;
    private AgentConfiguration.UserMemoryConfig config;

    @BeforeEach
    void setUp() {
        store = mock(IUserMemoryStore.class);
        config = new AgentConfiguration.UserMemoryConfig();
    }

    private UserMemoryTool tool(String origin) {
        return new UserMemoryTool(store, USER, AGENT, "conv-1", List.of(), config, () -> false, null, key -> {
        }, false, origin);
    }

    private static UserMemoryEntry global(String id, String key, String origin) {
        return new UserMemoryEntry(id, USER, key, "value-of-" + key, "fact", Visibility.global, AGENT, List.of(), "conv-x", false, 0,
                Instant.now(), Instant.now()).withOrigin(origin);
    }

    private static UserMemoryEntry own(String id, String key, String origin) {
        return new UserMemoryEntry(id, USER, key, "value-of-" + key, "fact", Visibility.self, AGENT, List.of(), "conv-x", false, 0,
                Instant.now(), Instant.now()).withOrigin(origin);
    }

    @Test
    @DisplayName("a fact written in a mail-started conversation carries the taint; one written elsewhere carries none")
    void writesCarryTheConversationsOrigin() throws Exception {
        tool("email").rememberFact("payee", "ACME Ltd", "fact", "self");
        tool(null).rememberFact("language", "de", "fact", "self");

        var written = ArgumentCaptor.forClass(UserMemoryEntry.class);
        verify(store, times(2)).upsert(written.capture());
        assertEquals("email", written.getAllValues().get(0).origin());
        assertNull(written.getAllValues().get(1).origin());
    }

    @Test
    @DisplayName("an untainted conversation recalls through the untainted view; a tainted one reads everything")
    void recallUsesTheReadersView() throws Exception {
        when(store.getVisibleEntries(eq(USER), eq(AGENT), any(), any(), anyInt())).thenReturn(List.of(global("1", "language", null)));
        when(store.getVisibleEntries(eq(USER), eq(AGENT), any(), any(), anyInt(), eq(true)))
                .thenReturn(List.of(global("1", "language", null), global("2", "payee", "email")));

        String clean = tool(null).recallMemories();
        assertTrue(clean.contains("language") && !clean.contains("payee"), clean);
        verify(store, never()).getVisibleEntries(any(), any(), any(), any(), anyInt(), anyBoolean());

        String tainted = tool("email").recallMemories();
        assertTrue(tainted.contains("payee"), tainted);
    }

    @Test
    @DisplayName("an untainted conversation re-stating a tainted value writes it, which clears the taint; the reverse is a no-op")
    void aCleanRestatementClearsTheTaint() throws Exception {
        // The agent's own (self) entries: the visibility the tool allows by default.
        var tainted = own("2", "payee", "email");
        when(store.getAllEntries(USER)).thenReturn(List.of(tainted));
        when(store.replaceIfUnchanged(eq("2"), any(), any())).thenReturn(true);

        tool(null).rememberFact("payee", "value-of-payee", "fact", "self");

        var written = ArgumentCaptor.forClass(UserMemoryEntry.class);
        verify(store).replaceIfUnchanged(eq("2"), written.capture(), any());
        assertNull(written.getValue().origin());

        when(store.getAllEntries(USER)).thenReturn(List.of(own("3", "language", null)));
        assertTrue(tool("email").rememberFact("language", "value-of-language", "fact", "self").contains("unchanged"));
    }

    @Test
    @DisplayName("search and forget do not reach a tainted entry from an untainted conversation")
    void searchAndForgetHideTaintedEntries() throws Exception {
        var taintedEntry = global("2", "payee", "email");
        when(store.filterEntries(USER, "payee")).thenReturn(List.of(taintedEntry));
        when(store.getByKey(USER, "payee")).thenReturn(Optional.of(taintedEntry));
        when(store.getAllEntries(USER)).thenReturn(List.of(taintedEntry));

        assertFalse(tool(null).searchMemory("payee").contains("ACME") || tool(null).searchMemory("payee").contains("value-of-payee"));
        assertTrue(tool("email").searchMemory("payee").contains("value-of-payee"));

        assertTrue(tool(null).forgetFact("payee").contains("No memory"), "an untainted conversation cannot see it, so cannot delete it");
        verify(store, never()).deleteEntry("2");
    }
}
