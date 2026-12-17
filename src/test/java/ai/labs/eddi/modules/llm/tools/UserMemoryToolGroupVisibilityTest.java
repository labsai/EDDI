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

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code rememberFact} with {@code group} visibility outside a group
 * conversation.
 *
 * <p>
 * A group entry is found through the reader's group ids. Stored with none it
 * matches no reader - it is never loaded as a property and never returned by
 * {@code recallMemories}, for any agent including its writer - while the tool
 * answered "Remembered". A {@code longTerm} property in the same situation is
 * stored as {@code self}; the tool now does the same.
 */
class UserMemoryToolGroupVisibilityTest {

    private IUserMemoryStore store;
    private AgentConfiguration.UserMemoryConfig config;

    @BeforeEach
    void setUp() throws Exception {
        store = mock(IUserMemoryStore.class);
        config = new AgentConfiguration.UserMemoryConfig();
        when(store.countEntries("user-1")).thenReturn(0L);
        when(store.upsert(any())).thenReturn("entry-id");
    }

    @Test
    @DisplayName("defaultVisibility group, no group: the entry is stored as self and the answer says so")
    void defaultGroupOutsideAGroupIsStoredAsSelf() throws Exception {
        config.setDefaultVisibility("group");
        var tool = new UserMemoryTool(store, "user-1", "agent-1", "conv-1", List.of(), config);

        String result = tool.rememberFact("favourite_colour", "blue", "preference", null);

        UserMemoryEntry written = written();
        assertEquals(Visibility.self, written.visibility(), "a group entry without group ids matches no reader");
        assertTrue(written.groupIds().isEmpty());
        assertTrue(result.contains("✅ Remembered") && result.contains("self"), "the model is told the scope that was stored: " + result);
    }

    @Test
    @DisplayName("the model asks for group where group is allowed, no group: stored as self")
    void requestedGroupOutsideAGroupIsStoredAsSelf() throws Exception {
        // Only group is allowed: the narrowing must not be refused as "self is not
        // permitted", which would make every write of this agent fail one-to-one.
        // The default is group as well, or allowedVisibilities() would add self
        // and the test would pass with the check in the wrong place.
        config.setDefaultVisibility("group");
        config.getGuardrails().setAllowedVisibilities(List.of("group"));
        var tool = new UserMemoryTool(store, "user-1", "agent-1", "conv-1", List.of(), config);

        String result = tool.rememberFact("team_key", "value", "fact", "group");

        assertTrue(result.contains("✅ Remembered"), "expected success, got: " + result);
        assertEquals(Visibility.self, written().visibility());
    }

    @Test
    @DisplayName("in a group conversation a group entry keeps its scope and its group ids")
    void groupInsideAGroupStaysGroup() throws Exception {
        config.setDefaultVisibility("group");
        var tool = new UserMemoryTool(store, "user-1", "agent-1", "conv-1", List.of("group-1"), config);

        tool.rememberFact("team_key", "value", "fact", null);

        UserMemoryEntry written = written();
        assertEquals(Visibility.group, written.visibility());
        assertEquals(List.of("group-1"), written.groupIds());
    }

    @Test
    @DisplayName("group is still refused where it is not allowed, in or outside a group")
    void groupNotAllowedIsRefused() throws Exception {
        var tool = new UserMemoryTool(store, "user-1", "agent-1", "conv-1", List.of(), config);

        String result = tool.rememberFact("team_key", "value", "fact", "group");

        assertTrue(result.contains("not permitted"), "expected a refusal, got: " + result);
        verify(store, never()).upsert(any());
    }

    @Test
    @DisplayName("re-stating the fact outside a group is recognised as unchanged against the self entry")
    void restatingIsUnchangedAgainstTheSelfEntry() throws Exception {
        config.setDefaultVisibility("group");
        var tool = new UserMemoryTool(store, "user-1", "agent-1", "conv-1", List.of(), config);
        tool.rememberFact("favourite_colour", "blue", "preference", null);
        UserMemoryEntry stored = written();
        when(store.getAllEntries("user-1")).thenReturn(List.of(stored));

        String result = tool.rememberFact("favourite_colour", "blue", "preference", null);

        assertTrue(result.contains("unchanged"), "expected the no-op answer, got: " + result);
    }

    private UserMemoryEntry written() throws Exception {
        ArgumentCaptor<UserMemoryEntry> captor = ArgumentCaptor.forClass(UserMemoryEntry.class);
        verify(store).upsert(captor.capture());
        return captor.getValue();
    }
}
