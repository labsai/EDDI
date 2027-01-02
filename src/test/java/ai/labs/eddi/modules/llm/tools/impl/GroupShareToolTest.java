/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools.impl;

import ai.labs.eddi.engine.internal.groups.DiscussionPeople;
import ai.labs.eddi.engine.internal.groups.PeopleFixtures;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.MemberType;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.AttachmentShareService;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.attachments.SharePolicy;
import ai.labs.eddi.engine.attachments.ShareReason;
import ai.labs.eddi.engine.internal.groups.GroupAttachmentBinder;
import ai.labs.eddi.engine.internal.groups.LiveDiscussionRegistry;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.modules.llm.tools.ToolCacheService;
import ai.labs.eddi.modules.llm.tools.TurnCounter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

@DisplayName("shareWithGroup — a member shares files with its discussion (WP 3.4)")
class GroupShareToolTest {

    private static final String MEMBER = "6560a1b2c3d4e5f6a7b8c901";
    private static final String OTHER = "6560a1b2c3d4e5f6a7b8c902";
    private static final String STRANGER = "6560a1b2c3d4e5f6a7b8c903";
    private static final String GC_ID = "6560a1b2c3d4e5f6a7b8c9ff";
    private static final String REPORT = "6560a1b2c3d4e5f6a7b8c911";
    private static final String NOTES = "6560a1b2c3d4e5f6a7b8c912";
    private static final String FOREIGN = "6560a1b2c3d4e5f6a7b8c913";

    private static final GroupMember AGENT_A = new GroupMember("agent-a", "A", 1, null);
    private static final GroupMember AGENT_B = new GroupMember("agent-b", "B", 2, null);

    private InMemoryAttachmentStore store;
    private ConversationMemory memory;
    private LiveDiscussionRegistry registry;
    private GroupConversation gc;

    @BeforeEach
    void setUp() throws Exception {
        store = spy(new InMemoryAttachmentStore()
                .put(REPORT, "report.pdf", "application/pdf", 1_000, MEMBER)
                .put(NOTES, "notes.txt", "text/plain", 10, MEMBER)
                .put(FOREIGN, "salary.pdf", "application/pdf", 1_000, STRANGER));
        memory = new ConversationMemory(MEMBER, "agent-a", 1, "user-1");
        gc = new GroupConversation();
        gc.setId(GC_ID);
        gc.setGroupId("group-1");
        gc.setMemberConversationIds(new HashMap<>(Map.of("agent-a", MEMBER, "agent-b", OTHER)));
        registry = new LiveDiscussionRegistry();
        registry.register(gc);
    }

    private GroupShareTool tool(List<GroupMember> members, int maxShared) {
        var policy = new SharePolicy(5, 10, 3, 0, Set.of(), TurnCounter.onStep(memory, "documents:shares"));
        return new GroupShareTool(memory, new AttachmentShareService(store, null, null), store, policy, registry, GC_ID,
                DiscussionPeople.of(PeopleFixtures.groupOf(members.toArray(GroupMember[]::new)), "group-1", null),
                maxShared);
    }

    private static GroupMember human(String principalId) {
        return new GroupMember(principalId, "Pat", 3, null, MemberType.HUMAN);
    }

    @Test
    @DisplayName("a file is granted to the discussion, recorded on it and on the member's step")
    void shares() throws Exception {
        String reply = tool(List.of(AGENT_A, AGENT_B), 20).shareWithGroup(List.of("report.pdf"));

        assertTrue(reply.startsWith("Shared with the group: report.pdf"), reply);
        assertTrue(store.isGranted(REPORT, GC_ID));
        assertEquals(1, gc.getMemberShares().size());
        assertEquals(List.of(MEMBER), gc.getMemberShares().getFirst().deliveredTo(), "the sharer already has it");
        assertEquals(List.of(AttachmentSelector.wholeFile(REPORT)), gc.getAttachmentSelectors());
        assertEquals(REPORT, gc.getAttachments().getFirst().getStorageRef());
        var rows = memory.getCurrentStep().getData(MemoryKeys.ATTACHMENTS_SHARED).getResult();
        assertEquals(ShareReason.GROUP_SHARE.name(), rows.getFirst().get("reason"));
    }

    @Test
    @DisplayName("a refused earlier file whose lineage cannot be resolved: nothing is shared")
    void unresolvedWithholdingRefused() throws Exception {
        refusedEarlierTurnWith(NOTES);
        doThrow(new IAttachmentStore.AttachmentStoreException("down")).when(store).rootOf(eq(NOTES), any());

        String reply = tool(List.of(AGENT_A, AGENT_B), 20).shareWithGroup(List.of("report.pdf"));

        assertEquals(GroupShareTool.WITHHELD_UNKNOWN, reply);
        verify(store, never()).grantAccess(any(), any());
        assertNull(gc.getMemberShares());
    }

    @Test
    @DisplayName("a refused earlier file the store resolves does not block another one (control)")
    void resolvedWithholdingShares() throws Exception {
        refusedEarlierTurnWith(NOTES);

        String reply = tool(List.of(AGENT_A, AGENT_B), 20).shareWithGroup(List.of("report.pdf"));

        assertTrue(reply.startsWith("Shared with the group: report.pdf"), reply);
    }

    /** A turn an input guardrail refused, recording a file without its lineage. */
    private void refusedEarlierTurnWith(String storageRef) {
        var attachment = new Attachment();
        attachment.setStorageRef(storageRef);
        attachment.setFileName("notes.txt");
        attachment.setMimeType("text/plain");
        var step = memory.getCurrentStep();
        step.storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(), List.<Object>of(attachment)));
        step.storeData(new Data<>(MemoryKeys.LLM_INPUT_WITHHELD_PREFIX + "task", Boolean.TRUE));
        memory.startNextStep();
    }

    @Test
    @DisplayName("HUMAN member who is not the owner: refused before anything is granted")
    void humanOutsiderRefused() throws Exception {
        store.owner(REPORT, new OwnerRef(OwnerScope.CONVERSATION, MEMBER, "user-1"));

        String reply = tool(List.of(AGENT_A, AGENT_B, human("user-9")), 20).shareWithGroup(List.of("report.pdf"));

        assertTrue(reply.contains("report.pdf: " + GroupShareTool.REFUSED_OUTSIDER), reply);
        verify(store, never()).grantAccess(any(), any());
        assertNull(gc.getMemberShares());
        assertNull(gc.getAttachmentSelectors());
    }

    @Test
    @DisplayName("HUMAN member who is the owner: shared (control for the refusal)")
    void humanOwnerShares() throws Exception {
        store.owner(REPORT, new OwnerRef(OwnerScope.CONVERSATION, MEMBER, "user-1"));

        String reply = tool(List.of(AGENT_A, human("user-1")), 20).shareWithGroup(List.of("report.pdf"));

        assertTrue(reply.startsWith("Shared with the group: report.pdf"), reply);
        assertTrue(store.isGranted(REPORT, GC_ID));
    }

    @Test
    @DisplayName("a HUMAN recorded on the running discussion is checked even if the saved roster no longer lists them")
    void recordedHumanChecked() throws Exception {
        store.owner(REPORT, new OwnerRef(OwnerScope.CONVERSATION, MEMBER, "user-1"));
        gc.setHumanMemberIds(List.of("user-9"));

        String reply = tool(List.of(AGENT_A, AGENT_B), 20).shareWithGroup(List.of("report.pdf"));

        assertTrue(reply.contains("report.pdf: " + GroupShareTool.REFUSED_OUTSIDER), reply);
        verify(store, never()).grantAccess(any(), any());
    }

    @Test
    @DisplayName("a recorded HUMAN who owns the file does not block the share")
    void recordedHumanOwner() throws Exception {
        store.owner(REPORT, new OwnerRef(OwnerScope.CONVERSATION, MEMBER, "user-1"));
        gc.setHumanMemberIds(List.of("user-1"));

        assertTrue(tool(List.of(AGENT_A), 20).shareWithGroup(List.of("report.pdf")).startsWith("Shared with the group"));
    }

    @Test
    @DisplayName("a file already held by the discussion is refused as already shared, without a grant")
    void duplicateRefused() throws Exception {
        GroupAttachmentBinder.addMemberShare(gc, AttachmentSelector.wholeFile(REPORT), "report.pdf", "application/pdf", 1_000, OTHER, 1, 3);

        String reply = tool(List.of(AGENT_A, AGENT_B), 20).shareWithGroup(List.of("report.pdf"));

        assertTrue(reply.contains(GroupShareTool.REFUSED_ALREADY), reply);
        verify(store, never()).grantAccess(any(), any());
        assertEquals(1, gc.getMemberShares().size());
    }

    @Test
    @DisplayName("personal-library file: the HUMAN must be its owner")
    void personalLibrary() throws Exception {
        store.owner(REPORT, new OwnerRef(OwnerScope.USER, "space-1", "user-1"));
        assertTrue(tool(List.of(AGENT_A, human("user-2")), 20).shareWithGroup(List.of("report.pdf")).contains(GroupShareTool.REFUSED_OUTSIDER));
        assertTrue(tool(List.of(AGENT_A, human("user-1")), 20).shareWithGroup(List.of("report.pdf")).startsWith("Shared with the group"));
    }

    @Test
    @DisplayName("team file with a HUMAN member: refused even when the HUMAN contributed it (fail closed until 5b.2)")
    void teamFileRefused() throws Exception {
        store.owner(REPORT, new OwnerRef(OwnerScope.TEAM, "team-1", "user-1"));

        String reply = tool(List.of(AGENT_A, human("user-1")), 20).shareWithGroup(List.of("report.pdf"));

        assertTrue(reply.contains(GroupShareTool.REFUSED_TEAM), reply);
        verify(store, never()).grantAccess(any(), any());
    }

    @Test
    @DisplayName("owner unknown (no user recorded) with a HUMAN member: refused")
    void unknownOwnerUser() throws Exception {
        // The store's default owner: the conversation, with no user.
        String reply = tool(List.of(AGENT_A, human("user-1")), 20).shareWithGroup(List.of("report.pdf"));
        assertTrue(reply.contains(GroupShareTool.REFUSED_OUTSIDER), reply);
        verify(store, never()).grantAccess(any(), any());
    }

    @Test
    @DisplayName("a file of another conversation is not found, and nothing is granted")
    void foreignNameNotFound() throws Exception {
        String reply = tool(List.of(AGENT_A, AGENT_B), 20).shareWithGroup(List.of("salary.pdf"));

        assertTrue(reply.contains("salary.pdf: not found"), reply);
        verify(store, never()).grantAccess(any(), any());
    }

    @Test
    @DisplayName("the per-discussion cap: the file over it is refused, and so is every later one")
    void capReached() throws Exception {
        String reply = tool(List.of(AGENT_A, AGENT_B), 1).shareWithGroup(List.of("report.pdf", "notes.txt"));

        assertTrue(reply.contains("Shared with the group: report.pdf"), reply);
        assertTrue(reply.contains("notes.txt: this discussion already holds 1 shared files"), reply);
        assertFalse(store.isGranted(NOTES, GC_ID));
        assertEquals(1, gc.getMemberShares().size());

        String again = tool(List.of(AGENT_A, AGENT_B), 1).shareWithGroup(List.of("notes.txt"));
        assertTrue(again.contains("notes.txt: this discussion already holds 1 shared files"), again);
        assertFalse(store.isGranted(NOTES, GC_ID));
    }

    @Test
    @DisplayName("a file already in the discussion is not shared again")
    void alreadyShared() throws Exception {
        tool(List.of(AGENT_A, AGENT_B), 20).shareWithGroup(List.of("report.pdf"));
        String reply = tool(List.of(AGENT_A, AGENT_B), 20).shareWithGroup(List.of("report.pdf"));

        assertTrue(reply.contains("report.pdf: " + GroupShareTool.REFUSED_ALREADY), reply);
        assertEquals(1, gc.getMemberShares().size());
    }

    @Test
    @DisplayName("a discussion that is not running, or of which this conversation is no member, shares nothing")
    void notRunning() throws Exception {
        var notAMember = new HashMap<>(Map.of("agent-b", OTHER));
        gc.setMemberConversationIds(notAMember);
        assertEquals(GroupShareTool.NOT_RUNNING, tool(List.of(AGENT_A), 20).shareWithGroup(List.of("report.pdf")));

        gc.setMemberConversationIds(new HashMap<>(Map.of("agent-a", MEMBER)));
        registry.unregister(GC_ID);
        assertEquals(GroupShareTool.NOT_RUNNING, tool(List.of(AGENT_A), 20).shareWithGroup(List.of("report.pdf")));
        verify(store, never()).grantAccess(any(), any());
    }

    @Test
    @DisplayName("never served from the result cache: a cached reply would share nothing")
    void neverCached() {
        assertTrue(ToolCacheService.isConversationBound(GroupShareTool.class));
    }

    @Test
    @DisplayName("earlier files that cannot be listed: nothing is shared and nothing is granted")
    void earlierFilesUnknown() throws Exception {
        doThrow(new IllegalStateException("store down")).when(store).listByConversation(GC_ID);

        assertEquals(GroupShareTool.EARLIER_UNKNOWN, tool(List.of(AGENT_A), 20).shareWithGroup(List.of("report.pdf")));
        verify(store, never()).grantAccess(any(), any());
        assertNull(gc.getAttachmentSelectors());
    }

    @Test
    @DisplayName("the share records how far the file has travelled and the sharer's limit")
    void recordsHops() {
        tool(List.of(AGENT_A, AGENT_B), 20).shareWithGroup(List.of("report.pdf"));

        assertEquals(1, gc.getMemberShares().getFirst().shareDepth());
        assertEquals(3, gc.getMemberShares().getFirst().shareDepthMax());
    }

    @Test
    @DisplayName("no names: nothing is read")
    void noNames() throws Exception {
        assertEquals(GroupShareTool.NO_NAMES, tool(List.of(AGENT_A), 20).shareWithGroup(List.of(" ")));
        assertEquals(GroupShareTool.NO_NAMES, tool(List.of(AGENT_A), 20).shareWithGroup(null));
    }
}
