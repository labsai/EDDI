/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.AttachmentConfig;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.attachments.AttachmentShareService;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.documents.DocumentBounds;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.internal.groups.LiveDiscussionRegistry;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.modules.llm.model.DocumentsConfig;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.tools.spi.ToolAssemblyContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The gates of {@code shareWithGroup}: absent unless the group's
 * {@code attachmentConfig.allowMemberSharing} and the agent's
 * {@code documents.sharing.delegation} are both on, for a member of a running
 * discussion (WP 3.4, I6, I8).
 */
@DisplayName("GroupShareToolsProvider — gate by absence")
class GroupShareToolsProviderTest {

    private static final String MEMBER = "6560a1b2c3d4e5f6a7b8c901";
    private static final String GC_ID = "6560a1b2c3d4e5f6a7b8c9ff";
    private static final String GROUP_ID = "6560a1b2c3d4e5f6a7b8c9aa";

    private IAgentGroupStore groupStore;
    private IAttachmentStore attachmentStore;
    private LiveDiscussionRegistry registry;
    private ConversationMemory memory;
    private AgentGroupConfiguration group;

    @BeforeEach
    void setUp() throws Exception {
        groupStore = mock(IAgentGroupStore.class);
        attachmentStore = mock(IAttachmentStore.class);
        registry = new LiveDiscussionRegistry();
        var gc = new GroupConversation();
        gc.setId(GC_ID);
        gc.setGroupId(GROUP_ID);
        gc.setMemberConversationIds(new HashMap<>(Map.of("agent-a", MEMBER)));
        registry.register(gc);
        memory = new ConversationMemory(MEMBER, "agent-a", 1, "user-1");
        group = new AgentGroupConfiguration();
        group.setMembers(List.of(new GroupMember("agent-a", "A", 1, null)));
        group.setAttachmentConfig(new AttachmentConfig(true, null));
        var resourceId = mock(IResourceStore.IResourceId.class);
        when(resourceId.getVersion()).thenReturn(1);
        when(groupStore.getCurrentResourceId(GROUP_ID)).thenReturn(resourceId);
        when(groupStore.read(GROUP_ID, 1)).thenReturn(group);
    }

    private static LlmConfiguration.Task task(Boolean delegation) {
        var task = new LlmConfiguration.Task();
        if (delegation != null) {
            var documents = new DocumentsConfig();
            var sharing = new DocumentsConfig.Sharing();
            sharing.setDelegation(delegation);
            documents.setSharing(sharing);
            task.setDocuments(documents);
        }
        return task;
    }

    private GroupShareToolsProvider provider(DocumentBounds bounds) {
        return new GroupShareToolsProvider(registry, groupStore, new AttachmentShareService(attachmentStore, null, null), attachmentStore,
                DocumentSettings.of(Map.of(), bounds), 5);
    }

    private GroupShareToolsProvider provider() {
        return provider(DocumentBounds.of(Map.of(DocumentBounds.MAX_SHARED_PER_DISCUSSION_PATH, 20)));
    }

    private ToolAssemblyContext ctx(LlmConfiguration.Task task, String groupConversationId) {
        return new ToolAssemblyContext(memory, task, null, null, "user-1", "agent-a", groupConversationId);
    }

    @Test
    @DisplayName("every gate open: one tool, shareWithGroup, whose only parameter is the file names (I1)")
    void assembled() {
        var contribution = provider().contribute(ctx(task(true), GC_ID));

        assertEquals(1, contribution.specs().size());
        var spec = contribution.specs().getFirst();
        assertEquals("shareWithGroup", spec.name());
        assertEquals(List.of("attachments"), List.copyOf(spec.parameters().properties().keySet()));
    }

    @Test
    @DisplayName("no attachmentConfig: absent")
    void noConfig() {
        group.setAttachmentConfig(null);
        assertTrue(provider().contribute(ctx(task(true), GC_ID)).specs().isEmpty());
    }

    @Test
    @DisplayName("allowMemberSharing false or unset: absent")
    void flagFalse() {
        group.setAttachmentConfig(new AttachmentConfig(false, 20));
        assertTrue(provider().contribute(ctx(task(true), GC_ID)).specs().isEmpty());
        group.setAttachmentConfig(new AttachmentConfig(null, 20));
        assertTrue(provider().contribute(ctx(task(true), GC_ID)).specs().isEmpty());
    }

    @Test
    @DisplayName("agent documents.sharing.delegation false or unset: absent")
    void agentGateFalse() {
        assertTrue(provider().contribute(ctx(task(false), GC_ID)).specs().isEmpty());
        assertTrue(provider().contribute(ctx(task(null), GC_ID)).specs().isEmpty());
    }

    @Test
    @DisplayName("operator bound 0: absent")
    void boundZero() {
        var none = provider(DocumentBounds.of(Map.of(DocumentBounds.MAX_SHARED_PER_DISCUSSION_PATH, 0)));
        assertTrue(none.contribute(ctx(task(true), GC_ID)).specs().isEmpty());
    }

    @Test
    @DisplayName("outside a discussion, or naming one this conversation is no member of: absent, and the group is not even read")
    void notAMember() throws Exception {
        assertTrue(provider().contribute(ctx(task(true), null)).specs().isEmpty());
        assertTrue(provider().contribute(ctx(task(true), "6560a1b2c3d4e5f6a7b8c9ee")).specs().isEmpty());
        verify(groupStore, never()).getCurrentResourceId(anyString());
    }

    @Test
    @DisplayName("an unreadable group withholds the tool")
    void unreadableGroup() throws Exception {
        when(groupStore.read(GROUP_ID, 1)).thenThrow(new IResourceStore.ResourceStoreException("down"));
        assertTrue(provider().contribute(ctx(task(true), GC_ID)).specs().isEmpty());
    }

    @Test
    @DisplayName("assembling never reaches the attachment store (I8)")
    void noStoreAtAssembly() {
        provider().contribute(ctx(task(true), GC_ID));
        verifyNoInteractions(attachmentStore);
    }
}
