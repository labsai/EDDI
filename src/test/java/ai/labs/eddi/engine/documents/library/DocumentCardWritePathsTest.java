/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library;

import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.properties.model.Properties;
import ai.labs.eddi.configs.properties.model.Property.Visibility;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import ai.labs.eddi.configs.properties.rest.RestPropertiesStore;
import ai.labs.eddi.configs.properties.rest.RestUserMemoryStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.mcp.McpMemoryTools;
import ai.labs.eddi.engine.security.GroupMemoryAccessGuard;
import ai.labs.eddi.engine.security.OwnershipValidator;
import ai.labs.eddi.modules.llm.tools.UserMemoryTool;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * WP-5a.3: no write path but the library's own may create, overwrite or delete
 * a document memory card — not the in-conversation memory tool, not REST, not
 * MCP, and not the flat properties API. One nested class per path; each case
 * fails if its guard is removed (the store mock would otherwise be written to).
 */
@DisplayName("Memory cards — every external write path refuses doc: keys and the document category")
class DocumentCardWritePathsTest {

    private static final String CARD_KEY = "doc:0123456789abcdef";

    private IUserMemoryStore store;

    @BeforeEach
    void setUp() {
        store = mock(IUserMemoryStore.class);
    }

    private static UserMemoryEntry card(String agentId, Instant at) {
        return new UserMemoryEntry("id-card", "user-1", CARD_KEY, Map.of("name", "mine/report", "title", "report.pdf"), "document",
                Visibility.self, agentId, List.of(), null, false, 0, at, at);
    }

    /**
     * A card and a fact of user-1, with the store's real
     * delete-all-except-reserved.
     */
    private void cardAndFact() throws Exception {
        var fact = new UserMemoryEntry("id-fact", "user-1", "colour", "blue", "fact", Visibility.global, null, List.of(), null, false, 0,
                Instant.now(), Instant.now());
        when(store.getAllEntries("user-1")).thenReturn(List.of(card("agent-1", Instant.now()), fact));
        when(store.deleteAllExceptReserved(anyString())).thenCallRealMethod();
    }

    @Nested
    @DisplayName("the in-conversation memory tool")
    class MemoryTool {

        private AgentConfiguration.UserMemoryConfig config;
        private UserMemoryTool tool;

        @BeforeEach
        void setUp() {
            config = new AgentConfiguration.UserMemoryConfig();
            tool = new UserMemoryTool(store, "user-1", "agent-1", "conv-1", List.of(), config);
        }

        @ParameterizedTest
        @ValueSource(strings = {CARD_KEY, "DOC:anything", "  doc:x"})
        @DisplayName("rememberFact refuses a doc: key")
        void rememberRefusesCardKey(String key) throws Exception {
            String result = tool.rememberFact(key, "my notes", "fact", "self");
            assertTrue(result.contains("document library"), result);
            verify(store, never()).upsert(any());
            verify(store, never()).upsertIfOwnedBy(any(), any());
        }

        @Test
        @DisplayName("rememberFact refuses the document category, even where a guardrail lists it")
        void rememberRefusesDocumentCategory() throws Exception {
            config.getGuardrails().setAllowedCategories(List.of("fact", "document"));
            String result = tool.rememberFact("report", "notes", "document", "self");
            assertTrue(result.contains("not allowed"), result);
            verify(store, never()).upsert(any());
        }

        @Test
        @DisplayName("forgetFact refuses a doc: key")
        void forgetRefusesCardKey() throws Exception {
            when(store.getByKey("user-1", CARD_KEY)).thenReturn(Optional.of(card("agent-1", Instant.now())));
            String result = tool.forgetFact(CARD_KEY);
            assertTrue(result.contains("document library"), result);
            verify(store, never()).deleteEntry(anyString());
            verify(store, never()).deleteEntryIfUnchanged(anyString(), any());
        }

        @Test
        @DisplayName("evict_oldest never evicts a card to make room")
        void evictionSkipsCards() throws Exception {
            config.setMaxEntriesPerUser(1);
            config.setOnCapReached("evict_oldest");
            tool = new UserMemoryTool(store, "user-1", "agent-1", "conv-1", List.of(), config);
            when(store.getAllEntries("user-1")).thenReturn(List.of(card("agent-1", Instant.parse("2020-01-01T00:00:00Z"))));
            when(store.countEntries("user-1")).thenReturn(1L);

            String result = tool.rememberFact("fresh", "value", "fact", "self");

            assertTrue(result.contains("capacity"), result);
            verify(store, never()).deleteEntry("id-card");
            verify(store, never()).deleteEntryIfUnchanged(any(), any());
        }
    }

    @Nested
    @DisplayName("REST /usermemorystore")
    class Rest {

        private RestUserMemoryStore rest;

        @BeforeEach
        void setUp() {
            rest = new RestUserMemoryStore(store, mock(SecurityIdentity.class), mock(OwnershipValidator.class),
                    mock(GroupMemoryAccessGuard.class));
        }

        @Test
        @DisplayName("an upsert of a doc: key is a 400 and writes nothing")
        void upsertCardKey() throws Exception {
            var entry = new UserMemoryEntry(null, "user-1", CARD_KEY, "x", "fact", Visibility.global, null, List.of(), null, false, 0, null,
                    null);
            Response response = rest.upsertMemory(entry);
            assertEquals(400, response.getStatus());
            verify(store, never()).upsert(any());
        }

        @Test
        @DisplayName("an upsert with category document is a 400 and writes nothing")
        void upsertDocumentCategory() throws Exception {
            var entry = new UserMemoryEntry(null, "user-1", "report", "x", "document", Visibility.global, null, List.of(), null, false, 0,
                    null, null);
            Response response = rest.upsertMemory(entry);
            assertEquals(400, response.getStatus());
            verify(store, never()).upsert(any());
        }

        @Test
        @DisplayName("deleting a card by id is a 400 and deletes nothing")
        void deleteCard() throws Exception {
            when(store.findEntryById("id-card")).thenReturn(Optional.of(card("agent-1", Instant.now())));
            Response response = rest.deleteMemory("id-card");
            assertEquals(400, response.getStatus());
            verify(store, never()).deleteEntry(anyString());
        }

        @Test
        @DisplayName("delete-all-memories deletes the memories and keeps the card")
        void deleteAllKeepsCard() throws Exception {
            cardAndFact();
            assertEquals(204, rest.deleteAllForUser("user-1").getStatus());
            verify(store).deleteEntry("id-fact");
            verify(store, never()).deleteEntry("id-card");
        }
    }

    @Nested
    @DisplayName("REST flat properties")
    class FlatProperties {

        @Test
        @DisplayName("a merge naming a doc: key is a 400 and writes nothing")
        void mergeCardKey() throws Exception {
            var rest = new RestPropertiesStore(store, mock(SecurityIdentity.class), mock(OwnershipValidator.class));
            var properties = new Properties();
            properties.put(CARD_KEY, "x");
            Response response = rest.mergeProperties("user-1", properties);
            assertEquals(400, response.getStatus());
            verify(store, never()).mergeProperties(anyString(), any());
        }
    }

    @Nested
    @DisplayName("MCP memory tools")
    class Mcp {

        private McpMemoryTools tools;

        @BeforeEach
        void setUp() {
            tools = new McpMemoryTools(store, mock(IJsonSerialization.class), mock(SecurityIdentity.class), mock(OwnershipValidator.class),
                    mock(GroupMemoryAccessGuard.class), false);
        }

        @Test
        @DisplayName("upsert_user_memory refuses a doc: key")
        void upsertCardKey() throws Exception {
            String result = tools.upsertUserMemory("user-1", CARD_KEY, "x", "agent-1", "fact", "self", null);
            assertTrue(result.contains("document library"), result);
            verify(store, never()).upsert(any());
        }

        @Test
        @DisplayName("upsert_user_memory refuses the document category instead of storing it as a fact")
        void upsertDocumentCategory() throws Exception {
            String result = tools.upsertUserMemory("user-1", "report", "x", "agent-1", "document", "self", null);
            assertTrue(result.contains("category must be one of"), result);
            verify(store, never()).upsert(any());
        }

        @Test
        @DisplayName("delete_user_memory refuses a card")
        void deleteCard() throws Exception {
            when(store.findEntryById("id-card")).thenReturn(Optional.of(card("agent-1", Instant.now())));
            String result = tools.deleteUserMemory("id-card");
            assertTrue(result.contains("document library"), result);
            verify(store, never()).deleteEntry(anyString());
        }

        @Test
        @DisplayName("delete_all_user_memories deletes the memories and keeps the card")
        void deleteAllKeepsCard() throws Exception {
            cardAndFact();
            tools.deleteAllUserMemories("user-1", "CONFIRM");
            verify(store).deleteEntry("id-fact");
            verify(store, never()).deleteEntry("id-card");
        }
    }
}
