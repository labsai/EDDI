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
import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.attachments.AttachmentShareService;
import ai.labs.eddi.engine.attachments.IAttachmentStore.OwnerRef;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.InMemoryAttachmentStore;
import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.DocumentBounds;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryEnvironment.CallingDiscussion;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryEnvironment;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryTurn.GroupFacts;
import ai.labs.eddi.engine.internal.groups.DiscussionPeople.Verdict;
import ai.labs.eddi.engine.internal.groups.GroupAttachmentBinder;
import ai.labs.eddi.engine.internal.groups.LiveDiscussionRegistry;
import ai.labs.eddi.engine.internal.groups.PeopleFixtures;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.modules.llm.model.DocumentsConfig;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.tools.spi.ToolAssemblyContext;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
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

    private void nestedGroup(String id, AgentGroupConfiguration config) throws Exception {
        var resourceId = mock(IResourceStore.IResourceId.class);
        when(resourceId.getVersion()).thenReturn(1);
        when(groupStore.getCurrentResourceId(id)).thenReturn(resourceId);
        when(groupStore.read(id, 1)).thenReturn(config);
    }

    private static AgentGroupConfiguration groupOf(GroupMember... members) {
        var config = new AgentGroupConfiguration();
        config.setMembers(List.of(members));
        return config;
    }

    private static GroupMember subGroup(String id) {
        return new GroupMember(id, "Sub", 2, null, AgentGroupConfiguration.MemberType.GROUP);
    }

    @Test
    @DisplayName("a nested group is read: its HUMAN member counts for the owner check")
    void nestedHumanInRoster() throws Exception {
        group.setMembers(List.of(new GroupMember("agent-a", "A", 1, null), subGroup("sub-1")));
        nestedGroup("sub-1", groupOf(new GroupMember("user-9", "Pat", 1, null, AgentGroupConfiguration.MemberType.HUMAN)));

        var contribution = provider().contribute(ctx(task(true), GC_ID));

        assertEquals(1, contribution.specs().size());
        verify(groupStore).read("sub-1", 1);
    }

    @Test
    @DisplayName("a nested group that cannot be read withholds the tool")
    void unreadableNestedGroup() throws Exception {
        group.setMembers(List.of(new GroupMember("agent-a", "A", 1, null), subGroup("sub-1")));
        nestedGroup("sub-1", groupOf());
        when(groupStore.read("sub-1", 1)).thenThrow(new IResourceStore.ResourceStoreException("down"));

        assertTrue(provider().contribute(ctx(task(true), GC_ID)).specs().isEmpty());
    }

    @Test
    @DisplayName("groups that contain each other are read once, not forever")
    void cycleGuard() throws Exception {
        group.setMembers(List.of(subGroup("sub-1")));
        nestedGroup("sub-1", groupOf(subGroup(GROUP_ID)));

        assertEquals(1, provider().contribute(ctx(task(true), GC_ID)).specs().size());
        verify(groupStore, times(1)).read("sub-1", 1);
    }

    @Test
    @DisplayName("nesting deeper than the cap withholds the tool")
    void depthCap() throws Exception {
        group.setMembers(List.of(subGroup("g1")));
        for (int i = 1; i <= 12; i++) {
            nestedGroup("g" + i, groupOf(subGroup("g" + (i + 1))));
        }
        nestedGroup("g13", groupOf(new GroupMember("agent-b", "B", 1, null)));

        assertTrue(provider().contribute(ctx(task(true), GC_ID)).specs().isEmpty());
    }

    @Test
    @DisplayName("a recipient of a file shared at the hop limit cannot share it on, whatever its own maxDepth")
    void recipientAtCeilingCannotReshare() throws Exception {
        String report = "6560a1b2c3d4e5f6a7b8c911";
        var store = spy(new InMemoryAttachmentStore().put(report, "report.pdf", "application/pdf", 1_000, MEMBER));
        attachmentStore = store;
        var gc = registry.getForMember(GC_ID, MEMBER).orElseThrow();
        GroupAttachmentBinder.addMemberShare(gc, AttachmentSelector.wholeFile(report), "report.pdf", "application/pdf", 1_000,
                "6560a1b2c3d4e5f6a7b8c902", 1, 1);
        // What the recipient's turn carries, stored on its step as the engine stores
        // context.
        var turnContext = new LinkedHashMap<String, Context>();
        GroupAttachmentBinder.putShareHops(gc, MEMBER, turnContext);
        turnContext.forEach((key, value) -> memory.getCurrentStep().storeData(new Data<>("context:" + key, value)));

        // Offered to a discussion that does not hold the file yet, so only the hop
        // limit can refuse it.
        gc.setMemberShares(null);
        gc.setAttachments(null);
        gc.setAttachmentSelectors(null);

        String reply = provider().buildTool(ctx(task(true), GC_ID)).shareWithGroup(List.of("report.pdf"));

        assertTrue(reply.contains(AttachmentShareService.Refusal.DEPTH.text()), reply);
        verify(store, never()).grantAccess(any(), any());
    }

    @Test
    @DisplayName("members sharing in turns do not use up the hop limit for each other")
    void exchangedSharesDoNotAccumulateHops() throws Exception {
        String other = "6560a1b2c3d4e5f6a7b8c902";
        var store = new InMemoryAttachmentStore()
                .put("6560a1b2c3d4e5f6a7b8c911", "one.pdf", "application/pdf", 1, MEMBER)
                .put("6560a1b2c3d4e5f6a7b8c912", "two.pdf", "application/pdf", 1, other)
                .put("6560a1b2c3d4e5f6a7b8c913", "three.pdf", "application/pdf", 1, MEMBER)
                .put("6560a1b2c3d4e5f6a7b8c914", "four.pdf", "application/pdf", 1, other);
        attachmentStore = store;
        var gc = registry.getForMember(GC_ID, MEMBER).orElseThrow();
        gc.setMemberConversationIds(new HashMap<>(Map.of("agent-a", MEMBER, "agent-b", other)));
        var otherMemory = new ConversationMemory(other, "agent-a", 1, "user-1");
        var mine = memory;

        for (var turn : List.of(Map.entry(mine, "one.pdf"), Map.entry(otherMemory, "two.pdf"), Map.entry(mine, "three.pdf"),
                Map.entry(otherMemory, "four.pdf"))) {
            memory = turn.getKey();
            memory.startNextStep();
            var turnContext = new LinkedHashMap<String, Context>();
            GroupAttachmentBinder.putShareHops(gc, memory.getConversationId(), turnContext);
            turnContext.forEach((key, value) -> memory.getCurrentStep().storeData(new Data<>("context:" + key, value)));

            String reply = provider().buildTool(ctx(task(true), GC_ID)).shareWithGroup(List.of(turn.getValue()));

            assertTrue(reply.startsWith("Shared with the group: " + turn.getValue()), reply);
        }
        assertTrue(gc.getMemberShares().stream().allMatch(share -> share.shareDepth() == 1));
    }

    @Test
    @DisplayName("assembling never reaches the attachment store (I8)")
    void noStoreAtAssembly() {
        provider().contribute(ctx(task(true), GC_ID));
        verifyNoInteractions(attachmentStore);
    }

    /** What the assembled tool answers for alice's library file. */
    private String shareLibraryFile() throws Exception {
        String report = "6560a1b2c3d4e5f6a7b8c9d0";
        attachmentStore = new InMemoryAttachmentStore().put(report, "report.pdf", "application/pdf", 1_000, MEMBER)
                .owner(report, new OwnerRef(OwnerScope.USER, "space-1", "alice"));
        memory = new ConversationMemory(MEMBER, "agent-a", 1, "user-1");
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(),
                List.of(new Attachment("application/pdf", "report.pdf", 1_000, report))));
        var contribution = provider().contribute(ctx(task(true), GC_ID));
        return contribution.executors().get("shareWithGroup").execute(ToolExecutionRequest.builder().id("c1").name("shareWithGroup")
                .arguments("{\"attachments\":[\"report.pdf\"]}").build(), MEMBER);
    }

    @Test
    @DisplayName("a library file is not shared when the facilitator may escalate to an outsider or an outsider decides a tie; its owner may be either")
    void peopleWhoMayBeAskedCount() throws Exception {
        group.setFacilitator(PeopleFixtures.escalatingTo(groupOf(), "boss").getFacilitator());
        assertTrue(shareLibraryFile().contains(Verdict.NOT_THE_OWNER.text()));
        group.setFacilitator(null);
        group.setPhases(List.of(PeopleFixtures.voteDecidedBy("boss")));
        assertTrue(shareLibraryFile().contains(Verdict.NOT_THE_OWNER.text()));

        group.setPhases(List.of(PeopleFixtures.voteDecidedBy("alice")));
        group.setFacilitator(PeopleFixtures.escalatingTo(groupOf(), "alice").getFacilitator());
        String shared = shareLibraryFile();
        assertTrue(shared.startsWith("Shared with the group: report.pdf"), shared);
    }

    @Test
    @DisplayName("the configuration a running discussion started with counts after the group was edited")
    void governingConfigCounts() throws Exception {
        var started = groupOf(new GroupMember("agent-a", "A", 1, null), PeopleFixtures.human("boss"));
        registry.registration(GC_ID).orElseThrow().groupConversation().setGoverningConfig(started);

        assertTrue(shareLibraryFile().contains(Verdict.NOT_THE_OWNER.text()));
    }

    @Test
    @DisplayName("in a discussion started from another one, a library file also needs the people of that one, unless it holds the file; the conversation's own file does not")
    void readersOfTheCallingDiscussionCount() throws Exception {
        String calling = "6560a1b2c3d4e5f6a7b8c9ee";
        String library = "6560a1b2c3d4e5f6a7b8c9d0";
        String own = "6560a1b2c3d4e5f6a7b8c9d1";
        var environment = mock(TeamLibraryEnvironment.class);
        registry.getForMember(GC_ID, MEMBER).orElseThrow().setOriginGroupConversationId(calling);
        var store = new InMemoryAttachmentStore().put(library, "report.pdf", "application/pdf", 1_000, MEMBER)
                .owner(library, new OwnerRef(OwnerScope.USER, "space-1", "alice")).put(own, "notes.pdf", "application/pdf", 1_000, MEMBER);
        attachmentStore = store;

        for (GroupFacts facts : List.of(new GroupFacts("alice", null, List.of("alice", "ben"), false), GroupFacts.unreadable())) {
            when(environment.callingDiscussion(calling)).thenReturn(Optional.of(new CallingDiscussion(facts, Set.of())));
            String refused = share(environment, library, "report.pdf");
            assertTrue(refused.contains("- report.pdf: the answer goes back to the calling discussion, "
                    + (facts.rosterUnreadable() ? "and the people there cannot be determined" : "which includes or may ask a person")), refused);
            assertFalse(refused.contains("ben"), refused);
            assertFalse(store.isGranted(library, GC_ID));
        }
        String notes = share(environment, own, "notes.pdf");
        assertTrue(notes.startsWith("Shared with the group: notes.pdf"), notes);

        store.grantAccess(library, calling);
        when(environment.callingDiscussion(calling)).thenReturn(Optional.of(
                new CallingDiscussion(GroupFacts.unreadable(), Set.of(new AttachmentSelector(library, "4-4", null, null)))));
        String partHeld = share(environment, library, "report.pdf");
        assertTrue(partHeld.contains("- report.pdf: the answer goes back"), partHeld);
        assertFalse(store.isGranted(library, GC_ID), "the calling discussion was given one page only");

        when(environment.callingDiscussion(calling))
                .thenReturn(Optional.of(new CallingDiscussion(GroupFacts.unreadable(), Set.of(AttachmentSelector.wholeFile(library)))));
        String held = share(environment, library, "report.pdf");
        assertTrue(held.startsWith("Shared with the group: report.pdf"), held);
    }

    @Test
    @DisplayName("the calling discussion is read once per call, and not at all for the conversation's own files")
    void theCallingDiscussionIsReadOncePerCall() throws Exception {
        String calling = "6560a1b2c3d4e5f6a7b8c9ee";
        var store = new InMemoryAttachmentStore();
        List<Attachment> attachments = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            String ref = "6560a1b2c3d4e5f6a7b8c9d" + i;
            store.put(ref, "f" + i + ".pdf", "application/pdf", 1_000, MEMBER);
            attachments.add(new Attachment("application/pdf", "f" + i + ".pdf", 1_000, ref));
            if (i > 1) {
                store.owner(ref, new OwnerRef(OwnerScope.USER, "space-1", "alice"));
            }
        }
        attachmentStore = store;
        registry.getForMember(GC_ID, MEMBER).orElseThrow().setOriginGroupConversationId(calling);
        memory.getCurrentStep().storeData(new Data<>(MemoryKeys.ATTACHMENTS.key(), attachments));
        var environment = mock(TeamLibraryEnvironment.class);
        when(environment.callingDiscussion(calling))
                .thenReturn(Optional.of(new CallingDiscussion(new GroupFacts("alice", null, List.of("ben"), false), Set.of())));
        var tool = provider().withTeamEnvironment(environment).buildTool(ctx(task(true), GC_ID));

        tool.shareWithGroup(List.of("f0.pdf", "f1.pdf"));
        verify(environment, never()).callingDiscussion(any());
        tool.shareWithGroup(List.of("f2.pdf", "f3.pdf"));
        verify(environment, times(1)).callingDiscussion(calling);
        tool.shareWithGroup(List.of("f2.pdf"));
        verify(environment, times(2)).callingDiscussion(calling);
    }

    /** One turn of the member that shares {@code name}. */
    private String share(TeamLibraryEnvironment environment, String ref, String name) {
        memory.startNextStep();
        memory.getCurrentStep().storeData(
                new Data<>(MemoryKeys.ATTACHMENTS.key(), List.of(new Attachment("application/pdf", name, 1_000, ref))));
        return provider().withTeamEnvironment(environment).buildTool(ctx(task(true), GC_ID)).shareWithGroup(List.of(name));
    }
}
