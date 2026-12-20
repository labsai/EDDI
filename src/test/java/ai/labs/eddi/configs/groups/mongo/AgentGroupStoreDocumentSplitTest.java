/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups.mongo;

import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DiscussionStyle;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DocumentSplitConfig;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.datastore.IResourceStorage;
import ai.labs.eddi.datastore.IResourceStorageFactory;
import ai.labs.eddi.datastore.serialization.IDocumentBuilder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The store refuses a {@code documentSplit} key that is not available, on
 * create and on update (WP 3.2) — so every write path (REST, MCP, import) is
 * covered.
 */
@DisplayName("AgentGroupStore — documentSplit at save time")
class AgentGroupStoreDocumentSplitTest {

    @SuppressWarnings("unchecked")
    private static AgentGroupStore store() {
        IResourceStorageFactory storageFactory = mock(IResourceStorageFactory.class);
        when(storageFactory.create(eq("groups"), any(), eq(AgentGroupConfiguration.class))).thenReturn(mock(IResourceStorage.class));
        return new AgentGroupStore(storageFactory, mock(IDocumentBuilder.class));
    }

    private static AgentGroupConfiguration groupWith(DocumentSplitConfig split) {
        var config = new AgentGroupConfiguration();
        config.setName("Readers");
        config.setStyle(DiscussionStyle.TASK_FORCE);
        config.setModeratorAgentId("mod");
        config.setMembers(List.of(new GroupMember("mod", "Moderator", 0, null), new GroupMember("a", "A", 1, null)));
        config.setDocumentSplit(split);
        return config;
    }

    private static final DocumentSplitConfig NOT_LIVE = new DocumentSplitConfig(true, null, null, null, null, null, null,
            new DocumentSplitConfig.Merge("HIERARCHICAL", null), null, null, null);

    @Test
    @DisplayName("create refuses a key that is not available")
    void create_refusesANonLiveKey() {
        var e = assertThrows(IllegalArgumentException.class, () -> store().create(groupWith(NOT_LIVE)));
        assertTrue(e.getMessage().contains("documentSplit.merge.strategy is not available in this version"), e.getMessage());
    }

    @Test
    @DisplayName("update refuses a key that is not available")
    void update_refusesANonLiveKey() {
        var e = assertThrows(IllegalArgumentException.class, () -> store().update("6740a1b2c3d4e5f6a7b8c9d0", 1, groupWith(NOT_LIVE)));
        assertTrue(e.getMessage().contains("documentSplit.merge.strategy is not available in this version"), e.getMessage());
    }

    @Test
    @DisplayName("create refuses an instruction with a foreign expression")
    void create_refusesAForeignExpression() {
        var split = new DocumentSplitConfig(true, null, "Summarize {#eval 1}", null, null, null, null, null, null, null, null);
        var e = assertThrows(IllegalArgumentException.class, () -> store().create(groupWith(split)));
        assertTrue(e.getMessage().contains("documentSplit.perUnitInstruction may use only"), e.getMessage());
    }
}
